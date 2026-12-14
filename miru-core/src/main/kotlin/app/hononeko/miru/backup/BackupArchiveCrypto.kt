package app.hononeko.miru.backup

import app.hononeko.miru.auth.CredentialCrypto
import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Constant-memory streaming AES-256-GCM archive encryption (`MIRUENC1`) for off-site backup files.
 *
 * Binary layout:
 * - Header (57 bytes):
 *   - 8 bytes: ASCII magic `"MIRUENC1"`
 *   - 1 byte: format version (`0x01`)
 *   - 4 bytes (big-endian int): `chunkSize` (default 65,536 bytes)
 *   - 32 bytes: random HKDF-SHA256 salt
 *   - 12 bytes: random 96-bit base nonce
 * - Repeated chunks until EOF (always at least one final chunk):
 *   - 4 bytes (big-endian int): plaintext length (`0..chunkSize`)
 *   - 1 byte: flags (`0x01` = final chunk, `0x00` = non-final)
 *   - `plaintextLen + 16` bytes: AES-256-GCM ciphertext + 128-bit authentication tag
 *   - Nonce per chunk: `baseNonce XOR (bigEndian64(chunkIndex) in bytes 4..11)`
 *   - AAD per chunk (17 bytes): `"MIRUENC1"` (8B) || `chunkIndex` (8B BE) || `flags` (1B)
 */
object BackupArchiveCrypto {
    val MAGIC: ByteArray = "MIRUENC1".toByteArray(StandardCharsets.US_ASCII)
    const val FORMAT_VERSION: Byte = 1
    const val DEFAULT_CHUNK_SIZE: Int = 64 * 1024
    const val MIN_CHUNK_SIZE: Int = 4 * 1024
    const val MAX_CHUNK_SIZE: Int = 16 * 1024 * 1024
    private const val SALT_BYTES = 32
    private const val NONCE_BYTES = 12
    private const val TAG_BITS = 128
    private const val TAG_BYTES = TAG_BITS / 8
    private const val FLAG_CONTINUATION: Byte = 0
    private const val FLAG_FINAL: Byte = 1
    private const val HKDF_INFO = "miru-backup-archive-v1"
    private const val AES_ALGORITHM = "AES"
    private const val CIPHER_TRANSFORMATION = "AES/GCM/NoPadding"
    private const val HMAC_SHA256 = "HmacSHA256"
    private val OWNER_ONLY_PERMS = PosixFilePermissions.fromString("rw-------")
    private val secureRandom = SecureRandom()

    data class EncryptedFileStats(
        val encryptedSizeBytes: Long,
        val encryptedSha256: String,
    )

    suspend fun encryptFile(
        inputPath: Path,
        outputPath: Path,
        masterKey: String?,
        chunkSize: Int = DEFAULT_CHUNK_SIZE,
    ): Either<MiruError, EncryptedFileStats> =
        either {
            val key = CredentialCrypto.validateKey(masterKey).bind()
            ensure(chunkSize in MIN_CHUNK_SIZE..MAX_CHUNK_SIZE) {
                MiruError.ValidationError("Invalid encryption chunk size: $chunkSize")
            }
            withContext(Dispatchers.IO) {
                Either
                    .catch {
                        val salt = ByteArray(SALT_BYTES).also { secureRandom.nextBytes(it) }
                        val baseNonce = ByteArray(NONCE_BYTES).also { secureRandom.nextBytes(it) }
                        val keySpec = deriveArchiveKey(key, salt)
                        val sha256 = MessageDigest.getInstance("SHA-256")
                        val readBuf = ByteArray(chunkSize)
                        val lookaheadBuf = ByteArray(chunkSize)

                        Files.newInputStream(inputPath, StandardOpenOption.READ).use { rawIn ->
                            BufferedInputStream(rawIn, chunkSize).use { input ->
                                Files
                                    .newOutputStream(
                                        outputPath,
                                        StandardOpenOption.CREATE_NEW,
                                        StandardOpenOption.WRITE,
                                    ).use { rawOut ->
                                        val digestOut = java.security.DigestOutputStream(BufferedOutputStream(rawOut, chunkSize), sha256)
                                        DataOutputStream(digestOut).use { out ->
                                            out.write(MAGIC)
                                            out.writeByte(FORMAT_VERSION.toInt())
                                            out.writeInt(chunkSize)
                                            out.write(salt)
                                            out.write(baseNonce)

                                            var chunkIndex = 0L
                                            var curLen = readFullyUpTo(input, readBuf)
                                            while (true) {
                                                currentCoroutineContext().ensureActive()
                                                if (curLen <= 0) {
                                                    // Emit final empty chunk for 0-byte inputs
                                                    writeEncryptedChunk(
                                                        out = out,
                                                        keySpec = keySpec,
                                                        baseNonce = baseNonce,
                                                        chunkIndex = chunkIndex,
                                                        plaintext = readBuf,
                                                        plaintextLen = 0,
                                                        isFinal = true,
                                                    )
                                                    break
                                                }
                                                val nextLen = readFullyUpTo(input, lookaheadBuf)
                                                val isFinal = nextLen <= 0
                                                writeEncryptedChunk(
                                                    out = out,
                                                    keySpec = keySpec,
                                                    baseNonce = baseNonce,
                                                    chunkIndex = chunkIndex,
                                                    plaintext = readBuf,
                                                    plaintextLen = curLen,
                                                    isFinal = isFinal,
                                                )
                                                chunkIndex++
                                                if (isFinal) break
                                                System.arraycopy(lookaheadBuf, 0, readBuf, 0, nextLen)
                                                curLen = nextLen
                                            }
                                            out.flush()
                                        }
                                    }
                            }
                        }
                        Either.catch { Files.setPosixFilePermissions(outputPath, OWNER_ONLY_PERMS) }.fold(ifLeft = {}, ifRight = {})
                        EncryptedFileStats(
                            encryptedSizeBytes = Files.size(outputPath),
                            encryptedSha256 = sha256.digest().toHex(),
                        )
                    }.mapLeft { ex ->
                        MiruError.InternalError(
                            message = "Failed to encrypt backup archive: ${ex.message ?: ex.javaClass.simpleName}",
                            cause = ex,
                        )
                    }
            }.bind()
        }

