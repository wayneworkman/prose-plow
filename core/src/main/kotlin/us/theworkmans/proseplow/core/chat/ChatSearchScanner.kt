package us.theworkmans.proseplow.core.chat

import us.theworkmans.proseplow.core.prompt.PromptWhitespace
import java.nio.CharBuffer
import java.text.Normalizer

/**
 * A compiled case-insensitive search query over Unicode code points, backed by an [IntArray] that
 * the caller can overwrite with zeros ([wipe]) once a search pass ends.
 *
 * Runs of whitespace in the query are collapsed to a single ASCII space so that a phrase query
 * matches across line breaks and indentation in message bodies and drafts.
 */
class ChatSearchQuery private constructor(internal val foldedCodePoints: IntArray) {

    /** Number of folded code points in this query (always at least 1). */
    val length: Int get() = foldedCodePoints.size

    /** True once [wipe] has overwritten every code point with zero. */
    val isWiped: Boolean get() = foldedCodePoints.all { it == 0 }

    /** Overwrites the compiled query's code points in place. */
    fun wipe() {
        foldedCodePoints.fill(0)
    }

    companion object {
        /** True when [raw] has no searchable non-whitespace characters. */
        fun isBlank(raw: String): Boolean = PromptWhitespace.isBlank(raw)

        /**
         * Compiles [raw] (normalised to Unicode Normalisation Form C) into a case-folded
         * code-point query, or returns null when [raw] is blank.
         */
        fun compile(raw: String): ChatSearchQuery? {
            if (isBlank(raw)) return null
            val normalized = normaliseCharSequenceToNfc(raw)
            val out = IntArray(normalized.length)
            var count = 0
            var index = 0
            var inSpace = false
            while (index < normalized.length) {
                val cp = Character.codePointAt(normalized, index)
                index += Character.charCount(cp)
                if (isSearchWhitespace(cp)) {
                    if (count > 0) inSpace = true
                } else {
                    if (inSpace) {
                        out[count++] = ' '.code
                        inSpace = false
                    }
                    out[count++] = foldCodePoint(cp)
                }
            }
            if (count == 0) return null
            val trimmed = out.copyOf(count)
            out.fill(0)
            return ChatSearchQuery(trimmed)
        }
    }
}

/**
 * Reusable character working buffer for scanning decrypted UTF-8 session JSON without allocating
 * JVM [String]s for non-matching chats (MEM-05).
 *
 * Every scanned field overwrites the range it wrote before returning, and [wipe] zeroes the whole
 * buffer when a search pass completes or is cancelled.
 */
class ChatSearchScratch(initialCapacity: Int = DEFAULT_CAPACITY) {
    internal var chars: CharArray = CharArray(initialCapacity.coerceAtLeast(MIN_CAPACITY))
        private set

    /** Overwrites the entire working buffer with zeros. */
    fun wipe() {
        chars.fill('\u0000')
    }

    internal fun wipeRange(length: Int) {
        val end = length.coerceIn(0, chars.size)
        if (end > 0) chars.fill('\u0000', 0, end)
    }

    internal fun ensureCapacity(needed: Int): CharArray {
        if (needed <= chars.size) return chars
        val old = chars
        var next = old.size.coerceAtLeast(MIN_CAPACITY)
        while (next < needed) {
            next = if (next > Int.MAX_VALUE / 2) needed else next * 2
        }
        val grown = CharArray(next)
        old.copyInto(grown)
        old.fill('\u0000')
        chars = grown
        return grown
    }

    companion object {
        const val DEFAULT_CAPACITY: Int = 8192
        private const val MIN_CAPACITY: Int = 64
    }
}

/**
 * Full-text chat search over zeroable buffers and in-memory conversations.
 *
 * For stored chats that are not loaded in memory, [scanSessionJson] walks the decrypted UTF-8
 * JSON bytes of [SessionCodec] directly, decoding only searchable conversation fields
 * (`session.messages[*].text`, `session.messages[*].toolSummary` and `session.draft`) into
 * [ChatSearchScratch] and wiping that buffer after every field. Structural JSON keys, enum names,
 * timestamps and identifiers are skipped without decoding, so they neither allocate [String]s nor
 * produce false matches. A JVM [String] is instantiated only when a match is found, for its
 * concise single-line preview snippet.
 */
