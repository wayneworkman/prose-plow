package us.theworkmans.proseplow.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import us.theworkmans.proseplow.core.brave.BraveFreshness
import us.theworkmans.proseplow.core.brave.BraveSafeSearch
import us.theworkmans.proseplow.core.brave.BraveSearchPreferences
import us.theworkmans.proseplow.core.chat.MessageLifetime
import us.theworkmans.proseplow.core.chat.PinnedChatLifetime
import us.theworkmans.proseplow.core.model.ModelSpec
import us.theworkmans.proseplow.core.model.ReplyLength
import us.theworkmans.proseplow.core.model.SamplingParams
import us.theworkmans.proseplow.core.tools.ModelTools
import us.theworkmans.proseplow.core.web.WebDomain
import us.theworkmans.proseplow.core.web.WebFetchPreferences
import us.theworkmans.proseplow.core.wikipedia.WikipediaEmail
import us.theworkmans.proseplow.core.wikipedia.WikipediaEndpoint
import us.theworkmans.proseplow.security.KeyDestroyedException
import java.io.IOException

/**
 * What the user has set for one model in place of the model's own values. Every property is
 * optional, and null means "as the catalogue has it": a model whose defaults improve in a later
 * build then improves for everyone who never changed them.
 *
 * Another value the user may set per model (top-p, top-k, a repetition penalty, the length of a
 * reply) is another nullable property here, another line in [applyTo] if it is a sampling value,
 * and another field of the model's object in [SettingsCodec]. Nothing else changes shape.
 *
 * @property temperature the sampling temperature, from [MIN_TEMPERATURE] to [MAX_TEMPERATURE].
 *   0 always takes the most likely token; higher values make the choice more varied.
 * @property contextTokens the size the user chose as the most the model's context may grow to,
 *   in tokens; null is automatic. What a model on a device can be given is not known here:
 *   the choice is held to it where it is used.
 * @property maxNewTokens the longest reply, in tokens. What a model accepts depends on the
 *   model (see [ReplyLength]), which this class does not know: it only holds a value that could
 *   be some model's, and [AppSettings.maxNewTokens] is where a model's own limits are applied.
 */
data class ModelOverrides(val temperature: Float? = null, val maxNewTokens: Int? = null, val contextTokens: Int? = null) {
    init {
        require(contextTokens == null || isPossibleContext(contextTokens)) { "A context has at least $MIN_CONTEXT_TOKENS tokens" }
        require(temperature == null || isValidTemperature(temperature)) { "A temperature is a number from $MIN_TEMPERATURE to $MAX_TEMPERATURE" }
        require(maxNewTokens == null || isPossibleReplyLength(maxNewTokens)) { "A reply is at least ${ReplyLength.MIN_TOKENS} tokens long" }
    }

    /** True when nothing is set, so that there is nothing to store for the model. */
    val isDefault: Boolean get() = temperature == null && maxNewTokens == null && contextTokens == null

    /**
     * The sampling a reply is generated with: [defaults], the model's own from the catalogue,
     * with only what the user set replaced.
     */
    fun applyTo(defaults: SamplingParams): SamplingParams = if (temperature == null) defaults else defaults.copy(temperature = temperature)

    companion object {
        const val MIN_TEMPERATURE: Float = 0f
        const val MAX_TEMPERATURE: Float = 2f

        fun isValidTemperature(value: Float): Boolean = value.isFinite() && value >= MIN_TEMPERATURE && value <= MAX_TEMPERATURE

        /** No context is smaller than this, whatever the model. */
        const val MIN_CONTEXT_TOKENS: Int = 1024

        /** True when [tokens] could be a context size of some model. */
        fun isPossibleContext(tokens: Int): Boolean = tokens >= MIN_CONTEXT_TOKENS

        /** True when [tokens] could be the longest reply of some model: not below the least any model accepts. */
        fun isPossibleReplyLength(tokens: Int): Boolean = tokens >= ReplyLength.MIN_TOKENS
    }
}

/**
 * The settings that are stored encrypted, which is all of them except the lock's own (those must
 * be readable while the app is locked and live in the lock configuration).
 *
 * A setting that is added later is a new property with a default, and a new field in
 * [SettingsCodec]; files written before it then still load. A secret, such as the access token
 * of a search service, needs nothing more than that: the whole file is sealed. It must only be
 * left out of [toString], as the prompts are.
 *
 * @property systemPrompts the system prompt of each model that has one, by model id. A model
 *   without an entry has none.
 * @property modelOverrides what the user set in place of a model's own values, by model id. Only
 *   models with something set have an entry.
 * @property notificationsAsked the user has been asked once whether the app may post
 *   notifications, and is not asked again.
 * @property messageLifetime how long messages are kept. This is the setting itself; the lock
 *   configuration holds a readable copy of it for what is deleted while the app is locked, which
 *   every unlock writes again from this one.
 * @property keepModelMemory whether the model's memory of a conversation is saved, encrypted,
 *   when the app leaves the screen or locks, and read back at the next unlock: on by default.
 *   Nothing needs it while the app is locked, so it lives here and not in the lock
 *   configuration. Where the platform cannot keep it safely it is never used, whatever it says.
 */
