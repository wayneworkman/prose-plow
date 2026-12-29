package us.theworkmans.proseplow.core.web

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import java.nio.charset.Charset

/** One numbered `[Anchor][N]` link discovered inside a fetched web page. */
data class ExtractedWebLink(
    val number: Int,
    val anchor: String,
    val url: String,
)

/** High-level classification of an HTTP `Content-Type` header before reading or rendering. */
sealed interface WebContentKind {
    data object Html : WebContentKind
    data object DirectText : WebContentKind
    data object JsonText : WebContentKind
    data class Binary(val mediaType: String) : WebContentKind
}

/** Result of extracting readable text and numbered links from an HTTP response payload. */
sealed interface ExtractedWebContent {
    /** Readable text or Markdown extracted from the response, with deduplicated numbered [links]. */
    data class Success(
        val title: String,
        val text: String,
        val links: List<ExtractedWebLink> = emptyList(),
    ) : ExtractedWebContent

    /** HTML page whose body had `<script>` tags and no static visible prose. */
    data class SpaRequiresJavaScript(val title: String) : ExtractedWebContent

    /** Response rejected because its `Content-Type` or byte stream is binary rather than text. */
    data class RejectedBinary(val mediaType: String) : ExtractedWebContent
}

/**
 * Conservative, layout-resilient HTML and text extractor for general web pages.
 *
 * Instead of fragile `<article>`-only Readability guessing or rigid GFM pipe-table conversion, this
 * extractor:
 * 1. Strips only guaranteed non-prose noise (`<script>`, `<style>`, `<svg>`, `<noscript>`,
 *    `<template>`, `<head>`, `hidden` / `aria-hidden="true"`, `data:` URIs, and HTML comments);
 * 2. Walks `<body>` (or the root document when `<body>` is absent) in document order, emitting
 *    clean headings, paragraphs, nested lists, `<dl>` terms, fenced `<pre>`/`<code>` blocks,
 *    flattened row-by-row table cells, informative `[image: alt]` labels, and deduplicated
 *    `[Anchor][N]` numbered link references;
 * 3. Detects JS-only SPA shells (`"No static text; page requires JavaScript"`);
 * 4. Preserves `text/plain`, `text/markdown`, `application/json` (`*+json`), `text/csv`,
 *    `text/xml` and `application/xml` directly without HTML mangling, rejects binary media types
 *    and NUL-byte payloads cleanly, and falls back to plain visible text if structural formatting
 *    ever produces anomalous empty output when raw visible prose exists.
 */
object WebHtmlExtractor {

    const val SPA_MESSAGE: String = "No static text; page requires JavaScript"
    const val MAX_LINKS_PER_PAGE: Int = 500
    const val MAX_EXTRACTED_CHARS: Int = 2 * 1024 * 1024
    private const val MAX_TITLE_CHARS: Int = 200
    private const val MAX_ALT_CHARS: Int = 160
    private const val MAX_JSON_PRETTY_CHARS: Int = 256 * 1024
    private const val MAX_BLOCKQUOTE_DEPTH: Int = 8
    private const val MAX_LIST_INDENT_DEPTH: Int = 8
    private const val MAX_RENDER_DEPTH: Int = WebHtmlParser.MAX_DOM_DEPTH + 16

    private val PRETTY_JSON = Json { prettyPrint = true }
    private val LOADING_STUB_RE = Regex(
        """^(?:loading|please\s+wait|initializing|initialising|redirecting)[\s.\u2026]*$""",
        RegexOption.IGNORE_CASE,
    )
    private val MULTI_BLANK_LINES_RE = Regex("""\n{3,}""")
    private val INLINE_WHITESPACE_RE = Regex("""[ \t\r\n\u00A0]+""")
    private val CODE_LANG_RE = Regex("""(?:language-|lang-|highlight-)([a-zA-Z0-9_+#.-]{1,24})""")

    private val BINARY_PREFIXES = listOf("image/", "audio/", "video/", "font/", "model/", "multipart/")
    private val BINARY_EXACT_TYPES = setOf(
        "application/octet-stream",
        "application/pdf",
        "application/zip",
        "application/x-zip-compressed",
        "application/gzip",
        "application/x-gzip",
        "application/x-tar",
        "application/x-bzip2",
        "application/x-xz",
        "application/x-7z-compressed",
        "application/x-rar-compressed",
        "application/wasm",
        "application/java-archive",
        "application/vnd.android.package-archive",
        "application/x-shockwave-flash",
        "application/x-executable",
        "application/x-msdownload",
        "application/msword",
        "application/vnd.ms-excel",
        "application/vnd.ms-powerpoint",
        "application/epub+zip",
        "application/ogg",
        "application/protobuf",
        "application/x-protobuf",
    )

    private val STRIPPED_NOISE_TAGS = setOf(
        "script", "style", "svg", "noscript", "template", "head",
        "meta", "link", "source", "track", "param", "wbr",
    )

    private val BLOCK_TAGS = setOf(
        "address", "article", "aside", "blockquote", "caption", "dd", "details", "div", "dl",
        "dt", "fieldset", "figcaption", "figure", "footer", "form", "h1", "h2", "h3", "h4",
        "h5", "h6", "header", "hgroup", "hr", "li", "main", "menu", "nav", "ol", "p", "pre",
        "section", "summary", "table", "tbody", "td", "tfoot", "th", "thead", "tr", "ul",
    )

    /** Classifies an HTTP `Content-Type` header value before downloading or parsing the body. */
    fun classifyContentType(contentTypeHeader: String?): WebContentKind {
        val mediaType = parseMediaType(contentTypeHeader) ?: return WebContentKind.Html
        if (BINARY_PREFIXES.any { mediaType.startsWith(it) } ||
            mediaType in BINARY_EXACT_TYPES ||
            mediaType.startsWith("application/vnd.openxmlformats-") ||
            mediaType.endsWith("+zip") ||
            mediaType.endsWith("+gzip") ||
            mediaType.endsWith("+octet-stream")
        ) {
            return WebContentKind.Binary(mediaType)
        }
        return when {
            mediaType == "text/html" || mediaType == "application/xhtml+xml" -> WebContentKind.Html
            mediaType == "application/json" || mediaType == "text/json" || mediaType.endsWith("+json") ->
                WebContentKind.JsonText
            mediaType == "text/plain" ||
                mediaType == "text/markdown" ||
                mediaType == "text/x-markdown" ||
                mediaType == "text/csv" ||
                mediaType == "text/tab-separated-values" ||
                mediaType == "text/xml" ||
                mediaType == "application/xml" ||
                mediaType.endsWith("+xml") -> WebContentKind.DirectText
            mediaType.startsWith("text/") -> WebContentKind.DirectText
            else -> WebContentKind.Binary(mediaType)
        }
    }

    /** Extracts clean readable text and numbered links from [bodyBytes] fetched from [effectiveUrl]. */
    fun extract(
        bodyBytes: ByteArray,
        contentTypeHeader: String?,
        effectiveUrl: String,
    ): ExtractedWebContent {
        val kind = classifyContentType(contentTypeHeader)
        if (kind is WebContentKind.Binary) {
            return ExtractedWebContent.RejectedBinary(kind.mediaType)
        }

        val pageUrl = (WebUrl.parse(effectiveUrl) as? WebUrl.Parsed.Valid)?.webUrl
        val defaultTitle = pageUrl?.displayAddress?.take(MAX_TITLE_CHARS) ?: effectiveUrl.take(MAX_TITLE_CHARS)

        if (looksLikeBinaryBytes(bodyBytes)) {
            val reported = parseMediaType(contentTypeHeader) ?: "binary/octet-stream"
            return ExtractedWebContent.RejectedBinary(reported)
        }

        val decodedText = decodeBytes(bodyBytes, contentTypeHeader)
        return when (kind) {
            is WebContentKind.Binary -> ExtractedWebContent.RejectedBinary(kind.mediaType)
            WebContentKind.DirectText -> ExtractedWebContent.Success(
                title = defaultTitle,
                text = cleanDirectText(decodedText),
            )
            WebContentKind.JsonText -> {
                val formatted = formatJsonSafely(decodedText)
                ExtractedWebContent.Success(
                    title = defaultTitle,
                    text = cleanDirectText(formatted),
                )
            }
            WebContentKind.Html -> {
                val mediaType = parseMediaType(contentTypeHeader)
                if (mediaType == null && !looksLikeHtmlText(decodedText)) {
                    ExtractedWebContent.Success(
                        title = defaultTitle,
                        text = cleanDirectText(decodedText),
                    )
                } else {
                    extractFromHtml(decodedText, pageUrl, defaultTitle)
                }
            }
        }
    }

