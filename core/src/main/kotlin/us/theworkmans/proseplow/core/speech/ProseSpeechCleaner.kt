package us.theworkmans.proseplow.core.speech

import us.theworkmans.proseplow.core.tools.QwenToolFormat

/**
 * Cleans an assistant reply into spoken English prose and segments it into concise sentence chunks
 * suitable for pipelined on-device Kokoro-82M synthesis.
 *
 * Hidden blocks (`<think>`, `<tool_call>`, `<tool_response>`, `<sources>`, including implicit
 * Qwen3.5 reasoning before `</think>`) are removed first, fenced code blocks, Markdown syntax,
 * link destinations and bare URLs are stripped in linear `O(N)` passes without recursive regular
 * expressions, and common English abbreviations, numbers, years, ordinals, currencies and
 * percentages are expanded into spoken English words.
 */
object ProseSpeechCleaner {

    /** Default character budget per spoken chunk (~35-45 words, safely under 500 Kokoro phonemes). */
    const val DEFAULT_MAX_CHUNK_CHARS: Int = 220

    private val HEADING_PREFIX = Regex("""^[ \t]*#{1,6}[ \t]+""")
    private val BLOCKQUOTE_PREFIX = Regex("""^[ \t]*>[ \t>]*""")
    private val TASK_BULLET_PREFIX = Regex("""^[ \t]*(?:[-*+]|\d{1,9}[.)])[ \t]+\[[ xX]\][ \t]+""")
    private val UNORDERED_BULLET_PREFIX = Regex("""^[ \t]*[-*+][ \t]+""")

    private val AUTOLINK_URL = Regex("""<https?://[^>\s]+>""")
    private val BARE_URL = Regex("""\bhttps?://\S+""")
    private val HTML_BR = Regex("""(?i)<br[ \t]*/?>""")
    private val HTML_INLINE_TAG = Regex("""</?[a-zA-Z][a-zA-Z0-9-]*(?:\s[^>]*)?>""")
    private val INLINE_CODE = Regex("""(?<!`)`++([^`\n]++)`++""")
    private val BOLD_ITALIC_STAR = Regex("""(?<!\*)\*{1,3}+([^*\n]++)\*{1,3}+""")
    private val BOLD_ITALIC_UNDER = Regex("""\b_{1,3}+([^_\n]++)_{1,3}+\b""")
    private val STRIKETHROUGH = Regex("""(?<!~)~~([^~\n]++)~~""")
    private val IDENTIFIER_UNDERSCORE = Regex("""(?<=[A-Za-z0-9])_(?=[A-Za-z0-9])""")

    private val ABBREV_E_G = Regex("""(?i)\be\.g\.(?=\s|,|;|:|\)|$)""")
    private val ABBREV_I_E = Regex("""(?i)\bi\.e\.(?=\s|,|;|:|\)|$)""")
    private val ABBREV_ETC = Regex("""(?i)\betc\.(?=\s|,|;|:|\)|!|\?|$)""")
    private val ABBREV_VS = Regex("""(?i)\bvs\.?(?=\s)""")
    private val ABBREV_APPROX = Regex("""(?i)\bapprox\.(?=\s)""")
    private val TITLE_DR = Regex("""\bDr\.(?=\s+[A-Z])""")
    private val TITLE_MR = Regex("""\bMr\.(?=\s+[A-Z])""")
    private val TITLE_MRS = Regex("""\bMrs\.(?=\s+[A-Z])""")
    private val TITLE_MS = Regex("""\bMs\.(?=\s+[A-Z])""")
    private val TITLE_PROF = Regex("""\bProf\.(?=\s+[A-Z])""")
    private val TITLE_ST = Regex("""\bSt\.(?=\s+[A-Z])""")
    private val TITLE_JR = Regex("""\bJr\.(?=\s|,|;|:|\.|$)""")
    private val TITLE_SR = Regex("""\bSr\.(?=\s|,|;|:|\.|$)""")
    private val ABBREV_NO_DIGIT = Regex("""\bNo\.[ \t]*(?=\d)""")
    private val ABBREV_FIG_DIGIT = Regex("""(?i)\bFig\.[ \t]*(?=\d)""")

