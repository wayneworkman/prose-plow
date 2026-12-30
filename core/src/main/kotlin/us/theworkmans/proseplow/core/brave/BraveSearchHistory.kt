package us.theworkmans.proseplow.core.brave

import us.theworkmans.proseplow.core.chat.ChatSession
import us.theworkmans.proseplow.core.chat.Role
import us.theworkmans.proseplow.core.tools.QwenToolFormat

/**
 * One executed Brave web search derived directly from a [ChatSession]'s stored [Role.TOOL]
 * messages.
 *
 * Deriving search history from conversations guarantees that nothing is stored in a separate
 * history file or in `settings.enc`: deleting a chat, editing or regenerating an earlier turn, or
 * automatic chat expiry removes the corresponding search entries at the same time.
 *
 * @property messageId unique identifier of the [Role.TOOL] message that recorded this search.
 * @property sessionId identifier of the [ChatSession] containing this search.
 * @property chatTitle user-chosen or derived title of the chat (empty when untitled).
 * @property query sanitised single-line search query sent to `api.search.brave.com`.
 * @property modelId identifier of the model that issued the `brave_search` tool call.
 * @property timestampMillis epoch-millisecond timestamp recorded on the [Role.TOOL] message.
 * @property resultCount number of search results returned, or null when [failed] is true.
 * @property failed true when the search was approved and sent to Brave Search but failed with an
 *   API or network error.
 */
data class BraveSearchHistoryEntry(
    val messageId: String,
    val sessionId: String,
    val chatTitle: String,
    val query: String,
    val modelId: String,
    val timestampMillis: Long,
    val resultCount: Int?,
    val failed: Boolean,
)

/**
 * Pure-Kotlin extractor that derives executed [BraveSearchHistoryEntry] items from [ChatSession]
 * conversations while ignoring pre-network rejections (missing or invalid arguments, missing API
 * key, or user-declined queries).
 */
object BraveSearchHistory {

    /**
     * Extracts all executed `brave_search` calls from [session] in chronological message order,
     * attributing each search to the assistant step's stamped `modelId` so mid-chat model switches
     * keep accurate per-search attribution.
     */
    fun extractFromSession(session: ChatSession): List<BraveSearchHistoryEntry> {
        if (session.messages.isEmpty()) return emptyList()
        val resolvedTitle = session.title.ifEmpty { session.derivedTitle() }
        val entries = ArrayList<BraveSearchHistoryEntry>()
        var lastAssistantModelId: String? = null
        val pendingAssistantQueries = ArrayDeque<String>()

        for (message in session.messages) {
            when (message.role) {
                Role.USER -> pendingAssistantQueries.clear()
                Role.ASSISTANT -> {
                    if (!message.modelId.isNullOrEmpty()) {
                        lastAssistantModelId = message.modelId
                    }
                    pendingAssistantQueries.clear()
                    if (BraveSearchTools.BRAVE_SEARCH in message.text) {
                        for (call in QwenToolFormat.parseAssistantReply(message.text).calls) {
                            if (call.name == BraveSearchTools.BRAVE_SEARCH) {
                                val sanitized = call.arguments["query"]?.let(BraveSearchQuery::sanitize)
                                val validQuery = (sanitized as? BraveSearchQuery.Sanitized.Valid)?.query
                                pendingAssistantQueries.addLast(validQuery.orEmpty())
                            }
                        }
                    }
                }
                Role.TOOL -> {
                    if (message.toolName != BraveSearchTools.BRAVE_SEARCH) continue
                    val fallbackQuery = pendingAssistantQueries.removeFirstOrNull()?.takeIf { it.isNotEmpty() }
                    val effectiveModelId = message.modelId?.takeIf { it.isNotEmpty() }
                        ?: lastAssistantModelId
                        ?: session.modelId
                    val summary = message.toolSummary.orEmpty()
                    if (!message.toolFailed && summary.startsWith(BraveSearchTools.SEARCHED_SUMMARY_PREFIX)) {
                        val parsed = parseSearchedSummary(
                            afterPrefix = summary.removePrefix(BraveSearchTools.SEARCHED_SUMMARY_PREFIX),
                            fallbackQuery = fallbackQuery,
                            fallbackCount = message.candidateSources.size,
                        ) ?: continue
                        entries += BraveSearchHistoryEntry(
                            messageId = message.id,
                            sessionId = session.id,
                            chatTitle = resolvedTitle,
                            query = parsed.first,
                            modelId = effectiveModelId,
                            timestampMillis = message.createdAtMillis,
                            resultCount = parsed.second,
                            failed = false,
                        )
                    } else if (message.toolFailed && summary.startsWith(BraveSearchTools.FAILED_SUMMARY_PREFIX)) {
                        val query = summary.removePrefix(BraveSearchTools.FAILED_SUMMARY_PREFIX)
                            .takeIf { it.isNotEmpty() }
                            ?: fallbackQuery
                            ?: continue
                        entries += BraveSearchHistoryEntry(
                            messageId = message.id,
                            sessionId = session.id,
                            chatTitle = resolvedTitle,
                            query = query,
                            modelId = effectiveModelId,
                            timestampMillis = message.createdAtMillis,
                            resultCount = null,
                            failed = true,
                        )
                    } else if (message.toolFailed && summary == BraveSearchTools.LEGACY_FAILED_SUMMARY) {
                        val query = fallbackQuery ?: continue
                        entries += BraveSearchHistoryEntry(
                            messageId = message.id,
                            sessionId = session.id,
                            chatTitle = resolvedTitle,
                            query = query,
                            modelId = effectiveModelId,
                            timestampMillis = message.createdAtMillis,
                            resultCount = null,
                            failed = true,
                        )
                    }
                }
            }
        }
        return entries
    }

    /**
     * Extracts all executed `brave_search` entries across [sessions] and orders them newest-first.
     */
    fun extractAll(sessions: Iterable<ChatSession>): List<BraveSearchHistoryEntry> =
        sortNewestFirst(sessions.map(::extractFromSession))

    /**
     * Flattens per-session chronological entry lists into a single newest-first list, breaking
     * identical millisecond timestamps by reverse message order so later steps in the same turn
     * appear above earlier ones.
     */
    fun sortNewestFirst(chronologicalPerSession: Iterable<List<BraveSearchHistoryEntry>>): List<BraveSearchHistoryEntry> {
        val indexed = ArrayList<IndexedValue<BraveSearchHistoryEntry>>()
        var order = 0
        for (sessionEntries in chronologicalPerSession) {
            for (entry in sessionEntries) {
                indexed += IndexedValue(order++, entry)
            }
        }
        if (indexed.size <= 1) return indexed.map { it.value }
        indexed.sortWith(
            compareByDescending<IndexedValue<BraveSearchHistoryEntry>> { it.value.timestampMillis }
                .thenByDescending { it.index },
        )
        return indexed.map { it.value }
    }

    private fun parseSearchedSummary(
        afterPrefix: String,
        fallbackQuery: String?,
        fallbackCount: Int,
    ): Pair<String, Int>? {
        val countOpen = afterPrefix.lastIndexOf(" (")
        val parsedCount = if (countOpen > 0 && afterPrefix.endsWith(")")) {
            afterPrefix.substring(countOpen + 2, afterPrefix.length - 1).toIntOrNull()?.takeIf { it >= 0 }
        } else {
            null
        }
        if (parsedCount != null) {
            val query = afterPrefix.substring(0, countOpen)
            if (query.isNotEmpty()) return query to parsedCount
        }
        val query = afterPrefix.takeIf { it.isNotEmpty() } ?: fallbackQuery ?: return null
        return query to fallbackCount
    }
}
