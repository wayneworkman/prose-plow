package us.theworkmans.proseplow.core.tools

import us.theworkmans.proseplow.core.brave.BraveSearchTools
import us.theworkmans.proseplow.core.web.WebFetchTools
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
    private val calculatorTools: CalculatorTools = CalculatorTools(),
    private val braveSearchTools: BraveSearchTools? = null,
    private val webFetchTools: WebFetchTools? = null,
    private val timerTools: TimerTools? = null,
    private val scheduleTools: ScheduleTools? = null,
) : ToolExecutor {

    override val definitions: List<ToolDefinition> = buildList {
        if (enabled.markdownFiles && markdownTools != null) addAll(markdownTools.definitions)
        if (enabled.wikipedia && wikipediaTools != null) addAll(wikipediaTools.definitions)
        if (enabled.markdownFiles && markdownTools != null && enabled.wikipedia && wikipediaTools != null) {
            add(wikipediaTools.saveArticleDefinition)
        }
        if (enabled.calculator) addAll(calculatorTools.definitions)
        if (enabled.braveSearch && braveSearchTools != null) addAll(braveSearchTools.definitions)
        if (enabled.webFetch && webFetchTools != null) addAll(webFetchTools.definitions)
        if (enabled.timers && timerTools != null) addAll(timerTools.definitions)
        if (enabled.schedules && scheduleTools != null) addAll(scheduleTools.definitions)
    }

    /** The Qwen3.5 `# Tools ... </IMPORTANT>` system block for [definitions], or null when no tools are active. */
    val extraSystemText: String? = QwenToolFormat.renderSystemPreamble(definitions)

    override suspend fun execute(call: ToolCall): ToolResult {
        if (call.name == WikipediaTools.SAVE_ARTICLE_TO_LOCAL_STORAGE) {
            if (enabled.markdownFiles && markdownTools != null && enabled.wikipedia && wikipediaTools != null) {
                return wikipediaTools.saveArticleToLocalStorage(call.arguments, markdownTools.vault)
            }
            val available = definitions.map { it.name }
            val hint = if (available.isEmpty()) "No tools are enabled." else "Enabled tools: ${available.joinToString(", ")}."
            return ToolResult(
                output = "Error: tool '${call.name}' requires both 'Markdown files' and 'Wikipedia' tools to be enabled. $hint",
                summary = "${call.name} (unavailable)",
                isError = true,
            )
        }
        if (enabled.markdownFiles && markdownTools != null && markdownTools.handles(call.name)) {
            return markdownTools.execute(call)
        }
        if (enabled.wikipedia && wikipediaTools != null && wikipediaTools.handles(call.name)) {
            return wikipediaTools.execute(call)
        }
        if (enabled.calculator && calculatorTools.handles(call.name)) {
            return calculatorTools.execute(call)
        }
        if (enabled.braveSearch && braveSearchTools != null && braveSearchTools.handles(call.name)) {
            return braveSearchTools.execute(call)
        }
        if (enabled.webFetch && webFetchTools != null && webFetchTools.handles(call.name)) {
            return webFetchTools.execute(call)
        }
        if (enabled.timers && timerTools != null && timerTools.handles(call.name)) {
            return timerTools.execute(call)
        }
        if (enabled.schedules && scheduleTools != null && scheduleTools.handles(call.name)) {
            return scheduleTools.execute(call)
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
