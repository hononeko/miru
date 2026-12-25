package app.hononeko.miru.importer.port

/**
 * Ktor-free suspend binary stream reader for staged chunked imports.
 *
 * Transport layers (such as Ktor `ByteReadChannel` in `:miru-api`) adapt their streaming channels
 * to this interface so `:miru-core` port contracts stay completely framework-agnostic.
 */
interface ImportChunkReader {
    val isClosedForRead: Boolean

    suspend fun readAvailable(
        dst: ByteArray,
        offset: Int = 0,
        length: Int = dst.size - offset,
    ): Int

    companion object {
        /** Creates an in-memory [ImportChunkReader] backed by [bytes] (useful for tests and non-HTTP callers). */
        fun fromBytes(bytes: ByteArray): ImportChunkReader = ByteArrayImportChunkReader(bytes)
    }
}

private class ByteArrayImportChunkReader(
    private val source: ByteArray,
) : ImportChunkReader {
    private var position: Int = 0

    override val isClosedForRead: Boolean
        get() = position >= source.size

    override suspend fun readAvailable(
        dst: ByteArray,
        offset: Int,
        length: Int,
    ): Int {
        if (length <= 0) return 0
        val remaining = source.size - position
        if (remaining <= 0) return -1
        val count = minOf(length, remaining)
        source.copyInto(destination = dst, destinationOffset = offset, startIndex = position, endIndex = position + count)
        position += count
        return count
    }
}
