package us.theworkmans.proseplow.chat

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import us.theworkmans.proseplow.core.brave.BraveSearchDecision
import us.theworkmans.proseplow.core.chat.ChatErrorKind
import us.theworkmans.proseplow.core.chat.ChatSearchQuery
import us.theworkmans.proseplow.core.chat.ChatSearchScanner
import us.theworkmans.proseplow.core.chat.ChatSession
import us.theworkmans.proseplow.core.chat.MessageLifetime
import us.theworkmans.proseplow.core.chat.MessageStatus
import us.theworkmans.proseplow.core.chat.Role
import us.theworkmans.proseplow.core.chat.SessionSummary
import us.theworkmans.proseplow.core.chat.toChatError
import us.theworkmans.proseplow.core.engine.EngineState
import us.theworkmans.proseplow.core.prompt.PromptWhitespace
import us.theworkmans.proseplow.core.speech.ProseSpeechCleaner
import us.theworkmans.proseplow.core.speech.VoiceDraftAppender
import us.theworkmans.proseplow.core.tools.QwenToolFormat
import us.theworkmans.proseplow.core.web.WebFetchDecision
import us.theworkmans.proseplow.core.wikipedia.WikipediaEndpoint
import us.theworkmans.proseplow.data.SettingsStore

/** What the reply that is being written in the chat on screen is waiting for. */
sealed interface ReplyStatus {

    /** Its model is being loaded; [progress] runs from 0 to 1. */
    data class LoadingModel(val modelId: String, val progress: Float) : ReplyStatus

    /** The engine is getting ready (it may still be ending the reply before). */
    data object Preparing : ReplyStatus

    /** The model's saved memory of the conversation is being read back, in place of reading the conversation again. */
    data object Restoring : ReplyStatus

    /** The conversation is being read into the model's memory; [fraction] runs from 0 to 1. */
    data class Reading(val fraction: Float) : ReplyStatus

    /** The model is writing. */
    data object Writing : ReplyStatus

    /** A tool requested by the model is running. */
    data class UsingTool(val activity: ToolActivity) : ReplyStatus
}

/** What the strip under the top bar says about the model of the chat on screen. */
sealed interface ModelBanner {

    /** A model is being loaded, for no reply in particular. */
    data class Loading(val modelId: String, val progress: Float) : ModelBanner

    /** The chat's model could not be loaded; [detail] is technical. */
    data class Failed(val modelId: String, val detail: String) : ModelBanner

    /** The chat's model is not part of this build, so another has to be chosen before it can go on. */
    data class NotOffered(val modelId: String) : ModelBanner

    /** This build carries no model at all: chats can be read, and nothing can be answered. */
    data object NoModels : ModelBanner
}

/** A chat the user has asked to delete, until they confirm or cancel. */
data class DeleteRequest(val id: String, val title: String)

/**
 * A pinned chat whose first message is already older than [lifetime] ("Delete chats after"), so
 * unpinning it will delete it at once; shown until the user confirms or cancels.
 */
data class UnpinExpiredRequest(val id: String, val title: String, val lifetime: MessageLifetime)

/**
 * One matching chat in the drawer's full-text search results, with an optional single-line
 * [snippet] around the first body or draft match.
 */
data class ChatSearchHit(val summary: SessionSummary, val snippet: String? = null)

/**
 * What the chat screen and the list of chats show.
 *
 * @property chat the controller's state: the chats, the one on screen, the reply in flight.
 * @property editingMessageId the user message whose text is in the input field to be changed.
 * @property deleteRequest set while the "Delete this chat?" dialog is showing.
 * @property unpinExpiredRequest set while the "Unpin and delete this chat?" dialog is showing.
 * @property linkRequest a link in an answer that the user tapped, while the app asks what to do
 *   with it.
 * @property writeFailure what went wrong with a write that failed, until it has been said.
 * @property settingsIssue set when the stored settings could not be read completely.
 * @property searchQuery the current text in the drawer's search bar (kept only in memory).
 * @property searchActive true while [searchQuery] holds non-blank search terms.
 * @property searchScanning true while unloaded encrypted chat files are still being scanned.
 * @property searchResults chats matching [searchQuery], in pinned-first recency order.
 */
