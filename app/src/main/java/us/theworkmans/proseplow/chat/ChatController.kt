package us.theworkmans.proseplow.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import us.theworkmans.proseplow.core.brave.BraveSearchDecision
import us.theworkmans.proseplow.core.brave.BraveSearchTools
import us.theworkmans.proseplow.core.chat.ChatSearchQuery
import us.theworkmans.proseplow.core.chat.ChatSearchScanner
import us.theworkmans.proseplow.core.chat.ChatSearchScratch
import us.theworkmans.proseplow.core.chat.ChatSession
import us.theworkmans.proseplow.core.chat.Clock
import us.theworkmans.proseplow.core.chat.IdSource
import us.theworkmans.proseplow.core.chat.MessageExpiry
import us.theworkmans.proseplow.core.chat.MessageLifetime
import us.theworkmans.proseplow.core.chat.MessageStatus
import us.theworkmans.proseplow.core.chat.PinnedChatLifetime
import us.theworkmans.proseplow.core.chat.Role
import us.theworkmans.proseplow.core.chat.SessionSummary
import us.theworkmans.proseplow.core.chat.WikiSource
import us.theworkmans.proseplow.core.chat.generationRequest
import us.theworkmans.proseplow.core.engine.EngineError
import us.theworkmans.proseplow.core.engine.EngineState
import us.theworkmans.proseplow.core.engine.FinishReason
import us.theworkmans.proseplow.core.engine.GenerationEvent
import us.theworkmans.proseplow.core.engine.GenerationRequest
import us.theworkmans.proseplow.core.engine.InferenceEngine
import us.theworkmans.proseplow.core.engine.MemoryRestoreResult
import us.theworkmans.proseplow.core.engine.MemoryRestoreState
import us.theworkmans.proseplow.core.engine.MemoryVault
import us.theworkmans.proseplow.core.engine.ReadAheadResult
import us.theworkmans.proseplow.core.model.ModelCatalog
import us.theworkmans.proseplow.core.model.ModelSpec
import us.theworkmans.proseplow.core.model.SamplingParams
import us.theworkmans.proseplow.core.prompt.PromptWhitespace
import us.theworkmans.proseplow.core.tools.CalculatorTools
import us.theworkmans.proseplow.core.tools.QwenToolFormat
import us.theworkmans.proseplow.core.tools.ScheduleTools
import us.theworkmans.proseplow.core.tools.TimerTools
import us.theworkmans.proseplow.core.tools.ToolExecutor
import us.theworkmans.proseplow.core.web.WebFetchApprovalRequest
import us.theworkmans.proseplow.core.web.WebFetchDecision
import us.theworkmans.proseplow.core.web.WebFetchPromptReason
import us.theworkmans.proseplow.core.web.WebFetchTools
import us.theworkmans.proseplow.core.wikipedia.WikipediaTools
import us.theworkmans.proseplow.data.CoalescingWriter
import us.theworkmans.proseplow.data.MemoryConversation
import us.theworkmans.proseplow.data.MemoryConversations
import us.theworkmans.proseplow.data.RequestText
import us.theworkmans.proseplow.data.SessionIndex
import us.theworkmans.proseplow.data.SessionStore
import us.theworkmans.proseplow.security.KeyDestroyedException
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** The chat that is on screen. */
sealed interface OpenChat {
    val id: String

    /**
     * A chat that can be used.
     *
     * @property incomplete set when not everything that was stored of it could be read; a copy
     *   of its file as it was has been kept. Null once the user has been told.
     */
    data class Ready(val session: ChatSession, val incomplete: SessionStore.Incomplete? = null) : OpenChat {
        override val id: String get() = session.id
    }

    /**
     * A stored chat whose file cannot be read. Nothing is done to the file; all the user can do
     * with the chat is delete it.
     */
    data class Unreadable(override val id: String, val title: String) : OpenChat
}

/** Which kind of tool a turn is running right now, for the progress line under the streaming reply. */
enum class ToolActivity { MARKDOWN_FILES, WIKIPEDIA, CALCULATOR, BRAVE_SEARCH, WEB_FETCH, TIMERS, SCHEDULES }

/**
 * An outgoing `brave_search` query (`<= 120` characters, single-line) waiting for the user to
 * choose `Allow once`, `Allow all this session`, `Always allow` or `Deny`.
 */
data class BraveSearchPrompt(val sessionId: String, val query: String)

/**
 * An outgoing `web_fetch` target URL waiting for the user to choose `Allow once`,
 * `Always allow {domain}` or `Deny`.
 */
data class WebFetchPrompt(
    val sessionId: String,
    val url: String,
    val domain: String,
    val canAlwaysAllowDomain: Boolean,
    val reason: WebFetchPromptReason,
)

/** How far the reply that is being generated has got. */
sealed interface TurnPhase {

    /** Waiting for the model: it is being loaded ([ChatState.engine] says how far), or the engine is still busy. */
    data object Preparing : TurnPhase

    /** The conversation is being read into the model's memory: [evaluatedTokens] of [totalTokens]. */
    data class ReadingPrompt(val evaluatedTokens: Int, val totalTokens: Int) : TurnPhase

    /** The reply is being written. */
    data object Writing : TurnPhase

    /** A tool call requested by the model is running. */
    data class UsingTool(val activity: ToolActivity) : TurnPhase
}

/** The one reply that is being generated: for [assistantId] in the chat [sessionId]. */
data class Turn(val sessionId: String, val assistantId: String, val phase: TurnPhase)

/**
 * Everything the chat screens show, as one immutable value.
 *
 * @property chats the stored chats, the most recently changed first. A new chat joins the list
 *   with its first message or draft.
 * @property open the chat on screen.
 * @property turn the reply being generated, in whichever chat; null when none is.
 * @property engine what the inference engine is doing.
 * @property models the models this build offers, in the order the picker shows them.
 * @property contextNotes by chat id, what became of the model's context for the latest reply in
 *   that chat, when something did.
 * @property trimmedMessages by chat id, how many of the oldest messages the latest reply in that
 *   chat was generated without, because the conversation no longer fitted the model's context.
 * @property restoringMemory true while the engine reads a saved memory of a conversation back
 *   ([MemoryRestoreState.Restoring]); a reply waiting for it says so.
 */
data class ChatState(
    val chats: List<SessionSummary>,
    val open: OpenChat,
    val turn: Turn? = null,
    val engine: EngineState = EngineState.Unloaded,
    val models: List<ModelSpec> = emptyList(),
    val trimmedMessages: Map<String, Int> = emptyMap(),
    val contextNotes: Map<String, ContextNote> = emptyMap(),
    val restoringMemory: Boolean = false,
    val pendingBraveSearch: BraveSearchPrompt? = null,
    val pendingWebFetch: WebFetchPrompt? = null,
) {
    /** True when [modelId] is one of [models]. */
    fun offers(modelId: String): Boolean = models.any { it.id == modelId }
}

/**
 * What a reply from one model is asked for with, apart from the conversation itself. It is the
 * model's, not the chat's: a chat that switches models gets the other model's values with it.
 *
 * @property systemPrompt the system prompt set for the model, or null.
 * @property sampling how the next token is chosen: the model's own values from the catalogue
 *   with what the user set for this model in their place. It is always passed to the engine in
 *   full, so that what a reply was generated with never depends on a second place that knows
 *   the defaults.
 * @property maxNewTokens the longest the reply may get, in tokens: what the user set for this
 *   model, or the model's own. Passed in full for the same reason.
 */
data class ModelRequestSettings(
    val systemPrompt: String?,
    val sampling: SamplingParams,
    val maxNewTokens: Int,
    val maxContextTokens: Int? = null,
    val extraSystemText: String? = null,
    val tools: ToolExecutor? = null,
)

/**
 * What became of the model's context while the latest reply in a chat was prepared: said under
 * the conversation, like the note about messages that were left out.
 *
 * @property grownTo the size the context was given, in tokens, when it had to grow; null when
 *   it did not.
 * @property reread true when the whole conversation was read again for that.
 * @property limitedAt the size beyond which the context could not grow, when that was found
 *   out with this reply; null otherwise.
 * @property limitedByMemory true when the device's memory was the reason, false when a larger
 *   context could not be created.
 */
data class ContextNote(val grownTo: Int? = null, val reread: Boolean = false, val limitedAt: Int? = null, val limitedByMemory: Boolean = true)

/** Things that happened and are said once. */
enum class ChatNotice {
    /** A reply that was being written in another chat was stopped because this chat asked for one. */
    OTHER_REPLY_STOPPED,

    /** The chat that was to be opened is no longer stored. */
    CHAT_GONE,
}

/** Outcome of running a background countdown wakeup turn against an open [ChatController]. */
sealed interface UnlockedWakeupResult {
    /** The controller was busy, closing, or finishing behind the lock; nothing was added. */
    data object NotStarted : UnlockedWakeupResult

    /** The wakeup turn finished while unlocked (or leased) and is saved in its target chat. */
    data object Completed : UnlockedWakeupResult

    /**
     * The session locked before any tool call executed in the wakeup turn; partial wakeup messages
     * were rolled back so `WakeupRunner` can complete the wakeup offline into `pending-inbox/`.
     */
    data class InterruptedByLock(val priorSession: ChatSession?) : UnlockedWakeupResult
}

/**
 * The chats of an unlocked session and the one generation that may be running in them.
 *
 * It belongs to the session, not to a screen: a reply keeps being written while the user looks
 * at another chat or at the settings, a rotation does not touch it, and nothing in here needs a
 * screen to be there at all. Screens watch [state] and call the functions below.
 *
 * The rules it keeps:
 * - **One reply at a time.** The engine holds one model and one conversation. Asking for a reply
 *   while another chat is still getting one stops that other reply, which is kept as a stopped
 *   message ([ChatNotice.OTHER_REPLY_STOPPED]).
 * - **A reply never outlives its generation.** Whichever way a generation ends (finished, failed,
 *   stopped, cancelled with the session), its message is no longer marked as being written when
 *   this class is done with it.
 * - **One model in memory.** A model is loaded when the session opens (the model of the chat on
 *   screen), when the user picks one, and when a reply needs one. Opening another chat does not
 *   load anything, so looking through chats that use different models costs nothing.
 * - **Everything is saved as it changes.** Every change of a chat is handed to the
 *   [CoalescingWriter] at once: urgently for what the user did, lazily for the text of a reply
 *   as it streams and for a draft as it is typed. The index of chats follows.
 * - **A chat with nothing in it is not stored.** A new chat is listed and written with its first
 *   message or draft, and a chat that is left empty is forgotten when the user moves on.
 * - **Expired chats go.** Under the limit [lifetime] gives, chats whose first message has
 *   expired are deleted whole ([MessageExpiry]) when a stored chat is opened, every
 *   [expiryIntervalMillis] while the session lives (every minute in the app), when
 *   [expireMessages] is called (the setting was shortened), and as soon as a reply that was
 *   being written in that chat has ended, never during it. When the engine may hold the
 *   conversation of a chat that expired, its memory is marked not to be saved at once
 *   ([InferenceEngine.markNotToBeSaved]), before any request can be built, and the engine is
 *   made to forget it. (What expired before the unlock was removed before this class was made;
 *   see [SessionStore.expireAll].)
 * - **The model's saved memory comes back before the first request.** While [memoryVault] gives
 *   a vault, the memory saved of a chat is read back ([InferenceEngine.restoreMemory]) before a
 *   request of that chat is built, whenever the engine may not hold that chat already: after
 *   the unlock for the chat on screen once its model is loaded, and before the first request of
 *   any other chat. A request is built only after that call has returned. Every request carries
 *   its chat's [conversationKeyOf].
 * - **The next message finds the conversation read.** After an answer the engine reads the
 *   conversation ahead as the next message will render it ([InferenceEngine.readAhead]), for
 *   the chat whose answer it was: at once when the answer ended by itself (the model ended
 *   its turn, or a stop string), and for an answer that can be continued (cut off at its
 *   length limit, or stopped) only while the user has a new message in that chat (its draft
 *   is not blank), so that "Continue" stays quick if that is what they choose. It starts when
 *   the answer ends, and otherwise on the one user action that is taken as the user at work in
 *   that chat: a change of its draft. That starts it whenever it is wanted and not yet done:
 *   the draft of a continuable answer stops being blank; the answer ended out of sight, where
 *   nothing is read ahead, and the user types in that chat back in sight, whether the draft
 *   was blank or not; or a read-ahead of it was stopped on the way (leaving the screen stops
 *   one), and the engine then reads on from where it stopped. Once one has read up to the next
 *   message, or the engine found nothing to do, later keystrokes start nothing. Only while
 *   [mayReadAhead] allows (the app is in sight and unlocked), never because a chat was
 *   opened or the app came back, and never while a reply is being written. Everything goes
 *   before it: a reply of any kind, a prune or deletion that makes the engine forget, a model
 *   load, a change of system prompt and the lock stop it without waiting for it, and the
 *   engine itself stops it at the end of the chunk it is reading for a request or a save.
 *   Nothing on screen changes for it.
 * - **No memory is saved of text that is gone.** This class is the session's
 *   [MemoryConversations]: it tells the store what a conversation is now, and answers "no such
 *   conversation" for a chat whose stored messages were removed or changed (an edit, an answer
 *   asked for again, a retry, an expiry) until the engine has read a request built after that
 *   change. So a save at a lock that comes before that request cannot keep the old text. A
 *   change of a system prompt is such a change too ([systemPromptChanged]): the prompt is part
 *   of what the engine holds. And it tells the store two system prompts: the one the last
 *   request of the conversation that the engine read carried, which a save binds the memory
 *   to, and the one a request would carry now, which the check at the next unlock compares
 *   that with. So a memory made with another prompt is refused at the next unlock even where
 *   its deletion never happened, and even where the hiding above was missed.
 *
 * Threading: everything except the constructor, [shutdown], [conversation], [requestsBuilt],
 * [heldConversationKey] and [holdsSavableConversation] is called on the main dispatcher and all state is confined to it. The
 * constructor reads the chat that was on screen last from the disk, so it is called off the
 * main thread, when the session is opened.
 *
 * @param opened the index of chats as the store has just reconciled it.
 * @param requestSettings what the settings hold for a model right now. It is asked for every
 *   reply when the reply is about to be generated, so a change in Settings applies from the next
 *   answer, whether that is a new message, an answer asked for again or one that is continued.
 * @param models the models this build offers.
 * @param onReplyFinished called on the main dispatcher when the model has finished a reply by
 *   itself (it reached its end, a stop string or its length limit), not when one was stopped or
 *   failed.
 * @param lifetime how long messages are kept, as the settings say now; asked at every pass.
 *   [clock] is the time they are dated and aged by.
 * @param expiryIntervalMillis how often expired messages are looked for while the session lives
 *   ([EXPIRY_INTERVAL_MILLIS] in the app); null for no timer. The unit tests leave it out,
 *   because a timer that repeats for ever never lets virtual time come to rest.
 * @param memoryVault where the engine finds the model's saved memory now; null while none may be
 *   restored (the switch is off, the platform cannot keep one, the session is closing).
 * @param onTurnEnded called on the main dispatcher whenever a reply has ended, however it ended,
 *   and no other reply has begun in its place.
 * @param onMemoryRestored called on the main dispatcher when the engine's memory was read back
 *   from the saved one, or already was it.
 * @param deleteSavedMemory deletes whatever saved memory there is, of whichever chat, without
 *   the key; blocking, run by the writer. For a change of a system prompt
 *   ([systemPromptChanged]).
 * @param mayReadAhead asked on the main dispatcher before a read-ahead is started: false while
 *   the app is out of sight, and behind the lock.
 */