    private fun extractFromHtml(
        rawHtml: String,
        pageUrl: WebUrl?,
        defaultTitle: String,
    ): ExtractedWebContent {
        val doc = WebHtmlParser.parse(rawHtml)
        val hasScripts = doc.sawScript || doc.hasDescendantTag("script")

        val extractedTitle = extractTitle(doc) ?: defaultTitle
        val baseUrl = extractBaseUrl(doc, pageUrl) ?: pageUrl

        pruneNoise(doc)

        val walkRoot = doc.findFirst("body") ?: doc
        val rawVisibleText = collapseInlineSpaces(walkRoot.collectVisibleText())

        if (hasScripts && (rawVisibleText.isEmpty() ||
                (rawVisibleText.length <= 32 && LOADING_STUB_RE.matches(rawVisibleText)))
        ) {
            return ExtractedWebContent.SpaRequiresJavaScript(title = extractedTitle)
        }

        val linkTracker = LinkTracker(baseUrl)
        val structuralText = try {
            val renderer = HtmlRenderer(linkTracker)
            renderer.renderRoot(walkRoot)
        } catch (_: RuntimeException) {
            ""
        }

        val finalTitle = if (extractedTitle == defaultTitle) {
            extractFirstH1(walkRoot)?.takeIf { it.isNotEmpty() } ?: defaultTitle
        } else {
            extractedTitle
        }

        val anomalous = rawVisibleText.isNotEmpty() && (
            structuralText.isEmpty() ||
                (rawVisibleText.length >= 120 && structuralText.length * 10 < rawVisibleText.length)
            )
        val finalBody = if (anomalous) {
            linkTracker.reset()
            collectPlainTextFallback(walkRoot, linkTracker)
        } else {
            structuralText
        }

        return ExtractedWebContent.Success(
            title = finalTitle,
            text = finalBody.ifEmpty { "(Empty page)" },
            links = linkTracker.links(),
        )
    }

    private fun extractTitle(doc: WebDomElement): String? {
        val head = doc.findFirst("head")
        val titleEl = head?.findFirst("title") ?: doc.findFirst("title")
        val fromTitleTag = titleEl?.let { cleanSingleLine(it.collectVisibleText(), MAX_TITLE_CHARS) }
            ?.takeIf { it.isNotEmpty() }
        if (fromTitleTag != null) return fromTitleTag

        val metaNodes = (head ?: doc).findAll("meta")
        for (meta in metaNodes) {
            val prop = (meta.attr("property") ?: meta.attr("name"))?.lowercase().orEmpty()
            if (prop == "og:title" || prop == "twitter:title") {
                val content = meta.attr("content")?.let { cleanSingleLine(it, MAX_TITLE_CHARS) }
                if (!content.isNullOrEmpty()) return content
            }
        }
        return null
    }

    private fun extractFirstH1(root: WebDomElement): String? {
        val h1 = root.findFirst("h1") ?: return null
        return cleanSingleLine(h1.collectVisibleText(), MAX_TITLE_CHARS).takeIf { it.isNotEmpty() }
    }

    private fun extractBaseUrl(doc: WebDomElement, pageUrl: WebUrl?): WebUrl? {
        if (pageUrl == null) return null
        val baseEl = doc.findFirst("base") ?: return null
        val href = baseEl.attr("href")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return WebUrl.resolveReference(pageUrl, href, ignoreSamePageFragment = false)
    }

    private fun pruneNoise(root: WebDomElement) {
        val stack = ArrayDeque<WebDomElement>()
        stack.addLast(root)
        while (stack.isNotEmpty()) {
            val el = stack.removeLast()
            val iter = el.children.iterator()
            while (iter.hasNext()) {
                val child = iter.next()
                if (child is WebDomElement) {
                    if (shouldStripElement(child)) {
                        iter.remove()
                    } else {
                        stack.addLast(child)
                    }
                }
            }
        }
    }

    internal fun shouldStripTagAndAttrs(tag: String, attrs: Map<String, String>): Boolean {
        if (tag in STRIPPED_NOISE_TAGS) return true
        if (tag == "input" && attrs["type"]?.equals("hidden", ignoreCase = true) == true) {
            return true
        }
        val topStructural = tag == "html" || tag == "body" || tag == "main"
        if (!topStructural) {
            if (attrs.containsKey("hidden") && !attrs["hidden"].equals("false", ignoreCase = true)) {
                return true
            }
            if (attrs["aria-hidden"]?.trim().equals("true", ignoreCase = true)) {
                return true
            }
        }
        return false
    }

    private fun shouldStripElement(el: WebDomElement): Boolean =
        shouldStripTagAndAttrs(el.tag, el.attrs)

    private class FallbackFrame(
        val element: WebDomElement,
        val isBlock: Boolean,
        val linkHref: String?,
        val anchorStart: Int,
        var nextChildIndex: Int = 0,
    )

    private fun collectPlainTextFallback(root: WebDomElement, links: LinkTracker): String {
        val sb = StringBuilder()
        val stack = ArrayDeque<FallbackFrame>()

        fun pushElement(el: WebDomElement) {
            if (sb.length >= MAX_EXTRACTED_CHARS) return
            if (el.tag == "br") {
                sb.append('\n')
                return
            }
            val isBlock = el.tag in BLOCK_TAGS
            if (isBlock && sb.isNotEmpty() && sb.last() != '\n') sb.append('\n')
            val linkHref = if (el.tag == "a") el.attr("href") else null
            stack.addLast(
                FallbackFrame(
                    element = el,
                    isBlock = isBlock,
                    linkHref = linkHref,
                    anchorStart = sb.length,
                ),
            )
        }

        pushElement(root)
        while (stack.isNotEmpty()) {
            val frame = stack.last()
            if (sb.length < MAX_EXTRACTED_CHARS && frame.nextChildIndex < frame.element.children.size) {
                when (val child = frame.element.children[frame.nextChildIndex++]) {
                    is WebDomText -> {
                        val cleaned = sanitizeOutputChars(child.text, preserveNewlines = false)
                        val remaining = (MAX_EXTRACTED_CHARS - sb.length).coerceAtLeast(0)
                        if (cleaned.length <= remaining) sb.append(cleaned) else sb.append(cleaned, 0, remaining)
                    }
                    is WebDomElement -> pushElement(child)
                }
            } else {
                stack.removeLast()
                if (frame.element.tag == "a" && frame.anchorStart <= sb.length) {
                    val anchor = collapseInlineSpaces(sb.substring(frame.anchorStart))
                    val num = if (anchor.isNotEmpty()) links.register(frame.linkHref, anchor) else null
                    if (num != null) {
                        sb.setLength(frame.anchorStart)
                        sb.append('[').append(anchor).append("][").append(num).append(']')
                    }
                }
                if (frame.isBlock && sb.isNotEmpty() && sb.last() != '\n') sb.append('\n')
            }
        }
        return normalizeFinalMarkdown(capOutputLength(sb.toString()))
    }

    private class LinkTracker(private val baseUrl: WebUrl?) {
        private val indexByKey = LinkedHashMap<String, Int>()
        private val entries = ArrayList<ExtractedWebLink>()

        fun register(rawHref: String?, anchorText: String): Int? {
            val base = baseUrl ?: return null
            val href = rawHref?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val resolved = WebUrl.resolveReference(base, href, ignoreSamePageFragment = true) ?: return null
            val existing = indexByKey[resolved.provenanceKey]
            if (existing != null) return existing
            if (entries.size >= MAX_LINKS_PER_PAGE) return null
            val num = entries.size + 1
            indexByKey[resolved.provenanceKey] = num
            val cleanAnchor = cleanSingleLine(anchorText, MAX_ALT_CHARS).ifEmpty { resolved.displayAddress }
            entries += ExtractedWebLink(number = num, anchor = cleanAnchor, url = resolved.url)
            return num
        }

        fun reset() {
            indexByKey.clear()
            entries.clear()
        }

        fun links(): List<ExtractedWebLink> = entries.toList()
    }

    private class RenderBudget(var remainingChars: Int = MAX_EXTRACTED_CHARS) {
        val exhausted: Boolean
            get() = remainingChars <= 0

        fun consume(count: Int) {
            if (count > 0) {
                remainingChars = (remainingChars - count).coerceAtLeast(0)
            }
        }
    }

