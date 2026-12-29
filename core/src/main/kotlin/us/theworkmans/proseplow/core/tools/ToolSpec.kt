package us.theworkmans.proseplow.core.tools

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import us.theworkmans.proseplow.core.brave.BraveSearchTools
import us.theworkmans.proseplow.core.chat.WikiSource
import us.theworkmans.proseplow.core.prompt.PromptWhitespace
import us.theworkmans.proseplow.core.web.WebFetchTools
import us.theworkmans.proseplow.core.wikipedia.WikipediaUrl

/**
 * Which tool groups are turned on for one model. Every switch defaults to off: a model touches
 * neither the encrypted Markdown vault nor the network nor the calculator until the user turns the
 * corresponding switch on for that model.
 *
 * @property markdownFiles access to the shared encrypted Markdown file vault (`list_files`,
 *   `grep_files`, `read_file`, `write_file`, `edit_file`, `delete_file`).
 * @property wikipedia access to the configured Wikipedia endpoint (`wiki_search`, `wiki_grep`,
 *   `wiki_read`; and `save_article_to_local_storage` when [markdownFiles] is also enabled).
 * @property calculator access to the pure-Kotlin deterministic 34-digit decimal calculator
 *   (`calculate`).
 * @property braveSearch access to web search through the Brave Search API (`brave_search`),
 *   gated on a saved API key and mandatory outgoing query confirmation.
 * @property webFetch access to general web page fetching, chunked reading, in-page grepping and
 *   numbered `[Anchor][N]` link navigation (`web_fetch`, `web_read`, `web_grep`), gated on
 *   `Allowed domains` and URL provenance verification.
 * @property timers access to monotonic elapsed-time stopwatches (`stopwatch_start`,
 *   `stopwatch_read`, `stopwatch_stop`) and chat-scoped background countdown wakeup timers
 *   (`timer_set`, `timer_list`, `timer_cancel`).
 * @property schedules access to chat-scoped recurring background prompt schedules
 *   (`schedule_create`, `schedule_list`, `schedule_delete`).
 */
@Serializable
data class ModelTools(
    val markdownFiles: Boolean = false,
    val wikipedia: Boolean = false,
    val calculator: Boolean = false,
    val braveSearch: Boolean = false,
    val webFetch: Boolean = false,
    val timers: Boolean = false,
    val schedules: Boolean = false,
) {
    /** True when every switch is off, so nothing needs to be stored for the model. */
    val isDefault: Boolean get() = !markdownFiles && !wikipedia && !calculator && !braveSearch && !webFetch && !timers && !schedules

    /** True when at least one tool group is enabled. */
    val anyEnabled: Boolean get() = markdownFiles || wikipedia || calculator || braveSearch || webFetch || timers || schedules
}

/**
 * One parameter of a [ToolDefinition].
 *
 * @property name parameter identifier written inside `<parameter=name>...</parameter>`.
 * @property type JSON Schema primitive type (`"string"`, `"integer"`, `"boolean"`).
 * @property description one concise sentence telling the model what the parameter means.
 * @property required true when a call without this parameter is invalid.
 */
data class ToolParameter(
    val name: String,
    val type: String,
    val description: String,
    val required: Boolean = false,
)

/**
 * The schema of one function exposed to a tool-capable model.
 *
 * @property name function identifier written inside `<function=name>...</function>`.
 * @property description what the function does and what it returns.
 * @property parameters parameters accepted by the function, in declaration order.
 */
data class ToolDefinition(
    val name: String,
    val description: String,
    val parameters: List<ToolParameter> = emptyList(),
)

/**
 * One function call parsed from an assistant turn.
 *
 * @property name function identifier requested by the model.
 * @property arguments parameter values keyed by parameter name, with the template's single
 *   surrounding newline removed and internal newlines preserved verbatim.
 */
@Serializable
data class ToolCall(
    val name: String,
    val arguments: Map<String, String> = emptyMap(),
)

