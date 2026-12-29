package app.hononeko.miru.persistence.exposed

import app.hononeko.miru.persistence.model.classify
import app.hononeko.miru.domain.EffectiveStreamDecision
import app.hononeko.miru.domain.TranscodeCause
import app.hononeko.miru.domain.TranscodeCauseClassifier
import app.hononeko.miru.domain.classifyStreamDecision
import app.hononeko.miru.domain.normalizePlatformKey
import app.hononeko.miru.persistence.escapeLikePattern
import app.hononeko.miru.persistence.jdbcConnection
import app.hononeko.miru.persistence.model.ClientStatsRow
import app.hononeko.miru.persistence.model.HistoryFilter
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaPlayMatchCriteria
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.TranscodeCauseStatsRow
import app.hononeko.miru.persistence.table.HistoryDeviceDimTable
import app.hononeko.miru.persistence.table.HistoryMediaDimTable
import app.hononeko.miru.persistence.table.HistoryStreamProfileDimTable
import app.hononeko.miru.persistence.table.MediaItemsCacheTable
import org.jetbrains.exposed.v1.core.LikePattern
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.QueryBuilder
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.exists
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.like
import org.jetbrains.exposed.v1.core.lowerCase
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.update
import java.nio.ByteBuffer
import java.security.MessageDigest

private const val DIM_QUERY_CHUNK_SIZE = 500
private const val DEFAULT_MAX_DIMENSION_CACHE_ENTRIES = 4_096
private const val ASCII_MAX_CODE = 127
private const val LRU_INITIAL_CAPACITY = 16
private const val LRU_LOAD_FACTOR = 0.75f
private const val FTS5_TRIGRAM_MIN_CODE_POINTS = 3
private const val INT_BYTES = 4
private const val LONG_BYTES = 8
private const val HEX_MASK = 0xFF
private const val HEX_SHIFT = 4
private const val HEX_LOW_MASK = 0x0F
private val HEX_CHARS = "0123456789abcdef".toCharArray()

internal data class HistoryDeviceDimKey(
    val playerName: String?,
    val playerProduct: String?,
    val playerPlatform: String?,
    val playerMachineId: String?,
) {
    val normalizedPlatform: String by lazy {
        normalizePlatformKey(
            playerPlatform = playerPlatform,
            playerProduct = playerProduct,
            playerName = playerName,
        )
    }

    val fingerprint: String by lazy {
        sha256Fingerprint {
            putNullableString(playerName)
            putNullableString(playerProduct)
            putNullableString(playerPlatform)
            putNullableString(playerMachineId)
        }
    }

    companion object {
        fun fromPlayer(player: PlayerRecord): HistoryDeviceDimKey =
            HistoryDeviceDimKey(
                playerName = player.playerName,
                playerProduct = player.playerProduct,
                playerPlatform = player.playerPlatform,
                playerMachineId = player.playerMachineId,
            )
    }
}

internal data class HistoryDeviceDimRow(
    val id: Int,
    val fingerprint: String,
    val playerName: String?,
    val playerProduct: String?,
    val playerPlatform: String?,
    val normalizedPlatform: String,
    val playerMachineId: String?,
) {
    fun normalizedPlayerKey(): String =
        playerProduct?.trim()?.takeIf { it.isNotEmpty() }
            ?: playerName?.trim()?.takeIf { it.isNotEmpty() }
            ?: "Unknown"
}

internal data class HistoryStreamProfileDimKey(
    val mediaType: String,
    val streamDecision: String,
    val videoDecision: String?,
    val audioDecision: String?,
    val hwTranscode: Boolean,
    val videoCodec: String?,
    val audioCodec: String?,
    val videoResolution: String?,
    val transcodeVideoCodec: String?,
    val transcodeAudioCodec: String?,
    val transcodeVideoResolution: String?,
    val container: String?,
    val transcodeContainer: String?,
    val subtitleDecision: String?,
    val subtitleCodec: String?,
    val audioChannels: Int?,
    val transcodeAudioChannels: Int?,
    val hdrToneMapped: Boolean,
    val serverTranscodeReasons: String?,
    val primaryTranscodeCause: String?,
    val transcodeCauses: String?,
) {
    val fingerprint: String by lazy {
        sha256Fingerprint {
            putString(mediaType)
            putString(streamDecision)
            putNullableString(videoDecision)
            putNullableString(audioDecision)
            putBoolean(hwTranscode)
            putNullableString(videoCodec)
            putNullableString(audioCodec)
            putNullableString(videoResolution)
            putNullableString(transcodeVideoCodec)
            putNullableString(transcodeAudioCodec)
            putNullableString(transcodeVideoResolution)
            putNullableString(container)
            putNullableString(transcodeContainer)
            putNullableString(subtitleDecision)
            putNullableString(subtitleCodec)
            putNullableInt(audioChannels)
            putNullableInt(transcodeAudioChannels)
            putBoolean(hdrToneMapped)
            putNullableString(serverTranscodeReasons)
            putNullableString(primaryTranscodeCause)
            putNullableString(transcodeCauses)
        }
    }

    fun isDirectPlay(): Boolean {
        val normalized = streamDecision.trim().lowercase()
        return normalized == "direct_play" || normalized == "directplay"
    }

    fun toStreamTechRecord(): StreamTechRecord =
        StreamTechRecord(
            streamDecision = streamDecision,
            videoDecision = videoDecision,
            audioDecision = audioDecision,
            hwTranscode = hwTranscode,
            videoCodec = videoCodec,
            audioCodec = audioCodec,
            videoResolution = videoResolution,
            transcodeVideoCodec = transcodeVideoCodec,
            transcodeAudioCodec = transcodeAudioCodec,
            container = container,
            transcodeContainer = transcodeContainer,
            subtitleDecision = subtitleDecision,
            subtitleCodec = subtitleCodec,
            transcodeVideoResolution = transcodeVideoResolution,
            audioChannels = audioChannels,
            transcodeAudioChannels = transcodeAudioChannels,
            hdrToneMapped = hdrToneMapped,
            serverTranscodeReasons = serverTranscodeReasons,
        )

    companion object {
        fun fromRecord(record: PlaybackHistoryRecord): HistoryStreamProfileDimKey =
            HistoryStreamProfileDimKey(
                mediaType = record.media.mediaType,
                streamDecision = record.streamTech.streamDecision,
                videoDecision = record.streamTech.videoDecision,
                audioDecision = record.streamTech.audioDecision,
                hwTranscode = record.streamTech.hwTranscode,
                videoCodec = record.streamTech.videoCodec,
                audioCodec = record.streamTech.audioCodec,
                videoResolution = record.streamTech.videoResolution,
                transcodeVideoCodec = record.streamTech.transcodeVideoCodec,
                transcodeAudioCodec = record.streamTech.transcodeAudioCodec,
                transcodeVideoResolution = record.streamTech.transcodeVideoResolution,
                container = record.streamTech.container,
                transcodeContainer = record.streamTech.transcodeContainer,
                subtitleDecision = record.streamTech.subtitleDecision,
                subtitleCodec = record.streamTech.subtitleCodec,
                audioChannels = record.streamTech.audioChannels,
                transcodeAudioChannels = record.streamTech.transcodeAudioChannels,
                hdrToneMapped = record.streamTech.hdrToneMapped,
                serverTranscodeReasons = record.streamTech.serverTranscodeReasons,
                primaryTranscodeCause = record.primaryTranscodeCause,
                transcodeCauses = record.transcodeCauses,
            )
    }
}