data class AppSettings(
    val systemPrompts: Map<String, String> = emptyMap(),
    val modelOverrides: Map<String, ModelOverrides> = emptyMap(),
    val modelTools: Map<String, ModelTools> = emptyMap(),
    val wikipediaEndpoint: WikipediaEndpoint = WikipediaEndpoint.DEFAULT,
    val wikipediaEmail: String = "",
    val wikipediaEmailHistory: List<String> = emptyList(),
    val wikipediaAllowWhileLocked: Boolean = false,
    val braveSearch: BraveSearchPreferences = BraveSearchPreferences(),
    val webFetch: WebFetchPreferences = WebFetchPreferences(),
    val notificationsAsked: Boolean = false,
    val notificationsSuppressed: Boolean = false,
    val microphoneSuppressed: Boolean = false,
    val exactAlarmsSuppressed: Boolean = false,
    val permissionLastUsedMillis: Map<String, Long> = emptyMap(),
    val messageLifetime: MessageLifetime = MessageLifetime.DEFAULT,
    val pinnedChatLifetime: PinnedChatLifetime = PinnedChatLifetime.DEFAULT,
    val keepModelMemory: Boolean = true,
) {

    /** These settings once the user has been asked whether the app may post notifications. */
    fun withNotificationsAsked(): AppSettings = if (notificationsAsked) this else copy(notificationsAsked = true)

    /** These settings with [suppressed] recording whether optional notifications are blocked in-app on Android 9 to 12. */
    fun withNotificationsSuppressed(suppressed: Boolean): AppSettings =
        if (notificationsSuppressed == suppressed) this else copy(notificationsSuppressed = suppressed)

    /** These settings with [suppressed] recording whether voice input is blocked in-app on Android 9 to 12. */
    fun withMicrophoneSuppressed(suppressed: Boolean): AppSettings =
        if (microphoneSuppressed == suppressed) this else copy(microphoneSuppressed = suppressed)

    /** These settings with [suppressed] recording whether exact alarms are blocked in-app on Android 12 and later. */
    fun withExactAlarmsSuppressed(suppressed: Boolean): AppSettings =
        if (exactAlarmsSuppressed == suppressed) this else copy(exactAlarmsSuppressed = suppressed)

    /** The last trusted epoch-millisecond timestamp recorded for [permissionId], or null when never used. */
    fun permissionLastUsed(permissionId: String): Long? = permissionLastUsedMillis[permissionId]

    /**
     * These settings with [epochMillis] recorded as the last-used timestamp of [permissionId] when
     * [permissionId] is a valid identifier and [epochMillis] is positive.
     */
    fun withPermissionLastUsed(permissionId: String, epochMillis: Long): AppSettings {
        if (!isValidPermissionId(permissionId) || epochMillis <= 0L) return this
        val existing = permissionLastUsedMillis[permissionId]
        if (existing != null && epochMillis <= existing) return this
        if (existing == null && permissionLastUsedMillis.size >= MAX_TRACKED_PERMISSIONS) return this
        return copy(permissionLastUsedMillis = permissionLastUsedMillis + (permissionId to epochMillis))
    }

    /** The system prompt set for [modelId], or an empty string. */
    fun systemPrompt(modelId: String): String = systemPrompts[modelId].orEmpty()

    /** These settings with [text] as the system prompt of [modelId]; an empty text removes it. */
    fun withSystemPrompt(modelId: String, text: String): AppSettings =
        copy(systemPrompts = if (text.isEmpty()) systemPrompts - modelId else systemPrompts + (modelId to text))

    /** What the user set for [modelId]; nothing, for a model without an entry. */
    fun overrides(modelId: String): ModelOverrides = modelOverrides[modelId] ?: ModelOverrides()

    /**
     * These settings with [temperature] as the temperature of [modelId]; null goes back to the
     * model's own. A model for which nothing is set any more loses its entry.
     */
    fun withTemperature(modelId: String, temperature: Float?): AppSettings {
        val updated = overrides(modelId).copy(temperature = temperature)
        return copy(modelOverrides = if (updated.isDefault) modelOverrides - modelId else modelOverrides + (modelId to updated))
    }

    /**
     * The sampling a reply from [model] is generated with now: the catalogue's values for that
     * model, with what the user set for it in their place.
     */
    fun sampling(model: ModelSpec): SamplingParams = overrides(model.id).applyTo(model.sampling)

    /**
     * These settings with [tokens] as the longest reply of [modelId]; null goes back to the
     * model's own. A model for which nothing is set any more loses its entry.
     */
    fun withMaxNewTokens(modelId: String, tokens: Int?): AppSettings {
        val updated = overrides(modelId).copy(maxNewTokens = tokens)
        return copy(modelOverrides = if (updated.isDefault) modelOverrides - modelId else modelOverrides + (modelId to updated))
    }

    /**
     * The longest reply [model] writes now, in tokens, when its context may become
     * [contextLimit] tokens long on this device under the user's choice of size: what the user
     * set if that lies within the limits that follow from it (see [ReplyLength.range]), and the
     * catalogue's value otherwise. A stored value outside the limits is not moved to the
     * nearest limit: it is a value nobody chose for this model as it is now (how long its
     * context may become depends on the build, the device and the size chosen, all of which
     * can change), so the model's own applies, itself held to the limits.
     */
    fun maxNewTokens(model: ModelSpec, contextLimit: Int): Int {
        val range = ReplyLength.range(contextLimit)
        return overrides(model.id).maxNewTokens?.takeIf { it in range } ?: model.defaultMaxNewTokens.coerceAtMost(range.last.coerceAtLeast(1))
    }

    /** The size the user chose for the context of [modelId], or null for automatic. */
    fun contextTokens(modelId: String): Int? = overrides(modelId).contextTokens

    /** These settings with [tokens] as the chosen context size of [modelId]; null is automatic. */
    fun withContextTokens(modelId: String, tokens: Int?): AppSettings {
        val updated = overrides(modelId).copy(contextTokens = tokens)
        return copy(modelOverrides = if (updated.isDefault) modelOverrides - modelId else modelOverrides + (modelId to updated))
    }

    /** Which tool groups are turned on for [modelId]; all off for a model without an entry. */
    fun tools(modelId: String): ModelTools = modelTools[modelId] ?: ModelTools()

    /** These settings with the Markdown-files tool switch of [modelId] set to [enabled]. */
    fun withMarkdownFilesTool(modelId: String, enabled: Boolean): AppSettings {
        val updated = tools(modelId).copy(markdownFiles = enabled)
        return copy(modelTools = if (updated.isDefault) modelTools - modelId else modelTools + (modelId to updated))
    }

    /** These settings with the Wikipedia tool switch of [modelId] set to [enabled]. */
    fun withWikipediaTool(modelId: String, enabled: Boolean): AppSettings {
        val updated = tools(modelId).copy(wikipedia = enabled)
        return copy(modelTools = if (updated.isDefault) modelTools - modelId else modelTools + (modelId to updated))
    }

    /** These settings with the Calculator tool switch of [modelId] set to [enabled]. */
    fun withCalculatorTool(modelId: String, enabled: Boolean): AppSettings {
        val updated = tools(modelId).copy(calculator = enabled)
        return copy(modelTools = if (updated.isDefault) modelTools - modelId else modelTools + (modelId to updated))
    }

    /** These settings with the Brave Search tool switch of [modelId] set to [enabled]. */
    fun withBraveSearchTool(modelId: String, enabled: Boolean): AppSettings {
        val updated = tools(modelId).copy(braveSearch = enabled)
        return copy(modelTools = if (updated.isDefault) modelTools - modelId else modelTools + (modelId to updated))
    }

    /** These settings with the Web fetch tool switch of [modelId] set to [enabled]. */
    fun withWebFetchTool(modelId: String, enabled: Boolean): AppSettings {
        val updated = tools(modelId).copy(webFetch = enabled)
        return copy(modelTools = if (updated.isDefault) modelTools - modelId else modelTools + (modelId to updated))
    }

    /** These settings with the Timers tool switch of [modelId] set to [enabled]. */
    fun withTimersTool(modelId: String, enabled: Boolean): AppSettings {
        val updated = tools(modelId).copy(timers = enabled)
        return copy(modelTools = if (updated.isDefault) modelTools - modelId else modelTools + (modelId to updated))
    }

    /** These settings with the Recurring schedules tool switch of [modelId] set to [enabled]. */
    fun withSchedulesTool(modelId: String, enabled: Boolean): AppSettings {
        val updated = tools(modelId).copy(schedules = enabled)
        return copy(modelTools = if (updated.isDefault) modelTools - modelId else modelTools + (modelId to updated))
    }

    /** These settings with [block] controlling whether Web fetch blocks private, loopback and local network addresses. */
    fun withWebFetchBlockPrivateAddresses(block: Boolean): AppSettings =
        if (webFetch.blockPrivateAddresses == block) this else copy(webFetch = webFetch.copy(blockPrivateAddresses = block))

    /** These settings with [allowAll] controlling whether Web fetch may contact any domain without domain or provenance prompts. */
    fun withWebFetchAllowAllDomains(allowAll: Boolean): AppSettings =
        if (webFetch.allowAllDomains == allowAll) this else copy(webFetch = webFetch.copy(allowAllDomains = allowAll))

    /** These settings with [allow] controlling whether Web fetch may run during locked background wakeups for unprompted URLs. */
    fun withWebFetchAllowWhileLocked(allow: Boolean): AppSettings =
        if (webFetch.allowWhileLocked == allow) this else copy(webFetch = webFetch.copy(allowWhileLocked = allow))

    /**
     * These settings with [rawDomain] normalised and appended to [WebFetchPreferences.allowedDomains]
     * when valid, not already present, and below [WebDomain.MAX_ALLOWED_DOMAINS].
     */
    fun withAddedWebFetchDomain(rawDomain: String): AppSettings {
        val normalized = WebDomain.normalize(rawDomain) ?: return this
        if (normalized in webFetch.allowedDomains || webFetch.allowedDomains.size >= WebDomain.MAX_ALLOWED_DOMAINS) {
            return this
        }
        return copy(webFetch = webFetch.copy(allowedDomains = webFetch.allowedDomains + normalized))
    }

    /** These settings with [domain] removed from [WebFetchPreferences.allowedDomains]. */
    fun withRemovedWebFetchDomain(domain: String): AppSettings {
        val normalized = WebDomain.normalize(domain) ?: domain.trim().lowercase()
        if (normalized !in webFetch.allowedDomains) return this
        return copy(webFetch = webFetch.copy(allowedDomains = webFetch.allowedDomains - normalized))
    }

    /** These settings with [count] as the default Brave Search result count (`3`, `5` or `10`). */
    fun withBraveResultCount(count: Int): AppSettings =
        if (count !in BraveSearchPreferences.COUNT_CHOICES || braveSearch.defaultCount == count) {
            this
        } else {
            copy(braveSearch = braveSearch.copy(defaultCount = count))
        }

    /** These settings with [safeSearch] as the Brave Search SafeSearch filtering level. */
    fun withBraveSafeSearch(safeSearch: BraveSafeSearch): AppSettings =
        if (braveSearch.safeSearch == safeSearch) this else copy(braveSearch = braveSearch.copy(safeSearch = safeSearch))

    /** These settings with [freshness] as the default Brave Search time filter. */
    fun withBraveFreshness(freshness: BraveFreshness): AppSettings =
        if (braveSearch.freshness == freshness) this else copy(braveSearch = braveSearch.copy(freshness = freshness))

    /** These settings with [alwaysAllow] controlling whether Brave Search sends queries without asking each time. */
    fun withBraveAlwaysAllow(alwaysAllow: Boolean): AppSettings =
        if (braveSearch.alwaysAllow == alwaysAllow) this else copy(braveSearch = braveSearch.copy(alwaysAllow = alwaysAllow))

    /** These settings with [allow] controlling whether Brave Search may run during locked background wakeups. */
    fun withBraveAllowWhileLocked(allow: Boolean): AppSettings =
        if (braveSearch.allowWhileLocked == allow) this else copy(braveSearch = braveSearch.copy(allowWhileLocked = allow))

    /** These settings with [endpoint] as the global MediaWiki endpoint for all models with Wikipedia turned on. */
    fun withWikipediaEndpoint(endpoint: WikipediaEndpoint): AppSettings =
        if (wikipediaEndpoint == endpoint) this else copy(wikipediaEndpoint = endpoint)

    /** These settings with [allow] controlling whether Wikipedia may run during locked background wakeups. */
    fun withWikipediaAllowWhileLocked(allow: Boolean): AppSettings =
        if (wikipediaAllowWhileLocked == allow) this else copy(wikipediaAllowWhileLocked = allow)

    /**
     * These settings with [email] as the optional Wikipedia `User-Agent` contact address. Blank
     * clears the active address while keeping [wikipediaEmailHistory] for future selection; a valid
     * address becomes the active address and moves to the front of [wikipediaEmailHistory].
     */
    fun withWikipediaEmail(email: String): AppSettings {
        val normalized = WikipediaEmail.normalize(email)
        if (normalized.isEmpty()) return copy(wikipediaEmail = "")
        if (!WikipediaEmail.isValid(normalized)) return this
        val updatedHistory = buildList {
            add(normalized)
            for (existing in wikipediaEmailHistory) {
                if (!existing.equals(normalized, ignoreCase = true) && size < WikipediaEmail.MAX_HISTORY_SIZE) {
                    add(existing)
                }
            }
        }
        return copy(wikipediaEmail = normalized, wikipediaEmailHistory = updatedHistory)
    }

    /** Says which models have a prompt and whether a custom endpoint or email is set, never their text: none may end up in a log. */
    override fun toString(): String =
        "AppSettings(systemPrompts for ${systemPrompts.keys}, modelOverrides=$modelOverrides, modelTools=$modelTools, " +
            "wikipediaCustomEndpoint=${!wikipediaEndpoint.isDefault}, " +
            "wikipediaEmailSet=${wikipediaEmail.isNotEmpty()}, wikipediaEmailHistoryCount=${wikipediaEmailHistory.size}, " +
            "wikipediaAllowWhileLocked=$wikipediaAllowWhileLocked, " +
            "braveSearch=$braveSearch, " +
            "webFetchAllowedDomainsCount=${webFetch.allowedDomains.size}, " +
            "webFetchAllowAllDomains=${webFetch.allowAllDomains}, " +
            "webFetchBlockPrivateAddresses=${webFetch.blockPrivateAddresses}, " +
            "webFetchAllowWhileLocked=${webFetch.allowWhileLocked}, " +
            "notificationsAsked=$notificationsAsked, notificationsSuppressed=$notificationsSuppressed, " +
            "microphoneSuppressed=$microphoneSuppressed, exactAlarmsSuppressed=$exactAlarmsSuppressed, " +
            "permissionLastUsedKeys=${permissionLastUsedMillis.keys}, messageLifetime=$messageLifetime, " +
            "pinnedChatLifetime=$pinnedChatLifetime, keepModelMemory=$keepModelMemory)"

    companion object {
        const val PERMISSION_NOTIFICATIONS: String = "notifications"
        const val PERMISSION_LOCAL_NETWORK: String = "local_network"
        const val PERMISSION_MICROPHONE: String = "microphone"
        const val PERMISSION_EXACT_ALARMS: String = "exact_alarms"
        const val MAX_PERMISSION_ID_LENGTH: Int = 64
        const val MAX_TRACKED_PERMISSIONS: Int = 32

        /** True when [id] is a short lowercase ASCII permission key suitable for `settings.enc`. */
        fun isValidPermissionId(id: String): Boolean =
            id.length in 1..MAX_PERMISSION_ID_LENGTH &&
                id.all { it in 'a'..'z' || it in '0'..'9' || it == '_' }
    }
}

