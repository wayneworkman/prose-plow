package us.theworkmans.proseplow.core.wikipedia

/**
 * A lightweight DOM tree and HTML5 fragment parser for MediaWiki's `action=parse` output, written
 * in plain Kotlin so `:core` needs no third-party HTML library.
 *
 * It mirrors the node navigation and implicit tag-closing rules of Python's `html.parser` +
 * `BeautifulSoup`, which the reference Wikipedia-to-Markdown renderer relies on.
 */
sealed class HtmlNode {
    var parent: HtmlElement? = null
        internal set

    /** Previous sibling in [parent]'s children, or null. */
    fun previousSibling(): HtmlNode? {
        val list = parent?.children ?: return null
        val index = list.indexOf(this)
        return if (index > 0) list[index - 1] else null
    }

    /** Removes this node from its parent. */
    fun decompose() {
        val p = parent ?: return
        p.children.remove(this)
        parent = null
    }

    /** Inserts [node] immediately after this node in its parent's children. */
    fun insertAfter(node: HtmlNode) {
        val p = parent ?: return
        node.parent?.children?.remove(node)
        val index = p.children.indexOf(this)
        if (index >= 0) {
            node.parent = p
            p.children.add(index + 1, node)
        }
    }

    abstract fun deepCopy(): HtmlNode
}

/** Plain character data in an [HtmlElement]. */
class HtmlText(var text: String) : HtmlNode() {
    override fun deepCopy(): HtmlText = HtmlText(text)
}

/** An HTML element with lowercase [tag], attributes, and ordered [children]. */
class HtmlElement(
    val tag: String,
    val attrs: MutableMap<String, String> = LinkedHashMap(),
) : HtmlNode() {

    val children: MutableList<HtmlNode> = ArrayList()

    /** Whitespace-separated tokens of the `class` attribute, as `BeautifulSoup` exposes `node.get("class")`. */
    val classes: List<String>
        get() = attrs["class"]?.trim()?.takeIf { it.isNotEmpty() }?.split(WHITESPACE).orEmpty()

    fun attr(name: String): String? = attrs[name.lowercase()]

    fun setAttr(name: String, value: String) {
        attrs[name.lowercase()] = value
    }

    fun hasAttr(name: String): Boolean = attrs.containsKey(name.lowercase())

    fun appendChild(child: HtmlNode) {
        child.parent?.children?.remove(child)
        child.parent = this
        children.add(child)
    }

    override fun deepCopy(): HtmlElement {
        val copy = HtmlElement(tag, LinkedHashMap(attrs))
        for (child in children) {
            copy.appendChild(child.deepCopy())
        }
        return copy
    }

    /** First descendant matching [tag], [className] and [predicate], in document order. */
    fun find(
        tag: String? = null,
        className: String? = null,
        predicate: ((HtmlElement) -> Boolean)? = null,
    ): HtmlElement? {
        for (child in children) {
            if (child is HtmlElement) {
                if (matches(child, tag?.let { setOf(it) }, className, predicate)) return child
                val nested = child.find(tag, className, predicate)
                if (nested != null) return nested
            }
        }
        return null
    }

    /**
     * Matching child or descendant elements in document order (`recursive = false` inspects only
     * direct children, matching `BeautifulSoup.find_all(..., recursive=False)`).
     */
    fun findAll(
        tags: Set<String>? = null,
        className: String? = null,
        recursive: Boolean = true,
        predicate: ((HtmlElement) -> Boolean)? = null,
    ): List<HtmlElement> {
        val result = ArrayList<HtmlElement>()
        collect(tags, className, recursive, predicate, result)
        return result
    }

    private fun collect(
        tags: Set<String>?,
        className: String?,
        recursive: Boolean,
        predicate: ((HtmlElement) -> Boolean)?,
        out: MutableList<HtmlElement>,
    ) {
        for (child in children) {
            if (child is HtmlElement) {
                if (matches(child, tags, className, predicate)) out += child
                if (recursive) child.collect(tags, className, true, predicate, out)
            }
        }
    }

    private fun matches(
        el: HtmlElement,
        tags: Set<String>?,
        className: String?,
        predicate: ((HtmlElement) -> Boolean)?,
    ): Boolean {
        if (tags != null && el.tag !in tags) return false
        if (className != null && className !in el.classes) return false
        if (predicate != null && !predicate(el)) return false
        return true
    }

    /** Concatenated text of this subtree, matching `BeautifulSoup.get_text(separator, strip)`. */
    fun getText(separator: String = "", strip: Boolean = false): String {
        val parts = ArrayList<String>()
        collectText(parts, strip)
        val joined = parts.joinToString(separator)
        return if (strip) joined.trim() else joined
    }

    private fun collectText(parts: MutableList<String>, strip: Boolean) {
        for (child in children) {
            when (child) {
                is HtmlText -> {
                    val value = if (strip) child.text.trim() else child.text
                    if (value.isNotEmpty()) parts += value
                }
                is HtmlElement -> child.collectText(parts, strip)
            }
        }
    }

    private companion object {
        val WHITESPACE = Regex("\\s+")
    }
}

