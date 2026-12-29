package us.theworkmans.proseplow.core.wikipedia

import java.text.Normalizer

/**
 * Converts MediaWiki's rendered HTML (`action=parse`) into clean, self-contained Markdown for a
 * language model:
 *
 * - `# Title` (preserving italics and bold from `displaytitle`) and `##`..`######` sections;
 * - paragraphs verbatim with `**` / `*` emphasis and link display text;
 * - inline citations (`[1]`, `{{sfn}}`, `{{rp}}`, maintenance tags) dropped while inserting a
 *   separating space where a citation stood directly between sentence punctuation and the next
 *   sentence;
 * - explanatory footnotes (`{{efn}}`, lettered refs, and `Note: ...` numbered refs) preserved as
 *   `[note N]` markers with `[note N]: text` definitions flushed after the block that first uses
 *   them, separated by blank lines;
 * - data tables rendered as GitHub-flavoured Markdown tables with full `rowspan`/`colspan`
 *   occupancy grids, multi-tier composite headers, colspan group dividers, shared headers carried
 *   across groups, diagonal split headers, `{{Tree list}}` cells, empty-column pruning and
 *   rowspan/colspan chart-layout guards;
 * - nested unordered, ordered and definition lists (`* label` / `: detail` adjacency and
 *   colon-indented prose quote runs included);
 * - `<blockquote>` and `{{quote box}}` blocks walking all child elements in document order with
 *   `> -- Source` attributions;
 * - `<math>` LaTeX alt-text converted to readable Unicode and plain math notation;
 * - infoboxes, navboxes, hatnotes, images, galleries and apparatus sections (`References`,
 *   `See also`, `External links`, compound `References and notes`, etc.) excluded, along with
 *   headings whose sections contain only excluded material.
 */
object WikipediaMarkdownRenderer {

    /** Rendered article Markdown and the headings included or excluded during rendering. */
    data class RenderedArticle(
        val markdown: String,
        val sectionsIncluded: List<String>,
        val sectionsExcluded: List<String>,
        val notesCount: Int,
        val warnings: List<String>,
    )

    /** Renders MediaWiki `action=parse` [html] under [titleMarkdown]. */
    fun renderHtml(html: String, titleMarkdown: String): RenderedArticle {
        val doc = HtmlParser.parseFragment(html)
        val warnings = ArrayList<String>()
        val included = ArrayList<String>()
        val excluded = ArrayList<String>()
        val worker = Worker(doc, titleMarkdown, included, excluded, warnings)
        val markdown = worker.run()
        return RenderedArticle(
            markdown = markdown,
            sectionsIncluded = included,
            sectionsExcluded = excluded,
            notesCount = worker.notesCount,
            warnings = warnings,
        )
    }

    /** Converts MediaWiki's HTML `displaytitle` into Markdown emphasis, falling back to [fallback]. */
    fun displayTitleToMarkdown(displayHtml: String?, fallback: String): String {
        if (displayHtml.isNullOrBlank()) return fallback
        val frag = HtmlParser.parseFragment(displayHtml)
        fun walk(node: HtmlNode): String = when (node) {
            is HtmlText -> node.text
            is HtmlElement -> {
                val inner = node.children.joinToString("") { walk(it) }
                when (node.tag) {
                    "i", "em" -> "*$inner*"
                    "b", "strong" -> "**$inner**"
                    else -> inner
                }
            }
        }
        val md = frag.children.joinToString("") { walk(it) }.trim()
        return md.ifEmpty { fallback }
    }

    /** Converts `<math>` LaTeX alt text into plain readable Unicode notation. */
    fun latexToText(alt: String): String {
        var t = alt.trim()
        t = DISPLAYSTYLE_OUTER_RE.replace(t, "$1").trim()
        t = ROW_BREAK_BEFORE_END_RE.replace(t, "")
        t = BEGIN_ENV_RE.replace(t, "")
        t = END_ENV_RE.replace(t, "")
        t = TRAILING_ROW_BREAK_RE.replace(t.trim(), "")
        t = ROW_BREAK_RE.replace(t, "; ")
        t = t.replace("&", "")
        t = CHOOSE_RE.replace(t, """\\binom{$1}{$2}""")

        val out = ArrayList<String>()
        var i = 0
        while (i < t.length) {
            val ch = t[i]
            if (ch == '\\') {
                val m = LATEX_CMD_RE.find(t, i)
                if (m == null || m.range.first != i) {
                    out += ch.toString()
                    i++
                    continue
                }
                val name = m.groups[1]?.value
                i = m.range.last + 1
                if (name == null) {
                    val sym = m.groups[2]?.value.orEmpty()
                    out += LATEX_SPACES[sym] ?: sym
                    continue
                }
                if (name in FRAC_AND_BINOM) {
                    val (rawA, afterA) = latexGroup(t, i)
                    val (rawB, afterB) = latexGroup(t, afterA)
                    i = afterB
                    val a = latexToText(rawA)
                    val b = latexToText(rawB)
                    if (name.endsWith("binom")) {
                        out += if (a.length <= 6 && b.length <= 6) "C($a, $b)" else "($a over $b)"
                    } else {
                        fun wrap(x: String): String = if (SIMPLE_FRAC_TERM_RE.matches(x)) x else "($x)"
                        out += "${wrap(a)}/${wrap(b)}"
                    }
                    continue
                }
                if (name in LATEX_UNWRAP) {
                    if (name.endsWith("style")) continue
                    val (arg, next) = latexGroup(t, i)
                    i = next
                    out += latexToText(arg)
                    continue
                }
                if (name in LATEX_SIZING) continue
                LATEX_SPACES[name]?.let {
                    out += it
                    continue
                }
                GREEK_LATEX[name]?.let {
                    out += it
                    continue
                }
                LATEX_SYMBOLS[name]?.let {
                    out += it
                    continue
                }
                out += "\\$name"
                continue
            }
            if (ch == '_' || ch == '^') {
                val (rawArg, next) = latexGroup(t, i + 1)
                i = next
                val arg = if ('\\' in rawArg || '{' in rawArg) latexToText(rawArg) else rawArg
                while (out.isNotEmpty() && out.last().endsWith(" ")) {
                    val trimmed = out.last().trimEnd(' ')
                    if (trimmed.isEmpty()) out.removeAt(out.lastIndex) else out[out.lastIndex] = trimmed
                }
                out += latexScript(arg, if (ch == '_') SUB_DIGITS else SUP_DIGITS, ch)
                continue
            }
            if (ch == '~') {
                out += " "
                i++
                continue
            }
            out += ch.toString()
            i++
        }
        var joined = out.joinToString("")
        var prev: String? = null
        while (prev != joined) {
            prev = joined
            joined = INNER_BRACE_GROUP_RE.replace(joined, "$1")
        }
        joined = joined.replace('{', '(').replace('}', ')')
        return SPACES_AND_TABS_RE.replace(joined, " ").trim()
    }

    private fun latexGroup(t: String, start: Int): Pair<String, Int> {
        var i = start
        while (i < t.length && t[i] == ' ') i++
        if (i >= t.length) return "" to i
        if (t[i] != '{') {
            if (t[i] == '\\') {
                val m = LATEX_ALPHA_CMD_RE.find(t, i)
                if (m != null && m.range.first == i) {
                    return m.value to (m.range.last + 1)
                }
            }
            return t[i].toString() to (i + 1)
        }
        var depth = 0
        for (j in i until t.length) {
            if (t[j] == '{' && (j == 0 || t[j - 1] != '\\')) {
                depth++
            } else if (t[j] == '}' && t[j - 1] != '\\') {
                depth--
                if (depth == 0) return t.substring(i + 1, j) to (j + 1)
            }
        }
        return t.substring(i + 1) to t.length
    }

    private fun latexScript(arg: String, table: Map<Char, Char>, mark: Char): String {
        val a = arg.trim()
        if (a.isNotEmpty() && SCRIPT_TRANSLATABLE_RE.matches(a)) {
            return buildString(a.length) { for (c in a) append(table[c] ?: c) }
        }
        if (a.length == 1) return "$mark$a"
        return "$mark($a)"
    }

