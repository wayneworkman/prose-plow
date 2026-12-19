package us.theworkmans.proseplow.core.tools

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.zip.GZIPInputStream

/**
 * Pure-Kotlin POSIX `ustar` (`.tar`, plus transparent `.tar.gz` / `.tgz` gunzip on import) reader
 * and writer for the shared Markdown vault.
 *
 * Security invariants:
 * - Only validated relative `.md` files and subdirectories ([MarkdownPath]) are imported.
 * - Symbolic links, hard links, devices, FIFOs and macOS metadata entries (`__MACOSX`, `._*`,
 *   `.DS_Store`) are skipped without following links or touching the host filesystem.
 * - Single-file size ([MarkdownVault.MAX_FILE_BYTES]), file count ([MarkdownVault.MAX_FILES]),
 *   vault byte total ([MarkdownVault.MAX_TOTAL_BYTES]) and total uncompressed stream scan
 *   ([MAX_ARCHIVE_SCAN_BYTES]) are strictly bounded before memory is allocated.
 */
object MarkdownTar {

    private const val BLOCK_SIZE = 512
    private const val MAX_HEADER_META_BYTES = 8 * 1024

    /** Hard cap on total uncompressed bytes read from an imported `.tar` stream: 64 MiB. */
    const val MAX_ARCHIVE_SCAN_BYTES: Long = 64L * 1024L * 1024L

    data class ArchiveFile(
        val path: String,
        val content: String,
        val updatedAtMillis: Long = 0L,
    )

    data class UnpackedArchive(
        val files: List<ArchiveFile>,
        val directories: List<String>,
        val skippedEntries: Int,
    )

    /**
     * Writes [files] and [directories] as a deterministic POSIX `ustar` `.tar` archive to [out],
     * emitting PAX extended headers (`typeflag = 'x'`) whenever a path exceeds 100 bytes or
     * contains non-ASCII characters.
     */
    @Throws(IOException::class)
    fun write(files: List<ArchiveFile>, directories: List<String>, out: OutputStream) {
        val allDirs = sortedSetOf<String>()
        for (dir in directories) {
            val norm = MarkdownPath.normalizeDirectory(dir).getOrNull() ?: continue
            addWithParents(norm, allDirs)
        }
        val sortedFiles = files.sortedBy { it.path }
        for (file in sortedFiles) {
            val parent = file.path.substringBeforeLast('/', missingDelimiterValue = "")
            if (parent.isNotEmpty()) addWithParents(parent, allDirs)
        }

        var paxIndex = 0
        for (dir in allDirs) {
            val dirEntryName = "$dir/"
            if (needsPaxPath(dirEntryName)) {
                writePaxPathHeader(out, dirEntryName, paxIndex++)
            }
            writeUstarHeader(
                out = out,
                name = safeHeaderName(dirEntryName, isDir = true),
                size = 0L,
                mtimeSeconds = 0L,
                typeFlag = '5'.code.toByte(),
                modeOctal = "0000755",
            )
        }

        for (file in sortedFiles) {
            val contentBytes = file.content.toByteArray(Charsets.UTF_8)
            try {
                if (needsPaxPath(file.path)) {
                    writePaxPathHeader(out, file.path, paxIndex++)
                }
                val mtimeSec = (file.updatedAtMillis / 1000L).coerceAtLeast(0L)
                writeUstarHeader(
                    out = out,
                    name = safeHeaderName(file.path, isDir = false),
                    size = contentBytes.size.toLong(),
                    mtimeSeconds = mtimeSec,
                    typeFlag = '0'.code.toByte(),
                    modeOctal = "0000644",
                )
                out.write(contentBytes)
                writePadding(out, contentBytes.size.toLong())
            } finally {
                contentBytes.fill(0)
            }
        }

        // End-of-archive marker: two 512-byte zero blocks.
        val zeroBlock = ByteArray(BLOCK_SIZE)
        out.write(zeroBlock)
        out.write(zeroBlock)
        out.flush()
    }

