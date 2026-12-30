package us.theworkmans.proseplow.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import us.theworkmans.proseplow.core.brave.BraveApiKeyProvider
import us.theworkmans.proseplow.security.KeyDestroyedException
import java.io.IOException

/**
 * Zeroable encrypted store for the user's Brave Search API subscription token (`files/brave-key.enc`,
 * sealed with AES-256-GCM under the `brave-key` purpose).
 *
 * Unlike ordinary string settings in [AppSettings], the API token is never kept in memory between
 * requests:
 * - [open] decrypts `brave-key.enc` once to check whether a valid token is stored, overwrites the
 *   plaintext buffer with zeros immediately, and exposes only [hasKey] (`StateFlow<Boolean>`).
 * - [save] trims surrounding whitespace inside a temporary buffer, validates printable single-line
 *   ASCII bytes (`0x21..0x7E`), seals the token directly to `brave-key.enc`, and overwrites both
 *   the caller's input array and its own working buffer with zeros in `finally`.
 * - [useKey] decrypts `brave-key.enc` into a temporary [ByteArray] for the duration of a single
 *   outbound request and overwrites that array with zeros in `finally` regardless of outcome.
 * - [clear] deletes `brave-key.enc`, any unfinished temporary file, and every `kept/brave-key.*.enc`
 *   backup copy, flushing both directories.
 */