    internal fun normHead(s: String): String {
        val nfkc = Normalizer.normalize(s, Normalizer.Form.NFKC)
        val stripped = nfkc.replace("*", "").replace("_", "")
        return WHITESPACE_RE.replace(stripped, " ").trim().lowercase()
    }

    internal fun isExcludedHeading(text: String): Boolean {
        val k = normHead(text)
        if (k in EXCLUDED_SECTIONS) return true
        val parts = COMPOUND_HEADING_SPLIT_RE.split(k).map { it.trim() }.filter { it.isNotEmpty() }
        return parts.size > 1 && parts.all { it in EXCLUDED_SECTIONS }
    }

    internal fun resolveDroppedCitations(input: String): String {
        var t = input
        if ("[note " in t || CITE in t) {
            t = SENTENCE_NOTE_RUN_RE.replace(t, "$1$2 ")
            t = CLAUSE_NOTE_RUN_RE.replace(t, "$1$2 ")
        }
        if (CITE in t) {
            t = DOUBLED_PERIOD_ACROSS_CITE_RE.replace(t, ".")
            t = t.replace(CITE, "")
        }
        return t
    }

    internal fun cleanText(input: String, br: String = " "): String {
        var t = resolveDroppedCitations(input)
        t = t.replace('\u00A0', ' ')
        t = UNICODE_SPACES_RE.replace(t, " ")
        t = t.replace('\u2011', '-')
        t = t.replace("\uFEFF", "")
        t = t.replace("\u24D8", "")
        t = IPA_RESIDUE_RE.replace(t, "]$1")
        t = SPACES_AND_TABS_RE.replace(t, " ")
        t = t.replace(BR, br)
        if (br == "; ") {
            t = BR_PUNCTUATION_DEDUP_RE.replace(t, "$1 ")
            t = TRAILING_SEMICOLON_RE.replace(t.trimEnd(), "")
        }
        t = SPACE_BEFORE_COMMA_RE.replace(t, "$1")
        val ellipses = ArrayList<String>()
        t = ELLIPSIS_RE.replace(t) { m ->
            val idx = ellipses.size
            ellipses += m.value
            "\u0000E$idx\u0000"
        }
        t = SPACE_BEFORE_PERIOD_RE.replace(t, ".")
        for ((idx, value) in ellipses.withIndex()) {
            t = t.replace("\u0000E$idx\u0000", value)
        }
        t = SPACES_AND_TABS_RE.replace(t, " ")
        return t.trim()
    }