    /**
     * Reads a `.tar` (or gzip-compressed `.tar.gz` / `.tgz`) stream from [rawInput], placing
     * unpacked paths under [baseDirectory] when non-null.
     */
    @Throws(IOException::class)
    fun read(rawInput: InputStream, baseDirectory: String? = null): UnpackedArchive {
        val normBase = if (baseDirectory.isNullOrBlank()) {
            null
        } else {
            MarkdownPath.normalizeDirectory(baseDirectory).getOrElse {
                throw IOException(it.message ?: "Invalid destination folder.")
            }
        }
        val buffered = BufferedInputStream(rawInput, 8192)
        buffered.mark(2)
        val b0 = buffered.read()
        val b1 = buffered.read()
        if (b0 < 0) {
            return UnpackedArchive(emptyList(), emptyList(), skippedEntries = 0)
        }
        buffered.reset()
        val tarStream: InputStream = if (b0 == 0x1f && b1 == 0x8b) GZIPInputStream(buffered) else buffered

        val header = ByteArray(BLOCK_SIZE)
        var scannedBytes = 0L
        var blockIndex = 0
        var pendingPaxPath: String? = null
        var pendingGnuLongName: String? = null

        val filesByPath = LinkedHashMap<String, ArchiveFile>()
        val directories = LinkedHashSet<String>()
        var skipped = 0

        while (true) {
            val readHeader = readFullyOrEof(tarStream, header)
            if (!readHeader) break
            scannedBytes += BLOCK_SIZE
            if (scannedBytes > MAX_ARCHIVE_SCAN_BYTES) {
                throw IOException("Archive exceeds maximum scan size of ${MAX_ARCHIVE_SCAN_BYTES / (1024 * 1024)} MiB.")
            }
            if (isAllZero(header)) {
                // Consume optional second zero block and stop.
                readFullyOrEof(tarStream, header)
                break
            }
            if (!verifyChecksum(header)) {
                if (blockIndex == 0) {
                    throw IOException("Selected file is not a valid .tar archive.")
                }
                throw IOException("Damaged header inside .tar archive.")
            }
            blockIndex++

            val size = parseTarNumber(header, 124, 12)
            if (size < 0L) throw IOException("Invalid entry size in .tar archive.")
            val paddedDataBytes = roundUpToBlock(size)
            if (scannedBytes + paddedDataBytes > MAX_ARCHIVE_SCAN_BYTES) {
                throw IOException("Archive exceeds maximum scan size of ${MAX_ARCHIVE_SCAN_BYTES / (1024 * 1024)} MiB.")
            }

            val mtimeSec = parseTarNumber(header, 136, 12).coerceAtLeast(0L)
            val typeFlag = header[156].toInt().and(0xff).toChar()

            if (typeFlag == 'x') {
                if (size > MAX_HEADER_META_BYTES) throw IOException("PAX header in .tar archive is too large.")
                val paxBytes = readPayload(tarStream, size.toInt(), paddedDataBytes)
                scannedBytes += paddedDataBytes
                pendingPaxPath = parsePaxPath(paxBytes) ?: pendingPaxPath
                continue
            }
            if (typeFlag == 'g') {
                if (size > MAX_HEADER_META_BYTES) throw IOException("Global PAX header in .tar archive is too large.")
                skipExact(tarStream, paddedDataBytes)
                scannedBytes += paddedDataBytes
                continue
            }
            if (typeFlag == 'L') {
                if (size > MAX_HEADER_META_BYTES) throw IOException("Long filename header in .tar archive is too large.")
                val nameBytes = readPayload(tarStream, size.toInt(), paddedDataBytes)
                scannedBytes += paddedDataBytes
                val end = nameBytes.indexOf(0.toByte()).let { if (it >= 0) it else nameBytes.size }
                pendingGnuLongName = String(nameBytes, 0, end, Charsets.UTF_8)
                continue
            }

            val rawName = pendingPaxPath ?: pendingGnuLongName ?: extractHeaderPath(header)
            pendingPaxPath = null
            pendingGnuLongName = null

            val cleanedRel = cleanArchiveRelativePath(rawName)
            if (cleanedRel == null || isIgnoredMetadataPath(cleanedRel)) {
                skipExact(tarStream, paddedDataBytes)
                scannedBytes += paddedDataBytes
                continue
            }

            val combinedPath = if (normBase != null) "$normBase/$cleanedRel" else cleanedRel
            val isDirectory = typeFlag == '5' || rawName.trimEnd().endsWith("/")

            if (isDirectory) {
                skipExact(tarStream, paddedDataBytes)
                scannedBytes += paddedDataBytes
                val normDir = MarkdownPath.normalizeDirectory(combinedPath).getOrNull()
                if (normDir != null) {
                    directories += normDir
                } else {
                    skipped++
                }
                continue
            }

            val isRegularFile = typeFlag == '0' || typeFlag == '\u0000'
            if (!isRegularFile) {
                skipExact(tarStream, paddedDataBytes)
                scannedBytes += paddedDataBytes
                skipped++
                continue
            }

            val normFile = MarkdownPath.normalizeFile(combinedPath).getOrNull()
            if (normFile == null) {
                skipExact(tarStream, paddedDataBytes)
                scannedBytes += paddedDataBytes
                skipped++
                continue
            }

            if (size > MarkdownVault.MAX_FILE_BYTES) {
                skipExact(tarStream, paddedDataBytes)
                scannedBytes += paddedDataBytes
                throw IOException("'$normFile' exceeds the ${MarkdownVault.MAX_FILE_BYTES / 1024} KiB per-file limit.")
            }

            val payload = readPayload(tarStream, size.toInt(), paddedDataBytes)
            scannedBytes += paddedDataBytes
            val text = try {
                decodeStrictUtf8(payload)
            } finally {
                payload.fill(0)
            }
            if (normFile !in filesByPath && filesByPath.size >= MarkdownVault.MAX_FILES) {
                throw IOException("Archive exceeds the maximum of ${MarkdownVault.MAX_FILES} Markdown files.")
            }
            filesByPath[normFile] = ArchiveFile(
                path = normFile,
                content = text,
                updatedAtMillis = mtimeSec * 1000L,
            )
        }

        return UnpackedArchive(
            files = filesByPath.values.toList(),
            directories = directories.toList(),
            skippedEntries = skipped,
        )
    }

