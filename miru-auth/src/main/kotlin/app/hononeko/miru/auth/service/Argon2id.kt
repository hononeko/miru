package app.hononeko.miru.auth.service

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/**
 * Pure-Kotlin implementation of RFC 9106 Argon2id (version 0x13) and RFC 7693 BLAKE2b.
 * Zeroes temporary buffers containing password bytes, digests, and working memory before returning.
 */
internal object Argon2id {
    const val TYPE_ARGON2ID = 2
    const val VERSION_13 = 0x13
    const val BLOCK_BYTES = 1024
    const val BLOCK_WORDS = 128
    const val MIN_SALT_BYTES = 8
    const val MIN_HASH_BYTES = 4

    private const val SYNC_POINTS = 4
    private const val HASH_LEN_BYTES = 64
    private const val H_PRIME_PREFIX_BYTES = 32
    private const val WORD_MASK = 0xFFFFFFFFL
    private val EMPTY_BYTES = ByteArray(0)

    fun hash(
        password: CharArray,
        salt: ByteArray,
        memoryKb: Int,
        iterations: Int,
        parallelism: Int,
        outputLength: Int,
        secret: ByteArray = EMPTY_BYTES,
        associatedData: ByteArray = EMPTY_BYTES,
    ): ByteArray {
        val passwordBytes = encodeCharsToUtf8(password)
        return try {
            hash(
                password = passwordBytes,
                salt = salt,
                memoryKb = memoryKb,
                iterations = iterations,
                parallelism = parallelism,
                outputLength = outputLength,
                secret = secret,
                associatedData = associatedData,
            )
        } finally {
            passwordBytes.fill(0)
        }
    }

    fun hash(
        password: ByteArray,
        salt: ByteArray,
        memoryKb: Int,
        iterations: Int,
        parallelism: Int,
        outputLength: Int,
        secret: ByteArray = EMPTY_BYTES,
        associatedData: ByteArray = EMPTY_BYTES,
    ): ByteArray {
        validateParams(memoryKb, iterations, parallelism, salt.size, outputLength)

        val segmentLength = memoryKb / (SYNC_POINTS * parallelism)
        val laneLength = segmentLength * SYNC_POINTS
        val memoryBlocks = laneLength * parallelism
        require(memoryBlocks.toLong() * BLOCK_WORDS <= Int.MAX_VALUE) { "memoryKb exceeds supported array size" }

        val ctx =
            Argon2Context(
                memory = LongArray(memoryBlocks * BLOCK_WORDS),
                segmentLength = segmentLength,
                laneLength = laneLength,
                memoryBlocks = memoryBlocks,
                iterations = iterations,
                parallelism = parallelism,
            )
        val h0 =
            computeH0(
                parallelism = parallelism,
                outputLength = outputLength,
                memoryKb = memoryKb,
                iterations = iterations,
                password = password,
                salt = salt,
                secret = secret,
                associatedData = associatedData,
            )

        return try {
            initializeLanes(ctx, h0)
            fillMemory(ctx)
            finalizeHash(ctx, outputLength)
        } finally {
            h0.fill(0)
            ctx.zero()
        }
    }

    private fun validateParams(
        memoryKb: Int,
        iterations: Int,
        parallelism: Int,
        saltLength: Int,
        outputLength: Int,
    ) {
        require(parallelism >= 1) { "parallelism must be >= 1" }
        require(iterations >= 1) { "iterations must be >= 1" }
        require(memoryKb.toLong() >= 2L * SYNC_POINTS * parallelism.toLong()) { "memoryKb must be >= 8 * parallelism" }
        require(saltLength >= MIN_SALT_BYTES) { "salt length must be >= $MIN_SALT_BYTES" }
        require(outputLength >= MIN_HASH_BYTES) { "output length must be >= $MIN_HASH_BYTES" }
    }

    private fun computeH0(
        parallelism: Int,
        outputLength: Int,
        memoryKb: Int,
        iterations: Int,
        password: ByteArray,
        salt: ByteArray,
        secret: ByteArray,
        associatedData: ByteArray,
    ): ByteArray {
        val blake = Blake2b(HASH_LEN_BYTES)
        return try {
            blake.updateIntLE(parallelism)
            blake.updateIntLE(outputLength)
            blake.updateIntLE(memoryKb)
            blake.updateIntLE(iterations)
            blake.updateIntLE(VERSION_13)
            blake.updateIntLE(TYPE_ARGON2ID)
            blake.updateWithLength(password)
            blake.updateWithLength(salt)
            blake.updateWithLength(secret)
            blake.updateWithLength(associatedData)
            blake.digest()
        } finally {
            blake.clear()
        }
    }