    private class Worker(
        private val doc: HtmlElement,
        private val titleMd: String,
        private val sectionsIncluded: MutableList<String>,
        private val sectionsExcluded: MutableList<String>,
        private val warnings: MutableList<String>,
    ) {
        private var out = ArrayList<String>()
        private val notesById = LinkedHashMap<String, HtmlElement>()
        private var noteNum = LinkedHashMap<String, Int>()
        private var pendingNotes = ArrayList<Pair<Int, String>>()

        val notesCount: Int get() = noteNum.size

        init {
            indexNotes()
        }

        private fun indexNotes() {
            for (ol in doc.findAll(tags = setOf("ol"), className = "references")) {
                for (li in ol.findAll(tags = setOf("li"), recursive = false)) {
                    val id = li.attr("id")
                    if (!id.isNullOrEmpty()) {
                        notesById[id] = li
                    }
                }
            }
        }

        private fun noteText(originalLi: HtmlElement): String {
            val li = originalLi.deepCopy()
            for (span in li.findAll(tags = setOf("span"), className = "mw-cite-backlink")) {
                span.decompose()
            }
            for (sup in li.findAll(tags = setOf("sup"))) {
                val a = sup.find(tag = "a") { it.hasAttr("href") }
                if (a != null && a.attr("href").orEmpty().startsWith("#cite_note-")) {
                    sup.decompose()
                }
            }
            for (cite in li.findAll(tags = setOf("cite"))) {
                cite.decompose()
            }
            for (blk in li.findAll(tags = NOTE_BLOCK_TAGS)) {
                blk.insertAfter(HtmlText(" "))
            }
            var text = cleanText(inline(li))
            if ("http://" in text || "https://" in text) {
                val kept = SENTENCE_SPLIT_RE.split(text).filter { "http://" !in it && "https://" !in it }
                text = kept.joinToString(" ").trim()
            }
            text = LEADING_NOTE_LABEL_RE.replace(text, "")
            return text
        }

        private fun registerNote(hrefId: String): Int? {
            noteNum[hrefId]?.let { return it }
            val li = notesById[hrefId] ?: return null
            val n = noteNum.size + 1
            noteNum[hrefId] = n
            pendingNotes += n to noteText(li)
            return n
        }

        private fun flushNotes() {
            for ((n, text) in pendingNotes) {
                out += "[note $n]: $text"
                out += ""
            }
            pendingNotes.clear()
        }

        private fun inline(node: HtmlNode, inItalic: Boolean = false, inBold: Boolean = false): String {
            if (node is HtmlText) {
                return INLINE_NEWLINE_RE.replace(node.text.replace('\u00A0', ' '), " ")
            }
            if (node !is HtmlElement) return ""
            val name = node.tag
            val cls = node.classes

            if (name in SKIP_INLINE_TAGS) return ""
            val compactStyle = WHITESPACE_RE.replace(node.attr("style").orEmpty(), "").lowercase()
            if ("display:none" in compactStyle) return ""
            if ("mw-editsection" in cls || "mw-cite-backlink" in cls) return ""
            if (cls.any { it in INLINE_MAINTENANCE_CLASSES }) {
                return if (name == "sup") CITE else ""
            }
            if (name == "sup") {
                if ("reference" in cls) {
                    val inner = node.getText().trim()
                    val body = inner.trim('[', ']').trim()
                    val a = node.find(tag = "a")
                    val hrefId = a?.attr("href").orEmpty().trimStart('#')
                    if (body.isNotEmpty() && !PLAIN_CITATION_DIGITS_RE.matches(body)) {
                        val n = registerNote(hrefId)
                        return if (n != null) "[note $n]" else ""
                    }
                    if (hrefId.isNotEmpty()) {
                        val li = notesById[hrefId]
                        if (li != null && NOTE_PREFIXED_REF_RE.containsMatchIn(li.getText(" ", strip = true))) {
                            val n = registerNote(hrefId)
                            return if (n != null) "[note $n]" else ""
                        }
                    }
                    return CITE
                }
                if ("citation" in cls || "plainlinks" in cls) return CITE
                val inner = node.getText().trim()
                if (RP_POINTER_RE.matches(inner)) return CITE
                if (DIGITS_ONLY_RE.matches(inner)) {
                    val prevText = when (val prev = node.previousSibling()) {
                        is HtmlText -> prev.text
                        is HtmlElement -> prev.getText()
                        null -> ""
                    }
                    val lastNonSpace = prevText.trimEnd().lastOrNull()
                    if (lastNonSpace != null && lastNonSpace.isDigit()) {
                        return "^" + childrenInline(node, inItalic, inBold)
                    }
                    if (lastNonSpace != null && lastNonSpace.isLetter()) {
                        return buildString(inner.length) {
                            for (c in inner) append(SUPERSCRIPT_DIGITS[c] ?: c)
                        }
                    }
                }
                return childrenInline(node, inItalic, inBold)
            }
            if (name == "br") return BR
            if (name == "div" && "paragraphbreak" in cls) return BR
            if (name == "b" || name == "strong") {
                val inner = childrenInline(node, inItalic, inBold = true).trim()
                if (inner.replace(CITE, "").isBlank()) return ""
                if (inBold) return inner
                return wrapEmphasisPreservingEdgeCites(inner, "**")
            }
            if (name in ITALIC_TAGS) {
                val inner = childrenInline(node, inItalic = true, inBold = inBold).trim()
                if (inner.replace(CITE, "").isBlank()) return ""
                if (inItalic) return inner
                return wrapEmphasisPreservingEdgeCites(inner, "*")
            }
            if (name == "a" && node.attr("href").orEmpty().startsWith("#ref_") && node.getText().trim().startsWith("^")) {
                return CITE
            }
            if (name == "a") {
                if ("external" in cls && AUTONUMBERED_EXT_LINK_RE.matches(node.getText().trim())) {
                    return CITE
                }
                return childrenInline(node, inItalic, inBold)
            }
            if (name == "span" && "mwe-math-element" in cls) {
                val img = node.find(tag = "img")
                val rawAlt = img?.attr("alt")?.trim()?.takeIf { it.isNotEmpty() } ?: node.getText(" ", strip = true)
                val rendered = latexToText(rawAlt)
                warnings += "math element rendered as plain text: ${rendered.take(60)}"
                return rendered
            }
            if (name == "span" && node.attr("title").orEmpty().startsWith("ctx_ver")) {
                return ""
            }
            if (name == "span" && cls.any { it in CS1_ERROR_CLASSES }) {
                return ""
            }
            return childrenInline(node, inItalic, inBold)
        }

        private fun wrapEmphasisPreservingEdgeCites(inner: String, marker: String): String {
            var leadCites = 0
            while (leadCites < inner.length && inner[leadCites] == CITE_CHAR) leadCites++
            var trailCites = 0
            while (trailCites < inner.length - leadCites && inner[inner.length - 1 - trailCites] == CITE_CHAR) trailCites++
            val core = inner.substring(leadCites, inner.length - trailCites).trim()
            return CITE.repeat(leadCites) + marker + core + marker + CITE.repeat(trailCites)
        }

        private fun childrenInline(node: HtmlElement, inItalic: Boolean = false, inBold: Boolean = false): String {
            val merged = ArrayList<String>(node.children.size)
            for (child in node.children) {
                val part = inline(child, inItalic, inBold)
                val prev = merged.lastOrNull()
                if (
                    prev != null &&
                    part.startsWith("*") && !part.startsWith("**") &&
                    prev.endsWith("*") && !prev.endsWith("**") &&
                    prev.length > 1 && part.length > 1
                ) {
                    merged[merged.lastIndex] = prev.dropLast(1) + part.drop(1)
                } else {
                    merged += part
                }
            }
            return merged.joinToString("")
        }

        private fun captured(block: () -> Unit): List<String> {
            val saved = out
            val temp = ArrayList<String>()
            out = temp
            return try {
                block()
                temp
            } finally {
                out = saved
            }
        }

        private fun paragraph(p: HtmlElement) {
            val text = cleanText(childrenInline(p), br = "\n")
            if (text.isNotEmpty()) {
                for (rawLine in text.split('\n')) {
                    var line = rawLine.trim()
                    if (line.isNotEmpty()) {
                        if (LITERAL_MD_MARKER_RE.containsMatchIn(line)) {
                            line = "\\$line"
                        }
                        out += line
                    }
                }
                out += ""
                flushNotes()
            } else {
                pendingNotes.clear()
            }
        }

        private fun listBlock(node: HtmlElement, level: Int = 0): List<String> {
            val lines = ArrayList<String>()
            val ordered = node.tag == "ol"
            var idx = 0
            for (li in node.findAll(tags = setOf("li"), recursive = false)) {
                idx++
                val textParts = ArrayList<String>()
                val trailing = ArrayList<String>()
                var seenBlock = false
                val postParts = ArrayList<String>()
                for (c in li.children) {
                    if (c is HtmlElement && (c.tag == "ul" || c.tag == "ol")) {
                        trailing += listBlock(c, level + 1)
                        seenBlock = true
                    } else if (c is HtmlElement && c.tag == "div") {
                        val innerLists = c.findAll(tags = setOf("ul", "ol"), recursive = false)
                        if (innerLists.isNotEmpty()) {
                            for (sub in innerLists) trailing += listBlock(sub, level + 1)
                            seenBlock = true
                        } else {
                            (if (seenBlock) postParts else textParts) += inline(c)
                        }
                    } else if (c is HtmlElement && c.tag == "p") {
                        val ptxt = cleanText(inline(c), br = " ")
                        if (ptxt.isEmpty()) continue
                        if (seenBlock) {
                            trailing += "${"  ".repeat(level + 1)}$ptxt"
                        } else {
                            textParts += (if (textParts.isNotEmpty()) " " else "") + ptxt
                        }
                    } else if (c is HtmlElement && c.tag == "table") {
                        trailing += captured { table(c) }
                        seenBlock = true
                    } else {
                        (if (seenBlock) postParts else textParts) += inline(c)
                    }
                }
                val text = cleanText(textParts.joinToString(""), br = "; ")
                val marker = if (ordered) "$idx." else "-"
                val indent = "  ".repeat(level)
                if (text.isNotEmpty()) {
                    lines += "$indent$marker $text"
                } else if (trailing.isNotEmpty()) {
                    lines += "$indent$marker"
                }
                lines += trailing
                val postText = cleanText(postParts.joinToString(""), br = " ")
                if (postText.isNotEmpty()) {
                    lines += "${"  ".repeat(level + 1)}$postText"
                }
            }
            return lines
        }

        private fun definitionList(dl: HtmlElement, level: Int = 0) {
            val hasDt = dl.findAll(tags = setOf("dt"), recursive = false).isNotEmpty()
            for (child in dl.findAll(tags = setOf("dt", "dd"), recursive = false)) {
                val blocks = child.children.filterIsInstance<HtmlElement>().filter { it.tag in DL_DISPATCH_BLOCKS }
                if (blocks.isNotEmpty()) {
                    val blockSet = blocks.toSet()
                    val buf = ArrayList<String>()
                    fun flushLabel() {
                        val text = cleanText(buf.joinToString(""))
                        buf.clear()
                        if (text.isNotEmpty()) {
                            if (hasDt) {
                                out += "**$text**"
                                out += ""
                            } else {
                                out += "${"  ".repeat(level)}- $text"
                            }
                        }
                    }
                    for (c in child.children) {
                        if (c is HtmlElement && c in blockSet) {
                            flushLabel()
                            if (c.tag == "dl" && !hasDt) {
                                definitionList(c, level = level + 1)
                            } else if ((c.tag == "ul" || c.tag == "ol") && !hasDt) {
                                out += listBlock(c, level = level + 1)
                            } else {
                                dispatchBlock(c)
                            }
                        } else {
                            buf += inline(c)
                        }
                    }
                    flushLabel()
                    continue
                }
                val text = cleanText(inline(child), br = "\n")
                if (text.isEmpty()) continue
                if (hasDt) {
                    if (child.tag == "dt") {
                        out += "**$text**"
                    } else {
                        for (line in text.split('\n')) {
                            out += "  ${line.trim()}"
                        }
                    }
                } else {
                    val indent = "  ".repeat(level)
                    for (line in text.split('\n')) {
                        out += "$indent- ${line.trim()}"
                    }
                }
            }
            if (level == 0) {
                out += ""
                flushNotes()
            }
        }

        private fun blockquote(bq: HtmlElement, attribution: String? = null) {
            val qlines = ArrayList<String>()
            val buf = ArrayList<String>()

            fun flushBuf() {
                val raw = buf.joinToString("")
                buf.clear()
                for (rawLine in raw.replace(BR, "\n").split('\n')) {
                    val line = cleanText(rawLine)
                    if (line.isNotEmpty()) {
                        if (qlines.isNotEmpty()) qlines += ">"
                        qlines += "> $line"
                    }
                }
            }

            for (c in bq.children) {
                if (c is HtmlElement && c.tag == "p") {
                    flushBuf()
                    buf += childrenInline(c)
                    flushBuf()
                } else if (c is HtmlElement && (c.tag == "ul" || c.tag == "ol")) {
                    flushBuf()
                    for (ln in listBlock(c)) qlines += "> $ln"
                } else if (c is HtmlElement && c.tag == "dl") {
                    flushBuf()
                    for (ln in captured { definitionList(c) }) {
                        if (ln.isEmpty()) continue
                        val m = DL_ATTRIBUTION_RE.matchEntire(ln)
                        if (m != null) {
                            if (qlines.isNotEmpty() && qlines.last() != ">") qlines += ">"
                            qlines += "> \u2014 ${m.groupValues[1]}"
                            continue
                        }
                        qlines += "> ${ln.trimStart('>', ' ')}"
                    }
                } else if (c is HtmlElement && c.tag == "div") {
                    flushBuf()
                    val divLines = captured { processDiv(c) }.filter { it.isNotEmpty() }
                    if (divLines.isNotEmpty()) {
                        if (qlines.isNotEmpty() && qlines.last() != ">") qlines += ">"
                        for (ln in divLines) qlines += "> $ln"
                    }
                } else if (c is HtmlElement && c.tag == "table") {
                    flushBuf()
                    for (ln in captured { table(c) }) {
                        if (ln.isNotEmpty()) qlines += "> $ln"
                    }
                } else {
                    buf += inline(c)
                }
            }
            flushBuf()

            out += qlines
            if (!attribution.isNullOrEmpty()) {
                if (qlines.isNotEmpty()) out += ">"
                val cleanedAttr = attribution.trimStart('\u2014', '\u2013', '-', ' ').trim().trimEnd(',').trim()
                out += "> \u2014 $cleanedAttr"
            }
            out += ""
            flushNotes()
        }

        private fun quotebox(div: HtmlElement) {
            val titleDiv = div.find(tag = "div", className = "quotebox-title")
            if (titleDiv != null) {
                val t = cleanText(childrenInline(titleDiv), br = " ").replace("**", "")
                if (t.isNotEmpty()) {
                    out += "**$t**"
                    out += ""
                }
            }
            val bq = div.find(tag = "blockquote") ?: div
            val cite = div.find(tag = "cite")
            val attribution = cite?.let { cleanText(inline(it)) }?.takeIf { it.isNotEmpty() }
            blockquote(bq, attribution)
        }

        private fun dlIsBareSimple(node: HtmlNode): Boolean {
            if (node !is HtmlElement || node.tag != "dl") return false
            if (node.findAll(tags = setOf("dt"), recursive = false).isNotEmpty()) return false
            for (c in node.children) {
                if (c is HtmlElement && c.tag != "dd") return false
            }
            for (dd in node.findAll(tags = setOf("dd"), recursive = false)) {
                if (dd.findAll(tags = DL_DISPATCH_BLOCKS).isNotEmpty()) return false
            }
            return true
        }

        private fun quoteRunScore(dl: HtmlElement): Int {
            val text = dl.getText(" ", strip = true)
            return if (text.isEmpty()) 0 else text.split(WHITESPACE_RE).count { it.isNotEmpty() }
        }

        private fun quoteRun(children: List<HtmlElement>, start: Int): List<HtmlElement> {
            val nodes = ArrayList<HtmlElement>()
            var j = start
            while (j < children.size) {
                val c = children[j]
                if (c.hasAttr("data-consumed")) break
                if (dlIsBareSimple(c) || c.tag == "ul" || c.tag == "ol") {
                    nodes += c
                    j++
                } else {
                    break
                }
            }
            return nodes
        }

        private fun renderQuoteRun(nodes: List<HtmlElement>) {
            val qlines = ArrayList<String>()
            for (node in nodes) {
                if (node.tag == "dl") {
                    val lines = node.findAll(tags = setOf("dd"), recursive = false)
                        .map { cleanText(inline(it), br = " ") }
                        .filter { it.isNotEmpty() }
                    if (lines.isEmpty()) continue
                    if (qlines.isNotEmpty()) qlines += ">"
                    for (ln in lines) qlines += "> $ln"
                } else {
                    val sub = listBlock(node)
                    if (sub.isEmpty()) continue
                    if (qlines.isNotEmpty()) qlines += ">"
                    for (ln in sub) qlines += "> $ln"
                }
            }
            out += qlines
            out += ""
            flushNotes()
        }

        private fun treelistItems(ul: HtmlElement, depth: Int = 0): List<String> {
            val items = ArrayList<String>()
            for (li in ul.findAll(tags = setOf("li"), recursive = false)) {
                val sublists = li.findAll(tags = setOf("ul", "ol"), recursive = false)
                val buf = ArrayList<String>()
                for (c in li.children) {
                    if (c is HtmlElement && (c.tag == "ul" || c.tag == "ol")) continue
                    buf += inline(c)
                }
                val label = cleanText(buf.joinToString(""), br = " ")
                if (label.isNotEmpty()) {
                    val prefix = if (depth > 0) ">".repeat(depth) + " " else ""
                    items += prefix + label
                }
                for (sub in sublists) {
                    items += treelistItems(sub, depth + 1)
                }
            }
            return items
        }

        private fun cellText(cell: HtmlElement): String {
            if ("linear-gradient" in cell.attr("style").orEmpty()) {
                val halves = cell.findAll(tags = setOf("div"), recursive = false)
                if (halves.size == 2) {
                    val colL = cleanText(inline(halves[0]), br = " ")
                    val rowL = cleanText(inline(halves[1]), br = " ")
                    if (colL.isNotEmpty() && rowL.isNotEmpty()) {
                        return "$rowL / $colL".replace("|", "\\|")
                    }
                }
            }
            val treediv = cell.find(tag = "div", className = "treelist")
            if (treediv != null) {
                val items = ArrayList<String>()
                for (c in treediv.children) {
                    if (c is HtmlElement && (c.tag == "ul" || c.tag == "ol")) {
                        items += treelistItems(c)
                    }
                }
                if (items.isNotEmpty()) {
                    return cleanText(items.joinToString("; "), br = " ").replace("|", "\\|")
                }
            }
            val blocks = cell.findAll(tags = setOf("ul", "ol", "dl"), recursive = false)
            if (blocks.isEmpty()) {
                val brMode = if (brJoinIsMultiEntity(cell)) "; " else " "
                return cleanText(inline(cell), br = brMode).replace("|", "\\|")
            }
            val parts = ArrayList<String>()
            val buf = ArrayList<String>()
            for (c in cell.children) {
                if (c is HtmlElement && (c.tag == "ul" || c.tag == "ol")) {
                    val prefix = cleanText(buf.joinToString(""), br = " ")
                    buf.clear()
                    if (prefix.isNotEmpty()) parts += prefix
                    val items = c.findAll(tags = setOf("li"), recursive = false)
                        .map { cleanText(inline(it), br = " ") }
                        .filter { it.isNotEmpty() }
                    if (items.isNotEmpty()) parts += items.joinToString("; ")
                } else if (c is HtmlElement && c.tag == "dl") {
                    val prefix = cleanText(buf.joinToString(""), br = " ")
                    buf.clear()
                    if (prefix.isNotEmpty()) parts += prefix
                    val pairs = ArrayList<String>()
                    var lastWasDt = false
                    for (child in c.findAll(tags = setOf("dt", "dd"), recursive = false)) {
                        val text = cleanText(inline(child), br = " ")
                        if (text.isEmpty()) continue
                        if (child.tag == "dt") {
                            pairs += "**$text**"
                            lastWasDt = true
                        } else if (lastWasDt) {
                            pairs[pairs.lastIndex] = "${pairs.last()}: $text"
                            lastWasDt = false
                        } else {
                            pairs += text
                        }
                    }
                    if (pairs.isNotEmpty()) parts += pairs.joinToString("; ")
                } else {
                    buf += inline(c)
                }
            }
            val tail = cleanText(buf.joinToString(""), br = " ")
            if (tail.isNotEmpty()) parts += tail
            return cleanText(parts.filter { it.isNotEmpty() }.joinToString(" "), br = " ").replace("|", "\\|")
        }

        private fun brJoinIsMultiEntity(cell: HtmlElement): Boolean {
            val segments = ArrayList<MutableList<HtmlNode>>()
            segments.add(ArrayList())
            for (child in cell.children) {
                if (child is HtmlElement && child.tag == "br") {
                    segments.add(ArrayList())
                } else {
                    segments.last().add(child)
                }
            }
            if (segments.size < 2) return false
            for (seg in segments) {
                var links = 0
                for (node in seg) {
                    when (node) {
                        is HtmlText -> if (node.text.replace("\u00A0", "").isNotBlank()) return false
                        is HtmlElement -> {
                            if ("flagicon" in node.classes) continue
                            if (node.tag == "a") links++ else return false
                        }
                    }
                }
                if (links != 1) return false
            }
            return true
        }

        private class GridData(
            val grid: Map<Pair<Int, Int>, String>,
            val headers: Map<Int, Boolean>,
            val fullHeader: Map<Int, Boolean>,
            val nrows: Int,
        )

        private fun gridRows(trs: List<HtmlElement>): GridData {
            val grid = HashMap<Pair<Int, Int>, String>()
            val headers = HashMap<Int, Boolean>()
            val fullHeader = HashMap<Int, Boolean>()
            var r = 0
            for (tr in trs) {
                val cells = tr.findAll(tags = setOf("th", "td"), recursive = false)
                var c = 0
                var anyTh = false
                var anyTdText = false
                var allTh = cells.isNotEmpty()
                for (cell in cells) {
                    while ((r to c) in grid) c++
                    val isTh = cell.tag == "th"
                    anyTh = anyTh || isTh
                    allTh = allTh && isTh
                    val text = cellText(cell)
                    anyTdText = anyTdText || (!isTh && text.isNotBlank())
                    val rs = cell.attr("rowspan")?.trim()?.toIntOrNull()?.coerceAtLeast(1) ?: 1
                    val cs = cell.attr("colspan")?.trim()?.toIntOrNull()?.coerceAtLeast(1) ?: 1
                    for (dr in 0 until rs) {
                        for (dc in 0 until cs) {
                            grid[(r + dr) to (c + dc)] = text
                        }
                    }
                    c += cs
                }
                headers[r] = anyTh && !anyTdText
                fullHeader[r] = allTh
                r++
            }
            return GridData(grid, headers, fullHeader, r)
        }

        private fun renderGroupTable(initialTrs: List<HtmlElement>, initialForcedHeader: List<String>? = null): List<String> {
            val initial = gridRows(initialTrs)
            if (initial.grid.isEmpty()) return emptyList()

            var grid = initial.grid
            var headers = initial.headers
            var fullHeader = initial.fullHeader
            var nrows = initial.nrows
            var trs = initialTrs
            var forcedHeaderCells = initialForcedHeader

            var headerRun = 0
            for (i in 0 until nrows) {
                if (fullHeader[i] == true) headerRun++ else break
            }
            val capLines = ArrayList<String>()
            if (headerRun >= 2) {
                val ncolsPre = grid.keys.maxOf { it.second } + 1
                val compositeHeader = (0 until ncolsPre).map { cc -> grid[(headerRun - 1) to cc].orEmpty() }
                for (i in 0 until headerRun - 1) {
                    val hasRowspanGe2 = trs[i].findAll(tags = setOf("th", "td"), recursive = false).any { cell ->
                        (cell.attr("rowspan")?.trim()?.toIntOrNull() ?: 1) >= 2
                    }
                    if (hasRowspanGe2) continue
                    val vals = ArrayList<String>()
                    var prev: String? = null
                    for (cc in 0 until ncolsPre) {
                        val v = grid[i to cc].orEmpty()
                        if (v.isNotEmpty() && v != prev) vals += v
                        if (v.isNotEmpty()) prev = v
                    }
                    if (vals.isNotEmpty()) capLines += "**${vals.joinToString("; ")}**"
                }
                if (forcedHeaderCells == null && compositeHeader.any { it.isNotEmpty() }) {
                    forcedHeaderCells = compositeHeader
                }
                val newGrid = HashMap<Pair<Int, Int>, String>()
                for ((pos, v) in grid) {
                    if (pos.first >= headerRun) newGrid[(pos.first - headerRun) to pos.second] = v
                }
                grid = newGrid
                headers = headers.filterKeys { it >= headerRun }.mapKeys { it.key - headerRun }
                fullHeader = fullHeader.filterKeys { it >= headerRun }.mapKeys { it.key - headerRun }
                nrows -= headerRun
                trs = trs.drop(headerRun)
                if (grid.isEmpty()) {
                    return if (!forcedHeaderCells.isNullOrEmpty()) {
                        capLines + listOf(
                            "| " + forcedHeaderCells.joinToString(" | ") + " |",
                            "|" + List(forcedHeaderCells.size) { "---" }.joinToString("|") + "|",
                            "",
                        )
                    } else {
                        capLines
                    }
                }
            }

            val srcCells = trs.sumOf { it.findAll(tags = setOf("th", "td"), recursive = false).size }
            if (srcCells >= 8 && grid.size.toDouble() / srcCells > 4.0) {
                warnings += "tree/chart-style table skipped (grid ${grid.size} cells from $srcCells source cells)"
                return emptyList()
            }

            val ncols = grid.keys.maxOf { it.second } + 1
            var rows = (0 until nrows).map { rr -> (0 until ncols).map { cc -> grid[rr to cc].orEmpty() } }

            if (rows.size >= 2) {
                val mergedRows = ArrayList<List<String>>()
                val mergedHeaders = HashMap<Int, Boolean>()
                val mergedFull = HashMap<Int, Boolean>()
                var i = 0
                while (i < rows.size) {
                    val row = rows[i]
                    if (
                        i + 1 < rows.size &&
                        row[0].isNotEmpty() && row.drop(1).all { it.isEmpty() } &&
                        rows[i + 1][0] == row[0] && rows[i + 1].drop(1).any { it.isNotEmpty() }
                    ) {
                        val idx = mergedRows.size
                        mergedRows += rows[i + 1]
                        mergedHeaders[idx] = (headers[i] == true) || (headers[i + 1] == true)
                        mergedFull[idx] = false
                        i += 2
                    } else {
                        val idx = mergedRows.size
                        mergedRows += row
                        mergedHeaders[idx] = headers[i] == true
                        mergedFull[idx] = fullHeader[i] == true
                        i += 1
                    }
                }
                rows = mergedRows
                nrows = rows.size
                headers = mergedHeaders
                fullHeader = mergedFull
            }

            val nonFullHeaderRows = (0 until nrows).filter { fullHeader[it] != true }.map { rows[it] }
            val dataRows = nonFullHeaderRows.ifEmpty { rows }
            val keepCols = (0 until ncols).filter { cc -> dataRows.any { it[cc].isNotEmpty() } }
            rows = rows.map { row -> keepCols.map { cc -> row[cc] } }.filter { row -> row.any { it.isNotEmpty() } }

            val keptRows = ArrayList<List<String>>()
            var droppedDegenerate = 0
            for (row in rows) {
                val longVals = row.filter { it.length >= 12 }
                if (longVals.size >= 6 && longVals.toSet().size * 4 <= longVals.size) {
                    droppedDegenerate++
                    continue
                }
                keptRows += row
            }
            if (droppedDegenerate > 0) {
                warnings += "dropped $droppedDegenerate degenerate chart-expansion row(s)"
            }
            rows = keptRows
            if (rows.isEmpty() || keepCols.isEmpty()) return emptyList()

            val mutableRows = rows.toMutableList()
            if (forcedHeaderCells == null && (0 until nrows).none { headers[it] == true }) {
                val firstTr = trs.firstOrNull()
                val styled = firstTr != null && (
                    "background" in firstTr.attr("style").orEmpty().lowercase() ||
                        firstTr.findAll(tags = setOf("td", "th"), recursive = false)
                            .any { "background" in it.attr("style").orEmpty().lowercase() }
                    )
                if (!styled) {
                    mutableRows.add(0, List(keepCols.size) { "" })
                }
            }

            if (forcedHeaderCells != null && headerRun >= 2 && forcedHeaderCells.size != ncols) {
                forcedHeaderCells = if (forcedHeaderCells.size > ncols) {
                    forcedHeaderCells.take(ncols)
                } else {
                    forcedHeaderCells + List(ncols - forcedHeaderCells.size) { "" }
                }
            }

            val separator = "|" + List(keepCols.size) { "---" }.joinToString("|") + "|"
            val lines = ArrayList<String>()
            lines += capLines
            val fhc = forcedHeaderCells
            if (fhc != null && fhc.size == ncols) {
                val headerRow = keepCols.map { cc -> fhc[cc] }
                lines += "| " + headerRow.joinToString(" | ") + " |"
                lines += separator
                for (row in mutableRows) lines += "| " + row.joinToString(" | ") + " |"
                lines += ""
                return lines
            }
            lines += "| " + mutableRows[0].joinToString(" | ") + " |"
            lines += separator
            for (row in mutableRows.drop(1)) lines += "| " + row.joinToString(" | ") + " |"
            lines += ""
            return lines
        }

        private fun preBlock(node: HtmlElement) {
            val text = node.getText().replace('\u00A0', ' ').trimEnd('\n')
            if (text.isBlank()) return
            out += "```"
            for (line in text.split('\n')) out += line.trimEnd()
            out += "```"
            out += ""
            flushNotes()
        }

        private fun table(tbl: HtmlElement) {
            val inner = tbl.findAll(tags = setOf("table"))
            if (inner.isNotEmpty()) {
                warnings += "layout table wrapping nested tables: rendered inner tables sequentially"
                for (t in inner) {
                    if (t.findAll(tags = setOf("table")).isEmpty()) table(t)
                }
                return
            }

            val clsLower = tbl.classes.map { it.lowercase() }
            if (clsLower.any { it in MULTICOL_TABLE_CLASSES }) {
                for (cell in tbl.findAll(tags = setOf("td"))) {
                    for (c in cell.children) {
                        if (c is HtmlElement) dispatchBlock(c)
                    }
                }
                return
            }

            val topTrs = tbl.findAll(tags = setOf("tr"), recursive = false).ifEmpty { tbl.findAll(tags = setOf("tr")) }
            val dataTrs = topTrs.filter { it.findAll(tags = setOf("td", "th"), recursive = false).isNotEmpty() }
            if (dataTrs.size == 1) {
                val layoutCells = dataTrs[0].findAll(tags = setOf("td", "th"), recursive = false)
                if (layoutCells.isNotEmpty() && layoutCells.all { it.findAll(tags = setOf("ul", "ol")).isNotEmpty() }) {
                    for (cell in layoutCells) {
                        for (c in cell.children) {
                            if (c is HtmlElement) dispatchBlock(c)
                        }
                    }
                    return
                }
            }

            val caption = tbl.find(tag = "caption")
            if (caption != null) {
                val cap = cleanText(childrenInline(caption), br = " ").replace("**", "")
                if (cap.isNotEmpty()) {
                    out += "**$cap**"
                    out += ""
                }
            }

            val trs = tbl.findAll(tags = setOf("tr")).filter { tr ->
                "display:none" !in WHITESPACE_RE.replace(tr.attr("style").orEmpty(), "").lowercase()
            }

            fun dividerText(tr: HtmlElement, lenient: Boolean = false): String? {
                val cells = tr.findAll(tags = setOf("th", "td"), recursive = false)
                if (cells.size == 2) {
                    if (cells[0].getText(strip = true).isEmpty()) {
                        val cs2 = cells[1].attr("colspan")?.trim()?.toIntOrNull() ?: 1
                        if (cs2 >= 2) {
                            return cleanText(inline(cells[1]), br = " ").replace("**", "")
                        }
                    }
                    return null
                }
                if (cells.size != 1) return null
                val rs = cells[0].attr("rowspan")?.trim()?.toIntOrNull() ?: 1
                if (rs >= 2) return null
                val cs = cells[0].attr("colspan")?.trim()?.toIntOrNull() ?: 1
                if (cs < 2 && !(lenient && cells[0].tag == "th")) return null
                return cleanText(inline(cells[0]), br = " ").replace("**", "")
            }

            var titleLine: String? = null
            var start = 0
            if (trs.isNotEmpty()) {
                val d0 = dividerText(trs[0])
                if (d0 != null) {
                    titleLine = d0
                    start = 1
                }
            }

            var groups = ArrayList<Pair<String?, List<HtmlElement>>>()
            val trailing = ArrayList<String>()
            var curLabel: String? = null
            var curTrs = ArrayList<HtmlElement>()
            val remainder = trs.subList(start, trs.size)
            val lenient = remainder.any { dividerText(it) != null }
            for (tr in remainder) {
                val dtext = dividerText(tr, lenient = lenient)
                if (dtext != null) {
                    if (curTrs.isNotEmpty()) {
                        groups += curLabel to curTrs
                    } else if (!curLabel.isNullOrEmpty()) {
                        trailing += curLabel
                    }
                    curLabel = dtext
                    curTrs = ArrayList()
                } else {
                    curTrs += tr
                }
            }
            if (curTrs.isNotEmpty()) {
                groups += curLabel to curTrs
            } else if (!curLabel.isNullOrEmpty()) {
                trailing += curLabel
            }

            var sharedHeaderCells: List<String>? = null
            if (groups.size >= 2 && groups[0].first == null) {
                val g0 = gridRows(groups[0].second)
                if (g0.grid.isNotEmpty() && g0.nrows == 1 && g0.fullHeader[0] == true) {
                    val g0Ncols = g0.grid.keys.maxOf { it.second } + 1
                    if (g0Ncols >= 2 && groups.drop(1).all { !it.first.isNullOrEmpty() }) {
                        val match = groups.drop(1).all { (_, gtrs) ->
                            val gg = gridRows(gtrs)
                            gg.grid.isEmpty() || (gg.grid.keys.maxOf { it.second } + 1 == g0Ncols)
                        }
                        if (match) {
                            sharedHeaderCells = (0 until g0Ncols).map { cc -> g0.grid[0 to cc].orEmpty() }
                            groups = ArrayList(groups.drop(1))
                        }
                    }
                }
            }

            if (!titleLine.isNullOrEmpty()) {
                out += "**$titleLine**"
                out += ""
            }
            for ((label, groupTrs) in groups) {
                if (!label.isNullOrEmpty()) {
                    out += "**$label**"
                    out += ""
                }
                out += renderGroupTable(groupTrs, initialForcedHeader = sharedHeaderCells)
            }
            for (t in trailing) {
                out += t
                out += ""
            }
            flushNotes()
        }

        private fun processDiv(div: HtmlElement) {
            val cls = div.classes
            if (cls.any { it in SKIP_DIV_CLASSES }) return
            if ("quotebox" in cls) {
                quotebox(div)
                return
            }
            if ("templatequotecite" in cls) return
            if ("poem" in cls) {
                for (p in div.findAll(tags = setOf("p"))) paragraph(p)
                return
            }
            if (div.find(tag = "ol", className = "references") != null) return
            val blockChildren = div.children.filterIsInstance<HtmlElement>().filter { it.tag in BLOCK_TAGS }
            if (blockChildren.isNotEmpty()) {
                for (c in div.children) {
                    if (c is HtmlElement) dispatchBlock(c)
                }
                return
            }
            val text = cleanText(childrenInline(div), br = "\n")
            if (text.isNotEmpty()) {
                for (line in text.split('\n')) {
                    val trimmed = line.trim()
                    if (trimmed.isNotEmpty()) out += trimmed
                }
                out += ""
                flushNotes()
            }
        }

        private fun dispatchBlock(node: HtmlElement, siblings: List<HtmlElement>? = null, index: Int? = null) {
            val cls = node.classes
            val name = node.tag
            if (name in SKIP_DISPATCH_TAGS) return
            val heading = headingOf(node)
            if (heading != null) {
                val (level, htext) = heading
                if (isExcludedHeading(htext)) {
                    sectionsExcluded += htext
                } else {
                    out += ""
                    out += "#".repeat(level) + " " + htext
                    out += ""
                    sectionsIncluded += htext
                    pendingNotes.clear()
                }
                return
            }
            when (name) {
                "p" -> {
                    if ("mw-empty-elt" in cls) return
                    paragraph(node)
                }
                "ul", "ol" -> {
                    if ("gallery" in cls || cls.any { "gallery" in it }) return
                    val lines = listBlock(node)
                    if (lines.isNotEmpty()) {
                        out += lines
                        out += ""
                        flushNotes()
                    }
                }
                "dl" -> {
                    val hasDt = node.findAll(tags = setOf("dt"), recursive = false).isNotEmpty()
                    val prev = if (siblings != null && index != null && index > 0) siblings[index - 1] else null
                    if (!hasDt && prev != null && (prev.tag == "ul" || prev.tag == "ol")) {
                        if (out.isNotEmpty() && out.last().isEmpty()) out.removeAt(out.lastIndex)
                        definitionList(node, level = 1)
                        out += ""
                        flushNotes()
                    } else {
                        definitionList(node)
                    }
                }
                "blockquote" -> {
                    var attribution: String? = null
                    val nxt = if (siblings != null && index != null && index + 1 < siblings.size) siblings[index + 1] else null
                    if (nxt != null && nxt.tag == "div" && "templatequotecite" in nxt.classes) {
                        attribution = cleanText(inline(nxt))
                    } else if (nxt != null && nxt.tag == "p") {
                        val noteNumBefore = LinkedHashMap(noteNum)
                        val pendingBefore = ArrayList(pendingNotes)
                        val warningsBefore = warnings.size
                        val nxtText = cleanText(inline(nxt))
                        if (nxtText.startsWith("\u2014") || nxtText.startsWith("\u2013-") || nxtText.startsWith("- ")) {
                            attribution = nxtText
                            nxt.setAttr("data-consumed", "1")
                        } else {
                            noteNum = noteNumBefore
                            pendingNotes = pendingBefore
                            while (warnings.size > warningsBefore) warnings.removeAt(warnings.lastIndex)
                        }
                    }
                    blockquote(node, attribution)
                }
                "table" -> {
                    if (cls.any { it in SKIP_TABLE_CLASSES }) return
                    table(node)
                }
                "div" -> processDiv(node)
                "pre" -> preBlock(node)
                "h2", "h3", "h4", "h5", "h6" -> Unit
            }
        }

        private fun headingOf(node: HtmlElement): Pair<Int, String>? {
            val found = if (node.tag == "div" && "mw-heading" in node.classes) {
                node.find { HEADING_TAG_RE.matches(it.tag) }
            } else if (HEADING_TAG_RE.matches(node.tag)) {
                node
            } else {
                null
            }
            val h = found ?: return null
            val copy = h.deepCopy()
            for (span in copy.findAll(tags = setOf("span"), className = "mw-editsection")) {
                span.decompose()
            }
            val level = copy.tag[1].digitToInt()
            return level to cleanText(inline(copy))
        }

        private fun dropEmptyHeadings() {
            val lines: MutableList<String?> = out.toMutableList()
            val dropped = ArrayList<String>()
            var nextLevel = 0
            var nextIsContent = false
            for (i in lines.lastIndex downTo 0) {
                val line = lines[i] ?: continue
                if (line.isBlank()) continue
                val m = MD_SUBHEADING_RE.matchEntire(line)
                if (m != null) {
                    val lvl = m.groupValues[1].length
                    if (!nextIsContent && (nextLevel == 0 || nextLevel <= lvl)) {
                        dropped += m.groupValues[2]
                        lines[i] = null
                        continue
                    }
                    nextLevel = lvl
                    nextIsContent = false
                } else if (line.startsWith("# ")) {
                    nextLevel = 1
                    nextIsContent = false
                } else {
                    nextLevel = 0
                    nextIsContent = true
                }
            }
            if (dropped.isEmpty()) return
            out = ArrayList(lines.filterNotNull())
            for (htext in dropped.asReversed()) {
                sectionsIncluded.remove(htext)
                sectionsExcluded += htext
            }
        }

        fun run(): String {
            val root = doc.find(tag = "div", className = "mw-parser-output") ?: doc
            val children = root.children.filterIsInstance<HtmlElement>()
            out += "# $titleMd"
            out += ""

            var skipping = false
            for ((i, node) in children.withIndex()) {
                if (node.hasAttr("data-consumed")) continue
                val heading = headingOf(node)
                if (heading != null) {
                    val (level, htext) = heading
                    if (level == 2) {
                        skipping = isExcludedHeading(htext)
                        if (skipping) {
                            sectionsExcluded += htext
                            continue
                        }
                    }
                    if (skipping) {
                        sectionsExcluded += htext
                        continue
                    }
                    out += ""
                    out += "#".repeat(level) + " " + htext
                    out += ""
                    sectionsIncluded += htext
                    pendingNotes.clear()
                    continue
                }
                if (skipping) continue
                if (dlIsBareSimple(node)) {
                    val prev = if (i > 0) children[i - 1] else null
                    val followsList = prev != null && (prev.tag == "ul" || prev.tag == "ol")
                    if (!followsList) {
                        val runNodes = quoteRun(children, i)
                        val maxScore = runNodes.filter { it.tag == "dl" }.maxOfOrNull(::quoteRunScore) ?: 0
                        if (maxScore >= 10) {
                            renderQuoteRun(runNodes)
                            for (rn in runNodes) rn.setAttr("data-consumed", "1")
                            continue
                        }
                    }
                }
                dispatchBlock(node, siblings = children, index = i)
            }

            dropEmptyHeadings()
            var body = out.joinToString("\n").replace(CITE, "")
            body = THREE_OR_MORE_NEWLINES_RE.replace(body, "\n\n").trim() + "\n"
            body = MAINTENANCE_TAG_RE.replace(body, "")
            return body
        }
    }

