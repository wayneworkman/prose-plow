package us.theworkmans.proseplow.data

import us.theworkmans.proseplow.security.AppFiles
import us.theworkmans.proseplow.security.BackupArchive
import us.theworkmans.proseplow.security.BackupHeader
import us.theworkmans.proseplow.security.BackupKeyDerivation
import us.theworkmans.proseplow.security.BackupPolicyMetadata
import us.theworkmans.proseplow.security.BlobCipher
import us.theworkmans.proseplow.security.ChunkCipher
import us.theworkmans.proseplow.security.InvalidBackupBundleException
import us.theworkmans.proseplow.security.Purposes
import us.theworkmans.proseplow.security.SealedStream
import us.theworkmans.proseplow.security.StreamOpener
import us.theworkmans.proseplow.security.StreamSealer
import us.theworkmans.proseplow.security.UndecryptableException
import us.theworkmans.proseplow.security.deleteOrThrow
import us.theworkmans.proseplow.security.syncDirectory
import us.theworkmans.proseplow.security.wipe
import us.theworkmans.proseplow.security.writeAtomically
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes

/**
 * Portable single-file encrypted `.proseplow` backup bundle exporter and atomic restorer
 * ([BackupArchive]).
 *
 * Outer wire format (`"PPB"` v1):
 * - 33-byte [BackupHeader] (`"PPB"` | `0x01` | `flags` | `memoryKiB` | `iterations` |
 *   `parallelism` | 16-byte `salt`), mixed in full into the `HKDF-SHA256` `info` parameter of
 *   [BackupKeyDerivation];
 * - `backup:v1` [SealedStream] (`"PPS"` v1, 28-byte stream header + 4 MiB AES-256-GCM chunks).
 *
 * Inner authenticated plaintext stream (`"PPR"` v1):
 * - 4-byte preamble `"PPR"` (`0x50 0x50 0x52`) + `0x01`;
 * - record 0 (`TYPE_METADATA = 0x01`): 32-byte [BackupPolicyMetadata];
 * - zero or more store records (`TYPE_SETTINGS`, `TYPE_SESSION_INDEX`, `TYPE_SESSION`,
 *   `TYPE_PINNED_SESSION`, `TYPE_NOTE_INDEX`, `TYPE_NOTE`, `TYPE_TRUSTED_CERTS`,
 *   `TYPE_BRAVE_KEY`, `TYPE_TIMERS`, `TYPE_SCHEDULES`), each framed uniformly as
 *   `type (1) | idLen (2) | id (idLen) | lastModifiedMillis (8) | payloadLen (4) | payload`;
 * - mandatory final record (`TYPE_END = 0xFF`) with zero id, zero timestamp, zero payload, and no
 *   trailing bytes after it.
 *
 * Deliberately excluded from export: `model-memory/` (gigabyte build-bound KV cache), `kept/`,
 * `armed-jobs/` (device Keystore-bound), and `inbox-priv.enc` / `pending-inbox/` (ingested before
 * export and freshly provisioned on restore).
 */