    @Suppress("LongMethod")
    suspend fun decryptFile(
        inputPath: Path,
        outputPath: Path,
        masterKey: String?,
    ): Either<MiruError, Long> =
        either {
            val key = CredentialCrypto.validateKey(masterKey).bind()
            withContext(Dispatchers.IO) {
                Either
                    .catch {
                        Files.newInputStream(inputPath, StandardOpenOption.READ).use { rawIn ->
                            DataInputStream(BufferedInputStream(rawIn, DEFAULT_CHUNK_SIZE)).use { input ->
                                val magic = ByteArray(MAGIC.size)
                                input.readFully(magic)
                                require(magic.contentEquals(MAGIC)) { "Invalid encrypted backup header magic" }

                                val version = input.readByte()
                                require(version == FORMAT_VERSION) { "Unsupported encrypted backup version: $version" }

                                val chunkSize = input.readInt()
                                require(chunkSize in MIN_CHUNK_SIZE..MAX_CHUNK_SIZE) {
                                    "Invalid encrypted backup chunk size: $chunkSize"
                                }

                                val salt = ByteArray(SALT_BYTES)
                                input.readFully(salt)
                                val baseNonce = ByteArray(NONCE_BYTES)
                                input.readFully(baseNonce)

                                val keySpec = deriveArchiveKey(key, salt)
                                var totalWritten = 0L
                                var chunkIndex = 0L
                                var sawFinal = false

                                Files
                                    .newOutputStream(
                                        outputPath,
                                        StandardOpenOption.CREATE,
                                        StandardOpenOption.TRUNCATE_EXISTING,
                                        StandardOpenOption.WRITE,
                                    ).use { rawOut ->
                                        BufferedOutputStream(rawOut, DEFAULT_CHUNK_SIZE).use { out ->
                                            while (!sawFinal) {
                                                currentCoroutineContext().ensureActive()
                                                val plaintextLen = input.readInt()
                                                require(plaintextLen in 0..chunkSize) {
                                                    "Invalid chunk length $plaintextLen (max $chunkSize)"
                                                }
                                                val flags = input.readByte()
                                                require(flags == FLAG_CONTINUATION || flags == FLAG_FINAL) {
                                                    "Invalid chunk flags: $flags"
                                                }
                                                val ciphertext = ByteArray(plaintextLen + TAG_BYTES)
                                                input.readFully(ciphertext)

                                                val isFinal = flags == FLAG_FINAL
                                                val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
                                                cipher.init(
                                                    Cipher.DECRYPT_MODE,
                                                    keySpec,
                                                    GCMParameterSpec(TAG_BITS, deriveChunkNonce(baseNonce, chunkIndex)),
                                                )
                                                cipher.updateAAD(buildChunkAad(chunkIndex, flags))
                                                val plaintext = cipher.doFinal(ciphertext)
                                                require(plaintext.size == plaintextLen) {
                                                    "Decrypted chunk size mismatch"
                                                }
                                                if (plaintextLen > 0) {
                                                    out.write(plaintext)
                                                    totalWritten += plaintextLen
                                                }
                                                chunkIndex++
                                                sawFinal = isFinal
                                            }
                                            // Reject trailing data after final chunk
                                            require(input.read() == -1) {
                                                "Unexpected trailing data after final encrypted chunk"
                                            }
                                            out.flush()
                                        }
                                    }
                                Either.catch { Files.setPosixFilePermissions(outputPath, OWNER_ONLY_PERMS) }.fold(ifLeft = {}, ifRight = {})
                                totalWritten
                            }
                        }
                    }.mapLeft { ex ->
                        Either.catch { Files.deleteIfExists(outputPath) }.fold(ifLeft = {}, ifRight = {})
                        when (ex) {
                            is GeneralSecurityException ->
                                MiruError.ValidationError(
                                    "Backup decryption failed: wrong encryption key or tampered/corrupt archive",
                                )

                            is EOFException ->
                                MiruError.ValidationError(
                                    "Backup decryption failed: archive is truncated",
                                )

                            is IllegalArgumentException ->
                                MiruError.ValidationError(
                                    "Backup decryption failed: ${ex.message ?: "invalid archive format"}",
                                )

                            else ->
                                MiruError.InternalError(
                                    message = "Failed to decrypt backup archive: ${ex.message ?: ex.javaClass.simpleName}",
                                    cause = ex,
                                )
                        }
                    }
            }.bind()
        }

