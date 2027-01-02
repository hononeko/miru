package app.hononeko.miru.persistence.exposed

import app.hononeko.miru.canonical.CanonicalAccessMode
import app.hononeko.miru.canonical.CanonicalRequestMediaType
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.PreparedQuery
import app.hononeko.miru.persistence.SqlDialectOps
import app.hononeko.miru.persistence.buildSql
import app.hononeko.miru.persistence.exposedQuery
import app.hononeko.miru.persistence.exposedReadQuery
import app.hononeko.miru.persistence.model.MediaRequestCacheRecord
import app.hononeko.miru.persistence.model.MediaRequestContextRecord
import app.hononeko.miru.persistence.model.MediaRequestEntityMetadata
import app.hononeko.miru.persistence.model.MediaRequestJsonCodec
import app.hononeko.miru.persistence.model.MediaRequestSourceSettingsRecord
import app.hononeko.miru.persistence.model.MediaRequestSourceStatusRecord
import app.hononeko.miru.persistence.model.MediaSeerrLookupInput
import app.hononeko.miru.persistence.model.PersonalRequestFunnelFilter
import app.hononeko.miru.persistence.model.PersonalRequestFunnelReportRecord
import app.hononeko.miru.persistence.model.RequestFunnelFilter
import app.hononeko.miru.persistence.model.RequestFunnelReportRecord
import app.hononeko.miru.persistence.model.ZombieRequestFilter
import app.hononeko.miru.persistence.model.ZombieRequestReportRecord
import app.hononeko.miru.persistence.repository.MediaRequestRepository
import app.hononeko.miru.persistence.table.MediaRequestSourceSettingsTable
import app.hononeko.miru.persistence.table.MediaRequestSourceStatusTable
import app.hononeko.miru.persistence.table.MediaRequestsCacheTable
import app.hononeko.miru.requests.CanonicalMediaAvailabilityStatus
import app.hononeko.miru.requests.CanonicalRequestSourceOrigin
import app.hononeko.miru.requests.CanonicalRequestStatus
import arrow.core.Either
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.batchUpsert
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.jdbc.upsert
import java.util.Locale

private const val MEDIA_REQUEST_DELETE_CHUNK_SIZE = 500
private const val MEDIA_REQUEST_META_CHUNK_SIZE = 400
private const val MEDIA_REQUEST_UPSERT_CHUNK_SIZE = 200