    private const val BR = "\u2029"
    private const val CITE_CHAR = '\u0001'
    private const val CITE = "\u0001"
    private const val NOTE_RUN = """(?:\u0001|\[note \d+\])+"""

    private val GREEK_LATEX = mapOf(
        "alpha" to "\u03B1", "beta" to "\u03B2", "gamma" to "\u03B3", "delta" to "\u03B4",
        "epsilon" to "\u03B5", "zeta" to "\u03B6", "eta" to "\u03B7", "theta" to "\u03B8",
        "iota" to "\u03B9", "kappa" to "\u03BA", "lambda" to "\u03BB", "mu" to "\u03BC",
        "nu" to "\u03BD", "xi" to "\u03BE", "omicron" to "\u03BF", "pi" to "\u03C0",
        "rho" to "\u03C1", "sigma" to "\u03C3", "tau" to "\u03C4", "upsilon" to "\u03C5",
        "phi" to "\u03C6", "chi" to "\u03C7", "psi" to "\u03C8", "omega" to "\u03C9",
        "Gamma" to "\u0393", "Delta" to "\u0394", "Theta" to "\u0398", "Lambda" to "\u039B",
        "Xi" to "\u039E", "Pi" to "\u03A0", "Sigma" to "\u03A3", "Upsilon" to "\u03A5",
        "Phi" to "\u03A6", "Psi" to "\u03A8", "Omega" to "\u03A9",
    )