class BackupBundle(
    private val files: AppFiles,
    private val minMemoryKiB: Int = us.theworkmans.proseplow.security.Argon2id.DEFAULT_MEMORY_KIB,
) : BackupArchive {

    private val stagingDir: File = File(files.filesDir, STAGING_DIR_NAME)

    @Throws(IOException::class)
    override fun export(
        output: OutputStream,
        header: BackupHeader,
        metadata: BackupPolicyMetadata,
        liveCipher: BlobCipher,
        bundleCipher: ChunkCipher,
    ) {
        require(header.isValid(minMemoryKiB)) { "Invalid backup header" }
        require(metadata.isValid()) { "Invalid backup metadata" }

        val sealer = StreamSealer(bundleCipher, BackupKeyDerivation.STREAM_PURPOSE, metadata.exportedAtWallMillis)
        val plainBuf = ByteBuffer.allocateDirect(sealer.chunkBytes)
        val sealedBuf = ByteBuffer.allocateDirect(sealer.chunkBytes + SealedStream.CHUNK_OVERHEAD)
        val ioScratch = ByteArray(IO_SCRATCH_BYTES)

        try {
            output.write(header.bytes())
            output.write(sealer.header.bytes())

            fun flushFullChunkIfNeeded(moreComing: Boolean) {
                if (!plainBuf.hasRemaining() && moreComing) {
                    plainBuf.flip()
                    sealedBuf.clear()
                    sealer.seal(plainBuf, last = false, sealed = sealedBuf)
                    plainBuf.wipe()
                    plainBuf.clear()
                    sealedBuf.flip()
                    writeBufferToStream(sealedBuf, output, ioScratch)
                    sealedBuf.wipe()
                }
            }

            fun appendPlain(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size) {
                var pos = offset
                var rem = length
                while (rem > 0) {
                    flushFullChunkIfNeeded(moreComing = true)
                    val take = minOf(rem, plainBuf.remaining())
                    plainBuf.put(bytes, pos, take)
                    pos += take
                    rem -= take
                }
            }

            val recordHeader = ByteArray(15 + MAX_ID_BYTES)
            fun writeRecord(type: Byte, id: String, lastModifiedMillis: Long, payload: ByteArray) {
                val idBytes = if (id.isEmpty()) EMPTY_BYTES else id.toByteArray(Charsets.UTF_8)
                require(idBytes.size <= MAX_ID_BYTES) { "Record id too long" }
                recordHeader[0] = type
                putShortBe(recordHeader, 1, idBytes.size)
                if (idBytes.isNotEmpty()) idBytes.copyInto(recordHeader, 3)
                val tsOffset = 3 + idBytes.size
                putLongBe(recordHeader, tsOffset, lastModifiedMillis.coerceAtLeast(0L))
                putIntBe(recordHeader, tsOffset + 8, payload.size)
                appendPlain(recordHeader, 0, tsOffset + 12)
                if (payload.isNotEmpty()) appendPlain(payload, 0, payload.size)
                recordHeader.fill(0)
            }

            appendPlain(INNER_PREAMBLE)

            val metaBytes = encodeMetadata(metadata)
            try {
                writeRecord(TYPE_METADATA, "", metadata.exportedAtWallMillis, metaBytes)
            } finally {
                metaBytes.fill(0)
            }

            fun exportSingletonIfPresent(type: Byte, fileName: String, purpose: String) {
                val file = File(files.filesDir, fileName)
                if (!file.isFile) return
                val blob = file.readBytes()
                val plain = liveCipher.open(purpose, blob)
                try {
                    writeRecord(type, "", file.lastModified(), plain)
                } finally {
                    plain.fill(0)
                }
            }

            fun exportDirectoryEntries(
                type: Byte,
                dirName: String,
                purposeOf: (String) -> String,
                seenIds: MutableSet<String>? = null,
            ) {
                val dir = File(files.filesDir, dirName)
                if (!dir.isDirectory) return
                val names = dir.list() ?: throw IOException("Could not list $dirName")
                val ids = names.asSequence()
                    .filter { it.endsWith(AppFiles.ENCRYPTED_SUFFIX) }
                    .map { it.removeSuffix(AppFiles.ENCRYPTED_SUFFIX) }
                    .filter(SealedDirectory::isValidId)
                    .sorted()
                    .toList()
                for (id in ids) {
                    val file = File(dir, id + AppFiles.ENCRYPTED_SUFFIX)
                    if (!file.isFile) continue
                    if (seenIds != null && !seenIds.add(id)) continue
                    val blob = file.readBytes()
                    val plain = liveCipher.open(purposeOf(id), blob)
                    try {
                        writeRecord(type, id, file.lastModified(), plain)
                    } finally {
                        plain.fill(0)
                    }
                }
            }

            val exportedSessionIds = HashSet<String>()
            exportSingletonIfPresent(TYPE_SETTINGS, FILE_SETTINGS, PURPOSE_SETTINGS)
            exportSingletonIfPresent(TYPE_SESSION_INDEX, FILE_SESSION_INDEX, PURPOSE_SESSION_INDEX)
            exportDirectoryEntries(TYPE_PINNED_SESSION, DIR_PINNED_SESSIONS, ::sessionPurpose, exportedSessionIds)
            exportDirectoryEntries(TYPE_SESSION, DIR_SESSIONS, ::sessionPurpose, exportedSessionIds)
            exportSingletonIfPresent(TYPE_NOTE_INDEX, FILE_NOTE_INDEX, PURPOSE_NOTE_INDEX)
            exportDirectoryEntries(TYPE_NOTE, DIR_NOTES, ::notePurpose)
            exportSingletonIfPresent(TYPE_TRUSTED_CERTS, FILE_TRUSTED_CERTS, PURPOSE_TRUSTED_CERTS)
            exportSingletonIfPresent(TYPE_BRAVE_KEY, FILE_BRAVE_KEY, PURPOSE_BRAVE_KEY)
            exportSingletonIfPresent(TYPE_TIMERS, FILE_TIMERS, PURPOSE_TIMERS)
            exportSingletonIfPresent(TYPE_SCHEDULES, FILE_SCHEDULES, PURPOSE_SCHEDULES)

            writeRecord(TYPE_END, "", 0L, EMPTY_BYTES)

            plainBuf.flip()
            sealedBuf.clear()
            sealer.seal(plainBuf, last = true, sealed = sealedBuf)
            plainBuf.wipe()
            sealedBuf.flip()
            writeBufferToStream(sealedBuf, output, ioScratch)
            output.flush()
        } finally {
            plainBuf.wipe()
            sealedBuf.wipe()
            ioScratch.fill(0)
        }
    }

    @Throws(IOException::class)
    override fun stageRestore(
        input: InputStream,
        expectedHeader: BackupHeader,
        bundleCipher: ChunkCipher,
        stagedCipher: BlobCipher,
        nowWallMillis: Long,
    ): BackupPolicyMetadata {
        deleteTreeQuietly(stagingDir)
        if (!stagingDir.mkdirs() && !stagingDir.isDirectory) {
            throw IOException("Could not create restore staging directory")
        }

        var succeeded = false
        try {
            val actualHeader = BackupHeader.readAndValidate(input, minMemoryKiB)
            if (actualHeader != expectedHeader) {
                throw InvalidBackupBundleException("Backup outer header mismatch")
            }

            val streamHeaderBytes = ByteArray(SealedStream.HEADER_SIZE)
            readExactOrThrow(input, streamHeaderBytes, 0, streamHeaderBytes.size, "Truncated backup stream header")
            val streamHeader = SealedStream.parseHeader(streamHeaderBytes)
                ?: throw UndecryptableException("Backup payload is not a sealed stream")

            val opener = StreamOpener(bundleCipher, BackupKeyDerivation.STREAM_PURPOSE, streamHeader)
            val reader = AuthenticatedStreamReader(input, opener)
            try {
                val preamble = ByteArray(INNER_PREAMBLE.size)
                reader.readExact(preamble, 0, preamble.size)
                if (!preamble.contentEquals(INNER_PREAMBLE)) {
                    throw InvalidBackupBundleException("Invalid inner backup record header")
                }

                // Record 0 must be TYPE_METADATA.
                val firstType = reader.readByte()
                if (firstType != TYPE_METADATA) {
                    throw InvalidBackupBundleException("Backup missing leading metadata record")
                }
                val metaIdLen = reader.readUnsignedShort()
                if (metaIdLen != 0) {
                    throw InvalidBackupBundleException("Metadata record must not carry an id")
                }
                val metaTimestamp = reader.readLong()
                if (metaTimestamp < 0L) {
                    throw InvalidBackupBundleException("Negative metadata timestamp")
                }
                val metaLen = reader.readInt()
                if (metaLen != METADATA_BYTES) {
                    throw InvalidBackupBundleException("Unexpected metadata record length $metaLen")
                }
                val metaBytes = ByteArray(METADATA_BYTES)
                val metadata = try {
                    reader.readExact(metaBytes, 0, METADATA_BYTES)
                    decodeMetadata(metaBytes)
                } finally {
                    metaBytes.fill(0)
                }

                val seenSingletons = HashSet<Byte>()
                val seenSessionIds = HashSet<String>()
                val seenNoteIds = HashSet<String>()
                var recordCount = 1
                var sawEnd = false

                while (true) {
                    if (recordCount >= MAX_TOTAL_RECORDS) {
                        throw InvalidBackupBundleException("Backup exceeds maximum record count")
                    }
                    val type = reader.readByte()
                    val idLen = reader.readUnsignedShort()
                    if (idLen > MAX_ID_BYTES) {
                        throw InvalidBackupBundleException("Record id length $idLen exceeds bound")
                    }
                    val id = if (idLen == 0) {
                        ""
                    } else {
                        val idBytes = ByteArray(idLen)
                        reader.readExact(idBytes, 0, idLen)
                        val text = String(idBytes, Charsets.UTF_8)
                        if (!SealedDirectory.isValidId(text)) {
                            throw InvalidBackupBundleException("Invalid record identifier in backup")
                        }
                        text
                    }
                    val lastModified = reader.readLong()
                    if (lastModified < 0L) {
                        throw InvalidBackupBundleException("Negative record timestamp in backup")
                    }
                    val payloadLen = reader.readInt()
                    recordCount++

                    if (type == TYPE_END) {
                        if (idLen != 0 || lastModified != 0L || payloadLen != 0) {
                            throw InvalidBackupBundleException("Malformed trailing end record")
                        }
                        if (!reader.atEnd()) {
                            throw InvalidBackupBundleException("Unexpected trailing data after end record")
                        }
                        sawEnd = true
                        break
                    }

                    val maxBytes = maxPayloadBytesFor(type)
                    if (payloadLen < 0 || payloadLen > maxBytes) {
                        throw InvalidBackupBundleException("Record payload length $payloadLen out of bounds")
                    }

                    when (type) {
                        TYPE_SETTINGS -> stageSingleton(
                            type, idLen, payloadLen, lastModified, FILE_SETTINGS, PURPOSE_SETTINGS,
                            seenSingletons, reader, stagedCipher,
                        )
                        TYPE_SESSION_INDEX -> stageSingleton(
                            type, idLen, payloadLen, lastModified, FILE_SESSION_INDEX, PURPOSE_SESSION_INDEX,
                            seenSingletons, reader, stagedCipher,
                        )
                        TYPE_NOTE_INDEX -> stageSingleton(
                            type, idLen, payloadLen, lastModified, FILE_NOTE_INDEX, PURPOSE_NOTE_INDEX,
                            seenSingletons, reader, stagedCipher,
                        )
                        TYPE_TRUSTED_CERTS -> stageSingleton(
                            type, idLen, payloadLen, lastModified, FILE_TRUSTED_CERTS, PURPOSE_TRUSTED_CERTS,
                            seenSingletons, reader, stagedCipher,
                        )
                        TYPE_BRAVE_KEY -> {
                            if (payloadLen == 0) throw InvalidBackupBundleException("Empty Brave key record")
                            stageSingleton(
                                type, idLen, payloadLen, lastModified, FILE_BRAVE_KEY, PURPOSE_BRAVE_KEY,
                                seenSingletons, reader, stagedCipher,
                            )
                        }
                        TYPE_TIMERS -> {
                            if (idLen != 0 || !seenSingletons.add(type)) {
                                throw InvalidBackupBundleException("Invalid or duplicate timers record")
                            }
                            val plain = ByteArray(payloadLen)
                            var filtered: ByteArray? = null
                            try {
                                reader.readExact(plain, 0, payloadLen)
                                filtered = TimerStore.filterUnexpiredTimersPlaintext(plain, nowWallMillis)
                                if (filtered != null) {
                                    writeStagedEncryptedFile(
                                        relativeEncPath = FILE_TIMERS,
                                        purpose = PURPOSE_TIMERS,
                                        plaintext = filtered,
                                        lastModifiedMillis = lastModified,
                                        stagedCipher = stagedCipher,
                                    )
                                    val marker = File(File(stagingDir, DIR_ARMED_JOBS), TimerStore.RESTORED_TIMERS_MARKER)
                                    writeAtomically(marker, byteArrayOf(1))
                                }
                            } finally {
                                plain.fill(0)
                                filtered?.fill(0)
                            }
                        }
                        TYPE_SCHEDULES -> stageSingleton(
                            type, idLen, payloadLen, lastModified, FILE_SCHEDULES, PURPOSE_SCHEDULES,
                            seenSingletons, reader, stagedCipher,
                        )
                        TYPE_SESSION, TYPE_PINNED_SESSION -> {
                            if (id.isEmpty() || payloadLen == 0) {
                                throw InvalidBackupBundleException("Invalid session record")
                            }
                            if (!seenSessionIds.add(id) || seenSessionIds.size > MAX_SESSIONS) {
                                throw InvalidBackupBundleException("Duplicate or excessive session records")
                            }
                            val dir = if (type == TYPE_SESSION) DIR_SESSIONS else DIR_PINNED_SESSIONS
                            val plain = ByteArray(payloadLen)
                            try {
                                reader.readExact(plain, 0, payloadLen)
                                writeStagedEncryptedFile(
                                    relativeEncPath = "$dir/$id${AppFiles.ENCRYPTED_SUFFIX}",
                                    purpose = sessionPurpose(id),
                                    plaintext = plain,
                                    lastModifiedMillis = lastModified,
                                    stagedCipher = stagedCipher,
                                )
                            } finally {
                                plain.fill(0)
                            }
                        }
                        TYPE_NOTE -> {
                            if (id.isEmpty() || payloadLen == 0) {
                                throw InvalidBackupBundleException("Invalid note record")
                            }
                            if (!seenNoteIds.add(id) || seenNoteIds.size > MAX_NOTES) {
                                throw InvalidBackupBundleException("Duplicate or excessive note records")
                            }
                            val plain = ByteArray(payloadLen)
                            try {
                                reader.readExact(plain, 0, payloadLen)
                                writeStagedEncryptedFile(
                                    relativeEncPath = "$DIR_NOTES/$id${AppFiles.ENCRYPTED_SUFFIX}",
                                    purpose = notePurpose(id),
                                    plaintext = plain,
                                    lastModifiedMillis = lastModified,
                                    stagedCipher = stagedCipher,
                                )
                            } finally {
                                plain.fill(0)
                            }
                        }
                        else -> throw InvalidBackupBundleException("Unknown backup record type ${type.toInt() and 0xff}")
                    }
                }

                if (!sawEnd) {
                    throw InvalidBackupBundleException("Backup missing trailing end record")
                }
                succeeded = true
                return metadata
            } finally {
                reader.close()
            }
        } finally {
            if (!succeeded) {
                deleteTreeQuietly(stagingDir)
            }
        }
    }

    @Throws(IOException::class)
    override fun installStagedRestore() {
        if (!stagingDir.isDirectory) {
            throw IOException("No verified restore staging directory to install")
        }
        try {
            // Remove all existing data directories and files outside security/ and stagingDir.
            val existing = files.filesDir.listFiles()
                ?: if (files.filesDir.exists()) throw IOException("Could not list files directory") else emptyArray()
            for (child in existing) {
                if (child == files.securityDir || child == stagingDir) continue
                deleteTreeOrThrow(child)
            }

            // Move every staged file into its canonical location in filesDir, stripping STAGED_TMP_SUFFIX.
            val touchedDirs = HashSet<File>()
            touchedDirs += files.filesDir
            val stagingRoot = stagingDir.toPath()
            val stagedPaths = ArrayList<Path>()
            Files.walkFileTree(
                stagingRoot,
                object : SimpleFileVisitor<Path>() {
                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        stagedPaths.add(file)
                        return FileVisitResult.CONTINUE
                    }
                },
            )
            for (stagedPath in stagedPaths) {
                val rel = stagingRoot.relativize(stagedPath).toString().replace(File.separatorChar, '/')
                val targetRel = if (rel.endsWith(STAGED_TMP_SUFFIX)) {
                    rel.removeSuffix(STAGED_TMP_SUFFIX)
                } else {
                    rel
                }
                val dest = File(files.filesDir, targetRel)
                val parent = dest.parentFile ?: throw IOException("Invalid destination path")
                if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) {
                    throw IOException("Could not create ${parent.name}")
                }
                val stampedDate = stagedPath.toFile().lastModified()
                moveReplacing(stagedPath, dest.toPath())
                if (stampedDate > 0L) {
                    setLastModifiedAtLeast(dest, stampedDate)
                }
                touchedDirs += parent
            }

            deleteTreeQuietly(stagingDir)
            for (dir in touchedDirs) {
                if (dir.isDirectory) syncDirectory(dir)
            }
        } finally {
            deleteTreeQuietly(stagingDir)
        }
    }

    override fun cleanTemporaryFiles() {
        deleteTreeQuietly(stagingDir)
        files.cacheDir.listFiles()?.forEach { child ->
            if (child.name.startsWith(CACHE_BACKUP_PREFIX) && child.name.endsWith(".tmp")) {
                child.delete()
            }
        }
    }

    private fun stageSingleton(
        type: Byte,
        idLen: Int,
        payloadLen: Int,
        lastModifiedMillis: Long,
        fileName: String,
        purpose: String,
        seenSingletons: MutableSet<Byte>,
        reader: AuthenticatedStreamReader,
        stagedCipher: BlobCipher,
    ) {
        if (idLen != 0 || !seenSingletons.add(type)) {
            throw InvalidBackupBundleException("Invalid or duplicate singleton record")
        }
        val plain = ByteArray(payloadLen)
        try {
            reader.readExact(plain, 0, payloadLen)
            writeStagedEncryptedFile(
                relativeEncPath = fileName,
                purpose = purpose,
                plaintext = plain,
                lastModifiedMillis = lastModifiedMillis,
                stagedCipher = stagedCipher,
            )
        } finally {
            plain.fill(0)
        }
    }

    private fun writeStagedEncryptedFile(
        relativeEncPath: String,
        purpose: String,
        plaintext: ByteArray,
        lastModifiedMillis: Long,
        stagedCipher: BlobCipher,
    ) {
        val sealed = stagedCipher.seal(purpose, plaintext)
        val stagedFile = File(stagingDir, relativeEncPath + STAGED_TMP_SUFFIX)
        writeAtomically(stagedFile, sealed)
        if (lastModifiedMillis > 0L) {
            setLastModifiedAtLeast(stagedFile, lastModifiedMillis)
        }
    }

    private fun maxPayloadBytesFor(type: Byte): Int = when (type) {
        TYPE_METADATA -> METADATA_BYTES
        TYPE_BRAVE_KEY -> MAX_BRAVE_KEY_BYTES
        TYPE_SETTINGS,
        TYPE_SESSION_INDEX,
        TYPE_NOTE_INDEX,
        TYPE_TRUSTED_CERTS,
        TYPE_TIMERS,
        TYPE_SCHEDULES,
        -> MAX_SINGLETON_BYTES
        TYPE_SESSION,
        TYPE_PINNED_SESSION,
        TYPE_NOTE,
        -> MAX_ENTRY_BYTES
        else -> throw InvalidBackupBundleException("Unknown backup record type ${type.toInt() and 0xff}")
    }

    private fun encodeMetadata(metadata: BackupPolicyMetadata): ByteArray {
        val out = ByteArray(METADATA_BYTES)
        putIntBe(out, 0, metadata.lockTimeoutSeconds)
        out[4] = if (metadata.finishAnswerAfterLocking) 1 else 0
        putIntBe(out, 5, metadata.fingerprintPeriodSeconds)
        out[9] = if (metadata.backgroundMaintenance) 1 else 0
        // Bytes 10..15 stay 0 (reserved).
        putLongBe(out, 16, metadata.exportedAtWallMillis)
        putLongBe(out, 24, metadata.appVersionCode)
        return out
    }

    private fun decodeMetadata(bytes: ByteArray): BackupPolicyMetadata {
        val timeout = getIntBe(bytes, 0)
        val finishByte = bytes[4].toInt() and 0xff
        val fpPeriod = getIntBe(bytes, 5)
        val maintByte = bytes[9].toInt() and 0xff
        if (finishByte > 1 || maintByte > 1) {
            throw InvalidBackupBundleException("Invalid boolean byte in backup metadata")
        }
        for (idx in 10..15) {
            if (bytes[idx] != 0.toByte()) {
                throw InvalidBackupBundleException("Non-zero reserved metadata bytes")
            }
        }
        val exportedAt = getLongBe(bytes, 16)
        val versionCode = getLongBe(bytes, 24)
        val metadata = BackupPolicyMetadata(
            lockTimeoutSeconds = timeout,
            finishAnswerAfterLocking = finishByte == 1,
            fingerprintPeriodSeconds = fpPeriod,
            backgroundMaintenance = maintByte == 1,
            exportedAtWallMillis = exportedAt,
            appVersionCode = versionCode,
        )
        if (!metadata.isValid()) {
            throw InvalidBackupBundleException("Backup policy metadata values out of range")
        }
        return metadata
    }

    /**
     * Chunk-by-chunk authenticated reader over [StreamOpener] using direct buffers only and wiping
     * decrypted plaintext bytes immediately as chunks are consumed or closed.
     */
    private class AuthenticatedStreamReader(
        private val input: InputStream,
        private val opener: StreamOpener,
    ) {
        private val maxSealedChunk = opener.chunkBytes + SealedStream.CHUNK_OVERHEAD
        private val sealedBuf = ByteBuffer.allocateDirect(maxSealedChunk + 1)
        private val plainBuf = ByteBuffer.allocateDirect(opener.chunkBytes + SealedStream.TAG_SIZE)
        private val cipherScratch = ByteArray(IO_SCRATCH_BYTES)
        private var hasOpenPlainChunk = false
        private val singleByte = ByteArray(1)

        init {
            plainBuf.limit(0)
        }

        @Throws(IOException::class)
        fun readByte(): Byte {
            readExact(singleByte, 0, 1)
            val b = singleByte[0]
            singleByte[0] = 0
            return b
        }

        @Throws(IOException::class)
        fun readUnsignedShort(): Int {
            val buf = ByteArray(2)
            readExact(buf, 0, 2)
            val res = ((buf[0].toInt() and 0xff) shl 8) or (buf[1].toInt() and 0xff)
            buf.fill(0)
            return res
        }

        @Throws(IOException::class)
        fun readInt(): Int {
            val buf = ByteArray(4)
            readExact(buf, 0, 4)
            val res = getIntBe(buf, 0)
            buf.fill(0)
            return res
        }

        @Throws(IOException::class)
        fun readLong(): Long {
            val buf = ByteArray(8)
            readExact(buf, 0, 8)
            val res = getLongBe(buf, 0)
            buf.fill(0)
            return res
        }

        @Throws(IOException::class)
        fun readExact(dest: ByteArray, offset: Int, length: Int) {
            var pos = offset
            var rem = length
            while (rem > 0) {
                if (!plainBuf.hasRemaining()) {
                    if (!advanceChunk()) {
                        throw InvalidBackupBundleException("Unexpected end of backup stream")
                    }
                }
                val take = minOf(rem, plainBuf.remaining())
                plainBuf.get(dest, pos, take)
                pos += take
                rem -= take
            }
        }

        @Throws(IOException::class)
        fun atEnd(): Boolean {
            if (plainBuf.hasRemaining()) return false
            if (opener.isFinished) return true
            return !advanceChunk() || !plainBuf.hasRemaining()
        }

        fun close() {
            plainBuf.wipe()
            sealedBuf.wipe()
            cipherScratch.fill(0)
            singleByte.fill(0)
        }

        @Throws(IOException::class)
        private fun advanceChunk(): Boolean {
            if (hasOpenPlainChunk) {
                plainBuf.wipe()
                hasOpenPlainChunk = false
            }
            if (opener.isFinished) return false

            while (sealedBuf.hasRemaining()) {
                val want = minOf(sealedBuf.remaining(), cipherScratch.size)
                val n = input.read(cipherScratch, 0, want)
                if (n < 0) break
                if (n > 0) sealedBuf.put(cipherScratch, 0, n)
            }
            val read = sealedBuf.position()
            val last = read <= maxSealedChunk
            val chunkLen = minOf(read, maxSealedChunk)
            sealedBuf.position(0)
            sealedBuf.limit(chunkLen)

            plainBuf.clear()
            plainBuf.limit(maxOf(chunkLen - SealedStream.NONCE_SIZE, 0))
            opener.open(sealedBuf, last, plainBuf)

            sealedBuf.limit(sealedBuf.capacity())
            val lookahead = if (!last) sealedBuf.get(maxSealedChunk) else 0
            sealedBuf.wipe()
            sealedBuf.clear()
            if (!last) sealedBuf.put(lookahead)

            plainBuf.flip()
            hasOpenPlainChunk = true
            return true
        }
    }

    companion object {
        const val STAGING_DIR_NAME: String = "restore-staging.tmp"
        const val CACHE_BACKUP_PREFIX: String = "backup-"
        private const val STAGED_TMP_SUFFIX: String = ".tmp"
        private const val IO_SCRATCH_BYTES: Int = 64 * 1024

        private const val TYPE_METADATA: Byte = 0x01
        private const val TYPE_SETTINGS: Byte = 0x02
        private const val TYPE_SESSION_INDEX: Byte = 0x03
        private const val TYPE_SESSION: Byte = 0x04
        private const val TYPE_PINNED_SESSION: Byte = 0x05
        private const val TYPE_NOTE_INDEX: Byte = 0x06
        private const val TYPE_NOTE: Byte = 0x07
        private const val TYPE_TRUSTED_CERTS: Byte = 0x08
        private const val TYPE_BRAVE_KEY: Byte = 0x09
        private const val TYPE_TIMERS: Byte = 0x0A
        private const val TYPE_SCHEDULES: Byte = 0x0B
        private const val TYPE_END: Byte = 0xFF.toByte()

        private const val METADATA_BYTES: Int = 32
        private const val MAX_ID_BYTES: Int = 64
        private const val MAX_BRAVE_KEY_BYTES: Int = 512
        private const val MAX_SINGLETON_BYTES: Int = 16 * 1024 * 1024
        private const val MAX_ENTRY_BYTES: Int = 32 * 1024 * 1024
        private const val MAX_SESSIONS: Int = 10_000
        private const val MAX_NOTES: Int = 10_000
        private const val MAX_TOTAL_RECORDS: Int = 25_000

        internal const val FILE_SETTINGS: String = "settings.enc"
        internal const val FILE_SESSION_INDEX: String = "session-index.enc"
        internal const val FILE_NOTE_INDEX: String = "note-index.enc"
        internal const val FILE_TRUSTED_CERTS: String = "trusted-certs.enc"
        internal const val FILE_BRAVE_KEY: String = "brave-key.enc"
        internal const val FILE_TIMERS: String = "timers.enc"
        internal const val FILE_SCHEDULES: String = "schedules.enc"
        internal const val DIR_SESSIONS: String = "sessions"
        internal const val DIR_PINNED_SESSIONS: String = "pinned-sessions"
        internal const val DIR_NOTES: String = "notes"
        internal const val DIR_ARMED_JOBS: String = "armed-jobs"

        internal val PURPOSE_SETTINGS: String = Purposes.of("settings")
        internal val PURPOSE_SESSION_INDEX: String = Purposes.of("session-index")
        internal val PURPOSE_NOTE_INDEX: String = Purposes.of("note-index")
        internal val PURPOSE_TRUSTED_CERTS: String = Purposes.of("trusted-certs")
        internal val PURPOSE_BRAVE_KEY: String = Purposes.of("brave-key")
        internal val PURPOSE_TIMERS: String = Purposes.of("timers")
        internal val PURPOSE_SCHEDULES: String = Purposes.of("schedules")

        internal fun sessionPurpose(id: String): String = Purposes.of("session", id)
        internal fun notePurpose(id: String): String = Purposes.of("note", id)

        private val INNER_PREAMBLE: ByteArray = byteArrayOf(
            'P'.code.toByte(),
            'P'.code.toByte(),
            'R'.code.toByte(),
            0x01,
        )
        private val EMPTY_BYTES: ByteArray = ByteArray(0)

        private fun writeBufferToStream(buffer: ByteBuffer, output: OutputStream, scratch: ByteArray) {
            while (buffer.hasRemaining()) {
                val n = minOf(buffer.remaining(), scratch.size)
                buffer.get(scratch, 0, n)
                output.write(scratch, 0, n)
            }
        }

        private fun readExactOrThrow(input: InputStream, dest: ByteArray, offset: Int, length: Int, message: String) {
            var pos = offset
            var rem = length
            while (rem > 0) {
                val n = input.read(dest, pos, rem)
                if (n < 0) throw InvalidBackupBundleException(message, EOFException())
                pos += n
                rem -= n
            }
        }

        private fun moveReplacing(from: Path, to: Path) {
            try {
                Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(from, to, StandardCopyOption.REPLACE_EXISTING)
            }
        }

        private fun deleteTreeOrThrow(root: File) {
            if (!root.exists()) return
            Files.walkFileTree(
                root.toPath(),
                object : SimpleFileVisitor<Path>() {
                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        deleteOrThrow(file.toFile())
                        return FileVisitResult.CONTINUE
                    }

                    override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                        exc?.let { throw it }
                        deleteOrThrow(dir.toFile())
                        return FileVisitResult.CONTINUE
                    }
                },
            )
        }

        private fun deleteTreeQuietly(root: File) {
            if (!root.exists()) return
            try {
                Files.walkFileTree(
                    root.toPath(),
                    object : SimpleFileVisitor<Path>() {
                        override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                            try {
                                Files.deleteIfExists(file)
                            } catch (_: IOException) {
                            }
                            return FileVisitResult.CONTINUE
                        }

                        override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                            try {
                                Files.deleteIfExists(dir)
                            } catch (_: IOException) {
                            }
                            return FileVisitResult.CONTINUE
                        }
                    },
                )
            } catch (_: IOException) {
            }
        }

        private fun putShortBe(buf: ByteArray, offset: Int, value: Int) {
            buf[offset] = (value ushr 8).toByte()
            buf[offset + 1] = value.toByte()
        }

        private fun putIntBe(buf: ByteArray, offset: Int, value: Int) {
            buf[offset] = (value ushr 24).toByte()
            buf[offset + 1] = (value ushr 16).toByte()
            buf[offset + 2] = (value ushr 8).toByte()
            buf[offset + 3] = value.toByte()
        }

        private fun putLongBe(buf: ByteArray, offset: Int, value: Long) {
            for (i in 0 until 8) {
                buf[offset + i] = (value ushr (8 * (7 - i))).toByte()
            }
        }

        private fun getIntBe(buf: ByteArray, offset: Int): Int =
            ((buf[offset].toInt() and 0xff) shl 24) or
                ((buf[offset + 1].toInt() and 0xff) shl 16) or
                ((buf[offset + 2].toInt() and 0xff) shl 8) or
                (buf[offset + 3].toInt() and 0xff)

        private fun getLongBe(buf: ByteArray, offset: Int): Long {
            var res = 0L
            for (i in 0 until 8) {
                res = (res shl 8) or (buf[offset + i].toLong() and 0xffL)
            }
            return res
        }
    }
}