internal data class HistoryStreamProfileDimRow(
    val id: Int,
    val fingerprint: String,
    val key: HistoryStreamProfileDimKey,
) {
    fun toClientStatsRow(device: HistoryDeviceDimRow): ClientStatsRow =
        ClientStatsRow(
            watchedDurationSec = 0,
            streamDecision = key.streamDecision,
            videoDecision = key.videoDecision,
            audioDecision = key.audioDecision,
            subtitleDecision = key.subtitleDecision,
            videoCodec = key.videoCodec,
            audioCodec = key.audioCodec,
            transcodeVideoCodec = key.transcodeVideoCodec,
            transcodeAudioCodec = key.transcodeAudioCodec,
            container = key.container,
            transcodeContainer = key.transcodeContainer,
            playerProduct = device.playerProduct,
            playerName = device.playerName,
            playerPlatform = device.playerPlatform,
            mediaType = key.mediaType,
        )

    fun toTranscodeCauseStatsRow(device: HistoryDeviceDimRow): TranscodeCauseStatsRow =
        TranscodeCauseStatsRow(
            streamDecision = key.streamDecision,
            videoDecision = key.videoDecision,
            audioDecision = key.audioDecision,
            hwTranscode = key.hwTranscode,
            mediaType = key.mediaType,
            subtitleDecision = key.subtitleDecision,
            subtitleCodec = key.subtitleCodec,
            videoCodec = key.videoCodec,
            transcodeVideoCodec = key.transcodeVideoCodec,
            videoResolution = key.videoResolution,
            transcodeVideoResolution = key.transcodeVideoResolution,
            audioCodec = key.audioCodec,
            transcodeAudioCodec = key.transcodeAudioCodec,
            audioChannels = key.audioChannels,
            transcodeAudioChannels = key.transcodeAudioChannels,
            container = key.container,
            transcodeContainer = key.transcodeContainer,
            hdrToneMapped = key.hdrToneMapped,
            serverTranscodeReasons = key.serverTranscodeReasons,
            primaryTranscodeCause = key.primaryTranscodeCause,
            transcodeCauses = key.transcodeCauses,
            playerProduct = device.playerProduct,
            playerName = device.playerName,
            playerPlatform = device.playerPlatform,
        )

    fun resolvedTranscodeCauses(): List<TranscodeCause> =
        if (!key.transcodeCauses.isNullOrBlank()) {
            TranscodeCauseClassifier.parsePersistedCauses(key.transcodeCauses)
        } else {
            TranscodeCauseClassifier.classify(key.toStreamTechRecord(), key.mediaType).causes
        }
}

internal data class HistoryMediaDimKey(
    val serverId: String,
    val ratingKey: String,
    val mediaType: String,
    val title: String,
    val parentTitle: String?,
    val grandparentTitle: String?,
    val parentIndex: Int?,
    val mediaIndex: Int?,
    val year: Int?,
    val thumbPath: String?,
    val librarySectionKey: String?,
    val durationMs: Long,
) {
    val fingerprint: String by lazy {
        sha256Fingerprint {
            putString(serverId)
            putString(ratingKey)
            putString(mediaType)
            putString(title)
            putNullableString(parentTitle)
            putNullableString(grandparentTitle)
            putNullableInt(parentIndex)
            putNullableInt(mediaIndex)
            putNullableInt(year)
            putNullableString(thumbPath)
            putNullableString(librarySectionKey)
            putLong(durationMs)
        }
    }

    companion object {
        fun fromMedia(
            serverId: String,
            media: MediaMetadataRecord,
        ): HistoryMediaDimKey =
            HistoryMediaDimKey(
                serverId = serverId,
                ratingKey = media.ratingKey,
                mediaType = media.mediaType,
                title = media.title,
                parentTitle = media.parentTitle,
                grandparentTitle = media.grandparentTitle,
                parentIndex = media.parentIndex,
                mediaIndex = media.mediaIndex,
                year = media.year,
                thumbPath = media.thumbPath,
                librarySectionKey = media.librarySectionKey,
                durationMs = media.durationMs,
            )
    }
}

internal data class PendingDimensionCacheUpdates(
    val devices: List<HistoryDeviceDimRow> = emptyList(),
    val profiles: List<HistoryStreamProfileDimRow> = emptyList(),
) {
    val isEmpty: Boolean
        get() = devices.isEmpty() && profiles.isEmpty()
}

internal data class ResolvedRecordDimensions(
    val deviceDimId: Int,
    val streamProfileDimId: Int,
    val mediaDimId: Long,
    val mediaEntityId: Long?,
    val pendingUpdates: PendingDimensionCacheUpdates,
)

internal data class ResolvedMergeDimensions(
    val deviceDimId: Int,
    val streamProfileDimId: Int,
    val pendingUpdates: PendingDimensionCacheUpdates,
)

internal data class ResolvedBatchRecord(
    val record: PlaybackHistoryRecord,
    val deviceDimId: Int,
    val streamProfileDimId: Int,
    val mediaDimId: Long,
    val mediaEntityId: Long?,
)

internal data class ResolvedBatchDimensions(
    val records: List<ResolvedBatchRecord>,
    val pendingUpdates: PendingDimensionCacheUpdates,
)

private class BoundedDimensionCache<V>(
    private val maxEntries: Int,
    private val idOf: (V) -> Int,
    private val fingerprintOf: (V) -> String,
) {
    private val lock = Any()
    private val idByFingerprint = HashMap<String, Int>()
    private val byId =
        object : LinkedHashMap<Int, V>(LRU_INITIAL_CAPACITY, LRU_LOAD_FACTOR, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, V>): Boolean {
                if (size > maxEntries) {
                    idByFingerprint.remove(fingerprintOf(eldest.value), eldest.key)
                    return true
                }
                return false
            }
        }

    fun getById(id: Int): V? = synchronized(lock) { byId[id] }

    fun getIdByFingerprint(fingerprint: String): Int? =
        synchronized(lock) {
            val id = idByFingerprint[fingerprint] ?: return null
            if (byId[id] == null) {
                idByFingerprint.remove(fingerprint, id)
                return null
            }
            id
        }

    fun put(
        value: V,
        indexFingerprint: Boolean,
    ) {
        if (maxEntries <= 0) return
        synchronized(lock) {
            val id = idOf(value)
            val fp = fingerprintOf(value)
            val prev = byId.put(id, value)
            if (prev != null) {
                val prevFp = fingerprintOf(prev)
                if (prevFp != fp) {
                    idByFingerprint.remove(prevFp, id)
                }
            }
            if (indexFingerprint) {
                idByFingerprint[fp] = id
            }
        }
    }

    fun size(): Int = synchronized(lock) { byId.size }

    fun fingerprintSize(): Int = synchronized(lock) { idByFingerprint.size }
}

/**
 * Content-addressed dimension lookup and write-through cache for [HistoryDeviceDimTable] and
 * [HistoryStreamProfileDimTable].
 *
 * Write-side fingerprint -> id entries are only promoted into the in-memory cache via [cacheCommitted]
 * after the enclosing transaction commits so rolled-back transactions can never poison FK lookups.
 * Dimension rows are immutable once inserted; read-side misses always fall back to the database so
 * multi-replica deployments stay consistent across pods, and in-memory maps are strictly LRU-bounded
 * to protect container heap under high-cardinality device or stream-profile churn.
 */