    private val LATEX_SYMBOLS = mapOf(
        "oplus" to "\u2295", "bullet" to "\u2022", "cdot" to "\u00B7", "times" to "\u00D7",
        "rightarrow" to "\u2192", "to" to "\u2192", "leftarrow" to "\u2190", "gets" to "\u2190",
        "leftrightarrow" to "\u2194", "Rightarrow" to "\u21D2", "Leftarrow" to "\u21D0",
        "Leftrightarrow" to "\u21D4", "mapsto" to "\u21A6", "ldots" to "\u2026", "dots" to "\u2026",
        "cdots" to "\u22EF", "prod" to "\u220F", "sum" to "\u2211", "neq" to "\u2260", "ne" to "\u2260",
        "leq" to "\u2264", "le" to "\u2264", "geq" to "\u2265", "ge" to "\u2265", "approx" to "\u2248",
        "equiv" to "\u2261", "infty" to "\u221E", "pm" to "\u00B1", "circ" to "\u2218", "cap" to "\u2229",
        "cup" to "\u222A", "in" to "\u2208", "notin" to "\u2209", "subset" to "\u2282", "subseteq" to "\u2286",
        "prime" to "\u2032", "neg" to "\u00AC", "lnot" to "\u00AC", "wedge" to "\u2227", "land" to "\u2227",
        "vee" to "\u2228", "lor" to "\u2228", "div" to "\u00F7", "sqrt" to "\u221A", "partial" to "\u2202",
        "forall" to "\u2200", "exists" to "\u2203", "emptyset" to "\u2205", "angle" to "\u2220",
        "degree" to "\u00B0", "ell" to "\u2113",
    )

