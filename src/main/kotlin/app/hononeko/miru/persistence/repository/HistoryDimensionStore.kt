package app.hononeko.miru.persistence.repository

import app.hononeko.miru.analytics.rollup.normalizePlatformKey
import app.hononeko.miru.analytics.service.TranscodeCause
import app.hononeko.miru.analytics.service.TranscodeCauseClassifier
import app.hononeko.miru.persistence.model.ClientStatsRow
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.TranscodeCauseStatsRow
import app.hononeko.miru.persistence.table.HistoryDeviceDimTable
import app.hononeko.miru.persistence.table.HistoryStreamProfileDimTable
import app.hononeko.miru.persistence.table.PlaybackHistoryTable
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

private const val DIM_QUERY_CHUNK_SIZE = 500
private const val INT_BYTES = 4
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
    val pendingUpdates: PendingDimensionCacheUpdates,
)

internal data class ResolvedBatchRecord(
    val record: PlaybackHistoryRecord,
    val deviceDimId: Int,
    val streamProfileDimId: Int,
)

internal data class ResolvedBatchDimensions(
    val records: List<ResolvedBatchRecord>,
    val pendingUpdates: PendingDimensionCacheUpdates,
)

/**
 * Content-addressed dimension lookup and write-through cache for [HistoryDeviceDimTable] and
 * [HistoryStreamProfileDimTable].
 *
 * Write-side fingerprint -> id entries are only promoted into the in-memory cache via [cacheCommitted]
 * after the enclosing transaction commits so rolled-back transactions can never poison FK lookups.
 * Dimension rows are immutable once inserted; read-side misses always fall back to the database so
 * multi-replica deployments stay consistent across pods.
 */
class HistoryDimensionStore {
    private val deviceIdByFingerprint = ConcurrentHashMap<String, Int>()
    private val deviceById = ConcurrentHashMap<Int, HistoryDeviceDimRow>()
    private val profileIdByFingerprint = ConcurrentHashMap<String, Int>()
    private val profileById = ConcurrentHashMap<Int, HistoryStreamProfileDimRow>()

    internal fun cacheCommitted(updates: PendingDimensionCacheUpdates) {
        for (device in updates.devices) {
            deviceIdByFingerprint[device.fingerprint] = device.id
            deviceById[device.id] = device
        }
        for (profile in updates.profiles) {
            profileIdByFingerprint[profile.fingerprint] = profile.id
            profileById[profile.id] = profile
        }
    }

    internal fun hasMissingDimensionRows(): Boolean =
        PlaybackHistoryTable
            .select(PlaybackHistoryTable.id)
            .where {
                PlaybackHistoryTable.deviceDimId.isNull() or PlaybackHistoryTable.streamProfileDimId.isNull()
            }.limit(1)
            .any()

    internal fun resolveForRecord(record: PlaybackHistoryRecord): ResolvedRecordDimensions {
        val deviceKey = HistoryDeviceDimKey.fromPlayer(record.player)
        val profileKey = HistoryStreamProfileDimKey.fromRecord(record)
        val (deviceIds, pendingDevices) = resolveDeviceIds(listOf(deviceKey))
        val (profileIds, pendingProfiles) = resolveStreamProfileIds(listOf(profileKey))
        return ResolvedRecordDimensions(
            deviceDimId = deviceIds.getValue(deviceKey.fingerprint),
            streamProfileDimId = profileIds.getValue(profileKey.fingerprint),
            pendingUpdates = PendingDimensionCacheUpdates(devices = pendingDevices, profiles = pendingProfiles),
        )
    }

    internal fun resolveForRecords(records: List<PlaybackHistoryRecord>): ResolvedBatchDimensions {
        val deviceKeys = records.map { HistoryDeviceDimKey.fromPlayer(it.player) }
        val profileKeys = records.map { HistoryStreamProfileDimKey.fromRecord(it) }
        val (deviceIds, pendingDevices) = resolveDeviceIds(deviceKeys)
        val (profileIds, pendingProfiles) = resolveStreamProfileIds(profileKeys)
        val resolvedRecords =
            records.indices.map { i ->
                ResolvedBatchRecord(
                    record = records[i],
                    deviceDimId = deviceIds.getValue(deviceKeys[i].fingerprint),
                    streamProfileDimId = profileIds.getValue(profileKeys[i].fingerprint),
                )
            }
        return ResolvedBatchDimensions(
            records = resolvedRecords,
            pendingUpdates = PendingDimensionCacheUpdates(devices = pendingDevices, profiles = pendingProfiles),
        )
    }

    internal fun resolveDeviceIds(keys: Collection<HistoryDeviceDimKey>): Pair<Map<String, Int>, List<HistoryDeviceDimRow>> {
        val uniqueByFp = LinkedHashMap<String, HistoryDeviceDimKey>(keys.size)
        val resolved = HashMap<String, Int>(keys.size)
        for (key in keys) {
            val fp = key.fingerprint
            val cached = deviceIdByFingerprint[fp]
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
            val cached = profileIdByFingerprint[fp]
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
            val cached = deviceById[id]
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
                    deviceById[mapped.id] = mapped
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
            val cached = profileById[id]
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
                    profileById[mapped.id] = mapped
                    result[mapped.id] = mapped
                }
        }
        return result
    }

    internal fun findMatchingDeviceIds(
        playerSets: List<Set<String>>,
        platformSets: List<Set<String>>,
    ): List<Int> {
        val matching = ArrayList<Int>()
        HistoryDeviceDimTable.selectAll().forEach { resultRow ->
            val row = resultRow.toHistoryDeviceDimRow()
            deviceById[row.id] = row
            if (playerSets.isNotEmpty()) {
                val player = row.normalizedPlayerKey().lowercase()
                if (playerSets.any { player !in it }) return@forEach
            }
            if (platformSets.isNotEmpty()) {
                val platform = row.normalizedPlatform.lowercase()
                if (platformSets.any { platform !in it }) return@forEach
            }
            matching += row.id
        }
        return matching
    }

    internal fun findMatchingStreamProfileIds(causeSets: List<Set<TranscodeCause>>): List<Int> {
        val matching = ArrayList<Int>()
        HistoryStreamProfileDimTable.selectAll().forEach { resultRow ->
            val row = resultRow.toHistoryStreamProfileDimRow()
            profileById[row.id] = row
            if (row.key.isDirectPlay()) return@forEach
            val actual = row.resolvedTranscodeCauses()
            if (causeSets.all { expected -> actual.any { it in expected } }) {
                matching += row.id
            }
        }
        return matching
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

private inline fun sha256Fingerprint(block: FingerprintHasher.() -> Unit): String =
    FingerprintHasher().apply(block).finishHex()