class BraveApiKeyStore private constructor(
    private val file: SealedFile,
    initialHasKey: Boolean,
    initialIssue: LoadIssue?,
) : BraveApiKeyProvider {

    /** What went wrong when loading `brave-key.enc` at session unlock. */
    enum class LoadIssue {
        /** The file could not be decrypted or held invalid bytes; no key is active and a copy was kept. */
        UNREADABLE,
    }

    private val _hasKey = MutableStateFlow(initialHasKey)

    /** True while a valid non-empty Brave Search API token is sealed on disk. */
    val hasKey: StateFlow<Boolean> = _hasKey.asStateFlow()

    private val _mutationVersion = MutableStateFlow(0L)

    /** Monotonic counter incremented on every successful [save] or [clear] so armed job bundles re-stage live. */
    val mutationVersion: StateFlow<Long> = _mutationVersion.asStateFlow()

    override val isConfigured: Boolean
        get() = _hasKey.value

    private val _loadIssue = MutableStateFlow(initialIssue)

    /** Non-null when `brave-key.enc` could not be read at unlock, until dismissed by the user. */
    val loadIssue: StateFlow<LoadIssue?> = _loadIssue.asStateFlow()

    fun loadIssueShown() {
        _loadIssue.value = null
    }

    /**
     * Trims surrounding ASCII whitespace from [chars], validates that the token consists of `1` to
     * [MAX_KEY_BYTES] printable non-whitespace ASCII characters (`0x21..0x7E`), seals it to
     * `brave-key.enc`, and zeroes [chars] and all working buffers in `finally`.
     *
     * @return true when [chars] held a valid token and was sealed to disk; false when blank or
     *   invalid (leaving any previously stored key untouched).
     */
    @Synchronized
    @Throws(IOException::class)
    fun save(chars: CharArray): Boolean {
        var working: ByteArray? = null
        try {
            var start = 0
            var end = chars.size - 1
            while (start <= end && chars[start].code <= 0x20) start++
            while (end >= start && chars[end].code <= 0x20) end--
            val length = end - start + 1
            if (length !in 1..MAX_KEY_BYTES) return false
            for (i in start..end) {
                if (chars[i].code !in MIN_TOKEN_CHAR..MAX_TOKEN_CHAR) return false
            }
            val bytes = ByteArray(length)
            working = bytes
            for (i in 0 until length) {
                bytes[i] = chars[start + i].code.toByte()
            }
            file.write(bytes)
            _hasKey.value = true
            _loadIssue.value = null
            _mutationVersion.value += 1L
            return true
        } finally {
            chars.fill('\u0000')
            working?.fill(0)
        }
    }

    /**
     * Trims surrounding ASCII whitespace from [keyBytes], validates printable non-whitespace ASCII
     * bytes (`0x21..0x7E`), seals the token to `brave-key.enc`, and zeroes [keyBytes] and all
     * working buffers in `finally`.
     */
    @Synchronized
    @Throws(IOException::class)
    fun save(keyBytes: ByteArray): Boolean {
        var trimmed: ByteArray? = null
        try {
            val range = trimAndValidate(keyBytes) ?: return false
            val slice = keyBytes.copyOfRange(range.first, range.last + 1)
            trimmed = slice
            file.write(slice)
            _hasKey.value = true
            _loadIssue.value = null
            _mutationVersion.value += 1L
            return true
        } finally {
            keyBytes.fill(0)
            trimmed?.fill(0)
        }
    }

    /**
     * Deletes `brave-key.enc`, any temporary write file, and every `kept/brave-key.*.enc` backup
     * copy from disk.
     */
    @Synchronized
    @Throws(IOException::class)
    fun clear() {
        file.delete()
        _hasKey.value = false
        _loadIssue.value = null
        _mutationVersion.value += 1L
    }

    @Synchronized
    @Throws(IOException::class)
    override fun <T> useKey(block: (ByteArray) -> T): T {
        val opened = when (val read = file.read()) {
            SealedRead.Missing -> {
                _hasKey.value = false
                throw NoSuchElementException("No Brave Search API key is saved.")
            }
            SealedRead.Undecryptable -> {
                _hasKey.value = false
                _loadIssue.value = LoadIssue.UNREADABLE
                throw IOException("Stored Brave Search API key could not be decrypted.")
            }
            is SealedRead.Opened -> read.plaintext
        }
        var trimmed: ByteArray? = null
        try {
            val range = trimAndValidate(opened)
            if (range == null) {
                _hasKey.value = false
                _loadIssue.value = LoadIssue.UNREADABLE
                throw IOException("Stored Brave Search API key is invalid.")
            }
            file.contentUnderstood()
            _hasKey.value = true
            val slice = opened.copyOfRange(range.first, range.last + 1)
            trimmed = slice
            opened.fill(0)
            return block(slice)
        } finally {
            opened.fill(0)
            trimmed?.fill(0)
        }
    }

    /** Never prints key material. */
    override fun toString(): String = "BraveApiKeyStore(hasKey=${_hasKey.value})"

    companion object {
        const val MAX_KEY_BYTES: Int = 512
        private const val MIN_TOKEN_CHAR: Int = 0x21
        private const val MAX_TOKEN_CHAR: Int = 0x7E

        /** True when [raw] trims to `1..512` printable non-whitespace ASCII characters. */
        fun isValidTokenText(raw: CharSequence): Boolean {
            var start = 0
            var end = raw.length - 1
            while (start <= end && raw[start].code <= 0x20) start++
            while (end >= start && raw[end].code <= 0x20) end--
            val length = end - start + 1
            if (length !in 1..MAX_KEY_BYTES) return false
            for (i in start..end) {
                if (raw[i].code !in MIN_TOKEN_CHAR..MAX_TOKEN_CHAR) return false
            }
            return true
        }

        internal fun trimAndValidate(bytes: ByteArray): IntRange? {
            var start = 0
            var end = bytes.size - 1
            while (start <= end && (bytes[start].toInt() and 0xFF) <= 0x20) start++
            while (end >= start && (bytes[end].toInt() and 0xFF) <= 0x20) end--
            val length = end - start + 1
            if (length !in 1..MAX_KEY_BYTES) return null
            for (i in start..end) {
                val b = bytes[i].toInt() and 0xFF
                if (b !in MIN_TOKEN_CHAR..MAX_TOKEN_CHAR) return null
            }
            return start..end
        }

        /**
         * Inspects `brave-key.enc` when opening an unlocked session, wiping any decrypted bytes
         * immediately so only a boolean presence flag stays in memory.
         */
        @Throws(IOException::class)
        fun open(file: SealedFile): BraveApiKeyStore {
            when (val read = file.read()) {
                SealedRead.Missing -> return BraveApiKeyStore(file, initialHasKey = false, initialIssue = null)
                SealedRead.Undecryptable -> Unit
                is SealedRead.Opened -> {
                    val valid = try {
                        trimAndValidate(read.plaintext) != null
                    } finally {
                        read.plaintext.fill(0)
                    }
                    if (valid) {
                        file.contentUnderstood()
                        return BraveApiKeyStore(file, initialHasKey = true, initialIssue = null)
                    }
                }
            }
            try {
                file.keepCopy()
            } catch (e: KeyDestroyedException) {
                throw e
            } catch (_: IOException) {
                // Next write will retry keepCopy() before replacing the file.
            }
            return BraveApiKeyStore(file, initialHasKey = false, initialIssue = LoadIssue.UNREADABLE)
        }
    }
}