object ChatSearchScanner {

    /** Maximum number of characters in a returned match snippet (excluding leading/trailing ellipses). */
    const val SNIPPET_MAX_CHARS: Int = 96
    private const val SNIPPET_LEAD_CHARS: Int = 28
    private const val SNIPPET_WORD_NUDGE: Int = 12
    private const val ELLIPSIS: Char = '\u2026'
    private const val REPLACEMENT_CHAR: Int = 0xFFFD

    private val KEY_SESSION = ascii("session")
    private val KEY_MESSAGES = ascii("messages")
    private val KEY_DRAFT = ascii("draft")
    private val KEY_TEXT = ascii("text")
    private val KEY_TOOL_SUMMARY = ascii("toolSummary")

    /**
     * True when [title] matches [query] case-insensitively after NFC normalisation (with runs of
     * whitespace treated as a single space). Allocates no [String] when [title] is already NFC.
     */
    fun matchesTitle(title: CharSequence, query: ChatSearchQuery): Boolean =
        findMatchInCharSequence(normaliseCharSequenceToNfc(title), query) != null

    /**
     * Scans an in-memory [ChatSession]'s messages (`text` and `toolSummary`) and `draft` for
     * [query], returning a concise snippet [String] for the first match, or null when nothing
     * matches. Allocates no [String] when nothing matches and all fields are already NFC.
     */
    fun scanSession(session: ChatSession, query: ChatSearchQuery): String? {
        for (message in session.messages) {
            val messageText = normaliseCharSequenceToNfc(message.text)
            findMatchInCharSequence(messageText, query)?.let { range ->
                return snippetFromCharSequence(messageText, range.first, range.last)
            }
            val summary = message.toolSummary
            if (!summary.isNullOrEmpty()) {
                val summaryText = normaliseCharSequenceToNfc(summary)
                findMatchInCharSequence(summaryText, query)?.let { range ->
                    return snippetFromCharSequence(summaryText, range.first, range.last)
                }
            }
        }
        if (session.draft.isNotEmpty()) {
            val draftText = normaliseCharSequenceToNfc(session.draft)
            findMatchInCharSequence(draftText, query)?.let { range ->
                return snippetFromCharSequence(draftText, range.first, range.last)
            }
        }
        return null
    }

    /**
     * Scans the first [length] UTF-8 bytes of a [SessionCodec]-encoded session in [utf8] for
     * [query], using [scratch] for temporary character decoding and wiping [scratch] before
     * returning. Returns a concise snippet [String] for the first match in message text, tool
     * summaries or the unsent draft, or null when nothing matches or [utf8] is malformed.
     */
    fun scanSessionJson(
        utf8: ByteArray,
        length: Int = utf8.size,
        query: ChatSearchQuery,
        scratch: ChatSearchScratch,
    ): String? {
        val end = length.coerceIn(0, utf8.size)
        if (end == 0) return null
        val cursor = JsonByteCursor(utf8, end)
        return try {
            cursor.scanRoot(query, scratch)
        } finally {
            scratch.wipe()
        }
    }

    private class JsonByteCursor(private val utf8: ByteArray, private val limit: Int) {
        private var pos: Int = 0

        fun scanRoot(query: ChatSearchQuery, scratch: ChatSearchScratch): String? {
            skipWhitespace()
            if (pos >= limit || utf8[pos] != '{'.code.toByte()) return null
            pos++
            while (true) {
                skipWhitespace()
                if (pos >= limit) return null
                val b = utf8[pos].toInt() and 0xFF
                if (b == '}'.code) {
                    pos++
                    return null
                }
                if (b != '"'.code) return null
                val isSession = readKeyMatches(KEY_SESSION) ?: return null
                if (!consumeColon()) return null
                if (isSession) {
                    val hit = scanSessionObject(query, scratch)
                    if (hit != null) return hit
                } else if (!skipValue()) {
                    return null
                }
                if (!consumeCommaOrEnd('}'.code)) return null
                if (utf8[pos - 1] == '}'.code.toByte()) return null
            }
        }

