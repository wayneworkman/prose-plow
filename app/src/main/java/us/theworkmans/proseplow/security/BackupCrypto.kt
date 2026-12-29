package us.theworkmans.proseplow.security

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** A `.proseplow` backup outer header or inner record stream is malformed or unsupported. */
class InvalidBackupBundleException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * Unencrypted 33-byte outer header (`"PPB"` v1) of a portable `.proseplow` backup bundle:
 *
 * ```
 * "PPB" (3 bytes: 0x50 0x50 0x42)
 * | version (1 byte: 0x01)
 * | flags (1 byte: 0x00 = passphrase only, 0x01 = requires 10-word export key)
 * | memoryKiB (4 bytes big-endian int)
 * | iterations (4 bytes big-endian int)
 * | parallelism (4 bytes big-endian int)
 * | salt (16 random bytes)
 * ```
 *
 * Every byte of this 33-byte header is mixed into the `HKDF-SHA256` `info` parameter when deriving
 * the bundle's 256-bit `DataKey`, so modifying any byte in the outer header causes chunk 0's
 * AES-256-GCM authentication tag to fail immediately.
 */
class BackupHeader private constructor(
    val flags: Byte,
    val memoryKiB: Int,
    val iterations: Int,
    val parallelism: Int,
    saltBytes: ByteArray,
) {
    private val saltCopy: ByteArray = saltBytes.copyOf()

    /** A copy of the 16-byte Argon2id salt. */
    val salt: ByteArray get() = saltCopy.copyOf()

    /** True when restoring this bundle requires a 10-word [ExportKey] in addition to the passphrase. */
    val requiresExportKey: Boolean get() = (flags.toInt() and FLAG_REQUIRES_EXPORT_KEY.toInt()) != 0

    /** Encodes this header as its exact 33-byte wire form. */
    fun bytes(): ByteArray {
        val out = ByteArray(SIZE)
        MAGIC.copyInto(out, 0)
        out[3] = VERSION
        out[4] = flags
        ByteBuffer.wrap(out, 5, 12).apply {
            putInt(memoryKiB)
            putInt(iterations)
            putInt(parallelism)
        }
        saltCopy.copyInto(out, 17)
        return out
    }

    /** True when all KDF parameters and flag bits lie within the accepted bounds. */
    fun isValid(minMemoryKiB: Int = Argon2id.DEFAULT_MEMORY_KIB): Boolean {
        if (flags != FLAG_NONE && flags != FLAG_REQUIRES_EXPORT_KEY) return false
        if (parallelism !in Argon2id.MIN_PARALLELISM..Argon2id.MAX_PARALLELISM) return false
        if (iterations !in 1..MAX_ITERATIONS) return false
        val floor = maxOf(minMemoryKiB, 8 * parallelism)
        if (memoryKiB !in floor..Argon2id.MAX_MEMORY_KIB) return false
        if (memoryKiB % (4 * parallelism) != 0) return false
        return saltCopy.size == SALT_SIZE
    }

    override fun equals(other: Any?): Boolean =
        other is BackupHeader &&
            flags == other.flags &&
            memoryKiB == other.memoryKiB &&
            iterations == other.iterations &&
            parallelism == other.parallelism &&
            saltCopy.contentEquals(other.saltCopy)

    override fun hashCode(): Int {
        var result = flags.toInt()
        result = 31 * result + memoryKiB
        result = 31 * result + iterations
        result = 31 * result + parallelism
        result = 31 * result + saltCopy.contentHashCode()
        return result
    }

    companion object {
        const val VERSION: Byte = 1
        const val SIZE: Int = 33
        const val SALT_SIZE: Int = 16
        const val FLAG_NONE: Byte = 0x00
        const val FLAG_REQUIRES_EXPORT_KEY: Byte = 0x01
        const val MAX_ITERATIONS: Int = 16

        private val MAGIC: ByteArray = byteArrayOf('P'.code.toByte(), 'P'.code.toByte(), 'B'.code.toByte())

        /** Creates a validated new [BackupHeader] with a fresh 16-byte random salt. */
        fun create(
            requiresExportKey: Boolean,
            random: SecureRandom = SecureRandom(),
            memoryKiB: Int = Argon2id.DEFAULT_MEMORY_KIB,
            iterations: Int = Argon2id.DEFAULT_ITERATIONS,
            parallelism: Int = Argon2id.DEFAULT_PARALLELISM,
            minMemoryKiB: Int = Argon2id.DEFAULT_MEMORY_KIB,
        ): BackupHeader {
            val salt = ByteArray(SALT_SIZE).also(random::nextBytes)
            val header = BackupHeader(
                flags = if (requiresExportKey) FLAG_REQUIRES_EXPORT_KEY else FLAG_NONE,
                memoryKiB = memoryKiB,
                iterations = iterations,
                parallelism = parallelism,
                saltBytes = salt,
            )
            require(header.isValid(minMemoryKiB)) { "Invalid backup header parameters" }
            return header
        }

        /**
         * Reads and validates the 33-byte outer header from [input] before allocating any Argon2id
         * memory or prompting for credentials.
         *
         * @throws InvalidBackupBundleException if [input] does not begin with a valid `PPB` v1 header.
         */
        @Throws(IOException::class)
        fun readAndValidate(input: InputStream, minMemoryKiB: Int = Argon2id.DEFAULT_MEMORY_KIB): BackupHeader {
            val buf = ByteArray(SIZE)
            var offset = 0
            while (offset < SIZE) {
                val n = input.read(buf, offset, SIZE - offset)
                if (n < 0) throw InvalidBackupBundleException("Truncated backup header")
                offset += n
            }
            return parseAndValidate(buf, minMemoryKiB)
        }

        /**
         * Parses and validates a 33-byte `PPB` v1 outer header.
         *
         * @throws InvalidBackupBundleException if [bytes] is not a valid `PPB` v1 header.
         */
        @Throws(InvalidBackupBundleException::class)
        fun parseAndValidate(bytes: ByteArray, minMemoryKiB: Int = Argon2id.DEFAULT_MEMORY_KIB): BackupHeader {
            if (bytes.size < SIZE || !MAGIC.indices.all { bytes[it] == MAGIC[it] }) {
                throw InvalidBackupBundleException("Not a Prose Plow backup file")
            }
            if (bytes[3] != VERSION) {
                throw InvalidBackupBundleException("Unsupported backup format version ${bytes[3].toInt() and 0xff}")
            }
            val flags = bytes[4]
            if (flags != FLAG_NONE && flags != FLAG_REQUIRES_EXPORT_KEY) {
                throw InvalidBackupBundleException("Unsupported backup header flags")
            }
            val bb = ByteBuffer.wrap(bytes, 5, 12)
            val memoryKiB = bb.int
            val iterations = bb.int
            val parallelism = bb.int
            val salt = bytes.copyOfRange(17, SIZE)
            val header = BackupHeader(flags, memoryKiB, iterations, parallelism, salt)
            if (!header.isValid(minMemoryKiB)) {
                throw InvalidBackupBundleException("Backup KDF parameters out of bounds")
            }
            return header
        }
    }
}

