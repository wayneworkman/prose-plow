package us.theworkmans.proseplow.timers

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import us.theworkmans.proseplow.R
import us.theworkmans.proseplow.chat.modelName
import us.theworkmans.proseplow.core.chat.SessionSummary
import us.theworkmans.proseplow.core.model.ModelSpec
import us.theworkmans.proseplow.core.tools.ScheduleCadence
import us.theworkmans.proseplow.data.LockedContextMode
import us.theworkmans.proseplow.settings.openSystemExactAlarmSettings
import us.theworkmans.proseplow.ui.AppToasts
import us.theworkmans.proseplow.ui.NoticeCard
import us.theworkmans.proseplow.ui.ProtectWindow
import us.theworkmans.proseplow.ui.SectionTitle
import us.theworkmans.proseplow.ui.discardObscuredTouches
import java.util.Locale

/**
 * Two-tab **Schedules & Timers** workspace screen opened from the navigation drawer, chat overflow
 * menu, or a model's settings page:
 * - **Timers:** one-shot countdown wakeup timers and per-model `"Timers"` tool toggles.
 * - **Schedules:** recurring daily, weekly, every-N-hours and 5-field cron prompt schedules with
 *   create/edit/enable/pause/delete controls, per-schedule locked-context and locked-Wikipedia
 *   options, and per-model `"Recurring schedules"` tool toggles.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SchedulesTimersScreen(
    viewModel: SchedulesTimersViewModel,
    onBack: () -> Unit,
    onOpenExactAlarmSettings: (Context) -> Boolean = ::openSystemExactAlarmSettings,
) {
    ProtectWindow()
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val resources = LocalResources.current
    val snackbarHostState = remember { SnackbarHostState() }
    val exactAlarmUnavailable = stringResource(R.string.timers_exact_alarm_unavailable)

    LifecycleResumeEffect(viewModel) {
        viewModel.refreshExactAlarmStatus()
        onPauseOrDispose { }
    }

    val shouldTick = state.activeTimers.isNotEmpty() || viewModel.selectedTab == SchedulesTimersTab.SCHEDULES
    LaunchedEffect(viewModel, shouldTick) {
        if (!shouldTick) return@LaunchedEffect
        while (true) {
            delay(1_000L)
            viewModel.tickNow()
        }
    }

    LaunchedEffect(viewModel, resources) {
        viewModel.notices.collect { notice ->
            val text = when (notice) {
                SchedulesTimersViewModel.Notice.Started -> resources.getString(R.string.timers_started_notice)
                SchedulesTimersViewModel.Notice.Cancelled -> resources.getString(R.string.timers_cancelled_notice)
                SchedulesTimersViewModel.Notice.ScheduleSaved -> resources.getString(R.string.schedules_saved_notice)
                SchedulesTimersViewModel.Notice.ScheduleEnabled -> resources.getString(R.string.schedules_enabled_notice)
                SchedulesTimersViewModel.Notice.SchedulePaused -> resources.getString(R.string.schedules_paused_notice)
                SchedulesTimersViewModel.Notice.ScheduleDeleted -> resources.getString(R.string.schedules_deleted_notice)
                is SchedulesTimersViewModel.Notice.Rejected -> notice.message
            }
            snackbarHostState.showSnackbar(text)
        }
    }

    val activeTab = viewModel.selectedTab
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        stringResource(R.string.schedules_timers_title),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.semantics { heading() },
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = stringResource(R.string.back))
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding)
                .imePadding(),
        ) {
            PrimaryTabRow(selectedTabIndex = activeTab.ordinal) {
                Tab(
                    selected = activeTab == SchedulesTimersTab.TIMERS,
                    onClick = { viewModel.selectTab(SchedulesTimersTab.TIMERS) },
                    text = { Text(stringResource(R.string.schedules_tab_timers)) },
                )
                Tab(
                    selected = activeTab == SchedulesTimersTab.SCHEDULES,
                    onClick = { viewModel.selectTab(SchedulesTimersTab.SCHEDULES) },
                    text = { Text(stringResource(R.string.schedules_tab_schedules)) },
                )
            }

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    stringResource(
                        when (activeTab) {
                            SchedulesTimersTab.TIMERS -> R.string.schedules_timers_intro
                            SchedulesTimersTab.SCHEDULES -> R.string.schedules_tab_intro
                        },
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                if (state.showExactAlarmBanner) {
                    NoticeCard(
                        title = stringResource(R.string.timers_exact_alarm_banner_title),
                        detail = stringResource(R.string.timers_exact_alarm_banner_body),
                    ) {
                        OutlinedButton(
                            onClick = {
                                if (viewModel.requestAllowExactAlarms()) {
                                    if (!onOpenExactAlarmSettings(context)) {
                                        AppToasts.show(context, exactAlarmUnavailable)
                                    }
                                }
                            },
                        ) {
                            Text(stringResource(R.string.timers_exact_alarm_allow))
                        }
                    }
                }

                when (activeTab) {
                    SchedulesTimersTab.TIMERS -> TimersTabContent(viewModel = viewModel, state = state)
                    SchedulesTimersTab.SCHEDULES -> SchedulesTabContent(viewModel = viewModel, state = state)
                }
            }
        }
    }

    state.deleteScheduleRequest?.let { req ->
        DeleteScheduleDialog(
            request = req,
            onConfirm = viewModel::confirmDeleteSchedule,
            onDismiss = viewModel::dismissDeleteSchedule,
        )
    }
}

@Composable
private fun TimersTabContent(
    viewModel: SchedulesTimersViewModel,
    state: SchedulesTimersUiState,
) {
    NewTimerSection(viewModel = viewModel, state = state)

    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

    ActiveTimersSection(
        timers = state.activeTimers,
        onCancel = viewModel::cancelTimer,
    )

    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

    ModelToolAccessSection(
        supportText = stringResource(R.string.timers_models_support),
        models = state.toolCapableModels,
        isEnabled = { model -> state.storedSettings.tools(model.id).timers },
        onToggle = viewModel::setModelTimersEnabled,
    )
}

@Composable
private fun SchedulesTabContent(
    viewModel: SchedulesTimersViewModel,
    state: SchedulesTimersUiState,
) {
    ScheduleEditorSection(viewModel = viewModel, state = state)

    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

    SavedSchedulesSection(
        schedules = state.savedSchedules,
        onToggleEnabled = viewModel::setScheduleEnabled,
        onEdit = viewModel::startEditingSchedule,
        onDelete = viewModel::requestDeleteSchedule,
    )

    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

    ModelToolAccessSection(
        supportText = stringResource(R.string.schedules_models_support),
        models = state.toolCapableModels,
        isEnabled = { model -> state.storedSettings.tools(model.id).schedules },
        onToggle = viewModel::setModelSchedulesEnabled,
    )
}

@Composable
private fun NewTimerSection(
    viewModel: SchedulesTimersViewModel,
    state: SchedulesTimersUiState,
) {
    SectionTitle(stringResource(R.string.timers_new_heading))

    if (state.models.isEmpty()) {
        Text(
            stringResource(R.string.about_no_models),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        return
    }

    OutlinedTextField(
        value = viewModel.labelText,
        onValueChange = viewModel::onLabelChange,
        label = { Text(stringResource(R.string.timers_label_field)) },
        placeholder = { Text(stringResource(R.string.timers_label_hint)) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
        modifier = Modifier.fillMaxWidth(),
    )

    val invalidDuration = viewModel.durationInvalid
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        OutlinedTextField(
            value = viewModel.hoursText,
            onValueChange = viewModel::onHoursChange,
            label = { Text(stringResource(R.string.timers_hours_label)) },
            singleLine = true,
            isError = invalidDuration,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, autoCorrectEnabled = false),
            modifier = Modifier.weight(1f),
        )
        OutlinedTextField(
            value = viewModel.minutesText,
            onValueChange = viewModel::onMinutesChange,
            label = { Text(stringResource(R.string.timers_minutes_label)) },
            singleLine = true,
            isError = invalidDuration,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, autoCorrectEnabled = false),
            modifier = Modifier.weight(1f),
        )
        OutlinedTextField(
            value = viewModel.secondsText,
            onValueChange = viewModel::onSecondsChange,
            label = { Text(stringResource(R.string.timers_seconds_label)) },
            singleLine = true,
            isError = invalidDuration,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, autoCorrectEnabled = false),
            modifier = Modifier.weight(1f),
        )
    }
    if (invalidDuration) {
        Text(
            stringResource(R.string.timers_duration_invalid),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
    } else {
        Text(
            stringResource(R.string.timers_duration_support),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    OutlinedTextField(
        value = viewModel.promptText,
        onValueChange = viewModel::onPromptChange,
        label = { Text(stringResource(R.string.timers_prompt_label)) },
        placeholder = { Text(stringResource(R.string.timers_prompt_hint)) },
        minLines = 2,
        maxLines = 6,
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
        modifier = Modifier.fillMaxWidth(),
    )

    TimerModelPicker(
        models = state.models,
        selectedModelId = viewModel.selectedModelId,
        onSelect = viewModel::onSelectModel,
    )

    TimerTargetChatPicker(
        chats = state.chats,
        selectedChatId = viewModel.selectedTargetChatId,
        onSelect = viewModel::onSelectTargetChat,
    )

    if (viewModel.selectedTargetChatId != null) {
        LockedContextModeGroup(
            selected = viewModel.selectedContextMode,
            onSelect = viewModel::onSelectContextMode,
        )
    }

    Button(
        onClick = { viewModel.startTimer() },
        enabled = viewModel.canStartTimer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(stringResource(R.string.timers_start_button))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ScheduleEditorSection(
    viewModel: SchedulesTimersViewModel,
    state: SchedulesTimersUiState,
) {
    val isEditing = viewModel.editingScheduleId != null
    SectionTitle(
        stringResource(
            if (isEditing) R.string.schedules_edit_heading else R.string.schedules_new_heading,
        ),
    )

    if (state.models.isEmpty()) {
        Text(
            stringResource(R.string.about_no_models),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        return
    }

    OutlinedTextField(
        value = viewModel.scheduleLabelText,
        onValueChange = viewModel::onScheduleLabelChange,
        label = { Text(stringResource(R.string.timers_label_field)) },
        placeholder = { Text(stringResource(R.string.schedules_label_hint)) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
        modifier = Modifier.fillMaxWidth(),
    )

    ScheduleCadencePicker(
        selected = viewModel.scheduleCadenceChoice,
        onSelect = viewModel::onSelectScheduleCadenceChoice,
    )

    val cadenceError = viewModel.scheduleCadenceError
    when (viewModel.scheduleCadenceChoice) {
        ScheduleCadenceChoice.DAILY -> {
            ScheduleHourMinuteRow(
                hourText = viewModel.scheduleHourText,
                minuteText = viewModel.scheduleMinuteText,
                isError = cadenceError == ScheduleCadenceError.INVALID_TIME,
                onHourChange = viewModel::onScheduleHourChange,
                onMinuteChange = viewModel::onScheduleMinuteChange,
            )
        }
        ScheduleCadenceChoice.WEEKLY -> {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    stringResource(R.string.schedules_days_label),
                    style = MaterialTheme.typography.labelLarge,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    for (isoDay in 1..7) {
                        val dayChosen = isoDay in viewModel.scheduleDaysIso
                        FilterChip(
                            selected = dayChosen,
                            onClick = { viewModel.onToggleScheduleDay(isoDay) },
                            label = { Text(dayLabelResource(isoDay)) },
                        )
                    }
                }
            }
            ScheduleHourMinuteRow(
                hourText = viewModel.scheduleHourText,
                minuteText = viewModel.scheduleMinuteText,
                isError = cadenceError == ScheduleCadenceError.INVALID_TIME,
                onHourChange = viewModel::onScheduleHourChange,
                onMinuteChange = viewModel::onScheduleMinuteChange,
            )
        }
        ScheduleCadenceChoice.EVERY_N_HOURS -> {
            val isIntervalError = cadenceError == ScheduleCadenceError.INVALID_INTERVAL
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = viewModel.scheduleIntervalHoursText,
                    onValueChange = viewModel::onScheduleIntervalHoursChange,
                    label = { Text(stringResource(R.string.schedules_interval_hours_label)) },
                    singleLine = true,
                    isError = isIntervalError,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, autoCorrectEnabled = false),
                    modifier = Modifier.weight(1f),
                )
                OutlinedTextField(
                    value = viewModel.scheduleAnchorMinuteText,
                    onValueChange = viewModel::onScheduleAnchorMinuteChange,
                    label = { Text(stringResource(R.string.schedules_anchor_minute_label)) },
                    singleLine = true,
                    isError = isIntervalError,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, autoCorrectEnabled = false),
                    modifier = Modifier.weight(1f),
                )
            }
        }
        ScheduleCadenceChoice.CRON -> {
            val isCronError = cadenceError != null
            OutlinedTextField(
                value = viewModel.scheduleCronText,
                onValueChange = viewModel::onScheduleCronChange,
                label = { Text(stringResource(R.string.schedules_cron_label)) },
                placeholder = { Text(stringResource(R.string.schedules_cron_hint)) },
                singleLine = true,
                isError = isCronError,
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                stringResource(R.string.schedules_cron_support),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    if (cadenceError != null) {
        val errorString = stringResource(
            when (cadenceError) {
                ScheduleCadenceError.INVALID_TIME -> R.string.schedules_time_invalid
                ScheduleCadenceError.NO_DAYS_SELECTED -> R.string.schedules_days_invalid
                ScheduleCadenceError.INVALID_INTERVAL -> R.string.schedules_interval_invalid
                ScheduleCadenceError.CRON_SYNTAX -> R.string.schedules_cron_invalid
                ScheduleCadenceError.CRON_UNDER_15_MINUTES -> R.string.schedules_cron_invalid_15m
                ScheduleCadenceError.CRON_NEVER_MATCHES -> R.string.schedules_cron_invalid_never
            },
        )
        Text(
            errorString,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
    } else {
        viewModel.scheduleNextFirePreview?.let { preview ->
            Text(
                stringResource(R.string.schedules_next_preview, preview),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
    }

    OutlinedTextField(
        value = viewModel.schedulePromptText,
        onValueChange = viewModel::onSchedulePromptChange,
        label = { Text(stringResource(R.string.schedules_prompt_label)) },
        placeholder = { Text(stringResource(R.string.schedules_prompt_hint)) },
        minLines = 2,
        maxLines = 6,
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
        modifier = Modifier.fillMaxWidth(),
    )

    TimerModelPicker(
        models = state.models,
        selectedModelId = viewModel.scheduleModelId,
        onSelect = viewModel::onSelectScheduleModel,
    )

    TimerTargetChatPicker(
        chats = state.chats,
        selectedChatId = viewModel.scheduleTargetChatId,
        onSelect = viewModel::onSelectScheduleTargetChat,
    )

    if (viewModel.scheduleTargetChatId != null) {
        LockedContextModeGroup(
            selected = viewModel.scheduleContextMode,
            onSelect = viewModel::onSelectScheduleContextMode,
        )
    }

    if (viewModel.scheduleModelSupportsTools) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .toggleable(
                    value = viewModel.scheduleAllowLockedWikipedia,
                    role = Role.Switch,
                    onValueChange = viewModel::onScheduleAllowLockedWikipediaChange,
                )
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    stringResource(R.string.schedules_allow_locked_wikipedia),
                    style = MaterialTheme.typography.bodyLarge,
                )
                Text(
                    stringResource(R.string.schedules_allow_locked_wikipedia_support),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(checked = viewModel.scheduleAllowLockedWikipedia, onCheckedChange = null)
        }
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Button(
            onClick = { viewModel.saveSchedule() },
            enabled = viewModel.canSaveSchedule,
            modifier = Modifier.weight(1f),
        ) {
            Text(stringResource(R.string.schedules_save_button))
        }
        if (isEditing) {
            OutlinedButton(
                onClick = { viewModel.cancelEditingSchedule() },
            ) {
                Text(stringResource(R.string.schedules_cancel_edit_button))
            }
        }
    }
}

@Composable
private fun ScheduleHourMinuteRow(
    hourText: String,
    minuteText: String,
    isError: Boolean,
    onHourChange: (String) -> Unit,
    onMinuteChange: (String) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        OutlinedTextField(
            value = hourText,
            onValueChange = onHourChange,
            label = { Text(stringResource(R.string.schedules_hour_label)) },
            singleLine = true,
            isError = isError,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, autoCorrectEnabled = false),
            modifier = Modifier.weight(1f),
        )
        OutlinedTextField(
            value = minuteText,
            onValueChange = onMinuteChange,
            label = { Text(stringResource(R.string.schedules_minute_label)) },
            singleLine = true,
            isError = isError,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, autoCorrectEnabled = false),
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun ScheduleCadencePicker(
    selected: ScheduleCadenceChoice,
    onSelect: (ScheduleCadenceChoice) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            stringResource(R.string.schedules_cadence_label),
            style = MaterialTheme.typography.labelLarge,
        )
        Box {
            OutlinedButton(
                onClick = { expanded = true },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    cadenceChoiceLabel(selected),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
            DropdownMenu(
                expanded = expanded,
                onDismissRequest = { expanded = false },
                modifier = Modifier.discardObscuredTouches(),
            ) {
                ProtectWindow()
                for (choice in ScheduleCadenceChoice.entries) {
                    val isCurrent = choice == selected
                    DropdownMenuItem(
                        text = {
                            Text(
                                cadenceChoiceLabel(choice),
                                fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Normal,
                            )
                        },
                        onClick = {
                            expanded = false
                            onSelect(choice)
                        },
                        modifier = Modifier.semantics { this.selected = isCurrent },
                    )
                }
            }
        }
    }
}

@Composable
private fun cadenceChoiceLabel(choice: ScheduleCadenceChoice): String = stringResource(
    when (choice) {
        ScheduleCadenceChoice.DAILY -> R.string.schedules_cadence_daily
        ScheduleCadenceChoice.WEEKLY -> R.string.schedules_cadence_weekly
        ScheduleCadenceChoice.EVERY_N_HOURS -> R.string.schedules_cadence_every_n_hours
        ScheduleCadenceChoice.CRON -> R.string.schedules_cadence_cron
    },
)

@Composable
private fun dayLabelResource(isoDay: Int): String = stringResource(
    when (isoDay) {
        1 -> R.string.schedules_day_mon
        2 -> R.string.schedules_day_tue
        3 -> R.string.schedules_day_wed
        4 -> R.string.schedules_day_thu
        5 -> R.string.schedules_day_fri
        6 -> R.string.schedules_day_sat
        else -> R.string.schedules_day_sun
    },
)

@Composable
private fun formatCadenceSummary(cadence: ScheduleCadence): String = when (cadence) {
    is ScheduleCadence.Daily ->
        stringResource(
            R.string.schedules_summary_daily,
            ScheduleCadence.formatHourMinute(cadence.hour, cadence.minute),
        )
    is ScheduleCadence.Weekly -> {
        val daysText = cadence.daysIso.sorted().map { dayLabelResource(it) }.joinToString(", ")
        stringResource(
            R.string.schedules_summary_weekly,
            daysText,
            ScheduleCadence.formatHourMinute(cadence.hour, cadence.minute),
        )
    }
    is ScheduleCadence.EveryNHours ->
        pluralStringResource(
            R.plurals.schedules_summary_every_hours,
            cadence.intervalHours,
            cadence.intervalHours,
            String.format(Locale.US, "%02d", cadence.anchorMinute),
        )
    is ScheduleCadence.Cron ->
        stringResource(R.string.schedules_summary_cron, cadence.expression)
}

@Composable
private fun SavedSchedulesSection(
    schedules: List<SavedScheduleUiItem>,
    onToggleEnabled: (String, Boolean) -> Unit,
    onEdit: (String) -> Unit,
    onDelete: (String) -> Unit,
) {
    SectionTitle(stringResource(R.string.schedules_saved_heading))
    if (schedules.isEmpty()) {
        Text(
            stringResource(R.string.schedules_saved_empty),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        return
    }
    val untitledChat = stringResource(R.string.chat_untitled)
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        for (item in schedules) {
            SavedScheduleCard(
                item = item,
                untitledChat = untitledChat,
                onToggleEnabled = { enabled -> onToggleEnabled(item.id, enabled) },
                onEdit = { onEdit(item.id) },
                onDelete = { onDelete(item.id) },
            )
        }
    }
}

@Composable
private fun SavedScheduleCard(
    item: SavedScheduleUiItem,
    untitledChat: String,
    onToggleEnabled: (Boolean) -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val displayTitle = item.label.ifEmpty { item.prompt }
    val modelDisplay = modelName(item.modelId)
    val targetLine = if (item.createsNewChat) {
        stringResource(R.string.timers_target_line_new, modelDisplay)
    } else {
        val chatTitle = item.targetChatTitle?.ifEmpty { untitledChat } ?: untitledChat
        stringResource(R.string.timers_target_line_chat, modelDisplay, chatTitle)
    }
    val contextLine = if (!item.createsNewChat) {
        stringResource(
            when (item.contextMode) {
                LockedContextMode.RECENT_CONTEXT -> R.string.timers_context_recent
                LockedContextMode.STANDALONE -> R.string.timers_context_standalone
            },
        )
    } else {
        null
    }
    val toggleDescription = stringResource(
        if (item.enabled) R.string.schedules_pause_named else R.string.schedules_enable_named,
        displayTitle,
    )
    val editDescription = stringResource(R.string.schedules_edit_named, displayTitle)
    val deleteDescription = stringResource(R.string.schedules_delete_named, displayTitle)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.medium)
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                displayTitle,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Switch(
                checked = item.enabled,
                onCheckedChange = onToggleEnabled,
                modifier = Modifier.semantics { contentDescription = toggleDescription },
            )
        }
        if (item.label.isNotEmpty()) {
            Text(
                item.prompt,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            formatCadenceSummary(item.cadence),
            style = MaterialTheme.typography.bodyMedium,
            fontFamily = if (item.cadence is ScheduleCadence.Cron) FontFamily.Monospace else null,
        )
        Text(
            if (item.enabled) {
                stringResource(R.string.schedules_next_run_line, item.nextFireFormatted)
            } else {
                stringResource(R.string.schedules_status_paused)
            },
            style = MaterialTheme.typography.labelLarge,
            color = if (item.enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            targetLine,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (contextLine != null) {
            Text(
                contextLine,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (item.allowLockedWikipedia) {
            Text(
                stringResource(R.string.schedules_locked_wikipedia_badge),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.tertiary,
            )
        }
        Row(
            modifier = Modifier.padding(top = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(
                onClick = onEdit,
                modifier = Modifier.semantics { contentDescription = editDescription },
            ) {
                Text(stringResource(R.string.schedules_edit_button))
            }
            OutlinedButton(
                onClick = onDelete,
                modifier = Modifier.semantics { contentDescription = deleteDescription },
            ) {
                Text(stringResource(R.string.delete))
            }
        }
    }
}

@Composable
private fun DeleteScheduleDialog(
    request: DeleteScheduleRequest,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.schedules_delete_title)) },
        text = {
            ProtectWindow()
            Text(stringResource(R.string.schedules_delete_message, request.displayTitle))
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) {
                Text(stringResource(R.string.delete))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}

@Composable
private fun TimerModelPicker(
    models: List<ModelSpec>,
    selectedModelId: String,
    onSelect: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val currentName = modelName(selectedModelId)
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            stringResource(R.string.timers_model_label),
            style = MaterialTheme.typography.labelLarge,
        )
        Box {
            OutlinedButton(
                onClick = { expanded = true },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    currentName,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
            DropdownMenu(
                expanded = expanded,
                onDismissRequest = { expanded = false },
                modifier = Modifier.discardObscuredTouches(),
            ) {
                ProtectWindow()
                for (model in models) {
                    val isCurrent = model.id == selectedModelId
                    DropdownMenuItem(
                        text = {
                            Text(
                                modelName(model.id),
                                fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Normal,
                            )
                        },
                        onClick = {
                            expanded = false
                            onSelect(model.id)
                        },
                        modifier = Modifier.semantics { selected = isCurrent },
                    )
                }
            }
        }
    }
}

@Composable
private fun TimerTargetChatPicker(
    chats: List<SessionSummary>,
    selectedChatId: String?,
    onSelect: (String?) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val newChatLabel = stringResource(R.string.timers_target_new_chat)
    val untitledLabel = stringResource(R.string.chat_untitled)
    val selectedTitle = if (selectedChatId == null) {
        newChatLabel
    } else {
        val found = chats.firstOrNull { it.id == selectedChatId }
        found?.title?.ifEmpty { untitledLabel } ?: newChatLabel
    }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            stringResource(R.string.timers_target_label),
            style = MaterialTheme.typography.labelLarge,
        )
        Box {
            OutlinedButton(
                onClick = { expanded = true },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    selectedTitle,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
            DropdownMenu(
                expanded = expanded,
                onDismissRequest = { expanded = false },
                modifier = Modifier.discardObscuredTouches(),
            ) {
                ProtectWindow()
                val newSelected = selectedChatId == null
                DropdownMenuItem(
                    text = {
                        Text(
                            newChatLabel,
                            fontWeight = if (newSelected) FontWeight.Bold else FontWeight.Normal,
                        )
                    },
                    onClick = {
                        expanded = false
                        onSelect(null)
                    },
                    modifier = Modifier.semantics { selected = newSelected },
                )
                for (chat in chats) {
                    val isCurrent = chat.id == selectedChatId
                    val title = chat.title.ifEmpty { untitledLabel }
                    DropdownMenuItem(
                        text = {
                            Text(
                                title,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Normal,
                            )
                        },
                        onClick = {
                            expanded = false
                            onSelect(chat.id)
                        },
                        modifier = Modifier.semantics { selected = isCurrent },
                    )
                }
            }
        }
    }
}

@Composable
private fun LockedContextModeGroup(
    selected: LockedContextMode,
    onSelect: (LockedContextMode) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            stringResource(R.string.timers_context_heading),
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.semantics { heading() },
        )
        Column(modifier = Modifier.selectableGroup()) {
            ContextModeRadioRow(
                title = stringResource(R.string.timers_context_recent),
                support = stringResource(R.string.timers_context_recent_support),
                selected = selected == LockedContextMode.RECENT_CONTEXT,
                onClick = { onSelect(LockedContextMode.RECENT_CONTEXT) },
            )
            ContextModeRadioRow(
                title = stringResource(R.string.timers_context_standalone),
                support = stringResource(R.string.timers_context_standalone_support),
                selected = selected == LockedContextMode.STANDALONE,
                onClick = { onSelect(LockedContextMode.STANDALONE) },
            )
        }
    }
}

@Composable
private fun ContextModeRadioRow(
    title: String,
    support: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        RadioButton(selected = selected, onClick = null)
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(
                support,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ActiveTimersSection(
    timers: List<ActiveTimerUiItem>,
    onCancel: (String) -> Unit,
) {
    SectionTitle(stringResource(R.string.timers_active_heading))
    if (timers.isEmpty()) {
        Text(
            stringResource(R.string.timers_active_empty),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        return
    }
    val untitledChat = stringResource(R.string.chat_untitled)
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        for (item in timers) {
            ActiveTimerCard(
                item = item,
                untitledChat = untitledChat,
                onCancel = { onCancel(item.id) },
            )
        }
    }
}

@Composable
private fun ActiveTimerCard(
    item: ActiveTimerUiItem,
    untitledChat: String,
    onCancel: () -> Unit,
) {
    val displayTitle = item.label.ifEmpty { item.prompt }
    val modelDisplay = modelName(item.modelId)
    val targetLine = if (item.createsNewChat) {
        stringResource(R.string.timers_target_line_new, modelDisplay)
    } else {
        val chatTitle = item.targetChatTitle?.ifEmpty { untitledChat } ?: untitledChat
        stringResource(R.string.timers_target_line_chat, modelDisplay, chatTitle)
    }
    val contextLine = if (!item.createsNewChat) {
        stringResource(
            when (item.contextMode) {
                LockedContextMode.RECENT_CONTEXT -> R.string.timers_context_recent
                LockedContextMode.STANDALONE -> R.string.timers_context_standalone
            },
        )
    } else {
        null
    }
    val cancelDescription = stringResource(R.string.timers_cancel_named, displayTitle)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.medium)
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            displayTitle,
            style = MaterialTheme.typography.titleMedium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (item.label.isNotEmpty()) {
            Text(
                item.prompt,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            stringResource(R.string.timers_remaining_line, item.remainingFormatted),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
        )
        Text(
            targetLine,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (contextLine != null) {
            Text(
                contextLine,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        OutlinedButton(
            onClick = onCancel,
            modifier = Modifier
                .padding(top = 4.dp)
                .semantics { contentDescription = cancelDescription },
        ) {
            Text(stringResource(R.string.timers_cancel_button))
        }
    }
}

@Composable
private fun ModelToolAccessSection(
    supportText: String,
    models: List<ModelSpec>,
    isEnabled: (ModelSpec) -> Boolean,
    onToggle: (String, Boolean) -> Unit,
) {
    SectionTitle(stringResource(R.string.timers_models_heading))
    Text(
        supportText,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    if (models.isEmpty()) {
        Text(
            stringResource(R.string.wikipedia_no_tool_models),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        return
    }
    for (model in models) {
        val checked = isEnabled(model)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .toggleable(
                    value = checked,
                    role = Role.Switch,
                    onValueChange = { onToggle(model.id, it) },
                )
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                modelName(model.id),
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.weight(1f),
            )
            Switch(checked = checked, onCheckedChange = null)
        }
    }
}