class HistoryDimensionStore(
    maxDeviceCacheEntries: Int = DEFAULT_MAX_DIMENSION_CACHE_ENTRIES,
    maxProfileCacheEntries: Int = DEFAULT_MAX_DIMENSION_CACHE_ENTRIES,
) {
    private val deviceCache =
        BoundedDimensionCache<HistoryDeviceDimRow>(
            maxEntries = maxDeviceCacheEntries,
            idOf = { it.id },
            fingerprintOf = { it.fingerprint },
        )
    private val profileCache =
        BoundedDimensionCache<HistoryStreamProfileDimRow>(
            maxEntries = maxProfileCacheEntries,
            idOf = { it.id },
            fingerprintOf = { it.fingerprint },
        )

    internal fun cachedDeviceCount(): Int = deviceCache.size()

    internal fun cachedDeviceFingerprintCount(): Int = deviceCache.fingerprintSize()

    internal fun cachedProfileCount(): Int = profileCache.size()

    internal fun cachedProfileFingerprintCount(): Int = profileCache.fingerprintSize()

    internal fun cacheCommitted(updates: PendingDimensionCacheUpdates) {
        for (device in updates.devices) {
            deviceCache.put(device, indexFingerprint = true)
        }
        for (profile in updates.profiles) {
            profileCache.put(profile, indexFingerprint = true)
        }
    }

    internal fun resolveForRecord(record: PlaybackHistoryRecord): ResolvedRecordDimensions {
        val deviceKey = HistoryDeviceDimKey.fromPlayer(record.player)
        val profileKey = HistoryStreamProfileDimKey.fromRecord(record)
        val mediaKey = HistoryMediaDimKey.fromMedia(record.serverId, record.media)
        val (deviceIds, pendingDevices) = resolveDeviceIds(listOf(deviceKey))
        val (profileIds, pendingProfiles) = resolveStreamProfileIds(listOf(profileKey))
        val mediaIds = resolveMediaIdsWithEntities(listOf(mediaKey to record.media))
        val (mediaDimId, mediaEntityId) = mediaIds.getValue(mediaKey.fingerprint)
        return ResolvedRecordDimensions(
            deviceDimId = deviceIds.getValue(deviceKey.fingerprint),
            streamProfileDimId = profileIds.getValue(profileKey.fingerprint),
            mediaDimId = mediaDimId,
            mediaEntityId = mediaEntityId,
            pendingUpdates = PendingDimensionCacheUpdates(devices = pendingDevices, profiles = pendingProfiles),
        )
    }

    internal fun resolveForMerge(record: PlaybackHistoryRecord): ResolvedMergeDimensions {
        val deviceKey = HistoryDeviceDimKey.fromPlayer(record.player)
        val profileKey = HistoryStreamProfileDimKey.fromRecord(record)
        val (deviceIds, pendingDevices) = resolveDeviceIds(listOf(deviceKey))
        val (profileIds, pendingProfiles) = resolveStreamProfileIds(listOf(profileKey))
        return ResolvedMergeDimensions(
            deviceDimId = deviceIds.getValue(deviceKey.fingerprint),
            streamProfileDimId = profileIds.getValue(profileKey.fingerprint),
            pendingUpdates = PendingDimensionCacheUpdates(devices = pendingDevices, profiles = pendingProfiles),
        )
    }

    internal fun resolveForRecords(records: List<PlaybackHistoryRecord>): ResolvedBatchDimensions {
        val deviceKeys = records.map { HistoryDeviceDimKey.fromPlayer(it.player) }
        val profileKeys = records.map { HistoryStreamProfileDimKey.fromRecord(it) }
        val mediaKeyPairs = records.map { HistoryMediaDimKey.fromMedia(it.serverId, it.media) to it.media }
        val (deviceIds, pendingDevices) = resolveDeviceIds(deviceKeys)
        val (profileIds, pendingProfiles) = resolveStreamProfileIds(profileKeys)
        val mediaIds = resolveMediaIdsWithEntities(mediaKeyPairs)
        val resolvedRecords =
            records.indices.map { i ->
                val (mediaDimId, mediaEntityId) = mediaIds.getValue(mediaKeyPairs[i].first.fingerprint)
                ResolvedBatchRecord(
                    record = records[i],
                    deviceDimId = deviceIds.getValue(deviceKeys[i].fingerprint),
                    streamProfileDimId = profileIds.getValue(profileKeys[i].fingerprint),
                    mediaDimId = mediaDimId,
                    mediaEntityId = mediaEntityId,
                )
            }
        return ResolvedBatchDimensions(
            records = resolvedRecords,
            pendingUpdates = PendingDimensionCacheUpdates(devices = pendingDevices, profiles = pendingProfiles),
        )
    }

    /**
     * Resolves or inserts [HistoryMediaDimTable] IDs directly against the database without a write-side
     * in-memory cache so server `ON DELETE CASCADE` and high-cardinality libraries (50k–100k+ items)
     * never hold stale foreign keys or bloat JVM heap.
     */
    internal fun resolveMediaIds(keys: Collection<HistoryMediaDimKey>): Map<String, Long> =
        resolveMediaIdsWithEntities(keys.map { it to null }).mapValues { (_, pair) -> pair.first }

    private fun mergeDimensionMediaMetadata(
        existing: MediaMetadataRecord?,
        incoming: MediaMetadataRecord?,
    ): MediaMetadataRecord? {
        if (incoming == null) return existing
        if (existing == null) return incoming
        val mergedProvider = existing.providerGuid ?: incoming.providerGuid
        val mergedGrandparent = existing.grandparentProviderGuid ?: incoming.grandparentProviderGuid
        if (mergedProvider == existing.providerGuid && mergedGrandparent == existing.grandparentProviderGuid) {
            return existing
        }
        return existing.copy(
            providerGuid = mergedProvider,
            grandparentProviderGuid = mergedGrandparent,
        )
    }

    internal fun resolveMediaIdsWithEntities(
        keyMediaPairs: Collection<Pair<HistoryMediaDimKey, MediaMetadataRecord?>>,
    ): Map<String, Pair<Long, Long?>> {
        val uniqueByFp = LinkedHashMap<String, Pair<HistoryMediaDimKey, MediaMetadataRecord?>>(keyMediaPairs.size)
        for (pair in keyMediaPairs) {
            val fp = pair.first.fingerprint
            val existing = uniqueByFp[fp]
            if (existing == null) {
                uniqueByFp[fp] = pair
            } else {
                val mergedMedia = mergeDimensionMediaMetadata(existing.second, pair.second)
                if (mergedMedia !== existing.second) {
                    uniqueByFp[fp] = existing.first to mergedMedia
                }
            }
        }
        if (uniqueByFp.isEmpty()) {
            return emptyMap()
        }

        val resolved = HashMap<String, Pair<Long, Long?>>(uniqueByFp.size)
        val remaining = LinkedHashMap(uniqueByFp)
        val existingMissingEntity = ArrayList<Pair<Long, Pair<HistoryMediaDimKey, MediaMetadataRecord?>>>()

        fetchMediaDimsByFingerprints(remaining.keys).forEach { (fp, dimAndEntity) ->
            val pair = remaining.remove(fp)
            if (dimAndEntity.second == null && pair != null) {
                existingMissingEntity += dimAndEntity.first to pair
            } else {
                resolved[fp] = dimAndEntity
            }
        }

        val inputsForGraph = ArrayList<HistoryMediaEntityInput>(remaining.size + existingMissingEntity.size)
        for ((_, pair) in remaining) {
            inputsForGraph += HistoryMediaEntityInput.fromDimKey(pair.first, pair.second)
        }
        for ((_, pair) in existingMissingEntity) {
            inputsForGraph += HistoryMediaEntityInput.fromDimKey(pair.first, pair.second)
        }
        val entityIdsByFp =
            if (inputsForGraph.isNotEmpty()) {
                val jdbc = TransactionManager.current().jdbcConnection()
                MediaGraphStore.resolveEntitiesForHistoryMedia(jdbc, inputsForGraph)
            } else {
                emptyMap()
            }

        for ((dimId, pair) in existingMissingEntity) {
            val fp = pair.first.fingerprint
            val entityId = entityIdsByFp[fp]
            if (entityId != null) {
                HistoryMediaDimTable.update({ HistoryMediaDimTable.id eq dimId }) {
                    it[mediaEntityId] = entityId
                }
            }
            resolved[fp] = dimId to entityId
        }

        if (remaining.isNotEmpty()) {
            for (chunk in remaining.values.chunked(DIM_QUERY_CHUNK_SIZE)) {
                HistoryMediaDimTable.batchInsert(
                    data = chunk,
                    ignore = true,
                    shouldReturnGeneratedValues = false,
                ) { (key, _) ->
                    this[HistoryMediaDimTable.serverId] = key.serverId
                    this[HistoryMediaDimTable.fingerprint] = key.fingerprint
                    this[HistoryMediaDimTable.ratingKey] = key.ratingKey
                    this[HistoryMediaDimTable.mediaType] = key.mediaType
                    this[HistoryMediaDimTable.title] = key.title
                    this[HistoryMediaDimTable.parentTitle] = key.parentTitle
                    this[HistoryMediaDimTable.grandparentTitle] = key.grandparentTitle
                    this[HistoryMediaDimTable.parentIndex] = key.parentIndex
                    this[HistoryMediaDimTable.mediaIndex] = key.mediaIndex
                    this[HistoryMediaDimTable.year] = key.year
                    this[HistoryMediaDimTable.thumbPath] = key.thumbPath
                    this[HistoryMediaDimTable.librarySectionKey] = key.librarySectionKey
                    this[HistoryMediaDimTable.durationMs] = key.durationMs
                    this[HistoryMediaDimTable.mediaEntityId] = entityIdsByFp[key.fingerprint]
                }
            }
            fetchMediaDimsByFingerprints(remaining.keys).forEach { (fp, dimAndEntity) ->
                resolved[fp] = dimAndEntity
            }
        }
        return resolved
    }

    internal fun resolveDeviceIds(keys: Collection<HistoryDeviceDimKey>): Pair<Map<String, Int>, List<HistoryDeviceDimRow>> {
        val uniqueByFp = LinkedHashMap<String, HistoryDeviceDimKey>(keys.size)
        val resolved = HashMap<String, Int>(keys.size)
        for (key in keys) {
            val fp = key.fingerprint
            val cached = deviceCache.getIdByFingerprint(fp)
            if (cached != null) {
                resolved[fp] = cached
            } else {
                uniqueByFp.putIfAbsent(fp, key)
            }
        }
        if (uniqueByFp.isEmpty()) {
            return resolved to emptyList()
        }

        val pending = ArrayList<HistoryDeviceDimRow>(uniqueByFp.size)
        val remaining = LinkedHashMap(uniqueByFp)
        fetchDevicesByFingerprints(remaining.keys).forEach { row ->
            resolved[row.fingerprint] = row.id
            pending += row
            remaining.remove(row.fingerprint)
        }

        if (remaining.isNotEmpty()) {
            for (chunk in remaining.values.chunked(DIM_QUERY_CHUNK_SIZE)) {
                HistoryDeviceDimTable.batchInsert(
                    data = chunk,
                    ignore = true,
                    shouldReturnGeneratedValues = false,
                ) { key ->
                    this[HistoryDeviceDimTable.fingerprint] = key.fingerprint
                    this[HistoryDeviceDimTable.playerName] = key.playerName
                    this[HistoryDeviceDimTable.playerProduct] = key.playerProduct
                    this[HistoryDeviceDimTable.playerPlatform] = key.playerPlatform
                    this[HistoryDeviceDimTable.normalizedPlatform] = key.normalizedPlatform
                    this[HistoryDeviceDimTable.playerMachineId] = key.playerMachineId
                }
            }
            fetchDevicesByFingerprints(remaining.keys).forEach { row ->
                resolved[row.fingerprint] = row.id
                pending += row
            }
        }
        return resolved to pending
    }

    internal fun resolveStreamProfileIds(
        keys: Collection<HistoryStreamProfileDimKey>,
    ): Pair<Map<String, Int>, List<HistoryStreamProfileDimRow>> {
        val uniqueByFp = LinkedHashMap<String, HistoryStreamProfileDimKey>(keys.size)
        val resolved = HashMap<String, Int>(keys.size)
        for (key in keys) {
            val fp = key.fingerprint
            val cached = profileCache.getIdByFingerprint(fp)
            if (cached != null) {
                resolved[fp] = cached
            } else {
                uniqueByFp.putIfAbsent(fp, key)
            }
        }
        if (uniqueByFp.isEmpty()) {
            return resolved to emptyList()
        }

        val pending = ArrayList<HistoryStreamProfileDimRow>(uniqueByFp.size)
        val remaining = LinkedHashMap(uniqueByFp)
        fetchProfilesByFingerprints(remaining.keys).forEach { row ->
            resolved[row.fingerprint] = row.id
            pending += row
            remaining.remove(row.fingerprint)
        }

        if (remaining.isNotEmpty()) {
            for (chunk in remaining.values.chunked(DIM_QUERY_CHUNK_SIZE)) {
                HistoryStreamProfileDimTable.batchInsert(
                    data = chunk,
                    ignore = true,
                    shouldReturnGeneratedValues = false,
                ) { key ->
                    this[HistoryStreamProfileDimTable.fingerprint] = key.fingerprint
                    this[HistoryStreamProfileDimTable.mediaType] = key.mediaType
                    this[HistoryStreamProfileDimTable.streamDecision] = key.streamDecision
                    this[HistoryStreamProfileDimTable.videoDecision] = key.videoDecision
                    this[HistoryStreamProfileDimTable.audioDecision] = key.audioDecision
                    this[HistoryStreamProfileDimTable.hwTranscode] = key.hwTranscode
                    this[HistoryStreamProfileDimTable.videoCodec] = key.videoCodec
                    this[HistoryStreamProfileDimTable.audioCodec] = key.audioCodec
                    this[HistoryStreamProfileDimTable.videoResolution] = key.videoResolution
                    this[HistoryStreamProfileDimTable.transcodeVideoCodec] = key.transcodeVideoCodec
                    this[HistoryStreamProfileDimTable.transcodeAudioCodec] = key.transcodeAudioCodec
                    this[HistoryStreamProfileDimTable.transcodeVideoResolution] = key.transcodeVideoResolution
                    this[HistoryStreamProfileDimTable.container] = key.container
                    this[HistoryStreamProfileDimTable.transcodeContainer] = key.transcodeContainer
                    this[HistoryStreamProfileDimTable.subtitleDecision] = key.subtitleDecision
                    this[HistoryStreamProfileDimTable.subtitleCodec] = key.subtitleCodec
                    this[HistoryStreamProfileDimTable.audioChannels] = key.audioChannels
                    this[HistoryStreamProfileDimTable.transcodeAudioChannels] = key.transcodeAudioChannels
                    this[HistoryStreamProfileDimTable.hdrToneMapped] = key.hdrToneMapped
                    this[HistoryStreamProfileDimTable.serverTranscodeReasons] = key.serverTranscodeReasons
                    this[HistoryStreamProfileDimTable.primaryTranscodeCause] = key.primaryTranscodeCause
                    this[HistoryStreamProfileDimTable.transcodeCauses] = key.transcodeCauses
                }
            }
            fetchProfilesByFingerprints(remaining.keys).forEach { row ->
                resolved[row.fingerprint] = row.id
                pending += row
            }
        }
        return resolved to pending
    }

    internal fun loadDevicesByIds(ids: Set<Int>): Map<Int, HistoryDeviceDimRow> {
        if (ids.isEmpty()) return emptyMap()
        val result = HashMap<Int, HistoryDeviceDimRow>(ids.size)
        val missing = ArrayList<Int>()
        for (id in ids) {
            val cached = deviceCache.getById(id)
            if (cached != null) {
                result[id] = cached
            } else {
                missing += id
            }
        }
        for (chunk in missing.chunked(DIM_QUERY_CHUNK_SIZE)) {
            HistoryDeviceDimTable
                .selectAll()
                .where { HistoryDeviceDimTable.id inList chunk }
                .forEach { row ->
                    val mapped = row.toHistoryDeviceDimRow()
                    deviceCache.put(mapped, indexFingerprint = false)
                    result[mapped.id] = mapped
                }
        }
        return result
    }

    internal fun loadStreamProfilesByIds(ids: Set<Int>): Map<Int, HistoryStreamProfileDimRow> {
        if (ids.isEmpty()) return emptyMap()
        val result = HashMap<Int, HistoryStreamProfileDimRow>(ids.size)
        val missing = ArrayList<Int>()
        for (id in ids) {
            val cached = profileCache.getById(id)
            if (cached != null) {
                result[id] = cached
            } else {
                missing += id
            }
        }
        for (chunk in missing.chunked(DIM_QUERY_CHUNK_SIZE)) {
            HistoryStreamProfileDimTable
                .selectAll()
                .where { HistoryStreamProfileDimTable.id inList chunk }
                .forEach { row ->
                    val mapped = row.toHistoryStreamProfileDimRow()
                    profileCache.put(mapped, indexFingerprint = false)
                    result[mapped.id] = mapped
                }
        }
        return result
    }

    internal fun findMatchingDeviceIds(
        playerSets: List<Set<String>>,
        platformSets: List<Set<String>>,
    ): List<Int> {
        val requiredPlatforms =
            if (platformSets.isNotEmpty()) {
                platformSets.reduce { acc, next -> acc.intersect(next) }
            } else {
                null
            }
        if (requiredPlatforms != null && requiredPlatforms.isEmpty()) return emptyList()

        val requiredPlayers =
            if (playerSets.isNotEmpty()) {
                playerSets.reduce { acc, next -> acc.intersect(next) }
            } else {
                null
            }
        if (requiredPlayers != null && requiredPlayers.isEmpty()) return emptyList()

        val pushPlatformSql =
            requiredPlatforms != null &&
                requiredPlatforms.all { platform -> platform.all { ch -> ch.code <= ASCII_MAX_CODE } }
        val query =
            if (pushPlatformSql) {
                HistoryDeviceDimTable
                    .selectAll()
                    .where { HistoryDeviceDimTable.normalizedPlatform.lowerCase() inList requiredPlatforms.toList() }
            } else {
                HistoryDeviceDimTable.selectAll()
            }

        val matching = ArrayList<Int>()
        query.forEach { resultRow ->
            val row = resultRow.toHistoryDeviceDimRow()
            if (requiredPlayers != null) {
                val player = row.normalizedPlayerKey().lowercase()
                if (player !in requiredPlayers) return@forEach
            }
            if (requiredPlatforms != null && !pushPlatformSql) {
                val platform = row.normalizedPlatform.lowercase()
                if (platform !in requiredPlatforms) return@forEach
            }
            deviceCache.put(row, indexFingerprint = false)
            matching += row.id
        }
        return matching
    }

    internal fun findMatchingStreamProfileIds(causeSets: List<Set<TranscodeCause>>): List<Int> {
        val matching = ArrayList<Int>()
        HistoryStreamProfileDimTable.selectAll().forEach { resultRow ->
            val row = resultRow.toHistoryStreamProfileDimRow()
            if (row.key.isDirectPlay()) return@forEach
            val actual = row.resolvedTranscodeCauses()
            if (causeSets.all { expected -> actual.any { it in expected } }) {
                profileCache.put(row, indexFingerprint = false)
                matching += row.id
            }
        }
        return matching
    }

    internal fun findDeviceIdsByMachineId(playerMachineId: String?): List<Int> {
        val predicate =
            if (playerMachineId == null) {
                HistoryDeviceDimTable.playerMachineId.isNull()
            } else {
                HistoryDeviceDimTable.playerMachineId eq playerMachineId
            }
        return HistoryDeviceDimTable
            .select(HistoryDeviceDimTable.id)
            .where { predicate }
            .map { it[HistoryDeviceDimTable.id] }
    }

    internal fun findStreamProfileIdsForDecisions(decisionGroups: List<Set<String>>): List<Int> {
        if (decisionGroups.isEmpty()) return emptyList()
        val requiredRawDecisions = intersectRawStreamDecisions(decisionGroups)
        if (requiredRawDecisions != null && requiredRawDecisions.isEmpty()) return emptyList()

        val query =
            if (requiredRawDecisions != null) {
                HistoryStreamProfileDimTable
                    .selectAll()
                    .where { HistoryStreamProfileDimTable.streamDecision inList requiredRawDecisions.toList() }
            } else {
                HistoryStreamProfileDimTable.selectAll()
            }

        val matching = ArrayList<Int>()
        query.forEach { resultRow ->
            val row = resultRow.toHistoryStreamProfileDimRow()
            val matchesAll = decisionGroups.all { group -> group.any { matchesStreamDecisionFilter(row.key, it) } }
            if (matchesAll) {
                profileCache.put(row, indexFingerprint = false)
                matching += row.id
            }
        }
        return matching
    }

    internal fun findMediaIdsByExactGrandparentTitle(
        serverId: String,
        grandparentTitle: String,
        limitPlusOne: Int,
    ): List<Long> =
        HistoryMediaDimTable
            .select(HistoryMediaDimTable.id)
            .where {
                (HistoryMediaDimTable.serverId eq serverId) and
                    HistoryMediaDimTable.grandparentTitle.isNotNull() and
                    (HistoryMediaDimTable.grandparentTitle eq grandparentTitle)
            }.limit(limitPlusOne)
            .map { it[HistoryMediaDimTable.id] }

    internal fun findMatchingMediaIdsForSearch(
        filter: HistoryFilter,
        queryText: String,
        limitPlusOne: Int,
        useSqliteFts5: Boolean = false,
    ): List<Long> {
        var dimCond: Op<Boolean> = buildMediaDimSearchCondition(queryText = queryText, useSqliteFts5 = useSqliteFts5)
        filter.serverId?.let { dimCond = dimCond and (HistoryMediaDimTable.serverId eq it) }
        filter.mediaType?.let { dimCond = dimCond and (HistoryMediaDimTable.mediaType eq it) }
        filter.mediaTypes?.takeIf { it.isNotEmpty() }?.let { dimCond = dimCond and (HistoryMediaDimTable.mediaType inList it) }
        filter.librarySectionKey?.let { dimCond = dimCond and (HistoryMediaDimTable.librarySectionKey eq it) }
        filter.librarySectionKeys
            ?.takeIf { it.isNotEmpty() }
            ?.let { dimCond = dimCond and (HistoryMediaDimTable.librarySectionKey inList it) }
        filter.ratingKeys?.takeIf { it.isNotEmpty() }?.let { keys ->
            val chunks = keys.chunked(DIM_QUERY_CHUNK_SIZE)
            val keyCond =
                if (chunks.size == 1) {
                    HistoryMediaDimTable.ratingKey inList chunks.first()
                } else {
                    chunks
                        .map<List<String>, Op<Boolean>> { HistoryMediaDimTable.ratingKey inList it }
                        .reduce { acc, next -> acc or next }
                }
            dimCond = dimCond and keyCond
        }
        return HistoryMediaDimTable
            .select(HistoryMediaDimTable.id)
            .where { dimCond }
            .limit(limitPlusOne)
            .map { it[HistoryMediaDimTable.id] }
    }

    internal fun findMediaIdsByRatingKey(
        ratingKey: String,
        serverId: String?,
        limitPlusOne: Int,
    ): List<Long> {
        var condition: Op<Boolean> = HistoryMediaDimTable.ratingKey eq ratingKey
        if (serverId != null) {
            condition = condition and (HistoryMediaDimTable.serverId eq serverId)
        }
        return HistoryMediaDimTable
            .select(HistoryMediaDimTable.id)
            .where { condition }
            .limit(limitPlusOne)
            .map { it[HistoryMediaDimTable.id] }
    }

    internal fun findMediaIdsBySeriesTitle(
        seriesTitle: String,
        serverId: String?,
        limitPlusOne: Int,
    ): List<Long> {
        var condition: Op<Boolean> =
            (HistoryMediaDimTable.mediaType eq "episode") and
                HistoryMediaDimTable.grandparentTitle.isNotNull() and
                (HistoryMediaDimTable.grandparentTitle.lowerCase() eq seriesTitle.lowercase())
        if (serverId != null) {
            condition = condition and (HistoryMediaDimTable.serverId eq serverId)
        }
        return HistoryMediaDimTable
            .select(HistoryMediaDimTable.id)
            .where { condition }
            .limit(limitPlusOne)
            .map { it[HistoryMediaDimTable.id] }
    }

    internal fun findMediaIdsForCriteria(
        criteria: MediaPlayMatchCriteria,
        serverId: String?,
        limitPlusOne: Int,
    ): List<Long>? {
        val basePredicate = buildMediaDimMatchPredicate(criteria) ?: return null
        val condition =
            if (serverId != null) {
                basePredicate and (HistoryMediaDimTable.serverId eq serverId)
            } else {
                basePredicate
            }
        return HistoryMediaDimTable
            .select(HistoryMediaDimTable.id)
            .where { condition }
            .limit(limitPlusOne)
            .map { it[HistoryMediaDimTable.id] }
    }

    private fun fetchMediaDimsByFingerprints(fingerprints: Collection<String>): List<Pair<String, Pair<Long, Long?>>> {
        val rows = ArrayList<Pair<String, Pair<Long, Long?>>>(fingerprints.size)
        for (chunk in fingerprints.chunked(DIM_QUERY_CHUNK_SIZE)) {
            HistoryMediaDimTable
                .select(HistoryMediaDimTable.fingerprint, HistoryMediaDimTable.id, HistoryMediaDimTable.mediaEntityId)
                .where { HistoryMediaDimTable.fingerprint inList chunk }
                .forEach {
                    rows +=
                        it[HistoryMediaDimTable.fingerprint] to
                            (it[HistoryMediaDimTable.id] to it[HistoryMediaDimTable.mediaEntityId])
                }
        }
        return rows
    }

    private fun fetchDevicesByFingerprints(fingerprints: Collection<String>): List<HistoryDeviceDimRow> {
        val rows = ArrayList<HistoryDeviceDimRow>(fingerprints.size)
        for (chunk in fingerprints.chunked(DIM_QUERY_CHUNK_SIZE)) {
            HistoryDeviceDimTable
                .selectAll()
                .where { HistoryDeviceDimTable.fingerprint inList chunk }
                .forEach { rows += it.toHistoryDeviceDimRow() }
        }
        return rows
    }

    private fun fetchProfilesByFingerprints(fingerprints: Collection<String>): List<HistoryStreamProfileDimRow> {
        val rows = ArrayList<HistoryStreamProfileDimRow>(fingerprints.size)
        for (chunk in fingerprints.chunked(DIM_QUERY_CHUNK_SIZE)) {
            HistoryStreamProfileDimTable
                .selectAll()
                .where { HistoryStreamProfileDimTable.fingerprint inList chunk }
                .forEach { rows += it.toHistoryStreamProfileDimRow() }
        }
        return rows
    }
}

