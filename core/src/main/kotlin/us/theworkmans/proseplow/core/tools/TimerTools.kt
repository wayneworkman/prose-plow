package us.theworkmans.proseplow.core.tools

import us.theworkmans.proseplow.core.prompt.PromptWhitespace
import java.util.Locale

/**
 * Where an armed wakeup timer set by a model delivers its prompt when it expires.
 *
 * Model tool calls are strictly confined to [OWN] (continuing the calling chat) or [NEW] (starting
 * a fresh chat); targeting any other existing chat by ID or title is rejected so a model cannot
 * cross chat boundaries.
 */
enum class TimerTargetContext(val wireValue: String) {
    /** Continues the chat from which `timer_set` was called. */
    OWN("own"),

    /** Creates a separate new chat when the timer fires. */
    NEW("new"),
    ;

    companion object {
        /** Parses `"own"` (or blank/null) and `"new"`; returns null for any other value. */
        fun parse(raw: String?): TimerTargetContext? {
            val normalized = raw?.trim()?.lowercase(Locale.US).orEmpty()
            return when (normalized) {
                "", "own" -> OWN
                "new" -> NEW
                else -> null
            }
        }
    }
}

/**
 * Read-only view of one active armed wakeup timer exposed to `timer_list`.
 *
 * @property id unique timer identifier (`[A-Za-z0-9_-]{1,64}`).
 * @property label optional single-line user or model label (empty when unset).
 * @property prompt prompt text queued for delivery when the timer fires.
 * @property targetContext whether this timer continues its calling chat or opens a new chat.
 * @property ownerChatId chat from which the timer was created, or null when created from the UI.
 * @property targetChatId destination chat identifier, or null when creating an unassigned new chat.
 * @property fireAtWallMillis scheduled wall-clock epoch milliseconds.
 * @property remainingSeconds whole seconds remaining at query time (clamped to `>= 0`).
 * @property unattendedDepth consecutive unattended background wakeup depth (`0` when human/UI initiated).
 */
data class ArmedTimerSummary(
    val id: String,
    val label: String,
    val prompt: String,
    val targetContext: TimerTargetContext,
    val ownerChatId: String?,
    val targetChatId: String?,
    val fireAtWallMillis: Long,
    val remainingSeconds: Long,
    val unattendedDepth: Int = 0,
) {
    /** True when a model running inside [chatId] is permitted to see or cancel this timer. */
    fun isVisibleToChat(chatId: String): Boolean =
        chatId.isNotEmpty() && (ownerChatId == chatId || targetChatId == chatId)
}

/**
 * Validated request from `timer_set` handed to [TimerBackend.setTimer].
 *
 * @property chatId identifier of the chat executing the tool call.
 * @property modelId identifier of the model executing the tool call.
 * @property durationSeconds countdown duration in whole seconds (`30..2_592_000`).
 * @property prompt stripped non-empty wakeup prompt text.
 * @property targetContext validated target context ([TimerTargetContext.OWN] or [TimerTargetContext.NEW]).
 * @property label optional single-line label (empty when omitted).
 * @property unattendedDepth `0` for human-initiated turns, or `parentDepth + 1` during an unattended wakeup.
 */
data class TimerSetRequest(
    val chatId: String,
    val modelId: String,
    val durationSeconds: Long,
    val prompt: String,
    val targetContext: TimerTargetContext,
    val label: String,
    val unattendedDepth: Int,
)

/** Outcome of [TimerBackend.setTimer]. */
sealed interface TimerSetOutcome {
    /** The timer was persisted and its OS alarm scheduled. */
    data class Armed(val timer: ArmedTimerSummary) : TimerSetOutcome

    /** The timer could not be armed (for example, the active timer cap was reached). */
    data class Rejected(val reason: String) : TimerSetOutcome
}

/**
 * Storage and alarm-scheduling seam backing `timer_set`, `timer_list` and `timer_cancel`.
 *
 * Kept platform-free in `:core` so tool validation, chat isolation and loop-guard rules run in
 * pure JVM unit tests.
 */
interface TimerBackend {
    /** Schedules a new one-shot wakeup timer for [request]. */
    suspend fun setTimer(request: TimerSetRequest): TimerSetOutcome