    private class HtmlRenderer(
        private val links: LinkTracker,
        private val inHeading: Boolean = false,
        private val budget: RenderBudget = RenderBudget(),
        private var listDepth: Int = 0,
        private var blockquoteDepth: Int = 0,
        private var boldDepth: Int = 0,
        private var italicDepth: Int = 0,
        private var quoteDepth: Int = 0,
        private var renderDepth: Int = 0,
    ) {
        private val out = StringBuilder()

        fun renderRoot(root: WebDomElement): String {
            renderChildren(root)
            return normalizeFinalMarkdown(capOutputLength(out.toString()))
        }

        private fun createChildRenderer(
            forHeading: Boolean = inHeading,
            nextBlockquoteDepth: Int = blockquoteDepth,
            addBold: Int = 0,
            addItalic: Int = 0,
            addQuote: Int = 0,
        ): HtmlRenderer = HtmlRenderer(
            links = links,
            inHeading = forHeading,
            budget = budget,
            listDepth = listDepth,
            blockquoteDepth = nextBlockquoteDepth,
            boldDepth = boldDepth + addBold,
            italicDepth = italicDepth + addItalic,
            quoteDepth = quoteDepth + addQuote,
            renderDepth = renderDepth + 1,
        )

        private fun isOutputFull(): Boolean =
            budget.exhausted || out.length >= MAX_EXTRACTED_CHARS

        private fun renderChildren(parent: WebDomElement) {
            if (renderDepth > MAX_RENDER_DEPTH || isOutputFull()) return
            renderDepth++
            try {
                for (child in parent.children) {
                    if (isOutputFull()) break
                    renderNode(child)
                }
            } finally {
                renderDepth--
            }
        }

        private fun renderNode(node: WebDomNode) {
            if (isOutputFull()) return
            when (node) {
                is WebDomText -> appendInlineText(node.text)
                is WebDomElement -> renderElement(node)
            }
        }

        private fun renderElement(el: WebDomElement) {
            if (isOutputFull()) return
            when (el.tag) {
                "h1", "h2", "h3", "h4", "h5", "h6" -> {
                    val level = el.tag[1] - '0'
                    val text = renderInlineFragment(el, forHeading = true)
                    if (text.isNotEmpty()) {
                        ensureBlankLine()
                        val start = out.length
                        out.append("#".repeat(level)).append(' ').append(text)
                        budget.consume(out.length - start)
                        ensureBlankLine()
                    }
                }
                "p", "article", "section", "main", "header", "footer", "nav", "aside",
                "figure", "figcaption", "fieldset", "form", "address", "hgroup",
                -> {
                    ensureParagraphBreak()
                    renderChildren(el)
                    ensureParagraphBreak()
                }
                "div", "details", "summary" -> {
                    ensureLineBreak()
                    renderChildren(el)
                    ensureLineBreak()
                }
                "br" -> {
                    trimTrailingSpacesOnLine()
                    out.append('\n')
                    budget.consume(1)
                }
                "hr" -> {
                    ensureBlankLine()
                    out.append("---")
                    budget.consume(3)
                    ensureBlankLine()
                }
                "blockquote" -> {
                    ensureBlankLine()
                    if (blockquoteDepth >= MAX_BLOCKQUOTE_DEPTH) {
                        renderChildren(el)
                    } else {
                        val inner = createChildRenderer(nextBlockquoteDepth = blockquoteDepth + 1)
                        val quoted = inner.renderRoot(el)
                        if (quoted.isNotEmpty()) {
                            appendBlockquoteLines(quoted)
                        }
                    }
                    ensureBlankLine()
                }
                "pre" -> renderPre(el)
                "code" -> {
                    val codeText = sanitizeOutputChars(el.collectRawText(), preserveNewlines = false)
                        .replace('\n', ' ')
                        .trim()
                    if (codeText.isNotEmpty()) {
                        ensureWordBoundaryBeforeInline()
                        val fence = if ('`' in codeText) "``" else "`"
                        val pad = if (codeText.startsWith('`') || codeText.endsWith('`')) " " else ""
                        val start = out.length
                        out.append(fence).append(pad).append(codeText).append(pad).append(fence)
                        budget.consume(out.length - start)
                    }
                }
                "ul", "menu" -> renderList(el, ordered = false)
                "ol" -> renderList(el, ordered = true)
                "li" -> {
                    // Stray <li> outside <ul>/<ol>.
                    ensureLineBreak()
                    out.append("- ")
                    budget.consume(2)
                    renderChildren(el)
                    ensureLineBreak()
                }
                "dl" -> {
                    ensureBlankLine()
                    renderChildren(el)
                    ensureBlankLine()
                }
                "dt" -> {
                    val term = renderInlineFragment(el)
                    if (term.isNotEmpty()) {
                        ensureParagraphBreak()
                        val start = out.length
                        if (term.startsWith("**") && term.endsWith("**")) {
                            out.append(term)
                        } else {
                            out.append("**").append(term).append("**")
                        }
                        budget.consume(out.length - start)
                        ensureLineBreak()
                    }
                }
                "dd" -> {
                    ensureLineBreak()
                    val startLen = out.length
                    out.append(": ")
                    renderChildren(el)
                    if (out.length == startLen + 2) {
                        out.setLength(startLen)
                    } else {
                        budget.consume(2)
                    }
                    ensureLineBreak()
                }
                "table" -> renderTable(el)
                "a" -> renderLink(el)
                "img" -> {
                    val alt = el.attr("alt")?.let { cleanSingleLine(it, MAX_ALT_CHARS) }.orEmpty()
                    if (alt.isNotEmpty()) {
                        ensureWordBoundaryBeforeInline()
                        val start = out.length
                        out.append("[image: ").append(alt).append(']')
                        budget.consume(out.length - start)
                    }
                }
                "input" -> {
                    val type = el.attr("type")?.lowercase()
                    if (type == "checkbox" || type == "radio") {
                        ensureWordBoundaryBeforeInline()
                        out.append(if (el.hasAttr("checked")) "[x] " else "[ ] ")
                        budget.consume(4)
                    }
                }
                "b", "strong" -> if (inHeading || boldDepth > 0) {
                    renderChildren(el)
                } else {
                    renderInlineWrapper(el, "**", addBold = 1)
                }
                "i", "em" -> if (inHeading || italicDepth > 0) {
                    renderChildren(el)
                } else {
                    renderInlineWrapper(el, "*", addItalic = 1)
                }
                "button" -> {
                    if (out.isNotEmpty() && !out.last().isWhitespace()) out.append(' ')
                    renderChildren(el)
                    if (out.isNotEmpty() && !out.last().isWhitespace()) out.append(' ')
                }
                "q" -> if (quoteDepth > 0) {
                    renderChildren(el)
                } else {
                    renderInlineWrapper(el, "\"", addQuote = 1)
                }
                else -> renderChildren(el)
            }
        }

        private fun appendBlockquoteLines(quoted: String) {
            var cursor = 0
            val len = quoted.length
            var firstLine = true
            while (cursor <= len && out.length < MAX_EXTRACTED_CHARS) {
                val nl = quoted.indexOf('\n', cursor)
                val end = if (nl < 0) len else nl
                if (!firstLine) {
                    out.append('\n')
                }
                firstLine = false
                if (end == cursor) {
                    out.append('>')
                    budget.consume(1)
                } else {
                    out.append("> ")
                    val remaining = (MAX_EXTRACTED_CHARS - out.length).coerceAtLeast(0)
                    val sliceLen = (end - cursor).coerceAtMost(remaining)
                    out.append(quoted, cursor, cursor + sliceLen)
                    budget.consume(2)
                }
                if (nl < 0) break
                cursor = nl + 1
            }
        }

        private fun renderInlineWrapper(
            el: WebDomElement,
            marker: String,
            addBold: Int = 0,
            addItalic: Int = 0,
            addQuote: Int = 0,
        ) {
            if (el.hasBlockDescendant()) {
                renderChildren(el)
                return
            }
            val sub = createChildRenderer(addBold = addBold, addItalic = addItalic, addQuote = addQuote)
            sub.renderChildren(el)
            val inner = collapseInlineSpaces(sub.out.toString())
            if (inner.isEmpty()) return
            ensureWordBoundaryBeforeInline()
            out.append(marker).append(inner).append(marker)
            budget.consume(marker.length * 2)
        }

        private fun renderPre(pre: WebDomElement) {
            val hasCodeChild = pre.children.any { it is WebDomElement && it.tag == "code" }
            if (!hasCodeChild && pre.hasDescendantTag("a")) {
                // Directory index listing (such as Apache/nginx <pre><a href="...">): preserve lines AND link numbers.
                ensureBlankLine()
                for (child in pre.children) {
                    renderPreListingNode(child)
                }
                ensureBlankLine()
                return
            }
            val lang = detectCodeLanguage(pre)
            val rawCode = sanitizeOutputChars(pre.collectRawText(), preserveNewlines = true)
                .trim('\r', '\n')
            if (rawCode.isEmpty()) return
            val fence = if ("```" in rawCode) "````" else "```"
            ensureBlankLine()
            val start = out.length
            out.append(fence)
            if (lang != null) out.append(lang)
            val remaining = (MAX_EXTRACTED_CHARS - out.length - fence.length - 2).coerceAtLeast(0)
            val slice = if (rawCode.length <= remaining) rawCode else rawCode.substring(0, remaining)
            out.append('\n').append(slice).append('\n').append(fence)
            budget.consume(out.length - start)
            ensureBlankLine()
        }

        private fun renderPreListingNode(node: WebDomNode) {
            val stack = ArrayDeque<WebDomNode>()
            stack.addLast(node)
            while (stack.isNotEmpty() && !isOutputFull()) {
                when (val current = stack.removeLast()) {
                    is WebDomText -> {
                        val cleaned = sanitizeOutputChars(current.text, preserveNewlines = true)
                        val start = out.length
                        val remaining = (MAX_EXTRACTED_CHARS - out.length).coerceAtLeast(0)
                        if (cleaned.length <= remaining) out.append(cleaned) else out.append(cleaned, 0, remaining)
                        budget.consume(out.length - start)
                    }
                    is WebDomElement -> if (current.tag == "a") {
                        val anchor = cleanSingleLine(current.collectVisibleText(), MAX_ALT_CHARS)
                        val num = if (anchor.isNotEmpty()) links.register(current.attr("href"), anchor) else null
                        val start = out.length
                        if (num != null) {
                            out.append('[').append(anchor).append("][").append(num).append(']')
                        } else {
                            out.append(anchor)
                        }
                        budget.consume(out.length - start)
                    } else {
                        for (idx in current.children.lastIndex downTo 0) {
                            stack.addLast(current.children[idx])
                        }
                    }
                }
            }
        }

        private fun detectCodeLanguage(pre: WebDomElement): String? {
            for (candidate in listOfNotNull(pre, pre.findFirst("code"))) {
                val cls = candidate.attr("class").orEmpty()
                val match = CODE_LANG_RE.find(cls)
                if (match != null) return match.groupValues[1].lowercase()
            }
            return null
        }

        private fun renderList(listEl: WebDomElement, ordered: Boolean) {
            if (listDepth == 0) ensureParagraphBreak() else ensureLineBreak()
            var index = listEl.attr("start")?.trim()?.toIntOrNull() ?: 1
            for (child in listEl.children) {
                if (isOutputFull()) break
                when (child) {
                    is WebDomElement -> if (child.tag == "li") {
                        ensureLineBreak()
                        val indent = "  ".repeat(listDepth.coerceAtMost(MAX_LIST_INDENT_DEPTH))
                        val prefix = if (ordered) "${index++}. " else "- "
                        val itemStart = out.length
                        out.append(indent).append(prefix)
                        budget.consume(indent.length + prefix.length)
                        val prefixEnd = out.length
                        listDepth++
                        renderListItemChildren(child)
                        listDepth--
                        // Drop empty bullet items that contained only stripped hidden icons/whitespace.
                        if (out.substring(prefixEnd).isBlank()) {
                            out.setLength(itemStart)
                        }
                    } else if (child.tag == "ul" || child.tag == "ol" || child.tag == "menu") {
                        listDepth++
                        renderElement(child)
                        listDepth--
                    } else {
                        renderElement(child)
                    }
                    is WebDomText -> if (child.text.isNotBlank()) appendInlineText(child.text)
                }
            }
            if (listDepth == 0) ensureParagraphBreak() else ensureLineBreak()
        }

        private fun renderListItemChildren(li: WebDomElement) {
            for (child in li.children) {
                if (isOutputFull()) break
                if (child is WebDomElement && (child.tag == "p" || child.tag == "div")) {
                    if (out.isNotEmpty() && !out.endsWith(' ') && !out.endsWith('\n')) {
                        ensureLineBreak()
                        val indent = "  ".repeat(listDepth.coerceAtMost(MAX_LIST_INDENT_DEPTH))
                        out.append(indent)
                        budget.consume(indent.length)
                    }
                    renderChildren(child)
                } else {
                    renderNode(child)
                }
            }
        }

        private fun renderTable(table: WebDomElement) {
            ensureParagraphBreak()
            val caption = table.children.firstOrNull { it is WebDomElement && it.tag == "caption" } as? WebDomElement
            if (caption != null) {
                val capText = renderInlineFragment(caption)
                if (capText.isNotEmpty()) {
                    out.append("**").append(capText).append("**")
                    ensureLineBreak()
                }
            }
            val rows = ArrayList<WebDomElement>()
            collectTableRows(table, rows)
            if (rows.isEmpty()) {
                for (child in table.children) {
                    if (child !== caption) renderNode(child)
                }
                ensureParagraphBreak()
                return
            }
            for (row in rows) {
                renderTableRow(row)
            }
            ensureParagraphBreak()
        }

        private fun collectTableRows(parent: WebDomElement, rows: MutableList<WebDomElement>) {
            for (child in parent.children) {
                if (child !is WebDomElement) continue
                when (child.tag) {
                    "tr" -> rows += child
                    "thead", "tbody", "tfoot" -> collectTableRows(child, rows)
                }
            }
        }

        private fun renderTableRow(tr: WebDomElement) {
            val cells = tr.children.filterIsInstance<WebDomElement>().filter { it.tag == "td" || it.tag == "th" }
            if (cells.isEmpty()) {
                renderChildren(tr)
                return
            }
            val hasNestedBlocks = cells.any { cell ->
                cell.hasDescendantTag("table") ||
                    cell.hasDescendantTag("pre") ||
                    cell.hasDescendantTag("ul") ||
                    cell.hasDescendantTag("ol") ||
                    cell.hasHeadingDescendant()
            }
            if (hasNestedBlocks) {
                // Layout table row or rich multi-block cell row: emit each non-empty cell sequentially
                // in document order directly into the shared output buffer so nested layout tables
                // never trigger multi-pass subtree re-rendering or mangle code fences/comment trees.
                for (cell in cells) {
                    if (isOutputFull()) break
                    if (cell.children.isNotEmpty()) {
                        ensureLineBreak()
                        renderChildren(cell)
                        ensureLineBreak()
                    }
                }
            } else {
                val renderedCells = ArrayList<String>(cells.size)
                for (cell in cells) {
                    if (isOutputFull()) break
                    val cellText = renderInlineFragment(cell)
                    if (cellText.isNotEmpty()) renderedCells += cellText
                }
                if (renderedCells.isNotEmpty()) {
                    ensureLineBreak()
                    val joined = renderedCells.joinToString(" | ")
                    out.append(joined)
                    budget.consume(joined.length)
                    ensureLineBreak()
                }
            }
        }

        private fun renderLink(a: WebDomElement) {
            val href = a.attr("href")
            if (a.hasBlockDescendant()) {
                // HTML5 block-level card link (<a href="..."><h3>Title</h3><p>Desc</p></a>):
                // preserve inner heading/paragraph layout and attach [N] cleanly.
                val label = extractFallbackLinkLabel(a)
                    .ifEmpty { cleanSingleLine(a.collectVisibleText(), 80) }
                val num = if (label.isNotEmpty()) links.register(href, label) else null
                ensureLineBreak()
                val before = out.length
                renderChildren(a)
                if (num != null && out.length > before) {
                    trimTrailingNewlinesToAtMost(0)
                    out.append(" [").append(num).append(']')
                    ensureLineBreak()
                }
                return
            }

            val inlineText = renderInlineFragmentWithoutLinks(a)
            val anchor = inlineText.ifEmpty { extractFallbackLinkLabel(a) }
            if (anchor.isEmpty()) return
            val safeAnchor = anchor.replace('[', '(').replace(']', ')')
            val num = links.register(href, safeAnchor)
            if (out.endsWith(']')) out.append(' ')
            if (num != null) {
                out.append('[').append(safeAnchor).append("][").append(num).append(']')
            } else {
                out.append(anchor)
            }
        }

        private fun extractFallbackLinkLabel(a: WebDomElement): String {
            a.attr("aria-label")?.let { cleanSingleLine(it, MAX_ALT_CHARS) }?.takeIf { it.isNotEmpty() }?.let { return it }
            a.attr("title")?.let { cleanSingleLine(it, MAX_ALT_CHARS) }?.takeIf { it.isNotEmpty() }?.let { return it }
            val img = a.findFirst("img")
            img?.attr("alt")?.let { cleanSingleLine(it, MAX_ALT_CHARS) }?.takeIf { it.isNotEmpty() }?.let { return it }
            return ""
        }

        private fun renderInlineFragment(el: WebDomElement, forHeading: Boolean = inHeading): String {
            val sub = createChildRenderer(forHeading = forHeading)
            sub.renderChildren(el)
            return collapseInlineSpaces(sub.out.toString())
        }

        private fun renderInlineFragmentWithoutLinks(el: WebDomElement): String {
            val sb = StringBuilder()
            val stack = ArrayDeque<WebDomNode>()
            for (idx in el.children.lastIndex downTo 0) {
                stack.addLast(el.children[idx])
            }
            while (stack.isNotEmpty()) {
                when (val node = stack.removeLast()) {
                    is WebDomText -> sb.append(sanitizeOutputChars(node.text, preserveNewlines = false))
                    is WebDomElement -> when (node.tag) {
                        "code" -> {
                            val c = collapseInlineSpaces(node.collectRawText())
                            if (c.isNotEmpty()) sb.append('`').append(c).append('`')
                        }
                        "img" -> {
                            val alt = node.attr("alt")?.let { cleanSingleLine(it, MAX_ALT_CHARS) }.orEmpty()
                            if (alt.isNotEmpty()) {
                                if (sb.isNotEmpty() && !sb.last().isWhitespace()) sb.append(' ')
                                sb.append(alt)
                            }
                        }
                        "br" -> sb.append(' ')
                        else -> for (idx in node.children.lastIndex downTo 0) {
                            stack.addLast(node.children[idx])
                        }
                    }
                }
            }
            return collapseInlineSpaces(sb.toString())
        }

        private fun appendInlineText(raw: String) {
            if (raw.isEmpty() || isOutputFull()) return
            val cleaned = INLINE_WHITESPACE_RE.replace(sanitizeOutputChars(raw, preserveNewlines = false), " ")
            if (cleaned.isEmpty()) return
            if (cleaned == " ") {
                if (out.isNotEmpty() && out.last() != ' ' && out.last() != '\n') {
                    out.append(' ')
                    budget.consume(1)
                }
                return
            }
            val startsWithSpace = cleaned.startsWith(' ')
            val endsWithSpace = cleaned.endsWith(' ')
            val core = cleaned.trim(' ')
            if (core.isEmpty()) return
            val start = out.length
            if (startsWithSpace && out.isNotEmpty() && out.last() != ' ' && out.last() != '\n') {
                out.append(' ')
            }
            val remaining = (MAX_EXTRACTED_CHARS - out.length).coerceAtLeast(0)
            if (core.length <= remaining) {
                out.append(core)
                if (endsWithSpace && out.length < MAX_EXTRACTED_CHARS) {
                    out.append(' ')
                }
            } else {
                out.append(core, 0, remaining)
            }
            budget.consume(out.length - start)
        }

        private fun ensureWordBoundaryBeforeInline() {
            // Preserve whatever spacing the surrounding DOM text nodes provided without merging block endings.
            if (out.isNotEmpty() && out.last() == '\n') return
        }

        private fun trimTrailingSpacesOnLine() {
            while (out.isNotEmpty() && out.last() == ' ') {
                out.setLength(out.length - 1)
            }
        }

        private fun trimTrailingNewlinesToAtMost(maxNewlines: Int) {
            trimTrailingSpacesOnLine()
            var count = 0
            var idx = out.length - 1
            while (idx >= 0 && out[idx] == '\n') {
                count++
                idx--
            }
            if (count > maxNewlines) {
                out.setLength(out.length - (count - maxNewlines))
            }
        }

        private fun ensureLineBreak() {
            trimTrailingSpacesOnLine()
            if (out.isEmpty()) return
            if (out.last() != '\n') out.append('\n')
        }

        private fun ensureParagraphBreak() {
            ensureBlankLine()
        }

        private fun ensureBlankLine() {
            trimTrailingSpacesOnLine()
            if (out.isEmpty()) return
            var trailingNewlines = 0
            var i = out.length - 1
            while (i >= 0 && out[i] == '\n') {
                trailingNewlines++
                i--
            }
            while (trailingNewlines < 2) {
                out.append('\n')
                trailingNewlines++
            }
        }
    }