/**
 * The stored form of [AppSettings]: JSON with a schema version next to the settings.
 *
 * ```
 * {"schemaVersion": 1, "settings": {
 *     "systemPrompts": {"<model id>": "<text>", ...},
 *     "models": {"<model id>": {"temperature": 0.7, "maxNewTokens": 512, "contextTokens": 8192}, ...},
 *     "notificationsAsked": true, "messageLifetimeHours": 720, "keepModelMemory": false}}
 * ```
 *
 * `keepModelMemory` is only written when it is false (the default is true), and was added
 * without a new schema version: a file without it means the default. A value that is not a
 * boolean is left out and counted, and then reads as false: what the user may have switched off
 * is not switched on again by a value that cannot be read. [SettingsStore.open] then takes the
 * readable copy the lock keeps instead, when there is one.
 *
 * `messageLifetimeHours` is how long chats are kept after their first message, in hours, 0 for
 * Never ([MessageLifetime.storedHours]); it is only written when it is not the default (168, 7
 * days), and was added without a new schema version: a file without it falls back to legacy
 * `messageLifetimeDays` when present (1, 7, 30, 90 or 0) and otherwise means the default. A
 * value that is not one of the choices is left out (the default applies) and counted.
 *
 * `notificationsAsked` is only written once it is true, and was added, like `models`, without a
 * new schema version: a file without it means what it always meant.
 *
 * `models` holds what the user set per model ([ModelOverrides]); a value that is not set is not
 * written. It was added without a new schema version, because a file without it means exactly
 * what it always meant: nothing set.
 *
 * Reading is forgiving in the same way as for sessions: fields this version does not know are
 * ignored, in the settings and in every model's object; a field of the wrong type takes its
 * default; and a value that cannot be used (a system prompt that is not text, a temperature that
 * is not a number or lies outside its range, a longest reply that is not a whole number or is
 * shorter than any model's shortest) is left out, which for these means the model's own, and
 * counted. [decode] reports whether everything was read, so that the store can
 * keep a copy of the file before it writes over it.
 */