/** Parses an HTML fragment into a synthetic `#document` root [HtmlElement]. */
internal object HtmlParser {

    private val VOID_TAGS = setOf(
        "area", "base", "br", "col", "embed", "hr", "img", "input",
        "link", "meta", "param", "source", "track", "wbr",
    )

    private val RAW_TEXT_TAGS = setOf("script", "style")

    private val CLOSES_OPEN_P = setOf(
        "address", "article", "aside", "blockquote", "details", "div", "dl",
        "fieldset", "figcaption", "figure", "footer", "form", "h1", "h2", "h3",
        "h4", "h5", "h6", "header", "hgroup", "hr", "main", "nav", "ol", "p",
        "pre", "section", "table", "ul",
    )

    private val P_SCOPE_BARRIERS = setOf("applet", "caption", "html", "marquee", "object", "table", "td", "template", "th")
    private val LIST_CONTAINERS = setOf("ul", "ol", "menu")
    private val TABLE_SECTIONS = setOf("thead", "tbody", "tfoot")
    private val TABLE_CELLS = setOf("td", "th")

    fun parseFragment(html: String): HtmlElement {
        val root = HtmlElement("#document")
        val stack = ArrayList<HtmlElement>()
        stack += root
        var i = 0
        val n = html.length

        fun appendText(raw: String) {
            if (raw.isEmpty()) return
            val decoded = HtmlEntities.decode(raw)
            if (decoded.isEmpty()) return
            val top = stack.last()
            val lastChild = top.children.lastOrNull()
            if (lastChild is HtmlText) {
                lastChild.text += decoded
            } else {
                top.appendChild(HtmlText(decoded))
            }
        }

        while (i < n) {
            val lt = html.indexOf('<', i)
            if (lt < 0) {
                appendText(html.substring(i))
                break
            }
            if (lt > i) {
                appendText(html.substring(i, lt))
            }
            if (html.startsWith("<!--", lt)) {
                val end = html.indexOf("-->", lt + 4)
                i = if (end < 0) n else end + 3
                continue
            }
            if (html.startsWith("<!", lt) || html.startsWith("<?", lt)) {
                val gt = html.indexOf('>', lt + 2)
                i = if (gt < 0) n else gt + 1
                continue
            }
            if (lt + 1 < n && html[lt + 1] == '/') {
                val closeEnd = html.indexOf('>', lt + 2)
                if (closeEnd < 0) {
                    appendText(html.substring(lt))
                    break
                }
                val closeName = html.substring(lt + 2, closeEnd).trim().takeWhile { !it.isWhitespace() && it != '/' }.lowercase()
                if (closeName.isNotEmpty()) {
                    popMatchingTag(stack, closeName)
                }
                i = closeEnd + 1
                continue
            }
            val parsedTag = parseOpenTag(html, lt)
            if (parsedTag == null) {
                appendText("<")
                i = lt + 1
                continue
            }
            i = parsedTag.nextIndex
            val tag = parsedTag.name
            applyImplicitCloses(stack, tag)
            val element = HtmlElement(tag, parsedTag.attrs)
            stack.last().appendChild(element)
            if (parsedTag.selfClosing || tag in VOID_TAGS) {
                continue
            }
            if (tag in RAW_TEXT_TAGS) {
                val closeIdx = indexOfRawClose(html, i, tag)
                if (closeIdx == null) {
                    val raw = html.substring(i)
                    if (raw.isNotEmpty()) element.appendChild(HtmlText(raw))
                    break
                } else {
                    val raw = html.substring(i, closeIdx.first)
                    if (raw.isNotEmpty()) element.appendChild(HtmlText(raw))
                    i = closeIdx.second
                    continue
                }
            }
            stack += element
        }
        return root
    }

