package us.theworkmans.proseplow.timers

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import us.theworkmans.proseplow.chat.ChatController
import us.theworkmans.proseplow.chat.OpenChat
import us.theworkmans.proseplow.core.chat.SessionSummary
import us.theworkmans.proseplow.core.model.ModelCatalog
import us.theworkmans.proseplow.core.model.ModelSpec
import us.theworkmans.proseplow.core.prompt.PromptWhitespace
import us.theworkmans.proseplow.core.tools.CronSchedule
import us.theworkmans.proseplow.core.tools.ScheduleCadence
import us.theworkmans.proseplow.core.tools.ScheduleTools
import us.theworkmans.proseplow.core.tools.TimerTools
import us.theworkmans.proseplow.data.AppSettings
import us.theworkmans.proseplow.data.ArmedTimerRecord
import us.theworkmans.proseplow.data.LockedContextMode
import us.theworkmans.proseplow.data.RecurringScheduleRecord
import us.theworkmans.proseplow.data.ScheduleStore
import us.theworkmans.proseplow.data.SettingsStore
import us.theworkmans.proseplow.data.TimerStore
import us.theworkmans.proseplow.settings.PermissionsViewModel
import java.time.ZoneId
import java.util.Locale

/** Top-level tab selection on [SchedulesTimersScreen]. */
enum class SchedulesTimersTab {
    TIMERS,
    SCHEDULES,
}

/** Recurrence kind choice in the **Schedules** create/edit form. */
enum class ScheduleCadenceChoice {
    DAILY,
    WEEKLY,
    EVERY_N_HOURS,
    CRON,
}

/** Reason the currently entered schedule cadence fields are invalid. */
enum class ScheduleCadenceError {
    INVALID_TIME,
    NO_DAYS_SELECTED,
    INVALID_INTERVAL,
    CRON_SYNTAX,
    CRON_UNDER_15_MINUTES,
    CRON_NEVER_MATCHES,
}

/** Pending confirmation prompt before deleting a saved recurring schedule. */
data class DeleteScheduleRequest(
    val id: String,
    val displayTitle: String,
)

/**
 * Immutable presentation item for one active armed timer on [SchedulesTimersScreen].
 */
data class ActiveTimerUiItem(
    val id: String,
    val label: String,
    val prompt: String,
    val modelId: String,
    val targetChatId: String?,
    val targetChatTitle: String?,
    val createsNewChat: Boolean,
    val contextMode: LockedContextMode,
    val remainingFormatted: String,
    val remainingSeconds: Long,
)

/**
 * Immutable presentation item for one saved recurring schedule on [SchedulesTimersScreen].
 */
data class SavedScheduleUiItem(
    val id: String,
    val label: String,
    val prompt: String,
    val cadence: ScheduleCadence,
    val enabled: Boolean,
    val modelId: String,
    val targetChatId: String?,
    val targetChatTitle: String?,
    val createsNewChat: Boolean,
    val contextMode: LockedContextMode,
    val allowLockedWikipedia: Boolean,
    val nextFireAtWallMillis: Long,
    val nextFireFormatted: String,
)

/**
 * Immutable screen state published by [SchedulesTimersViewModel].
 */
data class SchedulesTimersUiState(
    val models: List<ModelSpec> = emptyList(),
    val toolCapableModels: List<ModelSpec> = emptyList(),
    val chats: List<SessionSummary> = emptyList(),
    val activeTimers: List<ActiveTimerUiItem> = emptyList(),
    val savedSchedules: List<SavedScheduleUiItem> = emptyList(),
    val deleteScheduleRequest: DeleteScheduleRequest? = null,
    val storedSettings: AppSettings = AppSettings(),
    val showExactAlarmBanner: Boolean = false,
)

/**
 * ViewModel for the two-tab **Schedules & Timers** panel opened from the chat navigation drawer,
 * the chat overflow menu, or a model's settings page.
 *
 * All form fields are kept strictly in memory for the unlocked session and are never placed into
 * Android saved instance state.
 */