    /** Reads a single `.md` stream bounded to [MarkdownVault.MAX_FILE_BYTES] and strict UTF-8. */
    @Throws(IOException::class)
    fun readBoundedMarkdownUtf8(input: InputStream): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > MarkdownVault.MAX_FILE_BYTES) {
                buf.fill(0)
                throw IOException("File exceeds maximum size of ${MarkdownVault.MAX_FILE_BYTES / 1024} KiB.")
            }
            out.write(buf, 0, n)
        }
        buf.fill(0)
        val bytes = out.toByteArray()
        return try {
            decodeStrictUtf8(bytes)
        } finally {
            bytes.fill(0)
        }
    }

    private fun decodeStrictUtf8(bytes: ByteArray): String {
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        val decoded = try {
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            throw IOException("File is not valid UTF-8 text.")
        }
        return if (decoded.startsWith("\uFEFF")) decoded.removePrefix("\uFEFF") else decoded
    }

    private fun addWithParents(dir: String, out: MutableSet<String>) {
        val parts = dir.split('/')
        var current = ""
        for (part in parts) {
            current = if (current.isEmpty()) part else "$current/$part"
            out += current
        }
    }

    private fun needsPaxPath(path: String): Boolean =
        path.any { it.code > 0x7f } || path.toByteArray(Charsets.UTF_8).size > 100

    private fun safeHeaderName(path: String, isDir: Boolean): String {
        val ascii = buildString(path.length) {
            for (ch in path) append(if (ch.code in 0x20..0x7e) ch else '_')
        }
        if (ascii.length <= 100) return ascii
        return if (isDir) {
            ascii.take(99).trimEnd('/') + "/"
        } else {
            val tail = ascii.substringAfterLast('/')
            tail.takeLast(100)
        }
    }

    private fun writePaxPathHeader(out: OutputStream, path: String, index: Int) {
        val record = formatPaxRecord("path", path).toByteArray(Charsets.UTF_8)
        writeUstarHeader(
            out = out,
            name = "PaxHeader/$index",
            size = record.size.toLong(),
            mtimeSeconds = 0L,
            typeFlag = 'x'.code.toByte(),
            modeOctal = "0000644",
        )
        out.write(record)
        writePadding(out, record.size.toLong())
    }

    private fun formatPaxRecord(key: String, value: String): String {
        val bodyBytes = " $key=$value\n".toByteArray(Charsets.UTF_8).size
        var total = bodyBytes + bodyBytes.toString().length
        total = bodyBytes + total.toString().length
        return "$total $key=$value\n"
    }

    private fun writeUstarHeader(
        out: OutputStream,
        name: String,
        size: Long,
        mtimeSeconds: Long,
        typeFlag: Byte,
        modeOctal: String,
    ) {
        val block = ByteArray(BLOCK_SIZE)
        writeAscii(block, 0, 100, name)
        writeAscii(block, 100, 8, modeOctal)
        writeOctal(block, 108, 8, 0L)
        writeOctal(block, 116, 8, 0L)
        writeOctal(block, 124, 12, size)
        writeOctal(block, 136, 12, mtimeSeconds)
        for (i in 148 until 156) block[i] = ' '.code.toByte()
        block[156] = typeFlag
        writeAscii(block, 257, 6, "ustar")
        block[263] = '0'.code.toByte()
        block[264] = '0'.code.toByte()

        var sum = 0L
        for (b in block) sum += b.toInt().and(0xff)
        val chk = sum.toString(8).padStart(6, '0')
        val chkBytes = chk.toByteArray(Charsets.US_ASCII)
        System.arraycopy(chkBytes, 0, block, 148, minOf(chkBytes.size, 6))
        block[154] = 0
        block[155] = ' '.code.toByte()
        out.write(block)
    }

    private fun writeAscii(block: ByteArray, offset: Int, maxLen: Int, value: String) {
        val bytes = value.toByteArray(Charsets.US_ASCII)
        System.arraycopy(bytes, 0, block, offset, minOf(bytes.size, maxLen))
    }

    private fun writeOctal(block: ByteArray, offset: Int, fieldLen: Int, value: Long) {
        val digits = fieldLen - 1
        val oct = value.coerceAtLeast(0L).toString(8).padStart(digits, '0').takeLast(digits)
        writeAscii(block, offset, digits, oct)
        block[offset + digits] = 0
    }

    private fun writePadding(out: OutputStream, size: Long) {
        val rem = (size % BLOCK_SIZE).toInt()
        if (rem != 0) {
            out.write(ByteArray(BLOCK_SIZE - rem))
        }
    }

    private fun roundUpToBlock(size: Long): Long {
        val rem = size % BLOCK_SIZE
        return if (rem == 0L) size else size + (BLOCK_SIZE - rem)
    }

    private fun isAllZero(block: ByteArray): Boolean {
        for (b in block) if (b.toInt() != 0) return false
        return true
    }

    private fun verifyChecksum(header: ByteArray): Boolean {
        val stored = parseTarNumber(header, 148, 8)
        if (stored < 0L) return false
        var unsignedSum = 0L
        var signedSum = 0L
        for (i in 0 until BLOCK_SIZE) {
            if (i in 148 until 156) {
                unsignedSum += ' '.code
                signedSum += ' '.code
            } else {
                unsignedSum += header[i].toInt().and(0xff)
                signedSum += header[i].toInt()
            }
        }
        return stored == unsignedSum || stored == signedSum
    }

    private fun parseTarNumber(block: ByteArray, offset: Int, length: Int): Long {
        val first = block[offset].toInt().and(0xff)
        if (first and 0x80 != 0) {
            // GNU base-256 positive integer encoding.
            var value = (first and 0x7f).toLong()
            for (i in 1 until length) {
                if (value > Long.MAX_VALUE shr 8) return -1L
                value = (value shl 8) or block[offset + i].toInt().and(0xff).toLong()
            }
            return value
        }
        var start = offset
        val limit = offset + length
        while (start < limit && (block[start] == 0.toByte() || block[start] == ' '.code.toByte())) start++
        var end = start
        while (end < limit && block[end] != 0.toByte() && block[end] != ' '.code.toByte()) end++
        if (start == end) return 0L
        val text = String(block, start, end - start, Charsets.US_ASCII)
        return text.toLongOrNull(8) ?: -1L
    }

    private fun extractHeaderPath(header: ByteArray): String {
        val name = readCString(header, 0, 100)
        val magic = readCString(header, 257, 6)
        if (magic.startsWith("ustar")) {
            val prefix = readCString(header, 345, 155)
            if (prefix.isNotEmpty()) return "$prefix/$name"
        }
        return name
    }

    private fun readCString(block: ByteArray, offset: Int, maxLen: Int): String {
        var end = offset
        val limit = offset + maxLen
        while (end < limit && block[end].toInt() != 0) end++
        return String(block, offset, end - offset, Charsets.UTF_8)
    }

    private fun parsePaxPath(bytes: ByteArray): String? {
        val text = String(bytes, Charsets.UTF_8)
        var pos = 0
        var found: String? = null
        while (pos < text.length) {
            val space = text.indexOf(' ', pos)
            if (space <= pos) break
            val byteLen = text.substring(pos, space).toIntOrNull() ?: break
            if (byteLen <= 0) break
            // Advance by UTF-8 byte count from pos to find exact record end.
            val restBytes = bytes.copyOfRange(
                text.substring(0, pos).toByteArray(Charsets.UTF_8).size,
                bytes.size,
            )
            if (byteLen > restBytes.size) break
            val record = String(restBytes, 0, byteLen, Charsets.UTF_8)
            val body = record.substringAfter(' ', missingDelimiterValue = "").removeSuffix("\n")
            val eq = body.indexOf('=')
            if (eq > 0 && body.substring(0, eq) == "path") {
                found = body.substring(eq + 1)
            }
            pos += record.length
        }
        return found
    }

    private fun cleanArchiveRelativePath(raw: String): String? {
        var s = raw.trim().replace('\\', '/')
        while (s.startsWith("./")) s = s.removePrefix("./")
        s = s.trimStart('/').trimEnd('/')
        return s.ifEmpty { null }
    }

    private fun isIgnoredMetadataPath(cleaned: String): Boolean {
        val segments = cleaned.split('/')
        if (segments.firstOrNull() == "__MACOSX") return true
        val leaf = segments.last()
        return leaf == ".DS_Store" || leaf.startsWith("._")
    }

    @Throws(IOException::class)
    private fun readFullyOrEof(input: InputStream, buffer: ByteArray): Boolean {
        var offset = 0
        while (offset < buffer.size) {
            val n = input.read(buffer, offset, buffer.size - offset)
            if (n < 0) {
                if (offset == 0) return false
                throw EOFException("Truncated .tar archive.")
            }
            offset += n
        }
        return true
    }

    @Throws(IOException::class)
    private fun readPayload(input: InputStream, size: Int, paddedBytes: Long): ByteArray {
        val out = ByteArray(size)
        var offset = 0
        while (offset < size) {
            val n = input.read(out, offset, size - offset)
            if (n < 0) throw EOFException("Truncated entry inside .tar archive.")
            offset += n
        }
        val padding = paddedBytes - size
        if (padding > 0L) skipExact(input, padding)
        return out
    }

    @Throws(IOException::class)
    private fun skipExact(input: InputStream, bytes: Long) {
        var remaining = bytes
        val scratch = ByteArray(4096)
        while (remaining > 0L) {
            val step = minOf(remaining, scratch.size.toLong()).toInt()
            val n = input.read(scratch, 0, step)
            if (n < 0) throw EOFException("Truncated .tar archive.")
            remaining -= n
        }
    }
}
