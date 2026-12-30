package us.theworkmans.proseplow.settings

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import us.theworkmans.proseplow.core.brave.BraveFreshness
import us.theworkmans.proseplow.core.brave.BraveSafeSearch
import us.theworkmans.proseplow.core.brave.BraveSearchPreferences
import us.theworkmans.proseplow.core.engine.DeviceContextLimits
import us.theworkmans.proseplow.core.model.ModelSpec
import us.theworkmans.proseplow.core.model.ReplyLength
import us.theworkmans.proseplow.core.web.WebDomain
import us.theworkmans.proseplow.core.wikipedia.WikipediaEmail
import us.theworkmans.proseplow.core.wikipedia.WikipediaEndpoint
import us.theworkmans.proseplow.core.wikipedia.WikipediaProbeStatus
import us.theworkmans.proseplow.data.AppSettings
import us.theworkmans.proseplow.data.SettingsStore
import java.text.DecimalFormatSymbols
import java.text.NumberFormat

/**
 * The Settings screen's ViewModel, for the settings that are stored encrypted (the lock's own
 * settings have their ViewModel in the lock package).
 *
 * Settings are saved as they are edited: every change goes to the [SettingsStore] at once, which
 * writes it in the background, and there is nothing to save or discard when the screen is left.
 * The text of each field is Compose state that is written synchronously as the user types, so no
 * character is lost to a round trip through a flow; like everything else here it is never put
 * into saved instance state.
 *
 * A field that holds a number keeps its text exactly as typed, valid or not. Only a valid entry
 * is stored; while the text is not valid, the last valid value stays stored and in use, and the
 * screen says so.
 *
 * The Settings page and the page of each model have a ViewModel of this class each, over the
 * same store. What a page shows of the stored values comes from the store ([stored]), so the
 * Settings page says what a model's page has just changed; what is kept here is only the text
 * of the fields that are open.
 *
 * @param models the models this build offers; each gets a row in Settings and a page of its
 *   own, with its system prompt (or the reason why it has none), its temperature, its longest
 *   reply and how far its context may grow.
 * @param decimalSeparator the decimal mark of the user's locale, asked for whenever a number is
 *   read or shown, so that a change of language while the screen is open is followed.
 * @param wholeNumber a whole number as the user's locale writes it in a sentence (1,024 or
 *   1.024); asked for whenever one is shown, for the same reason.
 * @param contextLimits what this device allows a model's context: the sizes to choose from,
 *   what each costs, and with them the limits of the longest reply. A ViewModel that is given
 *   none assumes a device with plenty of memory.
 */