        private fun scanSessionObject(query: ChatSearchQuery, scratch: ChatSearchScratch): String? {
            skipWhitespace()
            if (pos >= limit || utf8[pos] != '{'.code.toByte()) return if (skipValue()) null else null
            pos++
            var draftSnippet: String? = null
            while (true) {
                skipWhitespace()
                if (pos >= limit) return draftSnippet
                val b = utf8[pos].toInt() and 0xFF
                if (b == '}'.code) {
                    pos++
                    return draftSnippet
                }
                if (b != '"'.code) return draftSnippet
                val keyStart = pos + 1
                if (!skipString()) return draftSnippet
                val keyEnd = pos - 1
                if (!consumeColon()) return draftSnippet
                when {
                    keyEquals(keyStart, keyEnd, KEY_MESSAGES) -> {
                        val hit = scanMessagesArray(query, scratch)
                        if (hit != null) return hit
                    }
                    keyEquals(keyStart, keyEnd, KEY_DRAFT) -> {
                        skipWhitespace()
                        if (pos < limit && utf8[pos] == '"'.code.toByte()) {
                            val hit = decodeAndScanString(query, scratch)
                            if (hit != null && draftSnippet == null) draftSnippet = hit
                        } else if (!skipValue()) {
                            return draftSnippet
                        }
                    }
                    else -> if (!skipValue()) return draftSnippet
                }
                if (!consumeCommaOrEnd('}'.code)) return draftSnippet
                if (utf8[pos - 1] == '}'.code.toByte()) return draftSnippet
            }
        }

        private fun scanMessagesArray(query: ChatSearchQuery, scratch: ChatSearchScratch): String? {
            skipWhitespace()
            if (pos >= limit || utf8[pos] != '['.code.toByte()) {
                skipValue()
                return null
            }
            pos++
            while (true) {
                skipWhitespace()
                if (pos >= limit) return null
                val b = utf8[pos].toInt() and 0xFF
                if (b == ']'.code) {
                    pos++
                    return null
                }
                if (b == '{'.code) {
                    val hit = scanMessageObject(query, scratch)
                    if (hit != null) return hit
                } else if (!skipValue()) {
                    return null
                }
                if (!consumeCommaOrEnd(']'.code)) return null
                if (utf8[pos - 1] == ']'.code.toByte()) return null
            }
        }

        private fun scanMessageObject(query: ChatSearchQuery, scratch: ChatSearchScratch): String? {
            pos++ // Opening '{'
            while (true) {
                skipWhitespace()
                if (pos >= limit) return null
                val b = utf8[pos].toInt() and 0xFF
                if (b == '}'.code) {
                    pos++
                    return null
                }
                if (b != '"'.code) return null
                val keyStart = pos + 1
                if (!skipString()) return null
                val keyEnd = pos - 1
                if (!consumeColon()) return null
                val searchable = keyEquals(keyStart, keyEnd, KEY_TEXT) || keyEquals(keyStart, keyEnd, KEY_TOOL_SUMMARY)
                if (searchable) {
                    skipWhitespace()
                    if (pos < limit && utf8[pos] == '"'.code.toByte()) {
                        val hit = decodeAndScanString(query, scratch)
                        if (hit != null) return hit
                    } else if (!skipValue()) {
                        return null
                    }
                } else if (!skipValue()) {
                    return null
                }
                if (!consumeCommaOrEnd('}'.code)) return null
                if (utf8[pos - 1] == '}'.code.toByte()) return null
            }
        }