    private fun initializeLanes(
        ctx: Argon2Context,
        h0: ByteArray,
    ) {
        val seed = ByteArray(HASH_LEN_BYTES + 8)
        val blockBytes = ByteArray(BLOCK_BYTES)
        try {
            h0.copyInto(seed, destinationOffset = 0)
            for (lane in 0 until ctx.parallelism) {
                writeIntLE(seed, HASH_LEN_BYTES + 4, lane)
                val laneBase = lane * ctx.laneLength
                for (blockIndex in 0..1) {
                    writeIntLE(seed, HASH_LEN_BYTES, blockIndex)
                    hashVariableLength(seed, blockBytes)
                    loadBlockLE(blockBytes, ctx.memory, (laneBase + blockIndex) * BLOCK_WORDS)
                }
            }
        } finally {
            seed.fill(0)
            blockBytes.fill(0)
        }
    }

    private fun fillMemory(ctx: Argon2Context) {
        for (pass in 0 until ctx.iterations) {
            for (slice in 0 until SYNC_POINTS) {
                for (lane in 0 until ctx.parallelism) {
                    fillSegment(ctx, pass, slice, lane)
                }
            }
        }
    }

    private fun fillSegment(
        ctx: Argon2Context,
        pass: Int,
        slice: Int,
        lane: Int,
    ) {
        val dataIndependent = pass == 0 && slice < 2
        val startingIndex = if (pass == 0 && slice == 0) 2 else 0
        if (dataIndependent) {
            ctx.resetInputBlock(pass, lane, slice)
            if (startingIndex > 0) {
                ctx.nextAddresses()
            }
        }

        val laneBase = lane * ctx.laneLength
        val sliceBase = slice * ctx.segmentLength
        val startPosition = if (pass != 0 && slice != SYNC_POINTS - 1) (slice + 1) * ctx.segmentLength else 0

        for (index in startingIndex until ctx.segmentLength) {
            val currColumn = sliceBase + index
            val prevColumn = if (currColumn == 0) ctx.laneLength - 1 else currColumn - 1
            val prevOffset = (laneBase + prevColumn) * BLOCK_WORDS
            val currOffset = (laneBase + currColumn) * BLOCK_WORDS

            val pseudoRand =
                if (dataIndependent) {
                    val slot = index % BLOCK_WORDS
                    if (slot == 0) ctx.nextAddresses()
                    ctx.addressBlock[slot]
                } else {
                    ctx.memory[prevOffset]
                }

            val refLane = if (pass == 0 && slice == 0) lane else ((pseudoRand ushr 32) and WORD_MASK).rem(ctx.parallelism.toLong()).toInt()
            val refAreaSize = computeReferenceAreaSize(pass, slice, ctx.segmentLength, ctx.laneLength, index, refLane == lane)
            val relativePos = mapPseudoRandToPosition(pseudoRand and WORD_MASK, refAreaSize)
            val refColumn = (startPosition + relativePos) % ctx.laneLength
            val refOffset = (refLane * ctx.laneLength + refColumn) * BLOCK_WORDS

            ctx.compress(prevOffset, refOffset, currOffset, withXor = pass != 0)
        }
    }

    private fun computeReferenceAreaSize(
        pass: Int,
        slice: Int,
        segmentLength: Int,
        laneLength: Int,
        index: Int,
        sameLane: Boolean,
    ): Int =
        if (pass == 0) {
            when {
                slice == 0 -> index - 1
                sameLane -> slice * segmentLength + index - 1
                else -> slice * segmentLength + if (index == 0) -1 else 0
            }
        } else {
            val base = laneLength - segmentLength
            if (sameLane) base + index - 1 else base + if (index == 0) -1 else 0
        }

