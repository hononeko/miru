package app.hononeko.miru.importer.streamystats

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.importer.port.DEFAULT_STREAMYSTATS_MAX_UPLOAD_BYTES
import app.hononeko.miru.importer.port.streamystatsUploadTooLarge
import arrow.core.Either
import arrow.core.raise.catch
import arrow.core.raise.either
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.GZIPInputStream

private const val GZIP_MAGIC_BYTE_0 = 0x1F
private const val GZIP_MAGIC_BYTE_1 = 0x8B
private const val UTF8_BOM_BYTE_0 = 0xEF
private const val UTF8_BOM_BYTE_1 = 0xBB
private const val UTF8_BOM_BYTE_2 = 0xBF
private const val UTF8_BOM_LENGTH = 3
private const val BYTE_MASK = 0xFF
private const val READER_BUFFER_CHARS = 64 * 1024
private const val PROBE_PEEK_BYTES = 4_096

/**
 * Memory-bounded streaming JSON reader for Streamystats `/api/export/[serverId]` backups.
 *
 * Reads top-level envelope metadata and streams `sessions[]` strictly one object at a time over
 * [StreamystatsJsonCursor] (supporting transparent zip-bomb-safe gzip decompression). Unknown fields
 * inside each session's embedded Jellyfin `rawData` blob are skipped iteratively in O(1) memory,
 * extracting only the minimal catalog/provider fields required by Miru.
 */
object StreamystatsBackupReader {
    /** Verifies that [path] starts with optional UTF-8 BOM + whitespace followed by a JSON `{`. */
    fun validateJsonObjectHeader(path: Path): Either<MiruError.ValidationError, Unit> =
        either {
            catch({
                Files.newInputStream(path).use { input ->
                    val buf = ByteArray(PROBE_PEEK_BYTES)
                    val read = input.read(buf)
                    if (read <= 0) {
                        raise(
                            MiruError.ValidationError(
                                message = "Uploaded Streamystats backup file is empty",
                                fieldErrors = mapOf("file" to "must not be empty"),
                            ),
                        )
                    }
                    var idx = if (hasUtf8Bom(buf, read)) UTF8_BOM_LENGTH else 0
                    while (idx < read && isAsciiWhitespace(buf[idx].toInt() and BYTE_MASK)) {
                        idx++
                    }
                    if (idx >= read || buf[idx] != '{'.code.toByte()) {
                        raise(
                            MiruError.ValidationError(
                                message =
                                    "Uploaded file does not look like a Streamystats JSON backup " +
                                        "(expected top-level JSON object '{')",
                                fieldErrors = mapOf("file" to "must be a Streamystats JSON export"),
                            ),
                        )
                    }
                }
            }) { ex: IOException ->
                raise(
                    MiruError.ValidationError(
                        message = "Failed to read Streamystats backup header: ${ex.message ?: "I/O error"}",
                        fieldErrors = mapOf("file" to "must be readable"),
                    ),
                )
            }
        }

    /**
     * Streams a Streamystats JSON (or `.json.gz`) backup file, invoking [onSession] for each
     * element of `sessions[]` without holding the full document or `rawData` blobs in memory.
     */
    suspend fun streamBackup(
        file: Path,
        maxUncompressedBytes: Long = DEFAULT_STREAMYSTATS_MAX_UPLOAD_BYTES,
        onSession: suspend (session: StreamystatsRawSession, envelope: StreamystatsBackupEnvelope) -> Either<MiruError, Unit>,
    ): Either<MiruError, StreamystatsBackupEnvelope> =
        withContext(Dispatchers.IO) {
            either {
                catch({
                    Files.newInputStream(file).use { raw ->
                        streamBackupFromStream(
                            input = raw,
                            maxUncompressedBytes = maxUncompressedBytes,
                            onSession = onSession,
                        ).bind()
                    }
                }) { ex: Throwable ->
                    when (ex) {
                        is StreamystatsFormatException ->
                            raise(MiruError.ValidationError(message = ex.message ?: "Malformed Streamystats JSON backup"))
                        is StreamystatsTooLargeException ->
                            raise(streamystatsUploadTooLarge(maxUncompressedBytes, receivedBytes = ex.bytesRead))
                        is IOException ->
                            raise(
                                MiruError.ValidationError(
                                    message = "Failed to read Streamystats JSON backup: ${ex.message ?: "I/O error"}",
                                ),
                            )
                        else -> throw ex
                    }
                }
            }
        }

