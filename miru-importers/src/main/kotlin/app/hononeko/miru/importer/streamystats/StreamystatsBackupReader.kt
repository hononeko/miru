package app.hononeko.miru.importer.streamystats

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.importer.port.DEFAULT_STREAMYSTATS_MAX_UPLOAD_BYTES
import app.hononeko.miru.importer.port.streamystatsUploadTooLarge
import arrow.core.Either
import arrow.core.raise.either
import kotlinx.coroutines.CancellationException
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
import java.io.Reader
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
private const val UTF8_BOM = '\uFEFF'
private const val READER_BUFFER_CHARS = 64 * 1024
private const val MAX_KEY_LENGTH = 256
private const val MAX_SCALAR_LENGTH = 128
private const val MAX_HEADER_OBJECT_STRING_LENGTH = 4_096
private const val PROBE_PEEK_BYTES = 4_096
private const val CANCEL_CHECK_MASK = 0xFFFL

/**
 * Memory-bounded streaming JSON reader for Streamystats `/api/export/[serverId]` backups.
 *
 * Reads top-level envelope metadata and streams `sessions[]` strictly one object at a time over a
 * buffered UTF-8 reader (supporting transparent zip-bomb-safe gzip decompression). Unknown fields
 * inside each session's embedded Jellyfin `rawData` blob are skipped iteratively in O(1) memory,
 * extracting only the minimal catalog/provider fields required by Miru.
 */