/**
 * What executing a [ToolCall] returned to the model and to the chat UI.
 *
 * @property output plain text placed inside `<tool_response>...</tool_response>` for the model.
 * @property summary short one-line description of what happened, for the chat transcript.
 * @property isError true when the call was rejected or failed; the model still sees [output] so
 *   that it can correct its call or answer without the tool.
 * @property sources verified Wikipedia articles read or grepped by this tool call, attached
 *   deterministically to the turn's assistant reply.
 * @property candidateSources verified Wikipedia or Brave web search hits returned by `wiki_search`
 *   or `brave_search`, available for resolving exact titles or URLs without trusting model-written
 *   URLs.
 */
data class ToolResult(
    val output: String,
    val summary: String,
    val isError: Boolean = false,
    val sources: List<WikiSource> = emptyList(),
    val candidateSources: List<WikiSource> = emptyList(),
)

/** Carries out tool calls for one turn of a conversation. */
interface ToolExecutor {
    /** The definitions of the tools currently enabled for this turn, in deterministic order. */
    val definitions: List<ToolDefinition>

    /** Executes [call] and returns its [ToolResult]. Never throws for bad model input or I/O errors. */
    suspend fun execute(call: ToolCall): ToolResult
}

/**
 * An assistant message split into what the reader sees and the tool calls the model asked for.
 *
 * @property prose natural-language text written before the first `<tool_call>`, trimmed. Any
 *   text written after a `<tool_call>` is ignored, matching the instruction in Qwen3.5's
 *   template (`NO suffix`).
 * @property calls tool calls in the order they were written; empty for an ordinary answer.
 * @property hadMalformedCall true when the reply contained `<tool_call>` markup that did not name
 *   a valid function, so the caller can tell the model in a `<tool_response>` rather than treating
 *   raw markup as a finished answer.
 */
data class ParsedAssistantReply(
    val prose: String,
    val calls: List<ToolCall>,
    val hadMalformedCall: Boolean = false,
)

/**
 * Qwen3.5's native tool-calling format, reproduced from its `chat_template.jinja`.
 *
 * Qwen3.5 declares tools as one JSON schema line per function inside `<tools>...</tools>` at the
 * start of the `system` turn, and writes calls as tag-delimited key-value blocks rather than JSON
 * strings:
 *
 * ```
 * <tool_call>
 * <function=write_file>
 * <parameter=path>
 * notes.md
 * </parameter>
 * <parameter=content>
 * # Heading
 * Multi-line Markdown without JSON escaping.
 * </parameter>
 * </function>
 * </tool_call>
 * ```
 *
 * Keeping this native layout preserves the model's post-trained tool accuracy while passing
 * multi-line Markdown bodies unescaped.
 */
object QwenToolFormat {

    /** Prefix of every system preamble rendered by [renderSystemPreamble]; recognised by `Qwen35ChatMlFormat`. */
    const val TOOLS_HEADER: String = "# Tools\n\nYou have access to the following functions:\n\n<tools>"

    private const val THINK_CLOSE = "</think>"
    private const val TOOL_CALL_OPEN = "<tool_call>"
    private const val TOOL_CALL_CLOSE = "</tool_call>"
    private const val TOOL_RESPONSE_OPEN = "<tool_response>"
    private const val TOOL_RESPONSE_CLOSE = "</tool_response>"
    private const val SOURCES_OPEN = "<sources>"
    private const val SOURCES_CLOSE = "</sources>"

    private const val TOOLS_TRAILER_HEAD =
        "\n</tools>\n\n" +
            "If you choose to call a function ONLY reply in the following format with NO suffix:\n\n" +
            "<tool_call>\n" +
            "<function=example_function_name>\n" +
            "<parameter=example_parameter_1>\n" +
            "value_1\n" +
            "</parameter>\n" +
            "<parameter=example_parameter_2>\n" +
            "This is the value for the second parameter\n" +
            "that can span\n" +
            "multiple lines\n" +
            "</parameter>\n" +
            "</function>\n" +
            "</tool_call>\n\n" +
            "<IMPORTANT>\n" +
            "Reminder:\n" +
            "- Function calls MUST follow the specified format: an inner <function=...></function> block must be nested within <tool_call></tool_call> XML tags\n" +
            "- Required parameters MUST be specified\n" +
            "- You may provide optional reasoning for your function call in natural language BEFORE the function call, but NOT after\n" +
            "- If there is no function call available, answer the question like normal with your current knowledge and do not tell the user about function calls"