    private fun parseMediaType(contentTypeHeader: String?): String? {
        val raw = contentTypeHeader?.substringBefore(';')?.trim()?.lowercase()
        return raw?.takeIf { it.isNotEmpty() && '/' in it }
    }

    private fun decodeBytes(bytes: ByteArray, contentTypeHeader: String?): String {
        if (bytes.isEmpty()) return ""
        val declaredCharset = parseCharset(contentTypeHeader)
        if (declaredCharset != null) {
            return String(bytes, declaredCharset)
        }
        // Check UTF-8 / UTF-16 BOMs when no charset parameter was declared.
        if (bytes.size >= 3 &&
            (bytes[0].toInt() and 0xFF) == 0xEF &&
            (bytes[1].toInt() and 0xFF) == 0xBB &&
            (bytes[2].toInt() and 0xFF) == 0xBF
        ) {
            return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        }
        if (bytes.size >= 2) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            if (b0 == 0xFE && b1 == 0xFF) return String(bytes, Charsets.UTF_16BE)
            if (b0 == 0xFF && b1 == 0xFE) return String(bytes, Charsets.UTF_16LE)
        }
        return String(bytes, Charsets.UTF_8)
    }

    private fun parseCharset(contentTypeHeader: String?): Charset? {
        val header = contentTypeHeader ?: return null
        for (part in header.split(';').drop(1)) {
            val trimmed = part.trim()
            if (trimmed.startsWith("charset=", ignoreCase = true)) {
                val name = trimmed.substring(8).trim().trim('"', '\'')
                if (name.isNotEmpty()) {
                    return try {
                        Charset.forName(name)
                    } catch (_: Exception) {
                        null
                    }
                }
            }
        }
        return null
    }

    private fun looksLikeBinaryBytes(bytes: ByteArray): Boolean {
        if (bytes.isEmpty()) return false
        // Allow UTF-16 texts that start with a UTF-16 BOM.
        if (bytes.size >= 2) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            if ((b0 == 0xFE && b1 == 0xFF) || (b0 == 0xFF && b1 == 0xFE)) {
                return false
            }
        }
        val inspectLen = minOf(bytes.size, 8 * 1024)
        var suspiciousControls = 0
        for (i in 0 until inspectLen) {
            val b = bytes[i].toInt() and 0xFF
            if (b == 0x00) return true
            if (b < 0x09 || (b in 0x0E..0x1F && b != 0x1B)) {
                suspiciousControls++
            }
        }
        return inspectLen >= 32 && suspiciousControls * 10 > inspectLen
    }

    private fun looksLikeHtmlText(text: String): Boolean {
        val head = text.trimStart().take(512).lowercase()
        return head.startsWith("<!doctype html") ||
            head.startsWith("<html") ||
            head.startsWith("<?xml") && "<html" in head ||
            "<body" in head ||
            "<head" in head ||
            "<div" in head ||
            "<p>" in head ||
            "<h1" in head ||
            "<article" in head ||
            "<table" in head
    }

    private fun formatJsonSafely(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_JSON_PRETTY_CHARS) return raw
        return try {
            val parsed = PRETTY_JSON.parseToJsonElement(trimmed)
            PRETTY_JSON.encodeToString(JsonElement.serializer(), parsed)
        } catch (_: Exception) {
            raw
        }
    }

    private fun cleanDirectText(raw: String): String {
        if (raw.isEmpty()) return "(Empty page)"
        val cappedRaw = capOutputLength(raw)
        val sanitized = sanitizeOutputChars(cappedRaw, preserveNewlines = true)
        val normalizedNewlines = sanitized.replace("\r\n", "\n").replace('\r', '\n')
        val collapsed = capOutputLength(MULTI_BLANK_LINES_RE.replace(normalizedNewlines, "\n\n").trim())
        return collapsed.ifEmpty { "(Empty page)" }
    }

    private fun normalizeFinalMarkdown(raw: String): String {
        if (raw.isEmpty()) return ""
        val capped = capOutputLength(raw)
        val lines = capped.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val cleanedLines = lines.map { it.trimEnd(' ', '\t') }
        val joined = cleanedLines.joinToString("\n")
        return capOutputLength(MULTI_BLANK_LINES_RE.replace(joined, "\n\n").trim())
    }

    private fun capOutputLength(raw: String): String {
        if (raw.length <= MAX_EXTRACTED_CHARS) return raw
        var end = MAX_EXTRACTED_CHARS
        if (end > 0 && raw[end - 1].isHighSurrogate()) {
            end--
        }
        return raw.substring(0, end)
    }

    private fun collapseInlineSpaces(raw: String): String =
        INLINE_WHITESPACE_RE.replace(sanitizeOutputChars(raw, preserveNewlines = false), " ").trim()

    private fun cleanSingleLine(raw: String, maxChars: Int): String {
        val collapsed = collapseInlineSpaces(raw)
        return if (collapsed.length <= maxChars) collapsed else collapsed.substring(0, maxChars).trimEnd() + "..."
    }

    internal fun sanitizeOutputChars(raw: String, preserveNewlines: Boolean): String {
        if (raw.isEmpty()) return ""
        val out = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val cp = raw.codePointAt(i)
            i += Character.charCount(cp)
            when {
                cp == '\n'.code -> out.append(if (preserveNewlines) '\n' else ' ')
                cp == '\r'.code -> if (!preserveNewlines) out.append(' ') else out.append('\r')
                cp == '\t'.code -> out.append(if (preserveNewlines) "    " else " ")
                cp == 0x00A0 -> out.append(' ')
                isInvisibleOrControl(cp) -> Unit
                else -> out.appendCodePoint(cp)
            }
        }
        return out.toString()
    }

    private fun isInvisibleOrControl(cp: Int): Boolean {
        if (cp in 0x00..0x1F || cp in 0x7F..0x9F) return true
        // Soft hyphen, zero-width spaces and bidirectional override characters.
        if (cp == 0x00AD || cp in 0x200B..0x200F || cp in 0x202A..0x202E || cp in 0x2060..0x2069 || cp == 0xFEFF) {
            return true
        }
        val type = Character.getType(cp)
        return type == Character.CONTROL.toInt() ||
            type == Character.SURROGATE.toInt()
    }
}