data class ChatUiState(
    val chat: ChatState,
    val editingMessageId: String? = null,
    val deleteRequest: DeleteRequest? = null,
    val unpinExpiredRequest: UnpinExpiredRequest? = null,
    val linkRequest: String? = null,
    val writeFailure: String? = null,
    val settingsIssue: SettingsStore.LoadIssue? = null,
    val wikipediaEnabledModels: Set<String> = emptySet(),
    val braveSearchEnabledModels: Set<String> = emptySet(),
    val webFetchEnabledModels: Set<String> = emptySet(),
    val wikipediaEndpoint: WikipediaEndpoint = WikipediaEndpoint.DEFAULT,
    val searchQuery: String = "",
    val searchActive: Boolean = false,
    val searchScanning: Boolean = false,
    val searchResults: List<ChatSearchHit> = emptyList(),
    val voiceAvailable: Boolean = false,
    val voiceRecording: Boolean = false,
    val voiceTranscribing: Boolean = false,
    val voiceChatConfirmNeeded: Boolean = false,
    val voiceNotice: VoiceNotice? = null,
    val ttsAvailable: Boolean = false,
    val speakingMessageId: String? = null,
    val voiceOutputNotice: VoiceOutputNotice? = null,
    val activeTimerCount: Int = 0,
) {
    /** How many stored chats are currently pinned. */
    val pinnedCount: Int get() = chat.chats.count { it.pinned }

    /** The chat on screen, or null when it is one that cannot be read. */
    val session: ChatSession? get() = (chat.open as? OpenChat.Ready)?.session

    /** True when the chat on screen uses a tool-capable model with Wikipedia switched on. */
    val wikipediaOn: Boolean
        get() {
            val id = session?.modelId ?: return false
            return id in wikipediaEnabledModels && chat.models.any { it.id == id && it.supportsTools }
        }

    /** True when the chat on screen uses a tool-capable model with Brave Search switched on. */
    val braveSearchOn: Boolean
        get() {
            val id = session?.modelId ?: return false
            return id in braveSearchEnabledModels && chat.models.any { it.id == id && it.supportsTools }
        }

    /** True when the chat on screen uses a tool-capable model with Web fetch switched on. */
    val webFetchOn: Boolean
        get() {
            val id = session?.modelId ?: return false
            return id in webFetchEnabledModels && chat.models.any { it.id == id && it.supportsTools }
        }

    /** Outgoing `brave_search` query awaiting user confirmation, or null when none is pending. */
    val braveSearchRequest: BraveSearchPrompt? get() = chat.pendingBraveSearch

    /** Outgoing `web_fetch` URL awaiting user confirmation, or null when none is pending. */
    val webFetchRequest: WebFetchPrompt? get() = chat.pendingWebFetch

    /** True while a reply or one of its tool steps is running in the chat on screen. */
    val generating: Boolean get() = session?.isGenerating == true || chat.turn?.sessionId == chat.open.id

    /** True when the chat on screen can take a message: it is readable and its model is in this build. */
    val canWrite: Boolean get() = session?.let { chat.offers(it.modelId) } == true

    /** How many of the oldest messages the latest reply in this chat did not see; null when it saw all. */
    val trimmedMessages: Int? get() = chat.trimmedMessages[chat.open.id]?.takeIf { it > 0 }

    /** What became of the model's context for the latest reply in this chat; null when nothing did. */
    val contextNote: ContextNote? get() = chat.contextNotes[chat.open.id]

    /** What the reply being written here is waiting for; null when none is being written here. */
    val replyStatus: ReplyStatus?
        get() {
            val turn = chat.turn?.takeIf { it.sessionId == chat.open.id } ?: return null
            return when (val phase = turn.phase) {
                TurnPhase.Preparing -> (chat.engine as? EngineState.Loading)?.let { ReplyStatus.LoadingModel(it.modelId, it.progress) }
                    ?: if (chat.restoringMemory) ReplyStatus.Restoring else ReplyStatus.Preparing
                is TurnPhase.ReadingPrompt ->
                    ReplyStatus.Reading(if (phase.totalTokens > 0) (phase.evaluatedTokens.toFloat() / phase.totalTokens).coerceIn(0f, 1f) else 0f)
                TurnPhase.Writing -> ReplyStatus.Writing
                is TurnPhase.UsingTool -> ReplyStatus.UsingTool(phase.activity)
            }
        }

    /** What to say about the model under the top bar; null when there is nothing to say. */
    val modelBanner: ModelBanner?
        get() {
            val session = session ?: return null
            if (chat.models.isEmpty()) return ModelBanner.NoModels
            if (!chat.offers(session.modelId)) return ModelBanner.NotOffered(session.modelId)
            return when (val engine = chat.engine) {
                // A reply that is waiting for the model says so itself, where the reply will appear.
                is EngineState.Loading -> if (replyStatus is ReplyStatus.LoadingModel) null else ModelBanner.Loading(engine.modelId, engine.progress)
                // A reply that failed for this reason shows it as its own error, with Retry.
                is EngineState.Failed ->
                    if (engine.modelId == session.modelId && session.error?.kind != ChatErrorKind.MODEL_LOAD_FAILED && !generating) {
                        ModelBanner.Failed(engine.modelId, engine.error.toChatError(userMessageId = null).detail)
                    } else {
                        null
                    }
                EngineState.Unloaded, is EngineState.Ready -> null
            }
        }

    /**
     * True when the last turn has no answer and no error to show for it: the reply was stopped
     * before it wrote anything, or the app was closed before the reply began. The list then
     * offers to try again.
     */
    val offerRetry: Boolean
        get() {
            val session = session ?: return false
            if (generating || session.error != null || !canWrite) return false
            val last = session.messages.lastOrNull() ?: return false
            return last.role == Role.USER || last.role == Role.TOOL ||
                (last.status != MessageStatus.STREAMING && PromptWhitespace.isBlank(QwenToolFormat.stripToolCalls(last.text)))
        }
}