    private suspend fun streamBackupFromStream(
        input: InputStream,
        maxUncompressedBytes: Long,
        onSession: suspend (StreamystatsRawSession, StreamystatsBackupEnvelope) -> Either<MiruError, Unit>,
    ): Either<MiruError, StreamystatsBackupEnvelope> =
        either {
            val buffered = if (input is BufferedInputStream) input else BufferedInputStream(input, READER_BUFFER_CHARS)
            val decodedStream: InputStream =
                if (isGzipStream(buffered)) {
                    BoundedInputStream(GZIPInputStream(buffered, READER_BUFFER_CHARS), maxUncompressedBytes)
                } else {
                    BoundedInputStream(buffered, maxUncompressedBytes)
                }

            BufferedReader(InputStreamReader(decodedStream, Charsets.UTF_8), READER_BUFFER_CHARS).use { reader ->
                val cursor = StreamystatsJsonCursor(reader, currentCoroutineContext()[Job])
                StreamystatsBackupParser(cursor).parseDocument(onSession).bind()
            }
        }

    private fun isGzipStream(stream: BufferedInputStream): Boolean {
        stream.mark(2)
        val b0 = stream.read()
        val b1 = stream.read()
        stream.reset()
        return b0 == GZIP_MAGIC_BYTE_0 && b1 == GZIP_MAGIC_BYTE_1
    }

    private fun hasUtf8Bom(
        buf: ByteArray,
        read: Int,
    ): Boolean =
        read >= UTF8_BOM_LENGTH &&
            (buf[0].toInt() and BYTE_MASK) == UTF8_BOM_BYTE_0 &&
            (buf[1].toInt() and BYTE_MASK) == UTF8_BOM_BYTE_1 &&
            (buf[2].toInt() and BYTE_MASK) == UTF8_BOM_BYTE_2

    private fun isAsciiWhitespace(byteVal: Int): Boolean =
        byteVal == ' '.code || byteVal == '\t'.code || byteVal == '\r'.code || byteVal == '\n'.code
}

private class BoundedInputStream(
    private val delegate: InputStream,
    private val maxBytes: Long,
) : InputStream() {
    private var bytesRead: Long = 0L

    override fun read(): Int {
        val next = delegate.read()
        if (next >= 0) {
            bytesRead++
            if (bytesRead > maxBytes) throw StreamystatsTooLargeException(bytesRead)
        }
        return next
    }

    override fun read(
        b: ByteArray,
        off: Int,
        len: Int,
    ): Int {
        val n = delegate.read(b, off, len)
        if (n > 0) {
            bytesRead += n
            if (bytesRead > maxBytes) throw StreamystatsTooLargeException(bytesRead)
        }
        return n
    }

    override fun close() {
        delegate.close()
    }
}