    private fun mapPseudoRandToPosition(
        j1: Long,
        referenceAreaSize: Int,
    ): Int {
        val squaredHigh = (j1 * j1) ushr 32
        val scaled = (referenceAreaSize.toLong() * squaredHigh) ushr 32
        return referenceAreaSize - 1 - scaled.toInt()
    }

    private fun finalizeHash(
        ctx: Argon2Context,
        outputLength: Int,
    ): ByteArray {
        val finalBlock = LongArray(BLOCK_WORDS)
        val finalBlockBytes = ByteArray(BLOCK_BYTES)
        val output = ByteArray(outputLength)
        return try {
            for (lane in 0 until ctx.parallelism) {
                val lastBlockOffset = (lane * ctx.laneLength + ctx.laneLength - 1) * BLOCK_WORDS
                for (i in 0 until BLOCK_WORDS) {
                    finalBlock[i] = finalBlock[i] xor ctx.memory[lastBlockOffset + i]
                }
            }
            storeBlockLE(finalBlock, finalBlockBytes)
            hashVariableLength(finalBlockBytes, output)
            output
        } finally {
            finalBlock.fill(0L)
            finalBlockBytes.fill(0)
        }
    }

    internal fun hashVariableLength(
        input: ByteArray,
        output: ByteArray,
    ) {
        val outLen = output.size
        val lenPrefix = ByteArray(4)
        writeIntLE(lenPrefix, 0, outLen)
        if (outLen <= HASH_LEN_BYTES) {
            val digest = blake2bHash(outLen, lenPrefix, input)
            try {
                digest.copyInto(output)
            } finally {
                digest.fill(0)
            }
            return
        }

        val fullBlocks = (outLen + H_PRIME_PREFIX_BYTES - 1) / H_PRIME_PREFIX_BYTES - 2
        var prev = blake2bHash(HASH_LEN_BYTES, lenPrefix, input)
        try {
            prev.copyInto(output, destinationOffset = 0, startIndex = 0, endIndex = H_PRIME_PREFIX_BYTES)
            for (i in 2..fullBlocks) {
                val next = blake2bHash(HASH_LEN_BYTES, prev)
                prev.fill(0)
                prev = next
                prev.copyInto(output, destinationOffset = (i - 1) * H_PRIME_PREFIX_BYTES, startIndex = 0, endIndex = H_PRIME_PREFIX_BYTES)
            }
            val remaining = outLen - fullBlocks * H_PRIME_PREFIX_BYTES
            val last = blake2bHash(remaining, prev)
            try {
                last.copyInto(output, destinationOffset = fullBlocks * H_PRIME_PREFIX_BYTES)
            } finally {
                last.fill(0)
            }
        } finally {
            prev.fill(0)
        }
    }

    private fun blake2bHash(
        digestLength: Int,
        vararg parts: ByteArray,
    ): ByteArray {
        val blake = Blake2b(digestLength)
        return try {
            for (part in parts) {
                blake.update(part)
            }
            blake.digest()
        } finally {
            blake.clear()
        }
    }

}

private val UTF8_REPLACEMENT_BYTES = byteArrayOf(0xEF.toByte(), 0xBF.toByte(), 0xBD.toByte())

internal fun encodeCharsToUtf8(chars: CharArray): ByteArray {
    val encoder =
        StandardCharsets.UTF_8
            .newEncoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)
            .replaceWith(UTF8_REPLACEMENT_BYTES)
    val buffer: ByteBuffer = encoder.encode(CharBuffer.wrap(chars))
    return try {
        ByteArray(buffer.remaining()).also { buffer.get(it) }
    } finally {
        if (buffer.hasArray()) {
            buffer.array().fill(0)
        }
    }
}

private fun permuteBlock(state: LongArray) {
    for (row in 0 until 8) {
        val base = row * 16
        roundNoMsg(
            state,
            base, base + 1, base + 2, base + 3,
            base + 4, base + 5, base + 6, base + 7,
            base + 8, base + 9, base + 10, base + 11,
            base + 12, base + 13, base + 14, base + 15,
        )
    }
    for (col in 0 until 8) {
        val c = col * 2
        roundNoMsg(
            state,
            c, c + 1, c + 16, c + 17,
            c + 32, c + 33, c + 48, c + 49,
            c + 64, c + 65, c + 80, c + 81,
            c + 96, c + 97, c + 112, c + 113,
        )
    }
}