/**
 * The chat screen's ViewModel. The chats themselves, and the reply that may be running, live in
 * the [ChatController], which outlives this object; what is kept here is only what belongs to
 * the screen: the text in the input field, which message is being edited, and which dialog is
 * open.
 *
 * The input field's text is Compose state that is written synchronously as the user types, so
 * no character is lost to a round trip through a flow. It is never put into saved instance
 * state: a draft goes to the controller on every change and is stored encrypted with its chat,
 * which is where it comes back from after a lock or a restart.
 *
 * @param writeFailure what the session's writer last failed with.
 * @param onWriteFailureShown tells the session that the user has seen it.
 */
class ChatViewModel(
    private val controller: ChatController,
    private val settings: SettingsStore,
    writeFailure: StateFlow<String?>,
    private val onWriteFailureShown: () -> Unit,
    private val voiceInput: VoiceInputController? = null,
    private val voiceOutput: VoiceOutputController? = null,
    activeTimersCount: Flow<Int> = MutableStateFlow(0),
    initialActiveTimerCount: Int = 0,
) : ViewModel() {

    private data class Local(
        val editingMessageId: String? = null,
        val deleteRequest: DeleteRequest? = null,
        val unpinExpiredRequest: UnpinExpiredRequest? = null,
        val linkRequest: String? = null,
    )

    private data class SearchState(
        val version: Long = 0,
        val query: String = "",
        val active: Boolean = false,
        val scanning: Boolean = false,
        val titleMatches: Set<String> = emptySet(),
        val bodySnippets: Map<String, String> = emptyMap(),
    )

    private val local = MutableStateFlow(Local())
    private val search = MutableStateFlow(SearchState())
    private var searchJob: Job? = null
    private var searchVersion: Long = 0

    /** The time the chats are dated by ([ChatController.nowMillis]), for showing how long ago something changed. */
    fun nowMillis(): Long = controller.nowMillis()

    private val voiceState: StateFlow<VoiceInputUiState> =
        voiceInput?.state ?: MutableStateFlow(VoiceInputUiState())

    private val voiceOutState: StateFlow<VoiceOutputUiState> =
        voiceOutput?.state ?: MutableStateFlow(VoiceOutputUiState())

    private data class SpeechCombined(
        val loc: Local,
        val srch: SearchState,
        val voiceIn: VoiceInputUiState,
        val voiceOut: VoiceOutputUiState,
        val timerCount: Int,
    )

    private val localAndSearch = combine(local, search, voiceState, voiceOutState, activeTimersCount) { loc, srch, voiceIn, voiceOut, timerCount ->
        SpeechCombined(loc, srch, voiceIn, voiceOut, timerCount)
    }

    val state: StateFlow<ChatUiState> = combine(
        controller.state,
        localAndSearch,
        writeFailure,
        settings.loadIssue,
        settings.settings,
    ) { chat, combined, failure, issue, stored ->
        val loc = combined.loc
        val srch = combined.srch
        val voice = combined.voiceIn
        val voiceOut = combined.voiceOut
        val wikiModels = stored.modelTools.filterValues { it.wikipedia }.keys
        val braveModels = stored.modelTools.filterValues { it.braveSearch }.keys
        val webModels = stored.modelTools.filterValues { it.webFetch }.keys
        val hits = if (!srch.active) {
            emptyList()
        } else {
            chat.chats.mapNotNull { summary ->
                if (summary.id in srch.titleMatches || summary.id in srch.bodySnippets) {
                    ChatSearchHit(summary, srch.bodySnippets[summary.id])
                } else {
                    null
                }
            }
        }
        val activeId = chat.open.id
        ChatUiState(
            chat = chat,
            editingMessageId = loc.editingMessageId,
            deleteRequest = loc.deleteRequest,
            unpinExpiredRequest = loc.unpinExpiredRequest,
            linkRequest = loc.linkRequest,
            writeFailure = failure,
            settingsIssue = issue,
            wikipediaEnabledModels = wikiModels,
            braveSearchEnabledModels = braveModels,
            webFetchEnabledModels = webModels,
            wikipediaEndpoint = stored.wikipediaEndpoint,
            searchQuery = srch.query,
            searchActive = srch.active,
            searchScanning = srch.scanning,
            searchResults = hits,
            voiceAvailable = voice.available,
            voiceRecording = voice.isRecordingIn(activeId),
            voiceTranscribing = voice.isTranscribingTailIn(activeId),
            voiceChatConfirmNeeded = voice.pendingChatConfirmationId == activeId,
            voiceNotice = voice.notice,
            ttsAvailable = voiceOut.available,
            speakingMessageId = voiceOut.activeMessageIdIn(activeId),
            voiceOutputNotice = voiceOut.notice,
            activeTimerCount = combined.timerCount,
        )
    }.stateIn(
        viewModelScope,
        SharingStarted.Eagerly,
        ChatUiState(
            controller.state.value,
            writeFailure = writeFailure.value,
            settingsIssue = settings.loadIssue.value,
            wikipediaEnabledModels = settings.settings.value.modelTools.filterValues { it.wikipedia }.keys,
            braveSearchEnabledModels = settings.settings.value.modelTools.filterValues { it.braveSearch }.keys,
            webFetchEnabledModels = settings.settings.value.modelTools.filterValues { it.webFetch }.keys,
            wikipediaEndpoint = settings.settings.value.wikipediaEndpoint,
            voiceAvailable = voiceState.value.available,
            voiceRecording = voiceState.value.isRecordingIn(controller.state.value.open.id),
            voiceTranscribing = voiceState.value.isTranscribingTailIn(controller.state.value.open.id),
            voiceChatConfirmNeeded = voiceState.value.pendingChatConfirmationId == controller.state.value.open.id,
            voiceNotice = voiceState.value.notice,
            ttsAvailable = voiceOutState.value.available,
            speakingMessageId = voiceOutState.value.activeMessageIdIn(controller.state.value.open.id),
            voiceOutputNotice = voiceOutState.value.notice,
            activeTimerCount = initialActiveTimerCount,
        ),
    )

    /** One-off messages for a snackbar. */
    val notices: Flow<ChatNotice> = controller.notices

    /** The text in the input field: the chat's draft, or the message being edited. */
    var inputText: String by mutableStateOf(draftOf(controller.state.value))
        private set

    /** Whether [inputText] is something to send, by the controller's own rule ([ChatController.isBlankMessage]). */
    val inputSendable: Boolean get() = !ChatController.isBlankMessage(inputText)

    private val openId: String get() = controller.state.value.open.id

    /** The chat [inputText] belongs to. */
    private var shownId: String = openId

    init {
        voiceInput?.onActiveChatChanged(openId)
        voiceOutput?.onActiveChatChanged(openId)
        voiceInput?.setLiveSegmentSink { chatId, segment ->
            if (chatId != openId) {
                false
            } else {
                onInputChange(VoiceDraftAppender.appendSegment(inputText, segment))
                true
            }
        }
        viewModelScope.launch {
            controller.state.collect { chat ->
                voiceInput?.onActiveChatChanged(chat.open.id)
                voiceOutput?.onActiveChatChanged(chat.open.id)
                if (chat.turn != null || (chat.open as? OpenChat.Ready)?.session?.isGenerating == true) {
                    voiceInput?.abortImmediately()
                    voiceOutput?.stopImmediately()
                }
                val speakingId = voiceOutput?.state?.value?.activeMessageIdIn(chat.open.id)
                if (speakingId != null) {
                    val activeMsg = (chat.open as? OpenChat.Ready)?.session?.messages?.firstOrNull { it.id == speakingId }
                    if (activeMsg == null || activeMsg.status == MessageStatus.STREAMING) {
                        voiceOutput.stopImmediately()
                    }
                }
                val editing = local.value.editingMessageId
                if (chat.open.id != shownId) {
                    // Another chat is on screen: its own draft, and nothing of the chat before.
                    shownId = chat.open.id
                    local.update { it.copy(editingMessageId = null) }
                    inputText = draftOf(chat)
                } else if (editing != null && (chat.open as? OpenChat.Ready)?.session?.messages?.none { it.id == editing } != false) {
                    // The message being edited is no longer there.
                    cancelEdit()
                }
            }
        }
    }

    // --- The input field -----------------------------------------------------------------------

    fun onInputChange(text: String) {
        inputText = text
        if (local.value.editingMessageId == null) controller.setDraft(openId, text)
    }

    /** Sends the input field: as a new message, or as the new text of the message being edited. */
    fun send() {
        voiceInput?.abortImmediately()
        voiceOutput?.stopImmediately()
        val editing = local.value.editingMessageId
        if (editing == null) {
            if (controller.send(openId, inputText)) inputText = ""
        } else if (controller.edit(openId, editing, inputText)) {
            local.update { it.copy(editingMessageId = null) }
            inputText = draftOf(controller.state.value)
        }
    }

    fun stop() = controller.stop(openId)

    // --- Voice input & readout -----------------------------------------------------------------

    fun onVoiceMicTapped(): VoiceTapOutcome {
        voiceOutput?.stopImmediately()
        val voice = voiceInput ?: return VoiceTapOutcome.HANDLED
        if (!state.value.canWrite || state.value.generating) return VoiceTapOutcome.HANDLED
        return voice.onMicTapped(
            chatId = openId,
            isBlockedBySettingsStore = settings.settings.value.microphoneSuppressed,
        )
    }

    fun toggleReadAloud(assistantMessageId: String) {
        val out = voiceOutput ?: return
        if (out.state.value.activeMessageIdIn(openId) == assistantMessageId) {
            out.stopImmediately()
            return
        }
        val session = (controller.state.value.open as? OpenChat.Ready)?.session ?: return
        val message = session.messages.firstOrNull {
            it.id == assistantMessageId && it.role == Role.ASSISTANT && it.status != MessageStatus.STREAMING
        } ?: return
        if (!ProseSpeechCleaner.hasSpeakableProse(message.text)) return
        voiceInput?.abortImmediately()
        out.toggleReadAloud(chatId = session.id, messageId = message.id, rawMessageText = message.text)
    }

    fun voiceOutputNoticeShown() {
        voiceOutput?.noticeShown()
    }

    fun onVoicePermissionResult(granted: Boolean) {
        voiceInput?.onOsPermissionResult(openId, granted)
    }

    fun confirmVoiceInChat() {
        voiceInput?.confirmChatMicrophone(
            isBlockedBySettingsStore = settings.settings.value.microphoneSuppressed,
        )
    }

    fun dismissVoiceInChat() {
        voiceInput?.dismissChatMicrophone()
    }

    fun voiceNoticeShown() {
        voiceInput?.noticeShown()
    }

    // --- Messages ------------------------------------------------------------------------------

    fun retry() {
        voiceInput?.abortImmediately()
        voiceOutput?.stopImmediately()
        controller.retry(openId)
    }

    fun regenerate(assistantMessageId: String) {
        voiceInput?.abortImmediately()
        voiceOutput?.stopImmediately()
        controller.regenerate(openId, assistantMessageId)
    }

    fun continueReply(assistantMessageId: String) {
        voiceInput?.abortImmediately()
        voiceOutput?.stopImmediately()
        controller.continueReply(openId, assistantMessageId)
    }

    /**
     * Puts the text of the user message [messageId] into the input field to be changed. The
     * chat's unsent draft is left alone and comes back when the edit is sent or cancelled.
     */
    fun startEdit(messageId: String) {
        voiceInput?.abortImmediately()
        voiceOutput?.stopImmediately()
        val chat = controller.state.value
        val session = (chat.open as? OpenChat.Ready)?.session ?: return
        if (session.isGenerating || chat.turn?.sessionId == session.id) return
        val message = session.messages.firstOrNull { it.id == messageId && it.role == Role.USER } ?: return
        local.update { it.copy(editingMessageId = messageId) }
        inputText = message.text
    }

    fun cancelEdit() {
        voiceInput?.abortImmediately()
        voiceOutput?.stopImmediately()
        if (local.value.editingMessageId == null) return
        local.update { it.copy(editingMessageId = null) }
        inputText = draftOf(controller.state.value)
    }

    // --- Chats and models ----------------------------------------------------------------------

    fun newChat() {
        voiceInput?.abortImmediately()
        voiceOutput?.stopImmediately()
        controller.newChat()
    }

    fun openChat(id: String) {
        if (id != openId) {
            voiceInput?.abortImmediately()
            voiceOutput?.stopImmediately()
        }
        controller.openChat(id)
    }

    /** Asks before deleting the chat [id]; nothing is deleted until [confirmDelete]. */
    fun requestDelete(id: String) {
        val chat = controller.state.value
        val title = chat.chats.firstOrNull { it.id == id }?.title
            ?: (chat.open.takeIf { it.id == id } as? OpenChat.Unreadable)?.title
            ?: (chat.open.takeIf { it.id == id } as? OpenChat.Ready)?.session?.title
            ?: return
        local.update { it.copy(deleteRequest = DeleteRequest(id, title)) }
    }

    fun confirmDelete() {
        val request = local.value.deleteRequest ?: return
        local.update { it.copy(deleteRequest = null) }
        voiceInput?.onChatDeleted(request.id)
        voiceOutput?.onChatDeleted(request.id)
        controller.deleteChat(request.id)
    }

    fun dismissDelete() = local.update { it.copy(deleteRequest = null) }

    /**
     * Toggles the pin state of the stored chat [id]. Unpinning a chat whose first message is
     * already past the active "Delete chats after" limit opens [UnpinExpiredRequest] first so a
     * single tap cannot delete an old pinned chat by surprise.
     */
    fun requestTogglePin(id: String) {
        val summary = controller.state.value.chats.firstOrNull { it.id == id } ?: return
        if (!summary.pinned) {
            controller.setPinned(id, pinned = true)
            return
        }
        val deletingLimit = controller.unpinDeletingLifetime(id)
        if (deletingLimit != null) {
            local.update { it.copy(unpinExpiredRequest = UnpinExpiredRequest(id, summary.title, deletingLimit)) }
        } else {
            controller.setPinned(id, pinned = false)
        }
    }

    /** The user confirmed [UnpinExpiredRequest]: unpins and deletes the expired chat at once. */
    fun confirmUnpinExpired() {
        val request = local.value.unpinExpiredRequest ?: return
        local.update { it.copy(unpinExpiredRequest = null) }
        voiceInput?.onChatDeleted(request.id)
        voiceOutput?.onChatDeleted(request.id)
        controller.deleteChat(request.id)
    }

    fun dismissUnpinExpired() = local.update { it.copy(unpinExpiredRequest = null) }

    /**
     * Updates the drawer's full-text search query, matching chat titles and in-memory conversations
     * immediately and scanning unloaded encrypted chat files in the background inside a zeroable
     * buffer. Cancels any in-flight scan from the previous query.
     */
    fun onSearchQueryChange(query: String) {
        if (query == search.value.query) return
        searchJob?.cancel()
        searchJob = null
        val version = ++searchVersion
        val compiled = ChatSearchQuery.compile(query)
        if (compiled == null) {
            search.value = SearchState(version = version, query = query, active = false)
            return
        }
        val chats = controller.state.value.chats
        val titleMatches = HashSet<String>()
        val bodySnippets = HashMap<String, String>()
        val unloadedIds = ArrayList<String>()
        for (summary in chats) {
            val titleHit = ChatSearchScanner.matchesTitle(summary.title, compiled)
            if (titleHit) titleMatches += summary.id
            if (controller.isLoaded(summary.id)) {
                controller.inMemorySearchSnippet(summary.id, compiled)?.let { bodySnippets[summary.id] = it }
            } else if (!titleHit) {
                unloadedIds += summary.id
            }
        }
        if (unloadedIds.isEmpty()) {
            compiled.wipe()
            search.value = SearchState(
                version = version,
                query = query,
                active = true,
                scanning = false,
                titleMatches = titleMatches,
                bodySnippets = bodySnippets,
            )
            return
        }
        search.value = SearchState(
            version = version,
            query = query,
            active = true,
            scanning = true,
            titleMatches = titleMatches,
            bodySnippets = bodySnippets,
        )
        searchJob = controller.launchSearchScan(
            query = compiled,
            unloadedIds = unloadedIds,
            onMatch = { id, snippet ->
                search.update { current ->
                    if (current.version == version) {
                        current.copy(bodySnippets = current.bodySnippets + (id to snippet))
                    } else {
                        current
                    }
                }
            },
            onDone = {
                search.update { current ->
                    if (current.version == version) current.copy(scanning = false) else current
                }
            },
        )
    }

    /** Clears the drawer's search query and cancels any in-flight scan. */
    fun clearSearch() {
        if (search.value.query.isEmpty() && searchJob == null) return
        onSearchQueryChange("")
    }

    override fun onCleared() {
        voiceInput?.setLiveSegmentSink(null)
        searchJob?.cancel()
        searchJob = null
        super.onCleared()
    }

    fun selectModel(modelId: String) {
        voiceOutput?.stopImmediately()
        controller.selectModel(openId, modelId)
    }

    fun reloadModel() = controller.reloadModel()

    // --- Things said once ----------------------------------------------------------------------

    fun incompleteNoticeShown() = controller.incompleteNoticeShown(openId)

    fun settingsIssueShown() = settings.loadIssueShown()

    fun writeFailureShown() = onWriteFailureShown()

    /** A link in an answer was tapped: the screen asks before anything leaves the app. */
    fun onLinkTapped(uri: String) = local.update { it.copy(linkRequest = uri) }

    fun dismissLink() = local.update { it.copy(linkRequest = null) }

    /** Approves the pending `brave_search` query for this one call only. */
    fun allowBraveSearchOnce() = controller.decideBraveSearch(BraveSearchDecision.ALLOW_ONCE)

    /** Approves the pending `brave_search` query and all subsequent queries until the app locks. */
    fun allowBraveSearchForSession() = controller.decideBraveSearch(BraveSearchDecision.ALLOW_SESSION)

    /** Turns on persistent "Always allow" for Brave Search in `settings.enc` and approves the pending query. */
    fun alwaysAllowBraveSearch() = controller.decideBraveSearch(BraveSearchDecision.ALWAYS_ALLOW)

    /** Refuses to send the pending `brave_search` query over the network. */
    fun denyBraveSearch() = controller.decideBraveSearch(BraveSearchDecision.DENY)

    /** Approves fetching the pending `web_fetch` URL for this one call without changing `Allowed domains`. */
    fun allowWebFetchOnce() = controller.decideWebFetch(WebFetchDecision.ALLOW_ONCE)

    /** Adds the pending `web_fetch` domain to `Allowed domains` in `settings.enc` and proceeds with the fetch. */
    fun alwaysAllowWebFetchDomain() = controller.decideWebFetch(WebFetchDecision.ALWAYS_ALLOW_DOMAIN)

    /** Refuses to fetch the pending `web_fetch` URL. */
    fun denyWebFetch() = controller.decideWebFetch(WebFetchDecision.DENY)

    private fun draftOf(chat: ChatState): String = (chat.open as? OpenChat.Ready)?.session?.draft.orEmpty()
}
