package us.theworkmans.proseplow.core.usb

import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Thrown when a candidate file is not a valid encrypted `"PPB"` v1 `.proseplow` backup bundle. */
class InvalidPpbBackupException(message: String) : IOException(message)

/** Thrown when the peer `adbd` `sync:` service rejects a `SEND` request with `FAIL`. */
class AdbSyncFailedException(val peerMessage: String) : AdbException(
    if (peerMessage.isEmpty()) "ADB sync push failed" else "ADB sync push failed: $peerMessage",
)

/**
 * Pure-Kotlin validator for the 33-byte `"PPB"` v1 outer header of an encrypted `.proseplow`
 * backup bundle, plus safe `.proseplow` destination filename sanitisation.
 *
 * Enforces the exact wire format and KDF bounds of `BackupHeader` before any file can be attached
 * in the UI or streamed over USB `sync:`, guaranteeing that plaintext or non-backup files are
 * never sent.
 */
object PpbBackupValidator {
    const val HEADER_BYTES: Int = 33
    const val VERSION_V1: Byte = 0x01
    const val FLAG_NONE: Byte = 0x00
    const val FLAG_REQUIRES_EXPORT_KEY: Byte = 0x01
    const val MIN_PARALLELISM: Int = 1
    const val MAX_PARALLELISM: Int = 8
    const val MAX_ITERATIONS: Int = 16
    const val DEFAULT_MIN_MEMORY_KIB: Int = 262_144
    const val MAX_MEMORY_KIB: Int = 524_288
    const val MAX_BACKUP_FILE_BYTES: Long = 256L * 1024L * 1024L
    const val DEFAULT_FILE_NAME: String = "prose-plow-backup.proseplow"
    const val EXTENSION: String = ".proseplow"

    private const val MAX_FILE_NAME_LENGTH: Int = 96

    /** True when the first 33 bytes of [bytes] form a valid `"PPB"` v1 backup outer header. */
    fun isValidHeader(bytes: ByteArray, minMemoryKiB: Int = DEFAULT_MIN_MEMORY_KIB): Boolean {
        if (bytes.size < HEADER_BYTES) return false
        if (bytes[0] != 'P'.code.toByte() || bytes[1] != 'P'.code.toByte() || bytes[2] != 'B'.code.toByte()) {
            return false
        }
        if (bytes[3] != VERSION_V1) return false
        val flags = bytes[4]
        if (flags != FLAG_NONE && flags != FLAG_REQUIRES_EXPORT_KEY) return false

        val bb = ByteBuffer.wrap(bytes, 5, 12).order(ByteOrder.BIG_ENDIAN)
        val memoryKiB = bb.int
        val iterations = bb.int
        val parallelism = bb.int

        if (parallelism !in MIN_PARALLELISM..MAX_PARALLELISM) return false
        if (iterations !in 1..MAX_ITERATIONS) return false
        val floor = maxOf(minMemoryKiB, 8 * parallelism)
        if (memoryKiB !in floor..MAX_MEMORY_KIB) return false
        if (memoryKiB % (4 * parallelism) != 0) return false
        return true
    }

    /**
     * Reads exact 33 bytes from [input] and validates them as a `"PPB"` v1 outer header.
     *
     * @return the validated 33-byte header array.
     * @throws InvalidPpbBackupException if [input] has fewer than 33 bytes or fails header checks.
     */
    @Throws(IOException::class)
    fun readAndValidateHeader(
        input: InputStream,
        minMemoryKiB: Int = DEFAULT_MIN_MEMORY_KIB,
    ): ByteArray {
        val header = ByteArray(HEADER_BYTES)
        var offset = 0
        while (offset < HEADER_BYTES) {
            val n = input.read(header, offset, HEADER_BYTES - offset)
            if (n < 0) {
                throw InvalidPpbBackupException("File is shorter than a Prose Plow backup header")
            }
            offset += n
        }
        if (!isValidHeader(header, minMemoryKiB)) {
            throw InvalidPpbBackupException("File is not a valid encrypted Prose Plow backup")
        }
        return header
    }

    /**
     * Sanitises an arbitrary display name into a safe `[A-Za-z0-9._-]+` basename ending in
     * `.proseplow` (defaulting to [DEFAULT_FILE_NAME]), preventing path traversal or shell/sync
     * delimiter injection in `/sdcard/Download/<name>,33188`.
     */
    fun sanitizeFileName(rawName: String?): String {
        val leaf = rawName
            .orEmpty()
            .trim()
            .substringAfterLast('/')
            .substringAfterLast('\\')
        val withoutExt = if (leaf.endsWith(EXTENSION, ignoreCase = true)) {
            leaf.dropLast(EXTENSION.length)
        } else {
            leaf
        }
        val cleanedStem = buildString(withoutExt.length) {
            for (ch in withoutExt) {
                when {
                    ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '.' || ch == '_' || ch == '-' ->
                        append(ch)
                    ch.isWhitespace() -> append('-')
                    else -> append('_')
                }
            }
        }
            .trim('.', '_', '-')
            .replace(Regex("""[._-]{2,}"""), "-")
            .take(MAX_FILE_NAME_LENGTH - EXTENSION.length)
            .trim('.', '_', '-')

        return if (cleanedStem.isEmpty()) DEFAULT_FILE_NAME else "$cleanedStem$EXTENSION"
    }
}