@Suppress("LongParameterList")
private fun roundNoMsg(
    v: LongArray,
    i0: Int, i1: Int, i2: Int, i3: Int,
    i4: Int, i5: Int, i6: Int, i7: Int,
    i8: Int, i9: Int, i10: Int, i11: Int,
    i12: Int, i13: Int, i14: Int, i15: Int,
) {
    gb(v, i0, i4, i8, i12)
    gb(v, i1, i5, i9, i13)
    gb(v, i2, i6, i10, i14)
    gb(v, i3, i7, i11, i15)
    gb(v, i0, i5, i10, i15)
    gb(v, i1, i6, i11, i12)
    gb(v, i2, i7, i8, i13)
    gb(v, i3, i4, i9, i14)
}

private fun gb(
    v: LongArray,
    a: Int,
    b: Int,
    c: Int,
    d: Int,
) {
    v[a] = fBlaMka(v[a], v[b])
    v[d] = (v[d] xor v[a]).rotateRight(32)
    v[c] = fBlaMka(v[c], v[d])
    v[b] = (v[b] xor v[c]).rotateRight(24)
    v[a] = fBlaMka(v[a], v[b])
    v[d] = (v[d] xor v[a]).rotateRight(16)
    v[c] = fBlaMka(v[c], v[d])
    v[b] = (v[b] xor v[c]).rotateRight(63)
}

private fun fBlaMka(
    x: Long,
    y: Long,
): Long {
    val xy = (x and 0xFFFFFFFFL) * (y and 0xFFFFFFFFL)
    return x + y + (xy shl 1)
}

private fun loadBlockLE(
    src: ByteArray,
    dst: LongArray,
    dstOffset: Int,
) {
    for (i in 0 until Argon2id.BLOCK_WORDS) {
        dst[dstOffset + i] = readLongLE(src, i * 8)
    }
}

private fun storeBlockLE(
    src: LongArray,
    dst: ByteArray,
) {
    for (i in 0 until Argon2id.BLOCK_WORDS) {
        writeLongLE(dst, i * 8, src[i])
    }
}

private fun readLongLE(
    src: ByteArray,
    offset: Int,
): Long =
    (src[offset].toLong() and 0xFFL) or
        ((src[offset + 1].toLong() and 0xFFL) shl 8) or
        ((src[offset + 2].toLong() and 0xFFL) shl 16) or
        ((src[offset + 3].toLong() and 0xFFL) shl 24) or
        ((src[offset + 4].toLong() and 0xFFL) shl 32) or
        ((src[offset + 5].toLong() and 0xFFL) shl 40) or
        ((src[offset + 6].toLong() and 0xFFL) shl 48) or
        ((src[offset + 7].toLong() and 0xFFL) shl 56)

private fun writeLongLE(
    dst: ByteArray,
    offset: Int,
    value: Long,
) {
    dst[offset] = value.toByte()
    dst[offset + 1] = (value ushr 8).toByte()
    dst[offset + 2] = (value ushr 16).toByte()
    dst[offset + 3] = (value ushr 24).toByte()
    dst[offset + 4] = (value ushr 32).toByte()
    dst[offset + 5] = (value ushr 40).toByte()
    dst[offset + 6] = (value ushr 48).toByte()
    dst[offset + 7] = (value ushr 56).toByte()
}

private fun writeIntLE(
    dst: ByteArray,
    offset: Int,
    value: Int,
) {
    dst[offset] = value.toByte()
    dst[offset + 1] = (value ushr 8).toByte()
    dst[offset + 2] = (value ushr 16).toByte()
    dst[offset + 3] = (value ushr 24).toByte()
}