        /**
         * Decodes the JSON string starting at `utf8[pos] == '"'` into [scratch], advances [pos]
         * past the closing quote, checks for [query], and wipes the written range of [scratch]
         * before returning.
         */
        private fun decodeAndScanString(query: ChatSearchQuery, scratch: ChatSearchScratch): String? {
            pos++ // Opening '"'
            var charLen = 0
            try {
                while (pos < limit) {
                    val b0 = utf8[pos].toInt() and 0xFF
                    if (b0 == '"'.code) {
                        pos++
                        break
                    }
                    if (b0 == '\\'.code) {
                        pos++
                        if (pos >= limit) break
                        when (val esc = utf8[pos++].toInt() and 0xFF) {
                            '"'.code, '\\'.code, '/'.code -> charLen = appendChar(scratch, charLen, esc.toChar())
                            'b'.code -> charLen = appendChar(scratch, charLen, '\b')
                            'f'.code -> charLen = appendChar(scratch, charLen, '\u000C')
                            'n'.code -> charLen = appendChar(scratch, charLen, '\n')
                            'r'.code -> charLen = appendChar(scratch, charLen, '\r')
                            't'.code -> charLen = appendChar(scratch, charLen, '\t')
                            'u'.code -> {
                                val u = readHex4()
                                charLen = appendChar(scratch, charLen, if (u >= 0) u.toChar() else REPLACEMENT_CHAR.toChar())
                            }
                            else -> charLen = appendChar(scratch, charLen, esc.toChar())
                        }
                    } else if (b0 < 0x80) {
                        pos++
                        charLen = appendChar(scratch, charLen, b0.toChar())
                    } else if (b0 in 0xC2..0xDF) {
                        if (pos + 1 < limit && isContinuation(utf8[pos + 1])) {
                            val b1 = utf8[pos + 1].toInt() and 0x3F
                            pos += 2
                            val cp = ((b0 and 0x1F) shl 6) or b1
                            charLen = appendChar(scratch, charLen, cp.toChar())
                        } else {
                            pos++
                            charLen = appendChar(scratch, charLen, REPLACEMENT_CHAR.toChar())
                        }
                    } else if (b0 in 0xE0..0xEF) {
                        if (pos + 2 < limit && isContinuation(utf8[pos + 1]) && isContinuation(utf8[pos + 2])) {
                            val b1 = utf8[pos + 1].toInt() and 0x3F
                            val b2 = utf8[pos + 2].toInt() and 0x3F
                            val cp = ((b0 and 0x0F) shl 12) or (b1 shl 6) or b2
                            if (cp in 0x800..0xFFFF && cp !in 0xD800..0xDFFF) {
                                pos += 3
                                charLen = appendChar(scratch, charLen, cp.toChar())
                            } else {
                                pos++
                                charLen = appendChar(scratch, charLen, REPLACEMENT_CHAR.toChar())
                            }
                        } else {
                            pos++
                            charLen = appendChar(scratch, charLen, REPLACEMENT_CHAR.toChar())
                        }
                    } else if (b0 in 0xF0..0xF4) {
                        if (pos + 3 < limit && isContinuation(utf8[pos + 1]) && isContinuation(utf8[pos + 2]) && isContinuation(utf8[pos + 3])) {
                            val b1 = utf8[pos + 1].toInt() and 0x3F
                            val b2 = utf8[pos + 2].toInt() and 0x3F
                            val b3 = utf8[pos + 3].toInt() and 0x3F
                            val cp = ((b0 and 0x07) shl 18) or (b1 shl 12) or (b2 shl 6) or b3
                            if (cp in 0x10000..0x10FFFF) {
                                pos += 4
                                charLen = appendChar(scratch, charLen, Character.highSurrogate(cp))
                                charLen = appendChar(scratch, charLen, Character.lowSurrogate(cp))
                            } else {
                                pos++
                                charLen = appendChar(scratch, charLen, REPLACEMENT_CHAR.toChar())
                            }
                        } else {
                            pos++
                            charLen = appendChar(scratch, charLen, REPLACEMENT_CHAR.toChar())
                        }
                    } else {
                        pos++
                        charLen = appendChar(scratch, charLen, REPLACEMENT_CHAR.toChar())
                    }
                }
                if (charLen == 0) return null
                var hasComposing = false
                for (i in 0 until charLen) {
                    if (scratch.chars[i] >= FIRST_COMPOSING_CHAR) {
                        hasComposing = true
                        break
                    }
                }
                if (!hasComposing) {
                    val match = findMatchInChars(scratch.chars, charLen, query) ?: return null
                    return snippetFromChars(scratch.chars, charLen, match.first, match.last)
                }
                val view = CharBuffer.wrap(scratch.chars, 0, charLen)
                if (Normalizer.isNormalized(view, Normalizer.Form.NFC)) {
                    val match = findMatchInChars(scratch.chars, charLen, query) ?: return null
                    return snippetFromChars(scratch.chars, charLen, match.first, match.last)
                }
                val nfcChars = Normalizer.normalize(view, Normalizer.Form.NFC).toCharArray()
                try {
                    val match = findMatchInChars(nfcChars, nfcChars.size, query) ?: return null
                    return snippetFromChars(nfcChars, nfcChars.size, match.first, match.last)
                } finally {
                    nfcChars.fill('\u0000')
                }
            } finally {
                scratch.wipeRange(charLen)
            }
        }