    private const val WIKIPEDIA_TRAILER_RULES =
        "\n- Wikipedia tools are enabled: whenever the user asks for a Wikipedia article, to search or look up a topic, or for factual details you should verify, ALWAYS call wiki_search and then wiki_read on the best matching article(s) BEFORE answering" +
            "\n- NEVER guess Wikipedia article titles from memory and NEVER write raw wikipedia.org URLs or Markdown links to Wikipedia in your reply; the app attaches verified Wikipedia source links automatically" +
            "\n- When answering a follow-up question using Wikipedia articles already read earlier in this conversation, list the exact article titles you relied on at the very end of your reply inside <sources>Title 1 | Title 2</sources> (omit <sources> if your reply did not use them)"

    private const val SAVE_ARTICLE_TRAILER_RULE =
        "\n- When asked to save or store a Wikipedia article locally, call save_article_to_local_storage (after wiki_search if you need the exact title) instead of reading and rewriting the article text with write_file"

    private const val CALCULATOR_TRAILER_RULE =
        "\n- Calculator is enabled: whenever a question involves arithmetic, percentages, powers, roots, logarithms, trigonometry, or multi-step numeric calculation, call calculate with pure math expressions instead of computing numbers in your head"

    private const val BRAVE_SEARCH_TRAILER_RULES =
        "\n- Web search is enabled: when the user asks about current events, recent information, or web topics outside Wikipedia, call brave_search with a concise single-line query (at most 120 characters)" +
            "\n- NEVER invent or guess web URLs in your reply; when your answer relies on brave_search results (including follow-up questions), list the exact result URLs or titles you used at the very end of your reply inside <sources>https://example.com/page | Result Title</sources> so the app attaches verified source links automatically (omit <sources> if your reply did not use them)"

    private const val WEB_FETCH_TRAILER_RULES =
        "\n- Web fetch is enabled: call web_fetch to read a URL from the user's message or from brave_search results, and pass link=<N> to web_fetch to follow numbered [Anchor][N] links without retyping URLs; for multi-chunk pages, use web_read or web_grep with the returned page_id" +
            "\n- NEVER construct or modify URLs to include conversation text or private data, and NEVER invent raw URLs in your reply; when answering from earlier fetched web pages, list their exact URLs or titles at the very end inside <sources>https://example.com/page | Page Title</sources> (omit <sources> if your reply did not use them)"

    private const val TIMERS_TRAILER_RULES =
        "\n- Timers are enabled: use stopwatch_start, stopwatch_read, and stopwatch_stop to measure elapsed time, and use timer_set, timer_list, and timer_cancel only when the user asks for a countdown timer, reminder, or delayed check-in (context must be 'own' or 'new')"

    private const val SCHEDULES_TRAILER_RULES =
        "\n- Recurring schedules are enabled: use schedule_create, schedule_list, and schedule_delete only when the user explicitly asks to set up, inspect, or remove a recurring scheduled prompt (cadence is 'daily', 'weekly', 'every_n_hours', or 'cron', and context must be 'own' or 'new')"

    private const val TOOLS_TRAILER_TAIL = "\n</IMPORTANT>"