class ExposedMediaRequestRepository(
    private val database: Database,
    private val readDatabase: Database = database,
) : MediaRequestRepository {
    private val zombieQueries = ExposedMediaRequestZombieQueries(readDatabase)
    private val funnelQueries = ExposedMediaRequestFunnelQueries(readDatabase)
    private val contextQueries = ExposedMediaRequestContextQueries(readDatabase)

    constructor(handle: DatabaseHandle) : this(
        database = handle.database,
        readDatabase = handle.readDatabase,
    )

    override suspend fun findAll(): Either<MiruError.PersistenceError, List<MediaRequestCacheRecord>> =
        readDatabase.exposedReadQuery("media_requests_find_all") {
            MediaRequestsCacheTable
                .selectAll()
                .orderBy(MediaRequestsCacheTable.requestedAtMs to SortOrder.DESC, MediaRequestsCacheTable.id to SortOrder.DESC)
                .map { it.toMediaRequestCacheRecord() }
        }

    override suspend fun findMirrorCandidates(
        record: MediaRequestCacheRecord,
    ): Either<MiruError.PersistenceError, List<MediaRequestCacheRecord>> {
        val hasIdentity = record.mediaEntityId != null || record.tmdbId != null || record.tvdbId != null
        if (!hasIdentity) return Either.Right(listOf(record))
        return readDatabase.exposedReadQuery("media_requests_find_mirror_candidates") {
            val entityIds = linkedSetOf<Long>().apply { record.mediaEntityId?.let(::add) }
            val tmdbIds = linkedSetOf<Long>().apply { record.tmdbId?.let(::add) }
            val tvdbIds = linkedSetOf<Long>().apply { record.tvdbId?.let(::add) }

            val firstPass = queryMirrorCandidatesInTx(record, entityIds, tmdbIds, tvdbIds)
            var expanded = false
            for (candidate in firstPass) {
                candidate.mediaEntityId?.let { if (entityIds.add(it)) expanded = true }
                candidate.tmdbId?.let { if (tmdbIds.add(it)) expanded = true }
                candidate.tvdbId?.let { if (tvdbIds.add(it)) expanded = true }
            }
            if (!expanded) {
                firstPass
            } else {
                queryMirrorCandidatesInTx(record, entityIds, tmdbIds, tvdbIds)
            }
        }
    }

    private fun queryMirrorCandidatesInTx(
        record: MediaRequestCacheRecord,
        entityIds: Set<Long>,
        tmdbIds: Set<Long>,
        tvdbIds: Set<Long>,
    ): List<MediaRequestCacheRecord> =
        MediaRequestsCacheTable
            .selectAll()
            .where {
                val identityClauses =
                    buildList<Op<Boolean>> {
                        if (entityIds.isNotEmpty()) add(MediaRequestsCacheTable.mediaEntityId inList entityIds)
                        if (tmdbIds.isNotEmpty()) add(MediaRequestsCacheTable.tmdbId inList tmdbIds)
                        if (tvdbIds.isNotEmpty()) add(MediaRequestsCacheTable.tvdbId inList tvdbIds)
                    }
                val identityMatch = identityClauses.reduce { acc, op -> acc or op }
                (MediaRequestsCacheTable.id eq record.id) or
                    ((MediaRequestsCacheTable.mediaType eq record.mediaType.wireValue) and identityMatch)
            }.orderBy(MediaRequestsCacheTable.requestedAtMs to SortOrder.DESC, MediaRequestsCacheTable.id to SortOrder.DESC)
            .map { it.toMediaRequestCacheRecord() }

    override suspend fun findById(id: String): Either<MiruError.PersistenceError, MediaRequestCacheRecord?> =
        readDatabase.exposedReadQuery("media_requests_find_by_id") {
            MediaRequestsCacheTable
                .selectAll()
                .where { MediaRequestsCacheTable.id eq id }
                .singleOrNull()
                ?.toMediaRequestCacheRecord()
        }

    override suspend fun findByExternalKey(
        sourceType: String,
        sourceInstanceId: String,
        externalRequestId: String,
    ): Either<MiruError.PersistenceError, MediaRequestCacheRecord?> =
        readDatabase.exposedReadQuery("media_requests_find_by_external_key") {
            val normType = sourceType.trim().lowercase(Locale.ROOT)
            MediaRequestsCacheTable
                .selectAll()
                .where {
                    (MediaRequestsCacheTable.sourceType eq normType) and
                        (MediaRequestsCacheTable.sourceInstanceId eq sourceInstanceId) and
                        (MediaRequestsCacheTable.externalRequestId eq externalRequestId)
                }.singleOrNull()
                ?.toMediaRequestCacheRecord()
        }

    override suspend fun upsertBatch(records: Collection<MediaRequestCacheRecord>): Either<MiruError.PersistenceError, Int> {
        if (records.isEmpty()) return Either.Right(0)
        return database.exposedQuery("media_requests_upsert_batch") {
            val deduplicated = LinkedHashMap<Triple<String, String, String>, MediaRequestCacheRecord>(records.size)
            for (record in records) {
                val normType = record.sourceType.trim().lowercase(Locale.ROOT)
                val normalized =
                    record.copy(
                        sourceType = normType,
                        mirroredProviderHint = record.mirroredProviderHint?.trim()?.lowercase(Locale.ROOT)?.takeIf(String::isNotEmpty),
                        mirroredExternalId = record.mirroredExternalId?.trim()?.takeIf(String::isNotEmpty),
                    )
                deduplicated[Triple(normType, normalized.sourceInstanceId, normalized.externalRequestId)] = normalized
            }
            val excludedOnUpdate = listOf(MediaRequestsCacheTable.id)
            for (chunk in deduplicated.values.chunked(MEDIA_REQUEST_UPSERT_CHUNK_SIZE)) {
                MediaRequestsCacheTable.batchUpsert(
                    data = chunk,
                    MediaRequestsCacheTable.sourceType,
                    MediaRequestsCacheTable.sourceInstanceId,
                    MediaRequestsCacheTable.externalRequestId,
                    onUpdateExclude = excludedOnUpdate,
                    shouldReturnGeneratedValues = false,
                ) { record ->
                    this[MediaRequestsCacheTable.id] = record.id
                    this[MediaRequestsCacheTable.sourceType] = record.sourceType
                    this[MediaRequestsCacheTable.sourceInstanceId] = record.sourceInstanceId
                    this[MediaRequestsCacheTable.serverId] = record.serverId
                    this[MediaRequestsCacheTable.externalRequestId] = record.externalRequestId
                    this[MediaRequestsCacheTable.requestStatus] = record.requestStatus.wireValue
                    this[MediaRequestsCacheTable.mediaStatus] = record.mediaStatus.wireValue
                    this[MediaRequestsCacheTable.is4k] = record.is4k
                    this[MediaRequestsCacheTable.mediaType] = record.mediaType.wireValue
                    this[MediaRequestsCacheTable.title] = record.title
                    this[MediaRequestsCacheTable.year] = record.year
                    this[MediaRequestsCacheTable.seasonsJson] = MediaRequestJsonCodec.encodeSeasons(record.seasons)
                    this[MediaRequestsCacheTable.tmdbId] = record.tmdbId
                    this[MediaRequestsCacheTable.tvdbId] = record.tvdbId
                    this[MediaRequestsCacheTable.ratingKey] = record.ratingKey
                    this[MediaRequestsCacheTable.ratingKey4k] = record.ratingKey4k
                    this[MediaRequestsCacheTable.jellyfinMediaId] = record.jellyfinMediaId
                    this[MediaRequestsCacheTable.jellyfinMediaId4k] = record.jellyfinMediaId4k
                    this[MediaRequestsCacheTable.mediaEntityId] = record.mediaEntityId
                    this[MediaRequestsCacheTable.externalRequesterId] = record.externalRequesterId
                    this[MediaRequestsCacheTable.miruUserId] = record.miruUserId
                    this[MediaRequestsCacheTable.miruAccountId] = record.miruAccountId
                    this[MediaRequestsCacheTable.requesterDisplayName] = record.requesterDisplayName
                    this[MediaRequestsCacheTable.sourceOrigin] = record.sourceOrigin.wireValue
                    this[MediaRequestsCacheTable.mirroredProviderHint] = record.mirroredProviderHint
                    this[MediaRequestsCacheTable.mirroredExternalId] = record.mirroredExternalId
                    this[MediaRequestsCacheTable.detailJson] = MediaRequestJsonCodec.encodeDetail(record.detail)
                    this[MediaRequestsCacheTable.requestedAtMs] = record.requestedAtMs
                    this[MediaRequestsCacheTable.approvedAtMs] = record.approvedAtMs
                    this[MediaRequestsCacheTable.availableAtMs] = record.availableAtMs
                    this[MediaRequestsCacheTable.updatedAtMs] = record.updatedAtMs
                    this[MediaRequestsCacheTable.syncedAtMs] = record.syncedAtMs
                }
            }
            deduplicated.size
        }
    }

    override suspend fun upsertOne(record: MediaRequestCacheRecord): Either<MiruError.PersistenceError, MediaRequestCacheRecord> =
        database.exposedQuery("media_requests_upsert_one") {
            upsertRecordInTx(record)
        }

    override suspend fun deleteById(id: String): Either<MiruError.PersistenceError, Boolean> =
        database.exposedQuery("media_requests_delete_by_id") {
            MediaRequestsCacheTable.deleteWhere { MediaRequestsCacheTable.id eq id } > 0
        }

    override suspend fun pruneNotInForSource(
        sourceType: String,
        sourceInstanceId: String,
        activeExternalIds: Set<String>,
    ): Either<MiruError.PersistenceError, Int> =
        database.exposedQuery("media_requests_prune_source") {
            val normType = sourceType.trim().lowercase(Locale.ROOT)
            if (activeExternalIds.isEmpty()) {
                MediaRequestsCacheTable.deleteWhere {
                    (MediaRequestsCacheTable.sourceType eq normType) and
                        (MediaRequestsCacheTable.sourceInstanceId eq sourceInstanceId)
                }
            } else {
                val staleIds =
                    MediaRequestsCacheTable
                        .select(MediaRequestsCacheTable.id, MediaRequestsCacheTable.externalRequestId)
                        .where {
                            (MediaRequestsCacheTable.sourceType eq normType) and
                                (MediaRequestsCacheTable.sourceInstanceId eq sourceInstanceId)
                        }.mapNotNull { row ->
                            val extId = row[MediaRequestsCacheTable.externalRequestId]
                            if (extId !in activeExternalIds) row[MediaRequestsCacheTable.id] else null
                        }
                var deleted = 0
                for (chunk in staleIds.chunked(MEDIA_REQUEST_DELETE_CHUNK_SIZE)) {
                    deleted += MediaRequestsCacheTable.deleteWhere { MediaRequestsCacheTable.id inList chunk }
                }
                deleted
            }
        }

    override suspend fun deleteBySourceType(sourceType: String): Either<MiruError.PersistenceError, Int> =
        database.exposedQuery("media_requests_delete_source_type") {
            val normType = sourceType.trim().lowercase(Locale.ROOT)
            MediaRequestsCacheTable.deleteWhere { MediaRequestsCacheTable.sourceType eq normType }
        }

    override suspend fun count(): Either<MiruError.PersistenceError, Long> =
        readDatabase.exposedReadQuery("media_requests_count") {
            MediaRequestsCacheTable.selectAll().count()
        }

    override suspend fun countBySourceType(sourceType: String): Either<MiruError.PersistenceError, Long> =
        readDatabase.exposedReadQuery("media_requests_count_by_type") {
            val normType = sourceType.trim().lowercase(Locale.ROOT)
            MediaRequestsCacheTable
                .selectAll()
                .where { MediaRequestsCacheTable.sourceType eq normType }
                .count()
        }

    override suspend fun countBySource(): Either<MiruError.PersistenceError, Map<Pair<String, String>, Long>> =
        readDatabase.exposedReadQuery("media_requests_count_by_source") {
            val out = LinkedHashMap<Pair<String, String>, Long>()
            val sql =
                """
                SELECT LOWER(source_type) AS src_type, source_instance_id, COUNT(*) AS cnt
                FROM media_requests_cache
                GROUP BY LOWER(source_type), source_instance_id
                """.trimIndent()
            PreparedQuery(sql, emptyList()).forEachRow(this, SqlDialectOps.forDatabase(readDatabase)) { rs ->
                val srcType = rs.getString("src_type")?.trim()?.lowercase(Locale.ROOT) ?: return@forEachRow
                val instanceId = rs.getString("source_instance_id") ?: return@forEachRow
                out[srcType to instanceId] = rs.getLong("cnt")
            }
            out
        }

    override suspend fun findAllSourceStatuses(): Either<MiruError.PersistenceError, List<MediaRequestSourceStatusRecord>> =
        readDatabase.exposedReadQuery("media_request_source_status_find_all") {
            MediaRequestSourceStatusTable
                .selectAll()
                .orderBy(
                    MediaRequestSourceStatusTable.sourceType to SortOrder.ASC,
                    MediaRequestSourceStatusTable.sourceInstanceId to SortOrder.ASC,
                ).map { it.toMediaRequestSourceStatusRecord() }
        }

    override suspend fun findSourceStatus(
        sourceType: String,
        sourceInstanceId: String,
    ): Either<MiruError.PersistenceError, MediaRequestSourceStatusRecord?> =
        readDatabase.exposedReadQuery("media_request_source_status_find_one") {
            val normType = sourceType.trim().lowercase(Locale.ROOT)
            MediaRequestSourceStatusTable
                .selectAll()
                .where {
                    (MediaRequestSourceStatusTable.sourceType eq normType) and
                        (MediaRequestSourceStatusTable.sourceInstanceId eq sourceInstanceId)
                }.singleOrNull()
                ?.toMediaRequestSourceStatusRecord()
        }

    override suspend fun upsertSourceStatus(
        status: MediaRequestSourceStatusRecord,
    ): Either<MiruError.PersistenceError, MediaRequestSourceStatusRecord> =
        database.exposedQuery("media_request_source_status_upsert") {
            val normType = status.sourceType.trim().lowercase(Locale.ROOT)
            val decisionsJson = MediaRequestJsonCodec.encodeDecisions(status.effectiveDecisions)
            val updated =
                MediaRequestSourceStatusTable.update({
                    (MediaRequestSourceStatusTable.sourceType eq normType) and
                        (MediaRequestSourceStatusTable.sourceInstanceId eq status.sourceInstanceId)
                }) {
                    it[serverId] = status.serverId
                    it[requestsEnabled] = status.requestsEnabled
                    it[accessMode] = status.accessMode.name
                    it[effectiveDecisionsJson] = decisionsJson
                    it[needsApprovalCount] = status.needsApprovalCount
                    it[inProgressCount] = status.inProgressCount
                    it[failedCount] = status.failedCount
                    it[doneCount] = status.doneCount
                    it[lastSyncedAtMs] = status.lastSyncedAtMs
                    it[lastError] = status.lastError
                }
            if (updated == 0) {
                MediaRequestSourceStatusTable.insert {
                    it[sourceType] = normType
                    it[sourceInstanceId] = status.sourceInstanceId
                    it[serverId] = status.serverId
                    it[requestsEnabled] = status.requestsEnabled
                    it[accessMode] = status.accessMode.name
                    it[effectiveDecisionsJson] = decisionsJson
                    it[needsApprovalCount] = status.needsApprovalCount
                    it[inProgressCount] = status.inProgressCount
                    it[failedCount] = status.failedCount
                    it[doneCount] = status.doneCount
                    it[lastSyncedAtMs] = status.lastSyncedAtMs
                    it[lastError] = status.lastError
                }
            }
            status.copy(sourceType = normType)
        }

    override suspend fun deleteSourceStatus(
        sourceType: String,
        sourceInstanceId: String,
    ): Either<MiruError.PersistenceError, Boolean> =
        database.exposedQuery("media_request_source_status_delete") {
            val normType = sourceType.trim().lowercase(Locale.ROOT)
            MediaRequestSourceStatusTable.deleteWhere {
                (MediaRequestSourceStatusTable.sourceType eq normType) and
                    (MediaRequestSourceStatusTable.sourceInstanceId eq sourceInstanceId)
            } > 0
        }

    override suspend fun deleteSourceStatusesByType(sourceType: String): Either<MiruError.PersistenceError, Int> =
        database.exposedQuery("media_request_source_status_delete_type") {
            val normType = sourceType.trim().lowercase(Locale.ROOT)
            MediaRequestSourceStatusTable.deleteWhere { MediaRequestSourceStatusTable.sourceType eq normType }
        }

    override suspend fun findAllSourceSettings(): Either<MiruError.PersistenceError, List<MediaRequestSourceSettingsRecord>> =
        readDatabase.exposedReadQuery("media_request_source_settings_find_all") {
            MediaRequestSourceSettingsTable
                .selectAll()
                .orderBy(
                    MediaRequestSourceSettingsTable.sourceType to SortOrder.ASC,
                    MediaRequestSourceSettingsTable.sourceInstanceId to SortOrder.ASC,
                ).map { it.toMediaRequestSourceSettingsRecord() }
        }

    override suspend fun findSourceSettings(
        sourceType: String,
        sourceInstanceId: String,
    ): Either<MiruError.PersistenceError, MediaRequestSourceSettingsRecord?> =
        readDatabase.exposedReadQuery("media_request_source_settings_find_one") {
            val normType = sourceType.trim().lowercase(Locale.ROOT)
            MediaRequestSourceSettingsTable
                .selectAll()
                .where {
                    (MediaRequestSourceSettingsTable.sourceType eq normType) and
                        (MediaRequestSourceSettingsTable.sourceInstanceId eq sourceInstanceId)
                }.singleOrNull()
                ?.toMediaRequestSourceSettingsRecord()
        }

    override suspend fun upsertSourceSettings(
        settings: MediaRequestSourceSettingsRecord,
    ): Either<MiruError.PersistenceError, MediaRequestSourceSettingsRecord> =
        database.exposedQuery("media_request_source_settings_upsert") {
            val normType = settings.sourceType.trim().lowercase(Locale.ROOT)
            MediaRequestSourceSettingsTable.upsert(
                MediaRequestSourceSettingsTable.sourceType,
                MediaRequestSourceSettingsTable.sourceInstanceId,
            ) {
                it[sourceType] = normType
                it[sourceInstanceId] = settings.sourceInstanceId
                it[serverId] = settings.serverId
                it[syncEnabled] = settings.syncEnabled
                it[allowTriage] = settings.allowTriage
                it[showExternalUrlToViewers] = settings.showExternalUrlToViewers
                it[baselineRequired] = settings.baselineRequired
                it[updatedAtMs] = settings.updatedAtMs
            }
            settings.copy(sourceType = normType)
        }

    override suspend fun deleteSourceSettings(
        sourceType: String,
        sourceInstanceId: String,
    ): Either<MiruError.PersistenceError, Boolean> =
        database.exposedQuery("media_request_source_settings_delete") {
            val normType = sourceType.trim().lowercase(Locale.ROOT)
            MediaRequestSourceSettingsTable.deleteWhere {
                (MediaRequestSourceSettingsTable.sourceType eq normType) and
                    (MediaRequestSourceSettingsTable.sourceInstanceId eq sourceInstanceId)
            } > 0
        }

    override suspend fun clearBaselineRequired(
        sourceType: String,
        sourceInstanceId: String,
    ): Either<MiruError.PersistenceError, Boolean> =
        database.exposedQuery("media_request_source_settings_clear_baseline") {
            val normType = sourceType.trim().lowercase(Locale.ROOT)
            MediaRequestSourceSettingsTable.update({
                (MediaRequestSourceSettingsTable.sourceType eq normType) and
                    (MediaRequestSourceSettingsTable.sourceInstanceId eq sourceInstanceId) and
                    (MediaRequestSourceSettingsTable.baselineRequired eq true)
            }) {
                it[baselineRequired] = false
            } > 0
        }

    override suspend fun clearViewerExternalUrlByServerId(
        serverId: String,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, Int> =
        database.exposedQuery("media_request_source_settings_clear_viewer_url") {
            MediaRequestSourceSettingsTable.update({
                (MediaRequestSourceSettingsTable.serverId eq serverId) and
                    (MediaRequestSourceSettingsTable.showExternalUrlToViewers eq true)
            }) {
                it[showExternalUrlToViewers] = false
                it[MediaRequestSourceSettingsTable.updatedAtMs] = updatedAtMs
            }
        }

    override suspend fun resolveMediaMetadataForEntities(
        entityIds: Collection<Long>,
    ): Either<MiruError.PersistenceError, Map<Long, MediaRequestEntityMetadata>> {
        val uniqueIds = entityIds.distinct()
        if (uniqueIds.isEmpty()) return Either.Right(emptyMap())
        return readDatabase.exposedReadQuery("media_requests_resolve_entity_metadata") {
            val dialect = SqlDialectOps.forDatabase(readDatabase)
            val out = HashMap<Long, MediaRequestEntityMetadata>(uniqueIds.size)
            for (chunk in uniqueIds.chunked(MEDIA_REQUEST_META_CHUNK_SIZE)) {
                val primaryLiveByEntity = loadPrimaryLiveEntityKeys(chunk, dialect)
                buildSql(dialect) {
                    append(
                        """
                        SELECT id, title, year, live_server_id, live_rating_key, thumb_path, is_available
                        FROM media_entities
                        WHERE
                        """.trimIndent() + " ",
                    )
                    inLongs("id", chunk)
                }.forEachRow(this, dialect) { rs ->
                    val entityId = rs.getLong("id")
                    val liveKey = primaryLiveByEntity[entityId]
                    val entityAvailable = rs.getBoolean("is_available")
                    out[entityId] =
                        when {
                            liveKey != null ->
                                MediaRequestEntityMetadata(
                                    entityId = entityId,
                                    title = rs.getString("title")?.trim()?.takeIf(String::isNotEmpty),
                                    year = (rs.getObject("year") as? Number)?.toInt()?.takeIf { it > 0 },
                                    liveServerId = liveKey.first,
                                    liveRatingKey = liveKey.second,
                                    thumbPath = liveKey.third,
                                    isAvailable = true,
                                )
                            entityAvailable ->
                                MediaRequestEntityMetadata(
                                    entityId = entityId,
                                    title = rs.getString("title")?.trim()?.takeIf(String::isNotEmpty),
                                    year = (rs.getObject("year") as? Number)?.toInt()?.takeIf { it > 0 },
                                    liveServerId = rs.getString("live_server_id")?.trim()?.takeIf(String::isNotEmpty),
                                    liveRatingKey = rs.getString("live_rating_key")?.trim()?.takeIf(String::isNotEmpty),
                                    thumbPath = rs.getString("thumb_path")?.trim()?.takeIf(String::isNotEmpty),
                                    isAvailable = true,
                                )
                            else ->
                                MediaRequestEntityMetadata(
                                    entityId = entityId,
                                    title = rs.getString("title")?.trim()?.takeIf(String::isNotEmpty),
                                    year = (rs.getObject("year") as? Number)?.toInt()?.takeIf { it > 0 },
                                    isAvailable = false,
                                )
                        }
                }
            }
            out
        }
    }

    private fun JdbcTransaction.loadPrimaryLiveEntityKeys(
        chunk: List<Long>,
        dialect: SqlDialectOps,
    ): Map<Long, Triple<String, String, String?>> {
        val primaryLiveByEntity = HashMap<Long, Triple<String, String, String?>>(chunk.size)
        buildSql(dialect) {
            append(
                """
                SELECT entity_id, server_id, rating_key, thumb_path
                FROM media_entity_keys
                WHERE
                """.trimIndent() + " ",
            )
            inLongs("entity_id", chunk)
            append(
                " AND is_live = ${dialect.trueLiteral} " +
                    "ORDER BY entity_id ASC, " +
                    "CASE WHEN thumb_path IS NOT NULL AND TRIM(thumb_path) <> '' THEN 0 ELSE 1 END ASC, " +
                    "server_id ASC, rating_key ASC",
            )
        }.forEachRow(this, dialect) { rs ->
            val entityId = rs.getLong("entity_id")
            if (entityId in primaryLiveByEntity) return@forEachRow
            val serverId = rs.getString("server_id")?.trim()?.takeIf(String::isNotEmpty) ?: return@forEachRow
            val ratingKey = rs.getString("rating_key")?.trim()?.takeIf(String::isNotEmpty) ?: return@forEachRow
            val thumbPath = rs.getString("thumb_path")?.trim()?.takeIf(String::isNotEmpty)
            primaryLiveByEntity[entityId] = Triple(serverId, ratingKey, thumbPath)
        }
        return primaryLiveByEntity
    }

    override suspend fun findZombieRequests(
        filter: ZombieRequestFilter,
    ): Either<MiruError.PersistenceError, ZombieRequestReportRecord> = zombieQueries.findZombieRequests(filter)

    override suspend fun analyzeRequestFunnel(
        filter: RequestFunnelFilter,
    ): Either<MiruError.PersistenceError, RequestFunnelReportRecord> = funnelQueries.analyzeRequestFunnel(filter)

    override suspend fun analyzePersonalRequestFunnel(
        filter: PersonalRequestFunnelFilter,
    ): Either<MiruError.PersistenceError, PersonalRequestFunnelReportRecord> =
        funnelQueries.analyzePersonalRequestFunnel(filter)

    override suspend fun findMediaRequestContext(
        input: MediaSeerrLookupInput,
    ): Either<MiruError.PersistenceError, MediaRequestContextRecord> = contextQueries.findMediaRequestContext(input)

    private fun JdbcTransaction.upsertRecordInTx(record: MediaRequestCacheRecord): MediaRequestCacheRecord {
        val normType = record.sourceType.trim().lowercase(Locale.ROOT)
        val seasonsJsonValue = MediaRequestJsonCodec.encodeSeasons(record.seasons)
        val detailJsonValue = MediaRequestJsonCodec.encodeDetail(record.detail)
        val existingId =
            MediaRequestsCacheTable
                .select(MediaRequestsCacheTable.id)
                .where {
                    (MediaRequestsCacheTable.sourceType eq normType) and
                        (MediaRequestsCacheTable.sourceInstanceId eq record.sourceInstanceId) and
                        (MediaRequestsCacheTable.externalRequestId eq record.externalRequestId)
                }.singleOrNull()
                ?.get(MediaRequestsCacheTable.id)

        if (existingId != null) {
            MediaRequestsCacheTable.update({ MediaRequestsCacheTable.id eq existingId }) {
                it[serverId] = record.serverId
                it[requestStatus] = record.requestStatus.wireValue
                it[mediaStatus] = record.mediaStatus.wireValue
                it[is4k] = record.is4k
                it[mediaType] = record.mediaType.wireValue
                it[title] = record.title
                it[year] = record.year
                it[seasonsJson] = seasonsJsonValue
                it[tmdbId] = record.tmdbId
                it[tvdbId] = record.tvdbId
                it[ratingKey] = record.ratingKey
                it[ratingKey4k] = record.ratingKey4k
                it[jellyfinMediaId] = record.jellyfinMediaId
                it[jellyfinMediaId4k] = record.jellyfinMediaId4k
                it[mediaEntityId] = record.mediaEntityId
                it[externalRequesterId] = record.externalRequesterId
                it[miruUserId] = record.miruUserId
                it[miruAccountId] = record.miruAccountId
                it[requesterDisplayName] = record.requesterDisplayName
                it[sourceOrigin] = record.sourceOrigin.wireValue
                it[mirroredProviderHint] = record.mirroredProviderHint?.trim()?.lowercase(Locale.ROOT)?.takeIf(String::isNotEmpty)
                it[mirroredExternalId] = record.mirroredExternalId?.trim()?.takeIf(String::isNotEmpty)
                it[detailJson] = detailJsonValue
                it[requestedAtMs] = record.requestedAtMs
                it[approvedAtMs] = record.approvedAtMs
                it[availableAtMs] = record.availableAtMs
                it[updatedAtMs] = record.updatedAtMs
                it[syncedAtMs] = record.syncedAtMs
            }
            return record.copy(id = existingId, sourceType = normType)
        }

        MediaRequestsCacheTable.insert {
            it[id] = record.id
            it[sourceType] = normType
            it[sourceInstanceId] = record.sourceInstanceId
            it[serverId] = record.serverId
            it[externalRequestId] = record.externalRequestId
            it[requestStatus] = record.requestStatus.wireValue
            it[mediaStatus] = record.mediaStatus.wireValue
            it[is4k] = record.is4k
            it[mediaType] = record.mediaType.wireValue
            it[title] = record.title
            it[year] = record.year
            it[seasonsJson] = seasonsJsonValue
            it[tmdbId] = record.tmdbId
            it[tvdbId] = record.tvdbId
            it[ratingKey] = record.ratingKey
            it[ratingKey4k] = record.ratingKey4k
            it[jellyfinMediaId] = record.jellyfinMediaId
            it[jellyfinMediaId4k] = record.jellyfinMediaId4k
            it[mediaEntityId] = record.mediaEntityId
            it[externalRequesterId] = record.externalRequesterId
            it[miruUserId] = record.miruUserId
            it[miruAccountId] = record.miruAccountId
            it[requesterDisplayName] = record.requesterDisplayName
            it[sourceOrigin] = record.sourceOrigin.wireValue
            it[mirroredProviderHint] = record.mirroredProviderHint?.trim()?.lowercase(Locale.ROOT)?.takeIf(String::isNotEmpty)
            it[mirroredExternalId] = record.mirroredExternalId?.trim()?.takeIf(String::isNotEmpty)
            it[detailJson] = detailJsonValue
            it[requestedAtMs] = record.requestedAtMs
            it[approvedAtMs] = record.approvedAtMs
            it[availableAtMs] = record.availableAtMs
            it[updatedAtMs] = record.updatedAtMs
            it[syncedAtMs] = record.syncedAtMs
        }
        return record.copy(sourceType = normType)
    }
}

internal fun ResultRow.toMediaRequestCacheRecord(): MediaRequestCacheRecord {
    val rawType = this[MediaRequestsCacheTable.mediaType]
    val mediaType =
        CanonicalRequestMediaType.parse(rawType)
            ?: throw IllegalStateException("Unknown media request type '$rawType'")
    return MediaRequestCacheRecord(
        id = this[MediaRequestsCacheTable.id],
        sourceType = this[MediaRequestsCacheTable.sourceType],
        sourceInstanceId = this[MediaRequestsCacheTable.sourceInstanceId],
        serverId = this[MediaRequestsCacheTable.serverId],
        externalRequestId = this[MediaRequestsCacheTable.externalRequestId],
        requestStatus = CanonicalRequestStatus.parse(this[MediaRequestsCacheTable.requestStatus]),
        mediaStatus = CanonicalMediaAvailabilityStatus.parse(this[MediaRequestsCacheTable.mediaStatus]),
        is4k = this[MediaRequestsCacheTable.is4k],
        mediaType = mediaType,
        title = this[MediaRequestsCacheTable.title],
        year = this[MediaRequestsCacheTable.year],
        seasons = MediaRequestJsonCodec.decodeSeasons(this[MediaRequestsCacheTable.seasonsJson]),
        tmdbId = this[MediaRequestsCacheTable.tmdbId],
        tvdbId = this[MediaRequestsCacheTable.tvdbId],
        ratingKey = this[MediaRequestsCacheTable.ratingKey],
        ratingKey4k = this[MediaRequestsCacheTable.ratingKey4k],
        jellyfinMediaId = this[MediaRequestsCacheTable.jellyfinMediaId],
        jellyfinMediaId4k = this[MediaRequestsCacheTable.jellyfinMediaId4k],
        mediaEntityId = this[MediaRequestsCacheTable.mediaEntityId],
        externalRequesterId = this[MediaRequestsCacheTable.externalRequesterId],
        miruUserId = this[MediaRequestsCacheTable.miruUserId],
        miruAccountId = this[MediaRequestsCacheTable.miruAccountId],
        requesterDisplayName = this[MediaRequestsCacheTable.requesterDisplayName],
        sourceOrigin = CanonicalRequestSourceOrigin.parse(this[MediaRequestsCacheTable.sourceOrigin]),
        mirroredProviderHint = this[MediaRequestsCacheTable.mirroredProviderHint],
        mirroredExternalId = this[MediaRequestsCacheTable.mirroredExternalId],
        detail = MediaRequestJsonCodec.decodeDetail(this[MediaRequestsCacheTable.detailJson]),
        requestedAtMs = this[MediaRequestsCacheTable.requestedAtMs],
        approvedAtMs = this[MediaRequestsCacheTable.approvedAtMs],
        availableAtMs = this[MediaRequestsCacheTable.availableAtMs],
        updatedAtMs = this[MediaRequestsCacheTable.updatedAtMs],
        syncedAtMs = this[MediaRequestsCacheTable.syncedAtMs],
    )
}

internal fun ResultRow.toMediaRequestSourceStatusRecord(): MediaRequestSourceStatusRecord {
    val rawMode = this[MediaRequestSourceStatusTable.accessMode]
    val mode =
        CanonicalAccessMode.entries.firstOrNull { it.name.equals(rawMode.trim(), ignoreCase = true) }
            ?: CanonicalAccessMode.UNAVAILABLE
    return MediaRequestSourceStatusRecord(
        sourceType = this[MediaRequestSourceStatusTable.sourceType],
        sourceInstanceId = this[MediaRequestSourceStatusTable.sourceInstanceId],
        serverId = this[MediaRequestSourceStatusTable.serverId],
        requestsEnabled = this[MediaRequestSourceStatusTable.requestsEnabled],
        accessMode = mode,
        effectiveDecisions = MediaRequestJsonCodec.decodeDecisions(this[MediaRequestSourceStatusTable.effectiveDecisionsJson]),
        needsApprovalCount = this[MediaRequestSourceStatusTable.needsApprovalCount],
        inProgressCount = this[MediaRequestSourceStatusTable.inProgressCount],
        failedCount = this[MediaRequestSourceStatusTable.failedCount],
        doneCount = this[MediaRequestSourceStatusTable.doneCount],
        lastSyncedAtMs = this[MediaRequestSourceStatusTable.lastSyncedAtMs],
        lastError = this[MediaRequestSourceStatusTable.lastError],
    )
}

internal fun ResultRow.toMediaRequestSourceSettingsRecord(): MediaRequestSourceSettingsRecord =
    MediaRequestSourceSettingsRecord(
        sourceType = this[MediaRequestSourceSettingsTable.sourceType],
        sourceInstanceId = this[MediaRequestSourceSettingsTable.sourceInstanceId],
        serverId = this[MediaRequestSourceSettingsTable.serverId],
        syncEnabled = this[MediaRequestSourceSettingsTable.syncEnabled],
        allowTriage = this[MediaRequestSourceSettingsTable.allowTriage],
        showExternalUrlToViewers = this[MediaRequestSourceSettingsTable.showExternalUrlToViewers],
        baselineRequired = this[MediaRequestSourceSettingsTable.baselineRequired],
        updatedAtMs = this[MediaRequestSourceSettingsTable.updatedAtMs],
    )