        private fun appendChar(scratch: ChatSearchScratch, index: Int, ch: Char): Int {
            val buf = scratch.ensureCapacity(index + 1)
            buf[index] = ch
            return index + 1
        }

        private fun readHex4(): Int {
            if (pos + 4 > limit) {
                pos = limit
                return -1
            }
            var value = 0
            for (i in 0 until 4) {
                val digit = hexDigit(utf8[pos + i].toInt() and 0xFF)
                if (digit < 0) return -1
                value = (value shl 4) or digit
            }
            pos += 4
            return value
        }

        private fun readKeyMatches(expected: ByteArray): Boolean? {
            val start = pos + 1
            if (!skipString()) return null
            val end = pos - 1
            return keyEquals(start, end, expected)
        }

        private fun keyEquals(start: Int, end: Int, expected: ByteArray): Boolean {
            if (end - start != expected.size) return false
            for (i in expected.indices) {
                if (utf8[start + i] != expected[i]) return false
            }
            return true
        }

        private fun consumeColon(): Boolean {
            skipWhitespace()
            if (pos >= limit || utf8[pos] != ':'.code.toByte()) return false
            pos++
            return true
        }

        private fun consumeCommaOrEnd(closingChar: Int): Boolean {
            skipWhitespace()
            if (pos >= limit) return false
            val b = utf8[pos].toInt() and 0xFF
            return when (b) {
                ','.code -> {
                    pos++
                    true
                }
                closingChar -> {
                    pos++
                    true
                }
                else -> false
            }
        }

        private fun skipString(): Boolean {
            pos++ // Opening '"'
            while (pos < limit) {
                val b = utf8[pos++].toInt() and 0xFF
                if (b == '"'.code) return true
                if (b == '\\'.code) {
                    if (pos >= limit) return false
                    pos++
                }
            }
            return false
        }

        private fun skipValue(): Boolean {
            skipWhitespace()
            if (pos >= limit) return false
            return when (utf8[pos].toInt() and 0xFF) {
                '"'.code -> skipString()
                '{'.code -> skipComposite('{'.code, '}'.code)
                '['.code -> skipComposite('['.code, ']'.code)
                else -> {
                    val start = pos
                    while (pos < limit) {
                        val b = utf8[pos].toInt() and 0xFF
                        if (b == ','.code || b == '}'.code || b == ']'.code || isJsonSpace(b)) break
                        pos++
                    }
                    pos > start
                }
            }
        }

        private fun skipComposite(open: Int, close: Int): Boolean {
            var depth = 0
            while (pos < limit) {
                val b = utf8[pos].toInt() and 0xFF
                when (b) {
                    '"'.code -> if (!skipString()) return false
                    open -> {
                        depth++
                        pos++
                    }
                    close -> {
                        depth--
                        pos++
                        if (depth == 0) return true
                    }
                    else -> pos++
                }
            }
            return false
        }

        private fun skipWhitespace() {
            while (pos < limit && isJsonSpace(utf8[pos].toInt() and 0xFF)) pos++
        }

        private fun isContinuation(byte: Byte): Boolean = (byte.toInt() and 0xC0) == 0x80

        private fun isJsonSpace(b: Int): Boolean =
            b == ' '.code || b == '\t'.code || b == '\n'.code || b == '\r'.code

        private fun hexDigit(b: Int): Int = when (b) {
            in '0'.code..'9'.code -> b - '0'.code
            in 'a'.code..'f'.code -> b - 'a'.code + 10
            in 'A'.code..'F'.code -> b - 'A'.code + 10
            else -> -1
        }
    }