object SettingsCodec {

    /** The version [encode] writes. */
    const val SCHEMA_VERSION: Int = 1

    /** What [decode] made of stored settings. */
    sealed interface Decoded {

        /**
         * @property schemaVersion the version found in the stored text.
         * @property skippedEntries how many stored values were left out because they could not
         *   be read.
         * @property messageLifetimeRead false when a limit for messages was stored but could not
         *   be used: [AppSettings.messageLifetime] is then the default only because nothing
         *   better was known, and must not be acted on (see [SettingsStore.open]). True when it
         *   was read, and when none was stored, which means the default.
         * @property keepModelMemoryRead false when `keepModelMemory` was stored but is not a
         *   boolean: [AppSettings.keepModelMemory] is then false only because nothing better was
         *   known (see [SettingsStore.open]). True when it was read, and when none was stored,
         *   which means on.
         */
        data class Readable(
            val settings: AppSettings,
            val schemaVersion: Int,
            val skippedEntries: Int = 0,
            val messageLifetimeRead: Boolean = true,
            val pinnedLifetimeRead: Boolean = true,
            val keepModelMemoryRead: Boolean = true,
        ) : Decoded {
            /** True when [settings] is everything that was stored. */
            val complete: Boolean get() = skippedEntries == 0 && schemaVersion <= SCHEMA_VERSION
        }

        /** The text is not stored settings. */
        data object Unreadable : Decoded
    }