class SettingsViewModel(
    private val settings: SettingsStore,
    val models: List<ModelSpec>,
    private val decimalSeparator: () -> Char = { DecimalFormatSymbols.getInstance().decimalSeparator },
    private val wholeNumber: (Int) -> String = { NumberFormat.getIntegerInstance().format(it.toLong()) },
    private val contextLimits: DeviceContextLimits = DeviceContextLimits(),
) : ViewModel() {

    /** The settings as they are stored now. The rows of the Settings page are made of these. */
    val stored: StateFlow<AppSettings> = settings.settings

    private val prompts = mutableStateMapOf<String, String>().apply { putAll(settings.settings.value.systemPrompts) }

    private var formattedSeparator: Char = decimalSeparator()

    /** The text of each temperature field that is not empty, by model id. */
    private val temperatures = mutableStateMapOf<String, String>().apply {
        for ((modelId, overrides) in settings.settings.value.modelOverrides) {
            overrides.temperature?.let { put(modelId, TemperatureInput.format(it, formattedSeparator)) }
        }
    }

    /** The size chosen for the context of each model that has one, by model id; a model that is not here is left to itself. */
    private val contexts = mutableStateMapOf<String, Int>().apply {
        for ((modelId, overrides) in settings.settings.value.modelOverrides) overrides.contextTokens?.let { put(modelId, it) }
    }

    /**
     * The text of each longest-reply field that is not empty, by model id. A stored value that
     * lies outside the model's limits is not in use (the model's own is) and is not shown either.
     */
    private val replyLengths = mutableStateMapOf<String, String>().apply {
        for (model in models) {
            val own = settings.settings.value.overrides(model.id).maxNewTokens
            if (own != null && own in replyLengthRange(model)) put(model.id, ReplyLengthInput.format(own))
        }
    }

    /** Set when the stored settings could not be read completely, until the user has been told. */
    val loadIssue: StateFlow<SettingsStore.LoadIssue?> = settings.loadIssue

    /**
     * Text in the global Wikipedia endpoint field; empty when [WikipediaEndpoint.DEFAULT]
     * (`https://en.wikipedia.org`) applies.
     */
    var wikipediaEndpointText: String by mutableStateOf(
        settings.settings.value.wikipediaEndpoint.let { if (it.isDefault) "" else it.baseUrl },
    )
        private set

    /** True when [wikipediaEndpointText] is neither empty nor a valid `http://` or `https://` MediaWiki address. */
    val wikipediaEndpointInvalid: Boolean
        get() = WikipediaEndpoint.parse(wikipediaEndpointText) is WikipediaEndpoint.Parsed.Invalid

    /**
     * The global Wikipedia endpoint field was edited. The typed text stays as entered; a valid
     * endpoint (or blank for the default) is stored and takes effect at once, while an invalid
     * entry leaves the last valid endpoint stored and in use.
     */
    fun onWikipediaEndpointChange(text: String) {
        wikipediaEndpointText = text
        when (val parsed = WikipediaEndpoint.parse(text)) {
            WikipediaEndpoint.Parsed.Default ->
                settings.update { it.withWikipediaEndpoint(WikipediaEndpoint.DEFAULT) }
            is WikipediaEndpoint.Parsed.Valid ->
                settings.update { it.withWikipediaEndpoint(parsed.endpoint) }
            is WikipediaEndpoint.Parsed.Invalid -> Unit
        }
    }

    /** Restores the global Wikipedia endpoint to `https://en.wikipedia.org` in one tap. */
    fun useDefaultWikipediaEndpoint() {
        wikipediaEndpointText = ""
        settings.update(urgent = true) { it.withWikipediaEndpoint(WikipediaEndpoint.DEFAULT) }
    }

    /** True when the endpoint field has typed text or a non-default endpoint is stored. */
    fun canResetWikipediaEndpoint(stored: AppSettings): Boolean =
        wikipediaEndpointText.isNotEmpty() || !stored.wikipediaEndpoint.isDefault

    /** Turns locked background wakeup access on or off for Wikipedia. */
    fun onWikipediaAllowWhileLockedChange(allow: Boolean) {
        settings.update(urgent = true) { it.withWikipediaAllowWhileLocked(allow) }
    }

    /** The text in the system prompt field of [modelId]. */
    fun systemPrompt(modelId: String): String = prompts[modelId].orEmpty()

    /** The field of [modelId] was edited; ignored for a model that takes no system prompt. */
    fun onSystemPromptChange(modelId: String, text: String) {
        if (models.none { it.id == modelId && it.supportsSystemPrompt }) return
        prompts[modelId] = text
        settings.update { it.withSystemPrompt(modelId, text) }
    }

    internal fun syncLocaleSeparator(): Char {
        val current = decimalSeparator()
        if (current != formattedSeparator) {
            val previous = formattedSeparator
            formattedSeparator = current
            for ((modelId, text) in temperatures.toMap()) {
                val parsed = TemperatureInput.parse(text, previous)
                if (parsed is TemperatureInput.Parsed.Value) {
                    temperatures[modelId] = TemperatureInput.format(parsed.temperature, current)
                }
            }
        }
        return current
    }

    /** The text in the temperature field of [modelId]; empty when the model's own applies. */
    fun temperature(modelId: String): String {
        syncLocaleSeparator()
        return temperatures[modelId].orEmpty()
    }

    /** True when the temperature field of [modelId] holds something that is not a temperature. */
    fun temperatureInvalid(modelId: String): Boolean {
        val separator = syncLocaleSeparator()
        return TemperatureInput.parse(temperatures[modelId].orEmpty(), separator) == TemperatureInput.Parsed.Invalid
    }

    /** The temperature [model] has in the catalogue, as the field would show it. */
    fun defaultTemperature(model: ModelSpec): String =
        TemperatureInput.format(model.sampling.temperature.coerceAtLeast(0f), syncLocaleSeparator())

    /**
     * The temperature field of [modelId] was edited. The text is kept as typed. A valid number
     * is stored at once and an empty field stores "the model's own"; anything else stores
     * nothing, so the last valid value stays.
     */
    fun onTemperatureChange(modelId: String, text: String) {
        if (models.none { it.id == modelId }) return
        val separator = syncLocaleSeparator()
        if (text.isEmpty()) temperatures.remove(modelId) else temperatures[modelId] = text
        when (val parsed = TemperatureInput.parse(text, separator)) {
            TemperatureInput.Parsed.Default -> settings.update { it.withTemperature(modelId, null) }
            is TemperatureInput.Parsed.Value -> settings.update { it.withTemperature(modelId, parsed.temperature) }
            TemperatureInput.Parsed.Invalid -> Unit
        }
    }

    /** One tap back to the model's own temperature: empties the field, whatever was in it. */
    fun useDefaultTemperature(modelId: String) = onTemperatureChange(modelId, "")

    /** The text in the longest-reply field of [modelId]; empty when the model's own applies. */
    fun replyLength(modelId: String): String = replyLengths[modelId].orEmpty()

    /**
     * The limits of the longest reply of [model] now: those that follow from how long its
     * context may become on this device under the size chosen for it (see [ReplyLength]). They
     * change when another size is chosen.
     */
    private fun replyLengthRange(model: ModelSpec): IntRange = ReplyLength.range(contextLimit(model))

    /** True when the longest-reply field of [model] holds something that is not a length within its limits. */
    fun replyLengthInvalid(model: ModelSpec): Boolean =
        ReplyLengthInput.parse(replyLength(model.id), replyLengthRange(model)) == ReplyLengthInput.Parsed.Invalid

    /** The longest reply [model] writes when none is set: the catalogue's, within the limits; as a sentence shows it. */
    fun defaultReplyLength(model: ModelSpec): String = wholeNumber(model.defaultMaxNewTokens.coerceAtMost(replyLengthRange(model).last))

    /** The shortest and the longest "longest reply" [model] accepts now, as a sentence shows them. */
    fun replyLengthLimits(model: ModelSpec): Pair<String, String> = replyLengthRange(model).let { wholeNumber(it.first) to wholeNumber(it.last) }

    /**
     * The longest-reply field of [modelId] was edited. The text is kept as typed. A number
     * within the model's limits is stored at once and an empty field stores "the model's own";
     * anything else stores nothing, so the last valid value stays.
     */
    fun onReplyLengthChange(modelId: String, text: String) {
        val model = models.firstOrNull { it.id == modelId } ?: return
        if (text.isEmpty()) replyLengths.remove(modelId) else replyLengths[modelId] = text
        when (val parsed = ReplyLengthInput.parse(text, replyLengthRange(model))) {
            ReplyLengthInput.Parsed.Default -> settings.update { it.withMaxNewTokens(modelId, null) }
            is ReplyLengthInput.Parsed.Value -> settings.update { it.withMaxNewTokens(modelId, parsed.tokens) }
            ReplyLengthInput.Parsed.Invalid -> Unit
        }
    }

    /** One tap back to the model's own longest reply: empties the field, whatever was in it. */
    fun useDefaultReplyLength(modelId: String) = onReplyLengthChange(modelId, "")

    /**
     * One size the context of a model may be allowed to grow to.
     *
     * @property tokens the size that is stored for it; null for the automatic one.
     * @property limitTokens how large the context may become with it on this device.
     * @property memoryBytes what a context of that size costs in memory; 0 when that is not known.
     * @property rereadSeconds how long the model takes to read a conversation of that size
     *   again, by the reading times measured on the tested phone; null when they are not known.
     */
    data class ContextOption(val tokens: Int?, val limitTokens: Int, val memoryBytes: Long, val rereadSeconds: Int?) {
        /**
         * The time in whole minutes, for a time that is better said so: from a minute and a half
         * up to an hour and a half. Null outside that, where seconds or hours say it.
         */
        val rereadMinutes: Int? get() = rereadSeconds?.takeIf { it >= SECONDS_SAID_AS_MINUTES && it < SECONDS_SAID_AS_HOURS }?.let { (it + 30) / 60 }

        /**
         * The time in whole hours, for a time that is better said so: from an hour and a half on,
         * which the largest sizes of a model can take to read. Null below that.
         */
        val rereadHours: Int? get() = rereadSeconds?.takeIf { it >= SECONDS_SAID_AS_HOURS }?.let { (it + 1800) / 3600 }
    }

    /**
     * The sizes to choose from for the context of [model]: the automatic one first, then the
     * fixed ones, smallest first. Only the automatic one for a model whose context cannot grow
     * on this device, which is then no choice but a fact to state.
     */
    fun contextOptions(model: ModelSpec): List<ContextOption> {
        val automatic = contextOption(model, null, contextLimits.limit(model, chosen = null))
        val fixed = contextLimits.choices(model)
        return if (fixed.size < 2) listOf(automatic) else listOf(automatic) + fixed.map { contextOption(model, it, it) }
    }

    private fun contextOption(model: ModelSpec, tokens: Int?, limit: Int) =
        ContextOption(tokens, limit, contextLimits.bytes(model, limit), contextLimits.rereadSeconds(model, limit))

    /**
     * The option of [model] that is in force: null for the automatic one, otherwise one of the
     * fixed sizes. A stored size that is not among them (the catalogue or the device changed)
     * counts as the size it stands for here, as it does where it is used (see
     * [DeviceContextLimits.chosen]). A model with nothing to choose has no choice.
     */
    fun contextChoice(model: ModelSpec): Int? =
        if (contextLimits.choices(model).size < 2) null else contextLimits.chosen(model, contexts[model.id])

    /** How long the context of [model] may become now, in tokens: the limit under the size chosen for it. */
    fun contextLimit(model: ModelSpec): Int = contextLimits.limit(model, contextLimits.chosen(model, contexts[model.id]))

    /** A number of tokens as a sentence shows it. */
    fun tokens(count: Int): String = wholeNumber(count)

    /**
     * Another size was chosen for the context of [modelId]: null for the automatic one,
     * otherwise one of the fixed sizes of [contextOptions]; anything else is ignored. Stored
     * at once. The limits of the longest reply follow from it; an entry in that field which no
     * longer lies within them is marked there and is not in use until it does.
     */
    fun onContextChoice(modelId: String, tokens: Int?) {
        val model = models.firstOrNull { it.id == modelId } ?: return
        if (tokens != null && tokens !in contextLimits.choices(model)) return
        if (tokens == null) contexts.remove(modelId) else contexts[modelId] = tokens
        settings.update { it.withContextTokens(modelId, tokens) }
    }

    /** The models offered by this build that support tool calling, in catalogue order. */
    val toolCapableModels: List<ModelSpec>
        get() = models.filter { it.supportsTools }

    /** True when the Markdown-files tool switch of [model] is on under [stored]. */
    fun markdownFilesEnabled(model: ModelSpec, stored: AppSettings): Boolean =
        model.supportsTools && stored.tools(model.id).markdownFiles

    /** True when the Wikipedia tool switch of [model] is on under [stored]. */
    fun wikipediaEnabled(model: ModelSpec, stored: AppSettings): Boolean =
        model.supportsTools && stored.tools(model.id).wikipedia

    /** True when the Calculator tool switch of [model] is on under [stored]. */
    fun calculatorEnabled(model: ModelSpec, stored: AppSettings): Boolean =
        model.supportsTools && stored.tools(model.id).calculator

    /** True when the Brave Search tool switch of [model] is on under [stored]. */
    fun braveSearchEnabled(model: ModelSpec, stored: AppSettings): Boolean =
        model.supportsTools && stored.tools(model.id).braveSearch

    /** True when the Web fetch tool switch of [model] is on under [stored]. */
    fun webFetchEnabled(model: ModelSpec, stored: AppSettings): Boolean =
        model.supportsTools && stored.tools(model.id).webFetch

    /** True when the Timers tool switch of [model] is on under [stored]. */
    fun timersEnabled(model: ModelSpec, stored: AppSettings): Boolean =
        model.supportsTools && stored.tools(model.id).timers

    /** True when the Recurring schedules tool switch of [model] is on under [stored]. */
    fun schedulesEnabled(model: ModelSpec, stored: AppSettings): Boolean =
        model.supportsTools && stored.tools(model.id).schedules

    /** Turns the Markdown-files tool group on or off for [modelId]; ignored when the model does not support tools. */
    fun onMarkdownFilesChange(modelId: String, enabled: Boolean) {
        if (models.none { it.id == modelId && it.supportsTools }) return
        settings.update(urgent = true) { it.withMarkdownFilesTool(modelId, enabled) }
    }

    /** Turns the Wikipedia tool group on or off for [modelId]; ignored when the model does not support tools. */
    fun onWikipediaChange(modelId: String, enabled: Boolean) {
        if (models.none { it.id == modelId && it.supportsTools }) return
        settings.update(urgent = true) { it.withWikipediaTool(modelId, enabled) }
    }

    /** Turns the Calculator tool on or off for [modelId]; ignored when the model does not support tools. */
    fun onCalculatorChange(modelId: String, enabled: Boolean) {
        if (models.none { it.id == modelId && it.supportsTools }) return
        settings.update(urgent = true) { it.withCalculatorTool(modelId, enabled) }
    }

    /** Turns the Brave Search tool on or off for [modelId]; ignored when the model does not support tools. */
    fun onBraveSearchChange(modelId: String, enabled: Boolean) {
        if (models.none { it.id == modelId && it.supportsTools }) return
        settings.update(urgent = true) { it.withBraveSearchTool(modelId, enabled) }
    }

    /** Sets the default Brave Search result count (`3`, `5` or `10`). */
    fun onBraveResultCountChange(count: Int) {
        if (count !in BraveSearchPreferences.COUNT_CHOICES) return
        settings.update(urgent = true) { it.withBraveResultCount(count) }
    }

    /** Sets the Brave Search SafeSearch filtering level (`off`, `moderate` or `strict`). */
    fun onBraveSafeSearchChange(safeSearch: BraveSafeSearch) {
        settings.update(urgent = true) { it.withBraveSafeSearch(safeSearch) }
    }

    /** Sets the default Brave Search freshness time filter (`any`, `pd`, `pw`, `pm` or `py`). */
    fun onBraveFreshnessChange(freshness: BraveFreshness) {
        settings.update(urgent = true) { it.withBraveFreshness(freshness) }
    }

    /** Turns unprompted "Always allow" mode on or off for Brave Search. */
    fun onBraveAlwaysAllowChange(alwaysAllow: Boolean) {
        settings.update(urgent = true) { it.withBraveAlwaysAllow(alwaysAllow) }
    }

    /** Turns locked background wakeup access on or off for Brave Search. */
    fun onBraveAllowWhileLockedChange(allow: Boolean) {
        settings.update(urgent = true) { it.withBraveAllowWhileLocked(allow) }
    }

    /** Turns the Web fetch tool group on or off for [modelId]; ignored when the model does not support tools. */
    fun onWebFetchChange(modelId: String, enabled: Boolean) {
        if (models.none { it.id == modelId && it.supportsTools }) return
        settings.update(urgent = true) { it.withWebFetchTool(modelId, enabled) }
    }

    /** Turns the Timers tool group on or off for [modelId]; ignored when the model does not support tools. */
    fun onTimersChange(modelId: String, enabled: Boolean) {
        if (models.none { it.id == modelId && it.supportsTools }) return
        settings.update(urgent = true) { it.withTimersTool(modelId, enabled) }
    }

    /** Turns the Recurring schedules tool group on or off for [modelId]; ignored when the model does not support tools. */
    fun onSchedulesChange(modelId: String, enabled: Boolean) {
        if (models.none { it.id == modelId && it.supportsTools }) return
        settings.update(urgent = true) { it.withSchedulesTool(modelId, enabled) }
    }

    /** Turns private and local network address blocking on or off for Web fetch. */
    fun onWebFetchBlockPrivateChange(block: Boolean) {
        settings.update(urgent = true) { it.withWebFetchBlockPrivateAddresses(block) }
    }

    /** Turns unprompted "Allow all domains" mode on or off for Web fetch. */
    fun onWebFetchAllowAllDomainsChange(allowAll: Boolean) {
        settings.update(urgent = true) { it.withWebFetchAllowAllDomains(allowAll) }
    }

    /** Turns locked background wakeup access on or off for Web fetch. */
    fun onWebFetchAllowWhileLockedChange(allow: Boolean) {
        settings.update(urgent = true) { it.withWebFetchAllowWhileLocked(allow) }
    }

    /**
     * Validates and adds [rawDomain] to `Allowed domains` in `settings.enc`.
     *
     * @return true when [rawDomain] is a valid domain (newly added or already present) so the input
     *   field can clear; false when [rawDomain] is blank or invalid, or the allow-list is full.
     */
    fun addWebFetchAllowedDomain(rawDomain: String): Boolean {
        val normalized = WebDomain.normalize(rawDomain) ?: return false
        val existing = settings.settings.value.webFetch.allowedDomains
        if (normalized !in existing && existing.size >= WebDomain.MAX_ALLOWED_DOMAINS) return false
        settings.update(urgent = true) { it.withAddedWebFetchDomain(normalized) }
        return true
    }

    /** Removes [domain] from `Allowed domains` in `settings.enc`. */
    fun removeWebFetchAllowedDomain(domain: String) {
        settings.update(urgent = true) { it.withRemovedWebFetchDomain(domain) }
    }

    /** Mode of the optional contact-email dialog for Wikipedia request headers. */
    sealed interface WikipediaEmailPrompt {
        /** Shown when turning Wikipedia on for [modelId] while no active email is configured. */
        data class Enabling(val modelId: String) : WikipediaEmailPrompt

        /** Shown when editing or clearing the active email while Wikipedia is already on. */
        data object Editing : WikipediaEmailPrompt
    }

    private val _wikipediaEmailPrompt = MutableStateFlow<WikipediaEmailPrompt?>(null)

    /** Non-null while the Wikipedia contact-email dialog is open. */
    val wikipediaEmailPrompt: StateFlow<WikipediaEmailPrompt?> = _wikipediaEmailPrompt.asStateFlow()

    /**
     * Handles a tap on the Wikipedia switch in the UI: turning off, turning on while a custom
     * Wikipedia endpoint is configured, or turning on when a contact email is already saved takes
     * effect at once; turning on for `en.wikipedia.org` with no active email opens the optional
     * contact-email prompt first.
     */
    fun onWikipediaSwitchTap(modelId: String, enabled: Boolean) {
        if (models.none { it.id == modelId && it.supportsTools }) return
        val current = settings.settings.value
        if (!enabled || !current.wikipediaEndpoint.isDefault || current.wikipediaEmail.isNotEmpty()) {
            onWikipediaChange(modelId, enabled)
        } else {
            _wikipediaEmailPrompt.value = WikipediaEmailPrompt.Enabling(modelId)
        }
    }

    /** Opens the dialog to set, change or clear the Wikipedia contact email. */
    fun openWikipediaEmailEditor() {
        _wikipediaEmailPrompt.value = WikipediaEmailPrompt.Editing
    }

    /** Closes the Wikipedia contact-email dialog without making changes. */
    fun dismissWikipediaEmailPrompt() {
        _wikipediaEmailPrompt.value = null
    }

    /** Validates [email], stores it in the encrypted settings and enables Wikipedia for [modelId]. */
    fun saveWikipediaEmailAndEnable(modelId: String, email: String): Boolean {
        if (models.none { it.id == modelId && it.supportsTools }) return false
        val normalized = WikipediaEmail.normalize(email)
        if (!WikipediaEmail.isValid(normalized)) return false
        settings.update(urgent = true) {
            it.withWikipediaEmail(normalized).withWikipediaTool(modelId, true)
        }
        _wikipediaEmailPrompt.value = null
        return true
    }

    /** Enables Wikipedia for [modelId] without setting a contact email. */
    fun enableWikipediaWithoutEmail(modelId: String) {
        if (models.none { it.id == modelId && it.supportsTools }) return
        settings.update(urgent = true) { it.withWikipediaTool(modelId, true) }
        _wikipediaEmailPrompt.value = null
    }

    /** Saves [email] when editing the Wikipedia contact email (blank clears the active email). */
    fun saveWikipediaEmail(email: String): Boolean {
        val normalized = WikipediaEmail.normalize(email)
        if (normalized.isNotEmpty() && !WikipediaEmail.isValid(normalized)) return false
        settings.update(urgent = true) { it.withWikipediaEmail(normalized) }
        _wikipediaEmailPrompt.value = null
        return true
    }

    /** Clears the active Wikipedia contact email while retaining previously entered addresses for auto-fill. */
    fun clearWikipediaEmail() {
        settings.update(urgent = true) { it.withWikipediaEmail("") }
        _wikipediaEmailPrompt.value = null
    }

    /** True when [modelId] has a temperature, a longest reply or a context size of its own, or a field holds an entry for one. */
    fun hasOwnValues(modelId: String): Boolean =
        temperature(modelId).isNotEmpty() || replyLength(modelId).isNotEmpty() || contexts.containsKey(modelId)

    /**
     * Back to the model's own temperature and longest reply and to the automatic context: both
     * fields are emptied, whatever was in them. The system prompt is not a value with a default
     * but something the user wrote, and stays.
     */
    fun restoreDefaults(modelId: String) {
        useDefaultTemperature(modelId)
        onContextChoice(modelId, null)
        useDefaultReplyLength(modelId)
    }

    /** Whether a model has a system prompt, for its row in Settings. */
    enum class SystemPromptState { SET, NONE, NOT_POSSIBLE }

    /**
     * What the row of a model says about its settings: the values a reply would be written
     * with now, the model's own where nothing is set.
     */
    data class ModelSummary(val temperature: String, val replyTokens: String, val systemPrompt: SystemPromptState)

    /** The summary of [model] under the settings [stored]. */
    fun summary(model: ModelSpec, stored: AppSettings): ModelSummary = ModelSummary(
        temperature = TemperatureInput.format(stored.sampling(model).temperature.coerceAtLeast(0f), syncLocaleSeparator()),
        replyTokens = wholeNumber(stored.maxNewTokens(model, contextLimits.limit(model, contextLimits.chosen(model, stored.contextTokens(model.id))))),
        systemPrompt = when {
            !model.supportsSystemPrompt -> SystemPromptState.NOT_POSSIBLE
            stored.systemPrompt(model.id).isEmpty() -> SystemPromptState.NONE
            else -> SystemPromptState.SET
        },
    )

    /** Concise connection-check state shown in the Wikipedia summary row under Settings -> Tools. */
    enum class WikipediaProbeSummary { NONE, CHECKING, CONNECTED, FAILED }

    /**
     * What the Wikipedia row under Settings -> Tools says: the active MediaWiki endpoint URL,
     * how many offered tool-capable models have Wikipedia turned on, and the live connection-check
     * summary when a custom endpoint is active.
     */
    data class WikipediaSummary(
        val endpointUrl: String,
        val enabledModelCount: Int,
        val probe: WikipediaProbeSummary,
    )

    /** The summary of the Wikipedia tool configuration under [stored] and [probeStatus]. */
    fun wikipediaSummary(
        stored: AppSettings,
        probeStatus: WikipediaProbeStatus = WikipediaProbeStatus.Idle,
    ): WikipediaSummary {
        val activeEndpoint = stored.wikipediaEndpoint
        val probe = if (activeEndpoint.isDefault || probeStatus.probedEndpoint() != activeEndpoint) {
            WikipediaProbeSummary.NONE
        } else {
            when (probeStatus) {
                WikipediaProbeStatus.Idle -> WikipediaProbeSummary.NONE
                is WikipediaProbeStatus.CheckingSearch,
                is WikipediaProbeStatus.CheckingArticle,
                -> WikipediaProbeSummary.CHECKING
                is WikipediaProbeStatus.Passed -> WikipediaProbeSummary.CONNECTED
                is WikipediaProbeStatus.SearchFailed,
                is WikipediaProbeStatus.ArticleFailed,
                -> WikipediaProbeSummary.FAILED
            }
        }
        return WikipediaSummary(
            endpointUrl = activeEndpoint.baseUrl,
            enabledModelCount = toolCapableModels.count { stored.tools(it.id).wikipedia },
            probe = probe,
        )
    }

    private fun WikipediaProbeStatus.probedEndpoint(): WikipediaEndpoint? = when (this) {
        WikipediaProbeStatus.Idle -> null
        is WikipediaProbeStatus.CheckingSearch -> endpoint
        is WikipediaProbeStatus.SearchFailed -> endpoint
        is WikipediaProbeStatus.CheckingArticle -> endpoint
        is WikipediaProbeStatus.ArticleFailed -> endpoint
        is WikipediaProbeStatus.Passed -> endpoint
    }

    /**
     * What the Brave Search row under Settings -> Tools says: whether an API key is saved in
     * `brave-key.enc` and how many offered tool-capable models have Brave Search turned on.
     */
    data class BraveSearchSummary(
        val hasApiKey: Boolean,
        val enabledModelCount: Int,
    )

    /** The summary of the Brave Search configuration under [stored] and [hasApiKey]. */
    fun braveSearchSummary(stored: AppSettings, hasApiKey: Boolean): BraveSearchSummary =
        BraveSearchSummary(
            hasApiKey = hasApiKey,
            enabledModelCount = toolCapableModels.count { stored.tools(it.id).braveSearch },
        )

    /**
     * What the Web fetch row under Settings -> Tools says: whether all domains are allowed, how
     * many domains are in `Allowed domains`, and how many offered tool-capable models have Web
     * fetch turned on.
     */
    data class WebFetchSummary(
        val allowAllDomains: Boolean,
        val allowedDomainCount: Int,
        val enabledModelCount: Int,
    )

    /** The summary of the Web fetch tool configuration under [stored]. */
    fun webFetchSummary(stored: AppSettings): WebFetchSummary =
        WebFetchSummary(
            allowAllDomains = stored.webFetch.allowAllDomains,
            allowedDomainCount = stored.webFetch.allowedDomains.size,
            enabledModelCount = toolCapableModels.count { stored.tools(it.id).webFetch },
        )

    fun loadIssueShown() = settings.loadIssueShown()

    private companion object {
        const val SECONDS_SAID_AS_MINUTES = 90
        const val SECONDS_SAID_AS_HOURS = 90 * 60
    }
}