    /**
     * Finds [query] inside `chars[0 until length]`, returning the inclusive-start / exclusive-end
     * character indices (`start..endExclusive` stored as `IntRange(start, endExclusive)`), or null.
     */
    private fun findMatchInChars(chars: CharArray, length: Int, query: ChatSearchQuery): IntRange? {
        val needle = query.foldedCodePoints
        val needleLen = needle.size
        var cursor = 0
        while (cursor < length) {
            val cp0 = Character.codePointAt(chars, cursor, length)
            val step0 = Character.charCount(cp0)
            if (!isSearchWhitespace(cp0) && foldCodePoint(cp0) == needle[0]) {
                val end = matchAtChars(chars, length, cursor, needle, needleLen)
                if (end >= 0) return IntRange(cursor, end)
            }
            cursor += step0
        }
        return null
    }

    private fun matchAtChars(chars: CharArray, length: Int, start: Int, needle: IntArray, needleLen: Int): Int {
        var pos = start
        var qi = 0
        while (qi < needleLen) {
            if (pos >= length) return -1
            val expected = needle[qi]
            val cp = Character.codePointAt(chars, pos, length)
            if (expected == ' '.code) {
                if (!isSearchWhitespace(cp)) return -1
                while (pos < length) {
                    val next = Character.codePointAt(chars, pos, length)
                    if (!isSearchWhitespace(next)) break
                    pos += Character.charCount(next)
                }
            } else {
                if (isSearchWhitespace(cp) || foldCodePoint(cp) != expected) return -1
                pos += Character.charCount(cp)
            }
            qi++
        }
        return pos
    }

    private fun findMatchInCharSequence(text: CharSequence, query: ChatSearchQuery): IntRange? {
        val length = text.length
        if (length == 0) return null
        val needle = query.foldedCodePoints
        val needleLen = needle.size
        var cursor = 0
        while (cursor < length) {
            val cp0 = Character.codePointAt(text, cursor)
            val step0 = Character.charCount(cp0)
            if (!isSearchWhitespace(cp0) && foldCodePoint(cp0) == needle[0]) {
                val end = matchAtCharSequence(text, length, cursor, needle, needleLen)
                if (end >= 0) return IntRange(cursor, end)
            }
            cursor += step0
        }
        return null
    }

    private fun matchAtCharSequence(text: CharSequence, length: Int, start: Int, needle: IntArray, needleLen: Int): Int {
        var pos = start
        var qi = 0
        while (qi < needleLen) {
            if (pos >= length) return -1
            val expected = needle[qi]
            val cp = Character.codePointAt(text, pos)
            if (expected == ' '.code) {
                if (!isSearchWhitespace(cp)) return -1
                while (pos < length) {
                    val next = Character.codePointAt(text, pos)
                    if (!isSearchWhitespace(next)) break
                    pos += Character.charCount(next)
                }
            } else {
                if (isSearchWhitespace(cp) || foldCodePoint(cp) != expected) return -1
                pos += Character.charCount(cp)
            }
            qi++
        }
        return pos
    }

    private fun snippetFromChars(chars: CharArray, length: Int, matchStart: Int, matchEndExclusive: Int): String {
        var firstNonBlank = 0
        while (firstNonBlank < length && chars[firstNonBlank].isWhitespace()) firstNonBlank++
        var lastNonBlank = length
        while (lastNonBlank > firstNonBlank && chars[lastNonBlank - 1].isWhitespace()) lastNonBlank--
        if (firstNonBlank >= lastNonBlank) return ""

        var start = (matchStart - SNIPPET_LEAD_CHARS).coerceAtLeast(firstNonBlank)
        if (start > firstNonBlank && chars[start].isLowSurrogate()) start--
        if (start > firstNonBlank) {
            val nudgeLimit = minOf(matchStart, start + SNIPPET_WORD_NUDGE)
            var probe = start
            while (probe < nudgeLimit && !chars[probe].isWhitespace()) probe++
            if (probe < nudgeLimit) {
                while (probe < matchStart && chars[probe].isWhitespace()) probe++
                start = probe
            }
        }

        val out = StringBuilder(SNIPPET_MAX_CHARS + 2)
        if (start > firstNonBlank) out.append(ELLIPSIS)
        var cursor = start
        var inSpace = false
        var contentCount = 0
        val minIndexToInclude = minOf(lastNonBlank, matchEndExclusive)
        while (cursor < lastNonBlank && (contentCount < SNIPPET_MAX_CHARS || cursor < minIndexToInclude)) {
            if (contentCount >= SNIPPET_MAX_CHARS * 2) break
            val ch = chars[cursor++]
            if (ch.isWhitespace()) {
                if (contentCount > 0) inSpace = true
            } else {
                if (inSpace) {
                    out.append(' ')
                    contentCount++
                    inSpace = false
                    if (contentCount >= SNIPPET_MAX_CHARS && cursor >= minIndexToInclude) break
                }
                if (ch.isHighSurrogate() && cursor < lastNonBlank && chars[cursor].isLowSurrogate()) {
                    out.append(ch)
                    out.append(chars[cursor++])
                    contentCount += 2
                } else {
                    out.append(ch)
                    contentCount++
                }
            }
        }
        while (cursor < lastNonBlank && chars[cursor].isWhitespace()) cursor++
        if (cursor < lastNonBlank) out.append(ELLIPSIS)
        return out.toString()
    }