internal sealed class WebDomNode

internal class WebDomText(initial: String) : WebDomNode() {
    private var single: String? = initial
    private var builder: StringBuilder? = null

    val text: String
        get() = single ?: checkNotNull(builder).toString().also { single = it }

    fun append(more: String) {
        if (more.isEmpty()) return
        val sb = builder ?: StringBuilder(checkNotNull(single).length + more.length + 16).also {
            it.append(single)
            builder = it
        }
        single = null
        sb.append(more)
    }
}

internal class WebDomElement(
    val tag: String,
    val attrs: MutableMap<String, String> = LinkedHashMap(),
) : WebDomNode() {
    val children: MutableList<WebDomNode> = ArrayList()
    var sawScript: Boolean = false

    fun attr(name: String): String? = attrs[name.lowercase()]

    fun hasAttr(name: String): Boolean = attrs.containsKey(name.lowercase())

    fun appendChild(child: WebDomNode) {
        children.add(child)
    }

    fun findFirst(targetTag: String): WebDomElement? {
        val stack = ArrayDeque<WebDomElement>()
        for (idx in children.lastIndex downTo 0) {
            val child = children[idx]
            if (child is WebDomElement) stack.addLast(child)
        }
        while (stack.isNotEmpty()) {
            val el = stack.removeLast()
            if (el.tag == targetTag) return el
            for (idx in el.children.lastIndex downTo 0) {
                val child = el.children[idx]
                if (child is WebDomElement) stack.addLast(child)
            }
        }
        return null
    }

    fun findAll(targetTag: String): List<WebDomElement> {
        val out = ArrayList<WebDomElement>()
        val stack = ArrayDeque<WebDomElement>()
        for (idx in children.lastIndex downTo 0) {
            val child = children[idx]
            if (child is WebDomElement) stack.addLast(child)
        }
        while (stack.isNotEmpty()) {
            val el = stack.removeLast()
            if (el.tag == targetTag) out += el
            for (idx in el.children.lastIndex downTo 0) {
                val child = el.children[idx]
                if (child is WebDomElement) stack.addLast(child)
            }
        }
        return out
    }

    fun hasDescendantTag(targetTag: String): Boolean = findFirst(targetTag) != null

    fun hasHeadingDescendant(): Boolean {
        val stack = ArrayDeque<WebDomElement>()
        for (idx in children.lastIndex downTo 0) {
            val child = children[idx]
            if (child is WebDomElement) stack.addLast(child)
        }
        while (stack.isNotEmpty()) {
            val el = stack.removeLast()
            if (el.tag.length == 2 && el.tag[0] == 'h' && el.tag[1] in '1'..'6') return true
            for (idx in el.children.lastIndex downTo 0) {
                val child = el.children[idx]
                if (child is WebDomElement) stack.addLast(child)
            }
        }
        return false
    }

    fun hasBlockDescendant(): Boolean {
        val stack = ArrayDeque<WebDomElement>()
        for (idx in children.lastIndex downTo 0) {
            val child = children[idx]
            if (child is WebDomElement) stack.addLast(child)
        }
        while (stack.isNotEmpty()) {
            val el = stack.removeLast()
            if (el.tag in BLOCK_LIKE_FOR_INLINE) return true
            for (idx in el.children.lastIndex downTo 0) {
                val child = el.children[idx]
                if (child is WebDomElement) stack.addLast(child)
            }
        }
        return false
    }

    private class VisibleTextFrame(
        val el: WebDomElement,
        val block: Boolean,
        var nextChildIndex: Int = 0,
    )

    fun collectVisibleText(): String {
        val sb = StringBuilder()
        val stack = ArrayDeque<VisibleTextFrame>()
        fun enter(el: WebDomElement) {
            val block = el.tag in BLOCK_LIKE_FOR_INLINE || el.tag == "br" || el.tag == "td" || el.tag == "th"
            if (block && sb.isNotEmpty() && !sb.last().isWhitespace()) sb.append(' ')
            stack.addLast(VisibleTextFrame(el, block))
        }
        enter(this)
        while (stack.isNotEmpty()) {
            val frame = stack.last()
            if (frame.nextChildIndex < frame.el.children.size) {
                when (val c = frame.el.children[frame.nextChildIndex++]) {
                    is WebDomText -> sb.append(c.text)
                    is WebDomElement -> enter(c)
                }
            } else {
                stack.removeLast()
                if (frame.block && sb.isNotEmpty() && !sb.last().isWhitespace()) sb.append(' ')
            }
        }
        return sb.toString()
    }

    fun collectRawText(): String {
        val sb = StringBuilder()
        val stack = ArrayDeque<WebDomNode>()
        stack.addLast(this)
        while (stack.isNotEmpty()) {
            when (val node = stack.removeLast()) {
                is WebDomText -> sb.append(node.text)
                is WebDomElement -> if (node.tag == "br") {
                    sb.append('\n')
                } else {
                    for (idx in node.children.lastIndex downTo 0) {
                        stack.addLast(node.children[idx])
                    }
                }
            }
        }
        return sb.toString()
    }

    private companion object {
        val BLOCK_LIKE_FOR_INLINE = setOf(
            "article", "aside", "blockquote", "div", "dl", "dt", "dd", "figcaption", "figure",
            "footer", "h1", "h2", "h3", "h4", "h5", "h6", "header", "hr", "li", "main", "nav",
            "ol", "p", "pre", "section", "table", "ul",
        )
    }
}