    /** Lists active armed wakeup timers belonging to [chatId]. */
    suspend fun listTimersForChat(chatId: String): List<ArmedTimerSummary>

    /** Cancels [timerId] if and only if it belongs to [chatId]; returns true when cancelled. */
    suspend fun cancelTimerForChat(chatId: String, timerId: String): Boolean

    /** Backend used when wakeup timer storage is unavailable. */
    object Unavailable : TimerBackend {
        override suspend fun setTimer(request: TimerSetRequest): TimerSetOutcome =
            TimerSetOutcome.Rejected("Wakeup timers are not available in this context.")

        override suspend fun listTimersForChat(chatId: String): List<ArmedTimerSummary> = emptyList()

        override suspend fun cancelTimerForChat(chatId: String, timerId: String): Boolean = false
    }
}

/**
 * Per-chat monotonic stopwatch registry backing `stopwatch_start`, `stopwatch_read` and
 * `stopwatch_stop` across tool steps and across turns within a chat.
 *
 * Uses a monotonic millisecond source ([elapsedMillis]) so wall-clock changes never skew elapsed
 * durations or make them negative.
 */
class StopwatchBook(private val elapsedMillis: () -> Long) {
    private val startedAtByLabel = LinkedHashMap<String, Long>()

    /** Outcome of starting or restarting a named stopwatch. */
    sealed interface StartOutcome {
        data class Started(val label: String, val restarted: Boolean) : StartOutcome
        data object LimitReached : StartOutcome
    }

    /** Outcome of reading or stopping a named stopwatch. */
    sealed interface ReadOutcome {
        data class Elapsed(val label: String, val elapsedMs: Long) : ReadOutcome
        data class NotRunning(val label: String) : ReadOutcome
    }

    /** Starts [label] at zero, or resets it to zero if already running. */
    @Synchronized
    fun start(label: String): StartOutcome {
        val existed = startedAtByLabel.containsKey(label)
        if (!existed && startedAtByLabel.size >= MAX_STOPWATCHES) {
            return StartOutcome.LimitReached
        }
        startedAtByLabel[label] = elapsedMillis()
        return StartOutcome.Started(label = label, restarted = existed)
    }

    /** Reads [label]'s elapsed milliseconds without stopping it. */
    @Synchronized
    fun read(label: String): ReadOutcome {
        val started = startedAtByLabel[label] ?: return ReadOutcome.NotRunning(label)
        val elapsed = (elapsedMillis() - started).coerceAtLeast(0L)
        return ReadOutcome.Elapsed(label = label, elapsedMs = elapsed)
    }

    /** Stops and removes [label], returning its final elapsed milliseconds. */
    @Synchronized
    fun stop(label: String): ReadOutcome {
        val started = startedAtByLabel.remove(label) ?: return ReadOutcome.NotRunning(label)
        val elapsed = (elapsedMillis() - started).coerceAtLeast(0L)
        return ReadOutcome.Elapsed(label = label, elapsedMs = elapsed)
    }

    /** Number of currently running stopwatches in this book. */
    @Synchronized
    fun activeCount(): Int = startedAtByLabel.size

    /** Removes all running stopwatches. */
    @Synchronized
    fun clear() {
        startedAtByLabel.clear()
    }

    companion object {
        const val DEFAULT_LABEL: String = "default"
        const val MAX_LABEL_LENGTH: Int = 64
        const val MAX_STOPWATCHES: Int = 16
    }
}

/**
 * Pure-Kotlin tool group providing two distinct schemas under the per-model `"Timers"` switch:
 *
 * 1. **Stopwatch (`stopwatch_start`, `stopwatch_read`, `stopwatch_stop`):** monotonic elapsed-time
 *    measurement across tool calls and turns in a conversation.
 * 2. **Wakeup timers (`timer_set`, `timer_list`, `timer_cancel`):** background countdown timers
 *    with strict `"own"` / `"new"` context confinement, chat-scoped listing and cancellation,
 *    duration bounds (`30 s` to `30 days`), active count cap (`32`), and a loop guard capping
 *    consecutive unattended background wakeup chains at [MAX_UNATTENDED_CHAIN] (`3`).
 *
 * @param stopwatchForChat returns the [StopwatchBook] scoped to the given chat identifier.
 * @param backend wakeup timer persistence and scheduling seam.
 * @param currentChatId returns the active chat identifier of the turn invoking a tool, or null.
 * @param currentModelId returns the model identifier of the turn invoking a tool.
 * @param parentUnattendedDepth returns `null` during an interactive user turn, or the parent
 *   wakeup's `unattendedDepth` (`0, 1, 2, ...`) when executing inside an unattended background
 *   wakeup run.
 */