    private val LATEX_UNWRAP = setOf(
        "texttt", "mathbf", "mathrm", "mathit", "mathsf", "mathtt",
        "text", "textrm", "textbf", "textit", "textsf", "operatorname",
        "boldsymbol", "mbox", "hbox", "mathcal", "mathbb",
        "displaystyle", "textstyle", "scriptstyle",
    )

    private val LATEX_SIZING = setOf("left", "right", "big", "Big", "bigg", "Bigg", "bigl", "bigr", "Bigl", "Bigr")
    private val FRAC_AND_BINOM = setOf("frac", "tfrac", "dfrac", "cfrac", "binom", "tbinom", "dbinom")
    private val LATEX_SPACES = mapOf("," to " ", ";" to " ", ":" to " ", " " to " ", "!" to "", "quad" to " ", "qquad" to " ")

    private val SUB_DIGITS = "0123456789+-=()".zip("\u2080\u2081\u2082\u2083\u2084\u2085\u2086\u2087\u2088\u2089\u208A\u208B\u208C\u208D\u208E").toMap()
    private val SUP_DIGITS = "0123456789+-=()".zip("\u2070\u00B9\u00B2\u00B3\u2074\u2075\u2076\u2077\u2078\u2079\u207A\u207B\u207C\u207D\u207E").toMap()
    private val SUPERSCRIPT_DIGITS = "0123456789".zip("\u2070\u00B9\u00B2\u00B3\u2074\u2075\u2076\u2077\u2078\u2079").toMap()