private fun ResultRow.toHistoryDeviceDimRow(): HistoryDeviceDimRow =
    HistoryDeviceDimRow(
        id = this[HistoryDeviceDimTable.id],
        fingerprint = this[HistoryDeviceDimTable.fingerprint],
        playerName = this[HistoryDeviceDimTable.playerName],
        playerProduct = this[HistoryDeviceDimTable.playerProduct],
        playerPlatform = this[HistoryDeviceDimTable.playerPlatform],
        normalizedPlatform = this[HistoryDeviceDimTable.normalizedPlatform],
        playerMachineId = this[HistoryDeviceDimTable.playerMachineId],
    )

private fun ResultRow.toHistoryStreamProfileDimRow(): HistoryStreamProfileDimRow =
    HistoryStreamProfileDimRow(
        id = this[HistoryStreamProfileDimTable.id],
        fingerprint = this[HistoryStreamProfileDimTable.fingerprint],
        key =
            HistoryStreamProfileDimKey(
                mediaType = this[HistoryStreamProfileDimTable.mediaType],
                streamDecision = this[HistoryStreamProfileDimTable.streamDecision],
                videoDecision = this[HistoryStreamProfileDimTable.videoDecision],
                audioDecision = this[HistoryStreamProfileDimTable.audioDecision],
                hwTranscode = this[HistoryStreamProfileDimTable.hwTranscode],
                videoCodec = this[HistoryStreamProfileDimTable.videoCodec],
                audioCodec = this[HistoryStreamProfileDimTable.audioCodec],
                videoResolution = this[HistoryStreamProfileDimTable.videoResolution],
                transcodeVideoCodec = this[HistoryStreamProfileDimTable.transcodeVideoCodec],
                transcodeAudioCodec = this[HistoryStreamProfileDimTable.transcodeAudioCodec],
                transcodeVideoResolution = this[HistoryStreamProfileDimTable.transcodeVideoResolution],
                container = this[HistoryStreamProfileDimTable.container],
                transcodeContainer = this[HistoryStreamProfileDimTable.transcodeContainer],
                subtitleDecision = this[HistoryStreamProfileDimTable.subtitleDecision],
                subtitleCodec = this[HistoryStreamProfileDimTable.subtitleCodec],
                audioChannels = this[HistoryStreamProfileDimTable.audioChannels],
                transcodeAudioChannels = this[HistoryStreamProfileDimTable.transcodeAudioChannels],
                hdrToneMapped = this[HistoryStreamProfileDimTable.hdrToneMapped],
                serverTranscodeReasons = this[HistoryStreamProfileDimTable.serverTranscodeReasons],
                primaryTranscodeCause = this[HistoryStreamProfileDimTable.primaryTranscodeCause],
                transcodeCauses = this[HistoryStreamProfileDimTable.transcodeCauses],
            ),
    )