    private class ParsedOpenTag(
        val name: String,
        val attrs: MutableMap<String, String>,
        val selfClosing: Boolean,
        val nextIndex: Int,
    )

    private fun parseOpenTag(s: String, lt: Int): ParsedOpenTag? {
        val n = s.length
        var p = lt + 1
        if (p >= n || !isTagNameStart(s[p])) return null
        val nameStart = p
        while (p < n && isTagNameChar(s[p])) p++
        val name = s.substring(nameStart, p).lowercase()
        val attrs = LinkedHashMap<String, String>()
        var selfClosing = false

        while (p < n) {
            while (p < n && s[p].isWhitespace()) p++
            if (p >= n) return null
            if (s[p] == '>') {
                return ParsedOpenTag(name, attrs, selfClosing, p + 1)
            }
            if (s[p] == '/' && p + 1 < n && s[p + 1] == '>') {
                selfClosing = true
                return ParsedOpenTag(name, attrs, true, p + 2)
            }
            if (s[p] == '/') {
                p++
                continue
            }
            val attrStart = p
            while (p < n && !s[p].isWhitespace() && s[p] != '=' && s[p] != '>' && s[p] != '/') p++
            if (p == attrStart) {
                p++
                continue
            }
            val attrName = s.substring(attrStart, p).lowercase()
            while (p < n && s[p].isWhitespace()) p++
            var attrValue = ""
            if (p < n && s[p] == '=') {
                p++
                while (p < n && s[p].isWhitespace()) p++
                if (p < n && (s[p] == '"' || s[p] == '\'')) {
                    val quote = s[p++]
                    val valStart = p
                    while (p < n && s[p] != quote) p++
                    attrValue = HtmlEntities.decode(s.substring(valStart, p))
                    if (p < n && s[p] == quote) p++
                } else {
                    val valStart = p
                    while (p < n && !s[p].isWhitespace() && s[p] != '>') p++
                    attrValue = HtmlEntities.decode(s.substring(valStart, p))
                }
            }
            if (attrName !in attrs) {
                attrs[attrName] = attrValue
            }
        }
        return null
    }

    private fun indexOfRawClose(s: String, from: Int, tag: String): Pair<Int, Int>? {
        var idx = from
        val needle = "</$tag"
        while (idx < s.length) {
            val found = s.indexOf(needle, idx, ignoreCase = true)
            if (found < 0) return null
            val after = found + needle.length
            if (after < s.length && (s[after] == '>' || s[after].isWhitespace() || s[after] == '/')) {
                val gt = s.indexOf('>', after)
                return if (gt < 0) found to s.length else found to (gt + 1)
            }
            idx = after
        }
        return null
    }

    private fun applyImplicitCloses(stack: MutableList<HtmlElement>, newTag: String) {
        if (newTag in CLOSES_OPEN_P) {
            closeInScope(stack, setOf("p"), P_SCOPE_BARRIERS)
        }
        when (newTag) {
            "li" -> closeInScope(stack, setOf("li"), LIST_CONTAINERS + P_SCOPE_BARRIERS)
            "dt", "dd" -> closeInScope(stack, setOf("dt", "dd"), setOf("dl") + P_SCOPE_BARRIERS)
            "td", "th" -> closeInScope(stack, TABLE_CELLS, setOf("tr", "table") + TABLE_SECTIONS)
            "tr" -> closeInScope(stack, TABLE_CELLS + "tr", setOf("table") + TABLE_SECTIONS)
            in TABLE_SECTIONS -> closeInScope(stack, TABLE_CELLS + "tr" + TABLE_SECTIONS, setOf("table"))
        }
    }