    private val EXCLUDED_SECTIONS = setOf(
        "see also", "notes", "references", "citations", "footnotes",
        "explanatory notes", "informational notes", "bibliography", "works cited",
        "sources", "further reading", "external links", "gallery",
        "primary sources", "secondary sources", "online sources", "endnotes",
        "general references", "general and cited references", "cited references",
        "works consulted", "reference list", "notes and citations",
        "principal sources", "main sources",
    )

    private val SKIP_DIV_CLASSES = setOf(
        "hatnote", "shortdescription", "side-box", "sistersitebox", "toc",
        "navbox", "portalbox", "portal-bar", "reflist", "stack",
        "thumb", "mw-stack", "printfooter",
    )

    private val SKIP_TABLE_CLASSES = setOf(
        "infobox", "sidebar", "ambox", "navbox", "vertical-navbox",
        "metadata", "mbox-small", "cquote", "toccolours",
    )

    private val BLOCK_TAGS = setOf(
        "p", "ul", "ol", "dl", "table", "blockquote", "div", "pre",
        "h2", "h3", "h4", "h5", "h6", "figure", "style", "link", "meta", "script",
    )

    private val NOTE_BLOCK_TAGS = setOf("p", "blockquote", "div", "ul", "ol", "li", "dl", "dd", "dt")
    private val DL_DISPATCH_BLOCKS = setOf("table", "ul", "ol", "blockquote", "dl", "div")
    private val SKIP_INLINE_TAGS = setOf("style", "link", "meta", "script", "img", "figure", "figcaption")
    private val SKIP_DISPATCH_TAGS = setOf("style", "link", "meta", "figure", "script")
    private val INLINE_MAINTENANCE_CLASSES = setOf("noprint", "Inline-Template", "metadata")
    private val ITALIC_TAGS = setOf("i", "em", "dfn", "var")
    private val CS1_ERROR_CLASSES = setOf("cs1-maint", "cs1-visible-error", "cs1-hidden-error")
    private val MULTICOL_TABLE_CLASSES = setOf("col-begin", "multicol", "columns")