class SchedulesTimersViewModel(
    private val timerStore: TimerStore,
    private val scheduleStore: ScheduleStore,
    private val settings: SettingsStore,
    private val chat: ChatController,
    val models: List<ModelSpec>,
    private val sdkInt: Int,
    private val isOsExactAlarmGranted: () -> Boolean,
    private val onAllowExactAlarmsInApp: () -> Unit = {},
    private val nowWallMillis: () -> Long,
    private val zoneProvider: () -> ZoneId = ZoneId::systemDefault,
) : ViewModel() {

    sealed interface Notice {
        data object Started : Notice
        data object Cancelled : Notice
        data object ScheduleSaved : Notice
        data object ScheduleEnabled : Notice
        data object SchedulePaused : Notice
        data object ScheduleDeleted : Notice
        data class Rejected(val message: String) : Notice
    }

    private val _notices = Channel<Notice>(Channel.BUFFERED)
    val notices: Flow<Notice> = _notices.receiveAsFlow()

    private val nowTick = MutableStateFlow(nowWallMillis())
    private val osExactAlarmState = MutableStateFlow(checkOsExactAlarms())
    private val pendingDeleteRequest = MutableStateFlow<DeleteScheduleRequest?>(null)

    var selectedTab: SchedulesTimersTab by mutableStateOf(SchedulesTimersTab.TIMERS)
        private set

    // --- Timers tab form state ---

    var labelText: String by mutableStateOf("")
        private set

    var hoursText: String by mutableStateOf("0")
        private set

    var minutesText: String by mutableStateOf("5")
        private set

    var secondsText: String by mutableStateOf("0")
        private set

    var promptText: String by mutableStateOf("")
        private set

    var selectedModelId: String by mutableStateOf(initialModelId())
        private set

    /** Target conversation identifier for a new timer, or null for `"New chat"`. */
    var selectedTargetChatId: String? by mutableStateOf(null)
        private set

    var selectedContextMode: LockedContextMode by mutableStateOf(LockedContextMode.RECENT_CONTEXT)
        private set

    // --- Schedules tab form state ---

    /** Identifier of the saved schedule currently loaded into the form for editing, or null when creating. */
    var editingScheduleId: String? by mutableStateOf(null)
        private set

    var scheduleLabelText: String by mutableStateOf("")
        private set

    var scheduleCadenceChoice: ScheduleCadenceChoice by mutableStateOf(ScheduleCadenceChoice.DAILY)
        private set

    var scheduleHourText: String by mutableStateOf("8")
        private set

    var scheduleMinuteText: String by mutableStateOf("00")
        private set

    /** Selected ISO weekday numbers (`1`=Monday through `7`=Sunday) when [scheduleCadenceChoice] is [ScheduleCadenceChoice.WEEKLY]. */
    var scheduleDaysIso: Set<Int> by mutableStateOf(setOf(1))
        private set

    var scheduleIntervalHoursText: String by mutableStateOf("4")
        private set

    var scheduleAnchorMinuteText: String by mutableStateOf("0")
        private set

    var scheduleCronText: String by mutableStateOf("0 9 * * 1-5")
        private set

    var schedulePromptText: String by mutableStateOf("")
        private set

    var scheduleModelId: String by mutableStateOf(initialModelId())
        private set

    /** Target conversation identifier for a recurring schedule, or null for `"New chat"`. */
    var scheduleTargetChatId: String? by mutableStateOf(null)
        private set

    var scheduleContextMode: LockedContextMode by mutableStateOf(LockedContextMode.RECENT_CONTEXT)
        private set

    var scheduleAllowLockedWikipedia: Boolean by mutableStateOf(false)
        private set

    val toolCapableModels: List<ModelSpec> = models.filter { it.supportsTools }

    private data class CoreFlows(
        val timers: List<ArmedTimerRecord>,
        val schedules: List<RecurringScheduleRecord>,
        val stored: AppSettings,
        val chats: List<SessionSummary>,
    )

    private val coreFlows = combine(
        timerStore.timers,
        scheduleStore.schedules,
        settings.settings,
        chat.state,
    ) { timers, schedules, stored, chatState ->
        CoreFlows(timers = timers, schedules = schedules, stored = stored, chats = chatState.chats)
    }

    val state: StateFlow<SchedulesTimersUiState> = combine(
        coreFlows,
        nowTick,
        osExactAlarmState,
        pendingDeleteRequest,
    ) { core, now, osExact, deleteReq ->
        val chatList = core.chats
        if (selectedTargetChatId != null && chatList.none { it.id == selectedTargetChatId }) {
            selectedTargetChatId = null
        }
        if (scheduleTargetChatId != null && chatList.none { it.id == scheduleTargetChatId }) {
            scheduleTargetChatId = null
        }
        if (editingScheduleId != null && core.schedules.none { it.id == editingScheduleId }) {
            editingScheduleId = null
        }
        val chatTitlesById = chatList.associate { it.id to it.title }
        val activeItems = core.timers.map { record ->
            toTimerUiItem(record, chatTitlesById, now)
        }
        val zone = zoneProvider()
        val scheduleItems = core.schedules.map { record ->
            toScheduleUiItem(record, chatTitlesById, zone)
        }
        val validDeleteReq = deleteReq?.takeIf { req -> core.schedules.any { it.id == req.id } }
        val showBanner = sdkInt >= PermissionsViewModel.FIRST_EXACT_ALARM_SDK &&
            (!osExact || core.stored.exactAlarmsSuppressed)
        SchedulesTimersUiState(
            models = models,
            toolCapableModels = toolCapableModels,
            chats = chatList,
            activeTimers = activeItems,
            savedSchedules = scheduleItems,
            deleteScheduleRequest = validDeleteReq,
            storedSettings = core.stored,
            showExactAlarmBanner = showBanner,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = buildInitialState(),
    )

    // --- Timers validation ---

    /** Total countdown duration parsed from [hoursText], [minutesText] and [secondsText], or null if non-numeric. */
    val parsedDurationSeconds: Long?
        get() = parseDurationFields(hoursText, minutesText, secondsText)

    /** True when the entered hours/minutes/seconds do not represent a valid duration in `30s..30d`. */
    val durationInvalid: Boolean
        get() {
            val total = parsedDurationSeconds ?: return true
            return total !in TimerTools.MIN_DURATION_SECONDS..TimerTools.MAX_DURATION_SECONDS
        }

    /** True when `"Start timer"` may be pressed. */
    val canStartTimer: Boolean
        get() {
            if (models.isEmpty() || durationInvalid) return false
            val stripped = PromptWhitespace.strip(promptText)
            if (stripped.isEmpty() || stripped.length > TimerTools.MAX_PROMPT_CHARS) return false
            return state.value.activeTimers.size < TimerTools.MAX_ACTIVE_TIMERS
        }

    // --- Schedules validation & live preview ---

    /** Validated [ScheduleCadence] built from the current Schedules form inputs, or null if invalid. */
    val parsedScheduleCadence: ScheduleCadence?
        get() = evaluateScheduleCadence().first

    /** Validation error on the current Schedules cadence inputs, or null when valid. */
    val scheduleCadenceError: ScheduleCadenceError?
        get() = evaluateScheduleCadence().second

    /** Live formatted preview of the next scheduled occurrence, or null while cadence inputs are invalid. */
    val scheduleNextFirePreview: String?
        get() {
            val cadence = parsedScheduleCadence ?: return null
            val now = nowTick.value.coerceAtLeast(1L)
            val zone = zoneProvider()
            val nextMillis = cadence.nextFireAfter(now, zone, anchorWallMillis = now) ?: return null
            return ScheduleCadence.formatWallTime(nextMillis, zone)
        }

    /** True when the currently selected schedule model supports tool calling (so locked Wikipedia opt-in applies). */
    val scheduleModelSupportsTools: Boolean
        get() = models.firstOrNull { it.id == scheduleModelId }?.supportsTools == true

    /** True when `"Save schedule"` may be pressed. */
    val canSaveSchedule: Boolean
        get() {
            if (models.isEmpty() || parsedScheduleCadence == null) return false
            val stripped = PromptWhitespace.strip(schedulePromptText)
            if (stripped.isEmpty() || stripped.length > ScheduleTools.MAX_PROMPT_CHARS) return false
            val editingId = editingScheduleId
            if (editingId != null) return true
            val currentItems = state.value.savedSchedules
            return currentItems.size < ScheduleStore.MAX_STORED_SCHEDULES &&
                currentItems.count { it.enabled } < ScheduleTools.MAX_ACTIVE_SCHEDULES
        }

    fun selectTab(tab: SchedulesTimersTab) {
        selectedTab = tab
        nowTick.value = nowWallMillis()
    }

    // --- Timers form mutations ---

    fun onLabelChange(text: String) {
        labelText = text.replace('\r', ' ').replace('\n', ' ')
    }

    fun onHoursChange(text: String) {
        hoursText = text.trim()
    }

    fun onMinutesChange(text: String) {
        minutesText = text.trim()
    }

    fun onSecondsChange(text: String) {
        secondsText = text.trim()
    }

    fun onPromptChange(text: String) {
        promptText = text
    }

    fun onSelectModel(modelId: String) {
        if (models.any { it.id == modelId }) {
            selectedModelId = modelId
        }
    }

    /** Selects an existing chat by [chatId], or `"New chat"` when [chatId] is null. */
    fun onSelectTargetChat(chatId: String?) {
        if (chatId == null || chat.state.value.chats.any { it.id == chatId }) {
            selectedTargetChatId = chatId
        }
    }

    fun onSelectContextMode(mode: LockedContextMode) {
        selectedContextMode = mode
    }

    // --- Schedules form mutations ---

    fun onScheduleLabelChange(text: String) {
        scheduleLabelText = text.replace('\r', ' ').replace('\n', ' ')
    }

    fun onSelectScheduleCadenceChoice(choice: ScheduleCadenceChoice) {
        scheduleCadenceChoice = choice
    }

    fun onScheduleHourChange(text: String) {
        scheduleHourText = text.trim()
    }

    fun onScheduleMinuteChange(text: String) {
        scheduleMinuteText = text.trim()
    }

    /** Toggles ISO weekday [isoDay] (`1`=Mon .. `7`=Sun) in [scheduleDaysIso]. */
    fun onToggleScheduleDay(isoDay: Int) {
        if (isoDay !in 1..7) return
        scheduleDaysIso = if (isoDay in scheduleDaysIso) {
            scheduleDaysIso - isoDay
        } else {
            (scheduleDaysIso + isoDay).sorted().toCollection(LinkedHashSet())
        }
    }

    fun onScheduleIntervalHoursChange(text: String) {
        scheduleIntervalHoursText = text.trim()
    }

    fun onScheduleAnchorMinuteChange(text: String) {
        scheduleAnchorMinuteText = text.trim()
    }

    fun onScheduleCronChange(text: String) {
        scheduleCronText = text.replace('\r', ' ').replace('\n', ' ')
    }

    fun onSchedulePromptChange(text: String) {
        schedulePromptText = text
    }

    fun onSelectScheduleModel(modelId: String) {
        val chosen = models.firstOrNull { it.id == modelId } ?: return
        scheduleModelId = chosen.id
        if (!chosen.supportsTools) {
            scheduleAllowLockedWikipedia = false
        }
    }

    fun onSelectScheduleTargetChat(chatId: String?) {
        if (chatId == null || chat.state.value.chats.any { it.id == chatId }) {
            scheduleTargetChatId = chatId
        }
    }

    fun onSelectScheduleContextMode(mode: LockedContextMode) {
        scheduleContextMode = mode
    }

    fun onScheduleAllowLockedWikipediaChange(allowed: Boolean) {
        scheduleAllowLockedWikipedia = scheduleModelSupportsTools && allowed
    }

    /** Loads an existing saved schedule [scheduleId] into the Schedules form for editing. */
    fun startEditingSchedule(scheduleId: String) {
        val existing = scheduleStore.schedules.value.firstOrNull { it.id == scheduleId } ?: return
        selectedTab = SchedulesTimersTab.SCHEDULES
        editingScheduleId = existing.id
        scheduleLabelText = existing.label
        schedulePromptText = existing.prompt
        scheduleModelId = models.firstOrNull { it.id == existing.modelId }?.id ?: initialModelId()
        scheduleTargetChatId = if (existing.createsNewChat) {
            null
        } else {
            existing.targetChatId.takeIf { id -> chat.state.value.chats.any { it.id == id } }
        }
        scheduleContextMode = existing.contextMode
        scheduleAllowLockedWikipedia = scheduleModelSupportsTools && existing.allowLockedWikipedia
        when (val cadence = existing.cadence) {
            is ScheduleCadence.Daily -> {
                scheduleCadenceChoice = ScheduleCadenceChoice.DAILY
                scheduleHourText = cadence.hour.toString()
                scheduleMinuteText = String.format(Locale.US, "%02d", cadence.minute)
            }
            is ScheduleCadence.Weekly -> {
                scheduleCadenceChoice = ScheduleCadenceChoice.WEEKLY
                scheduleDaysIso = cadence.daysIso.sorted().toCollection(LinkedHashSet())
                scheduleHourText = cadence.hour.toString()
                scheduleMinuteText = String.format(Locale.US, "%02d", cadence.minute)
            }
            is ScheduleCadence.EveryNHours -> {
                scheduleCadenceChoice = ScheduleCadenceChoice.EVERY_N_HOURS
                scheduleIntervalHoursText = cadence.intervalHours.toString()
                scheduleAnchorMinuteText = cadence.anchorMinute.toString()
            }
            is ScheduleCadence.Cron -> {
                scheduleCadenceChoice = ScheduleCadenceChoice.CRON
                scheduleCronText = cadence.expression
            }
        }
        nowTick.value = nowWallMillis()
    }

    /** Exits edit mode on the Schedules form and resets the form fields to defaults. */
    fun cancelEditingSchedule() {
        editingScheduleId = null
        resetScheduleFormFields()
    }

    /** Validates and saves a new or edited recurring schedule. */
    fun saveSchedule(): Boolean {
        val cadence = parsedScheduleCadence ?: return false
        val strippedPrompt = PromptWhitespace.strip(schedulePromptText)
        if (strippedPrompt.isEmpty() || models.isEmpty()) return false
        val editingId = editingScheduleId
        val outcome = if (editingId == null) {
            scheduleStore.createFromUi(
                label = scheduleLabelText,
                cadence = cadence,
                prompt = strippedPrompt,
                modelId = scheduleModelId,
                targetChatId = scheduleTargetChatId,
                contextMode = scheduleContextMode,
                allowLockedWikipedia = scheduleModelSupportsTools && scheduleAllowLockedWikipedia,
            )
        } else {
            scheduleStore.updateFromUi(
                scheduleId = editingId,
                label = scheduleLabelText,
                cadence = cadence,
                prompt = strippedPrompt,
                modelId = scheduleModelId,
                targetChatId = scheduleTargetChatId,
                contextMode = scheduleContextMode,
                allowLockedWikipedia = scheduleModelSupportsTools && scheduleAllowLockedWikipedia,
            )
        }
        return when (outcome) {
            is ScheduleStore.SaveResult.Saved -> {
                editingScheduleId = null
                resetScheduleFormFields()
                nowTick.value = nowWallMillis()
                _notices.trySend(Notice.ScheduleSaved)
                true
            }
            is ScheduleStore.SaveResult.Rejected -> {
                _notices.trySend(Notice.Rejected(outcome.reason))
                false
            }
        }
    }

    /** Enables or pauses the saved recurring schedule [scheduleId]. */
    fun setScheduleEnabled(scheduleId: String, enabled: Boolean): Boolean {
        return when (val outcome = scheduleStore.setEnabled(scheduleId, enabled)) {
            is ScheduleStore.SaveResult.Saved -> {
                nowTick.value = nowWallMillis()
                _notices.trySend(if (enabled) Notice.ScheduleEnabled else Notice.SchedulePaused)
                true
            }
            is ScheduleStore.SaveResult.Rejected -> {
                _notices.trySend(Notice.Rejected(outcome.reason))
                false
            }
        }
    }

    /** Opens the delete confirmation dialog for [scheduleId]. */
    fun requestDeleteSchedule(scheduleId: String) {
        val existing = scheduleStore.schedules.value.firstOrNull { it.id == scheduleId } ?: return
        val title = existing.label.ifEmpty {
            val single = existing.prompt.replace('\r', ' ').replace('\n', ' ').trim()
            if (single.length <= 60) single else single.take(57) + "..."
        }
        pendingDeleteRequest.value = DeleteScheduleRequest(id = existing.id, displayTitle = title)
    }

    /** Dismisses the delete confirmation dialog without deleting the schedule. */
    fun dismissDeleteSchedule() {
        pendingDeleteRequest.value = null
    }

    /** Confirms and deletes the schedule named in [SchedulesTimersUiState.deleteScheduleRequest]. */
    fun confirmDeleteSchedule() {
        val req = pendingDeleteRequest.value ?: return
        deleteSchedule(req.id)
    }

    /** Permanently deletes [scheduleId], cancelling its OS alarm and destroying its Keystore key. */
    fun deleteSchedule(scheduleId: String): Boolean {
        if (pendingDeleteRequest.value?.id == scheduleId) {
            pendingDeleteRequest.value = null
        }
        if (editingScheduleId == scheduleId) {
            cancelEditingSchedule()
        }
        val deleted = scheduleStore.deleteSchedule(scheduleId)
        if (deleted) {
            nowTick.value = nowWallMillis()
            _notices.trySend(Notice.ScheduleDeleted)
        }
        return deleted
    }

    /** Advances the live countdown clock used to format remaining times on screen. */
    fun tickNow() {
        nowTick.value = nowWallMillis()
    }

    /**
     * Re-checks `AlarmManager.canScheduleExactAlarms()` on `ON_RESUME` and upgrades any active
     * fallback timer or schedule alarms to exact alarms if exact-alarm access was just granted.
     */
    fun refreshExactAlarmStatus() {
        val before = osExactAlarmState.value
        val current = checkOsExactAlarms()
        osExactAlarmState.value = current
        nowTick.value = nowWallMillis()
        if (!before && current && !settings.settings.value.exactAlarmsSuppressed) {
            timerStore.rescheduleAllAlarms()
            scheduleStore.rescheduleAllAlarms()
        }
    }

    /**
     * Clears any in-app exact-alarm block in `settings.enc`, re-schedules active timers and enabled
     * schedules if the OS special access is already granted, and returns true when the caller
     * should also launch the system `ACTION_REQUEST_SCHEDULE_EXACT_ALARM` settings screen.
     */
    fun requestAllowExactAlarms(): Boolean {
        if (settings.settings.value.exactAlarmsSuppressed) {
            settings.update(urgent = true) { it.withExactAlarmsSuppressed(false) }
        }
        onAllowExactAlarmsInApp()
        val osGranted = checkOsExactAlarms()
        osExactAlarmState.value = osGranted
        return if (osGranted) {
            timerStore.rescheduleAllAlarms()
            scheduleStore.rescheduleAllAlarms()
            false
        } else {
            sdkInt >= PermissionsViewModel.FIRST_EXACT_ALARM_SDK
        }
    }

    /** Validates the form and arms a new one-shot countdown wakeup timer. */
    fun startTimer(): Boolean {
        val duration = parsedDurationSeconds
        if (duration == null || duration !in TimerTools.MIN_DURATION_SECONDS..TimerTools.MAX_DURATION_SECONDS) {
            return false
        }
        val strippedPrompt = PromptWhitespace.strip(promptText)
        if (strippedPrompt.isEmpty() || models.isEmpty()) return false
        val outcome = timerStore.createFromUi(
            label = labelText,
            durationSeconds = duration,
            prompt = strippedPrompt,
            modelId = selectedModelId,
            targetChatId = selectedTargetChatId,
            contextMode = selectedContextMode,
        )
        return when (outcome) {
            is TimerStore.CreateResult.Created -> {
                labelText = ""
                promptText = ""
                nowTick.value = nowWallMillis()
                _notices.trySend(Notice.Started)
                true
            }
            is TimerStore.CreateResult.Rejected -> {
                _notices.trySend(Notice.Rejected(outcome.reason))
                false
            }
        }
    }

    /** Cancels and deletes the active timer [timerId]. */
    fun cancelTimer(timerId: String) {
        if (timerStore.cancelTimer(timerId)) {
            nowTick.value = nowWallMillis()
            _notices.trySend(Notice.Cancelled)
        }
    }

    /** Turns the per-model `"Timers"` tool switch on or off for [modelId]. */
    fun setModelTimersEnabled(modelId: String, enabled: Boolean) {
        if (models.none { it.id == modelId && it.supportsTools }) return
        settings.update(urgent = true) { it.withTimersTool(modelId, enabled) }
    }

    /** Turns the per-model `"Recurring schedules"` tool switch on or off for [modelId]. */
    fun setModelSchedulesEnabled(modelId: String, enabled: Boolean) {
        if (models.none { it.id == modelId && it.supportsTools }) return
        settings.update(urgent = true) { it.withSchedulesTool(modelId, enabled) }
    }

    private fun resetScheduleFormFields() {
        scheduleLabelText = ""
        schedulePromptText = ""
        scheduleAllowLockedWikipedia = false
    }

    private fun evaluateScheduleCadence(): Pair<ScheduleCadence?, ScheduleCadenceError?> {
        return when (scheduleCadenceChoice) {
            ScheduleCadenceChoice.DAILY -> {
                val hour = parseBoundedInt(scheduleHourText, 0, 23)
                val minute = parseBoundedInt(scheduleMinuteText, 0, 59)
                if (hour == null || minute == null) {
                    null to ScheduleCadenceError.INVALID_TIME
                } else {
                    ScheduleCadence.Daily(hour = hour, minute = minute) to null
                }
            }
            ScheduleCadenceChoice.WEEKLY -> {
                if (scheduleDaysIso.isEmpty()) {
                    return null to ScheduleCadenceError.NO_DAYS_SELECTED
                }
                val hour = parseBoundedInt(scheduleHourText, 0, 23)
                val minute = parseBoundedInt(scheduleMinuteText, 0, 59)
                if (hour == null || minute == null) {
                    null to ScheduleCadenceError.INVALID_TIME
                } else {
                    ScheduleCadence.Weekly(daysIso = scheduleDaysIso, hour = hour, minute = minute) to null
                }
            }
            ScheduleCadenceChoice.EVERY_N_HOURS -> {
                val interval = parseBoundedInt(
                    scheduleIntervalHoursText,
                    ScheduleCadence.MIN_INTERVAL_HOURS,
                    ScheduleCadence.MAX_INTERVAL_HOURS,
                )
                val anchor = parseBoundedInt(scheduleAnchorMinuteText, 0, 59)
                if (interval == null || anchor == null) {
                    null to ScheduleCadenceError.INVALID_INTERVAL
                } else {
                    ScheduleCadence.EveryNHours(intervalHours = interval, anchorMinute = anchor) to null
                }
            }
            ScheduleCadenceChoice.CRON -> {
                when (val parsed = CronSchedule.parse(scheduleCronText)) {
                    is CronSchedule.ParseResult.Valid ->
                        ScheduleCadence.Cron(parsed.normalized) to null
                    is CronSchedule.ParseResult.Invalid -> {
                        val err = when {
                            parsed.reason.contains("15 minutes") -> ScheduleCadenceError.CRON_UNDER_15_MINUTES
                            parsed.reason.contains("never matches") -> ScheduleCadenceError.CRON_NEVER_MATCHES
                            else -> ScheduleCadenceError.CRON_SYNTAX
                        }
                        null to err
                    }
                }
            }
        }
    }

    private fun checkOsExactAlarms(): Boolean =
        sdkInt < PermissionsViewModel.FIRST_EXACT_ALARM_SDK || isOsExactAlarmGranted()

    private fun initialModelId(): String {
        val openModelId = (chat.state.value.open as? OpenChat.Ready)?.session?.modelId
        return models.firstOrNull { it.id == openModelId }?.id
            ?: models.firstOrNull { it.id == ModelCatalog.default.id }?.id
            ?: models.firstOrNull()?.id
            ?: ModelCatalog.default.id
    }

    private fun buildInitialState(): SchedulesTimersUiState {
        val now = nowTick.value
        val chatList = chat.state.value.chats
        val titles = chatList.associate { it.id to it.title }
        val stored = settings.settings.value
        val osExact = osExactAlarmState.value
        val zone = zoneProvider()
        return SchedulesTimersUiState(
            models = models,
            toolCapableModels = toolCapableModels,
            chats = chatList,
            activeTimers = timerStore.timers.value.map { toTimerUiItem(it, titles, now) },
            savedSchedules = scheduleStore.schedules.value.map { toScheduleUiItem(it, titles, zone) },
            deleteScheduleRequest = pendingDeleteRequest.value,
            storedSettings = stored,
            showExactAlarmBanner = sdkInt >= PermissionsViewModel.FIRST_EXACT_ALARM_SDK &&
                (!osExact || stored.exactAlarmsSuppressed),
        )
    }

    private fun toTimerUiItem(
        record: ArmedTimerRecord,
        chatTitlesById: Map<String, String>,
        now: Long,
    ): ActiveTimerUiItem {
        val remainingSeconds = ((record.fireAtWallMillis - now + 999L).coerceAtLeast(0L)) / 1_000L
        return ActiveTimerUiItem(
            id = record.id,
            label = record.label,
            prompt = record.prompt,
            modelId = record.modelId,
            targetChatId = if (record.createsNewChat) null else record.targetChatId,
            targetChatTitle = if (record.createsNewChat) null else chatTitlesById[record.targetChatId],
            createsNewChat = record.createsNewChat,
            contextMode = record.contextMode,
            remainingFormatted = TimerTools.formatCountdownSeconds(remainingSeconds),
            remainingSeconds = remainingSeconds,
        )
    }

    private fun toScheduleUiItem(
        record: RecurringScheduleRecord,
        chatTitlesById: Map<String, String>,
        zone: ZoneId,
    ): SavedScheduleUiItem = SavedScheduleUiItem(
        id = record.id,
        label = record.label,
        prompt = record.prompt,
        cadence = record.cadence,
        enabled = record.enabled,
        modelId = record.modelId,
        targetChatId = if (record.createsNewChat) null else record.targetChatId,
        targetChatTitle = if (record.createsNewChat) null else chatTitlesById[record.targetChatId],
        createsNewChat = record.createsNewChat,
        contextMode = record.contextMode,
        allowLockedWikipedia = record.allowLockedWikipedia,
        nextFireAtWallMillis = record.nextFireAtWallMillis,
        nextFireFormatted = ScheduleCadence.formatWallTime(record.nextFireAtWallMillis, zone),
    )

    companion object {
        private const val MAX_HOURS_FIELD: Long = 720L
        private const val MAX_MINUTES_FIELD: Long = 43_200L
        private const val MAX_SECONDS_FIELD: Long = 2_592_000L

        /** Parses optional non-negative hours, minutes and seconds fields into total whole seconds. */
        fun parseDurationFields(hoursRaw: String, minutesRaw: String, secondsRaw: String): Long? {
            val h = parsePart(hoursRaw, MAX_HOURS_FIELD) ?: return null
            val m = parsePart(minutesRaw, MAX_MINUTES_FIELD) ?: return null
            val s = parsePart(secondsRaw, MAX_SECONDS_FIELD) ?: return null
            return h * 3_600L + m * 60L + s
        }

        private fun parsePart(raw: String, maxAllowed: Long): Long? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return 0L
            if (!trimmed.all { it in '0'..'9' }) return null
            val parsed = trimmed.toLongOrNull() ?: return null
            return parsed.takeIf { it in 0L..maxAllowed }
        }

        private fun parseBoundedInt(raw: String, min: Int, max: Int): Int? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.length > 4 || !trimmed.all { it in '0'..'9' }) return null
            val parsed = trimmed.toIntOrNull() ?: return null
            return parsed.takeIf { it in min..max }
        }
    }
}
