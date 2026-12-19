package us.theworkmans.proseplow.core.tools

import us.theworkmans.proseplow.core.wikipedia.WikipediaTools

/**
 * Combines the tool groups enabled for a model ([ModelTools]) into one [ToolExecutor] and renders
 * their Qwen3.5 system preamble. A tool group whose switch is off in [enabled] is neither
 * advertised in [definitions] nor accepted in [execute], so a model cannot invoke a disabled tool
 * even by guessing its name.
 */
class SessionToolExecutor(
    val enabled: ModelTools,
    private val markdownTools: MarkdownTools?,
    private val wikipediaTools: WikipediaTools?,
) : ToolExecutor {

    override val definitions: List<ToolDefinition> = buildList {
        if (enabled.markdownFiles && markdownTools != null) addAll(markdownTools.definitions)
        if (enabled.wikipedia && wikipediaTools != null) addAll(wikipediaTools.definitions)
    }

    /** The Qwen3.5 `# Tools ... </IMPORTANT>` system block for [definitions], or null when no tools are active. */
    val extraSystemText: String? = QwenToolFormat.renderSystemPreamble(definitions)

    override suspend fun execute(call: ToolCall): ToolResult {
        if (enabled.markdownFiles && markdownTools != null && markdownTools.handles(call.name)) {
            return markdownTools.execute(call)
        }
        if (enabled.wikipedia && wikipediaTools != null && wikipediaTools.handles(call.name)) {
            return wikipediaTools.execute(call)
        }
        val available = definitions.map { it.name }
        val hint = if (available.isEmpty()) "No tools are enabled." else "Enabled tools: ${available.joinToString(", ")}."
        return ToolResult(
            output = "Error: tool '${call.name}' is not available. $hint",
            summary = "${call.name} (unavailable)",
            isError = true,
        )
    }
}