private class FingerprintHasher {
    private val digest = MessageDigest.getInstance("SHA-256")
    private val intBuf = ByteBuffer.allocate(INT_BYTES)
    private val longBuf = ByteBuffer.allocate(LONG_BYTES)

    fun putString(value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        putIntRaw(bytes.size)
        digest.update(bytes)
    }

    fun putNullableString(value: String?) {
        if (value == null) {
            digest.update(0.toByte())
        } else {
            digest.update(1.toByte())
            putString(value)
        }
    }

    fun putBoolean(value: Boolean) {
        digest.update(if (value) 1.toByte() else 0.toByte())
    }

    fun putNullableInt(value: Int?) {
        if (value == null) {
            digest.update(0.toByte())
        } else {
            digest.update(1.toByte())
            putIntRaw(value)
        }
    }

    fun putLong(value: Long) {
        longBuf.clear()
        longBuf.putLong(value)
        digest.update(longBuf.array(), 0, LONG_BYTES)
    }

    fun finishHex(): String {
        val bytes = digest.digest()
        val chars = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and HEX_MASK
            chars[i * 2] = HEX_CHARS[v ushr HEX_SHIFT]
            chars[i * 2 + 1] = HEX_CHARS[v and HEX_LOW_MASK]
        }
        return String(chars)
    }

    private fun putIntRaw(value: Int) {
        intBuf.clear()
        intBuf.putInt(value)
        digest.update(intBuf.array(), 0, INT_BYTES)
    }
}