private class Argon2Context(
    val memory: LongArray,
    val segmentLength: Int,
    val laneLength: Int,
    val memoryBlocks: Int,
    val iterations: Int,
    val parallelism: Int,
) {
    val zeroBlock = LongArray(Argon2id.BLOCK_WORDS)
    val inputBlock = LongArray(Argon2id.BLOCK_WORDS)
    val addressBlock = LongArray(Argon2id.BLOCK_WORDS)
    private val scratchR = LongArray(Argon2id.BLOCK_WORDS)
    private val scratchZ = LongArray(Argon2id.BLOCK_WORDS)

    fun resetInputBlock(
        pass: Int,
        lane: Int,
        slice: Int,
    ) {
        inputBlock.fill(0L)
        inputBlock[0] = pass.toLong()
        inputBlock[1] = lane.toLong()
        inputBlock[2] = slice.toLong()
        inputBlock[3] = memoryBlocks.toLong()
        inputBlock[4] = iterations.toLong()
        inputBlock[5] = Argon2id.TYPE_ARGON2ID.toLong()
        inputBlock[6] = 0L
    }

    fun nextAddresses() {
        inputBlock[6] += 1L
        compressBlocks(zeroBlock, 0, inputBlock, 0, addressBlock, 0, false)
        compressBlocks(zeroBlock, 0, addressBlock, 0, addressBlock, 0, false)
    }

    fun compress(
        prevOffset: Int,
        refOffset: Int,
        currOffset: Int,
        withXor: Boolean,
    ) {
        compressBlocks(memory, prevOffset, memory, refOffset, memory, currOffset, withXor)
    }

    private fun compressBlocks(
        prev: LongArray,
        prevOffset: Int,
        ref: LongArray,
        refOffset: Int,
        out: LongArray,
        outOffset: Int,
        withXor: Boolean,
    ) {
        for (i in 0 until Argon2id.BLOCK_WORDS) {
            val r = prev[prevOffset + i] xor ref[refOffset + i]
            scratchR[i] = r
            scratchZ[i] = r
        }
        permuteBlock(scratchZ)
        if (withXor) {
            for (i in 0 until Argon2id.BLOCK_WORDS) {
                out[outOffset + i] = out[outOffset + i] xor scratchZ[i] xor scratchR[i]
            }
        } else {
            for (i in 0 until Argon2id.BLOCK_WORDS) {
                out[outOffset + i] = scratchZ[i] xor scratchR[i]
            }
        }
    }

    fun zero() {
        memory.fill(0L)
        inputBlock.fill(0L)
        addressBlock.fill(0L)
        scratchR.fill(0L)
        scratchZ.fill(0L)
    }
}