/**
 * Pushes a `"PPB"`-validated encrypted `.proseplow` backup file to `/sdcard/Download/<name>` on
 * the recipient phone over the ADB `sync:` sub-protocol (`SEND` -> `DATA` chunks `<= 64 KiB` ->
 * `DONE` -> `OKAY` / `FAIL` -> `QUIT`).
 */
object AdbSyncPush {

    /** Maximum payload bytes per `SYNC` `DATA` frame (`64 KiB` per AOSP `file_sync_service.h`). */
    const val SYNC_DATA_MAX: Int = 64 * 1024

    /** Decimal representation of POSIX regular-file mode `0100644` (`S_IFREG | 0644`). */
    const val REGULAR_FILE_MODE_DECIMAL: Int = 33188

    const val DOWNLOADS_DIR: String = "/sdcard/Download"

    /** Minimum read timeout for `ID_DONE` final storage flush on the recipient device. */
    const val MIN_SYNC_DONE_TIMEOUT_MILLIS: Long = 60_000L

    /**
     * Validates the outer 33-byte `"PPB"` v1 header of [openStream] before opening `sync:` and
     * streams the exact [totalBytes] to `/sdcard/Download/<sanitizedFileName>`.
     *
     * @return the sanitised filename written inside `/sdcard/Download/`.
     */
    @Throws(IOException::class)
    fun pushEncryptedBackup(
        connection: AdbConnection,
        fileName: String?,
        totalBytes: Long,
        mtimeSeconds: Int,
        openStream: () -> InputStream,
        minMemoryKiB: Int = PpbBackupValidator.DEFAULT_MIN_MEMORY_KIB,
        doneTimeoutMillis: Long = maxOf(
            connection.defaultPacketTimeoutMillis(),
            MIN_SYNC_DONE_TIMEOUT_MILLIS,
        ),
        onProgress: (bytesSent: Long, totalBytes: Long) -> Unit = { _, _ -> },
        checkCancelled: () -> Unit = {},
    ): String {
        if (totalBytes <= PpbBackupValidator.HEADER_BYTES || totalBytes > PpbBackupValidator.MAX_BACKUP_FILE_BYTES) {
            throw InvalidPpbBackupException("Backup file size $totalBytes is outside valid bounds")
        }
        val safeName = PpbBackupValidator.sanitizeFileName(fileName)
        val remoteSpec = "$DOWNLOADS_DIR/$safeName,$REGULAR_FILE_MODE_DECIMAL"
        val safeMtime = mtimeSeconds.coerceAtLeast(0)

        checkCancelled()
        openStream().use { input ->
            // Validate the 33-byte PPB v1 header BEFORE opening any ADB stream.
            val header = PpbBackupValidator.readAndValidateHeader(input, minMemoryKiB)

            connection.openStream("sync:", checkCancelled = checkCancelled).use { stream ->
                val specBytes = remoteSpec.toByteArray(Charsets.UTF_8)
                stream.writeAll(
                    buffer = buildSyncFrame(ID_SEND, specBytes.size, specBytes, 0, specBytes.size),
                    checkCancelled = checkCancelled,
                )

                onProgress(0L, totalBytes)
                val maxChunk = minOf(
                    SYNC_DATA_MAX,
                    (connection.negotiatedMaxData - 8).coerceAtLeast(1024),
                )
                val frameBuffer = ByteArray(8 + maxChunk)
                ID_DATA.copyInto(frameBuffer, 0)

                var totalSent = 0L

                // First DATA chunk begins with the already-validated 33-byte PPB header.
                header.copyInto(frameBuffer, destinationOffset = 8)
                var firstChunkLen = header.size
                while (firstChunkLen < maxChunk && totalSent + firstChunkLen < totalBytes) {
                    val want = minOf(
                        (maxChunk - firstChunkLen).toLong(),
                        totalBytes - firstChunkLen,
                    ).toInt()
                    val n = input.read(frameBuffer, 8 + firstChunkLen, want)
                    if (n < 0) break
                    if (n == 0) continue
                    firstChunkLen += n
                }
                putIntLe(frameBuffer, 4, firstChunkLen)
                stream.writeAll(
                    buffer = frameBuffer,
                    offset = 0,
                    length = 8 + firstChunkLen,
                    checkCancelled = checkCancelled,
                )
                totalSent += firstChunkLen
                onProgress(totalSent, totalBytes)

                while (totalSent < totalBytes) {
                    checkCancelled()
                    val want = minOf(maxChunk.toLong(), totalBytes - totalSent).toInt()
                    val n = input.read(frameBuffer, 8, want)
                    if (n < 0) {
                        throw IOException("Backup stream ended early at $totalSent of $totalBytes bytes")
                    }
                    if (n == 0) continue
                    putIntLe(frameBuffer, 4, n)
                    stream.writeAll(
                        buffer = frameBuffer,
                        offset = 0,
                        length = 8 + n,
                        checkCancelled = checkCancelled,
                    )
                    totalSent += n
                    onProgress(totalSent, totalBytes)
                }

                if (input.read() >= 0) {
                    throw IOException("Backup stream exceeded expected $totalBytes bytes")
                }

                val doneFrame = ByteArray(8)
                ID_DONE.copyInto(doneFrame, 0)
                putIntLe(doneFrame, 4, safeMtime)
                stream.writeAll(doneFrame, checkCancelled = checkCancelled)

                val statusHeader = stream.readExactBytes(
                    length = 8,
                    timeoutMillis = doneTimeoutMillis,
                    checkCancelled = checkCancelled,
                )
                val statusId = statusHeader.copyOfRange(0, 4)
                val msgLen = getIntLe(statusHeader, 4)

                when {
                    statusId.contentEquals(ID_OKAY) -> {
                        sendQuitQuietly(stream)
                        return safeName
                    }
                    statusId.contentEquals(ID_FAIL) -> {
                        val boundedLen = msgLen.coerceIn(0, MAX_FAIL_MESSAGE_BYTES)
                        val detail = if (boundedLen > 0) {
                            runCatching {
                                stream.readExactBytes(boundedLen, checkCancelled = checkCancelled)
                                    .toString(Charsets.UTF_8)
                                    .filter { it.code in 0x20..0x7E }
                                    .trim()
                            }.getOrDefault("")
                        } else {
                            ""
                        }
                        sendQuitQuietly(stream)
                        throw AdbSyncFailedException(detail)
                    }
                    else -> {
                        throw AdbProtocolException("Unexpected ADB sync status response")
                    }
                }
            }
        }
    }