private fun intersectRawStreamDecisions(decisionGroups: List<Set<String>>): Set<String>? {
    var allowed: Set<String>? = null
    for (group in decisionGroups) {
        val groupRaw = LinkedHashSet<String>()
        for (decision in group) {
            when (decision.trim().lowercase()) {
                "direct_stream" -> {
                    groupRaw += "direct_stream"
                    groupRaw += "transcode"
                }
                "audio_transcode", "transcode", "hw_transcode", "sw_transcode" -> groupRaw += "transcode"
                else -> groupRaw += decision
            }
        }
        allowed = if (allowed == null) groupRaw else allowed.intersect(groupRaw)
    }
    return allowed
}

private fun matchesStreamDecisionFilter(
    key: HistoryStreamProfileDimKey,
    decision: String,
): Boolean {
    val videoDecLower = key.videoDecision?.lowercase()
    val audioDecLower = key.audioDecision?.lowercase()
    val mediaTypeLower = key.mediaType.lowercase()
    return when (decision.trim().lowercase()) {
        "direct_stream" -> {
            val videoCopiedOrNonTrackNull =
                (videoDecLower != null && videoDecLower in DIRECT_STREAM_VIDEO_COPY_VALUES) ||
                    (videoDecLower == null && mediaTypeLower != "track")
            val audioOnlyVideoDirectStream =
                key.streamDecision == "transcode" &&
                    audioDecLower == "transcode" &&
                    videoCopiedOrNonTrackNull
            key.streamDecision == "direct_stream" || audioOnlyVideoDirectStream
        }
        "audio_transcode" ->
            key.streamDecision == "transcode" &&
                mediaTypeLower == "track" &&
                (videoDecLower == null || videoDecLower != "transcode")
        "transcode" -> {
            val notVideoCopyAudioOnly =
                audioDecLower == null ||
                    audioDecLower != "transcode" ||
                    (videoDecLower != null && videoDecLower !in DIRECT_STREAM_VIDEO_COPY_VALUES) ||
                    (videoDecLower == null && mediaTypeLower == "track")
            key.streamDecision == "transcode" && notVideoCopyAudioOnly
        }
        "hw_transcode" ->
            classifyStreamDecision(
                streamDecision = key.streamDecision,
                videoDecision = key.videoDecision,
                audioDecision = key.audioDecision,
                hwTranscode = key.hwTranscode,
                mediaType = key.mediaType,
            ) == EffectiveStreamDecision.HW_TRANSCODE
        "sw_transcode" ->
            classifyStreamDecision(
                streamDecision = key.streamDecision,
                videoDecision = key.videoDecision,
                audioDecision = key.audioDecision,
                hwTranscode = key.hwTranscode,
                mediaType = key.mediaType,
            ) == EffectiveStreamDecision.SW_TRANSCODE
        else -> key.streamDecision == decision
    }
}

