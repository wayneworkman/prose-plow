package us.theworkmans.proseplow.security

import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Optional 128-bit random export key mixed into portable `.proseplow` backup bundle encryption,
 * rendered as 10 readable lowercase English words from [ExportKeyWords] (13 bits per word =
 * 128 secret bits + 2 SHA-256 checksum bits = 130 bits).
 *
 * The 2-bit checksum catches roughly three quarters of accidental word substitutions or
 * transpositions before the 256 MiB Argon2id derivation runs, while unknown words and wrong word
 * counts are caught immediately.
 */
object ExportKey {
    const val RAW_BYTES: Int = 16
    const val WORD_COUNT: Int = 10
    private const val CHECKSUM_BITS: Int = 2
    private const val TOTAL_BITS: Int = RAW_BYTES * 8 + CHECKSUM_BITS

    /** A newly generated 128-bit export key and its 10-word single-space display phrase. */
    class Generated(
        val rawBytes: ByteArray,
        val words: List<String>,
    ) {
        init {
            require(rawBytes.size == RAW_BYTES && words.size == WORD_COUNT)
        }

        /** Single-space 10-word representation shown once to the user at export time. */
        val phrase: String get() = words.joinToString(" ")

        /** Overwrites [rawBytes] in place once the backup encryption key has been derived. */
        fun wipeRaw() {
            rawBytes.fill(0)
        }
    }

    /** Outcome of parsing a user-entered 10-word export key before running Argon2id. */
    sealed interface ParseResult {
        /** Valid 10-word export key; caller must overwrite [rawBytes] after deriving the bundle key. */
        class Valid(val rawBytes: ByteArray) : ParseResult

        /** Nothing was entered. */
        data object Empty : ParseResult

        /** [found] words were entered instead of [WORD_COUNT]. */
        data class WrongWordCount(val found: Int) : ParseResult

        /** Word at 1-based [position] is not in the 8,192-word dictionary. */
        data class UnknownWord(val position: Int) : ParseResult

        /** All 10 words are dictionary words, but the 2-bit SHA-256 checksum does not match. */
        data object ChecksumMismatch : ParseResult
    }

    /** Draws 16 random bytes from [random] and encodes them as 10 words with a 2-bit checksum. */
    fun generate(random: SecureRandom = SecureRandom()): Generated {
        val raw = ByteArray(RAW_BYTES).also(random::nextBytes)
        val words = encodeWords(raw)
        return Generated(rawBytes = raw, words = words)
    }

    /**
     * Encodes a 16-byte [rawBytes] key into 10 lowercase ASCII dictionary words (`word1 ... word10`).
     * Does not modify [rawBytes].
     */
    fun encodeWords(rawBytes: ByteArray): List<String> {
        require(rawBytes.size == RAW_BYTES) { "An export key has $RAW_BYTES bytes" }
        val checksum = checksum2Bits(rawBytes)
        val dictionary = ExportKeyWords.WORDS
        val out = ArrayList<String>(WORD_COUNT)
        for (wordIndex in 0 until WORD_COUNT) {
            var value = 0
            val baseBit = wordIndex * ExportKeyWords.BITS_PER_WORD
            for (offset in 0 until ExportKeyWords.BITS_PER_WORD) {
                val bitIndex = baseBit + offset
                val bit = if (bitIndex < RAW_BYTES * 8) {
                    (rawBytes[bitIndex / 8].toInt() ushr (7 - (bitIndex % 8))) and 1
                } else {
                    (checksum ushr (TOTAL_BITS - 1 - bitIndex)) and 1
                }
                value = (value shl 1) or bit
            }
            out.add(dictionary[value])
        }
        return out
    }

    /**
     * Parses [input] (splitting on whitespace or hyphens and case-folding ASCII letters to
     * lowercase), verifies every word against [ExportKeyWords] and checks the 2-bit SHA-256
     * checksum. Does not modify [input] (callers wipe their own `CharArray`).
     */
    fun parse(input: CharArray): ParseResult {
        val indices = IntArray(WORD_COUNT)
        var wordCount = 0
        var firstUnknownWord = 0
        var pos = 0
        val lookup = ExportKeyWords.INDEX_BY_WORD
        val scratch = StringBuilder(16)
        try {
            while (pos < input.size) {
                while (pos < input.size && isSeparator(input[pos])) pos++
                if (pos >= input.size) break
                val start = pos
                while (pos < input.size && !isSeparator(input[pos])) pos++
                wordCount++
                if (wordCount <= WORD_COUNT && firstUnknownWord == 0) {
                    scratch.setLength(0)
                    var asciiLettersOnly = true
                    for (i in start until pos) {
                        val ch = input[i]
                        when (ch) {
                            in 'a'..'z' -> scratch.append(ch)
                            in 'A'..'Z' -> scratch.append((ch.code + ('a'.code - 'A'.code)).toChar())
                            else -> {
                                asciiLettersOnly = false
                                break
                            }
                        }
                    }
                    if (!asciiLettersOnly) {
                        firstUnknownWord = wordCount
                    } else {
                        val dictIndex = lookup[scratch.toString()]
                        if (dictIndex == null) {
                            firstUnknownWord = wordCount
                        } else {
                            indices[wordCount - 1] = dictIndex
                        }
                    }
                }
            }
            if (wordCount == 0) return ParseResult.Empty
            if (wordCount != WORD_COUNT) return ParseResult.WrongWordCount(wordCount)
            if (firstUnknownWord != 0) return ParseResult.UnknownWord(firstUnknownWord)

            val raw = ByteArray(RAW_BYTES)
            var extractedChecksum = 0
            for (wordIndex in 0 until WORD_COUNT) {
                val wordBits = indices[wordIndex]
                val baseBit = wordIndex * ExportKeyWords.BITS_PER_WORD
                for (offset in 0 until ExportKeyWords.BITS_PER_WORD) {
                    val bit = (wordBits ushr (ExportKeyWords.BITS_PER_WORD - 1 - offset)) and 1
                    val bitIndex = baseBit + offset
                    if (bitIndex < RAW_BYTES * 8) {
                        if (bit != 0) {
                            val byteIdx = bitIndex / 8
                            raw[byteIdx] = (raw[byteIdx].toInt() or (1 shl (7 - (bitIndex % 8)))).toByte()
                        }
                    } else {
                        extractedChecksum = (extractedChecksum shl 1) or bit
                    }
                }
            }
            val expectedChecksum = checksum2Bits(raw)
            if (extractedChecksum != expectedChecksum) {
                raw.fill(0)
                return ParseResult.ChecksumMismatch
            }
            return ParseResult.Valid(raw)
        } finally {
            indices.fill(0)
            for (i in 0 until scratch.length) scratch.setCharAt(i, '\u0000')
            scratch.setLength(0)
        }
    }

    private fun isSeparator(ch: Char): Boolean = ch.isWhitespace() || ch == '-'

    private fun checksum2Bits(rawBytes: ByteArray): Int {
        val digest = MessageDigest.getInstance("SHA-256").digest(rawBytes)
        return try {
            (digest[0].toInt() ushr 6) and 0x03
        } finally {
            digest.fill(0)
        }
    }
}