    private const val MAX_FAIL_MESSAGE_BYTES: Int = 1024

    private val ID_SEND: ByteArray = byteArrayOf('S'.code.toByte(), 'E'.code.toByte(), 'N'.code.toByte(), 'D'.code.toByte())
    private val ID_DATA: ByteArray = byteArrayOf('D'.code.toByte(), 'A'.code.toByte(), 'T'.code.toByte(), 'A'.code.toByte())
    private val ID_DONE: ByteArray = byteArrayOf('D'.code.toByte(), 'O'.code.toByte(), 'N'.code.toByte(), 'E'.code.toByte())
    private val ID_OKAY: ByteArray = byteArrayOf('O'.code.toByte(), 'K'.code.toByte(), 'A'.code.toByte(), 'Y'.code.toByte())
    private val ID_FAIL: ByteArray = byteArrayOf('F'.code.toByte(), 'A'.code.toByte(), 'I'.code.toByte(), 'L'.code.toByte())
    private val ID_QUIT: ByteArray = byteArrayOf('Q'.code.toByte(), 'U'.code.toByte(), 'I'.code.toByte(), 'T'.code.toByte())

    private fun buildSyncFrame(
        id: ByteArray,
        arg: Int,
        payload: ByteArray,
        offset: Int,
        length: Int,
    ): ByteArray {
        val out = ByteArray(8 + length)
        id.copyInto(out, 0)
        putIntLe(out, 4, arg)
        if (length > 0) {
            payload.copyInto(out, destinationOffset = 8, startIndex = offset, endIndex = offset + length)
        }
        return out
    }

    private fun sendQuitQuietly(stream: AdbStream) {
        try {
            val quit = ByteArray(8)
            ID_QUIT.copyInto(quit, 0)
            stream.writeAll(quit)
        } catch (_: IOException) {
            // Stream is closing in any case.
        }
    }

    private fun putIntLe(dest: ByteArray, offset: Int, value: Int) {
        dest[offset] = (value and 0xFF).toByte()
        dest[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        dest[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        dest[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }

    private fun getIntLe(src: ByteArray, offset: Int): Int =
        (src[offset].toInt() and 0xFF) or
            ((src[offset + 1].toInt() and 0xFF) shl 8) or
            ((src[offset + 2].toInt() and 0xFF) shl 16) or
            ((src[offset + 3].toInt() and 0xFF) shl 24)
}