/**
 * Lock-configuration policy preferences and export timestamp authenticated inside record 0 of a
 * `.proseplow` bundle so non-secret lock behaviour is preserved across device restores.
 */
data class BackupPolicyMetadata(
    val lockTimeoutSeconds: Int = LockConfig.DEFAULT_TIMEOUT_SECONDS,
    val finishAnswerAfterLocking: Boolean = true,
    val fingerprintPeriodSeconds: Int = LockConfig.DEFAULT_FINGERPRINT_PERIOD_SECONDS,
    val backgroundMaintenance: Boolean = true,
    val exportedAtWallMillis: Long,
    val appVersionCode: Long = 0L,
) {
    fun isValid(): Boolean =
        lockTimeoutSeconds in LockConfig.TIMEOUT_CHOICES_SECONDS &&
            fingerprintPeriodSeconds in LockConfig.FINGERPRINT_PERIOD_CHOICES_SECONDS &&
            exportedAtWallMillis in 0..TrustedTime.MAX_WALL_MILLIS &&
            appVersionCode >= 0L
}

/**
 * Derives the 256-bit [DataKey] of a `.proseplow` bundle from its [BackupHeader], the NFC UTF-8
 * passphrase, and its optional 16-byte [ExportKey], mixing the full 33-byte outer header into
 * `HKDF-SHA256` `info` and wiping every intermediate byte array before returning.
 */
object BackupKeyDerivation {
    private const val HKDF_INFO_PREFIX = "proseplow:backup-key:v1:"
    private const val ZERO_SALT_BYTES = 32

    /** Purpose of the inner [SealedStream] (`"backup:v1"`). Permanent. */
    val STREAM_PURPOSE: String = Purposes.of("backup", "v1")