    fun encode(settings: AppSettings): String = buildJsonObject {
        put("schemaVersion", SCHEMA_VERSION)
        putJsonObject("settings") {
            putJsonObject("systemPrompts") {
                for ((modelId, text) in settings.systemPrompts) put(modelId, text)
            }
            putJsonObject("models") {
                for ((modelId, overrides) in settings.modelOverrides) {
                    putJsonObject(modelId) {
                        overrides.temperature?.let { put("temperature", it) }
                        overrides.maxNewTokens?.let { put("maxNewTokens", it) }
                        overrides.contextTokens?.let { put("contextTokens", it) }
                    }
                }
            }
            if (settings.modelTools.isNotEmpty()) {
                putJsonObject("tools") {
                    for ((modelId, tools) in settings.modelTools) {
                        if (!tools.isDefault) {
                            putJsonObject(modelId) {
                                if (tools.markdownFiles) put("markdownFiles", true)
                                if (tools.wikipedia) put("wikipedia", true)
                                if (tools.calculator) put("calculator", true)
                                if (tools.braveSearch) put("braveSearch", true)
                                if (tools.webFetch) put("webFetch", true)
                                if (tools.timers) put("timers", true)
                                if (tools.schedules) put("schedules", true)
                            }
                        }
                    }
                }
            }
            if (!settings.braveSearch.isDefault) {
                putJsonObject("braveSearch") {
                    if (settings.braveSearch.defaultCount != BraveSearchPreferences.DEFAULT_COUNT) {
                        put("defaultCount", settings.braveSearch.defaultCount)
                    }
                    if (settings.braveSearch.safeSearch != BraveSafeSearch.DEFAULT) {
                        put("safeSearch", settings.braveSearch.safeSearch.apiValue)
                    }
                    if (settings.braveSearch.freshness != BraveFreshness.DEFAULT) {
                        put("freshness", settings.braveSearch.freshness.apiValue)
                    }
                    if (settings.braveSearch.alwaysAllow) {
                        put("alwaysAllow", true)
                    }
                    if (settings.braveSearch.allowWhileLocked) {
                        put("allowWhileLocked", true)
                    }
                }
            }
            if (!settings.webFetch.isDefault) {
                putJsonObject("webFetch") {
                    if (settings.webFetch.allowedDomains.isNotEmpty()) {
                        putJsonArray("allowedDomains") {
                            for (domain in settings.webFetch.allowedDomains) add(JsonPrimitive(domain))
                        }
                    }
                    if (settings.webFetch.allowAllDomains) {
                        put("allowAllDomains", true)
                    }
                    if (!settings.webFetch.blockPrivateAddresses) {
                        put("blockPrivateAddresses", false)
                    }
                    if (settings.webFetch.allowWhileLocked) {
                        put("allowWhileLocked", true)
                    }
                }
            }
            if (!settings.wikipediaEndpoint.isDefault) {
                put("wikipediaEndpoint", settings.wikipediaEndpoint.baseUrl)
            }
            if (settings.wikipediaEmail.isNotEmpty()) {
                put("wikipediaEmail", settings.wikipediaEmail)
            }
            if (settings.wikipediaEmailHistory.isNotEmpty()) {
                putJsonArray("wikipediaEmailHistory") {
                    for (entry in settings.wikipediaEmailHistory) add(JsonPrimitive(entry))
                }
            }
            if (settings.wikipediaAllowWhileLocked) {
                put("wikipediaAllowWhileLocked", true)
            }
            if (settings.notificationsAsked) put("notificationsAsked", true)
            if (settings.notificationsSuppressed) put("notificationsSuppressed", true)
            if (settings.microphoneSuppressed) put("microphoneSuppressed", true)
            if (settings.exactAlarmsSuppressed) put("exactAlarmsSuppressed", true)
            if (settings.permissionLastUsedMillis.isNotEmpty()) {
                putJsonObject("permissionLastUsedMillis") {
                    for ((id, millis) in settings.permissionLastUsedMillis) {
                        if (AppSettings.isValidPermissionId(id) && millis > 0L) {
                            put(id, millis)
                        }
                    }
                }
            }
            if (settings.messageLifetime != MessageLifetime.DEFAULT) put("messageLifetimeHours", settings.messageLifetime.storedHours)
            if (settings.pinnedChatLifetime != PinnedChatLifetime.DEFAULT) {
                put("pinnedLifetimeHours", settings.pinnedChatLifetime.storedHours)
            }
            if (!settings.keepModelMemory) put("keepModelMemory", false)
        }
    }.toString()