class TimerTools(
    private val stopwatchForChat: (chatId: String) -> StopwatchBook,
    private val backend: TimerBackend,
    private val currentChatId: () -> String?,
    private val currentModelId: () -> String,
    private val parentUnattendedDepth: () -> Int? = { null },
) {

    val definitions: List<ToolDefinition> = listOf(
        ToolDefinition(
            name = STOPWATCH_START,
            description = "Start a monotonic stopwatch (or reset it to zero if already running) to measure elapsed time across tool calls or turns.",
            parameters = listOf(
                ToolParameter(
                    name = "label",
                    type = "string",
                    description = "Optional single-line stopwatch name (defaults to 'default', at most 64 characters).",
                ),
            ),
        ),
        ToolDefinition(
            name = STOPWATCH_READ,
            description = "Read the elapsed time of a running stopwatch without stopping it.",
            parameters = listOf(
                ToolParameter(
                    name = "label",
                    type = "string",
                    description = "Optional stopwatch name to read (defaults to 'default').",
                ),
            ),
        ),
        ToolDefinition(
            name = STOPWATCH_STOP,
            description = "Stop a running stopwatch and return its final elapsed time.",
            parameters = listOf(
                ToolParameter(
                    name = "label",
                    type = "string",
                    description = "Optional stopwatch name to stop (defaults to 'default').",
                ),
            ),
        ),
        ToolDefinition(
            name = TIMER_SET,
            description = "Schedule a countdown wakeup timer that wakes the model in the background after duration_seconds with prompt.",
            parameters = listOf(
                ToolParameter(
                    name = "duration_seconds",
                    type = "integer",
                    description = "Countdown duration in whole seconds, from 30 (30 seconds) to 2592000 (30 days).",
                    required = true,
                ),
                ToolParameter(
                    name = "prompt",
                    type = "string",
                    description = "Message delivered to the model when the countdown expires.",
                    required = true,
                ),
                ToolParameter(
                    name = "context",
                    type = "string",
                    description = "Target chat when the timer fires: 'own' to continue this chat (default) or 'new' to open a new chat.",
                ),
                ToolParameter(
                    name = "label",
                    type = "string",
                    description = "Optional short single-line label for the timer (at most 80 characters).",
                ),
            ),
        ),
        ToolDefinition(
            name = TIMER_LIST,
            description = "List active countdown wakeup timers belonging to this chat.",
            parameters = emptyList(),
        ),
        ToolDefinition(
            name = TIMER_CANCEL,
            description = "Cancel an active countdown wakeup timer belonging to this chat by timer_id.",
            parameters = listOf(
                ToolParameter(
                    name = "timer_id",
                    type = "string",
                    description = "Identifier of the active timer in this chat to cancel.",
                    required = true,
                ),
            ),
        ),
    )

    /** True when [toolName] is one of the six stopwatch or wakeup-timer tools. */
    fun handles(toolName: String): Boolean = isTimerToolName(toolName)

    /** Executes a stopwatch or wakeup-timer [call]. Never throws on invalid model input. */
    suspend fun execute(call: ToolCall): ToolResult {
        val chatId = currentChatId()?.trim().orEmpty()
        if (chatId.isEmpty()) {
            return ToolResult(
                output = "Error: no active conversation context is available for '${call.name}'.",
                summary = "${call.name} (no active chat)",
                isError = true,
            )
        }
        return when (call.name) {
            STOPWATCH_START -> executeStopwatchStart(chatId, call.arguments)
            STOPWATCH_READ -> executeStopwatchRead(chatId, call.arguments, stop = false)
            STOPWATCH_STOP -> executeStopwatchRead(chatId, call.arguments, stop = true)
            TIMER_SET -> executeTimerSet(chatId, call.arguments)
            TIMER_LIST -> executeTimerList(chatId)
            TIMER_CANCEL -> executeTimerCancel(chatId, call.arguments)
            else -> ToolResult(
                output = "Error: unknown timer tool '${call.name}'.",
                summary = "${call.name} (unknown)",
                isError = true,
            )
        }
    }

    private fun executeStopwatchStart(chatId: String, args: Map<String, String>): ToolResult {
        val label = parseStopwatchLabel(args["label"]) ?: return ToolResult(
            output = "Error: parameter 'label' must be a single line of at most ${StopwatchBook.MAX_LABEL_LENGTH} characters.",
            summary = "Invalid stopwatch label",
            isError = true,
        )
        return when (val outcome = stopwatchForChat(chatId).start(label)) {
            is StopwatchBook.StartOutcome.Started -> {
                val verb = if (outcome.restarted) "Restarted" else "Started"
                ToolResult(
                    output = "$verb stopwatch '${outcome.label}' at 0.000s (0 ms).",
                    summary = "$verb stopwatch '${outcome.label}'",
                )
            }
            StopwatchBook.StartOutcome.LimitReached -> ToolResult(
                output = "Error: at most ${StopwatchBook.MAX_STOPWATCHES} stopwatches can run at once in one chat. Stop an existing stopwatch first.",
                summary = "Stopwatch limit reached",
                isError = true,
            )
        }
    }

    private fun executeStopwatchRead(chatId: String, args: Map<String, String>, stop: Boolean): ToolResult {
        val label = parseStopwatchLabel(args["label"]) ?: return ToolResult(
            output = "Error: parameter 'label' must be a single line of at most ${StopwatchBook.MAX_LABEL_LENGTH} characters.",
            summary = "Invalid stopwatch label",
            isError = true,
        )
        val book = stopwatchForChat(chatId)
        val outcome = if (stop) book.stop(label) else book.read(label)
        return when (outcome) {
            is StopwatchBook.ReadOutcome.Elapsed -> {
                val formatted = formatElapsedMillis(outcome.elapsedMs)
                if (stop) {
                    ToolResult(
                        output = "Stopped stopwatch '${outcome.label}' at $formatted (${outcome.elapsedMs} ms).",
                        summary = "Stopped stopwatch '${outcome.label}': $formatted",
                    )
                } else {
                    ToolResult(
                        output = "Stopwatch '${outcome.label}' is running at $formatted (${outcome.elapsedMs} ms).",
                        summary = "Stopwatch '${outcome.label}': $formatted",
                    )
                }
            }
            is StopwatchBook.ReadOutcome.NotRunning -> ToolResult(
                output = "Error: stopwatch '${outcome.label}' is not running. Call $STOPWATCH_START first.",
                summary = "Stopwatch '${outcome.label}' not running",
                isError = true,
            )
        }
    }

    private suspend fun executeTimerSet(chatId: String, args: Map<String, String>): ToolResult {
        val parentDepth = parentUnattendedDepth()
        if (parentDepth != null && parentDepth >= MAX_UNATTENDED_CHAIN) {
            return ToolResult(
                output = "Error: consecutive unattended wakeup limit ($MAX_UNATTENDED_CHAIN background timer runs without a user message) reached. Do not set another timer until the user replies.",
                summary = "Timer chain limit reached",
                isError = true,
            )
        }
        val rawDuration = args["duration_seconds"]?.trim()
        if (rawDuration.isNullOrEmpty()) {
            return ToolResult(
                output = "Error: missing required integer parameter 'duration_seconds' (between $MIN_DURATION_SECONDS and $MAX_DURATION_SECONDS).",
                summary = "Missing timer duration",
                isError = true,
            )
        }
        val durationSeconds = rawDuration.toLongOrNull()
        if (durationSeconds == null || durationSeconds !in MIN_DURATION_SECONDS..MAX_DURATION_SECONDS) {
            return ToolResult(
                output = "Error: 'duration_seconds' must be a whole number of seconds between $MIN_DURATION_SECONDS (30 seconds) and $MAX_DURATION_SECONDS (30 days).",
                summary = "Timer duration out of range",
                isError = true,
            )
        }
        val prompt = PromptWhitespace.strip(args["prompt"].orEmpty())
        if (prompt.isEmpty()) {
            return ToolResult(
                output = "Error: missing required parameter 'prompt'. Provide the non-empty message to deliver when the timer expires.",
                summary = "Missing timer prompt",
                isError = true,
            )
        }
        if (prompt.length > MAX_PROMPT_CHARS) {
            return ToolResult(
                output = "Error: 'prompt' exceeds the maximum length of $MAX_PROMPT_CHARS characters.",
                summary = "Timer prompt too long",
                isError = true,
            )
        }
        val targetContext = TimerTargetContext.parse(args["context"]) ?: return ToolResult(
            output = "Error: invalid 'context' value. Model timers may target only 'own' (this chat) or 'new' (a new chat).",
            summary = "Invalid timer context",
            isError = true,
        )
        val rawLabel = args["label"]?.trim().orEmpty()
        if (rawLabel.length > MAX_TIMER_LABEL_CHARS || rawLabel.any { it == '\n' || it == '\r' }) {
            return ToolResult(
                output = "Error: 'label' must be a single line of at most $MAX_TIMER_LABEL_CHARS characters.",
                summary = "Invalid timer label",
                isError = true,
            )
        }
        val unattendedDepth = if (parentDepth == null) 0 else parentDepth + 1
        val outcome = backend.setTimer(
            TimerSetRequest(
                chatId = chatId,
                modelId = currentModelId(),
                durationSeconds = durationSeconds,
                prompt = prompt,
                targetContext = targetContext,
                label = rawLabel,
                unattendedDepth = unattendedDepth,
            ),
        )
        return when (outcome) {
            is TimerSetOutcome.Armed -> {
                val timer = outcome.timer
                val humanDuration = formatCountdownSeconds(durationSeconds)
                val labelNote = if (timer.label.isNotEmpty()) " (${timer.label})" else ""
                ToolResult(
                    output = "Armed timer '${timer.id}'$labelNote for $humanDuration ($durationSeconds s, context='${timer.targetContext.wireValue}').",
                    summary = "Set timer$labelNote for $humanDuration",
                )
            }
            is TimerSetOutcome.Rejected -> ToolResult(
                output = "Error: ${outcome.reason}",
                summary = "Timer rejected",
                isError = true,
            )
        }
    }

    private suspend fun executeTimerList(chatId: String): ToolResult {
        val visible = backend.listTimersForChat(chatId).filter { it.isVisibleToChat(chatId) }
        if (visible.isEmpty()) {
            return ToolResult(
                output = "No active wakeup timers in this chat.",
                summary = "Listed timers (0 active)",
            )
        }
        val body = buildString {
            append("Active wakeup timers in this chat (").append(visible.size).append("):")
            for (timer in visible) {
                append("\n- id=").append(timer.id)
                if (timer.label.isNotEmpty()) append(" label=\"").append(timer.label).append('"')
                append(" remaining=").append(formatCountdownSeconds(timer.remainingSeconds))
                append(" (").append(timer.remainingSeconds).append("s)")
                append(" context=").append(timer.targetContext.wireValue)
                append(" prompt=\"").append(previewPrompt(timer.prompt)).append('"')
            }
        }
        val noun = if (visible.size == 1) "1 active" else "${visible.size} active"
        return ToolResult(
            output = body,
            summary = "Listed timers ($noun)",
        )
    }

    private suspend fun executeTimerCancel(chatId: String, args: Map<String, String>): ToolResult {
        val timerId = args["timer_id"]?.trim().orEmpty()
        if (timerId.isEmpty() || !TIMER_ID_REGEX.matches(timerId)) {
            return ToolResult(
                output = "Error: missing or invalid 'timer_id'. Call $TIMER_LIST to see active timer identifiers in this chat.",
                summary = "Invalid timer id",
                isError = true,
            )
        }
        val cancelled = backend.cancelTimerForChat(chatId, timerId)
        return if (cancelled) {
            ToolResult(
                output = "Cancelled timer '$timerId'.",
                summary = "Cancelled timer '$timerId'",
            )
        } else {
            ToolResult(
                output = "Error: no active timer with id '$timerId' in this chat.",
                summary = "Timer '$timerId' not found",
                isError = true,
            )
        }
    }

    private fun parseStopwatchLabel(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return StopwatchBook.DEFAULT_LABEL
        if (trimmed.length > StopwatchBook.MAX_LABEL_LENGTH || trimmed.any { it == '\n' || it == '\r' }) return null
        return trimmed
    }

    private fun previewPrompt(prompt: String): String {
        val singleLine = prompt.replace('\r', ' ').replace('\n', ' ').trim()
        return if (singleLine.length <= 80) singleLine else singleLine.take(77) + "..."
    }

    companion object {
        const val STOPWATCH_START: String = "stopwatch_start"
        const val STOPWATCH_READ: String = "stopwatch_read"
        const val STOPWATCH_STOP: String = "stopwatch_stop"
        const val TIMER_SET: String = "timer_set"
        const val TIMER_LIST: String = "timer_list"
        const val TIMER_CANCEL: String = "timer_cancel"

        /** Shortest allowed wakeup countdown: 30 seconds. */
        const val MIN_DURATION_SECONDS: Long = 30L

        /** Longest allowed wakeup countdown: 30 days (`2,592,000` seconds). */
        const val MAX_DURATION_SECONDS: Long = 30L * 24L * 3600L

        /** Maximum concurrently armed wakeup timers across the app. */
        const val MAX_ACTIVE_TIMERS: Int = 32

        /**
         * Maximum consecutive unattended background wakeup runs allowed to re-arm further timers
         * without an intervening human message (`depth = 0` for human/UI timers; wakeup runs increment
         * `depth = parentDepth + 1` and refuse `timer_set` once `parentDepth >= 3`).
         */
        const val MAX_UNATTENDED_CHAIN: Int = 3

        /** Maximum length of a wakeup prompt in characters. */
        const val MAX_PROMPT_CHARS: Int = 16_384

        /** Maximum length of an optional single-line timer label. */
        const val MAX_TIMER_LABEL_CHARS: Int = 80

        private val TIMER_ID_REGEX = Regex("[A-Za-z0-9_-]{1,64}")

        private val ALL_NAMES = setOf(
            STOPWATCH_START,
            STOPWATCH_READ,
            STOPWATCH_STOP,
            TIMER_SET,
            TIMER_LIST,
            TIMER_CANCEL,
        )

        /** True when [name] is one of the stopwatch or wakeup-timer tool functions. */
        fun isTimerToolName(name: String): Boolean = name in ALL_NAMES

        /** Formats monotonic elapsed [millis] in compact English (`12.345s`, `2m 05.100s`, `1h 02m 03.000s`). */
        fun formatElapsedMillis(millis: Long): String {
            val clamped = millis.coerceAtLeast(0L)
            val totalSeconds = clamped / 1_000L
            val ms = clamped % 1_000L
            val hours = totalSeconds / 3_600L
            val minutes = (totalSeconds % 3_600L) / 60L
            val seconds = totalSeconds % 60L
            return when {
                hours > 0L -> String.format(Locale.US, "%dh %02dm %02d.%03ds", hours, minutes, seconds, ms)
                minutes > 0L -> String.format(Locale.US, "%dm %02d.%03ds", minutes, seconds, ms)
                else -> String.format(Locale.US, "%d.%03ds", seconds, ms)
            }
        }

        /** Formats whole countdown [seconds] in compact English (`45s`, `5m 00s`, `2h 30m 00s`, `3d 04h 00m`). */
        fun formatCountdownSeconds(seconds: Long): String {
            val clamped = seconds.coerceAtLeast(0L)
            val days = clamped / 86_400L
            val hours = (clamped % 86_400L) / 3_600L
            val minutes = (clamped % 3_600L) / 60L
            val secs = clamped % 60L
            return when {
                days > 0L -> String.format(Locale.US, "%dd %02dh %02dm", days, hours, minutes)
                hours > 0L -> String.format(Locale.US, "%dh %02dm %02ds", hours, minutes, secs)
                minutes > 0L -> String.format(Locale.US, "%dm %02ds", minutes, secs)
                else -> "${secs}s"
            }
        }
    }
}