/** Unkeyed RFC 7693 BLAKE2b digest supporting output lengths in 1..64 bytes. */
internal class Blake2b(
    private val digestLength: Int,
) {
    private val state = IV.copyOf()
    private val buffer = ByteArray(BLAKE_BLOCK_BYTES)
    private val work = LongArray(16)
    private val msg = LongArray(16)
    private val intBuf = ByteArray(4)
    private var bufferPos = 0
    private var bytesCompressed = 0L

    init {
        require(digestLength in 1..HASH_LEN_BYTES) { "BLAKE2b digestLength must be in 1..64" }
        state[0] = state[0] xor (0x01010000L or digestLength.toLong())
    }

    fun updateIntLE(value: Int) {
        writeIntLE(intBuf, 0, value)
        update(intBuf)
    }

    fun updateWithLength(data: ByteArray) {
        updateIntLE(data.size)
        if (data.isNotEmpty()) {
            update(data)
        }
    }

    fun update(
        input: ByteArray,
        offset: Int = 0,
        length: Int = input.size - offset,
    ) {
        var pos = offset
        var remaining = length
        while (remaining > 0) {
            if (bufferPos == BLAKE_BLOCK_BYTES) {
                bytesCompressed += BLAKE_BLOCK_BYTES
                compress(isLastBlock = false)
                bufferPos = 0
            }
            val chunk = minOf(remaining, BLAKE_BLOCK_BYTES - bufferPos)
            input.copyInto(buffer, destinationOffset = bufferPos, startIndex = pos, endIndex = pos + chunk)
            bufferPos += chunk
            pos += chunk
            remaining -= chunk
        }
    }

    fun digest(): ByteArray {
        bytesCompressed += bufferPos
        buffer.fill(0, fromIndex = bufferPos, toIndex = BLAKE_BLOCK_BYTES)
        compress(isLastBlock = true)
        val out = ByteArray(digestLength)
        val fullBytes = ByteArray(HASH_LEN_BYTES)
        return try {
            for (i in 0 until 8) {
                writeLongLE(fullBytes, i * 8, state[i])
            }
            fullBytes.copyInto(out, startIndex = 0, endIndex = digestLength)
            out
        } finally {
            fullBytes.fill(0)
        }
    }

    fun clear() {
        state.fill(0L)
        buffer.fill(0)
        work.fill(0L)
        msg.fill(0L)
        intBuf.fill(0)
        bufferPos = 0
        bytesCompressed = 0L
    }

    private fun compress(isLastBlock: Boolean) {
        state.copyInto(work, destinationOffset = 0)
        IV.copyInto(work, destinationOffset = 8)
        work[12] = work[12] xor bytesCompressed
        if (isLastBlock) {
            work[14] = work[14].inv()
        }
        for (i in 0 until 16) {
            msg[i] = readLongLE(buffer, i * 8)
        }
        for (round in 0 until 12) {
            val s = SIGMA[round]
            mix(0, 4, 8, 12, msg[s[0]], msg[s[1]])
            mix(1, 5, 9, 13, msg[s[2]], msg[s[3]])
            mix(2, 6, 10, 14, msg[s[4]], msg[s[5]])
            mix(3, 7, 11, 15, msg[s[6]], msg[s[7]])
            mix(0, 5, 10, 15, msg[s[8]], msg[s[9]])
            mix(1, 6, 11, 12, msg[s[10]], msg[s[11]])
            mix(2, 7, 8, 13, msg[s[12]], msg[s[13]])
            mix(3, 4, 9, 14, msg[s[14]], msg[s[15]])
        }
        for (i in 0 until 8) {
            state[i] = state[i] xor work[i] xor work[i + 8]
        }
    }

    private fun mix(
        a: Int,
        b: Int,
        c: Int,
        d: Int,
        x: Long,
        y: Long,
    ) {
        work[a] = work[a] + work[b] + x
        work[d] = (work[d] xor work[a]).rotateRight(32)
        work[c] = work[c] + work[d]
        work[b] = (work[b] xor work[c]).rotateRight(24)
        work[a] = work[a] + work[b] + y
        work[d] = (work[d] xor work[a]).rotateRight(16)
        work[c] = work[c] + work[d]
        work[b] = (work[b] xor work[c]).rotateRight(63)
    }

    private companion object {
        const val HASH_LEN_BYTES = 64
        const val BLAKE_BLOCK_BYTES = 128
        val IV =
            longArrayOf(
                0x6a09e667f3bcc908uL.toLong(),
                0xbb67ae8584caa73buL.toLong(),
                0x3c6ef372fe94f82buL.toLong(),
                0xa54ff53a5f1d36f1uL.toLong(),
                0x510e527fade682d1uL.toLong(),
                0x9b05688c2b3e6c1fuL.toLong(),
                0x1f83d9abfb41bd6buL.toLong(),
                0x5be0cd19137e2179uL.toLong(),
            )
        val SIGMA =
            arrayOf(
                intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15),
                intArrayOf(14, 10, 4, 8, 9, 15, 13, 6, 1, 12, 0, 2, 11, 7, 5, 3),
                intArrayOf(11, 8, 12, 0, 5, 2, 15, 13, 10, 14, 3, 6, 7, 1, 9, 4),
                intArrayOf(7, 9, 3, 1, 13, 12, 11, 14, 2, 6, 5, 10, 4, 0, 15, 8),
                intArrayOf(9, 0, 5, 7, 2, 4, 10, 15, 14, 1, 11, 12, 6, 8, 3, 13),
                intArrayOf(2, 12, 6, 10, 0, 11, 8, 3, 4, 13, 7, 5, 15, 14, 1, 9),
                intArrayOf(12, 5, 1, 15, 14, 13, 4, 10, 0, 7, 6, 3, 9, 2, 8, 11),
                intArrayOf(13, 11, 7, 14, 12, 1, 3, 9, 5, 0, 15, 4, 8, 6, 2, 10),
                intArrayOf(6, 15, 14, 9, 11, 3, 0, 8, 12, 2, 13, 7, 1, 4, 10, 5),
                intArrayOf(10, 2, 8, 4, 7, 6, 1, 5, 15, 11, 9, 14, 3, 12, 13, 0),
                intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15),
                intArrayOf(14, 10, 4, 8, 9, 15, 13, 6, 1, 12, 0, 2, 11, 7, 5, 3),
            )
    }
}