    fun deriveBundleKey(
        header: BackupHeader,
        passphrase: CharArray,
        exportKeyRaw: ByteArray?,
        minMemoryKiB: Int = Argon2id.DEFAULT_MEMORY_KIB,
        stretchBackupKey: (
            password: ByteArray,
            salt: ByteArray,
            memoryKiB: Int,
            iterations: Int,
            parallelism: Int,
            lengthBytes: Int,
        ) -> ByteArray = Argon2id::derive,
    ): DataKey {
        require(header.isValid(minMemoryKiB)) { "Backup header parameters are not valid" }
        if (header.requiresExportKey) {
            require(exportKeyRaw != null && exportKeyRaw.size == ExportKey.RAW_BYTES) {
                "Backup requires a ${ExportKey.RAW_BYTES}-byte export key"
            }
        } else {
            require(exportKeyRaw == null) { "Backup does not use an export key" }
        }
        val pwBytes = passphraseBytes(passphrase)
        var argon2Out: ByteArray? = null
        var hkdfSalt: ByteArray? = null
        var hkdfInfo: ByteArray? = null
        var bundleKeyBytes: ByteArray? = null
        try {
            val salt = header.salt
            try {
                argon2Out = stretchBackupKey(
                    pwBytes,
                    salt,
                    header.memoryKiB,
                    header.iterations,
                    header.parallelism,
                    DataKey.SIZE,
                )
            } finally {
                salt.fill(0)
            }
            require(argon2Out.size == DataKey.SIZE) { "Argon2id returned ${argon2Out.size} bytes" }
            hkdfSalt = if (header.requiresExportKey) checkNotNull(exportKeyRaw).copyOf() else ByteArray(ZERO_SALT_BYTES)
            val prefixBytes = HKDF_INFO_PREFIX.toByteArray(Charsets.UTF_8)
            val headerBytes = header.bytes()
            hkdfInfo = ByteArray(prefixBytes.size + headerBytes.size)
            prefixBytes.copyInto(hkdfInfo, 0)
            headerBytes.copyInto(hkdfInfo, prefixBytes.size)

            bundleKeyBytes = hkdfSha256(ikm = argon2Out, salt = hkdfSalt, info = hkdfInfo)
            return DataKey(bundleKeyBytes)
        } finally {
            pwBytes.fill(0)
            argon2Out?.fill(0)
            hkdfSalt?.fill(0)
            hkdfInfo?.fill(0)
            bundleKeyBytes?.fill(0)
        }
    }

    private fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray): ByteArray {
        val extract = Mac.getInstance("HmacSHA256")
        extract.init(SecretKeySpec(salt, "HmacSHA256"))
        val prk = extract.doFinal(ikm)
        try {
            val expand = Mac.getInstance("HmacSHA256")
            expand.init(SecretKeySpec(prk, "HmacSHA256"))
            expand.update(info)
            expand.update(0x01.toByte())
            val okm = expand.doFinal()
            return if (okm.size == DataKey.SIZE) {
                okm
            } else {
                try {
                    okm.copyOf(DataKey.SIZE)
                } finally {
                    okm.fill(0)
                }
            }
        } finally {
            prk.fill(0)
        }
    }
}

/**
 * Storage-side seam used by [AppLock] to export all encrypted user state into a `.proseplow`
 * bundle and to stage and atomically install a verified restore under a rotated [DataKey] without
 * [AppLock] knowing the individual stores.
 */
interface BackupArchive {
    /**
     * Reads and authenticates every live store file with [liveCipher] and writes the 33-byte
     * [header] followed by the `backup:v1` [SealedStream] sealed under [bundleCipher] to [output].
     */
    @Throws(IOException::class)
    fun export(
        output: OutputStream,
        header: BackupHeader,
        metadata: BackupPolicyMetadata,
        liveCipher: BlobCipher,
        bundleCipher: ChunkCipher,
    )

    /**
     * Reads [input] (positioned at the start of the `.proseplow` file, beginning with
     * [expectedHeader]), authenticates every chunk and record under [bundleCipher], re-seals every
     * surviving store record under [stagedCipher] into a private staging directory without
     * touching any live store file, and returns the authenticated [BackupPolicyMetadata].
     */
    @Throws(IOException::class)
    fun stageRestore(
        input: InputStream,
        expectedHeader: BackupHeader,
        bundleCipher: ChunkCipher,
        stagedCipher: BlobCipher,
        nowWallMillis: Long,
    ): BackupPolicyMetadata

    /**
     * Atomically replaces the live data directories and `.enc` files (outside `security/`) with
     * the files previously staged by [stageRestore], removing any old `model-memory/`, `kept/`,
     * `armed-jobs/`, `pending-inbox/` and `inbox-priv.enc` files and flushing directories.
     */
    @Throws(IOException::class)
    fun installStagedRestore()

    /** Deletes any uncommitted restore staging directory or temporary export/import cache files. */
    fun cleanTemporaryFiles()

    object Unsupported : BackupArchive {
        override fun export(
            output: OutputStream,
            header: BackupHeader,
            metadata: BackupPolicyMetadata,
            liveCipher: BlobCipher,
            bundleCipher: ChunkCipher,
        ) {
            throw IOException("Backup export is not configured")
        }

        override fun stageRestore(
            input: InputStream,
            expectedHeader: BackupHeader,
            bundleCipher: ChunkCipher,
            stagedCipher: BlobCipher,
            nowWallMillis: Long,
        ): BackupPolicyMetadata {
            throw IOException("Backup restore is not configured")
        }

        override fun installStagedRestore() {
            throw IOException("Backup restore is not configured")
        }

        override fun cleanTemporaryFiles() = Unit
    }
}