    private fun closeInScope(stack: MutableList<HtmlElement>, targets: Set<String>, barriers: Set<String>) {
        for (idx in stack.lastIndex downTo 1) {
            val tag = stack[idx].tag
            if (tag in targets) {
                while (stack.size > idx) stack.removeAt(stack.lastIndex)
                return
            }
            if (tag in barriers) return
        }
    }

    private fun popMatchingTag(stack: MutableList<HtmlElement>, closeName: String) {
        val barriers = when (closeName) {
            "td", "th" -> setOf("table")
            "tr" -> setOf("table")
            in TABLE_SECTIONS -> setOf("table")
            "li" -> setOf("table")
            else -> emptySet()
        }
        for (idx in stack.lastIndex downTo 1) {
            val tag = stack[idx].tag
            if (tag == closeName) {
                while (stack.size > idx) stack.removeAt(stack.lastIndex)
                return
            }
            if (tag in barriers) return
        }
    }

    private fun isTagNameStart(c: Char): Boolean = c in 'a'..'z' || c in 'A'..'Z'
    private fun isTagNameChar(c: Char): Boolean = isTagNameStart(c) || c in '0'..'9' || c == '-' || c == ':' || c == '_'
}

/** Decodes numeric (`&#...;`, `&#x...;`) and named HTML5 character references. */
internal object HtmlEntities {

    private val ENTITY_REGEX = Regex("&(#x[0-9a-fA-F]{1,6}|#[0-9]{1,7}|[a-zA-Z][a-zA-Z0-9]{1,31});?")

    fun decode(input: String): String {
        if ('&' !in input) return input
        return ENTITY_REGEX.replace(input) { match ->
            val full = match.value
            val hasSemicolon = full.endsWith(";")
            val body = match.groupValues[1]
            if (body.startsWith("#x") || body.startsWith("#X")) {
                val cp = body.substring(2).toIntOrNull(16)
                codePointString(cp) ?: full
            } else if (body.startsWith("#")) {
                val cp = body.substring(1).toIntOrNull(10)
                codePointString(cp) ?: full
            } else {
                val mapped = NAMED[body]
                if (mapped != null && (hasSemicolon || body in LEGACY_NO_SEMICOLON)) {
                    mapped
                } else {
                    full
                }
            }
        }
    }

    private fun codePointString(cp: Int?): String? {
        if (cp == null || cp <= 0 || cp > 0x10FFFF || cp in 0xD800..0xDFFF) return null
        val mapped = WINDOWS_1252_CONTROLS[cp] ?: cp
        return String(Character.toChars(mapped))
    }

    private val WINDOWS_1252_CONTROLS = mapOf(
        0x80 to 0x20AC, 0x82 to 0x201A, 0x83 to 0x0192, 0x84 to 0x201E, 0x85 to 0x2026,
        0x86 to 0x2020, 0x87 to 0x2021, 0x88 to 0x02C6, 0x89 to 0x2030, 0x8A to 0x0160,
        0x8B to 0x2039, 0x8C to 0x0152, 0x8E to 0x017D, 0x91 to 0x2018, 0x92 to 0x2019,
        0x93 to 0x201C, 0x94 to 0x201D, 0x95 to 0x2022, 0x96 to 0x2013, 0x97 to 0x2014,
        0x98 to 0x02DC, 0x99 to 0x2122, 0x9A to 0x0161, 0x9B to 0x203A, 0x9C to 0x0153,
        0x9E to 0x017E, 0x9F to 0x0178,
    )