private class StreamystatsBackupParser(
    private val cursor: StreamystatsJsonCursor,
) {
    suspend fun parseDocument(
        onSession: suspend (StreamystatsRawSession, StreamystatsBackupEnvelope) -> Either<MiruError, Unit>,
    ): Either<MiruError, StreamystatsBackupEnvelope> =
        either {
            cursor.consumeOptionalBom()
            cursor.expectChar('{', "top-level Streamystats backup object")

            var exportInfo = StreamystatsRawExportInfo()
            var counts = StreamystatsRawCounts()
            var server = StreamystatsRawServer()
            var userMerges = StreamystatsRawUserMerges()
            var sessionsSeen = 0L
            var hasSessionsArray = false

            fun snapshot() =
                StreamystatsBackupEnvelope(
                    exportInfo = exportInfo,
                    counts = counts,
                    server = server,
                    userMerges = userMerges,
                    sessionsSeen = sessionsSeen,
                    hasSessionsArray = hasSessionsArray,
                )

            if (!cursor.tryConsumeEmptyObjectEnd()) {
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val key = cursor.readString(MAX_JSON_KEY_LENGTH)
                    cursor.expectChar(':', "after top-level key '$key'")
                    when (key) {
                        "exportInfo" -> exportInfo = readExportInfo()
                        "counts" -> counts = readCounts()
                        "server" -> server = readServer()
                        "userMerges" -> userMerges = readUserMerges()
                        "sessions" -> {
                            hasSessionsArray = true
                            sessionsSeen =
                                streamSessionsArray(
                                    envelopeSupplier = ::snapshot,
                                    onSession = { session, env ->
                                        sessionsSeen++
                                        onSession(session, env.copy(sessionsSeen = sessionsSeen))
                                    },
                                ).bind()
                        }
                        else -> cursor.skipValue()
                    }
                    if (!cursor.readObjectSeparatorOrEnd("top-level backup object")) break
                }
            }

            if (!hasSessionsArray) {
                raise(
                    MiruError.ValidationError(
                        message = "Invalid Streamystats backup: missing required 'sessions' array",
                        fieldErrors = mapOf("file" to "missing 'sessions' array"),
                    ),
                )
            }
            snapshot()
        }

    private fun readExportInfo(): StreamystatsRawExportInfo {
        if (cursor.tryConsumeNull()) return StreamystatsRawExportInfo()
        cursor.expectChar('{', "exportInfo")
        var timestamp: String? = null
        var serverName: String? = null
        var serverId: String? = null
        var version: String? = null
        var exportType: String? = null
        readObjectEntries("exportInfo") { key ->
            when (key) {
                "timestamp" -> timestamp = cursor.readNullableString(MAX_STREAMYSTATS_FIELD_LENGTH)
                "serverName" -> serverName = cursor.readNullableString(MAX_STREAMYSTATS_FIELD_LENGTH)
                "serverId" -> serverId = cursor.readNullableScalarAsString(MAX_STREAMYSTATS_FIELD_LENGTH)
                "version" -> version = cursor.readNullableString(MAX_STREAMYSTATS_FIELD_LENGTH)
                "exportType" -> exportType = cursor.readNullableString(MAX_STREAMYSTATS_FIELD_LENGTH)
                else -> cursor.skipValue()
            }
        }
        return StreamystatsRawExportInfo(timestamp, serverName, serverId, version, exportType)
    }

    private fun readCounts(): StreamystatsRawCounts {
        if (cursor.tryConsumeNull()) return StreamystatsRawCounts()
        cursor.expectChar('{', "counts")
        var sessions: Long? = null
        var hiddenRecommendations: Long? = null
        readObjectEntries("counts") { key ->
            when (key) {
                "sessions" -> sessions = cursor.readNullableLong()
                "hiddenRecommendations" -> hiddenRecommendations = cursor.readNullableLong()
                else -> cursor.skipValue()
            }
        }
        return StreamystatsRawCounts(sessions, hiddenRecommendations)
    }

    private fun readServer(): StreamystatsRawServer {
        if (cursor.tryConsumeNull()) return StreamystatsRawServer()
        cursor.expectChar('{', "server")
        var id: String? = null
        var name: String? = null
        var url: String? = null
        var version: String? = null
        var jellyfinSystemId: String? = null
        var excludedUserCount = 0
        var excludedLibraryCount = 0
        readObjectEntries("server") { key ->
            when (key) {
                "id" -> id = cursor.readNullableScalarAsString(MAX_STREAMYSTATS_FIELD_LENGTH)
                "name" -> name = cursor.readNullableString(MAX_STREAMYSTATS_FIELD_LENGTH)
                "url" -> url = cursor.readNullableString(MAX_HEADER_OBJECT_STRING_LENGTH)
                "version" -> version = cursor.readNullableString(MAX_STREAMYSTATS_FIELD_LENGTH)
                "jellyfinSystemId" -> jellyfinSystemId = cursor.readNullableString(MAX_STREAMYSTATS_FIELD_LENGTH)
                "excludedUserIds" -> excludedUserCount = cursor.countArrayItems(MAX_STREAMYSTATS_EXCLUDED_IDS)
                "excludedLibraryIds" -> excludedLibraryCount = cursor.countArrayItems(MAX_STREAMYSTATS_EXCLUDED_IDS)
                else -> cursor.skipValue()
            }
        }
        return StreamystatsRawServer(id, name, url, version, jellyfinSystemId, excludedUserCount, excludedLibraryCount)
    }

    private fun readUserMerges(): StreamystatsRawUserMerges {
        if (cursor.tryConsumeNull()) return StreamystatsRawUserMerges()
        cursor.expectChar('{', "userMerges")
        var retiredCount = 0
        val accounts = LinkedHashMap<String, String>()
        readObjectEntries("userMerges") { key ->
            when (key) {
                "retiredUsers" -> retiredCount = cursor.countArrayItems(MAX_STREAMYSTATS_USERS)
                "accounts" -> readAccountsArray(accounts)
                else -> cursor.skipValue()
            }
        }
        return StreamystatsRawUserMerges(retiredUsersCount = retiredCount, accounts = accounts)
    }

    private suspend fun streamSessionsArray(
        envelopeSupplier: () -> StreamystatsBackupEnvelope,
        onSession: suspend (StreamystatsRawSession, StreamystatsBackupEnvelope) -> Either<MiruError, Unit>,
    ): Either<MiruError, Long> =
        either {
            cursor.expectChar('[', "sessions")
            var count = 0L
            if (!cursor.tryConsumeEmptyArrayEnd()) {
                while (true) {
                    currentCoroutineContext().ensureActive()
                    if (cursor.tryConsumeNull()) {
                        if (!cursor.readArraySeparatorOrEnd("sessions")) break
                        continue
                    }
                    val session = readSingleSession()
                    count++
                    onSession(session, envelopeSupplier()).bind()
                    if (!cursor.readArraySeparatorOrEnd("sessions")) break
                }
            }
            count
        }

    private fun readSingleSession(): StreamystatsRawSession =
        cursor.withCharBudget(MAX_STREAMYSTATS_SESSION_CHARS) {
            cursor.expectChar('{', "sessions[] element")
            val acc = SessionAccumulator()
            readObjectEntries("session") { key ->
                if (key == "rawData") {
                    // Raw Jellyfin JSONB blobs can exceed the non-rawData session budget; skip unknown fields in O(1).
                    acc.rawData = cursor.withCharBudget(Int.MAX_VALUE) { readRawItemData() }
                } else {
                    readSessionField(acc, key)
                }
            }
            acc.toSession()
        }

    private fun readSessionField(
        acc: SessionAccumulator,
        key: String,
    ) {
        val handled =
            readSessionIdentityField(acc, key) ||
                readSessionClientField(acc, key) ||
                readSessionPlaybackField(acc, key) ||
                readSessionMediaTechField(acc, key) ||
                readSessionTranscodeField(acc, key)
        if (!handled) {
            cursor.skipValue()
        }
    }

    private fun readSessionIdentityField(
        acc: SessionAccumulator,
        key: String,
    ): Boolean {
        when (key) {
            "id" -> acc.id = cursor.readNullableScalarAsString(MAX_STREAMYSTATS_FIELD_LENGTH)
            "serverId" -> acc.serverId = cursor.readNullableScalarAsString(MAX_STREAMYSTATS_FIELD_LENGTH)
            "userId" -> acc.userId = cursor.readNullableScalarAsString(MAX_STREAMYSTATS_FIELD_LENGTH)
            "userName" -> acc.userName = cursor.readNullableString(MAX_STREAMYSTATS_FIELD_LENGTH)
            "userServerId" -> acc.userServerId = cursor.readNullableScalarAsString(MAX_STREAMYSTATS_FIELD_LENGTH)
            "itemId" -> acc.itemId = cursor.readNullableScalarAsString(MAX_STREAMYSTATS_FIELD_LENGTH)
            "itemName" -> acc.itemName = cursor.readNullableString(MAX_STREAMYSTATS_FIELD_LENGTH)
            "seriesId" -> acc.seriesId = cursor.readNullableScalarAsString(MAX_STREAMYSTATS_FIELD_LENGTH)
            "seriesName" -> acc.seriesName = cursor.readNullableString(MAX_STREAMYSTATS_FIELD_LENGTH)
            "seasonId" -> acc.seasonId = cursor.readNullableScalarAsString(MAX_STREAMYSTATS_FIELD_LENGTH)
            else -> return false
        }
        return true
    }

    private fun readSessionClientField(
        acc: SessionAccumulator,
        key: String,
    ): Boolean {
        when (key) {
            "deviceId" -> acc.deviceId = cursor.readNullableString(MAX_STREAMYSTATS_FIELD_LENGTH)
            "deviceName" -> acc.deviceName = cursor.readNullableString(MAX_STREAMYSTATS_FIELD_LENGTH)
            "clientName" -> acc.clientName = cursor.readNullableString(MAX_STREAMYSTATS_FIELD_LENGTH)
            "applicationVersion" -> acc.applicationVersion = cursor.readNullableString(MAX_STREAMYSTATS_FIELD_LENGTH)
            "remoteEndPoint" -> acc.remoteEndPoint = cursor.readNullableString(MAX_STREAMYSTATS_FIELD_LENGTH)
            else -> return false
        }
        return true
    }

    private fun readSessionPlaybackField(
        acc: SessionAccumulator,
        key: String,
    ): Boolean {
        when (key) {
            "playDuration" -> acc.playDuration = cursor.readNullableLong()
            "startTime" -> acc.startTime = cursor.readNullableString(MAX_JSON_SCALAR_LENGTH)
            "endTime" -> acc.endTime = cursor.readNullableString(MAX_JSON_SCALAR_LENGTH)
            "lastActivityDate" -> acc.lastActivityDate = cursor.readNullableString(MAX_JSON_SCALAR_LENGTH)
            "runtimeTicks" -> acc.runtimeTicks = cursor.readNullableLong()
            "positionTicks" -> acc.positionTicks = cursor.readNullableLong()
            "percentComplete" -> acc.percentComplete = cursor.readNullableDouble()
            "completed" -> acc.completed = cursor.readNullableBoolean()
            "isPaused" -> acc.isPaused = cursor.readNullableBoolean()
            "isActive" -> acc.isActive = cursor.readNullableBoolean()
            "isInferred" -> acc.isInferred = cursor.readNullableBoolean() ?: false
            else -> return false
        }
        return true
    }

    private fun readSessionMediaTechField(
        acc: SessionAccumulator,
        key: String,
    ): Boolean {
        when (key) {
            "playMethod" -> acc.playMethod = cursor.readNullableString(MAX_JSON_SCALAR_LENGTH)
            "videoCodec" -> acc.videoCodec = cursor.readNullableString(MAX_JSON_SCALAR_LENGTH)
            "audioCodec" -> acc.audioCodec = cursor.readNullableString(MAX_JSON_SCALAR_LENGTH)
            "resolutionWidth" -> acc.resolutionWidth = cursor.readNullableInt()
            "resolutionHeight" -> acc.resolutionHeight = cursor.readNullableInt()
            "videoBitRate" -> acc.videoBitRate = cursor.readNullableLong()
            "audioBitRate" -> acc.audioBitRate = cursor.readNullableLong()
            "audioChannels" -> acc.audioChannels = cursor.readNullableInt()
            "videoRangeType" -> acc.videoRangeType = cursor.readNullableString(MAX_JSON_SCALAR_LENGTH)
            else -> return false
        }
        return true
    }

    private fun readSessionTranscodeField(
        acc: SessionAccumulator,
        key: String,
    ): Boolean {
        when (key) {
            "isTranscoded" -> acc.isTranscoded = cursor.readNullableBoolean()
            "transcodingWidth" -> acc.transcodingWidth = cursor.readNullableInt()
            "transcodingHeight" -> acc.transcodingHeight = cursor.readNullableInt()
            "transcodingVideoCodec" -> acc.transcodingVideoCodec = cursor.readNullableString(MAX_JSON_SCALAR_LENGTH)
            "transcodingAudioCodec" -> acc.transcodingAudioCodec = cursor.readNullableString(MAX_JSON_SCALAR_LENGTH)
            "transcodingContainer" -> acc.transcodingContainer = cursor.readNullableString(MAX_JSON_SCALAR_LENGTH)
            "transcodingIsVideoDirect" -> acc.transcodingIsVideoDirect = cursor.readNullableBoolean()
            "transcodingIsAudioDirect" -> acc.transcodingIsAudioDirect = cursor.readNullableBoolean()
            "transcodingBitrate" -> acc.transcodingBitrate = cursor.readNullableLong()
            "transcodingAudioChannels" -> acc.transcodingAudioChannels = cursor.readNullableInt()
            "transcodingHardwareAccelerationType" ->
                acc.transcodingHardwareAccelerationType = cursor.readNullableString(MAX_JSON_SCALAR_LENGTH)
            "transcodeReasons" -> acc.transcodeReasons = cursor.readStringArray(MAX_STREAMYSTATS_REASONS, MAX_JSON_SCALAR_LENGTH)
            else -> return false
        }
        return true
    }

    private fun readRawItemData(): StreamystatsRawItemData? {
        if (cursor.tryConsumeNull()) return null
        if (cursor.peekNonWhitespace() != '{'.code) {
            cursor.skipValue()
            return null
        }
        val root = RawItemAccumulator()
        val nowPlaying = RawItemAccumulator()
        readRawItemObject(target = root, nestedNowPlaying = nowPlaying, context = "rawData")
        root.mergeFrom(nowPlaying)
        return root.toItemData()
    }

    private fun readRawItemObject(
        target: RawItemAccumulator,
        nestedNowPlaying: RawItemAccumulator?,
        context: String,
    ) {
        cursor.expectChar('{', context)
        readObjectEntries(context) { key ->
            when (key) {
                "NowPlayingItem" ->
                    if (!cursor.tryConsumeNull()) {
                        if (nestedNowPlaying != null && cursor.peekNonWhitespace() == '{'.code) {
                            readRawItemObject(target = nestedNowPlaying, nestedNowPlaying = null, context = "rawData.NowPlayingItem")
                        } else {
                            cursor.skipValue()
                        }
                    }
                "Type" -> target.type = cursor.readNullableString(MAX_JSON_SCALAR_LENGTH) ?: target.type
                "IndexNumber" -> target.indexNumber = cursor.readNullableInt() ?: target.indexNumber
                "ParentIndexNumber" -> target.parentIndexNumber = cursor.readNullableInt() ?: target.parentIndexNumber
                "ProductionYear" -> target.productionYear = cursor.readNullableInt() ?: target.productionYear
                "SeasonName" -> target.seasonName = cursor.readNullableString(MAX_STREAMYSTATS_FIELD_LENGTH) ?: target.seasonName
                "ParentId" -> target.parentId = cursor.readNullableScalarAsString(MAX_STREAMYSTATS_FIELD_LENGTH) ?: target.parentId
                "ProviderIds" ->
                    readProviderIdsMap().forEach { (k, v) ->
                        if (target.providerIds.size < MAX_STREAMYSTATS_PROVIDER_IDS) {
                            target.providerIds[k] = v
                        }
                    }
                else -> cursor.skipValue()
            }
        }
    }

    private fun readProviderIdsMap(): Map<String, String> {
        if (cursor.tryConsumeNull()) return emptyMap()
        if (cursor.peekNonWhitespace() != '{'.code) {
            cursor.skipValue()
            return emptyMap()
        }
        cursor.expectChar('{', "ProviderIds")
        val map = LinkedHashMap<String, String>()
        readObjectEntries("ProviderIds") { key ->
            val value = cursor.readNullableScalarAsString(MAX_JSON_SCALAR_LENGTH)
            if (value != null && map.size < MAX_STREAMYSTATS_PROVIDER_IDS) {
                map[key] = value
            }
        }
        return map
    }

    private fun readAccountsArray(out: MutableMap<String, String>) {
        if (cursor.tryConsumeNull()) return
        cursor.expectChar('[', "userMerges.accounts")
        if (cursor.tryConsumeEmptyArrayEnd()) return
        while (true) {
            if (!cursor.tryConsumeNull()) {
                readAccountEntry(out)
            }
            if (!cursor.readArraySeparatorOrEnd("userMerges.accounts")) break
        }
    }

    private fun readAccountEntry(out: MutableMap<String, String>) {
        cursor.expectChar('{', "userMerges.accounts[]")
        var id: String? = null
        var name: String? = null
        readObjectEntries("account") { key ->
            when (key) {
                "id" -> id = cursor.readNullableScalarAsString(MAX_STREAMYSTATS_FIELD_LENGTH)
                "name" -> name = cursor.readNullableString(MAX_STREAMYSTATS_FIELD_LENGTH)
                else -> cursor.skipValue()
            }
        }
        val cleanId = boundStreamystatsField(id)
        val cleanName = boundStreamystatsField(name)
        if (cleanId != null && cleanName != null && out.size < MAX_STREAMYSTATS_USERS) {
            out[cleanId] = cleanName
        }
    }

    private inline fun readObjectEntries(
        context: String,
        onField: (key: String) -> Unit,
    ) {
        if (cursor.tryConsumeEmptyObjectEnd()) return
        while (true) {
            val key = cursor.readString(MAX_JSON_KEY_LENGTH)
            cursor.expectChar(':', "$context.$key")
            onField(key)
            if (!cursor.readObjectSeparatorOrEnd(context)) break
        }
    }

    private class RawItemAccumulator {
        var type: String? = null
        var indexNumber: Int? = null
        var parentIndexNumber: Int? = null
        var productionYear: Int? = null
        var seasonName: String? = null
        var parentId: String? = null
        val providerIds = LinkedHashMap<String, String>()

        fun mergeFrom(other: RawItemAccumulator) {
            if (type == null) type = other.type
            if (indexNumber == null) indexNumber = other.indexNumber
            if (parentIndexNumber == null) parentIndexNumber = other.parentIndexNumber
            if (productionYear == null) productionYear = other.productionYear
            if (seasonName == null) seasonName = other.seasonName
            if (parentId == null) parentId = other.parentId
            for ((k, v) in other.providerIds) {
                if (providerIds.size < MAX_STREAMYSTATS_PROVIDER_IDS) {
                    providerIds.putIfAbsent(k, v)
                }
            }
        }

        fun toItemData(): StreamystatsRawItemData =
            StreamystatsRawItemData(
                type = type,
                indexNumber = indexNumber,
                parentIndexNumber = parentIndexNumber,
                productionYear = productionYear,
                seasonName = seasonName,
                parentId = parentId,
                providerIds = providerIds,
            )
    }

    private class SessionAccumulator {
        var id: String? = null
        var serverId: String? = null
        var userId: String? = null
        var userName: String? = null
        var userServerId: String? = null
        var itemId: String? = null
        var itemName: String? = null
        var seriesId: String? = null
        var seriesName: String? = null
        var seasonId: String? = null
        var deviceId: String? = null
        var deviceName: String? = null
        var clientName: String? = null
        var applicationVersion: String? = null
        var remoteEndPoint: String? = null
        var playDuration: Long? = null
        var startTime: String? = null
        var endTime: String? = null
        var lastActivityDate: String? = null
        var runtimeTicks: Long? = null
        var positionTicks: Long? = null
        var percentComplete: Double? = null
        var completed: Boolean? = null
        var isPaused: Boolean? = null
        var isActive: Boolean? = null
        var playMethod: String? = null
        var videoCodec: String? = null
        var audioCodec: String? = null
        var resolutionWidth: Int? = null
        var resolutionHeight: Int? = null
        var videoBitRate: Long? = null
        var audioBitRate: Long? = null
        var audioChannels: Int? = null
        var videoRangeType: String? = null
        var isInferred: Boolean = false
        var isTranscoded: Boolean? = null
        var transcodingWidth: Int? = null
        var transcodingHeight: Int? = null
        var transcodingVideoCodec: String? = null
        var transcodingAudioCodec: String? = null
        var transcodingContainer: String? = null
        var transcodingIsVideoDirect: Boolean? = null
        var transcodingIsAudioDirect: Boolean? = null
        var transcodingBitrate: Long? = null
        var transcodingAudioChannels: Int? = null
        var transcodingHardwareAccelerationType: String? = null
        var transcodeReasons: List<String> = emptyList()
        var rawData: StreamystatsRawItemData? = null

        fun toSession(): StreamystatsRawSession =
            StreamystatsRawSession(
                id = id,
                serverId = serverId,
                userId = userId,
                userName = userName,
                userServerId = userServerId,
                itemId = itemId,
                itemName = itemName,
                seriesId = seriesId,
                seriesName = seriesName,
                seasonId = seasonId,
                deviceId = deviceId,
                deviceName = deviceName,
                clientName = clientName,
                applicationVersion = applicationVersion,
                remoteEndPoint = remoteEndPoint,
                playDuration = playDuration,
                startTime = startTime,
                endTime = endTime,
                lastActivityDate = lastActivityDate,
                runtimeTicks = runtimeTicks,
                positionTicks = positionTicks,
                percentComplete = percentComplete,
                completed = completed,
                isPaused = isPaused,
                isActive = isActive,
                playMethod = playMethod,
                videoCodec = videoCodec,
                audioCodec = audioCodec,
                resolutionWidth = resolutionWidth,
                resolutionHeight = resolutionHeight,
                videoBitRate = videoBitRate,
                audioBitRate = audioBitRate,
                audioChannels = audioChannels,
                videoRangeType = videoRangeType,
                isInferred = isInferred,
                isTranscoded = isTranscoded,
                transcodingWidth = transcodingWidth,
                transcodingHeight = transcodingHeight,
                transcodingVideoCodec = transcodingVideoCodec,
                transcodingAudioCodec = transcodingAudioCodec,
                transcodingContainer = transcodingContainer,
                transcodingIsVideoDirect = transcodingIsVideoDirect,
                transcodingIsAudioDirect = transcodingIsAudioDirect,
                transcodingBitrate = transcodingBitrate,
                transcodingAudioChannels = transcodingAudioChannels,
                transcodingHardwareAccelerationType = transcodingHardwareAccelerationType,
                transcodeReasons = transcodeReasons,
                rawData = rawData,
            )
    }
}