object StreamystatsBackupReader {
    /** Verifies that [path] starts with optional UTF-8 BOM + whitespace followed by a JSON `{`. */
    fun validateJsonObjectHeader(path: Path): Either<MiruError.ValidationError, Unit> =
        try {
            Files.newInputStream(path).use { input ->
                val buf = ByteArray(PROBE_PEEK_BYTES)
                val read = input.read(buf)
                if (read <= 0) {
                    return Either.Left(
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
                    Either.Left(
                        MiruError.ValidationError(
                            message =
                                "Uploaded file does not look like a Streamystats JSON backup " +
                                    "(expected top-level JSON object '{')",
                            fieldErrors = mapOf("file" to "must be a Streamystats JSON export"),
                        ),
                    )
                } else {
                    Either.Right(Unit)
                }
            }
        } catch (ex: IOException) {
            Either.Left(
                MiruError.ValidationError(
                    message = "Failed to read Streamystats backup header: ${ex.message ?: "I/O error"}",
                    fieldErrors = mapOf("file" to "must be readable"),
                ),
            )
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
                try {
                    Files.newInputStream(file).use { raw ->
                        streamBackupFromStream(
                            input = raw,
                            maxUncompressedBytes = maxUncompressedBytes,
                            onSession = onSession,
                        ).bind()
                    }
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: StreamystatsFormatException) {
                    raise(MiruError.ValidationError(message = ex.message ?: "Malformed Streamystats JSON backup"))
                } catch (ex: StreamystatsTooLargeException) {
                    raise(streamystatsUploadTooLarge(maxUncompressedBytes, receivedBytes = ex.bytesRead))
                } catch (ex: IOException) {
                    raise(
                        MiruError.ValidationError(
                            message = "Failed to read Streamystats JSON backup: ${ex.message ?: "I/O error"}",
                        ),
                    )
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
            val isGzip = isGzipStream(buffered)
            val decodedStream: InputStream =
                if (isGzip) {
                    BoundedInputStream(GZIPInputStream(buffered, READER_BUFFER_CHARS), maxUncompressedBytes)
                } else {
                    BoundedInputStream(buffered, maxUncompressedBytes)
                }

            BufferedReader(InputStreamReader(decodedStream, Charsets.UTF_8), READER_BUFFER_CHARS).use { reader ->
                val cursor = JsonStreamCursor(reader, currentCoroutineContext()[Job])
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
                        val key = cursor.readString(MAX_KEY_LENGTH)
                        cursor.expectChar(':', "after top-level key '$key'")
                        when (key) {
                            "exportInfo" -> exportInfo = cursor.readExportInfo()
                            "counts" -> counts = cursor.readCounts()
                            "server" -> server = cursor.readServer()
                            "userMerges" -> userMerges = cursor.readUserMerges()
                            "sessions" -> {
                                hasSessionsArray = true
                                sessionsSeen =
                                    cursor.streamSessionsArray(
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

private class StreamystatsFormatException(
    message: String,
) : RuntimeException(message)

private class StreamystatsTooLargeException(
    val bytesRead: Long,
) : RuntimeException("Streamystats backup exceeded maximum uncompressed byte limit")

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

@Suppress("TooManyFunctions")
private class JsonStreamCursor(
    private val reader: Reader,
    private val job: Job? = null,
) {
    private var peeked: Int = NO_PEEK
    private var charBudgetRemaining: Int = Int.MAX_VALUE
    private var charsRead: Long = 0L
    private val scratch = StringBuilder(256)

    fun consumeOptionalBom() {
        val ch = peekChar()
        if (ch == UTF8_BOM.code) {
            readChar()
        }
    }

    fun expectChar(
        expected: Char,
        context: String,
    ) {
        val ch = nextNonWhitespace()
        if (ch != expected.code) {
            throw StreamystatsFormatException("Expected '$expected' ($context), found ${describeChar(ch)}")
        }
    }

    fun tryConsumeEmptyObjectEnd(): Boolean {
        val ch = peekNonWhitespace()
        if (ch == '}'.code) {
            readChar()
            return true
        }
        return false
    }

    fun tryConsumeEmptyArrayEnd(): Boolean {
        val ch = peekNonWhitespace()
        if (ch == ']'.code) {
            readChar()
            return true
        }
        return false
    }

    fun readObjectSeparatorOrEnd(context: String): Boolean {
        return when (val ch = nextNonWhitespace()) {
            ','.code -> true
            '}'.code -> false
            else -> throw StreamystatsFormatException("Expected ',' or '}' in $context, found ${describeChar(ch)}")
        }
    }

    fun readArraySeparatorOrEnd(context: String): Boolean {
        return when (val ch = nextNonWhitespace()) {
            ','.code -> true
            ']'.code -> false
            else -> throw StreamystatsFormatException("Expected ',' or ']' in $context, found ${describeChar(ch)}")
        }
    }

    fun readExportInfo(): StreamystatsRawExportInfo {
        if (tryConsumeNull()) return StreamystatsRawExportInfo()
        expectChar('{', "exportInfo")
        var timestamp: String? = null
        var serverName: String? = null
        var serverId: String? = null
        var version: String? = null
        var exportType: String? = null
        if (!tryConsumeEmptyObjectEnd()) {
            while (true) {
                val key = readString(MAX_KEY_LENGTH)
                expectChar(':', "exportInfo.$key")
                when (key) {
                    "timestamp" -> timestamp = readNullableString(MAX_STREAMYSTATS_FIELD_LENGTH)
                    "serverName" -> serverName = readNullableString(MAX_STREAMYSTATS_FIELD_LENGTH)
                    "serverId" -> serverId = readNullableScalarAsString(MAX_STREAMYSTATS_FIELD_LENGTH)
                    "version" -> version = readNullableString(MAX_STREAMYSTATS_FIELD_LENGTH)
                    "exportType" -> exportType = readNullableString(MAX_STREAMYSTATS_FIELD_LENGTH)
                    else -> skipValue()
                }
                if (!readObjectSeparatorOrEnd("exportInfo")) break
            }
        }
        return StreamystatsRawExportInfo(timestamp, serverName, serverId, version, exportType)
    }

    fun readCounts(): StreamystatsRawCounts {
        if (tryConsumeNull()) return StreamystatsRawCounts()
        expectChar('{', "counts")
        var sessions: Long? = null
        var hiddenRecommendations: Long? = null
        if (!tryConsumeEmptyObjectEnd()) {
            while (true) {
                val key = readString(MAX_KEY_LENGTH)
                expectChar(':', "counts.$key")
                when (key) {
                    "sessions" -> sessions = readNullableLong()
                    "hiddenRecommendations" -> hiddenRecommendations = readNullableLong()
                    else -> skipValue()
                }
                if (!readObjectSeparatorOrEnd("counts")) break
            }
        }
        return StreamystatsRawCounts(sessions, hiddenRecommendations)
    }

    fun readServer(): StreamystatsRawServer {
        if (tryConsumeNull()) return StreamystatsRawServer()
        expectChar('{', "server")
        var id: String? = null
        var name: String? = null
        var url: String? = null
        var version: String? = null
        var jellyfinSystemId: String? = null
        var excludedUserCount = 0
        var excludedLibraryCount = 0
        if (!tryConsumeEmptyObjectEnd()) {
            while (true) {
                val key = readString(MAX_KEY_LENGTH)
                expectChar(':', "server.$key")
                when (key) {
                    "id" -> id = readNullableScalarAsString(MAX_STREAMYSTATS_FIELD_LENGTH)
                    "name" -> name = readNullableString(MAX_STREAMYSTATS_FIELD_LENGTH)
                    "url" -> url = readNullableString(MAX_HEADER_OBJECT_STRING_LENGTH)
                    "version" -> version = readNullableString(MAX_STREAMYSTATS_FIELD_LENGTH)
                    "jellyfinSystemId" -> jellyfinSystemId = readNullableString(MAX_STREAMYSTATS_FIELD_LENGTH)
                    "excludedUserIds" -> excludedUserCount = countArrayItems(MAX_STREAMYSTATS_EXCLUDED_IDS)
                    "excludedLibraryIds" -> excludedLibraryCount = countArrayItems(MAX_STREAMYSTATS_EXCLUDED_IDS)
                    else -> skipValue()
                }
                if (!readObjectSeparatorOrEnd("server")) break
            }
        }
        return StreamystatsRawServer(id, name, url, version, jellyfinSystemId, excludedUserCount, excludedLibraryCount)
    }

    fun readUserMerges(): StreamystatsRawUserMerges {
        if (tryConsumeNull()) return StreamystatsRawUserMerges()
        expectChar('{', "userMerges")
        var retiredCount = 0
        val accounts = LinkedHashMap<String, String>()
        if (!tryConsumeEmptyObjectEnd()) {
            while (true) {
                val key = readString(MAX_KEY_LENGTH)
                expectChar(':', "userMerges.$key")
                when (key) {
                    "retiredUsers" -> retiredCount = countArrayItems(MAX_STREAMYSTATS_USERS)
                    "accounts" -> readAccountsArray(accounts)
                    else -> skipValue()
                }
                if (!readObjectSeparatorOrEnd("userMerges")) break
            }
        }
        return StreamystatsRawUserMerges(retiredUsersCount = retiredCount, accounts = accounts)
    }

    suspend fun streamSessionsArray(
        envelopeSupplier: () -> StreamystatsBackupEnvelope,
        onSession: suspend (StreamystatsRawSession, StreamystatsBackupEnvelope) -> Either<MiruError, Unit>,
    ): Either<MiruError, Long> =
        either {
            expectChar('[', "sessions")
            var count = 0L
            if (!tryConsumeEmptyArrayEnd()) {
                while (true) {
                    currentCoroutineContext().ensureActive()
                    if (tryConsumeNull()) {
                        if (!readArraySeparatorOrEnd("sessions")) break
                        continue
                    }
                    val session = readSingleSession()
                    count++
                    onSession(session, envelopeSupplier()).bind()
                    if (!readArraySeparatorOrEnd("sessions")) break
                }
            }
            count
        }

    private fun readSingleSession(): StreamystatsRawSession {
        val prevBudget = charBudgetRemaining
        charBudgetRemaining = MAX_STREAMYSTATS_SESSION_CHARS
        try {
            expectChar('{', "sessions[] element")
            val acc = SessionAccumulator()
            if (!tryConsumeEmptyObjectEnd()) {
                readSessionEntries(acc)
            }
            return acc.toSession()
        } finally {
            charBudgetRemaining = prevBudget
        }
    }

    private fun readSessionEntries(acc: SessionAccumulator) {
        while (true) {
            val key = readString(MAX_KEY_LENGTH)
            expectChar(':', "session.$key")
            if (key == "rawData") {
                acc.rawData = readUnboundedRawItemData()
            } else {
                readSessionField(acc, key)
            }
            if (!readObjectSeparatorOrEnd("session")) break
        }
    }

    private fun readUnboundedRawItemData(): StreamystatsRawItemData? {
        // Raw Jellyfin JSONB blobs can exceed the non-rawData session budget; skip unknown fields in O(1).
        val saved = charBudgetRemaining
        charBudgetRemaining = Int.MAX_VALUE
        return try {
            readRawItemData()
        } finally {
            charBudgetRemaining = saved
        }
    }

    @Suppress("CyclomaticComplexMethod")
    private fun readSessionField(
        acc: SessionAccumulator,
        key: String,
    ) {
        when (key) {
            "id" -> acc.id = readNullableScalarAsString(MAX_STREAMYSTATS_FIELD_LENGTH)
            "serverId" -> acc.serverId = readNullableScalarAsString(MAX_STREAMYSTATS_FIELD_LENGTH)
            "userId" -> acc.userId = readNullableScalarAsString(MAX_STREAMYSTATS_FIELD_LENGTH)
            "userName" -> acc.userName = readNullableString(MAX_STREAMYSTATS_FIELD_LENGTH)
            "userServerId" -> acc.userServerId = readNullableScalarAsString(MAX_STREAMYSTATS_FIELD_LENGTH)
            "itemId" -> acc.itemId = readNullableScalarAsString(MAX_STREAMYSTATS_FIELD_LENGTH)
            "itemName" -> acc.itemName = readNullableString(MAX_STREAMYSTATS_FIELD_LENGTH)
            "seriesId" -> acc.seriesId = readNullableScalarAsString(MAX_STREAMYSTATS_FIELD_LENGTH)
            "seriesName" -> acc.seriesName = readNullableString(MAX_STREAMYSTATS_FIELD_LENGTH)
            "seasonId" -> acc.seasonId = readNullableScalarAsString(MAX_STREAMYSTATS_FIELD_LENGTH)
            "deviceId" -> acc.deviceId = readNullableString(MAX_STREAMYSTATS_FIELD_LENGTH)
            "deviceName" -> acc.deviceName = readNullableString(MAX_STREAMYSTATS_FIELD_LENGTH)
            "clientName" -> acc.clientName = readNullableString(MAX_STREAMYSTATS_FIELD_LENGTH)
            "applicationVersion" -> acc.applicationVersion = readNullableString(MAX_STREAMYSTATS_FIELD_LENGTH)
            "remoteEndPoint" -> acc.remoteEndPoint = readNullableString(MAX_STREAMYSTATS_FIELD_LENGTH)
            "playDuration" -> acc.playDuration = readNullableLong()
            "startTime" -> acc.startTime = readNullableString(MAX_SCALAR_LENGTH)
            "endTime" -> acc.endTime = readNullableString(MAX_SCALAR_LENGTH)
            "lastActivityDate" -> acc.lastActivityDate = readNullableString(MAX_SCALAR_LENGTH)
            "runtimeTicks" -> acc.runtimeTicks = readNullableLong()
            "positionTicks" -> acc.positionTicks = readNullableLong()
            "percentComplete" -> acc.percentComplete = readNullableDouble()
            "completed" -> acc.completed = readNullableBoolean()
            "isPaused" -> acc.isPaused = readNullableBoolean()
            "isActive" -> acc.isActive = readNullableBoolean()
            "playMethod" -> acc.playMethod = readNullableString(MAX_SCALAR_LENGTH)
            "videoCodec" -> acc.videoCodec = readNullableString(MAX_SCALAR_LENGTH)
            "audioCodec" -> acc.audioCodec = readNullableString(MAX_SCALAR_LENGTH)
            "resolutionWidth" -> acc.resolutionWidth = readNullableInt()
            "resolutionHeight" -> acc.resolutionHeight = readNullableInt()
            "videoBitRate" -> acc.videoBitRate = readNullableLong()
            "audioBitRate" -> acc.audioBitRate = readNullableLong()
            "audioChannels" -> acc.audioChannels = readNullableInt()
            "videoRangeType" -> acc.videoRangeType = readNullableString(MAX_SCALAR_LENGTH)
            "isInferred" -> acc.isInferred = readNullableBoolean() ?: false
            "isTranscoded" -> acc.isTranscoded = readNullableBoolean()
            "transcodingWidth" -> acc.transcodingWidth = readNullableInt()
            "transcodingHeight" -> acc.transcodingHeight = readNullableInt()
            "transcodingVideoCodec" -> acc.transcodingVideoCodec = readNullableString(MAX_SCALAR_LENGTH)
            "transcodingAudioCodec" -> acc.transcodingAudioCodec = readNullableString(MAX_SCALAR_LENGTH)
            "transcodingContainer" -> acc.transcodingContainer = readNullableString(MAX_SCALAR_LENGTH)
            "transcodingIsVideoDirect" -> acc.transcodingIsVideoDirect = readNullableBoolean()
            "transcodingIsAudioDirect" -> acc.transcodingIsAudioDirect = readNullableBoolean()
            "transcodingBitrate" -> acc.transcodingBitrate = readNullableLong()
            "transcodingAudioChannels" -> acc.transcodingAudioChannels = readNullableInt()
            "transcodingHardwareAccelerationType" ->
                acc.transcodingHardwareAccelerationType = readNullableString(MAX_SCALAR_LENGTH)
            "transcodeReasons" -> acc.transcodeReasons = readStringArray(MAX_STREAMYSTATS_REASONS, MAX_SCALAR_LENGTH)
            else -> skipValue()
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

    private fun readRawItemData(): StreamystatsRawItemData? {
        if (tryConsumeNull()) return null
        if (peekNonWhitespace() != '{'.code) {
            skipValue()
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
        expectChar('{', context)
        if (tryConsumeEmptyObjectEnd()) return
        while (true) {
            val key = readString(MAX_KEY_LENGTH)
            expectChar(':', "$context.$key")
            when (key) {
                "NowPlayingItem" ->
                    if (!tryConsumeNull()) {
                        if (nestedNowPlaying != null && peekNonWhitespace() == '{'.code) {
                            readRawItemObject(target = nestedNowPlaying, nestedNowPlaying = null, context = "rawData.NowPlayingItem")
                        } else {
                            skipValue()
                        }
                    }
                "Type" -> target.type = readNullableString(MAX_SCALAR_LENGTH) ?: target.type
                "IndexNumber" -> target.indexNumber = readNullableInt() ?: target.indexNumber
                "ParentIndexNumber" -> target.parentIndexNumber = readNullableInt() ?: target.parentIndexNumber
                "ProductionYear" -> target.productionYear = readNullableInt() ?: target.productionYear
                "SeasonName" -> target.seasonName = readNullableString(MAX_STREAMYSTATS_FIELD_LENGTH) ?: target.seasonName
                "ParentId" -> target.parentId = readNullableScalarAsString(MAX_STREAMYSTATS_FIELD_LENGTH) ?: target.parentId
                "ProviderIds" ->
                    readProviderIdsMap().forEach { (k, v) ->
                        if (target.providerIds.size < MAX_STREAMYSTATS_PROVIDER_IDS) {
                            target.providerIds[k] = v
                        }
                    }
                else -> skipValue()
            }
            if (!readObjectSeparatorOrEnd(context)) break
        }
    }

    private fun readProviderIdsMap(): Map<String, String> {
        if (tryConsumeNull()) return emptyMap()
        if (peekNonWhitespace() != '{'.code) {
            skipValue()
            return emptyMap()
        }
        expectChar('{', "ProviderIds")
        val map = LinkedHashMap<String, String>()
        if (!tryConsumeEmptyObjectEnd()) {
            while (true) {
                val key = readString(MAX_KEY_LENGTH)
                expectChar(':', "ProviderIds.$key")
                val value = readNullableScalarAsString(MAX_SCALAR_LENGTH)
                if (value != null && map.size < MAX_STREAMYSTATS_PROVIDER_IDS) {
                    map[key] = value
                }
                if (!readObjectSeparatorOrEnd("ProviderIds")) break
            }
        }
        return map
    }

    private fun readAccountsArray(out: MutableMap<String, String>) {
        if (tryConsumeNull()) return
        expectChar('[', "userMerges.accounts")
        if (tryConsumeEmptyArrayEnd()) return
        while (true) {
            if (tryConsumeNull()) {
                if (!readArraySeparatorOrEnd("userMerges.accounts")) break
                continue
            }
            expectChar('{', "userMerges.accounts[]")
            var id: String? = null
            var name: String? = null
            if (!tryConsumeEmptyObjectEnd()) {
                while (true) {
                    val key = readString(MAX_KEY_LENGTH)
                    expectChar(':', "account.$key")
                    when (key) {
                        "id" -> id = readNullableScalarAsString(MAX_STREAMYSTATS_FIELD_LENGTH)
                        "name" -> name = readNullableString(MAX_STREAMYSTATS_FIELD_LENGTH)
                        else -> skipValue()
                    }
                    if (!readObjectSeparatorOrEnd("account")) break
                }
            }
            val cleanId = boundStreamystatsField(id)
            val cleanName = boundStreamystatsField(name)
            if (cleanId != null && cleanName != null && out.size < MAX_STREAMYSTATS_USERS) {
                out[cleanId] = cleanName
            }
            if (!readArraySeparatorOrEnd("userMerges.accounts")) break
        }
    }

    private fun countArrayItems(maxCount: Int): Int {
        if (tryConsumeNull()) return 0
        expectChar('[', "array count")
        var count = 0
        if (tryConsumeEmptyArrayEnd()) return 0
        while (true) {
            skipValue()
            if (count < maxCount) count++
            if (!readArraySeparatorOrEnd("array count")) break
        }
        return count
    }

    private fun readStringArray(
        maxItems: Int,
        maxItemLen: Int,
    ): List<String> {
        if (tryConsumeNull()) return emptyList()
        if (peekNonWhitespace() != '['.code) {
            skipValue()
            return emptyList()
        }
        expectChar('[', "string array")
        if (tryConsumeEmptyArrayEnd()) return emptyList()
        val items = ArrayList<String>()
        while (true) {
            val value = readNullableScalarAsString(maxItemLen)
            if (value != null && items.size < maxItems) {
                items += value
            }
            if (!readArraySeparatorOrEnd("string array")) break
        }
        return items
    }

    private fun readNullableString(maxLen: Int): String? {
        val ch = peekNonWhitespace()
        return when (ch) {
            '"'.code -> readString(maxLen)
            'n'.code -> {
                consumeLiteral("null")
                null
            }
            else -> {
                skipValue()
                null
            }
        }
    }

    private fun readNullableScalarAsString(maxLen: Int): String? {
        val ch = peekNonWhitespace()
        return when (ch) {
            '"'.code -> readString(maxLen)
            'n'.code -> {
                consumeLiteral("null")
                null
            }
            '{'.code, '['.code -> {
                skipValue()
                null
            }
            else -> readRawToken(maxLen)
        }
    }

    private fun readNullableLong(): Long? {
        val raw = readNullableScalarAsString(MAX_SCALAR_LENGTH) ?: return null
        raw.toLongOrNull()?.let { return it }
        val asDouble = raw.toDoubleOrNull() ?: return null
        return if (asDouble.isFinite()) asDouble.toLong() else null
    }

    private fun readNullableInt(): Int? =
        readNullableLong()?.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong())?.toInt()

    private fun readNullableDouble(): Double? {
        val raw = readNullableScalarAsString(MAX_SCALAR_LENGTH) ?: return null
        return raw.toDoubleOrNull()?.takeIf { it.isFinite() }
    }

    private fun readNullableBoolean(): Boolean? =
        when (readNullableScalarAsString(MAX_SCALAR_LENGTH)?.lowercase()) {
            "true", "1" -> true
            "false", "0" -> false
            else -> null
        }

    fun readString(maxLen: Int): String {
        expectChar('"', "string start")
        scratch.setLength(0)
        while (true) {
            val ch = readChar()
            if (ch < 0) throw StreamystatsFormatException("Unterminated JSON string")
            if (ch == '"'.code) return scratch.toString()
            val resolved =
                if (ch == '\\'.code) {
                    decodeEscape()
                } else {
                    if (ch < 0x20) throw StreamystatsFormatException("Unescaped control character in JSON string")
                    ch.toChar()
                }
            if (scratch.length < maxLen) {
                scratch.append(resolved)
            }
        }
    }

    private fun decodeEscape(): Char {
        val esc = readChar()
        if (esc < 0) throw StreamystatsFormatException("Unterminated escape sequence in JSON string")
        return when (esc.toChar()) {
            '"' -> '"'
            '\\' -> '\\'
            '/' -> '/'
            'b' -> '\b'
            'f' -> '\u000C'
            'n' -> '\n'
            'r' -> '\r'
            't' -> '\t'
            'u' -> decodeUnicodeHex()
            else -> throw StreamystatsFormatException("Invalid JSON escape '\\${esc.toChar()}'")
        }
    }

    private fun decodeUnicodeHex(): Char {
        var code = 0
        repeat(4) {
            val hex = readChar()
            val digit =
                when (hex.toChar()) {
                    in '0'..'9' -> hex - '0'.code
                    in 'a'..'f' -> 10 + hex - 'a'.code
                    in 'A'..'F' -> 10 + hex - 'A'.code
                    else -> throw StreamystatsFormatException("Invalid hex digit in \\u escape")
                }
            code = (code shl 4) or digit
        }
        return code.toChar()
    }

    /** Iteratively skips any JSON value with bounded nesting depth so huge subtrees use O(1) memory. */
    fun skipValue() {
        val first = peekNonWhitespace()
        if (first < 0) throw StreamystatsFormatException("Unexpected EOF while expecting JSON value")
        if (first != '{'.code && first != '['.code) {
            skipSimpleValue(first)
            return
        }
        val stack = ArrayDeque<Char>()
        stack.addLast(readChar().toChar())
        if (stack.size > MAX_STREAMYSTATS_NESTING_DEPTH) {
            throw StreamystatsFormatException("JSON nesting depth exceeded maximum ($MAX_STREAMYSTATS_NESTING_DEPTH)")
        }
        while (stack.isNotEmpty()) {
            val ch = nextNonWhitespace()
            if (ch < 0) throw StreamystatsFormatException("Unexpected EOF inside JSON container")
            when (ch.toChar()) {
                '"' -> skipStringAfterQuote()
                '{' -> pushContainer(stack, '{')
                '[' -> pushContainer(stack, '[')
                '}' -> popContainer(stack, '{')
                ']' -> popContainer(stack, '[')
                ':', ',' -> Unit
                else -> skipBareTokenTail()
            }
        }
    }

    private fun pushContainer(
        stack: ArrayDeque<Char>,
        opener: Char,
    ) {
        if (stack.size >= MAX_STREAMYSTATS_NESTING_DEPTH) {
            throw StreamystatsFormatException("JSON nesting depth exceeded maximum ($MAX_STREAMYSTATS_NESTING_DEPTH)")
        }
        stack.addLast(opener)
    }

    private fun popContainer(
        stack: ArrayDeque<Char>,
        expectedOpener: Char,
    ) {
        if (stack.isEmpty() || stack.removeLast() != expectedOpener) {
            throw StreamystatsFormatException("Mismatched JSON closing delimiter")
        }
    }

    private fun skipSimpleValue(first: Int) {
        if (first == '"'.code) {
            readChar()
            skipStringAfterQuote()
        } else {
            readRawToken(MAX_SCALAR_LENGTH)
        }
    }

    private fun skipStringAfterQuote() {
        while (true) {
            val ch = readChar()
            if (ch < 0) throw StreamystatsFormatException("Unterminated JSON string")
            if (ch == '"'.code) return
            if (ch == '\\'.code) {
                val esc = readChar()
                if (esc < 0) throw StreamystatsFormatException("Unterminated JSON string escape")
                if (esc == 'u'.code) {
                    repeat(4) {
                        if (readChar() < 0) throw StreamystatsFormatException("Unterminated \\u escape")
                    }
                }
            }
        }
    }

    private fun skipBareTokenTail() {
        while (true) {
            val ch = peekChar()
            if (ch < 0 || isTokenDelimiter(ch)) return
            readChar()
        }
    }

    private fun readRawToken(maxLen: Int): String {
        scratch.setLength(0)
        while (true) {
            val ch = peekChar()
            if (ch < 0 || isTokenDelimiter(ch)) break
            readChar()
            if (scratch.length < maxLen) {
                scratch.append(ch.toChar())
            }
        }
        if (scratch.isEmpty()) throw StreamystatsFormatException("Expected JSON scalar token")
        return scratch.toString()
    }

    private fun tryConsumeNull(): Boolean {
        val ch = peekNonWhitespace()
        if (ch == 'n'.code) {
            consumeLiteral("null")
            return true
        }
        return false
    }

    private fun consumeLiteral(expected: String) {
        for (c in expected) {
            val ch = readChar()
            if (ch != c.code) {
                throw StreamystatsFormatException("Expected literal '$expected'")
            }
        }
    }

    private fun peekNonWhitespace(): Int {
        while (true) {
            val ch = peekChar()
            if (ch < 0 || !isJsonWhitespace(ch)) return ch
            readChar()
        }
    }

    private fun nextNonWhitespace(): Int {
        while (true) {
            val ch = readChar()
            if (ch < 0 || !isJsonWhitespace(ch)) return ch
        }
    }

    private fun peekChar(): Int {
        if (peeked == NO_PEEK) {
            peeked = reader.read()
        }
        return peeked
    }

    private fun readChar(): Int {
        val ch =
            if (peeked != NO_PEEK) {
                val tmp = peeked
                peeked = NO_PEEK
                tmp
            } else {
                reader.read()
            }
        if (ch >= 0) {
            if ((++charsRead and CANCEL_CHECK_MASK) == 0L) {
                job?.ensureActive()
            }
            charBudgetRemaining--
            if (charBudgetRemaining < 0) {
                throw StreamystatsFormatException(
                    "Streamystats session object exceeded maximum size ($MAX_STREAMYSTATS_SESSION_CHARS characters)",
                )
            }
        }
        return ch
    }

    private fun isJsonWhitespace(ch: Int): Boolean =
        ch == ' '.code || ch == '\t'.code || ch == '\r'.code || ch == '\n'.code

    private fun isTokenDelimiter(ch: Int): Boolean =
        isJsonWhitespace(ch) || ch == ','.code || ch == '}'.code || ch == ']'.code || ch == ':'.code

    private fun describeChar(ch: Int): String = if (ch < 0) "EOF" else "'${ch.toChar()}'"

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

    private companion object {
        const val NO_PEEK = -2
    }
}
