package us.theworkmans.proseplow.core.chat

import us.theworkmans.proseplow.core.model.ModelCatalog
import us.theworkmans.proseplow.core.model.ModelFamily
import us.theworkmans.proseplow.core.tools.QwenToolFormat
import us.theworkmans.proseplow.core.tools.ToolCall

/**
 * Formats a [ChatSession] as a plain-text transcript for "Copy conversation".
 *
 * Each turn begins with a lowercase role header on its own line (`user:`, `tool:`, `assistant:`)
 * and turns are separated by a blank line. Tool steps stay compact: they show the parsed call
 * signature (with long or multi-line argument values shortened) and the one-line summary stored on
 * the [Role.TOOL] message, omitting raw multi-kilobyte article or file bodies. Verified Wikipedia
 * and web search sources attached to an assistant reply are listed under `Sources:` with their
 * verified URLs.
 */
object ConversationTranscript {

    private const val MAX_ARG_PREVIEW_CHARS = 80

    /**
     * Renders [session]'s messages as a plain-text transcript, or returns null when nothing in
     * [session] has text to copy yet.
     */
    fun format(session: ChatSession, defaultToolSummary: String = "Tool output"): String? {
        if (session.messages.isEmpty()) return null
        val entries = ArrayList<String>(session.messages.size)
        val pendingCalls = ArrayDeque<ToolCall>()

        for (message in session.messages) {
            when (message.role) {
                Role.USER -> {
                    flushPendingCalls(pendingCalls, entries)
                    if (message.text.isNotEmpty()) {
                        entries += "user:\n${message.text}"
                    }
                }
                Role.ASSISTANT -> {
                    flushPendingCalls(pendingCalls, entries)
                    val family = ModelCatalog.find(message.modelId ?: session.modelId)?.family
                    if (family == ModelFamily.COMPLETION) {
                        if (message.text.isNotEmpty()) {
                            entries += "assistant:\n${message.text}"
                        }
                    } else if (message.status == MessageStatus.STREAMING) {
                        val prose = QwenToolFormat.visibleText(message.text, streaming = true)
                        if (prose.isNotEmpty()) {
                            entries += "assistant:\n$prose"
                        }
                    } else {
                        val parsed = QwenToolFormat.parseAssistantReply(message.text)
                        val prose = if (parsed.calls.isNotEmpty() || parsed.hadMalformedCall) {
                            parsed.prose
                        } else {
                            QwenToolFormat.stripToolCalls(message.text)
                        }
                        val sourcesBlock = formatSources(message.sources)
                        if (prose.isNotEmpty() || sourcesBlock != null) {
                            val body = when {
                                prose.isNotEmpty() && sourcesBlock != null -> "$prose\n\n$sourcesBlock"
                                prose.isNotEmpty() -> prose
                                else -> checkNotNull(sourcesBlock)
                            }
                            entries += "assistant:\n$body"
                        }
                        for (call in parsed.calls) {
                            pendingCalls.addLast(call)
                        }
                    }
                }
                Role.TOOL -> {
                    val call = if (pendingCalls.isNotEmpty() && (message.toolName == null || pendingCalls.first().name == message.toolName)) {
                        pendingCalls.removeFirst()
                    } else {
                        null
                    }
                    val summary = message.toolSummary?.takeIf { it.isNotEmpty() }
                        ?: message.toolName?.takeIf { it.isNotEmpty() }
                        ?: defaultToolSummary
                    entries += if (call != null) {
                        "tool:\n${formatCall(call)}\n$summary"
                    } else {
                        "tool:\n$summary"
                    }
                }
            }
        }
        flushPendingCalls(pendingCalls, entries)
        return entries.takeIf { it.isNotEmpty() }?.joinToString("\n\n")
    }

    /** Formats [call] as `name(key="value", ...)` with long or multi-line values shortened. */
    fun formatCall(call: ToolCall): String {
        if (call.arguments.isEmpty()) return "${call.name}()"
        val args = call.arguments.entries.joinToString(", ") { (key, value) ->
            "$key=${formatArgumentValue(value)}"
        }
        return "${call.name}($args)"
    }

    private fun flushPendingCalls(pendingCalls: ArrayDeque<ToolCall>, entries: MutableList<String>) {
        while (pendingCalls.isNotEmpty()) {
            val call = pendingCalls.removeFirst()
            entries += "tool:\n${formatCall(call)}"
        }
    }

    private fun formatSources(sources: List<WikiSource>): String? {
        if (sources.isEmpty()) return null
        return buildString {
            append("Sources:")
            for (source in sources) {
                append("\n- ")
                append(source.title)
                append(": ")
                append(source.url)
            }
        }
    }

    private fun formatArgumentValue(value: String): String {
        val normalised = value.replace("\r\n", "\n").replace('\r', '\n')
        val escaped = StringBuilder(minOf(normalised.length + 8, MAX_ARG_PREVIEW_CHARS + 8))
        var count = 0
        var index = 0
        var truncated = false
        while (index < normalised.length) {
            if (count >= MAX_ARG_PREVIEW_CHARS) {
                truncated = true
                break
            }
            val cp = normalised.codePointAt(index)
            index += Character.charCount(cp)
            when (cp) {
                '\\'.code -> escaped.append("\\\\")
                '"'.code -> escaped.append("\\\"")
                '\n'.code -> escaped.append("\\n")
                '\t'.code -> escaped.append("\\t")
                else -> escaped.appendCodePoint(cp)
            }
            count++
        }
        if (truncated) escaped.append("...")
        return "\"$escaped\""
    }
}