/**
 * Tolerant, dependency-free HTML5 parser tailored for wild web pages with unclosed tags, raw
 * `<script>`/`<style>` blocks, CDATA sections, SVG islands, and legacy character entities.
 */
internal object WebHtmlParser {

    internal const val MAX_DOM_DEPTH: Int = 256

    private val VOID_TAGS = setOf(
        "area", "base", "br", "col", "embed", "hr", "img", "input",
        "link", "meta", "param", "source", "track", "wbr",
    )
    private val RAW_TEXT_TAGS = setOf("script", "style", "textarea", "title")
    private val HEADING_TAGS = setOf("h1", "h2", "h3", "h4", "h5", "h6")
    private val CLOSES_OPEN_P = setOf(
        "address", "article", "aside", "blockquote", "details", "div", "dl",
        "fieldset", "figcaption", "figure", "footer", "form", "h1", "h2", "h3",
        "h4", "h5", "h6", "header", "hgroup", "hr", "main", "nav", "ol", "p",
        "pre", "section", "table", "ul",
    )
    private val P_SCOPE_BARRIERS = setOf(
        "applet", "body", "caption", "html", "marquee", "object", "table", "td", "template", "th",
    )
    private val LIST_CONTAINERS = setOf("ul", "ol", "menu")
    private val TABLE_SECTIONS = setOf("thead", "tbody", "tfoot")
    private val TABLE_CELLS = setOf("td", "th")
    private val OVERFLOW_BLOCK_BREAK_TAGS = CLOSES_OPEN_P + setOf("li", "tr", "dt", "dd")

    private class OverflowFrame(
        val tag: String,
        val discard: Boolean,
        val target: WebDomElement,
        var count: Int = 1,
    )

    private class OverflowTracker {
        private val frames = ArrayList<OverflowFrame>()
        private val tagCounts = HashMap<String, Int>()

        val isEmpty: Boolean
            get() = frames.isEmpty()

        val isDiscarding: Boolean
            get() = frames.lastOrNull()?.discard == true

        fun currentTargetOr(fallback: WebDomElement): WebDomElement =
            frames.lastOrNull()?.target ?: fallback

        fun countOf(tag: String): Int = tagCounts[tag] ?: 0

        fun push(tag: String, discard: Boolean, target: WebDomElement) {
            tagCounts[tag] = (tagCounts[tag] ?: 0) + 1
            val top = frames.lastOrNull()
            if (top != null && top.tag == tag && top.discard == discard && top.target === target) {
                top.count++
            } else {
                frames += OverflowFrame(tag = tag, discard = discard, target = target, count = 1)
            }
        }

        fun clear() {
            frames.clear()
            tagCounts.clear()
        }

        fun popMatching(
            closeName: String,
            barriers: Set<String>,
            maxLookbackFrames: Int = MAX_DOM_DEPTH,
        ): PopResult {
            val presentInOverflow = countOf(closeName) > 0
            val hasBarrierInOverflow = barriers.any { countOf(it) > 0 }
            if (!presentInOverflow && !hasBarrierInOverflow) {
                return PopResult.NotInOverflow
            }
            val minIdx = (frames.size - maxLookbackFrames).coerceAtLeast(0)
            for (ovIdx in frames.lastIndex downTo minIdx) {
                val frame = frames[ovIdx]
                if (frame.tag == closeName) {
                    while (frames.size - 1 > ovIdx) {
                        val removed = frames.removeAt(frames.lastIndex)
                        decrementCount(removed.tag, removed.count)
                    }
                    val matched = frames.last()
                    if (matched.count > 1) {
                        matched.count--
                    } else {
                        frames.removeAt(frames.lastIndex)
                    }
                    decrementCount(matched.tag, 1)
                    return PopResult.Popped(tag = closeName, discard = matched.discard)
                }
                if (frame.tag in barriers) {
                    return PopResult.Blocked
                }
            }
            return if (presentInOverflow || hasBarrierInOverflow) {
                PopResult.Blocked
            } else {
                PopResult.NotInOverflow
            }
        }

        private fun decrementCount(tag: String, delta: Int) {
            val next = (tagCounts[tag] ?: 0) - delta
            if (next <= 0) {
                tagCounts.remove(tag)
            } else {
                tagCounts[tag] = next
            }
        }

        sealed interface PopResult {
            data class Popped(val tag: String, val discard: Boolean) : PopResult
            data object Blocked : PopResult
            data object NotInOverflow : PopResult
        }
    }

    private class QuoteScanCache(private val s: String) {
        private var searchedFromDq: Int = -1
        private var nextDq: Int = -2
        private var searchedFromSq: Int = -1
        private var nextSq: Int = -2
        val failedClosePositions = HashSet<Int>()

        fun findClosingQuote(quote: Char, from: Int): Int = if (quote == '"') {
            if (searchedFromDq >= 0 && (
                    (nextDq == -1 && from >= searchedFromDq) ||
                        (nextDq >= 0 && from in searchedFromDq..nextDq)
                    )
            ) {
                nextDq
            } else if (searchedFromDq >= 0 && from < searchedFromDq) {
                val earlier = indexOfBefore(s, '"', from, searchedFromDq)
                searchedFromDq = from
                if (earlier >= 0) {
                    nextDq = earlier
                }
                nextDq
            } else {
                searchedFromDq = from
                nextDq = s.indexOf('"', from)
                nextDq
            }
        } else {
            if (searchedFromSq >= 0 && (
                    (nextSq == -1 && from >= searchedFromSq) ||
                        (nextSq >= 0 && from in searchedFromSq..nextSq)
                    )
            ) {
                nextSq
            } else if (searchedFromSq >= 0 && from < searchedFromSq) {
                val earlier = indexOfBefore(s, '\'', from, searchedFromSq)
                searchedFromSq = from
                if (earlier >= 0) {
                    nextSq = earlier
                }
                nextSq
            } else {
                searchedFromSq = from
                nextSq = s.indexOf('\'', from)
                nextSq
            }
        }

        private fun indexOfBefore(str: String, ch: Char, start: Int, limitExclusive: Int): Int {
            var idx = start
            val end = limitExclusive.coerceAtMost(str.length)
            while (idx < end) {
                if (str[idx] == ch) return idx
                idx++
            }
            return -1
        }
    }