    private val LEGACY_NO_SEMICOLON = setOf("amp", "lt", "gt", "quot", "nbsp", "copy", "reg")

    private val NAMED: Map<String, String> = mapOf(
        // Core XML & ASCII
        "amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'",
        // Spaces & invisible hints
        "nbsp" to "\u00A0", "ensp" to "\u2002", "emsp" to "\u2003", "thinsp" to "\u2009",
        "hairsp" to "\u200A", "ZeroWidthSpace" to "\u200B", "zwnj" to "\u200C", "zwj" to "\u200D",
        "lrm" to "\u200E", "rlm" to "\u200F", "shy" to "\u00AD", "NoBreak" to "\u2060",
        // Dashes, quotes & punctuation
        "ndash" to "\u2013", "mdash" to "\u2014", "horbar" to "\u2015", "minus" to "\u2212",
        "lsquo" to "\u2018", "rsquo" to "\u2019", "sbquo" to "\u201A",
        "ldquo" to "\u201C", "rdquo" to "\u201D", "bdquo" to "\u201E",
        "laquo" to "\u00AB", "raquo" to "\u00BB", "lsaquo" to "\u2039", "rsaquo" to "\u203A",
        "hellip" to "\u2026", "bull" to "\u2022", "middot" to "\u00B7", "sdot" to "\u22C5",
        "dagger" to "\u2020", "Dagger" to "\u2021", "permil" to "\u2030", "prime" to "\u2032",
        "Prime" to "\u2033", "sect" to "\u00A7", "para" to "\u00B6", "copy" to "\u00A9",
        "reg" to "\u00AE", "trade" to "\u2122", "deg" to "\u00B0", "ordm" to "\u00BA",
        "ordf" to "\u00AA", "iexcl" to "\u00A1", "iquest" to "\u00BF", "micro" to "\u00B5",
        // Currency & fractions
        "cent" to "\u00A2", "pound" to "\u00A3", "yen" to "\u00A5", "euro" to "\u20AC",
        "curren" to "\u00A4", "sup1" to "\u00B9", "sup2" to "\u00B2", "sup3" to "\u00B3",
        "frac14" to "\u00BC", "frac12" to "\u00BD", "frac34" to "\u00BE", "frasl" to "\u2044",
        // Math & arrows
        "times" to "\u00D7", "divide" to "\u00F7", "plusmn" to "\u00B1", "not" to "\u00AC",
        "forall" to "\u2200", "part" to "\u2202", "exist" to "\u2203", "empty" to "\u2205",
        "nabla" to "\u2207", "isin" to "\u2208", "notin" to "\u2209", "ni" to "\u220B",
        "prod" to "\u220F", "sum" to "\u2211", "radic" to "\u221A", "prop" to "\u221D",
        "infin" to "\u221E", "ang" to "\u2220", "and" to "\u2227", "or" to "\u2228",
        "cap" to "\u2229", "cup" to "\u222A", "int" to "\u222B", "there4" to "\u2234",
        "sim" to "\u223C", "cong" to "\u2245", "asymp" to "\u2248", "approx" to "\u2248",
        "ne" to "\u2260", "equiv" to "\u2261", "le" to "\u2264", "ge" to "\u2265",
        "sub" to "\u2282", "sup" to "\u2283", "nsub" to "\u2284", "sube" to "\u2286",
        "supe" to "\u2287", "oplus" to "\u2295", "otimes" to "\u2297", "perp" to "\u22A5",
        "larr" to "\u2190", "uarr" to "\u2191", "rarr" to "\u2192", "darr" to "\u2193",
        "harr" to "\u2194", "crarr" to "\u21B5", "lArr" to "\u21D0", "uArr" to "\u21D1",
        "rArr" to "\u21D2", "dArr" to "\u21D3", "hArr" to "\u21D4",
        // Greek letters
        "Alpha" to "\u0391", "Beta" to "\u0392", "Gamma" to "\u0393", "Delta" to "\u0394",
        "Epsilon" to "\u0395", "Zeta" to "\u0396", "Eta" to "\u0397", "Theta" to "\u0398",
        "Iota" to "\u0399", "Kappa" to "\u039A", "Lambda" to "\u039B", "Mu" to "\u039C",
        "Nu" to "\u039D", "Xi" to "\u039E", "Omicron" to "\u039F", "Pi" to "\u03A0",
        "Rho" to "\u03A1", "Sigma" to "\u03A3", "Tau" to "\u03A4", "Upsilon" to "\u03A5",
        "Phi" to "\u03A6", "Chi" to "\u03A7", "Psi" to "\u03A8", "Omega" to "\u03A9",
        "alpha" to "\u03B1", "beta" to "\u03B2", "gamma" to "\u03B3", "delta" to "\u03B4",
        "epsilon" to "\u03B5", "zeta" to "\u03B6", "eta" to "\u03B7", "theta" to "\u03B8",
        "iota" to "\u03B9", "kappa" to "\u03BA", "lambda" to "\u03BB", "mu" to "\u03BC",
        "nu" to "\u03BD", "xi" to "\u03BE", "omicron" to "\u03BF", "pi" to "\u03C0",
        "rho" to "\u03C1", "sigmaf" to "\u03C2", "sigma" to "\u03C3", "tau" to "\u03C4",
        "upsilon" to "\u03C5", "phi" to "\u03C6", "chi" to "\u03C7", "psi" to "\u03C8",
        "omega" to "\u03C9", "thetasym" to "\u03D1", "upsih" to "\u03D2", "piv" to "\u03D6",
        // Accented Latin-1 & Latin Extended-A
        "Agrave" to "\u00C0", "Aacute" to "\u00C1", "Acirc" to "\u00C2", "Atilde" to "\u00C3",
        "Auml" to "\u00C4", "Aring" to "\u00C5", "AElig" to "\u00C6", "Ccedil" to "\u00C7",
        "Egrave" to "\u00C8", "Eacute" to "\u00C9", "Ecirc" to "\u00CA", "Euml" to "\u00CB",
        "Igrave" to "\u00CC", "Iacute" to "\u00CD", "Icirc" to "\u00CE", "Iuml" to "\u00CF",
        "ETH" to "\u00D0", "Ntilde" to "\u00D1", "Ograve" to "\u00D2", "Oacute" to "\u00D3",
        "Ocirc" to "\u00D4", "Otilde" to "\u00D5", "Ouml" to "\u00D6", "Oslash" to "\u00D8",
        "Ugrave" to "\u00D9", "Uacute" to "\u00DA", "Ucirc" to "\u00DB", "Uuml" to "\u00DC",
        "Yacute" to "\u00DD", "THORN" to "\u00DE", "szlig" to "\u00DF",
        "agrave" to "\u00E0", "aacute" to "\u00E1", "acirc" to "\u00E2", "atilde" to "\u00E3",
        "auml" to "\u00E4", "aring" to "\u00E5", "aelig" to "\u00E6", "ccedil" to "\u00E7",
        "egrave" to "\u00E8", "eacute" to "\u00E9", "ecirc" to "\u00EA", "euml" to "\u00EB",
        "igrave" to "\u00EC", "iacute" to "\u00ED", "icirc" to "\u00EE", "iuml" to "\u00EF",
        "eth" to "\u00F0", "ntilde" to "\u00F1", "ograve" to "\u00F2", "oacute" to "\u00F3",
        "ocirc" to "\u00F4", "otilde" to "\u00F5", "ouml" to "\u00F6", "oslash" to "\u00F8",
        "ugrave" to "\u00F9", "uacute" to "\u00FA", "ucirc" to "\u00FB", "uuml" to "\u00FC",
        "yacute" to "\u00FD", "thorn" to "\u00FE", "yuml" to "\u00FF",
        "OElig" to "\u0152", "oelig" to "\u0153", "Scaron" to "\u0160", "scaron" to "\u0161",
        "Yuml" to "\u0178", "fnof" to "\u0192", "circ" to "\u02C6", "tilde" to "\u02DC",
    )
}