    fun decode(text: String): Decoded {
        val root = try {
            Json.parseToJsonElement(text) as? JsonObject
        } catch (_: IllegalArgumentException) {
            // A SerializationException is one.
            null
        } ?: return Decoded.Unreadable
        val version = (root["schemaVersion"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull ?: return Decoded.Unreadable
        if (version < 1) return Decoded.Unreadable
        val stored = root["settings"] as? JsonObject ?: return Decoded.Unreadable

        var skipped = 0
        val prompts = LinkedHashMap<String, String>()
        when (val storedPrompts = stored["systemPrompts"]) {
            null -> Unit
            is JsonObject -> for ((modelId, value) in storedPrompts) {
                val prompt = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
                if (prompt == null) skipped++ else if (prompt.isNotEmpty()) prompts[modelId] = prompt
            }
            else -> skipped++
        }

        val overrides = LinkedHashMap<String, ModelOverrides>()
        when (val storedModels = stored["models"]) {
            null -> Unit
            is JsonObject -> for ((modelId, value) in storedModels) {
                val model = value as? JsonObject
                if (model == null) {
                    skipped++
                    continue
                }
                var temperature: Float? = null
                val storedTemperature = model["temperature"]
                if (storedTemperature != null) {
                    temperature = (storedTemperature as? JsonPrimitive)?.takeUnless { it.isString }?.floatOrNull
                        ?.takeIf(ModelOverrides::isValidTemperature)
                    if (temperature == null) skipped++
                }
                var maxNewTokens: Int? = null
                val storedMaxNewTokens = model["maxNewTokens"]
                if (storedMaxNewTokens != null) {
                    // A whole number written as one: 512.0, "512" and 5e2 are not what this app writes.
                    maxNewTokens = (storedMaxNewTokens as? JsonPrimitive)?.takeUnless { it.isString }?.content?.toIntOrNull()
                        ?.takeIf(ModelOverrides::isPossibleReplyLength)
                    if (maxNewTokens == null) skipped++
                }
                var contextTokens: Int? = null
                val storedContext = model["contextTokens"]
                if (storedContext != null) {
                    contextTokens = (storedContext as? JsonPrimitive)?.takeUnless { it.isString }?.content?.toIntOrNull()
                        ?.takeIf(ModelOverrides::isPossibleContext)
                    if (contextTokens == null) skipped++
                }
                val read = ModelOverrides(temperature = temperature, maxNewTokens = maxNewTokens, contextTokens = contextTokens)
                if (!read.isDefault) overrides[modelId] = read
            }
            else -> skipped++
        }
        val tools = LinkedHashMap<String, ModelTools>()
        when (val storedTools = stored["tools"]) {
            null -> Unit
            is JsonObject -> for ((modelId, value) in storedTools) {
                val model = value as? JsonObject
                if (model == null) {
                    skipped++
                    continue
                }
                var markdownFiles = false
                val storedMarkdown = model["markdownFiles"]
                if (storedMarkdown != null) {
                    val boolVal = (storedMarkdown as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
                    if (boolVal == null) skipped++ else markdownFiles = boolVal
                }
                var wikipedia = false
                val storedWiki = model["wikipedia"]
                if (storedWiki != null) {
                    val boolVal = (storedWiki as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
                    if (boolVal == null) skipped++ else wikipedia = boolVal
                }
                var calculator = false
                val storedCalc = model["calculator"]
                if (storedCalc != null) {
                    val boolVal = (storedCalc as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
                    if (boolVal == null) skipped++ else calculator = boolVal
                }
                var braveSearch = false
                val storedBrave = model["braveSearch"]
                if (storedBrave != null) {
                    val boolVal = (storedBrave as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
                    if (boolVal == null) skipped++ else braveSearch = boolVal
                }
                var webFetch = false
                val storedWeb = model["webFetch"]
                if (storedWeb != null) {
                    val boolVal = (storedWeb as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
                    if (boolVal == null) skipped++ else webFetch = boolVal
                }
                var timers = false
                val storedTimers = model["timers"]
                if (storedTimers != null) {
                    val boolVal = (storedTimers as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
                    if (boolVal == null) skipped++ else timers = boolVal
                }
                var schedules = false
                val storedSchedules = model["schedules"]
                if (storedSchedules != null) {
                    val boolVal = (storedSchedules as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
                    if (boolVal == null) skipped++ else schedules = boolVal
                }
                val read = ModelTools(
                    markdownFiles = markdownFiles,
                    wikipedia = wikipedia,
                    calculator = calculator,
                    braveSearch = braveSearch,
                    webFetch = webFetch,
                    timers = timers,
                    schedules = schedules,
                )
                if (!read.isDefault) tools[modelId] = read
            }
            else -> skipped++
        }
        var bravePrefs = BraveSearchPreferences()
        when (val storedBravePrefs = stored["braveSearch"]) {
            null -> Unit
            is JsonObject -> {
                var defaultCount = BraveSearchPreferences.DEFAULT_COUNT
                val rawCount = storedBravePrefs["defaultCount"]
                if (rawCount != null) {
                    val parsedCount = (rawCount as? JsonPrimitive)?.takeUnless { it.isString }?.content?.toIntOrNull()
                        ?.takeIf { it in BraveSearchPreferences.COUNT_CHOICES }
                    if (parsedCount == null) skipped++ else defaultCount = parsedCount
                }
                var safeSearch = BraveSafeSearch.DEFAULT
                val rawSafeSearch = storedBravePrefs["safeSearch"]
                if (rawSafeSearch != null) {
                    val parsedSafe = (rawSafeSearch as? JsonPrimitive)?.takeIf { it.isString }?.content
                        ?.let(BraveSafeSearch::fromApiValue)
                    if (parsedSafe == null) skipped++ else safeSearch = parsedSafe
                }
                var freshness = BraveFreshness.DEFAULT
                val rawFreshness = storedBravePrefs["freshness"]
                if (rawFreshness != null) {
                    val parsedFreshness = (rawFreshness as? JsonPrimitive)?.takeIf { it.isString }?.content
                        ?.let(BraveFreshness::fromStoredValue)
                    if (parsedFreshness == null) skipped++ else freshness = parsedFreshness
                }
                var alwaysAllow = false
                val rawAlwaysAllow = storedBravePrefs["alwaysAllow"]
                if (rawAlwaysAllow != null) {
                    val parsedAlwaysAllow = (rawAlwaysAllow as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
                    if (parsedAlwaysAllow == null) skipped++ else alwaysAllow = parsedAlwaysAllow
                }
                var allowWhileLocked = false
                val rawAllowWhileLocked = storedBravePrefs["allowWhileLocked"]
                if (rawAllowWhileLocked != null) {
                    val parsedAllowLocked = (rawAllowWhileLocked as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
                    if (parsedAllowLocked == null) skipped++ else allowWhileLocked = parsedAllowLocked
                }
                bravePrefs = BraveSearchPreferences(
                    defaultCount = defaultCount,
                    safeSearch = safeSearch,
                    freshness = freshness,
                    alwaysAllow = alwaysAllow,
                    allowWhileLocked = allowWhileLocked,
                )
            }
            else -> skipped++
        }
        var webFetchPrefs = WebFetchPreferences()
        when (val storedWebPrefs = stored["webFetch"]) {
            null -> Unit
            is JsonObject -> {
                val allowedDomains = ArrayList<String>()
                when (val rawDomains = storedWebPrefs["allowedDomains"]) {
                    null -> Unit
                    is JsonArray -> for (item in rawDomains) {
                        val normalized = (item as? JsonPrimitive)?.takeIf { it.isString }?.content?.let(WebDomain::normalize)
                        if (normalized == null) {
                            skipped++
                        } else if (normalized !in allowedDomains && allowedDomains.size < WebDomain.MAX_ALLOWED_DOMAINS) {
                            allowedDomains += normalized
                        }
                    }
                    else -> skipped++
                }
                var allowAllDomains = false
                val rawAllowAll = storedWebPrefs["allowAllDomains"]
                if (rawAllowAll != null) {
                    val parsedAllowAll = (rawAllowAll as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
                    if (parsedAllowAll == null) skipped++ else allowAllDomains = parsedAllowAll
                }
                var blockPrivateAddresses = true
                val rawBlockPrivate = storedWebPrefs["blockPrivateAddresses"]
                if (rawBlockPrivate != null) {
                    val parsedBlock = (rawBlockPrivate as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
                    if (parsedBlock == null) skipped++ else blockPrivateAddresses = parsedBlock
                }
                var allowWhileLocked = false
                val rawAllowWhileLocked = storedWebPrefs["allowWhileLocked"]
                if (rawAllowWhileLocked != null) {
                    val parsedAllowLocked = (rawAllowWhileLocked as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
                    if (parsedAllowLocked == null) skipped++ else allowWhileLocked = parsedAllowLocked
                }
                webFetchPrefs = WebFetchPreferences(
                    allowedDomains = allowedDomains,
                    allowAllDomains = allowAllDomains,
                    blockPrivateAddresses = blockPrivateAddresses,
                    allowWhileLocked = allowWhileLocked,
                )
            }
            else -> skipped++
        }
        var wikipediaEndpoint = WikipediaEndpoint.DEFAULT
        val storedWikiEndpoint = stored["wikipediaEndpoint"]
        if (storedWikiEndpoint != null) {
            val rawEndpoint = (storedWikiEndpoint as? JsonPrimitive)?.takeIf { it.isString }?.content
            when (val parsed = rawEndpoint?.let(WikipediaEndpoint::parse)) {
                WikipediaEndpoint.Parsed.Default -> wikipediaEndpoint = WikipediaEndpoint.DEFAULT
                is WikipediaEndpoint.Parsed.Valid -> wikipediaEndpoint = parsed.endpoint
                null, is WikipediaEndpoint.Parsed.Invalid -> skipped++
            }
        }
        var wikipediaEmail = ""
        val storedWikiEmail = stored["wikipediaEmail"]
        if (storedWikiEmail != null) {
            val textVal = (storedWikiEmail as? JsonPrimitive)?.takeIf { it.isString }?.content?.let(WikipediaEmail::normalize)
            if (textVal != null && (textVal.isEmpty() || WikipediaEmail.isValid(textVal))) {
                wikipediaEmail = textVal
            } else {
                skipped++
            }
        }
        val wikipediaEmailHistory = ArrayList<String>()
        when (val storedHistory = stored["wikipediaEmailHistory"]) {
            null -> Unit
            is JsonArray -> for (item in storedHistory) {
                val entry = (item as? JsonPrimitive)?.takeIf { it.isString }?.content?.let(WikipediaEmail::normalize)
                if (entry == null || !WikipediaEmail.isValid(entry)) {
                    skipped++
                } else if (wikipediaEmailHistory.none { it.equals(entry, ignoreCase = true) } &&
                    wikipediaEmailHistory.size < WikipediaEmail.MAX_HISTORY_SIZE
                ) {
                    wikipediaEmailHistory += entry
                }
            }
            else -> skipped++
        }
        if (wikipediaEmail.isNotEmpty() && wikipediaEmailHistory.none { it.equals(wikipediaEmail, ignoreCase = true) }) {
            wikipediaEmailHistory.add(0, wikipediaEmail)
            while (wikipediaEmailHistory.size > WikipediaEmail.MAX_HISTORY_SIZE) {
                wikipediaEmailHistory.removeAt(wikipediaEmailHistory.lastIndex)
            }
        }
        var wikipediaAllowWhileLocked = false
        val storedWikiAllowLocked = stored["wikipediaAllowWhileLocked"]
        if (storedWikiAllowLocked != null) {
            val value = (storedWikiAllowLocked as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
            if (value == null) skipped++ else wikipediaAllowWhileLocked = value
        }
        var asked = false
        val storedAsked = stored["notificationsAsked"]
        if (storedAsked != null) {
            val value = (storedAsked as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
            if (value == null) skipped++ else asked = value
        }
        var notificationsSuppressed = false
        val storedNotificationsSuppressed = stored["notificationsSuppressed"]
        if (storedNotificationsSuppressed != null) {
            val value = (storedNotificationsSuppressed as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
            if (value == null) {
                skipped++
                notificationsSuppressed = true
            } else {
                notificationsSuppressed = value
            }
        }
        var microphoneSuppressed = false
        val storedMicrophoneSuppressed = stored["microphoneSuppressed"]
        if (storedMicrophoneSuppressed != null) {
            val value = (storedMicrophoneSuppressed as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
            if (value == null) {
                skipped++
                microphoneSuppressed = true
            } else {
                microphoneSuppressed = value
            }
        }
        var exactAlarmsSuppressed = false
        val storedExactAlarmsSuppressed = stored["exactAlarmsSuppressed"]
        if (storedExactAlarmsSuppressed != null) {
            val value = (storedExactAlarmsSuppressed as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
            if (value == null) {
                skipped++
                exactAlarmsSuppressed = true
            } else {
                exactAlarmsSuppressed = value
            }
        }
        val permissionLastUsed = LinkedHashMap<String, Long>()
        when (val storedLastUsed = stored["permissionLastUsedMillis"]) {
            null -> Unit
            is JsonObject -> for ((permId, rawMillis) in storedLastUsed) {
                val millis = (rawMillis as? JsonPrimitive)?.takeUnless { it.isString }?.content?.toLongOrNull()
                    ?.takeIf { it > 0L }
                if (!AppSettings.isValidPermissionId(permId) || millis == null) {
                    skipped++
                } else if (permId in permissionLastUsed || permissionLastUsed.size < AppSettings.MAX_TRACKED_PERMISSIONS) {
                    permissionLastUsed[permId] = millis
                } else {
                    skipped++
                }
            }
            else -> skipped++
        }
        var lifetime = MessageLifetime.DEFAULT
        var lifetimeRead = true
        val storedLifetimeHours = stored["messageLifetimeHours"]
        if (storedLifetimeHours != null) {
            val value = (storedLifetimeHours as? JsonPrimitive)?.takeUnless { it.isString }?.content?.toIntOrNull()?.let(MessageLifetime::fromStoredHours)
            if (value == null) {
                skipped++
                lifetimeRead = false
            } else {
                lifetime = value
            }
        } else {
            val storedLegacyDays = stored["messageLifetimeDays"]
            if (storedLegacyDays != null) {
                val value = (storedLegacyDays as? JsonPrimitive)?.takeUnless { it.isString }?.content?.toIntOrNull()?.let(MessageLifetime::fromLegacyStoredDays)
                if (value == null) {
                    skipped++
                    lifetimeRead = false
                } else {
                    lifetime = value
                }
            }
        }
        var pinnedLifetime = PinnedChatLifetime.DEFAULT
        var pinnedLifetimeRead = true
        val storedPinnedLifetimeHours = stored["pinnedLifetimeHours"]
        if (storedPinnedLifetimeHours != null) {
            val value = (storedPinnedLifetimeHours as? JsonPrimitive)?.takeUnless { it.isString }?.content
                ?.toIntOrNull()?.let(PinnedChatLifetime::fromStoredHours)
            if (value == null) {
                skipped++
                pinnedLifetimeRead = false
            } else {
                pinnedLifetime = value
            }
        }
        var keepMemory = true
        var keepMemoryRead = true
        val storedKeepMemory = stored["keepModelMemory"]
        if (storedKeepMemory != null) {
            val value = (storedKeepMemory as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
            if (value == null) {
                skipped++
                keepMemory = false
                keepMemoryRead = false
            } else {
                keepMemory = value
            }
        }
        return Decoded.Readable(
            AppSettings(
                systemPrompts = prompts,
                modelOverrides = overrides,
                modelTools = tools,
                wikipediaEndpoint = wikipediaEndpoint,
                wikipediaEmail = wikipediaEmail,
                wikipediaEmailHistory = wikipediaEmailHistory,
                wikipediaAllowWhileLocked = wikipediaAllowWhileLocked,
                braveSearch = bravePrefs,
                webFetch = webFetchPrefs,
                notificationsAsked = asked,
                notificationsSuppressed = notificationsSuppressed,
                microphoneSuppressed = microphoneSuppressed,
                exactAlarmsSuppressed = exactAlarmsSuppressed,
                permissionLastUsedMillis = permissionLastUsed,
                messageLifetime = lifetime,
                pinnedChatLifetime = pinnedLifetime,
                keepModelMemory = keepMemory,
            ),
            version,
            skipped,
            messageLifetimeRead = lifetimeRead,
            pinnedLifetimeRead = pinnedLifetimeRead,
            keepModelMemoryRead = keepMemoryRead,
        )
    }
}

/**
 * The settings of an unlocked session: read once when the session opens, kept in memory, and
 * written back, encrypted, whenever they change. There is no Save: every change is stored.
 *
 * A settings file that cannot be read, or only in part, never stops the app: it starts with what
 * could be read (or the defaults), says so in [loadIssue], and the file as it was is kept as a
 * copy before the first change is written over it.
 */
class SettingsStore private constructor(
    private val file: SealedFile,
    private val writer: CoalescingWriter,
    initial: AppSettings,
    issue: LoadIssue?,
) {
    /** What was wrong with the stored settings when they were loaded. */
    enum class LoadIssue {
        /** The file could not be read at all; the defaults are in use. */
        UNREADABLE,

        /** Some of the file could not be read, or a newer version of the app wrote it. */
        PARTLY_READ,
    }

    private val _settings = MutableStateFlow(initial)
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    private val _loadIssue = MutableStateFlow(issue)

    /** Set when the stored settings could not be read completely, until the user has been told. */
    val loadIssue: StateFlow<LoadIssue?> = _loadIssue.asStateFlow()

    fun loadIssueShown() {
        _loadIssue.value = null
    }

    /**
     * Changes the settings and has them written. May be called from any thread; changes are
     * applied, and written, in the order of the calls.
     *
     * @param urgent false while the user is typing: the file then follows within the writer's
     *   lazy interval instead of being written for every character.
     */
    @Synchronized
    fun update(urgent: Boolean = false, transform: (AppSettings) -> AppSettings) {
        val current = _settings.value
        val updated = transform(current)
        if (updated == current) return
        _settings.value = updated
        writer.submit(WRITER_KEY, urgent) { file.write(SettingsCodec.encode(updated).toByteArray(Charsets.UTF_8)) }
        if (updated.wikipediaEndpoint != current.wikipediaEndpoint) {
            wikipediaEndpointChanged()
        }
        if (updated.systemPrompts != current.systemPrompts || updated.modelTools != current.modelTools) {
            val candidates = current.systemPrompts.keys + updated.systemPrompts.keys + current.modelTools.keys + updated.modelTools.keys
            val changed = candidates.filter {
                current.systemPrompt(it) != updated.systemPrompt(it) || current.tools(it) != updated.tools(it)
            }
            for (modelId in changed) systemPromptChanged(modelId)
        }
    }

    /** Told whenever the global Wikipedia endpoint changes so any in-memory article cache is cleared at once. */
    private var wikipediaEndpointChanged: () -> Unit = {}

    @Synchronized
    fun whenWikipediaEndpointChanges(action: () -> Unit) {
        wikipediaEndpointChanged = action
    }

    /** Told of every change of a model's system prompt; see [whenSystemPromptChanges]. */
    private var systemPromptChanged: (modelId: String) -> Unit = {}

    /**
     * [action] is called, on the thread of the [update] and before it returns, with the id of
     * every model whose system prompt that update changed or cleared. One listener: the session,
     * which makes sure that no saved memory of the model keeps the text of the prompt that was
     * replaced (a memory holds the whole prompt, the system prompt included).
     */
    @Synchronized
    fun whenSystemPromptChanges(action: (modelId: String) -> Unit) {
        systemPromptChanged = action
    }

    companion object {
        /** The key of the settings file in the [CoalescingWriter]. */
        const val WRITER_KEY: String = "settings"

        /**
         * Reads the stored settings. Blocking; called when a session is opened.
         *
         * How long messages are kept decides what is deleted, so its default (7 days) is only
         * taken from settings that were read and simply do not name a limit. When the limit is
         * not known from them (there is no settings file, it cannot be read, or the stored value
         * is not a choice), [knownMessageLifetime] is used instead: the readable copy the lock
         * keeps, which follows the setting. It is then written into the settings with their next
         * change, so that the two agree again. Without one either, the default applies.
         *
         * Whether the model's memory is kept is treated the same way, so that the switch never
         * falls back to on when the user may have turned it off: when the settings cannot say
         * (there is no settings file, it cannot be read, or the stored value is not a boolean),
         * [knownKeepModelMemory] is used, the readable copy the lock keeps (the app always has
         * one). Without one, a file that is missing or cannot be read means the defaults, as
         * before, and a value that is not a boolean means off.
         *
         * @throws IOException when the file is there but could not be read from the disk.
         */
        @Throws(IOException::class)
        fun open(
            file: SealedFile,
            writer: CoalescingWriter,
            knownMessageLifetime: MessageLifetime? = null,
            knownKeepModelMemory: Boolean? = null,
            knownPinnedLifetime: PinnedChatLifetime? = null,
        ): SettingsStore {
            val fallback = knownMessageLifetime ?: MessageLifetime.DEFAULT
            val pinnedFallback = knownPinnedLifetime ?: PinnedChatLifetime.DEFAULT
            val decoded = when (val read = file.read()) {
                SealedRead.Missing -> return SettingsStore(
                    file, writer,
                    AppSettings(
                        messageLifetime = fallback,
                        pinnedChatLifetime = pinnedFallback,
                        keepModelMemory = knownKeepModelMemory ?: AppSettings().keepModelMemory,
                    ),
                    issue = null,
                )
                SealedRead.Undecryptable -> SettingsCodec.Decoded.Unreadable
                is SealedRead.Opened -> try {
                    SettingsCodec.decode(read.plaintext.toString(Charsets.UTF_8))
                } finally {
                    read.plaintext.fill(0)
                }
            }
            if (decoded is SettingsCodec.Decoded.Readable && decoded.complete) {
                file.contentUnderstood()
                return SettingsStore(file, writer, decoded.settings, issue = null)
            }
            val usable = (decoded as? SettingsCodec.Decoded.Readable)?.let { readable ->
                var settings = readable.settings
                if (!readable.messageLifetimeRead) settings = settings.copy(messageLifetime = fallback)
                if (!readable.pinnedLifetimeRead) settings = settings.copy(pinnedChatLifetime = pinnedFallback)
                if (!readable.keepModelMemoryRead) settings = settings.copy(keepModelMemory = knownKeepModelMemory ?: false)
                settings
            }
            try {
                file.keepCopy()
            } catch (e: KeyDestroyedException) {
                throw e
            } catch (_: IOException) {
                // No room for the copy now. The file is still not understood, so the first write
                // tries again and fails rather than replace it.
            }
            return when (decoded) {
                is SettingsCodec.Decoded.Readable -> SettingsStore(file, writer, checkNotNull(usable), LoadIssue.PARTLY_READ)
                SettingsCodec.Decoded.Unreadable -> SettingsStore(
                    file, writer,
                    AppSettings(
                        messageLifetime = fallback,
                        pinnedChatLifetime = pinnedFallback,
                        keepModelMemory = knownKeepModelMemory ?: AppSettings().keepModelMemory,
                    ),
                    LoadIssue.UNREADABLE,
                )
            }
        }
    }
}