    fun parse(html: String): WebDomElement {
        val root = WebDomElement("#document")
        val stack = ArrayList<WebDomElement>()
        val stackTagCounts = HashMap<String, Int>()
        val overflow = OverflowTracker()
        val quoteCache = QuoteScanCache(html)
        stack += root
        var i = 0
        val n = html.length

        fun pushStack(el: WebDomElement) {
            stack += el
            stackTagCounts[el.tag] = (stackTagCounts[el.tag] ?: 0) + 1
        }

        fun popStackTo(targetSize: Int) {
            while (stack.size > targetSize) {
                val removed = stack.removeAt(stack.lastIndex)
                val next = (stackTagCounts[removed.tag] ?: 0) - 1
                if (next <= 0) stackTagCounts.remove(removed.tag) else stackTagCounts[removed.tag] = next
            }
        }

        fun isDiscarding(): Boolean = overflow.isDiscarding

        fun currentTarget(): WebDomElement = overflow.currentTargetOr(stack.last())

        fun appendOverflowBreakIfNeeded(target: WebDomElement) {
            val lastChild = target.children.lastOrNull()
            if (lastChild != null && !(lastChild is WebDomElement && lastChild.tag == "br")) {
                target.appendChild(WebDomElement("br"))
            }
        }

        fun appendText(raw: String, decodeEntities: Boolean = true) {
            if (raw.isEmpty() || isDiscarding()) return
            val text = if (decodeEntities) WebHtmlEntities.decode(raw) else raw
            if (text.isEmpty()) return
            val top = currentTarget()
            val last = top.children.lastOrNull()
            if (last is WebDomText) {
                last.append(text)
            } else {
                top.appendChild(WebDomText(text))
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
            if (html.startsWith("<![CDATA[", lt, ignoreCase = true)) {
                val end = html.indexOf("]]>", lt + 9)
                if (end < 0) {
                    appendText(html.substring(lt + 9), decodeEntities = false)
                    break
                } else {
                    appendText(html.substring(lt + 9, end), decodeEntities = false)
                    i = end + 3
                    continue
                }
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
                val closeName = html.substring(lt + 2, closeEnd)
                    .trim()
                    .takeWhile { !it.isWhitespace() && it != '/' }
                    .lowercase()
                if (closeName.isNotEmpty() && closeName != "html" && closeName != "body") {
                    popMatchingTag(
                        stack = stack,
                        stackTagCounts = stackTagCounts,
                        popStackTo = ::popStackTo,
                        overflow = overflow,
                        closeName = closeName,
                        appendOverflowBreak = ::appendOverflowBreakIfNeeded,
                    )
                }
                i = closeEnd + 1
                continue
            }
            val openTag = parseOpenTag(html, lt, quoteCache)
            if (openTag == null) {
                appendText("<")
                i = lt + 1
                continue
            }
            i = openTag.nextIndex
            val tag = openTag.name
            if (tag == "script") {
                root.sawScript = true
            }
            if (overflow.isEmpty) {
                applyImplicitCloses(stack, ::popStackTo, tag)
            }
            if (overflow.isEmpty && stack.size < MAX_DOM_DEPTH) {
                val el = WebDomElement(tag, openTag.attrs)
                stack.last().appendChild(el)
                if (openTag.selfClosing || tag in VOID_TAGS) {
                    continue
                }
                if (tag in RAW_TEXT_TAGS) {
                    val closeSpan = indexOfRawClose(html, i, tag)
                    val decodeRaw = tag == "textarea" || tag == "title"
                    if (closeSpan == null) {
                        val raw = html.substring(i)
                        if (raw.isNotEmpty()) {
                            el.appendChild(WebDomText(if (decodeRaw) WebHtmlEntities.decode(raw) else raw))
                        }
                        break
                    } else {
                        val raw = html.substring(i, closeSpan.first)
                        if (raw.isNotEmpty()) {
                            el.appendChild(WebDomText(if (decodeRaw) WebHtmlEntities.decode(raw) else raw))
                        }
                        i = closeSpan.second
                        continue
                    }
                }
                pushStack(el)
            } else {
                val discard = isDiscarding() || WebHtmlExtractor.shouldStripTagAndAttrs(tag, openTag.attrs)
                val parentTarget = currentTarget()
                if (tag in RAW_TEXT_TAGS) {
                    val closeSpan = indexOfRawClose(html, i, tag)
                    val rawEnd = closeSpan?.first ?: n
                    if (!discard && rawEnd > i) {
                        val decodeRaw = tag == "textarea" || tag == "title"
                        val raw = html.substring(i, rawEnd)
                        val el = WebDomElement(tag, openTag.attrs)
                        el.appendChild(WebDomText(if (decodeRaw) WebHtmlEntities.decode(raw) else raw))
                        parentTarget.appendChild(el)
                    }
                    if (closeSpan == null) break
                    i = closeSpan.second
                    continue
                }
                if (openTag.selfClosing || tag in VOID_TAGS) {
                    if (!discard) {
                        parentTarget.appendChild(WebDomElement(tag, openTag.attrs))
                    }
                    continue
                }
                if (discard) {
                    overflow.push(tag = tag, discard = true, target = parentTarget)
                } else {
                    val nextTarget = if (parentTarget === stack.last() &&
                        (tag == "a" || tag == "code" || tag in HEADING_TAGS)
                    ) {
                        WebDomElement(tag, openTag.attrs).also { parentTarget.appendChild(it) }
                    } else {
                        if (tag in OVERFLOW_BLOCK_BREAK_TAGS) {
                            appendOverflowBreakIfNeeded(parentTarget)
                        }
                        parentTarget
                    }
                    overflow.push(tag = tag, discard = false, target = nextTarget)
                }
            }
        }
        return root
    }

    private class ParsedOpenTag(
        val name: String,
        val attrs: MutableMap<String, String>,
        val selfClosing: Boolean,
        val nextIndex: Int,
    )

    private fun parseOpenTag(s: String, lt: Int, quoteCache: QuoteScanCache): ParsedOpenTag? {
        val n = s.length
        var p = lt + 1
        if (p >= n || !isTagNameStart(s[p])) return null
        val nameStart = p
        while (p < n && isTagNameChar(s[p])) p++
        val name = s.substring(nameStart, p).lowercase()
        val attrs = LinkedHashMap<String, String>()
        var firstClosedQuote = -1
        var extraClosedQuotes: MutableList<Int>? = null

        fun recordClosedQuote(idx: Int) {
            if (firstClosedQuote < 0) {
                firstClosedQuote = idx
            } else {
                val list = extraClosedQuotes ?: ArrayList<Int>(4).also { extraClosedQuotes = it }
                list += idx
            }
        }

        fun fail(): ParsedOpenTag? {
            if (firstClosedQuote >= 0) {
                quoteCache.failedClosePositions += firstClosedQuote
                extraClosedQuotes?.let { quoteCache.failedClosePositions.addAll(it) }
            }
            return null
        }

        while (p < n) {
            while (p < n && s[p].isWhitespace()) p++
            if (p >= n || s[p] == '<') return fail()
            if (s[p] == '>') {
                return ParsedOpenTag(name, attrs, selfClosing = false, nextIndex = p + 1)
            }
            if (s[p] == '/' && p + 1 < n && s[p + 1] == '>') {
                return ParsedOpenTag(name, attrs, selfClosing = true, nextIndex = p + 2)
            }
            if (s[p] == '/') {
                p++
                continue
            }
            val attrStart = p
            while (p < n && !s[p].isWhitespace() && s[p] != '=' && s[p] != '>' && s[p] != '/' && s[p] != '<') p++
            if (p < n && s[p] == '<') return fail()
            if (p == attrStart) {
                p++
                continue
            }
            val attrName = s.substring(attrStart, p).lowercase()
            while (p < n && s[p].isWhitespace()) p++
            if (p < n && s[p] == '<') return fail()
            var attrValue = ""
            if (p < n && s[p] == '=') {
                p++
                while (p < n && s[p].isWhitespace()) p++
                if (p >= n || s[p] == '<') return fail()
                if (s[p] == '"' || s[p] == '\'') {
                    val quote = s[p++]
                    val closeIdx = quoteCache.findClosingQuote(quote, p)
                    if (closeIdx < 0 || closeIdx in quoteCache.failedClosePositions) return fail()
                    attrValue = WebHtmlEntities.decode(s.substring(p, closeIdx))
                    recordClosedQuote(closeIdx)
                    p = closeIdx + 1
                } else {
                    val valStart = p
                    while (p < n && !s[p].isWhitespace() && s[p] != '>' && s[p] != '<') p++
                    if (p < n && s[p] == '<') return fail()
                    attrValue = WebHtmlEntities.decode(s.substring(valStart, p))
                }
            }
            if (attrName !in attrs) {
                attrs[attrName] = attrValue
            }
        }
        return fail()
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

    private fun applyImplicitCloses(
        stack: List<WebDomElement>,
        popStackTo: (Int) -> Unit,
        newTag: String,
    ) {
        if (newTag in CLOSES_OPEN_P) {
            closeInScope(stack, popStackTo, setOf("p") + HEADING_TAGS, P_SCOPE_BARRIERS)
        }
        if (newTag in HEADING_TAGS && stack.last().tag in HEADING_TAGS) {
            popStackTo(stack.lastIndex)
        }
        when (newTag) {
            "li" -> closeInScope(stack, popStackTo, setOf("li"), LIST_CONTAINERS + P_SCOPE_BARRIERS)
            "dt", "dd" -> closeInScope(stack, popStackTo, setOf("dt", "dd"), setOf("dl") + P_SCOPE_BARRIERS)
            "option" -> closeInScope(stack, popStackTo, setOf("option"), setOf("select", "datalist"))
            "optgroup" -> closeInScope(stack, popStackTo, setOf("option", "optgroup"), setOf("select"))
            "td", "th" -> closeInScope(stack, popStackTo, TABLE_CELLS, setOf("tr", "table") + TABLE_SECTIONS)
            "tr" -> {
                closeInScope(stack, popStackTo, TABLE_CELLS, setOf("tr", "table") + TABLE_SECTIONS)
                closeInScope(stack, popStackTo, setOf("tr"), setOf("table") + TABLE_SECTIONS)
            }
            in TABLE_SECTIONS -> {
                closeInScope(stack, popStackTo, TABLE_CELLS, setOf("tr", "table") + TABLE_SECTIONS)
                closeInScope(stack, popStackTo, setOf("tr"), setOf("table") + TABLE_SECTIONS)
                closeInScope(stack, popStackTo, TABLE_SECTIONS, setOf("table"))
            }
        }
    }

    private fun closeInScope(
        stack: List<WebDomElement>,
        popStackTo: (Int) -> Unit,
        targets: Set<String>,
        barriers: Set<String>,
    ) {
        for (idx in stack.lastIndex downTo 1) {
            val tag = stack[idx].tag
            if (tag in targets) {
                popStackTo(idx)
                return
            }
            if (tag in barriers) return
        }
    }

    private fun popMatchingTag(
        stack: List<WebDomElement>,
        stackTagCounts: Map<String, Int>,
        popStackTo: (Int) -> Unit,
        overflow: OverflowTracker,
        closeName: String,
        appendOverflowBreak: (WebDomElement) -> Unit,
    ) {
        val barriers = when (closeName) {
            "td", "th", "tr", in TABLE_SECTIONS -> setOf("table", "body", "html")
            "li" -> setOf("table", "body", "html")
            else -> setOf("body", "html")
        }
        when (val ovRes = overflow.popMatching(closeName, barriers)) {
            is OverflowTracker.PopResult.Popped -> {
                if (!ovRes.discard && ovRes.tag in OVERFLOW_BLOCK_BREAK_TAGS) {
                    appendOverflowBreak(overflow.currentTargetOr(stack.last()))
                }
                return
            }
            OverflowTracker.PopResult.Blocked -> return
            OverflowTracker.PopResult.NotInOverflow -> Unit
        }
        if ((stackTagCounts[closeName] ?: 0) <= 0) return
        for (idx in stack.lastIndex downTo 1) {
            val tag = stack[idx].tag
            if (tag == closeName) {
                overflow.clear()
                popStackTo(idx)
                return
            }
            if (tag in barriers) return
        }
    }

    private fun isTagNameStart(c: Char): Boolean = c in 'a'..'z' || c in 'A'..'Z'
    private fun isTagNameChar(c: Char): Boolean = isTagNameStart(c) || c in '0'..'9' || c == '-' || c == ':' || c == '_'
}

/** Decodes numeric (`&#...;`, `&#x...;`, including Windows-1252 remappings) and named HTML5 entities. */
internal object WebHtmlEntities {

    private val ENTITY_RE = Regex("&(#x[0-9a-fA-F]{1,6}|#[0-9]{1,7}|[a-zA-Z][a-zA-Z0-9]{1,31});?")

    fun decode(input: String): String {
        if ('&' !in input) return input
        return ENTITY_RE.replace(input) { match ->
            val full = match.value
            val hasSemi = full.endsWith(";")
            val body = match.groupValues[1]
            if (body.startsWith("#x") || body.startsWith("#X")) {
                codePointToString(body.substring(2).toIntOrNull(16)) ?: full
            } else if (body.startsWith("#")) {
                codePointToString(body.substring(1).toIntOrNull(10)) ?: full
            } else {
                val mapped = NAMED[body]
                if (mapped != null && (hasSemi || body in LEGACY_NO_SEMICOLON)) mapped else full
            }
        }
    }

    private fun codePointToString(cp: Int?): String? {
        if (cp == null || cp < 0 || cp > 0x10FFFF || cp in 0xD800..0xDFFF) return null
        if (cp == 0) return ""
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
        "amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'",
        "nbsp" to "\u00A0", "ensp" to "\u2002", "emsp" to "\u2003", "thinsp" to "\u2009",
        "hairsp" to "\u200A", "ndash" to "\u2013", "mdash" to "\u2014", "horbar" to "\u2015",
        "minus" to "\u2212", "lsquo" to "\u2018", "rsquo" to "\u2019", "sbquo" to "\u201A",
        "ldquo" to "\u201C", "rdquo" to "\u201D", "bdquo" to "\u201E", "laquo" to "\u00AB",
        "raquo" to "\u00BB", "lsaquo" to "\u2039", "rsaquo" to "\u203A", "hellip" to "\u2026",
        "bull" to "\u2022", "middot" to "\u00B7", "sdot" to "\u22C5", "dagger" to "\u2020",
        "Dagger" to "\u2021", "permil" to "\u2030", "prime" to "\u2032", "Prime" to "\u2033",
        "sect" to "\u00A7", "para" to "\u00B6", "copy" to "\u00A9", "reg" to "\u00AE",
        "trade" to "\u2122", "deg" to "\u00B0", "ordm" to "\u00BA", "ordf" to "\u00AA",
        "iexcl" to "\u00A1", "iquest" to "\u00BF", "micro" to "\u00B5", "cent" to "\u00A2",
        "pound" to "\u00A3", "yen" to "\u00A5", "euro" to "\u20AC", "curren" to "\u00A4",
        "sup1" to "\u00B9", "sup2" to "\u00B2", "sup3" to "\u00B3", "frac14" to "\u00BC",
        "frac12" to "\u00BD", "frac34" to "\u00BE", "frasl" to "\u2044", "times" to "\u00D7",
        "divide" to "\u00F7", "plusmn" to "\u00B1", "not" to "\u00AC", "ne" to "\u2260",
        "equiv" to "\u2261", "le" to "\u2264", "ge" to "\u2265", "approx" to "\u2248",
        "asymp" to "\u2248", "infin" to "\u221E", "radic" to "\u221A", "sum" to "\u2211",
        "prod" to "\u220F", "int" to "\u222B", "part" to "\u2202", "nabla" to "\u2207",
        "isin" to "\u2208", "notin" to "\u2209", "ni" to "\u220B", "empty" to "\u2205",
        "forall" to "\u2200", "exist" to "\u2203", "and" to "\u2227", "or" to "\u2228",
        "cap" to "\u2229", "cup" to "\u222A", "sub" to "\u2282", "sup" to "\u2283",
        "sube" to "\u2286", "supe" to "\u2287", "oplus" to "\u2295", "otimes" to "\u2297",
        "perp" to "\u22A5", "larr" to "\u2190", "uarr" to "\u2191", "rarr" to "\u2192",
        "darr" to "\u2193", "harr" to "\u2194", "crarr" to "\u21B5", "lArr" to "\u21D0",
        "uArr" to "\u21D1", "rArr" to "\u21D2", "dArr" to "\u21D3", "hArr" to "\u21D4",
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
        "omega" to "\u03C9", "Agrave" to "\u00C0", "Aacute" to "\u00C1", "Acirc" to "\u00C2",
        "Atilde" to "\u00C3", "Auml" to "\u00C4", "Aring" to "\u00C5", "AElig" to "\u00C6",
        "Ccedil" to "\u00C7", "Egrave" to "\u00C8", "Eacute" to "\u00C9", "Ecirc" to "\u00CA",
        "Euml" to "\u00CB", "Igrave" to "\u00CC", "Iacute" to "\u00CD", "Icirc" to "\u00CE",
        "Iuml" to "\u00CF", "ETH" to "\u00D0", "Ntilde" to "\u00D1", "Ograve" to "\u00D2",
        "Oacute" to "\u00D3", "Ocirc" to "\u00D4", "Otilde" to "\u00D5", "Ouml" to "\u00D6",
        "Oslash" to "\u00D8", "Ugrave" to "\u00D9", "Uacute" to "\u00DA", "Ucirc" to "\u00DB",
        "Uuml" to "\u00DC", "Yacute" to "\u00DD", "THORN" to "\u00DE", "szlig" to "\u00DF",
        "agrave" to "\u00E0", "aacute" to "\u00E1", "acirc" to "\u00E2", "atilde" to "\u00E3",
        "auml" to "\u00E4", "aring" to "\u00E5", "aelig" to "\u00E6", "ccedil" to "\u00E7",
        "egrave" to "\u00E8", "eacute" to "\u00E9", "ecirc" to "\u00EA", "euml" to "\u00EB",
        "igrave" to "\u00EC", "iacute" to "\u00CD".lowercase(), "icirc" to "\u00EE", "iuml" to "\u00EF",
        "eth" to "\u00F0", "ntilde" to "\u00F1", "ograve" to "\u00F2", "oacute" to "\u00F3",
        "ocirc" to "\u00F4", "otilde" to "\u00F5", "ouml" to "\u00F6", "oslash" to "\u00F8",
        "ugrave" to "\u00F9", "uacute" to "\u00FA", "ucirc" to "\u00FB", "uuml" to "\u00FC",
        "yacute" to "\u00FD", "thorn" to "\u00FE", "yuml" to "\u00FF", "OElig" to "\u0152",
        "oelig" to "\u0153", "Scaron" to "\u0160", "scaron" to "\u0161", "Yuml" to "\u0178",
    )
}