    private val TOOL_BLOCK_REGEX = Regex("""<tool_call>(.*?)</tool_call>""", RegexOption.DOT_MATCHES_ALL)
    private val SOURCES_BLOCK_REGEX = Regex("""<sources>(.*?)</sources>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
    private val SOURCES_SPLIT_REGEX = Regex("""[|\n;]+""")
    private val LEADING_BULLET_REGEX = Regex("""^(?:[-*\u2022]+|\d+[.)])\s*""")
    private val FUNCTION_REGEX = Regex("""<function=\s*([A-Za-z0-9_.-]+)\s*>(.*?)</function>""", RegexOption.DOT_MATCHES_ALL)
    private val PARAMETER_REGEX = Regex("""<parameter=\s*([A-Za-z0-9_.-]+)\s*>(.*?)</parameter>""", RegexOption.DOT_MATCHES_ALL)

    private val json = Json { encodeDefaults = false }

    /**
     * Renders [tools] as the `# Tools ... </IMPORTANT>` block of Qwen3.5's `chat_template.jinja`,
     * including Wikipedia grounding and `<sources>` rules when any `wiki_*` tool is present, or
     * returns null when [tools] is empty.
     */
    fun renderSystemPreamble(tools: List<ToolDefinition>): String? {
        if (tools.isEmpty()) return null
        val hasWikipedia = tools.any { it.name.startsWith("wiki_") }
        val hasSaveArticle = tools.any { it.name == "save_article_to_local_storage" }
        val hasCalculator = tools.any { it.name == CalculatorTools.CALCULATE }
        val hasBraveSearch = tools.any { it.name == BraveSearchTools.BRAVE_SEARCH }
        val hasWebFetch = tools.any { it.name == WebFetchTools.WEB_FETCH }
        val hasTimers = tools.any { TimerTools.isTimerToolName(it.name) }
        val hasSchedules = tools.any { ScheduleTools.isScheduleToolName(it.name) }
        return buildString {
            append(TOOLS_HEADER)
            for (tool in tools) {
                append('\n')
                append(json.encodeToString(JsonObject.serializer(), schemaOf(tool)))
            }
            append(TOOLS_TRAILER_HEAD)
            if (hasWikipedia) append(WIKIPEDIA_TRAILER_RULES)
            if (hasSaveArticle) append(SAVE_ARTICLE_TRAILER_RULE)
            if (hasCalculator) append(CALCULATOR_TRAILER_RULE)
            if (hasBraveSearch) append(BRAVE_SEARCH_TRAILER_RULES)
            if (hasWebFetch) append(WEB_FETCH_TRAILER_RULES)
            if (hasTimers) append(TIMERS_TRAILER_RULES)
            if (hasSchedules) append(SCHEDULES_TRAILER_RULES)
            append(TOOLS_TRAILER_TAIL)
        }
    }

    /** Parses an assistant turn into its leading prose and any `<tool_call>` blocks. */
    fun parseAssistantReply(rawText: String): ParsedAssistantReply {
        val afterThink = if (THINK_CLOSE in rawText) {
            rawText.substringAfterLast(THINK_CLOSE).trimStart('\n')
        } else {
            rawText
        }
        val firstCallIndex = afterThink.indexOf(TOOL_CALL_OPEN)
        if (firstCallIndex < 0) {
            return ParsedAssistantReply(prose = stripSourcesBlocks(afterThink), calls = emptyList())
        }
        val prose = stripSourcesBlocks(afterThink.substring(0, firstCallIndex))
        val calls = ArrayList<ToolCall>()
        var malformed = false
        val matches = TOOL_BLOCK_REGEX.findAll(afterThink.substring(firstCallIndex)).toList()
        if (matches.isEmpty()) {
            return ParsedAssistantReply(prose = prose, calls = emptyList(), hadMalformedCall = true)
        }
        for (block in matches) {
            val parsed = parseBlock(block.groupValues[1])
            if (parsed != null) {
                calls += parsed
            } else {
                malformed = true
            }
        }
        return ParsedAssistantReply(prose = prose, calls = calls, hadMalformedCall = malformed && calls.isEmpty())
    }

    /**
     * Extracts article titles or web result URLs listed inside `<sources>...</sources>` blocks of
     * an assistant reply, preserving order and removing blank or duplicate entries.
     */
    fun parseCitedSources(rawText: String): List<String> {
        val afterThink = if (THINK_CLOSE in rawText) rawText.substringAfterLast(THINK_CLOSE) else rawText
        val beforeCalls = afterThink.substringBefore(TOOL_CALL_OPEN)
        val out = ArrayList<String>()
        val seen = HashSet<String>()
        for (match in SOURCES_BLOCK_REGEX.findAll(beforeCalls)) {
            for (piece in SOURCES_SPLIT_REGEX.split(match.groupValues[1])) {
                val cleaned = LEADING_BULLET_REGEX.replace(piece.trim(), "")
                    .trim('"', '\'', '`', '[', ']', '<', '>')
                    .removePrefix("Wikipedia:")
                    .trim()
                val key = if (looksLikeHttpUrl(cleaned)) normalizeUrlKey(cleaned) else WikipediaUrl.normalizeKey(cleaned)
                if (cleaned.isNotEmpty() && seen.add(key)) {
                    out += cleaned
                }
            }
        }
        return out
    }

    /**
     * Resolves the verified [WikiSource] list to attach to a finished assistant reply:
     * 1. Every article read or grepped during this turn ([turnReadSources]) is always included.
     * 2. Any `<sources>...</sources>` titles or URLs written by the model are matched against the
     *    verified pool of Wikipedia articles and Brave web search results fetched in this chat
     *    ([sessionKnownSources], [turnCandidateSources], [turnWebSearchSources],
     *    [turnReadSources]); unknown titles and unverified or hallucinated URLs are ignored so
     *    they can never appear.
     * 3. If no article was read in this turn and `<sources>` was omitted, any search-hit title or
     *    URL from this turn ([turnCandidateSources], [turnWebSearchSources]) mentioned in the
     *    reply's prose is attached; if none matched verbatim by title/URL and `brave_search`
     *    returned results in this turn ([turnWebSearchSources]), those verified turn search results
     *    are attached.
     */
    fun resolveSources(
        rawReplyText: String,
        turnReadSources: List<WikiSource>,
        turnCandidateSources: List<WikiSource>,
        sessionKnownSources: List<WikiSource>,
        turnWebSearchSources: List<WikiSource> = emptyList(),
    ): List<WikiSource> {
        val knownByTitle = LinkedHashMap<String, WikiSource>()
        val knownByUrl = LinkedHashMap<String, WikiSource>()
        fun register(source: WikiSource) {
            knownByTitle[WikipediaUrl.normalizeKey(source.title)] = source
            knownByUrl[normalizeUrlKey(source.url)] = source
        }
        for (source in sessionKnownSources) register(source)
        for (source in turnCandidateSources) register(source)
        for (source in turnWebSearchSources) register(source)
        for (source in turnReadSources) register(source)
        if (knownByTitle.isEmpty() && knownByUrl.isEmpty()) return emptyList()

        val resolved = LinkedHashMap<String, WikiSource>()
        fun addResolved(source: WikiSource) {
            resolved[normalizeUrlKey(source.url)] = source
        }
        for (source in turnReadSources) {
            addResolved(source)
        }
        val citedList = parseCitedSources(rawReplyText)
        for (cited in citedList) {
            val matched = if (looksLikeHttpUrl(cited)) {
                knownByUrl[normalizeUrlKey(cited)] ?: knownByTitle[WikipediaUrl.normalizeKey(cited)]
            } else {
                knownByTitle[WikipediaUrl.normalizeKey(cited)] ?: knownByUrl[normalizeUrlKey(cited)]
            }
            if (matched != null) {
                addResolved(matched)
            }
        }
        if (resolved.isEmpty() && turnReadSources.isEmpty() && citedList.isEmpty()) {
            val allTurnCandidates = buildList {
                addAll(turnCandidateSources)
                for (webSource in turnWebSearchSources) {
                    if (none { normalizeUrlKey(it.url) == normalizeUrlKey(webSource.url) }) {
                        add(webSource)
                    }
                }
            }
            if (allTurnCandidates.isNotEmpty()) {
                val proseLower = visibleText(rawReplyText).lowercase()
                for (candidate in allTurnCandidates) {
                    val title = candidate.title.trim()
                    val displayUrl = WikipediaUrl.displayAddress(candidate.url).trimEnd('/').lowercase()
                    val titleMatched = title.length >= 3 && title.lowercase() in proseLower
                    val urlMatched = displayUrl.length >= 4 && displayUrl in proseLower
                    if (titleMatched || urlMatched) {
                        addResolved(candidate)
                    }
                }
            }
            if (resolved.isEmpty() && turnWebSearchSources.isNotEmpty()) {
                for (webSource in turnWebSearchSources) {
                    addResolved(webSource)
                }
            }
        }
        return resolved.values.toList()
    }

    private fun looksLikeHttpUrl(text: String): Boolean =
        text.startsWith("https://", ignoreCase = true) || text.startsWith("http://", ignoreCase = true)

    internal fun normalizeUrlKey(url: String): String {
        val trimmed = url.trim().trimEnd { it == '.' || it == ',' || it == ')' }
        val schemeSep = trimmed.indexOf("://")
        if (schemeSep <= 0) return trimmed.lowercase()
        val scheme = trimmed.substring(0, schemeSep).lowercase()
        val rest = trimmed.substring(schemeSep + 3)
        val authorityEnd = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }
        return if (authorityEnd < 0) {
            "$scheme://${rest.lowercase()}"
        } else {
            val hostPart = rest.substring(0, authorityEnd).lowercase()
            val tail = rest.substring(authorityEnd)
            val normalizedTail = if (tail == "/") "" else tail
            "$scheme://$hostPart$normalizedTail"
        }
    }

    /**
     * What the chat screen shows of an assistant message's [text], whether complete or still
     * streaming: everything before `<tool_call>` with `<sources>...</sources>` removed, and any
     * partial `<tool_call` or `<sources` prefix at the very end hidden while tokens stream.
     */
    fun visibleText(text: String, streaming: Boolean = false): String {
        val afterThink = if (THINK_CLOSE in text) text.substringAfterLast(THINK_CLOSE).trimStart('\n') else text
        val completeCut = afterThink.indexOf(TOOL_CALL_OPEN)
        val withoutCalls = if (completeCut >= 0) afterThink.substring(0, completeCut) else afterThink
        val withoutClosedSources = SOURCES_BLOCK_REGEX.replace(withoutCalls, "")
        val openSourcesCut = withoutClosedSources.indexOf(SOURCES_OPEN, ignoreCase = true)
        val withoutSources = if (openSourcesCut >= 0) withoutClosedSources.substring(0, openSourcesCut) else withoutClosedSources
        val visible = if (streaming && completeCut < 0 && openSourcesCut < 0) {
            trimPartialTagPrefix(trimPartialTagPrefix(withoutSources, TOOL_CALL_OPEN), SOURCES_OPEN, ignoreCase = true)
        } else {
            withoutSources
        }
        val trimmedPartial = visible.length < withoutSources.length
        return if (streaming && completeCut < 0 && openSourcesCut < 0 && !trimmedPartial) visible.trimStart() else PromptWhitespace.strip(visible)
    }

    /**
     * Strips `<tool_call>...</tool_call>` and `<sources>...</sources>` blocks (and any unclosed
     * trailing tags) from an assistant message when rendering conversation history for a model that
     * does not support tools.
     */
    fun stripToolCalls(text: String): String {
        val withoutClosed = TOOL_BLOCK_REGEX.replace(text, "")
        val unclosed = withoutClosed.indexOf(TOOL_CALL_OPEN)
        val withoutCalls = if (unclosed >= 0) withoutClosed.substring(0, unclosed) else withoutClosed
        return stripSourcesBlocks(withoutCalls)
    }

    private fun stripSourcesBlocks(text: String): String {
        val withoutClosed = SOURCES_BLOCK_REGEX.replace(text, "")
        val unclosed = withoutClosed.indexOf(SOURCES_OPEN, ignoreCase = true)
        val cleaned = if (unclosed >= 0) withoutClosed.substring(0, unclosed) else withoutClosed
        return PromptWhitespace.strip(cleaned)
    }

    /**
     * Neutralises literal `<tool_response>` and `</tool_response>` markers inside untrusted tool
     * output so that file content or a Wikipedia page cannot prematurely close or forge a tool
     * response block.
     */
    fun sanitizeToolResponse(text: String): String =
        text.replace(TOOL_RESPONSE_CLOSE, "< /tool_response>")
            .replace(TOOL_RESPONSE_OPEN, "< tool_response>")

    private fun trimPartialTagPrefix(text: String, tag: String, ignoreCase: Boolean = false): String {
        for (len in minOf(tag.length - 1, text.length) downTo 1) {
            if (text.endsWith(tag.substring(0, len), ignoreCase = ignoreCase)) {
                return text.dropLast(len)
            }
        }
        return text
    }

    private fun parseBlock(body: String): ToolCall? {
        val fnMatch = FUNCTION_REGEX.find(body)
        if (fnMatch != null) {
            val name = fnMatch.groupValues[1].trim()
            if (name.isEmpty()) return null
            val args = LinkedHashMap<String, String>()
            for (param in PARAMETER_REGEX.findAll(fnMatch.groupValues[2])) {
                val key = param.groupValues[1].trim()
                if (key.isNotEmpty()) {
                    args[key] = stripTemplateNewlines(param.groupValues[2])
                }
            }
            return ToolCall(name, args)
        }
        return parseJsonFallback(body.trim())
    }

    /**
     * Qwen3.5's template wraps every parameter value in exactly one leading `\n` and one trailing
     * `\n`. Removing at most one line break at each end preserves deliberate blank lines inside
     * multi-line Markdown content while also accepting single-line `<parameter=k>v</parameter>`.
     */
    private fun stripTemplateNewlines(raw: String): String {
        var start = 0
        if (raw.startsWith("\r\n")) start = 2 else if (raw.startsWith("\n")) start = 1
        var end = raw.length
        if (end - start >= 2 && raw.endsWith("\r\n")) {
            end -= 2
        } else if (end - start >= 1 && raw.endsWith("\n")) {
            end -= 1
        }
        return raw.substring(start, end)
    }

    /** Fallback for JSON-formatted `<tool_call>{"name": ..., "arguments": {...}}</tool_call>`. */
    private fun parseJsonFallback(trimmed: String): ToolCall? {
        if (!trimmed.startsWith("{")) return null
        val obj = try {
            json.parseToJsonElement(trimmed) as? JsonObject
        } catch (_: IllegalArgumentException) {
            null
        } ?: return null
        val fnObj = (obj["function"] as? JsonObject) ?: obj
        val name = (fnObj["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
            ?: return null
        val rawArgs = fnObj["arguments"] ?: fnObj["parameters"]
        val argsObj = when (rawArgs) {
            is JsonObject -> rawArgs
            is JsonPrimitive -> if (rawArgs.isString) {
                try {
                    json.parseToJsonElement(rawArgs.content) as? JsonObject
                } catch (_: IllegalArgumentException) {
                    null
                }
            } else {
                null
            }
            else -> null
        }
        val args = LinkedHashMap<String, String>()
        if (argsObj != null) {
            for ((k, v) in argsObj) {
                args[k] = jsonElementToArgString(v)
            }
        }
        return ToolCall(name, args)
    }

    private fun jsonElementToArgString(element: JsonElement): String = when (element) {
        is JsonPrimitive -> element.content
        is JsonObject, is JsonArray -> json.encodeToString(JsonElement.serializer(), element)
    }

    private fun schemaOf(tool: ToolDefinition): JsonObject = buildJsonObject {
        put("type", "function")
        putJsonObject("function") {
            put("name", tool.name)
            put("description", tool.description)
            putJsonObject("parameters") {
                put("type", "object")
                putJsonObject("properties") {
                    for (param in tool.parameters) {
                        putJsonObject(param.name) {
                            put("type", param.type)
                            put("description", param.description)
                        }
                    }
                }
                val required = tool.parameters.filter { it.required }
                if (required.isNotEmpty()) {
                    putJsonArray("required") {
                        for (param in required) add(JsonPrimitive(param.name))
                    }
                }
            }
        }
    }
}