    private fun snippetFromCharSequence(text: CharSequence, matchStart: Int, matchEndExclusive: Int): String {
        val length = text.length
        var firstNonBlank = 0
        while (firstNonBlank < length && text[firstNonBlank].isWhitespace()) firstNonBlank++
        var lastNonBlank = length
        while (lastNonBlank > firstNonBlank && text[lastNonBlank - 1].isWhitespace()) lastNonBlank--
        if (firstNonBlank >= lastNonBlank) return ""

        var start = (matchStart - SNIPPET_LEAD_CHARS).coerceAtLeast(firstNonBlank)
        if (start > firstNonBlank && text[start].isLowSurrogate()) start--
        if (start > firstNonBlank) {
            val nudgeLimit = minOf(matchStart, start + SNIPPET_WORD_NUDGE)
            var probe = start
            while (probe < nudgeLimit && !text[probe].isWhitespace()) probe++
            if (probe < nudgeLimit) {
                while (probe < matchStart && text[probe].isWhitespace()) probe++
                start = probe
            }
        }

        val out = StringBuilder(SNIPPET_MAX_CHARS + 2)
        if (start > firstNonBlank) out.append(ELLIPSIS)
        var cursor = start
        var inSpace = false
        var contentCount = 0
        val minIndexToInclude = minOf(lastNonBlank, matchEndExclusive)
        while (cursor < lastNonBlank && (contentCount < SNIPPET_MAX_CHARS || cursor < minIndexToInclude)) {
            if (contentCount >= SNIPPET_MAX_CHARS * 2) break
            val ch = text[cursor++]
            if (ch.isWhitespace()) {
                if (contentCount > 0) inSpace = true
            } else {
                if (inSpace) {
                    out.append(' ')
                    contentCount++
                    inSpace = false
                    if (contentCount >= SNIPPET_MAX_CHARS && cursor >= minIndexToInclude) break
                }
                if (ch.isHighSurrogate() && cursor < lastNonBlank && text[cursor].isLowSurrogate()) {
                    out.append(ch)
                    out.append(text[cursor++])
                    contentCount += 2
                } else {
                    out.append(ch)
                    contentCount++
                }
            }
        }
        while (cursor < lastNonBlank && text[cursor].isWhitespace()) cursor++
        if (cursor < lastNonBlank) out.append(ELLIPSIS)
        return out.toString()
    }

    private fun ascii(text: String): ByteArray = ByteArray(text.length) { text[it].code.toByte() }
}

internal fun foldCodePoint(codePoint: Int): Int =
    Character.toLowerCase(Character.toUpperCase(codePoint))

internal fun isSearchWhitespace(codePoint: Int): Boolean =
    Character.isWhitespace(codePoint) || Character.isSpaceChar(codePoint)

/** The first character that can change under normalisation to Form C (U+0300, the first combining mark). */
private const val FIRST_COMPOSING_CHAR: Char = '\u0300'

internal fun normaliseCharSequenceToNfc(text: CharSequence): CharSequence {
    var hasComposing = false
    for (i in 0 until text.length) {
        if (text[i] >= FIRST_COMPOSING_CHAR) {
            hasComposing = true
            break
        }
    }
    if (!hasComposing) return text
    if (Normalizer.isNormalized(text, Normalizer.Form.NFC)) return text
    return Normalizer.normalize(text, Normalizer.Form.NFC)
}