private val DIRECT_STREAM_VIDEO_COPY_VALUES = setOf("direct_play", "directplay", "direct_stream", "directstream", "copy")

private inline fun sha256Fingerprint(block: FingerprintHasher.() -> Unit): String =
    FingerprintHasher().apply(block).finishHex()

private fun buildMediaDimMatchPredicate(criteria: MediaPlayMatchCriteria): Op<Boolean>? =
    when (criteria) {
        is MediaPlayMatchCriteria.ExactItem ->
            criteria.ratingKey.trim().takeIf { it.isNotEmpty() }?.let { HistoryMediaDimTable.ratingKey eq it }
        is MediaPlayMatchCriteria.Show -> buildMediaDimShowPredicate(criteria)
        is MediaPlayMatchCriteria.Season -> buildMediaDimSeasonPredicate(criteria)
        is MediaPlayMatchCriteria.Album -> buildMediaDimAlbumPredicate(criteria)
        is MediaPlayMatchCriteria.Artist -> buildMediaDimArtistPredicate(criteria)
    }

private fun buildMediaDimShowPredicate(criteria: MediaPlayMatchCriteria.Show): Op<Boolean>? {
    val showKey = criteria.showRatingKey.trim().takeIf { it.isNotEmpty() }
    val seriesTitle = criteria.seriesTitle?.trim()?.takeIf { it.isNotEmpty() }
    val episodeMatch =
        listOfNotNull(
            showKey?.let(::mediaDimCachedGrandparentMatch),
            seriesTitle?.let {
                HistoryMediaDimTable.grandparentTitle.isNotNull() and
                    (HistoryMediaDimTable.grandparentTitle.lowerCase() eq it.lowercase())
            },
        ).reduceOrNull { acc, next -> acc or next }
    val childCondition = episodeMatch?.let { (HistoryMediaDimTable.mediaType eq "episode") and it }
    return listOfNotNull(
        showKey?.let { HistoryMediaDimTable.ratingKey eq it },
        childCondition,
    ).reduceOrNull { acc, next -> acc or next }
}