    private fun writeEncryptedChunk(
        out: DataOutputStream,
        keySpec: SecretKeySpec,
        baseNonce: ByteArray,
        chunkIndex: Long,
        plaintext: ByteArray,
        plaintextLen: Int,
        isFinal: Boolean,
    ) {
        val flags = if (isFinal) FLAG_FINAL else FLAG_CONTINUATION
        val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
        cipher.init(
            Cipher.ENCRYPT_MODE,
            keySpec,
            GCMParameterSpec(TAG_BITS, deriveChunkNonce(baseNonce, chunkIndex)),
        )
        cipher.updateAAD(buildChunkAad(chunkIndex, flags))
        val ciphertext = cipher.doFinal(plaintext, 0, plaintextLen)
        out.writeInt(plaintextLen)
        out.writeByte(flags.toInt())
        out.write(ciphertext)
    }

    private fun readFullyUpTo(
        input: BufferedInputStream,
        buffer: ByteArray,
    ): Int {
        var offset = 0
        while (offset < buffer.size) {
            val read = input.read(buffer, offset, buffer.size - offset)
            if (read < 0) break
            offset += read
        }
        return offset
    }

    private fun deriveArchiveKey(
        masterKey: String,
        salt: ByteArray,
    ): SecretKeySpec {
        val prk = hmacSha256(key = salt, data = masterKey.toByteArray(StandardCharsets.UTF_8))
        val info = HKDF_INFO.toByteArray(StandardCharsets.UTF_8)
        val expandInput = ByteArray(info.size + 1)
        System.arraycopy(info, 0, expandInput, 0, info.size)
        expandInput[info.size] = 1
        val okm = hmacSha256(key = prk, data = expandInput)
        return SecretKeySpec(okm, AES_ALGORITHM)
    }

    private fun hmacSha256(
        key: ByteArray,
        data: ByteArray,
    ): ByteArray {
        val mac = Mac.getInstance(HMAC_SHA256)
        mac.init(SecretKeySpec(key, HMAC_SHA256))
        return mac.doFinal(data)
    }

    private fun deriveChunkNonce(
        baseNonce: ByteArray,
        chunkIndex: Long,
    ): ByteArray {
        val nonce = baseNonce.copyOf()
        for (i in 0 until 8) {
            val shift = (7 - i) * 8
            val idxByte = ((chunkIndex ushr shift) and 0xFFL).toInt()
            nonce[4 + i] = (nonce[4 + i].toInt() xor idxByte).toByte()
        }
        return nonce
    }

    private fun buildChunkAad(
        chunkIndex: Long,
        flags: Byte,
    ): ByteArray =
        ByteBuffer
            .allocate(MAGIC.size + Long.SIZE_BYTES + 1)
            .put(MAGIC)
            .putLong(chunkIndex)
            .put(flags)
            .array()

    private fun ByteArray.toHex(): String = joinToString("") { b -> String.format(Locale.US, "%02x", b) }
}