class ChatController(
    private val store: SessionStore,
    private val writer: CoalescingWriter,
    private val engine: InferenceEngine,
    private val models: List<ModelSpec>,
    opened: SessionStore.Opened,
    private val requestSettings: (model: ModelSpec) -> ModelRequestSettings,
    private val clock: Clock,
    private val ids: IdSource,
    private val mainDispatcher: CoroutineDispatcher,
    private val ioDispatcher: CoroutineDispatcher,
    private val onReplyFinished: () -> Unit = {},
    private val lifetime: () -> MessageLifetime = { MessageLifetime.NEVER },
    private val expiryIntervalMillis: Long? = null,
    private val memoryVault: () -> MemoryVault? = { null },
    private val onTurnEnded: () -> Unit = {},
    private val onMemoryRestored: () -> Unit = {},
    private val deleteSavedMemory: () -> Unit = {},
    private val mayReadAhead: () -> Boolean = { true },
    private val pinnedLifetime: () -> PinnedChatLifetime = { PinnedChatLifetime.DEFAULT },
    private val onChatRemoved: (String) -> Unit = {},
    private val isExternalEngineActive: () -> Boolean = { false },
    private val awaitExternalEngineIdle: suspend () -> Unit = {},
) : MemoryConversations {
    private val scope = CoroutineScope(SupervisorJob() + mainDispatcher)

    /**
     * The sessions read or made since the unlock, by id. The truth about each of them. Written on
     * the main thread only; concurrent so that [conversation] can read it from the engine's.
     */
    private val sessions: MutableMap<String, ChatSession> = ConcurrentHashMap()

    /** What could not be read of a loaded session, until the user has been told. */
    private val incomplete: MutableMap<String, SessionStore.Incomplete> = ConcurrentHashMap()

    /** A reply in flight. An object of its own so that a job can tell whether it is still the current one. */
    private class Running(
        val sessionId: String,
        @Volatile var assistantId: String,
        val unattendedDepth: Int? = null,
        val timeoutMillis: Long? = null,
        val wakeupSnapshotBefore: ChatSession? = null,
        val wakeupCreatedFreshChat: Boolean = false,
    ) {
        val isWakeup: Boolean get() = unattendedDepth != null
        @Volatile var hasExecutedToolCall: Boolean = false
        @Volatile var wakeupInterruptedByLock: Boolean = false
        @Volatile var wakeupRolledBack: Boolean = false
        lateinit var job: Job
    }

    private class Loading(val modelId: String, val job: Job)

    @Volatile private var running: Running? = null

    /**
     * The read-ahead under way for the chat [sessionId]. An object of its own so that its job can
     * tell whether it is still the current one. [counted] is set once it has been counted for
     * the saves ([requestsBuilt]), so that it is counted once.
     */
    private class ReadingAhead(val sessionId: String) {
        lateinit var job: Job
        var counted = false
    }

    /** The read-ahead under way, if any. Main thread only. */
    private var readingAhead: ReadingAhead? = null

    /**
     * The chat whose answer needs no further read-ahead: one read up to where the next message
     * begins, or the engine found nothing to do and said why (anything but busy). A change of
     * its draft starts none; any other chat's draft may. Set back to null whenever a reply
     * begins and whenever the engine may have lost what it read: a forgetting, a model load, a
     * change of a system prompt. Main thread only.
     */
    private var readAheadDone: String? = null

    /**
     * The chat whose conversation the engine was last given, or read back from a saved memory,
     * and so may still hold in its memory; null when it was made to forget since. Written on the
     * main thread only.
     */
    @Volatile private var engineHolds: String? = null

    /**
     * Every chat whose conversation the engine may hold in its memory now, as far as can be told
     * from here: [engineHolds] says which chat the engine was last given, but a request can be
     * given up before the engine has read any of it (stopped while it waited for the engine), and
     * the engine then still holds what it held before. So a chat leaves this set only once the
     * engine has shown that it read another chat's request ([showsPromptRead]) or a restore has
     * filled its memory with another chat, or when the engine is made to forget. Main thread only.
     */
    private val mayHold = HashSet<String>()

    /** The chat whose saved memory the engine is reading back right now, if any. Main thread only. */
    private var restoring: String? = null

    /** The restore queued at the opening ([queueRestore]), so that [shutdown] can stop it. Main thread only. */
    private var restoreJob: Job? = null

    private val builtRequests = AtomicLong(0)

    /**
     * How many requests have been handed to the engine since the session opened, together with
     * the read-aheads that changed its memory or may have; from any thread. A memory known to be
     * on disk as it is in the engine stops being known so when this moves on. A read-ahead that
     * this class stops is counted the moment it is stopped, before the engine has let go of it,
     * so that a save asked for right after the stop (on leaving the screen) is taken for the
     * memory the read-ahead leaves: the save waits for it to let go and saves what it read.
     */
    val requestsBuilt: Long get() = builtRequests.get()

    /**
     * Counts every change of a chat that removes or alters stored messages ([keepsSavedMemory]
     * false); [staleSince] holds, by chat, the count of its latest such change until the engine
     * has read a request built after it. See the class comment: such a chat has no conversation
     * the store may save.
     */
    private val changes = AtomicLong(0)
    private val staleSince = ConcurrentHashMap<String, Long>()

    /**
     * By chat, what the last request of it that the engine has read carried into the prompt
     * besides the messages: the text the engine's memory of that chat holds. Recorded when the
     * engine shows that it read the request ([showsPromptRead]), and taken away when a restore
     * fills the memory with what was saved, whose text the store has just found equal to that
     * of now. The store writes this, not the settings of the moment of the save, into a saved
     * memory's header ([MemoryConversation.readRequestText]). Written on the main thread, read
     * from any.
     */
    private val readRequestTexts = ConcurrentHashMap<String, RequestText>()

    /** The job of the latest turn, running or not: the next turn waits until it has let go of the engine. */
    private var lastTurn: Job? = null

    /** A model load that no reply is waiting for: the one at start, or one the user asked for. */
    private var loading: Loading? = null

    private class Opening(val sessionId: String, val job: Job)

    private var opening: Opening? = null
    private val deletedIds: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Loaded sessions whose on-disk mtime has been verified or saved at least once in this session. */
    private val restampedIds: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Desired pin state of unloaded chats whose disk move is still queued on the writer. */
    private val pendingPin = ConcurrentHashMap<String, Boolean>()

    /** Background full-text search scans running over unloaded session files. */
    private val searchJobs: MutableSet<Job> = ConcurrentHashMap.newKeySet()
    internal val activeSearchJobCount: Int get() = searchJobs.size

    @Volatile
    private var closed = false

    /** Set while the session goes on behind the lock: the reply in flight may finish, nothing new begins. */
    @Volatile
    private var finishingOnly = false

    private class PendingBraveSearch(
        val prompt: BraveSearchPrompt,
        val deferred: CompletableDeferred<BraveSearchDecision>,
    )

    /** Pending outgoing `brave_search` confirmation dialog, if one is waiting on the user. Main thread only. */
    private var pendingBraveSearch: PendingBraveSearch? = null

    private class PendingWebFetch(
        val prompt: WebFetchPrompt,
        val deferred: CompletableDeferred<WebFetchDecision>,
    )

    /** Pending outgoing `web_fetch` confirmation dialog, if one is waiting on the user. Main thread only. */
    private var pendingWebFetch: PendingWebFetch? = null

    /**
     * Set when the user taps "Allow all this session" on a `brave_search` confirmation dialog.
     * Kept in memory only for the lifetime of this unlocked session and cleared on [shutdown].
     */
    @Volatile
    private var braveSearchAllowedForSession = false

    /** True while "Allow all this session" has been granted for `brave_search` in this unlocked session. */
    val isBraveSearchAllowedForSession: Boolean
        get() = braveSearchAllowedForSession

    /**
     * The chats whose next write removes or changes messages that were stored, so that their
     * saved memory is to be deleted before that write ([keepsSavedMemory]). Added to on the main
     * thread when the change is made, and taken by the write that carries it out, whichever write
     * of the chat that turns out to be: a newer write takes the place of one that has not run
     * yet ([CoalescingWriter]), and must not take the deletion away with it.
     */
    private val memoryToDrop: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** The index as it was last handed to the writer; null when what is on disk is known to be out of date. */
    private var writtenIndex: SessionIndex? = opened.index.takeUnless { opened.stale }

    private val _state: MutableStateFlow<ChatState>
    val state: StateFlow<ChatState>

    private val _notices = Channel<ChatNotice>(Channel.BUFFERED)

    /** One-off messages for the screen. They wait here until a screen collects them. */
    val notices: Flow<ChatNotice> = _notices.receiveAsFlow()

    init {
        val listed = opened.index.sessions
        val first = opened.index.activeId
            ?.let { id -> openChatFor(id, loadOrUnreadable(id), listed.firstOrNull { it.id == id }?.title.orEmpty()) }
            ?: OpenChat.Ready(newSession(null))
        _state = MutableStateFlow(
            ChatState(chats = ordered(listed), open = first, engine = engine.state.value, models = models),
        )
        state = _state.asStateFlow()
        saveIndex(urgent = false)
        scope.launch {
            engine.state.collect { engineState -> _state.update { it.copy(engine = engineState) } }
        }
        scope.launch {
            engine.memoryRestore.collect { restore -> _state.update { it.copy(restoringMemory = restore is MemoryRestoreState.Restoring) } }
        }
        // The model of the chat on screen, so that the first message does not have to wait for
        // it, and then its saved memory, so that the first message need not read it all again.
        (first as? OpenChat.Ready)?.let {
            preload(it.session.modelId)
            queueRestore(it.id)
        }
        expiryIntervalMillis?.let { interval ->
            scope.launch {
                while (true) {
                    delay(interval)
                    expireMessages()
                }
            }
        }
    }

    // --- Chats ---------------------------------------------------------------------------------

    /**
     * Shows a new, empty chat, which uses the model of the chat that was on screen. Does nothing
     * when the chat on screen is such a chat already.
     */
    fun newChat() {
        if (closed) return
        val current = (_state.value.open as? OpenChat.Ready)?.session
        if (current != null && !hasContent(current)) return
        opening?.job?.cancel()
        opening = null
        show(OpenChat.Ready(newSession(current?.modelId)))
    }

    /**
     * Shows the stored chat [id]. A chat that was used since the unlock appears at once; another
     * is read from the disk first, and the screen changes when that is done.
     */
    fun openChat(id: String) {
        if (closed || id in deletedIds) return
        opening?.job?.cancel()
        opening = null
        if (id == _state.value.open.id) return
        val unpinnedLimit = lifetime()
        val pinnedLimit = pinnedLifetime()
        val now = clock.nowMillis()
        if (sessions.containsKey(id)) {
            val activeLimit = if (sessions[id]?.pinned == true) pinnedLimit.asMessageLifetime else unpinnedLimit
            if (activeLimit.limitMillis != null) expireLoaded(id, activeLimit, now)
            val known = sessions[id]
            if (known != null) {
                show(OpenChat.Ready(known, incomplete[id]))
            } else {
                _notices.trySend(ChatNotice.CHAT_GONE)
            }
            return
        }
        val title = _state.value.chats.firstOrNull { it.id == id }?.title.orEmpty()
        lateinit var currentOpening: Opening
        val job = scope.launch(start = CoroutineStart.LAZY) {
            var expiredOnOpen = false
            val loaded = withContext(ioDispatcher) {
                if (id in deletedIds) return@withContext null
                // What has expired goes before the chat is shown; a chat that has expired whole is gone.
                expiredOnOpen = expireStored(id, unpinnedLimit, now, pinnedLimit) == SessionStore.Expiry.Deleted
                if (id in deletedIds) return@withContext null
                loadOrUnreadable(id)
            }
            if (closed || id in deletedIds || opening !== currentOpening || loaded == null) return@launch
            opening = null
            val chat = openChatFor(id, loaded, title)
            if (chat is OpenChat.Ready) {
                val activeLimit = if (chat.session.pinned) pinnedLifetime().asMessageLifetime else lifetime()
                if (activeLimit.limitMillis != null) expireLoaded(id, activeLimit, clock.nowMillis())
                val surviving = sessions[id]
                if (surviving != null) {
                    show(OpenChat.Ready(surviving, incomplete[id]))
                } else {
                    _notices.trySend(ChatNotice.CHAT_GONE)
                }
            } else if (chat != null) {
                show(chat)
            } else {
                // Its file is gone: the entry was all that was left of it.
                onChatRemoved(id)
                _state.update { state -> state.copy(chats = state.chats.filterNot { it.id == id }) }
                if (expiredOnOpen) forgetIfHeld(id)
                saveIndex(urgent = false)
                _notices.trySend(ChatNotice.CHAT_GONE)
            }
        }
        currentOpening = Opening(id, job)
        opening = currentOpening
        job.start()
    }

    /**
     * Deletes the chat [id] for good, readable or not: its file, every kept copy of it and its
     * entry in the list. A reply being written in it is abandoned. When it was the chat on
     * screen, a new empty chat takes its place. When the engine may hold its conversation, the
     * engine is made to forget it, as for a pruned chat ([forgetIfHeld]).
     */
    fun deleteChat(id: String) {
        if (closed) return
        deletedIds += id
        onChatRemoved(id)
        pendingPin.remove(id)
        // A chat that is still being read from the disk must not arrive after its own deletion.
        if (opening?.sessionId == id) {
            opening?.job?.cancel()
            opening = null
        }
        pendingBraveSearch?.takeIf { it.prompt.sessionId == id }?.let { pending ->
            pendingBraveSearch = null
            pending.deferred.cancel()
        }
        pendingWebFetch?.takeIf { it.prompt.sessionId == id }?.let { pending ->
            pendingWebFetch = null
            pending.deferred.cancel()
        }
        running?.takeIf { it.sessionId == id }?.let { reply ->
            running = null
            reply.job.cancel()
        }
        if (readingAhead?.sessionId == id) stopReadingAhead()
        val removed = sessions.remove(id)
        incomplete.remove(id)
        // The store deletes the chat's saved memory first.
        writer.submit(sessionKey(id), urgent = true) { store.delete(id) }
        val replacement = if (_state.value.open.id == id) OpenChat.Ready(newSession(removed?.modelId)) else null
        _state.update { state ->
            state.copy(
                chats = state.chats.filterNot { it.id == id },
                open = replacement ?: state.open,
                turn = state.turn?.takeUnless { it.sessionId == id },
                pendingBraveSearch = state.pendingBraveSearch?.takeUnless { it.sessionId == id },
                pendingWebFetch = state.pendingWebFetch?.takeUnless { it.sessionId == id },
                trimmedMessages = state.trimmedMessages - id,
                contextNotes = state.contextNotes - id,
            )
        }
        // A chat the user deleted does not stay in the model's memory either.
        forgetIfHeld(id)
        saveIndex(urgent = true)
    }

    /**
     * Removes what has expired under the limit of [lifetime] at the time of [clock], from every
     * chat: from those in memory here, and from the stored chats that are not, unless their
     * summaries rule it out. A chat whose reply is being written is left until that reply ends.
     * Main thread; the stored chats are read and written by the writer, in turn with everything
     * else written to them.
     */
    fun expireMessages(urgent: Boolean = false) {
        if (closed) return
        val unpinnedLimit = lifetime()
        val pinnedLimit = pinnedLifetime()
        val pinnedAsMessageLimit = pinnedLimit.asMessageLifetime
        if (unpinnedLimit.limitMillis == null && pinnedAsMessageLimit.limitMillis == null) return
        val now = clock.nowMillis()
        for (id in sessions.keys.toList()) {
            val activeLimit = if (sessions[id]?.pinned == true) pinnedAsMessageLimit else unpinnedLimit
            if (activeLimit.limitMillis != null) expireLoaded(id, activeLimit, now)
        }
        for (summary in _state.value.chats) {
            val activeLimit = if (summary.pinned) pinnedAsMessageLimit else unpinnedLimit
            if (activeLimit.limitMillis == null) continue
            if (summary.id in sessions || summary.id in deletedIds || !MessageExpiry.mayHaveExpired(summary.oldestMessageAtMillis, activeLimit, now)) continue
            val id = summary.id
            // Nothing else is pending for this chat: it is listed and not in memory, so it was
            // neither changed nor deleted since the unlock read it.
            writer.submit(sessionKey(id), urgent = urgent) {
                if (id in deletedIds) return@submit
                val expiry = expireStored(id, unpinnedLimit, now, pinnedLimit)
                scope.launch { storedExpired(id, expiry) }
            }
        }
    }

    /**
     * Pins or unpins the stored chat [id], moving its encrypted file between `sessions/` and
     * `pinned-sessions/` without changing `updatedAtMillis`. Unpinning a chat whose first message
     * is past the active [lifetime] deletes it immediately; callers that show an interactive screen
     * check [unpinDeletingLifetime] first to ask for confirmation.
     */
    fun setPinned(id: String, pinned: Boolean) {
        if (closed || id in deletedIds) return
        val summary = _state.value.chats.firstOrNull { it.id == id } ?: return
        val loaded = sessions[id]
        if (loaded != null) {
            pendingPin.remove(id)
            if (loaded.pinned == pinned) return
            commit(loaded.withPinned(pinned), urgent = true)
            if (!pinned) {
                val limit = lifetime()
                if (limit.limitMillis != null) expireLoaded(id, limit, clock.nowMillis())
            }
            return
        }
        if (summary.pinned == pinned) return
        pendingPin[id] = pinned
        _state.update { state -> state.copy(chats = withSummary(state.chats, summary.copy(pinned = pinned))) }
        saveIndex(urgent = true)
        writer.submit(sessionKey(id), urgent = true) {
            if (id in deletedIds) return@submit
            val desired = pendingPin[id] ?: return@submit
            val inMemory = sessions[id]
            if (inMemory != null) {
                store.save(inMemory, dropMemoryFirst = memoryToDrop.remove(id))
                restampedIds += id
                pendingPin.remove(id, desired)
                if (!inMemory.pinned) {
                    scope.launch {
                        val lim = lifetime()
                        if (lim.limitMillis != null) expireLoaded(id, lim, clock.nowMillis())
                    }
                }
                return@submit
            }
            when (val read = store.load(id)) {
                is SessionStore.Loaded.Readable -> {
                    store.save(read.session.withPinned(desired), dropMemoryFirst = false)
                    restampedIds += id
                }
                SessionStore.Loaded.Unreadable -> store.moveRaw(id, desired)
                SessionStore.Loaded.Missing -> Unit
            }
            pendingPin.remove(id, desired)
            if (!desired) {
                val limit = lifetime()
                if (limit.limitMillis != null) {
                    val expiry = expireStored(id, limit, clock.nowMillis(), pinnedLifetime())
                    scope.launch { storedExpired(id, expiry) }
                }
            }
        }
    }

    /**
     * Returns the active regular [MessageLifetime] if unpinning the pinned chat [id] right now
     * would immediately delete it because its first message (or its file date for a draft-only
     * chat) is already past that limit; null when [id] is not pinned or would survive unpinning.
     */
    fun unpinDeletingLifetime(id: String): MessageLifetime? {
        if (closed || id in deletedIds) return null
        val limit = lifetime()
        if (limit.limitMillis == null) return null
        val summary = _state.value.chats.firstOrNull { it.id == id }
        val loaded = sessions[id]
        val isPinned = loaded?.pinned ?: summary?.pinned ?: return null
        if (!isPinned) return null
        val now = clock.nowMillis()
        if (loaded != null) {
            if (loaded.messages.isNotEmpty()) {
                val normalised = MessageExpiry.normalised(loaded, now, fileMillis = loaded.updatedAtMillis)
                val firstMillis = normalised.messages.minOf { it.createdAtMillis }
                return limit.takeIf { MessageExpiry.fileExpired(firstMillis, it, now) }
            }
            val date = store.fileDate(id) ?: loaded.createdAtMillis
            return limit.takeIf { date > 0 && MessageExpiry.fileExpired(date, it, now) }
        }
        val date = summary?.oldestMessageAtMillis?.takeIf { it > 0 }?.coerceAtMost(now)
            ?: store.fileDate(id)
            ?: summary?.createdAtMillis?.takeIf { it > 0 }
            ?: return null
        return limit.takeIf { MessageExpiry.fileExpired(date, it, now) }
    }

    /** True when the chat [id] is currently loaded in memory. */
    fun isLoaded(id: String): Boolean = sessions.containsKey(id)

    /**
     * Scans the in-memory session [id] for [query], returning a concise match snippet [String] or
     * null when [id] is not loaded or does not match.
     */
    fun inMemorySearchSnippet(id: String, query: ChatSearchQuery): String? {
        val session = sessions[id] ?: return null
        return ChatSearchScanner.scanSession(session, query)
    }

    /**
     * Scans [unloadedIds] on [ioDispatcher] inside a reusable zeroable buffer ([ChatSearchScratch]
     * and [SessionStore.scanBody]), reporting each match on [mainDispatcher] through [onMatch] and
     * calling [onDone] once the pass finishes or is cancelled. Both [query] and the scratch buffer
     * are overwritten with zeros in `finally`, and [shutdown] cancels and joins any running scan
     * before the session's data key is destroyed.
     */
    fun launchSearchScan(
        query: ChatSearchQuery,
        unloadedIds: List<String>,
        onMatch: (id: String, snippet: String) -> Unit,
        onDone: () -> Unit,
    ): Job {
        if (closed || unloadedIds.isEmpty()) {
            query.wipe()
            onDone()
            return Job().apply { complete() }
        }
        val notifiedDone = AtomicBoolean(false)
        lateinit var job: Job
        job = scope.launch(ioDispatcher, start = CoroutineStart.LAZY) {
            val scratch = ChatSearchScratch()
            try {
                for (id in unloadedIds) {
                    ensureActive()
                    if (closed) break
                    if (id in deletedIds) continue
                    val snippet = sessions[id]?.let { ChatSearchScanner.scanSession(it, query) }
                        ?: try {
                            store.scanBody(id, query, scratch)
                        } catch (_: KeyDestroyedException) {
                            break
                        } catch (_: IOException) {
                            null
                        }
                    ensureActive()
                    if (closed) break
                    if (snippet != null) {
                        withContext(mainDispatcher) {
                            if (!closed && job.isActive) onMatch(id, snippet)
                        }
                    }
                }
            } finally {
                scratch.wipe()
                query.wipe()
                searchJobs.remove(job)
                withContext(NonCancellable + mainDispatcher) {
                    if (notifiedDone.compareAndSet(false, true)) onDone()
                }
            }
        }
        searchJobs += job
        job.invokeOnCompletion {
            query.wipe()
            searchJobs.remove(job)
            if (!closed && notifiedDone.compareAndSet(false, true)) {
                scope.launch { onDone() }
            }
        }
        job.start()
        return job
    }

    /**
     * The time the chats are dated and aged by: the trusted time, which a phone clock set back
     * cannot take back. Whatever shows how long ago a chat changed measures against this, never
     * against the raw wall clock, or it could show a change in the future.
     */
    fun nowMillis(): Long = clock.nowMillis()

    /** The user has read that part of the chat [sessionId] could not be loaded. */
    fun incompleteNoticeShown(sessionId: String) {
        if (incomplete.remove(sessionId) == null) return
        _state.update { state ->
            val open = state.open
            if (open is OpenChat.Ready && open.id == sessionId) state.copy(open = open.copy(incomplete = null)) else state
        }
    }

    /**
     * Keeps what is typed but not sent in the chat [sessionId]. It is stored, encrypted, like the
     * rest. A change of the draft is the user at work in that chat, the one action that starts
     * a read-ahead other than an answer's end ([readAheadAfterAnswer]): of an answer that can be
     * continued once the draft is not blank, and of one that ended by itself or whose draft was
     * already not blank when it was not read ahead at its end (it ended out of sight) or was
     * stopped on the way. Once it is done, later keystrokes start nothing.
     */
    fun setDraft(sessionId: String, text: String) {
        val session = usable(sessionId) ?: return
        if (session.draft == text) return
        commit(session.withDraft(text), urgent = false)
        if (readAheadDone != sessionId) readAheadAfterAnswer(sessionId)
    }

    // --- Turns ---------------------------------------------------------------------------------

    /**
     * Sends [text] in the chat [sessionId] and starts the reply.
     *
     * @return false, with nothing changed, when it cannot be sent now: the text is blank, a reply
     *   is being written in this chat, or the chat's model is not one this build offers.
     */
    fun send(sessionId: String, text: String): Boolean {
        val session = sendable(sessionId) ?: return false
        if (isBlankMessage(text)) return false
        return begin(session.withUserTurn(typed(session, text), clock, ids))
    }

    /**
     * Stops the reply being written in the chat [sessionId]. What has been written is kept,
     * marked as stopped, and saved before this returns to its caller's next line; the engine is
     * told to stop in the background.
     */
    fun stop(sessionId: String) {
        if (running?.sessionId == sessionId) endRunning()
    }

    /** Asks again for the reply that failed, was stopped before it said anything, or never started. */
    fun retry(sessionId: String): Boolean {
        val session = sendable(sessionId) ?: return false
        return begin(session.forRetry(clock)?.withAssistantPlaceholder(clock, ids))
    }

    /** Replaces the answer [assistantMessageId], and everything after it, with a new reply to the same question. */
    fun regenerate(sessionId: String, assistantMessageId: String): Boolean {
        val session = sendable(sessionId) ?: return false
        return begin(session.regenerateFrom(assistantMessageId, clock)?.withAssistantPlaceholder(clock, ids))
    }

    /**
     * Replaces the text of the user message [userMessageId] with [newText], removes everything
     * after it, and starts the reply to the edited message.
     */
    fun edit(sessionId: String, userMessageId: String, newText: String): Boolean {
        val session = sendable(sessionId) ?: return false
        if (isBlankMessage(newText)) return false
        return begin(session.editAndTruncate(userMessageId, typed(session, newText), clock)?.withAssistantPlaceholder(clock, ids))
    }

    /**
     * Has the model carry on writing the answer [assistantMessageId] from where it ends: for a
     * reply that was stopped or reached its length limit. Only the last message can be continued,
     * and only by the model that wrote it.
     */
    fun continueReply(sessionId: String, assistantMessageId: String): Boolean {
        val session = sendable(sessionId) ?: return false
        if (!canContinue(session)) return false
        return begin(session.forContinuation(assistantMessageId, clock))
    }

    // --- Models --------------------------------------------------------------------------------

    /**
     * Makes [modelId] the model of the replies to come in the chat [sessionId], and loads it
     * unless a reply is being written somewhere (the engine has one model, and that reply is
     * using it; the new model is then loaded when it is first needed). Refused while a reply is
     * being written in this very chat.
     */
    fun selectModel(sessionId: String, modelId: String) {
        val session = usable(sessionId) ?: return
        val spec = models.firstOrNull { it.id == modelId } ?: return
        if (running?.sessionId == sessionId) return
        if (session.modelId != modelId) commit(session.withModel(modelId), urgent = true)
        preload(spec.id)
    }

    /** Tries again to load the model of the chat on screen, after a load that failed. */
    fun reloadModel() {
        if (closed || running != null) return
        val session = (_state.value.open as? OpenChat.Ready)?.session ?: return
        preload(session.modelId)
    }

    // --- The session's end ---------------------------------------------------------------------

    /** Hands every lazy write to the disk now: called when the app leaves the screen. */
    fun flush() = writer.flush()

    /**
     * The app has locked and this session is only left alive to finish the reply that is being
     * written: from now on no reply and no model load is started, whoever asks. The reply in
     * flight goes on and is saved as it goes.
     */
    fun finishOnly() {
        finishingOnly = true
        stopReadingAhead()
        // No confirmation dialog can be answered behind the lock screen: fail closed at once.
        pendingBraveSearch?.let { pending ->
            pendingBraveSearch = null
            _state.update { it.copy(pendingBraveSearch = null) }
            pending.deferred.complete(BraveSearchDecision.DENY)
        }
        pendingWebFetch?.let { pending ->
            pendingWebFetch = null
            _state.update { it.copy(pendingWebFetch = null) }
            pending.deferred.complete(WebFetchDecision.DENY)
        }
    }

    /** The user has unlocked again and is back in this very session: replies can be asked for as before. */
    fun resume() {
        finishingOnly = false
    }

    /**
     * Asks the user to approve sending the sanitised single-line [query] (`<= 120` characters) to
     * `api.search.brave.com`. Returns [BraveSearchDecision.ALLOW_SESSION] immediately when the user
     * has already chosen "Allow all this session" during this unlock, and fails closed with
     * [BraveSearchDecision.DENY] without suspending when the session is closed, running behind the
     * lock screen ([finishingOnly]), or no longer the chat open on screen.
     */
    suspend fun requestBraveSearchConfirmation(query: String): BraveSearchDecision =
        withContext(mainDispatcher) {
            if (closed || finishingOnly) return@withContext BraveSearchDecision.DENY
            if (braveSearchAllowedForSession) return@withContext BraveSearchDecision.ALLOW_SESSION
            val sessionId = running?.sessionId ?: _state.value.open.id
            if (sessionId != _state.value.open.id) return@withContext BraveSearchDecision.DENY
            val deferred = CompletableDeferred<BraveSearchDecision>()
            val pending = PendingBraveSearch(BraveSearchPrompt(sessionId, query), deferred)
            pendingBraveSearch?.deferred?.cancel()
            pendingBraveSearch = pending
            _state.update { it.copy(pendingBraveSearch = pending.prompt) }
            try {
                deferred.await()
            } finally {
                withContext(NonCancellable + mainDispatcher) {
                    if (pendingBraveSearch === pending) {
                        pendingBraveSearch = null
                        _state.update { it.copy(pendingBraveSearch = null) }
                    }
                }
            }
        }

    /**
     * Delivers the user's [decision] ("Allow once", "Allow all this session", "Always allow" or
     * "Deny") for the pending `brave_search` confirmation dialog. Main thread.
     */
    fun decideBraveSearch(decision: BraveSearchDecision) {
        val pending = pendingBraveSearch ?: return
        pendingBraveSearch = null
        if (!closed && !finishingOnly && decision == BraveSearchDecision.ALLOW_SESSION) {
            braveSearchAllowedForSession = true
        }
        _state.update { it.copy(pendingBraveSearch = null) }
        pending.deferred.complete(if (closed || finishingOnly) BraveSearchDecision.DENY else decision)
    }

    /**
     * Trusted URL provenance keys (`http(s)://...`) present in the active turn's chat history:
     * exact unmodified URLs written by the user in [Role.USER] messages plus verified Brave Search
     * hit URLs recorded in that chat's [Role.TOOL] messages. Safe to call from any thread.
     */
    fun activeTurnProvenanceUrls(): Set<String> {
        if (closed) return emptySet()
        val id = running?.sessionId ?: _state.value.open.id
        val session = sessions[id] ?: return emptySet()
        return session.userMessageUrls() + session.verifiedBraveSearchUrls()
    }

    /** Active chat identifier of the turn currently executing tools, or null if closed. */
    fun activeTurnSessionId(): String? =
        if (closed) null else (running?.sessionId ?: _state.value.open.id)

    /** Model identifier of the turn currently executing tools, or null if closed. */
    fun activeTurnModelId(): String? {
        val id = activeTurnSessionId() ?: return null
        return sessions[id]?.modelId
    }

    /**
     * Parent `unattendedDepth` when the currently running turn is an unattended background wakeup,
     * or null during a normal user-initiated turn.
     */
    fun activeTurnUnattendedDepth(): Int? = running?.unattendedDepth

    /**
     * Snapshot of a stored or in-memory [ChatSession] together with the on-disk file metadata
     * needed to apply [SessionStore.expire]'s exact date-normalisation and partial-read rules when
     * deriving tool history without mutating the store.
     *
     * @property session the decrypted [ChatSession].
     * @property fileMillis the on-disk `.enc` file's `lastModified` timestamp (or
     *   [ChatSession.updatedAtMillis] when already loaded in memory or unavailable).
     * @property incomplete true when an unloaded file could only be read in part, so whole-chat
     *   expiry waits until [fileMillis] has also passed the active limit.
     */
    data class StoredSessionSnapshot(
        val session: ChatSession,
        val fileMillis: Long,
        val incomplete: Boolean,
    )

    /**
     * Reads [id] from in-memory [sessions] if loaded or decrypts it from [store] otherwise,
     * propagating [KeyDestroyedException] immediately so background scans abort as soon as the app
     * locks.
     */
    @Throws(KeyDestroyedException::class)
    fun readSessionForHistory(id: String): StoredSessionSnapshot? {
        if (closed || id in deletedIds) return null
        sessions[id]?.let { loaded ->
            return StoredSessionSnapshot(
                session = loaded,
                fileMillis = loaded.updatedAtMillis,
                incomplete = false,
            )
        }
        val fileDate = store.fileDate(id)
        val loaded = try {
            store.load(id)
        } catch (e: KeyDestroyedException) {
            throw e
        } catch (_: IOException) {
            SessionStore.Loaded.Unreadable
        }
        val readable = loaded as? SessionStore.Loaded.Readable ?: return null
        return StoredSessionSnapshot(
            session = readable.session,
            fileMillis = fileDate ?: readable.session.updatedAtMillis,
            incomplete = readable.incomplete != null,
        )
    }

    /**
     * Returns the current [ChatSession] snapshot for [id] (from in-memory sessions if loaded, or
     * decrypted from [store] otherwise) for staging recent chat context into an armed timer bundle.
     */
    fun sessionSnapshot(id: String): ChatSession? {
        if (closed || id in deletedIds) return null
        sessions[id]?.let { return it }
        return (loadOrUnreadable(id) as? SessionStore.Loaded.Readable)?.session
    }

    /**
     * Returns the latest [ChatSession] snapshot for [id] for staging recent chat context,
     * including during lock teardown after [shutdown] has set [closed]. Always returns null once
     * [id] has been deleted or expired in this session so deleted messages are never re-staged,
     * and propagates [KeyDestroyedException] so callers abort re-staging rather than overwriting
     * valid staged bundles with empty history after the data key is destroyed.
     */
    @Throws(KeyDestroyedException::class)
    fun snapshotForStaging(id: String): ChatSession? {
        if (id in deletedIds) return null
        sessions[id]?.let { return it }
        val loaded = try {
            store.load(id)
        } catch (e: KeyDestroyedException) {
            throw e
        } catch (_: IOException) {
            SessionStore.Loaded.Unreadable
        }
        return (loaded as? SessionStore.Loaded.Readable)?.session
    }

    /**
     * Integrates a [ChatSession] updated or created by live pending-inbox ingestion into this
     * unlocked controller. Main thread.
     */
    fun acceptIngestedSession(ingested: ChatSession) {
        if (closed || ingested.id in deletedIds) return
        val existedInMemory = sessions.containsKey(ingested.id)
        sessions[ingested.id] = ingested
        if (existedInMemory) {
            forgetIfHeld(ingested.id)
        }
        val currentState = _state.value
        val openNow = currentState.open
        val openEmptyUntouched = openNow is OpenChat.Ready &&
            !hasContent(openNow.session) &&
            currentState.chats.isEmpty() &&
            running == null
        val updatedOpen = when {
            openNow is OpenChat.Ready && openNow.id == ingested.id -> openNow.copy(session = ingested)
            openEmptyUntouched -> OpenChat.Ready(ingested)
            else -> openNow
        }
        _state.update { state ->
            state.copy(
                chats = withSummary(state.chats, ingested.summary()),
                open = updatedOpen,
            )
        }
        saveIndex(urgent = true)
    }

    /**
     * Executes an armed wakeup turn against this live unlocked controller when idle (never
     * interrupting an active user generation). Returns [UnlockedWakeupResult.NotStarted] if this
     * controller is closed, finishing behind the lock, or currently generating another turn, and
     * [UnlockedWakeupResult.InterruptedByLock] if the app locked before any tool call executed in
     * the wakeup turn (once a tool call has executed, a lock interruption keeps the committed steps
     * as a stopped turn and returns [UnlockedWakeupResult.Completed]).
     */
    suspend fun executeUnlockedWakeup(
        targetChatId: String,
        createsNewChat: Boolean,
        modelId: String,
        prompt: String,
        unattendedDepth: Int,
        timeoutMillis: Long,
    ): UnlockedWakeupResult {
        val started = withContext(mainDispatcher) {
            if (closed || finishingOnly || running != null) return@withContext null
            val chosenModelId = models.firstOrNull { it.id == modelId }?.id
                ?: models.firstOrNull { it.id == ModelCatalog.default.id }?.id
                ?: models.firstOrNull()?.id
                ?: return@withContext null
            val existing: ChatSession? = if (!createsNewChat && targetChatId !in deletedIds) {
                sessions[targetChatId] ?: (loadOrUnreadable(targetChatId) as? SessionStore.Loaded.Readable)?.session?.also {
                    sessions[it.id] = it
                }
            } else {
                null
            }
            val createdFreshChat = existing == null
            val base: ChatSession = if (existing != null) {
                existing.withModel(chosenModelId)
            } else {
                val canReuseTargetId = targetChatId !in deletedIds &&
                    us.theworkmans.proseplow.data.SealedDirectory.isValidId(targetChatId) &&
                    !sessions.containsKey(targetChatId) &&
                    loadOrUnreadable(targetChatId) == SessionStore.Loaded.Missing
                val freshId = if (canReuseTargetId) targetChatId else ids.newId()
                ChatSession(
                    id = freshId,
                    createdAtMillis = clock.nowMillis(),
                    updatedAtMillis = clock.nowMillis(),
                    modelId = chosenModelId,
                ).also { sessions[freshId] = it }
            }
            val preservedDraft = base.draft
            val prepared = base.withUserTurn(typed(base, prompt), clock, ids).withDraft(preservedDraft)
            beginWakeup(
                prepared = prepared,
                unattendedDepth = unattendedDepth,
                timeoutMillis = timeoutMillis,
                snapshotBefore = existing,
                createdFreshChat = createdFreshChat,
            )
        } ?: return UnlockedWakeupResult.NotStarted
        started.job.join()
        return if (started.wakeupInterruptedByLock && !started.hasExecutedToolCall) {
            UnlockedWakeupResult.InterruptedByLock(started.wakeupSnapshotBefore)
        } else {
            UnlockedWakeupResult.Completed
        }
    }

    /**
     * Asks the user to approve fetching [request] when the target domain is not in `Allowed domains`
     * or the URL was constructed or modified by the model. Fails closed immediately with
     * [WebFetchDecision.DENY] when the session is closed, running behind the lock screen
     * ([finishingOnly]), or no longer the chat open on screen.
     */
    suspend fun requestWebFetchConfirmation(request: WebFetchApprovalRequest): WebFetchDecision =
        withContext(mainDispatcher) {
            if (closed || finishingOnly) return@withContext WebFetchDecision.DENY
            val sessionId = running?.sessionId ?: _state.value.open.id
            if (sessionId != _state.value.open.id) return@withContext WebFetchDecision.DENY
            val deferred = CompletableDeferred<WebFetchDecision>()
            val prompt = WebFetchPrompt(
                sessionId = sessionId,
                url = request.url,
                domain = request.domain,
                canAlwaysAllowDomain = request.canAlwaysAllowDomain,
                reason = request.reason,
            )
            val pending = PendingWebFetch(prompt, deferred)
            pendingWebFetch?.deferred?.cancel()
            pendingWebFetch = pending
            _state.update { it.copy(pendingWebFetch = pending.prompt) }
            try {
                deferred.await()
            } finally {
                withContext(NonCancellable + mainDispatcher) {
                    if (pendingWebFetch === pending) {
                        pendingWebFetch = null
                        _state.update { it.copy(pendingWebFetch = null) }
                    }
                }
            }
        }

    /**
     * Delivers the user's [decision] ("Allow once", "Always allow {domain}" or "Deny") for the
     * pending `web_fetch` confirmation dialog. Main thread.
     */
    fun decideWebFetch(decision: WebFetchDecision) {
        val pending = pendingWebFetch ?: return
        pendingWebFetch = null
        _state.update { it.copy(pendingWebFetch = null) }
        pending.deferred.complete(if (closed || finishingOnly) WebFetchDecision.DENY else decision)
    }

    /**
     * Ends everything, for the lock: a reply in flight is stopped and kept as a stopped message,
     * a load is abandoned, every change is handed to the writer, and when this returns nothing
     * here is using the engine any more. Waiting for the engine is bounded, so that a native call
     * that hangs cannot keep the data key alive.
     *
     * May be called from any thread. After it, every function of this class does nothing.
     */
    suspend fun shutdown() {
        withContext(NonCancellable + mainDispatcher) {
            closed = true
            val interruptedWakeup = running?.takeIf { it.isWakeup && !it.hasExecutedToolCall }
            if (interruptedWakeup != null) {
                interruptedWakeup.wakeupInterruptedByLock = true
            }
            braveSearchAllowedForSession = false
            pendingBraveSearch?.let { pending ->
                pendingBraveSearch = null
                _state.update { it.copy(pendingBraveSearch = null) }
                pending.deferred.cancel()
            }
            pendingWebFetch?.let { pending ->
                pendingWebFetch = null
                _state.update { it.copy(pendingWebFetch = null) }
                pending.deferred.cancel()
            }
            opening?.job?.cancel()
            loading?.job?.cancel()
            val activeSearches = searchJobs.toList()
            for (job in activeSearches) job.cancel()
            // A restore stops at its next piece; the saved memory it was reading stays on disk.
            restoreJob?.cancel()
            val reading = readingAhead?.job
            stopReadingAhead()
            endRunning()
            withTimeoutOrNull(ENGINE_TIMEOUT_MILLIS) {
                (listOfNotNull(lastTurn, loading?.job, opening?.job, reading) + activeSearches).joinAll()
            }
            if (interruptedWakeup != null && !interruptedWakeup.hasExecutedToolCall) {
                rollbackInterruptedWakeup(interruptedWakeup)
            }
            scope.cancel()
            writer.flush()
        }
    }

    // --- Internals: chats ----------------------------------------------------------------------

    private fun hasContent(session: ChatSession): Boolean = session.messages.isNotEmpty() || !PromptWhitespace.isBlank(session.draft)

    private fun usable(sessionId: String): ChatSession? = if (closed) null else sessions[sessionId]

    /** The session [sessionId] if a reply may be asked for in it now. */
    private fun sendable(sessionId: String): ChatSession? =
        usable(sessionId)?.takeIf { running?.sessionId != sessionId && !it.isGenerating && models.any { model -> model.id == it.modelId } }

    /**
     * What is stored of [text] the user sends in [session]: without the blanks around it for a
     * chat model, and exactly as typed for a model that continues the text, where a space at the
     * end decides what the model writes next.
     */
    private fun typed(session: ChatSession, text: String): String =
        if (models.firstOrNull { it.id == session.modelId }?.family?.continuesText == true) text else text.trim()

    private fun newSession(preferredModelId: String?): ChatSession {
        val modelId = models.firstOrNull { it.id == preferredModelId }?.id
            ?: models.firstOrNull { it.id == ModelCatalog.default.id }?.id
            ?: models.firstOrNull()?.id
            ?: ModelCatalog.default.id
        return ChatSession.create(modelId, clock, ids).also { sessions[it.id] = it }
    }

    /** Reads a session; a file the disk will not give counts as unreadable, which is what the user is then told. */
    private fun loadOrUnreadable(id: String): SessionStore.Loaded = try {
        store.load(id)
    } catch (_: IOException) {
        SessionStore.Loaded.Unreadable
    }

    private fun openChatFor(id: String, loaded: SessionStore.Loaded, title: String): OpenChat? = when (loaded) {
        is SessionStore.Loaded.Readable -> {
            val resolved = pendingPin[id]?.let(loaded.session::withPinned) ?: loaded.session
            sessions[id] = resolved
            loaded.incomplete?.let { incomplete[id] = it }
            OpenChat.Ready(resolved, loaded.incomplete)
        }
        SessionStore.Loaded.Unreadable -> OpenChat.Unreadable(id, title)
        SessionStore.Loaded.Missing -> null
    }

    /** Puts [chat] on screen, and forgets the chat that was there if nothing was ever put into it. */
    private fun show(chat: OpenChat) {
        val leaving = _state.value.open
        if (leaving.id != chat.id) {
            pendingBraveSearch?.takeIf { it.prompt.sessionId != chat.id }?.let { pending ->
                pendingBraveSearch = null
                pending.deferred.complete(BraveSearchDecision.DENY)
            }
            pendingWebFetch?.takeIf { it.prompt.sessionId != chat.id }?.let { pending ->
                pendingWebFetch = null
                pending.deferred.complete(WebFetchDecision.DENY)
            }
        }
        _state.update {
            it.copy(
                open = chat,
                pendingBraveSearch = it.pendingBraveSearch?.takeIf { p -> p.sessionId == chat.id },
                pendingWebFetch = it.pendingWebFetch?.takeIf { p -> p.sessionId == chat.id },
            )
        }
        val left = (leaving as? OpenChat.Ready)?.let { sessions[it.id] }
        if (left != null && left.id != chat.id && !hasContent(left) && running?.sessionId != left.id) {
            sessions.remove(left.id)
            if (_state.value.chats.any { it.id == left.id }) {
                // It was stored while it had a draft; the draft is gone, and so is the chat.
                onChatRemoved(left.id)
                _state.update { state -> state.copy(chats = state.chats.filterNot { it.id == left.id }) }
                writer.submit(sessionKey(left.id), urgent = true) { store.delete(left.id) }
            }
        }
        saveIndex(urgent = false)
    }

    /**
     * Makes [updated] the state of its session: publishes it, lists it once it has content, and
     * hands it to the writer. Does nothing for a session that is no longer here (deleted while a
     * reply was still arriving for it).
     *
     * A change that removes or alters a message that was stored (an edit, an answer asked for
     * again, a retry, an expiry; see [keepsSavedMemory]) has the chat's saved memory deleted
     * before the chat is written, in the same write.
     */
    private fun commit(updated: ChatSession, urgent: Boolean) {
        val id = updated.id
        val current = sessions[id] ?: return
        if (updated === current) return
        sessions[id] = updated
        val listed = _state.value.chats.any { it.id == id }
        val stored = listed || hasContent(updated)
        _state.update { state ->
            val open = state.open
            state.copy(
                chats = if (stored) withSummary(state.chats, updated.summary()) else state.chats,
                open = if (open is OpenChat.Ready && open.id == id) open.copy(session = updated) else open,
            )
        }
        if (stored) {
            if (!keepsSavedMemory(current, updated)) {
                memoryToDrop += id
                staleSince[id] = changes.incrementAndGet()
            }
            writer.submit(sessionKey(id), urgent) {
                store.save(updated, dropMemoryFirst = memoryToDrop.remove(id))
                restampedIds += id
            }
            saveIndex(urgent = false)
        }
    }

    /** [chats] with [summary] in place of the entry for the same chat; the same list when nothing changes. */
    private fun withSummary(chats: List<SessionSummary>, summary: SessionSummary): List<SessionSummary> =
        if (chats.any { it == summary }) chats else ordered(chats.filterNot { it.id == summary.id } + summary)

    private fun ordered(chats: List<SessionSummary>): List<SessionSummary> =
        chats.sortedWith(
            compareByDescending<SessionSummary> { it.pinned }
                .thenByDescending { it.updatedAtMillis }
                .thenByDescending { it.createdAtMillis }
                .thenBy { it.id },
        )

    /**
     * Writes the index when it differs from the one last written. The chat on screen is the
     * active one once it is stored. Which chats there are, which are pinned and which one is on
     * screen is written at once, whatever [urgent] says: that changes rarely, and it is what the
     * next start goes by. What changes with every turn (a title, a time, a count) may wait.
     */
    private fun saveIndex(urgent: Boolean) {
        val state = _state.value
        val index = SessionIndex(activeId = state.open.id.takeIf { id -> state.chats.any { it.id == id } }, sessions = state.chats)
        val written = writtenIndex
        if (index == written) return
        val structural = written == null ||
            written.activeId != index.activeId ||
            written.sessions.size != index.sessions.size ||
            written.sessions.map { it.id to it.pinned } != index.sessions.map { it.id to it.pinned }
        writtenIndex = index
        writer.submit(INDEX_KEY, urgent || structural) { store.saveIndex(index) }
    }

    // --- Internals: expiry ---------------------------------------------------------------------

    /**
     * Applies the expiry of messages to the stored chat [id] (blocking, off the main thread). A
     * failure to read, write or delete leaves it as it is until the next pass.
     */
    private fun expireStored(
        id: String,
        limit: MessageLifetime,
        now: Long,
        pinnedLimit: PinnedChatLifetime = PinnedChatLifetime.DEFAULT,
    ): SessionStore.Expiry = try {
        store.expire(id, limit, now, pinnedLimit)
    } catch (_: IOException) {
        SessionStore.Expiry.Unchanged
    }

    /** Main thread: what [expireStored] did to [id], which was not in memory, made known to the list. */
    private fun storedExpired(id: String, expiry: SessionStore.Expiry) {
        // Opened meanwhile: it was expired again on the way, and what is in memory is the truth.
        if (closed || id in sessions || _state.value.chats.none { it.id == id }) return
        when (expiry) {
            // A missing file is not an expiry: the entry stays, and opening it says the chat is gone.
            SessionStore.Expiry.Unchanged, SessionStore.Expiry.Missing -> return
            is SessionStore.Expiry.Checked -> {
                _state.update { state ->
                    state.copy(chats = state.chats.map { if (it.id == id) it.copy(oldestMessageAtMillis = expiry.oldestMessageAtMillis) else it })
                }
                saveIndex(urgent = false)
                return
            }
            SessionStore.Expiry.Deleted -> {
                deletedIds += id
                onChatRemoved(id)
                val replacement = if (_state.value.open.id == id) OpenChat.Ready(newSession(null)) else null
                _state.update { state ->
                    state.copy(
                        chats = state.chats.filterNot { it.id == id },
                        open = replacement ?: state.open,
                    )
                }
            }
        }
        forgetIfHeld(id)
        saveIndex(urgent = false)
    }

    /**
     * Main thread: applies whole-chat expiry to the chat [id] in memory. A chat whose reply is
     * being written is left alone; [run] calls this again when the reply has ended. A chat
     * without messages has no first message to date it by here, and is judged by its file at the
     * next unlock. Messages without a date take the time the conversation last changed, the
     * nearest thing to their file's date in memory (the unlock has normally given them one
     * already).
     */
    private fun expireLoaded(id: String, limit: MessageLifetime, now: Long) {
        val session = sessions[id] ?: return
        if (running?.sessionId == id || session.isGenerating || session.messages.isEmpty()) return
        val normalised = MessageExpiry.normalised(session, now, fileMillis = session.updatedAtMillis)
        if (MessageExpiry.isExpired(normalised, limit, now)) {
            removeExpired(id)
        } else if (normalised !== session) {
            commit(normalised, urgent = false)
        } else {
            val oldest = MessageExpiry.oldestMessageMillis(normalised)
            if (oldest != null && oldest in 1..now && _state.value.chats.any { it.id == id }) {
                if (_state.value.chats.any { it.id == id && it.oldestMessageAtMillis != oldest }) {
                    _state.update { state ->
                        state.copy(chats = state.chats.map { if (it.id == id) it.copy(oldestMessageAtMillis = oldest) else it })
                    }
                    saveIndex(urgent = false)
                }
                if (id !in restampedIds) {
                    writer.submit(restampKey(id), urgent = false) {
                        if (id !in deletedIds) {
                            store.restampLegacyFileDate(id, oldest)
                            restampedIds += id
                        }
                    }
                }
            }
        }
    }

    /**
     * Main thread: deletes the expired chat [id] whole (messages, draft, file, kept copies, saved
     * memory and index entry), as [deleteChat] does, quietly. When it was the chat on screen, a
     * new empty chat with the same model takes its place.
     */
    private fun removeExpired(id: String) {
        deletedIds += id
        onChatRemoved(id)
        pendingPin.remove(id)
        if (opening?.sessionId == id) {
            opening?.job?.cancel()
            opening = null
        }
        if (readingAhead?.sessionId == id) stopReadingAhead()
        val removed = sessions.remove(id)
        incomplete.remove(id)
        writer.submit(sessionKey(id), urgent = true) { store.delete(id) }
        val replacement = if (_state.value.open.id == id) OpenChat.Ready(newSession(removed?.modelId)) else null
        _state.update { state ->
            state.copy(
                chats = state.chats.filterNot { it.id == id },
                open = replacement ?: state.open,
                trimmedMessages = state.trimmedMessages - id,
                contextNotes = state.contextNotes - id,
            )
        }
        forgetIfHeld(id)
        saveIndex(urgent = true)
    }

    /**
     * Main thread: when the engine may still hold the conversation of the chat [id] ([mayHold]),
     * whose messages have just been removed or which was deleted, it is made to forget it, so
     * that no text that is gone stays in its memory. Done in turn with the replies: the next one
     * waits for it, as it waits for the one before.
     */
    private fun forgetIfHeld(id: String) {
        if ((id !in mayHold && engineHolds != id && restoring != id) || closed) return
        // At once, before any request can be built without the removed messages: no save of
        // what the engine holds now, and no restore, until its memory has been emptied.
        engine.markNotToBeSaved()
        stopReadingAhead()
        readAheadDone = null
        engineHolds = null
        mayHold.clear()
        val previous = lastTurn
        lastTurn = scope.launch {
            previous?.join()
            awaitExternalEngineIdle()
            try {
                engine.forget()
            } catch (e: CancellationException) {
                throw e
            } catch (_: RuntimeException) {
                // The engine promises not to throw; the lock makes it forget in any case.
            }
        }
    }

    // --- Internals: models ---------------------------------------------------------------------

    /**
     * Starts loading [modelId] for no reply in particular, unless a reply is being written (it is
     * using the engine's one model). A load of another model that was started the same way is
     * abandoned first; a reply that needs the engine takes over from this ([awaitModel]).
     */
    private fun preload(modelId: String) {
        val spec = models.firstOrNull { it.id == modelId } ?: return
        if (closed || finishingOnly || running != null) return
        if (!isExternalEngineActive()) {
            val current = engine.state.value
            if (current is EngineState.Ready && current.modelId == spec.id) return
        }
        val previous = loading
        if (previous != null && previous.modelId == spec.id && previous.job.isActive) return
        // A load ends a read-ahead in the engine anyway; it is not left to find that out.
        stopReadingAhead()
        readAheadDone = null
        val job = scope.launch(start = CoroutineStart.LAZY) {
            previous?.job?.cancelAndJoin()
            awaitExternalEngineIdle()
            if (closed || finishingOnly || running != null) return@launch
            val current = engine.state.value
            if (current is EngineState.Ready && current.modelId == spec.id) return@launch
            engine.load(spec)
        }
        loading = Loading(spec.id, job)
        job.start()
    }

    /** Returns when the engine has finished loading [spec], one way or the other. */
    private suspend fun awaitModel(spec: ModelSpec) {
        val pending = loading
        if (pending != null) {
            if (pending.modelId == spec.id) {
                // The same model is on its way: wait for it. If that load fails, it has failed for
                // this reply too; trying again at once would only make the user wait twice.
                val underWay = pending.job.isActive
                pending.job.join()
                awaitExternalEngineIdle()
                val result = engine.state.value
                if (underWay && result is EngineState.Failed && result.modelId == spec.id) return
            } else {
                // Another one: it is no longer wanted.
                loading = null
                pending.job.cancelAndJoin()
            }
        }
        awaitExternalEngineIdle()
        val current = engine.state.value
        if (current is EngineState.Ready && current.modelId == spec.id) return
        engine.load(spec)
    }

    // --- Internals: turns ----------------------------------------------------------------------

    /** Stores [prepared], which ends in the reply to be written, and starts writing it. False when [prepared] is null. */
    private fun begin(prepared: ChatSession?): Boolean {
        if (prepared == null || finishingOnly) return false
        val assistantId = prepared.streamingMessageId ?: return false
        // Whatever reply this is, in whichever chat, it goes before a read-ahead, and changes
        // what the engine holds.
        stopReadingAhead()
        readAheadDone = null
        val interrupted = endRunning(clearTurn = false)
        if (interrupted != null && interrupted.sessionId != prepared.id) _notices.trySend(ChatNotice.OTHER_REPLY_STOPPED)
        commit(prepared, urgent = true)

        val reply = Running(prepared.id, assistantId)
        val previous = lastTurn
        val job = scope.launch(start = CoroutineStart.LAZY) { run(reply, previous) }
        reply.job = job
        running = reply
        lastTurn = job
        _state.update { it.copy(turn = Turn(reply.sessionId, reply.assistantId, TurnPhase.Preparing), trimmedMessages = it.trimmedMessages - reply.sessionId, contextNotes = it.contextNotes - reply.sessionId) }
        job.start()
        return true
    }

    /** Starts an unattended wakeup turn when no foreground reply is running, returning its [Running] handle. */
    private fun beginWakeup(
        prepared: ChatSession,
        unattendedDepth: Int,
        timeoutMillis: Long,
        snapshotBefore: ChatSession?,
        createdFreshChat: Boolean,
    ): Running? {
        if (finishingOnly || running != null) return null
        val assistantId = prepared.streamingMessageId ?: return null
        stopReadingAhead()
        readAheadDone = null
        val currentState = _state.value
        val openNow = currentState.open
        val openEmptyUntouched = openNow is OpenChat.Ready &&
            !hasContent(openNow.session) &&
            currentState.chats.isEmpty()
        commit(prepared, urgent = true)
        if (openEmptyUntouched && openNow.id != prepared.id) {
            show(OpenChat.Ready(prepared))
        }
        val reply = Running(
            sessionId = prepared.id,
            assistantId = assistantId,
            unattendedDepth = unattendedDepth,
            timeoutMillis = timeoutMillis,
            wakeupSnapshotBefore = snapshotBefore,
            wakeupCreatedFreshChat = createdFreshChat,
        )
        val previous = lastTurn
        val job = scope.launch(start = CoroutineStart.LAZY) { run(reply, previous) }
        reply.job = job
        running = reply
        lastTurn = job
        _state.update {
            it.copy(
                turn = Turn(reply.sessionId, reply.assistantId, TurnPhase.Preparing),
                trimmedMessages = it.trimmedMessages - reply.sessionId,
                contextNotes = it.contextNotes - reply.sessionId,
            )
        }
        job.start()
        return reply
    }

    /**
     * Restores [reply]'s target chat to its pre-wakeup snapshot (or deletes the fresh wakeup chat)
     * when locking interrupted an unlocked wakeup turn before any tool call executed, so
     * `WakeupRunner` can run it cleanly into `pending-inbox/` without leaving a duplicate half-turn
     * behind or repeating mutating tool side effects.
     */
    private fun rollbackInterruptedWakeup(reply: Running) {
        if (!reply.isWakeup || reply.hasExecutedToolCall || reply.wakeupRolledBack) return
        reply.wakeupRolledBack = true
        reply.wakeupInterruptedByLock = true
        if (running === reply) {
            running = null
        }
        val id = reply.sessionId
        if (id in deletedIds) {
            _state.update { it.copy(turn = it.turn?.takeUnless { t -> t.sessionId == id }) }
            return
        }
        if (reply.wakeupCreatedFreshChat || reply.wakeupSnapshotBefore == null) {
            sessions.remove(id)
            incomplete.remove(id)
            writer.submit(sessionKey(id), urgent = true) { store.delete(id) }
            val replacement = if (_state.value.open.id == id) OpenChat.Ready(newSession(null)) else null
            _state.update { state ->
                state.copy(
                    chats = state.chats.filterNot { it.id == id },
                    open = replacement ?: state.open,
                    turn = state.turn?.takeUnless { it.sessionId == id },
                    trimmedMessages = state.trimmedMessages - id,
                    contextNotes = state.contextNotes - id,
                )
            }
            if (!closed) forgetIfHeld(id)
            saveIndex(urgent = true)
        } else {
            val before = reply.wakeupSnapshotBefore
            sessions[id] = before
            val stored = _state.value.chats.any { it.id == id } || hasContent(before)
            memoryToDrop += id
            staleSince[id] = changes.incrementAndGet()
            if (stored) {
                writer.submit(sessionKey(id), urgent = true) {
                    store.save(before, dropMemoryFirst = memoryToDrop.remove(id))
                    restampedIds += id
                }
            } else {
                writer.submit(sessionKey(id), urgent = true) { store.delete(id) }
            }
            _state.update { state ->
                val open = state.open
                state.copy(
                    chats = if (stored) withSummary(state.chats, before.summary()) else state.chats.filterNot { it.id == id },
                    open = if (open is OpenChat.Ready && open.id == id) open.copy(session = before) else open,
                    turn = state.turn?.takeUnless { it.sessionId == id },
                )
            }
            if (!closed) forgetIfHeld(id)
            saveIndex(urgent = true)
        }
    }

    /**
     * Ends the reply in flight, if there is one, as the Stop button does: its text so far is
     * kept and marked as stopped at once, and its job is cancelled, which makes the engine stop.
     */
    private fun endRunning(clearTurn: Boolean = true): Running? {
        val reply = running ?: return null
        running = null
        pendingBraveSearch?.let { pending ->
            pendingBraveSearch = null
            pending.deferred.cancel()
        }
        pendingWebFetch?.let { pending ->
            pendingWebFetch = null
            pending.deferred.cancel()
        }
        sessions[reply.sessionId]?.let { commit(it.stopped(reply.assistantId, clock), urgent = true) }
        _state.update { it.copy(turn = if (clearTurn) null else it.turn, pendingBraveSearch = null, pendingWebFetch = null) }
        reply.job.cancel()
        return reply
    }

    private suspend fun run(reply: Running, previous: Job?) {
        try {
            // The turn before may still be unwinding inside the engine, or a locked wakeup may be finishing.
            previous?.join()
            awaitExternalEngineIdle()
            if (closed || running !== reply) return
            val session = sessions[reply.sessionId] ?: return
            val modelId = session.messages.firstOrNull { it.id == reply.assistantId }?.modelId ?: session.modelId
            val spec = models.firstOrNull { it.id == modelId }
            if (spec == null) {
                fail(reply, EngineError.NotLoaded)
                return
            }
            awaitModel(spec)
            val engineState = engine.state.value
            if (engineState is EngineState.Failed && engineState.modelId == spec.id) {
                fail(reply, engineState.error)
                return
            }
            // The saved memory of this chat, unless the engine may hold the chat already: read
            // back before the request is built, never after. The restore of the opening comes first.
            restoreJob?.join()
            if (engineHolds != reply.sessionId) restoreMemory(reply.sessionId, spec)
            var round = 0
            var completedNormally = false
            val turnReadSources = ArrayList<WikiSource>()
            val turnCandidateSources = ArrayList<WikiSource>()
            val turnWebSearchSources = ArrayList<WikiSource>()
            val generateLoop: suspend () -> Unit = {
                while (!closed && running === reply) {
                    val allowTools = round < MAX_TOOL_ROUNDS
                    val currentSession = sessions[reply.sessionId] ?: break
                    val settings = requestSettings(spec)
                    val request = requestOf(currentSession, spec, allowTools = allowTools)
                    val builtAfter = changes.get()
                    val carried = RequestText(request.systemPrompt, request.extraSystemText)
                    builtRequests.incrementAndGet()
                    engineHolds = reply.sessionId
                    mayHold += reply.sessionId
                    var stepFinishedNonCancelled = false
                    var stepFailed = false
                    engine.generate(request).collect { event ->
                        if (event.showsPromptRead() && !closed) {
                            // The engine has read this request into its memory, which now holds this chat
                            // and no other (it keeps only what this request's prompt begins with).
                            mayHold.retainAll(setOf(reply.sessionId))
                            mayHold += reply.sessionId
                            // And its memory of this chat holds the text this request carried.
                            readRequestTexts[reply.sessionId] = carried
                        }
                        if (running === reply) {
                            // The engine has read this request: what it holds no longer has the text of a change made before it.
                            if (event.showsPromptRead()) staleSince.computeIfPresent(reply.sessionId) { _, since -> since.takeIf { it > builtAfter } }
                            if (event is GenerationEvent.Done && event.finishReason != FinishReason.CANCELLED) {
                                stepFinishedNonCancelled = true
                            } else if (event is GenerationEvent.Error) {
                                stepFailed = true
                            }
                            onEvent(reply, event)
                        }
                    }
                    if (stepFailed || !stepFinishedNonCancelled || closed || running !== reply) break
                    val afterStep = sessions[reply.sessionId] ?: break
                    val written = afterStep.messages.firstOrNull { it.id == reply.assistantId } ?: break
                    val activeTools = if (spec.supportsTools && allowTools) settings.tools else null
                    val stepEndedCleanly = written.status == MessageStatus.COMPLETE && written.finishReason in ENDED_BY_ITSELF
                    if (activeTools != null && finishingOnly && reply.isWakeup && !reply.hasExecutedToolCall && stepEndedCleanly) {
                        val lockedCheck = QwenToolFormat.parseAssistantReply(written.text)
                        if (lockedCheck.calls.isNotEmpty() || lockedCheck.hadMalformedCall) {
                            rollbackInterruptedWakeup(reply)
                            break
                        }
                    }
                    val mayRunTools = activeTools != null && !finishingOnly && stepEndedCleanly
                    if (!mayRunTools) {
                        attachVerifiedSources(reply.assistantId, written, afterStep, turnReadSources, turnCandidateSources, turnWebSearchSources)
                        completedNormally = true
                        break
                    }
                    val parsed = QwenToolFormat.parseAssistantReply(written.text)
                    if (parsed.calls.isEmpty() && !parsed.hadMalformedCall) {
                        attachVerifiedSources(reply.assistantId, written, afterStep, turnReadSources, turnCandidateSources, turnWebSearchSources)
                        completedNormally = true
                        break
                    }
                    if (parsed.hadMalformedCall && parsed.calls.isEmpty()) {
                        val withErr = (sessions[reply.sessionId] ?: break).withToolResult(
                            toolName = "tool_call",
                            output = "Error: malformed <tool_call> block. Reply with <tool_call><function=name><parameter=key>value</parameter></function></tool_call>.",
                            summary = "Invalid tool call",
                            failed = true,
                            clock = clock,
                            ids = ids,
                        )
                        commit(withErr, urgent = true)
                    } else {
                        for (call in parsed.calls) {
                            if (closed || finishingOnly || running !== reply) break
                            val activity = when {
                                call.name == CalculatorTools.CALCULATE -> ToolActivity.CALCULATOR
                                TimerTools.isTimerToolName(call.name) -> ToolActivity.TIMERS
                                ScheduleTools.isScheduleToolName(call.name) -> ToolActivity.SCHEDULES
                                call.name == BraveSearchTools.BRAVE_SEARCH -> ToolActivity.BRAVE_SEARCH
                                call.name == WebFetchTools.WEB_FETCH ||
                                    call.name == WebFetchTools.WEB_READ ||
                                    call.name == WebFetchTools.WEB_GREP -> ToolActivity.WEB_FETCH
                                call.name.startsWith("wiki_") || call.name == WikipediaTools.SAVE_ARTICLE_TO_LOCAL_STORAGE -> ToolActivity.WIKIPEDIA
                                else -> ToolActivity.MARKDOWN_FILES
                            }
                            phase(reply, TurnPhase.UsingTool(activity))
                            reply.hasExecutedToolCall = true
                            val result = withContext(ioDispatcher) { activeTools.execute(call) }
                            if (closed || running !== reply) break
                            turnReadSources += result.sources
                            turnCandidateSources += result.candidateSources
                            if (!result.isError && call.name == BraveSearchTools.BRAVE_SEARCH) {
                                turnWebSearchSources += result.candidateSources
                            }
                            val withRes = (sessions[reply.sessionId] ?: break).withToolResult(
                                toolName = call.name,
                                output = result.output,
                                summary = result.summary,
                                failed = result.isError,
                                sources = result.sources,
                                candidateSources = result.candidateSources,
                                clock = clock,
                                ids = ids,
                            )
                            commit(withRes, urgent = true)
                            if (finishingOnly) break
                        }
                    }
                    if (closed || finishingOnly || running !== reply) break
                    round++
                    val withNext = (sessions[reply.sessionId] ?: break).withAssistantPlaceholder(clock, ids)
                    val nextId = withNext.streamingMessageId ?: break
                    reply.assistantId = nextId
                    commit(withNext, urgent = true)
                    _state.update { it.copy(turn = Turn(reply.sessionId, nextId, TurnPhase.Preparing)) }
                }
            }
            val limitMillis = reply.timeoutMillis
            if (limitMillis != null) {
                withTimeoutOrNull(limitMillis) { generateLoop() }
            } else {
                generateLoop()
            }
            if (completedNormally && !closed) onReplyFinished()
        } catch (e: CancellationException) {
            throw e
        } catch (e: RuntimeException) {
            // The engine promises not to throw. If it does, the chat shows that instead of the app crashing.
            fail(reply, EngineError.Unexpected(e.javaClass.simpleName))
        } finally {
            // However the generation ended, its message is not left marked as being written.
            sessions[reply.sessionId]
                ?.takeIf { session -> session.messages.any { it.id == reply.assistantId && it.status == MessageStatus.STREAMING } }
                ?.let { commit(it.stopped(reply.assistantId, clock), urgent = true) }
            if (running === reply) {
                running = null
                _state.update { it.copy(turn = null) }
            }
            // It could not be pruned while the reply was being written; it can now.
            if (running?.sessionId != reply.sessionId && !closed) {
                val isPinned = sessions[reply.sessionId]?.pinned == true
                val activeLimit = if (isPinned) pinnedLifetime().asMessageLifetime else lifetime()
                if (activeLimit.limitMillis != null) expireLoaded(reply.sessionId, activeLimit, clock.nowMillis())
            }
            if (running == null && !closed) {
                onTurnEnded()
                readAheadAfterAnswer(reply.sessionId, answerId = reply.assistantId)
            }
        }
    }

    /**
     * The request of [session] as it stands now, to [spec], with that model's settings as they
     * are at this moment and the chat's conversation key: what every reply is asked for with,
     * and so what a read-ahead prepares the next one for.
     */
    private fun requestOf(session: ChatSession, spec: ModelSpec, allowTools: Boolean = true): GenerationRequest {
        val settings = requestSettings(spec)
        val extra = if (allowTools) settings.extraSystemText else null
        return session.generationRequest(spec, settings.systemPrompt, settings.sampling, settings.maxNewTokens, settings.maxContextTokens, extra).copy(conversationKey = conversationKeyOf(session.id))
    }

    /** Resolves and attaches verified Wikipedia and web search sources to [written] once the turn's answer finishes. */
    private fun attachVerifiedSources(
        assistantId: String,
        written: us.theworkmans.proseplow.core.chat.ChatMessage,
        session: ChatSession,
        turnReadSources: List<WikiSource>,
        turnCandidateSources: List<WikiSource>,
        turnWebSearchSources: List<WikiSource>,
    ) {
        if (written.status != MessageStatus.COMPLETE) return
        val knownSources = buildList {
            for (msg in session.messages) {
                if (msg.role == Role.TOOL && !msg.toolFailed) {
                    addAll(msg.candidateSources)
                    addAll(msg.sources)
                }
            }
        }
        val resolved = QwenToolFormat.resolveSources(
            rawReplyText = written.text,
            turnReadSources = turnReadSources,
            turnCandidateSources = turnCandidateSources,
            sessionKnownSources = knownSources,
            turnWebSearchSources = turnWebSearchSources,
        )
        if (resolved.isNotEmpty()) {
            commit(session.withAssistantSources(assistantId, resolved), urgent = true)
        }
    }

    // --- Internals: reading ahead ----------------------------------------------------------------

    /**
     * Main thread: starts the read-ahead of the chat [sessionId] when the class comment's rule
     * says so: called when the answer [answerId] has just ended, and with no [answerId] when the
     * user has changed that chat's draft. It is wanted for an answer that ended by itself, and
     * for one that can be continued while the draft is not blank. Nothing is started while a
     * reply is being written anywhere, out of sight or behind the lock ([mayReadAhead]), for a
     * chat whose last message is not an answer with text (or not [answerId]), for a chat the
     * engine is not known to hold (or holds in a form the store may not save, after a change),
     * or while one is under way for this chat already.
     *
     * When it ends, a read-ahead that read up to the next message, or found nothing to do, makes
     * the chat [readAheadDone]; one that was stopped, failed to answer or found the engine busy
     * does not, so that the next change of the draft starts it again and the engine reads on
     * from where it stopped. It is counted for the saves ([requestsBuilt]) when it changed the
     * memory or may have, once.
     */
    private fun readAheadAfterAnswer(sessionId: String, answerId: String? = null) {
        if (closed || finishingOnly || running != null || !mayReadAhead()) return
        if (engineHolds != sessionId || staleSince.containsKey(sessionId)) return
        if (readingAhead?.let { it.sessionId == sessionId && it.job.isActive } == true) return
        val session = sessions[sessionId] ?: return
        val last = session.messages.lastOrNull() ?: return
        if (session.isGenerating || last.role != Role.ASSISTANT || PromptWhitespace.isBlank(last.text)) return
        if (answerId != null && last.id != answerId) return
        val endedByItself = last.status == MessageStatus.COMPLETE && last.finishReason in ENDED_BY_ITSELF
        // An answer that can be continued waits for a new message, unless one is already being typed.
        if (!endedByItself && !(canContinue(session) && !isBlankMessage(session.draft))) return
        val spec = models.firstOrNull { it.id == (last.modelId ?: session.modelId) } ?: return
        val request = requestOf(session, spec)
        stopReadingAhead()
        val reading = ReadingAhead(sessionId)
        reading.job = scope.launch(start = CoroutineStart.LAZY) {
            var result: ReadAheadResult? = null
            try {
                awaitExternalEngineIdle()
                if (closed || finishingOnly || running != null) return@launch
                result = engine.readAhead(request)
            } catch (e: CancellationException) {
                throw e
            } catch (_: RuntimeException) {
                // The engine promises not to throw; the next message reads what it must.
            } finally {
                // A memory the keeper knew to be on disk is no longer known to be: the read-ahead
                // went back below it, or read further, or emptied it, or may have before it was
                // stopped or failed to answer.
                val changed = result == null || result is ReadAheadResult.Read || result is ReadAheadResult.Stopped || result == ReadAheadResult.Failed
                if (changed && !reading.counted) {
                    reading.counted = true
                    builtRequests.incrementAndGet()
                }
                if (readingAhead === reading) {
                    readingAhead = null
                    if (result.needsNoFurtherReadAhead()) readAheadDone = sessionId
                }
            }
        }
        readingAhead = reading
        reading.job.start()
    }

    /** Whether this outcome leaves nothing for a later read-ahead of the same answer to do; see [readAheadAfterAnswer]. */
    private fun ReadAheadResult?.needsNoFurtherReadAhead(): Boolean = when (this) {
        null, is ReadAheadResult.Stopped -> false
        is ReadAheadResult.Skipped -> reason != ReadAheadResult.Skipped.Reason.BUSY
        is ReadAheadResult.Read, ReadAheadResult.Failed -> true
    }

    /**
     * Main thread: stops the read-ahead under way, if any, without waiting for it: the engine
     * lets go of it within a chunk, and anything that needs the engine waits for that there. Also
     * called by the session when the app leaves the screen. It is counted for the saves at once
     * ([requestsBuilt]): it may have changed the memory, and the save on leaving that follows
     * must find it counted already.
     */
    fun stopReadingAhead() {
        val reading = readingAhead ?: return
        readingAhead = null
        if (reading.job.isActive && !reading.counted) {
            reading.counted = true
            builtRequests.incrementAndGet()
        }
        reading.job.cancel()
    }

    // --- Internals: the model's saved memory -----------------------------------------------------

    /**
     * Starts the restore of the saved memory of the chat [id] once the load that is under way has
     * ended: at the opening, for the chat on screen, so that it is read back while the user reads
     * and types. Every request waits for it to have returned before it is built ([run]).
     */
    private fun queueRestore(id: String) {
        val load = loading?.job
        restoreJob = scope.launch {
            load?.join()
            awaitExternalEngineIdle()
            if (closed) return@launch
            val session = sessions[id] ?: return@launch
            val spec = models.firstOrNull { it.id == session.modelId } ?: return@launch
            if (engineHolds != id) restoreMemory(id, spec)
        }
    }

    /**
     * Has the engine read back the saved memory of the chat [id], when there is a vault and
     * [spec] is the loaded model, with the context size the user chose. Main thread, in turn with
     * the replies. While it runs, a prune of the chat marks and forgets as for a chat the engine
     * holds ([forgetIfHeld]).
     */
    private suspend fun restoreMemory(id: String, spec: ModelSpec) {
        val vault = memoryVault() ?: return
        val loaded = engine.state.value
        if (loaded !is EngineState.Ready || loaded.modelId != spec.id) return
        restoring = id
        try {
            val result = engine.restoreMemory(vault, conversationKeyOf(id), requestSettings(spec).maxContextTokens)
            if (result is MemoryRestoreResult.Restored || result == MemoryRestoreResult.AlreadyHeld) {
                engineHolds = id
                // A restore empties the memory before it fills it with this chat's, made with the
                // text of now: the store has just compared the saved memory's header with it.
                if (result is MemoryRestoreResult.Restored) {
                    mayHold.clear()
                    readRequestTexts.remove(id)
                }
                mayHold += id
                onMemoryRestored()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: RuntimeException) {
            // The engine promises not to throw; the request reads the conversation as it is.
        } finally {
            restoring = null
        }
    }

    /**
     * Main thread: the system prompt of the model [modelId] was changed or cleared in the
     * settings. The engine's memory, and a memory saved of it, hold the whole prompt the engine
     * was given, the old system prompt included; neither may keep that text now that the user has
     * replaced it. So, as for an edit:
     * - every chat the engine may hold now ([mayHold], and the one being restored) is treated as
     *   changed, hidden from the store ([conversation]) until the engine has read a request built
     *   after this change, unless the engine has another model loaded, whose memory the prompt
     *   of [modelId] cannot be in;
     * - the saved memory is deleted at once (handed to the writer, as every deletion of a chat's
     *   memory is), which also stops a save under way. It is deleted whichever chat and model it
     *   is of: which model a memory was made with is only known by opening it, and a chat's
     *   model can have changed since. The cost is one reading of a conversation.
     */
    fun systemPromptChanged(modelId: String) {
        if (closed) return
        // What it would read was made with the prompt that is gone.
        stopReadingAhead()
        readAheadDone = null
        val loaded = (engine.state.value as? EngineState.Ready)?.modelId
        if (loaded == null || loaded == modelId) {
            val held = mayHold + listOfNotNull(engineHolds, restoring)
            if (held.isNotEmpty()) {
                val change = changes.incrementAndGet()
                for (id in held) staleSince[id] = change
            }
        }
        writer.submit(MEMORY_KEY, urgent = true) {
            try {
                deleteSavedMemory()
            } catch (_: IOException) {
                // The store's checks refuse the memory of a hidden chat, and delete it, before it could be used.
            }
        }
    }

    /** The conversation key of what the engine holds now, as far as this class knows; null when nothing. From any thread. */
    fun heldConversationKey(): String? = engineHolds?.let(::conversationKeyOf)

    /**
     * True when the engine holds a chat's conversation, as far as this class knows, and no change
     * since the engine last read it hides that chat from the store ([conversation]): there is a
     * conversation the store could save now. Reads only what is in memory and takes no lock, so
     * that the lock can ask it on the main thread at the moment it decides how to close.
     */
    fun holdsSavableConversation(): Boolean = engineHolds?.let { !staleSince.containsKey(it) } == true

    /**
     * The conversation [conversationKey] names as it would be asked of the model [modelId] now,
     * for the store of the saved memory; see [MemoryConversations.conversation]. Null for a key
     * that is not a chat's, for a model this build does not offer, for a chat that was deleted,
     * and for one whose stored messages were changed since the engine last read a request of it
     * (see the class comment). A chat that was not opened since the unlock is read from the disk.
     * Its [MemoryConversation.requestText] is what a request to that model carries besides the
     * messages now: the system prompt the settings hold for it, taken from [requestSettings] as a
     * reply's request takes it, and no other system text, because nothing sets any yet. Its
     * [MemoryConversation.readRequestText] is what the last request of the chat that the engine
     * has read in this session carried ([readRequestTexts]), null when there was none. From any
     * thread.
     *
     * @throws IOException when the chat's file exists and cannot be read.
     */
    override fun conversation(conversationKey: String, modelId: String): MemoryConversation? {
        val id = chatIdOf(conversationKey) ?: return null
        val spec = models.firstOrNull { it.id == modelId } ?: return null
        if (staleSince.containsKey(id)) return null
        val listed = _state.value.chats.firstOrNull { it.id == id }
        val session = sessions[id] ?: run {
            if (listed == null) return null
            when (val loaded = store.load(id)) {
                is SessionStore.Loaded.Readable -> loaded.session
                SessionStore.Loaded.Missing -> return null
                SessionStore.Loaded.Unreadable -> throw IOException("The chat cannot be read")
            }
        }
        val oldest = listOfNotNull(listed?.oldestMessageAtMillis, session.messages.minOfOrNull { it.createdAtMillis }).minOrNull() ?: return null
        return MemoryConversation(id, session.messages, oldest, requestTextFor(spec), readRequestTexts[id], pinned = session.pinned)
    }

    /**
     * What a request to [spec] carries into the prompt besides the messages, as [run] builds one
     * now: the system prompt from [requestSettings], and no other system text
     * ([us.theworkmans.proseplow.core.engine.GenerationRequest.extraSystemText]), which nothing
     * sets yet. When tools add such text, it is to be taken from the same place as the request
     * takes it, here as there, so that a memory made with other tool text is not restored.
     */
    private fun requestTextFor(spec: ModelSpec): RequestText {
        val settings = requestSettings(spec)
        return RequestText(settings.systemPrompt, if (spec.supportsTools) settings.extraSystemText else null)
    }

    private fun onEvent(reply: Running, event: GenerationEvent) {
        val session = sessions[reply.sessionId] ?: return
        when (event) {
            is GenerationEvent.HistoryTrimmed ->
                _state.update { it.copy(trimmedMessages = it.trimmedMessages + (reply.sessionId to event.droppedMessages)) }
            is GenerationEvent.ContextGrown -> note(reply) { it.copy(grownTo = event.toTokens, reread = it.reread || event.rereading) }
            is GenerationEvent.ContextLimited ->
                note(reply) { it.copy(limitedAt = event.limitTokens, limitedByMemory = event.reason == GenerationEvent.ContextLimited.Reason.MEMORY) }
            is GenerationEvent.PromptProgress -> phase(reply, TurnPhase.ReadingPrompt(event.evaluatedTokens, event.totalTokens))
            // Text added, or text the model took back: either way the message changes as it is written.
            is GenerationEvent.TextDelta, is GenerationEvent.TextReplaced -> {
                phase(reply, TurnPhase.Writing)
                commit(session.applyEvent(reply.assistantId, event, clock), urgent = false)
            }
            is GenerationEvent.Done, is GenerationEvent.Error -> {
                commit(session.applyEvent(reply.assistantId, event, clock), urgent = true)
            }
        }
    }

    private fun note(reply: Running, change: (ContextNote) -> ContextNote) {
        _state.update { it.copy(contextNotes = it.contextNotes + (reply.sessionId to change(it.contextNotes[reply.sessionId] ?: ContextNote()))) }
    }

    private fun phase(reply: Running, phase: TurnPhase) {
        _state.update { state -> if (state.turn?.phase == phase) state else state.copy(turn = Turn(reply.sessionId, reply.assistantId, phase)) }
    }

    private fun fail(reply: Running, error: EngineError) {
        sessions[reply.sessionId]?.let { commit(it.failed(reply.assistantId, error, clock), urgent = true) }
    }

    companion object {
        /**
         * The one definition of a message too blank to send, for Send, for an edit and for the
         * button that offers either: nothing would be left of it once the prompt strips it, by
         * the models' own rule ([PromptWhitespace]). A definition of its own anywhere else (such
         * as Kotlin's `isBlank`, for which U+0085 is not whitespace) would offer a button
         * that then does nothing.
         */
        fun isBlankMessage(text: String): Boolean = PromptWhitespace.isBlank(text)

        /** The key of the index in the [CoalescingWriter]. */
        const val INDEX_KEY: String = "session-index"

        /** The key in the [CoalescingWriter] of a deletion of the saved memory for a changed system prompt. */
        const val MEMORY_KEY: String = "model-memory"

        /** How often expired chats are looked for while a session lives: every minute. */
        const val EXPIRY_INTERVAL_MILLIS: Long = 60 * 1000L

        /** How an answer ends by itself: the model ended its turn, or wrote a stop string. */
        private val ENDED_BY_ITSELF = setOf(FinishReason.END_OF_TURN, FinishReason.STOP_STRING)

        /** Maximum tool-calling rounds within a single user turn before forcing a final answer. */
        const val MAX_TOOL_ROUNDS: Int = 8

        /** How long [shutdown] waits for the engine to let go of a generation or a load. */
        const val ENGINE_TIMEOUT_MILLIS: Long = 10_000L

        /** The key of the session [id] in the [CoalescingWriter]. */
        fun sessionKey(id: String): String = "session:$id"

        /** Separate [CoalescingWriter] key for legacy mtime re-stamping so a pending [sessionKey] save is never replaced by it. */
        private fun restampKey(id: String): String = "session-date:$id"

        /**
         * The conversation key ([us.theworkmans.proseplow.core.engine.GenerationRequest.conversationKey])
         * of the chat [id]: its id after a fixed prefix. Two chats never share one, and a chat
         * keeps its key for life, through every unlock, so that a memory saved of it is found
         * again; whether that memory still fits the chat's messages is the store's to check.
         */
        fun conversationKeyOf(id: String): String = CONVERSATION_KEY_PREFIX + id

        /** The chat id in [key], or null when [key] is not a chat's conversation key. */
        fun chatIdOf(key: String): String? = key.takeIf { it.startsWith(CONVERSATION_KEY_PREFIX) }?.removePrefix(CONVERSATION_KEY_PREFIX)?.takeIf { it.isNotEmpty() }

        private const val CONVERSATION_KEY_PREFIX = "chat:"

        /** True for an event that is only emitted once the engine has read the request's prompt into its memory. */
        private fun GenerationEvent.showsPromptRead(): Boolean = when (this) {
            is GenerationEvent.TextDelta, is GenerationEvent.TextReplaced -> true
            is GenerationEvent.Done -> finishReason != FinishReason.CANCELLED
            else -> false
        }

        /**
         * True when going from [before] to [after] leaves every message a saved memory of the
         * chat can have been made from as it was: each message of [before] that is not being
         * written stands at the same place in [after] with the same id, role and date, and with
         * its text unchanged or only added to at its end (an answer that is continued). Messages
         * may be added after them. Anything else (a message removed, its text changed, its date
         * made usable) means that the saved memory may hold text that is gone, and it is deleted
         * before the chat is written ([SessionStore.save]).
         *
         * The message being written is left out: its text changes with every piece of the reply,
         * text is only ever taken back from what the same reply wrote, and no memory is saved
         * while a reply is being written.
         */
        fun keepsSavedMemory(before: ChatSession, after: ChatSession): Boolean {
            if (before.messages === after.messages) return true
            for ((index, old) in before.messages.withIndex()) {
                if (old.status == MessageStatus.STREAMING) continue
                val new = after.messages.getOrNull(index) ?: return false
                if (new.id != old.id || new.role != old.role || new.createdAtMillis != old.createdAtMillis) return false
                if (!new.text.startsWith(old.text)) return false
            }
            return true
        }

        /**
         * True when the chat's last message can be continued by its model: an answer with some
         * text that was stopped or cut off at the length limit, written by the chat's current
         * model, while nothing is being generated.
         */
        fun canContinue(session: ChatSession): Boolean {
            val last = session.messages.lastOrNull() ?: return false
            if (session.isGenerating || last.role != Role.ASSISTANT || last.modelId != session.modelId) return false
            if (PromptWhitespace.isBlank(QwenToolFormat.stripToolCalls(last.text))) return false
            return last.status == MessageStatus.STOPPED || last.finishReason == FinishReason.LENGTH
        }
    }
}