    // Flat possessive digit/comma classes avoid recursive group stack overflows on large inputs;
    // comma grouping is validated in Kotlin via splitTrailingCommaAndValidate.
    private val CURRENCY_WITH_SCALE = Regex(
        """([$\u00A3\u20AC])[ \t]*(\d[\d,]*+)(?:\.(\d++))?[ \t]+(million|billion|trillion)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val CURRENCY_PLAIN = Regex("""([$\u00A3\u20AC])[ \t]*(\d[\d,]*+)(?:\.(\d{1,2}))?(?![A-Za-z0-9])""")
    private val TEMPERATURE = Regex("""(-?\d+(?:\.\d++)?)[ \t]*\u00B0[ \t]*([CFcf])\b""")
    private val DEGREE_ONLY = Regex("""(-?\d+(?:\.\d++)?)[ \t]*\u00B0""")
    private val PERCENTAGE = Regex("""(?<![A-Za-z0-9.,])(-?)(\d[\d,]*+)(?:\.(\d++))?[ \t]*%""")
    private val ORDINAL = Regex("""(?<![A-Za-z0-9.,])(\d[\d,]*+)(st|nd|rd|th)\b""", RegexOption.IGNORE_CASE)
    private val DECIMAL_NUMBER = Regex("""(?<![A-Za-z0-9.,])(-?)(\d[\d,]*+)\.(\d++)(?![A-Za-z0-9]|\.\d)""")
    private val INTEGER_NUMBER = Regex("""(?<![A-Za-z0-9.,])(-?)(\d[\d,]*+)(?![A-Za-z0-9]|\.\d)""")
    private val SPEAKABLE_CHAR = Regex("""[A-Za-z0-9]""")
    private val MULTI_SPACE = Regex("""[ \t]+""")

    private val ONES = arrayOf(
        "zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine",
        "ten", "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen",
        "seventeen", "eighteen", "nineteen",
    )
    private val TENS = arrayOf(
        "", "", "twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety",
    )

    private fun extractVisibleProse(rawMessage: String): String {
        if (rawMessage.isBlank()) return ""
        // Strip implicit or explicit reasoning up to the last </think> FIRST so mentions of
        // <sources> or <tool_call> inside hidden reasoning cannot swallow the closing </think>.
        val closeThinkIdx = rawMessage.lastIndexOf("</think>", ignoreCase = true)
        var s = if (closeThinkIdx >= 0) {
            rawMessage.substring(closeThinkIdx + "</think>".length)
        } else {
            rawMessage
        }
        s = stripTagBlocks(s, "<think>", "</think>")
        s = stripTagBlocks(s, "<tool_call>", "</tool_call>")
        s = stripTagBlocks(s, "<tool_response>", "</tool_response>")
        s = stripTagBlocks(s, "<sources>", "</sources>")
        return QwenToolFormat.visibleText(s)
    }

    private fun stripTagBlocks(text: String, openTag: String, closeTag: String): String {
        var idx = text.indexOf(openTag, ignoreCase = true)
        if (idx < 0) return text
        val sb = StringBuilder(text.length)
        var cursor = 0
        while (idx >= 0) {
            sb.append(text, cursor, idx)
            val afterOpen = idx + openTag.length
            val closeIdx = text.indexOf(closeTag, startIndex = afterOpen, ignoreCase = true)
            if (closeIdx < 0) {
                return sb.toString()
            }
            sb.append('\n')
            cursor = closeIdx + closeTag.length
            idx = text.indexOf(openTag, startIndex = cursor, ignoreCase = true)
        }
        sb.append(text, cursor, text.length)
        return sb.toString()
    }

    /** True when [rawMessage] leaves at least one speakable word or digit after filtering and stripping. */
    fun hasSpeakableProse(rawMessage: String): Boolean {
        val visible = extractVisibleProse(rawMessage)
        if (visible.isBlank()) return false
        return SPEAKABLE_CHAR.containsMatchIn(stripMarkdownAndUrls(visible))
    }

    /** Filters hidden tags, strips Markdown syntax and expands numbers/abbreviations into spoken English. */
    fun cleanToSpokenEnglish(rawMessage: String): String {
        val visible = extractVisibleProse(rawMessage)
        if (visible.isBlank()) return ""
        val stripped = stripMarkdownAndUrls(visible)
        if (stripped.isBlank()) return ""
        return expandEnglishExpressions(stripped)
    }

    /**
     * Cleans [rawMessage] and splits it into spoken sentence or clause chunks of at most
     * [maxChunkChars] characters so Sentence 1 plays promptly while Sentence 2 synthesises ahead.
     */
    fun segmentSentences(
        rawMessage: String,
        maxChunkChars: Int = DEFAULT_MAX_CHUNK_CHARS,
    ): List<String> {
        val limit = maxChunkChars.coerceAtLeast(40)
        val cleaned = cleanToSpokenEnglish(rawMessage)
        if (cleaned.isBlank()) return emptyList()

        val result = ArrayList<String>()
        val paraBuf = StringBuilder()
        fun flushParagraph() {
            if (paraBuf.isEmpty()) return
            val flat = paraBuf.toString().replace(MULTI_SPACE, " ").trim()
            paraBuf.setLength(0)
            if (flat.isEmpty() || !SPEAKABLE_CHAR.containsMatchIn(flat)) return
            for (sentence in splitSentenceBoundaries(flat)) {
                if (!SPEAKABLE_CHAR.containsMatchIn(sentence)) continue
                splitLongClause(sentence, limit, result)
            }
        }
        for (line in cleaned.lines()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) {
                flushParagraph()
            } else {
                if (paraBuf.isNotEmpty()) paraBuf.append(' ')
                paraBuf.append(trimmed)
            }
        }
        flushParagraph()
        return result
    }

    private fun stripMarkdownAndUrls(visible: String): String {
        val outLines = ArrayList<String>()
        var inFence = false
        var fenceChar = '\u0000'
        var fenceLen = 0

        for (rawLine in visible.lines()) {
            if (inFence) {
                if (isFenceClose(rawLine, fenceChar, fenceLen)) {
                    inFence = false
                }
                continue
            }
            val fenceOpen = parseFenceOpen(rawLine)
            if (fenceOpen != null) {
                inFence = true
                fenceChar = fenceOpen.first
                fenceLen = fenceOpen.second
                continue
            }
            if (isRefLinkDefLine(rawLine) || isHorizontalRuleLine(rawLine) || isTableSeparatorLine(rawLine)) {
                continue
            }
            var line = rawLine
            val isHeading = HEADING_PREFIX.containsMatchIn(line)
            line = HEADING_PREFIX.replace(line, "")
            line = BLOCKQUOTE_PREFIX.replace(line, "")
            line = TASK_BULLET_PREFIX.replace(line, "")
            line = UNORDERED_BULLET_PREFIX.replace(line, "")
            line = HTML_BR.replace(line, ". ")
            line = unwrapMarkdownLinks(line)
            line = AUTOLINK_URL.replace(line, " ")
            line = BARE_URL.replace(line, " ")
            line = INLINE_CODE.replace(line, "$1")
            line = HTML_INLINE_TAG.replace(line, " ")
            repeat(2) {
                line = BOLD_ITALIC_STAR.replace(line, "$1")
                line = BOLD_ITALIC_UNDER.replace(line, "$1")
                line = STRIKETHROUGH.replace(line, "$1")
            }
            if ('|' in line) {
                line = line.trim().trim('|').split('|').map { it.trim() }.filter { it.isNotEmpty() }.joinToString(", ")
            }
            line = IDENTIFIER_UNDERSCORE.replace(line, " ")
            line = line.replace("`", "").replace(MULTI_SPACE, " ").trim()
            if (line.isEmpty()) {
                outLines += ""
            } else {
                if (isHeading && line.last() !in ".!?:;") {
                    line += "."
                }
                outLines += line
            }
        }
        return outLines.joinToString("\n").trim()
    }

    private fun parseFenceOpen(line: String): Pair<Char, Int>? {
        var i = 0
        while (i < line.length && (line[i] == ' ' || line[i] == '\t')) i++
        if (i >= line.length) return null
        val ch = line[i]
        if (ch != '`' && ch != '~') return null
        var count = 0
        while (i < line.length && line[i] == ch) {
            count++
            i++
        }
        if (count < 3) return null
        if (ch == '`') {
            // CommonMark backtick fences cannot contain backticks in the info string (that is inline code).
            while (i < line.length) {
                if (line[i] == '`') return null
                i++
            }
        }
        return ch to count
    }

    private fun isFenceClose(line: String, fenceChar: Char, minLen: Int): Boolean {
        var i = 0
        while (i < line.length && (line[i] == ' ' || line[i] == '\t')) i++
        var count = 0
        while (i < line.length && line[i] == fenceChar) {
            count++
            i++
        }
        if (count < minLen) return false
        while (i < line.length) {
            if (line[i] != ' ' && line[i] != '\t') return false
            i++
        }
        return true
    }

    private fun isRefLinkDefLine(line: String): Boolean {
        var i = 0
        while (i < line.length && (line[i] == ' ' || line[i] == '\t')) i++
        if (i >= line.length || line[i] != '[') return false
        i++
        val labelStart = i
        while (i < line.length && line[i] != ']' && line[i] != '[') i++
        if (i == labelStart || i + 1 >= line.length || line[i] != ']' || line[i + 1] != ':') return false
        i += 2
        while (i < line.length && (line[i] == ' ' || line[i] == '\t')) i++
        return i < line.length
    }

    private fun isHorizontalRuleLine(line: String): Boolean {
        var ruleChar = '\u0000'
        var count = 0
        for (ch in line) {
            if (ch == ' ' || ch == '\t') continue
            if (ch != '-' && ch != '*' && ch != '_') return false
            if (ruleChar == '\u0000') {
                ruleChar = ch
            } else if (ch != ruleChar) {
                return false
            }
            count++
        }
        return count >= 3
    }

    private fun isTableSeparatorLine(line: String): Boolean {
        if ('|' !in line) return false
        var i = 0
        val n = line.length
        while (i < n && (line[i] == ' ' || line[i] == '\t')) i++
        if (i >= n) return false
        if (line[i] == '|') i++
        var cells = 0
        while (i < n) {
            while (i < n && (line[i] == ' ' || line[i] == '\t')) i++
            if (i >= n) break
            if (line[i] == ':') i++
            var dashes = 0
            while (i < n && line[i] == '-') {
                dashes++
                i++
            }
            if (dashes < 2) return false
            if (i < n && line[i] == ':') i++
            while (i < n && (line[i] == ' ' || line[i] == '\t')) i++
            cells++
            if (i < n) {
                if (line[i] != '|') return false
                i++
            }
        }
        return cells >= 1
    }

    /**
     * Unwraps `![alt](url)`, `[label](url)` and `[label][ref]` into `alt` / `label` in strictly
     * linear `O(N)` time using precomputed bracket and parenthesis match tables.
     */
    private fun unwrapMarkdownLinks(line: String): String {
        val n = line.length
        if (n < 4 || '[' !in line) return line

        val matchBracket = IntArray(n) { -1 }
        val matchParen = IntArray(n) { -1 }
        val bracketStack = IntArray(n)
        var bTop = 0
        val parenStack = IntArray(n)
        var pTop = 0

        var idx = 0
        while (idx < n) {
            val ch = line[idx]
            if (ch == '\\' && idx + 1 < n) {
                idx += 2
                continue
            }
            when (ch) {
                '[' -> bracketStack[bTop++] = idx
                ']' -> if (bTop > 0) {
                    val open = bracketStack[--bTop]
                    matchBracket[open] = idx
                }
                '(' -> parenStack[pTop++] = idx
                ')' -> if (pTop > 0) {
                    val open = parenStack[--pTop]
                    matchParen[open] = idx
                }
            }
            idx++
        }

        val sb = StringBuilder(n)
        var i = 0
        while (i < n) {
            val isImage = line[i] == '!' && i + 1 < n && line[i + 1] == '['
            val openB = if (isImage) i + 1 else if (line[i] == '[') i else -1
            if (openB >= 0) {
                val closeB = matchBracket[openB]
                if (closeB > openB || (isImage && closeB == openB + 1)) {
                    val afterB = closeB + 1
                    if (afterB < n && line[afterB] == '(') {
                        val closeP = matchParen[afterB]
                        if (closeP > afterB && !containsWhitespace(line, afterB + 1, closeP)) {
                            sb.append(line, openB + 1, closeB)
                            i = closeP + 1
                            continue
                        }
                    } else if (!isImage && afterB < n && line[afterB] == '[') {
                        val closeRef = matchBracket[afterB]
                        if (closeRef >= afterB + 1) {
                            sb.append(line, openB + 1, closeB)
                            i = closeRef + 1
                            continue
                        }
                    }
                }
            }
            sb.append(line[i])
            i++
        }
        return sb.toString()
    }

    private fun containsWhitespace(s: String, start: Int, endExclusive: Int): Boolean {
        for (k in start until endExclusive) {
            if (s[k].isWhitespace()) return true
        }
        return false
    }

    private fun isValidNumberToken(raw: String): Boolean {
        if (raw.isEmpty() || raw.length > 23) return false
        if (',' !in raw) {
            return raw.length <= 15 && raw.all { it in '0'..'9' }
        }
        val parts = raw.split(',')
        if (parts[0].length !in 1..3 || !parts[0].all { it in '0'..'9' }) return false
        for (i in 1 until parts.size) {
            if (parts[i].length != 3 || !parts[i].all { it in '0'..'9' }) return false
        }
        return (parts.sumOf { it.length }) <= 15
    }

    private fun splitTrailingComma(token: String): Pair<String, String> =
        if (token.endsWith(',')) token.dropLast(1) to "," else token to ""

    private fun expandEnglishExpressions(text: String): String {
        var s = text
            .replace('\u2018', '\'')
            .replace('\u2019', '\'')
            .replace('\u201C', '"')
            .replace('\u201D', '"')
            .replace("\u2013", " \u2014 ")

        // Protect abbreviations and titles before general number/sentence processing.
        s = ABBREV_E_G.replace(s, "for example")
        s = ABBREV_I_E.replace(s, "that is")
        s = ABBREV_ETC.replace(s, "et cetera")
        s = ABBREV_VS.replace(s, "versus")
        s = ABBREV_APPROX.replace(s, "approximately")
        s = TITLE_DR.replace(s, "Doctor")
        s = TITLE_MR.replace(s, "Mister")
        s = TITLE_MRS.replace(s, "Missus")
        s = TITLE_MS.replace(s, "Miss")
        s = TITLE_PROF.replace(s, "Professor")
        s = TITLE_ST.replace(s, "Saint")
        s = TITLE_JR.replace(s, "Junior")
        s = TITLE_SR.replace(s, "Senior")
        s = ABBREV_NO_DIGIT.replace(s, "number ")
        s = ABBREV_FIG_DIGIT.replace(s, "Figure ")

        // Currencies with scale word ($2.5 million -> two point five million dollars).
        s = CURRENCY_WITH_SCALE.replace(s) { m ->
            val sym = m.groupValues[1][0]
            val rawWhole = m.groupValues[2]
            if (!isValidNumberToken(rawWhole)) return@replace m.value
            val whole = rawWhole.replace(",", "")
            val frac = m.groupValues[3]
            val scale = m.groupValues[4].lowercase()
            val unitPlural = currencyMajorPlural(sym)
            val numWords = if (frac.isEmpty()) cardinalWords(whole, allowYear = false) else decimalWords(whole, frac)
            "$numWords $scale $unitPlural"
        }

        // Plain currencies ($19.95 -> nineteen dollars and ninety five cents).
        s = CURRENCY_PLAIN.replace(s) { m ->
            val sym = m.groupValues[1][0]
            val frac = m.groupValues[3]
            val (rawWhole, trailing) = if (frac.isEmpty()) splitTrailingComma(m.groupValues[2]) else (m.groupValues[2] to "")
            if (!isValidNumberToken(rawWhole)) return@replace m.value
            val whole = rawWhole.replace(",", "")
            val major = if (whole == "1") currencyMajorSingular(sym) else currencyMajorPlural(sym)
            val base = "${cardinalWords(whole, allowYear = false)} $major"
            val spoken = if (frac.isEmpty()) {
                base
            } else {
                val two = if (frac.length == 1) "${frac}0" else frac
                val cents = two.toIntOrNull() ?: 0
                if (cents == 0) {
                    base
                } else {
                    val minor = if (cents == 1) currencyMinorSingular(sym) else currencyMinorPlural(sym)
                    "$base and ${underThousandWords(cents.toLong())} $minor"
                }
            }
            spoken + trailing
        }

        // Temperatures & degrees.
        s = TEMPERATURE.replace(s) { m ->
            val rawNum = m.groupValues[1]
            val wholeCheck = rawNum.removePrefix("-").substringBefore('.')
            if (wholeCheck.length > 15) return@replace m.value
            val unit = if (m.groupValues[2].equals("C", ignoreCase = true)) "Celsius" else "Fahrenheit"
            val spoken = expandSignedDecimalOrInt(rawNum)
            val deg = if (rawNum == "1" || rawNum == "-1") "degree" else "degrees"
            "$spoken $deg $unit"
        }
        s = DEGREE_ONLY.replace(s) { m ->
            val rawNum = m.groupValues[1]
            val wholeCheck = rawNum.removePrefix("-").substringBefore('.')
            if (wholeCheck.length > 15) return@replace m.value
            val spoken = expandSignedDecimalOrInt(rawNum)
            val deg = if (rawNum == "1" || rawNum == "-1") "degree" else "degrees"
            "$spoken $deg"
        }

        // Percentages (45% -> forty five percent, 3.5% -> three point five percent).
        s = PERCENTAGE.replace(s) { m ->
            val neg = m.groupValues[1] == "-"
            val rawWhole = m.groupValues[2]
            if (!isValidNumberToken(rawWhole)) return@replace m.value
            val whole = rawWhole.replace(",", "")
            val frac = m.groupValues[3]
            val core = if (frac.isEmpty()) cardinalWords(whole, allowYear = false) else decimalWords(whole, frac)
            val prefix = if (neg) "minus " else ""
            "$prefix$core percent"
        }

        // Ordinals (1st -> first, 21st -> twenty first).
        s = ORDINAL.replace(s) { m ->
            val rawDigits = m.groupValues[1]
            if (!isValidNumberToken(rawDigits)) return@replace m.value
            ordinalWords(rawDigits.replace(",", ""))
        }

        // Decimals (3.14 -> three point one four).
        s = DECIMAL_NUMBER.replace(s) { m ->
            val neg = m.groupValues[1] == "-"
            val rawWhole = m.groupValues[2]
            val frac = m.groupValues[3]
            if (!isValidNumberToken(rawWhole) || frac.length > 12) return@replace m.value
            val whole = rawWhole.replace(",", "")
            val prefix = if (neg) "minus " else ""
            "$prefix${decimalWords(whole, frac)}"
        }

        // Integers & years (2026 -> twenty twenty six, 1,234 -> one thousand two hundred thirty four).
        s = INTEGER_NUMBER.replace(s) { m ->
            val neg = m.groupValues[1] == "-"
            val (raw, trailing) = splitTrailingComma(m.groupValues[2])
            if (!isValidNumberToken(raw)) return@replace m.value
            val hasComma = ',' in raw
            val digits = raw.replace(",", "")
            val prefix = if (neg) "minus " else ""
            "$prefix${cardinalWords(digits, allowYear = !neg && !hasComma)}$trailing"
        }

        s = s.replace(" & ", " and ")
        return s.lines().joinToString("\n") { it.replace(MULTI_SPACE, " ").trim() }.trim()
    }

    private fun expandSignedDecimalOrInt(raw: String): String {
        val neg = raw.startsWith("-")
        val body = raw.removePrefix("-")
        val prefix = if (neg) "minus " else ""
        return if ('.' in body) {
            val whole = body.substringBefore('.')
            val frac = body.substringAfter('.')
            "$prefix${decimalWords(whole, frac)}"
        } else {
            "$prefix${cardinalWords(body, allowYear = false)}"
        }
    }

    private fun decimalWords(wholeDigits: String, fracDigits: String): String {
        val whole = cardinalWords(wholeDigits, allowYear = false)
        val frac = fracDigits.map { ONES[it - '0'] }.joinToString(" ")
        return "$whole point $frac"
    }

    private fun cardinalWords(digits: String, allowYear: Boolean): String {
        if (digits.isEmpty()) return ""
        if ((digits.length > 1 && digits[0] == '0') || digits.length > 15) {
            return digits.map { ONES[it - '0'] }.joinToString(" ")
        }
        val value = digits.toLongOrNull() ?: return digits.map { ONES[it - '0'] }.joinToString(" ")
        if (value == 0L) return "zero"

        if (allowYear && digits.length == 4 && value in 1100L..2099L && (value % 1000L >= 10L)) {
            val hi = value / 100L
            val lo = value % 100L
            return when {
                lo == 0L -> "${underThousandWords(hi)} hundred"
                lo < 10L -> "${underThousandWords(hi)} oh ${underThousandWords(lo)}"
                else -> "${underThousandWords(hi)} ${underThousandWords(lo)}"
            }
        }

        val scales = arrayOf(
            1_000_000_000_000L to " trillion",
            1_000_000_000L to " billion",
            1_000_000L to " million",
            1_000L to " thousand",
            1L to "",
        )
        var rem = value
        val parts = ArrayList<String>()
        for ((div, label) in scales) {
            if (rem >= div) {
                val chunk = rem / div
                rem %= div
                parts += underThousandWords(chunk) + label
            }
        }
        return parts.joinToString(" ")
    }

    private fun underThousandWords(v: Long): String {
        var rem = v.toInt()
        val sb = StringBuilder()
        if (rem >= 100) {
            sb.append(ONES[rem / 100]).append(" hundred")
            rem %= 100
            if (rem > 0) sb.append(' ')
        }
        if (rem >= 20) {
            sb.append(TENS[rem / 10])
            if (rem % 10 != 0) sb.append(' ').append(ONES[rem % 10])
        } else if (rem > 0 || sb.isEmpty()) {
            sb.append(ONES[rem])
        }
        return sb.toString()
    }

    private fun ordinalWords(digits: String): String {
        val card = cardinalWords(digits, allowYear = false)
        val idx = card.lastIndexOf(' ')
        val head = if (idx >= 0) card.substring(0, idx + 1) else ""
        val tail = if (idx >= 0) card.substring(idx + 1) else card
        val ordTail = when (tail) {
            "one" -> "first"
            "two" -> "second"
            "three" -> "third"
            "five" -> "fifth"
            "eight" -> "eighth"
            "nine" -> "ninth"
            "twelve" -> "twelfth"
            else -> if (tail.endsWith("y") && tail.length > 1) tail.dropLast(1) + "ieth" else tail + "th"
        }
        return head + ordTail
    }

    private fun currencyMajorSingular(sym: Char): String = when (sym) {
        '\u00A3' -> "pound"
        '\u20AC' -> "euro"
        else -> "dollar"
    }

    private fun currencyMajorPlural(sym: Char): String = when (sym) {
        '\u00A3' -> "pounds"
        '\u20AC' -> "euros"
        else -> "dollars"
    }

    private fun currencyMinorSingular(sym: Char): String = if (sym == '\u00A3') "penny" else "cent"

    private fun currencyMinorPlural(sym: Char): String = if (sym == '\u00A3') "pence" else "cents"

    private fun splitSentenceBoundaries(paragraph: String): List<String> {
        val sentences = ArrayList<String>()
        val buf = StringBuilder()
        var i = 0
        while (i < paragraph.length) {
            val ch = paragraph[i]
            buf.append(ch)
            if (ch == '.' || ch == '!' || ch == '?') {
                while (i + 1 < paragraph.length && (paragraph[i + 1] == '"' || paragraph[i + 1] == ')' || paragraph[i + 1] == '\'')) {
                    i++
                    buf.append(paragraph[i])
                }
                if (i + 1 >= paragraph.length || paragraph[i + 1].isWhitespace()) {
                    val trimmed = buf.toString().trim()
                    if (trimmed.isNotEmpty()) sentences += trimmed
                    buf.setLength(0)
                }
            }
            i++
        }
        val tail = buf.toString().trim()
        if (tail.isNotEmpty()) sentences += tail
        return sentences
    }

    private fun splitLongClause(sentence: String, limit: Int, out: MutableList<String>) {
        var rem = sentence.trim()
        while (rem.length > limit) {
            var cut = findBreakBefore(rem, limit, charArrayOf(';', ':', '\u2014'))
            if (cut < limit / 3) {
                cut = findBreakBefore(rem, limit, charArrayOf(','))
            }
            if (cut < limit / 3) {
                cut = rem.lastIndexOf(' ', limit)
            }
            if (cut <= 0) {
                cut = limit
            }
            val head = rem.substring(0, cut).trim()
            if (head.isNotEmpty() && SPEAKABLE_CHAR.containsMatchIn(head)) {
                out += head
            }
            rem = rem.substring(cut).trim()
        }
        if (rem.isNotEmpty() && SPEAKABLE_CHAR.containsMatchIn(rem)) {
            out += rem
        }
    }

    private fun findBreakBefore(text: String, limit: Int, delimiters: CharArray): Int {
        val hi = minOf(limit, text.length - 1)
        for (idx in hi downTo 1) {
            if (text[idx] in delimiters) {
                return idx + 1
            }
        }
        return -1
    }
}