    private val DISPLAYSTYLE_OUTER_RE = Regex("""^\{\\displaystyle\s*(.*)\}\s*$""", RegexOption.DOT_MATCHES_ALL)
    private val ROW_BREAK_BEFORE_END_RE = Regex("""\\\\\s*(?=\\end\{)""")
    private val BEGIN_ENV_RE = Regex("""\\begin\{(?:aligned|align\*?|array|matrix|cases|gathered|split)\}(?:\{[^{}]*\})?""")
    private val END_ENV_RE = Regex("""\\end\{(?:aligned|align\*?|array|matrix|cases|gathered|split)\}""")
    private val TRAILING_ROW_BREAK_RE = Regex("""(?:\s*\\\\\s*)+$""")
    private val ROW_BREAK_RE = Regex("""\s*\\\\\s*""")
    private val CHOOSE_RE = Regex("""\{([^{}]*?)\\choose([^{}]*?)\}""")
    private val LATEX_CMD_RE = Regex("""\\([A-Za-z]+)\s?|\\([,;: !{}|%$#&_])""")
    private val LATEX_ALPHA_CMD_RE = Regex("""\\[A-Za-z]+""")
    private val SIMPLE_FRAC_TERM_RE = Regex("""[\p{L}\p{N}_!.\u2032]+""")
    private val SCRIPT_TRANSLATABLE_RE = Regex("""[0-9+\-=()]+""")
    private val INNER_BRACE_GROUP_RE = Regex("""\{([^{}]*)\}""")
    private val SPACES_AND_TABS_RE = Regex("""[ \t]+""")
    private val WHITESPACE_RE = Regex("""\s+""")
    private val COMPOUND_HEADING_SPLIT_RE = Regex("""\band\b|&|,""")
    private val SENTENCE_NOTE_RUN_RE = Regex("""([.!?]["\u201D\u2019)\]]?)($NOTE_RUN)(?=[A-Z\u00C0-\u00DE"\u201C\u2018(*])""")
    private val CLAUSE_NOTE_RUN_RE = Regex("""([,;])($NOTE_RUN)(?=\p{L})""")
    private val DOUBLED_PERIOD_ACROSS_CITE_RE = Regex("""(?<=[^.])\.\u0001+\.(?!\.)""")
    private val UNICODE_SPACES_RE = Regex("""[\u2000-\u200A\u202F\u205F\u3000]""")
    private val IPA_RESIDUE_RE = Regex("""\] ([;)\],.])""")
    private val BR_PUNCTUATION_DEDUP_RE = Regex("""([,;:.])\s*; """)
    private val TRAILING_SEMICOLON_RE = Regex("""(?:; )+$""")
    private val SPACE_BEFORE_COMMA_RE = Regex(""" +(,)""")
    private val ELLIPSIS_RE = Regex("""(?:\.\s?){2,}\.""")
    private val SPACE_BEFORE_PERIOD_RE = Regex(""" \.(?!\.|\d)""")
    private val SENTENCE_SPLIT_RE = Regex("""(?<=[.!?])\s+""")
    private val LEADING_NOTE_LABEL_RE = Regex("""^note\s*:\s*""", RegexOption.IGNORE_CASE)
    private val INLINE_NEWLINE_RE = Regex("""\s*\n\s*""")
    private val PLAIN_CITATION_DIGITS_RE = Regex("""[\d,\s]+""")
    private val NOTE_PREFIXED_REF_RE = Regex("""^[^\p{L}\p{N}_]*note\s*:""", RegexOption.IGNORE_CASE)
    private val RP_POINTER_RE = Regex("""\[[a-z]\]|:\s*[\d,.\u2013\u2014\- ]+""")
    private val DIGITS_ONLY_RE = Regex("""\d+""")
    private val AUTONUMBERED_EXT_LINK_RE = Regex("""\[\d+\]""")
    private val LITERAL_MD_MARKER_RE = Regex("""^(?:[*+-](?:\s|$)|#{1,6}\s)""")
    private val DL_ATTRIBUTION_RE = Regex("""- [\u2014\u2013]\s*(\S.*)$""")
    private val HEADING_TAG_RE = Regex("""^h[2-6]$""")
    private val MD_SUBHEADING_RE = Regex("""^(#{2,6}) (.*)$""")
    private val THREE_OR_MORE_NEWLINES_RE = Regex("""\n{3,}""")

    private val MAINTENANCE_TAG_RE = Regex(
        """\[(citation needed|page needed|which\?|who\?|when\?|where\?|why\?|clarification needed|according to whom\?|not verified in body|dead link|verification needed|dubious|better source needed|further explanation needed|full citation needed|note)\]""",
        RegexOption.IGNORE_CASE,
    )
}