private fun buildMediaDimSeasonPredicate(criteria: MediaPlayMatchCriteria.Season): Op<Boolean>? {
    val seasonKey = criteria.seasonRatingKey.trim().takeIf { it.isNotEmpty() }
    val showKey = criteria.showRatingKey?.trim()?.takeIf { it.isNotEmpty() }
    val seriesTitle = criteria.seriesTitle?.trim()?.takeIf { it.isNotEmpty() }
    val seasonTitle = criteria.seasonTitle?.trim()?.takeIf { it.isNotEmpty() }

    val seriesMatch =
        listOfNotNull(
            showKey?.let(::mediaDimCachedGrandparentMatch),
            seriesTitle?.let {
                HistoryMediaDimTable.grandparentTitle.isNotNull() and
                    (HistoryMediaDimTable.grandparentTitle.lowerCase() eq it.lowercase())
            },
        ).reduceOrNull { acc, next -> acc or next }

    val seasonFilter =
        criteria.seasonIndex?.let { HistoryMediaDimTable.parentIndex eq it }
            ?: seasonTitle?.let {
                HistoryMediaDimTable.parentTitle.isNotNull() and
                    (HistoryMediaDimTable.parentTitle.lowerCase() eq it.lowercase())
            }

    val childCondition =
        if (seriesMatch != null && seasonFilter != null) {
            (HistoryMediaDimTable.mediaType eq "episode") and seriesMatch and seasonFilter
        } else {
            null
        }

    return listOfNotNull(
        seasonKey?.let { HistoryMediaDimTable.ratingKey eq it },
        childCondition,
    ).reduceOrNull { acc, next -> acc or next }
}

private fun buildMediaDimAlbumPredicate(criteria: MediaPlayMatchCriteria.Album): Op<Boolean>? {
    val albumKey = criteria.albumRatingKey.trim().takeIf { it.isNotEmpty() }
    val albumTitle = criteria.albumTitle?.trim()?.takeIf { it.isNotEmpty() }
    val artistKey = criteria.artistRatingKey?.trim()?.takeIf { it.isNotEmpty() }
    val artistName = criteria.artistName?.trim()?.takeIf { it.isNotEmpty() }

    val cachedTrackMatch =
        if (albumTitle != null && artistKey != null) {
            exists(
                MediaItemsCacheTable
                    .select(MediaItemsCacheTable.ratingKey)
                    .where {
                        (MediaItemsCacheTable.serverId eq HistoryMediaDimTable.serverId) and
                            (MediaItemsCacheTable.ratingKey eq HistoryMediaDimTable.ratingKey) and
                            (MediaItemsCacheTable.mediaType eq "track") and
                            (MediaItemsCacheTable.grandparentRatingKey eq artistKey) and
                            (MediaItemsCacheTable.parentTitle.lowerCase() eq albumTitle.lowercase())
                    },
            )
        } else {
            null
        }

    val titleTrackMatch =
        albumTitle?.let { album ->
            val albumCond =
                HistoryMediaDimTable.parentTitle.isNotNull() and
                    (HistoryMediaDimTable.parentTitle.lowerCase() eq album.lowercase())
            if (artistName != null && !isCompilationArtistName(artistName)) {
                albumCond and
                    HistoryMediaDimTable.grandparentTitle.isNotNull() and
                    (HistoryMediaDimTable.grandparentTitle.lowerCase() eq artistName.lowercase())
            } else {
                albumCond
            }
        }

    val trackMatch = listOfNotNull(cachedTrackMatch, titleTrackMatch).reduceOrNull { acc, next -> acc or next }
    val childCondition = trackMatch?.let { (HistoryMediaDimTable.mediaType eq "track") and it }
    return listOfNotNull(
        albumKey?.let { HistoryMediaDimTable.ratingKey eq it },
        childCondition,
    ).reduceOrNull { acc, next -> acc or next }
}

private fun buildMediaDimArtistPredicate(criteria: MediaPlayMatchCriteria.Artist): Op<Boolean>? {
    val artistKey = criteria.artistRatingKey.trim().takeIf { it.isNotEmpty() }
    val artistName = criteria.artistName?.trim()?.takeIf { it.isNotEmpty() }
    val trackMatch =
        listOfNotNull(
            artistKey?.let(::mediaDimCachedGrandparentMatch),
            artistName?.let {
                HistoryMediaDimTable.grandparentTitle.isNotNull() and
                    (HistoryMediaDimTable.grandparentTitle.lowerCase() eq it.lowercase())
            },
        ).reduceOrNull { acc, next -> acc or next }
    val childCondition = trackMatch?.let { (HistoryMediaDimTable.mediaType eq "track") and it }
    return listOfNotNull(
        artistKey?.let { HistoryMediaDimTable.ratingKey eq it },
        childCondition,
    ).reduceOrNull { acc, next -> acc or next }
}

private fun mediaDimCachedGrandparentMatch(grandparentKey: String): Op<Boolean> =
    exists(
        MediaItemsCacheTable
            .select(MediaItemsCacheTable.ratingKey)
            .where {
                (MediaItemsCacheTable.serverId eq HistoryMediaDimTable.serverId) and
                    (MediaItemsCacheTable.ratingKey eq HistoryMediaDimTable.ratingKey) and
                    (MediaItemsCacheTable.grandparentRatingKey eq grandparentKey)
            },
    )

internal fun isCompilationArtistName(artistName: String?): Boolean {
    val trimmed = artistName?.trim()?.takeIf { it.isNotEmpty() } ?: return false
    return trimmed.equals("various artists", ignoreCase = true) ||
        trimmed.equals("various", ignoreCase = true) ||
        trimmed.equals("va", ignoreCase = true)
}

internal fun canUseSqliteFts5Trigram(queryText: String): Boolean =
    queryText.codePointCount(0, queryText.length) >= FTS5_TRIGRAM_MIN_CODE_POINTS &&
        queryText.none { it == '\u0000' }

internal fun formatSqliteFts5TrigramPhrase(queryText: String): String {
    val escaped = queryText.replace("\"", "\"\"")
    return "\"$escaped\""
}

internal fun buildMediaDimSearchCondition(
    queryText: String,
    useSqliteFts5: Boolean,
): Op<Boolean> {
    if (useSqliteFts5 && canUseSqliteFts5Trigram(queryText)) {
        return SqliteMediaDimFtsMatchOp(formatSqliteFts5TrigramPhrase(queryText))
    }
    val pattern = LikePattern("%${escapeLikePattern(queryText.lowercase())}%", escapeChar = '\\')
    return (HistoryMediaDimTable.title.lowerCase() like pattern) or
        (HistoryMediaDimTable.parentTitle.lowerCase() like pattern) or
        (HistoryMediaDimTable.grandparentTitle.lowerCase() like pattern)
}

private class SqliteMediaDimFtsMatchOp(
    private val ftsMatchExpression: String,
) : Op<Boolean>() {
    override fun toQueryBuilder(queryBuilder: QueryBuilder) {
        queryBuilder.append(
            "history_media_dim.id IN (SELECT rowid FROM history_media_dim_fts WHERE history_media_dim_fts MATCH ",
        )
        queryBuilder.registerArgument(TextColumnType(), ftsMatchExpression)
        queryBuilder.append(")")
    }
}
