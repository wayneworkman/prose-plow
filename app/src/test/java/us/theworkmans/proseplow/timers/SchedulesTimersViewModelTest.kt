package us.theworkmans.proseplow.timers

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import us.theworkmans.proseplow.AppSession
import us.theworkmans.proseplow.DataLayout
import us.theworkmans.proseplow.core.chat.Clock
import us.theworkmans.proseplow.core.engine.FakeInferenceEngine
import us.theworkmans.proseplow.core.model.ModelCatalog
import us.theworkmans.proseplow.core.tools.ScheduleCadence
import us.theworkmans.proseplow.data.LockedContextMode
import us.theworkmans.proseplow.data.TimerAlarmRegistrar
import us.theworkmans.proseplow.security.AppFiles
import us.theworkmans.proseplow.security.SessionClose
import us.theworkmans.proseplow.security.TestKeys
import java.time.ZoneId
import java.time.ZonedDateTime

@OptIn(ExperimentalCoroutinesApi::class)
class SchedulesTimersViewModelTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val mainDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun validatesDurationArmsAndCancelsTimersShowsExactAlarmBannerOnApi31PlusAndTogglesModelTool() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        var nowMillis = 1_760_000_000_000L
        var osExactGranted = false
        val scheduledAlarms = LinkedHashMap<String, Long>()
        val registrar = object : TimerAlarmRegistrar {
            override fun canScheduleExactAlarms(): Boolean = osExactGranted
            override fun schedule(jobId: String, fireAtWallMillis: Long) {
                scheduledAlarms[jobId] = fireAtWallMillis
            }
            override fun cancel(jobId: String) {
                scheduledAlarms.remove(jobId)
            }
        }
        val files = AppFiles(temp.newFolder("files"), temp.newFolder("cache"))
        val layout = DataLayout(files)
        val session = AppSession(
            cipher = TestKeys.cipher(),
            layout = layout,
            engine = FakeInferenceEngine().also { it.enqueueReply(listOf("Hello")) },
            models = listOf(ModelCatalog.QWEN35_0_8B, ModelCatalog.BORIS_2_INSTRUCT),
            mainDispatcher = testDispatcher,
            ioDispatcher = testDispatcher,
            clock = Clock { nowMillis },
            alarmRegistrar = registrar,
        )
        try {
            val existingChatId = session.chat.state.value.open.id
            session.chat.send(existingChatId, "Existing chat message")
            runCurrent()

            val vm34 = SchedulesTimersViewModel(
                timerStore = session.timerStore,
                scheduleStore = session.scheduleStore,
                settings = session.settings,
                chat = session.chat,
                models = session.models,
                sdkInt = 34,
                isOsExactAlarmGranted = { osExactGranted },
                nowWallMillis = { nowMillis },
            )
            runCurrent()

            // On API 34 with osExactGranted = false, the exact-alarm status banner is shown.
            assertTrue(vm34.state.value.showExactAlarmBanner)
            assertEquals(listOf(ModelCatalog.QWEN35_0_8B), vm34.state.value.toolCapableModels)

            // Below API 31, no exact-alarm banner is shown because exact alarms need no special access.
            val vm30 = SchedulesTimersViewModel(
                timerStore = session.timerStore,
                scheduleStore = session.scheduleStore,
                settings = session.settings,
                chat = session.chat,
                models = session.models,
                sdkInt = 30,
                isOsExactAlarmGranted = { true },
                nowWallMillis = { nowMillis },
            )
            assertFalse(vm30.state.value.showExactAlarmBanner)

            // Invalid durations (< 30s or non-numeric) block Start timer.
            vm34.onPromptChange("Check build results")
            vm34.onHoursChange("0")
            vm34.onMinutesChange("0")
            vm34.onSecondsChange("29")
            assertTrue(vm34.durationInvalid)
            assertFalse(vm34.canStartTimer)
            assertFalse(vm34.startTimer())

            vm34.onMinutesChange("abc")
            assertNull(vm34.parsedDurationSeconds)
            assertFalse(vm34.canStartTimer)

            // Valid 2m 30s timer targeting existing chat with STANDALONE ("Standalone prompt only").
            vm34.onLabelChange("Build check")
            vm34.onHoursChange("0")
            vm34.onMinutesChange("2")
            vm34.onSecondsChange("30")
            vm34.onSelectTargetChat(existingChatId)
            vm34.onSelectContextMode(LockedContextMode.STANDALONE)
            assertFalse(vm34.durationInvalid)
            assertEquals(150L, vm34.parsedDurationSeconds)
            assertTrue(vm34.canStartTimer)
            assertTrue(vm34.startTimer())
            runCurrent()

            // Form clears prompt & label after start, active timer is listed, and OS alarm is scheduled.
            assertEquals("", vm34.promptText)
            assertEquals("", vm34.labelText)
            assertEquals(1, vm34.state.value.activeTimers.size)
            val item = vm34.state.value.activeTimers.single()
            assertEquals("Build check", item.label)
            assertEquals(existingChatId, item.targetChatId)
            assertEquals(LockedContextMode.STANDALONE, item.contextMode)
            assertEquals("2m 30s", item.remainingFormatted)
            assertTrue(scheduledAlarms.containsKey(item.id))

            // Advancing clock updates live countdown formatting.
            nowMillis += 30_000L
            vm34.tickNow()
            runCurrent()
            assertEquals("2m 00s", vm34.state.value.activeTimers.single().remainingFormatted)

            // Granting OS exact-alarm access hides banner and upgrades active timer alarm on refresh.
            assertTrue("should ask caller to launch system settings while OS grant is false", vm34.requestAllowExactAlarms())
            osExactGranted = true
            vm34.refreshExactAlarmStatus()
            runCurrent()
            assertFalse(vm34.state.value.showExactAlarmBanner)

            // Per-model Timers switch updates SettingsStore and ignores non-tool models.
            assertFalse(vm34.state.value.storedSettings.tools(ModelCatalog.QWEN35_0_8B.id).timers)
            vm34.setModelTimersEnabled(ModelCatalog.QWEN35_0_8B.id, true)
            vm34.setModelTimersEnabled(ModelCatalog.BORIS_2_INSTRUCT.id, true)
            runCurrent()
            assertTrue(vm34.state.value.storedSettings.tools(ModelCatalog.QWEN35_0_8B.id).timers)
            assertFalse(vm34.state.value.storedSettings.tools(ModelCatalog.BORIS_2_INSTRUCT.id).timers)

            // Cancelling active timer removes it from UI and cancels OS alarm.
            vm34.cancelTimer(item.id)
            runCurrent()
            assertTrue(vm34.state.value.activeTimers.isEmpty())
            assertFalse(scheduledAlarms.containsKey(item.id))
        } finally {
            session.close(SessionClose.IMMEDIATE)
        }
    }

    @Test
    fun schedulesTabValidatesCadencesCreatesEditsPausesResumesDeletesAndTogglesModelSchedulesTool() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val utc = ZoneId.of("UTC")
        var nowMillis = ZonedDateTime.of(2026, 6, 15, 10, 0, 0, 0, utc).toInstant().toEpochMilli()
        val scheduledAlarms = LinkedHashMap<String, Long>()
        val registrar = object : TimerAlarmRegistrar {
            override fun schedule(jobId: String, fireAtWallMillis: Long) {
                scheduledAlarms[jobId] = fireAtWallMillis
            }
            override fun cancel(jobId: String) {
                scheduledAlarms.remove(jobId)
            }
        }
        val files = AppFiles(temp.newFolder("files-sched"), temp.newFolder("cache-sched"))
        val layout = DataLayout(files)
        val session = AppSession(
            cipher = TestKeys.cipher(),
            layout = layout,
            engine = FakeInferenceEngine().also { it.enqueueReply(listOf("Ready")) },
            models = listOf(ModelCatalog.QWEN35_0_8B, ModelCatalog.BORIS_2_INSTRUCT),
            mainDispatcher = testDispatcher,
            ioDispatcher = testDispatcher,
            clock = Clock { nowMillis },
            alarmRegistrar = registrar,
            zoneProvider = { utc },
        )
        try {
            val existingChatId = session.chat.state.value.open.id
            session.chat.send(existingChatId, "Project notes")
            runCurrent()

            val vm = SchedulesTimersViewModel(
                timerStore = session.timerStore,
                scheduleStore = session.scheduleStore,
                settings = session.settings,
                chat = session.chat,
                models = session.models,
                sdkInt = 34,
                isOsExactAlarmGranted = { true },
                nowWallMillis = { nowMillis },
                zoneProvider = { utc },
            )
            runCurrent()

            assertEquals(SchedulesTimersTab.TIMERS, vm.selectedTab)
            vm.selectTab(SchedulesTimersTab.SCHEDULES)
            assertEquals(SchedulesTimersTab.SCHEDULES, vm.selectedTab)

            // Validate error states across cadences.
            vm.onSchedulePromptChange("Morning project digest")
            vm.onScheduleHourChange("25")
            assertEquals(ScheduleCadenceError.INVALID_TIME, vm.scheduleCadenceError)
            assertFalse(vm.canSaveSchedule)

            vm.onScheduleHourChange("8")
            vm.onScheduleMinuteChange("30")
            assertNull(vm.scheduleCadenceError)
            assertEquals("2026-06-16 08:30 UTC", vm.scheduleNextFirePreview)

            vm.onSelectScheduleCadenceChoice(ScheduleCadenceChoice.WEEKLY)
            vm.onToggleScheduleDay(1) // uncheck default Monday -> empty set
            assertEquals(ScheduleCadenceError.NO_DAYS_SELECTED, vm.scheduleCadenceError)
            vm.onToggleScheduleDay(3) // Wednesday
            assertNull(vm.scheduleCadenceError)

            vm.onSelectScheduleCadenceChoice(ScheduleCadenceChoice.CRON)
            vm.onScheduleCronChange("*/5 * * * *")
            assertEquals(ScheduleCadenceError.CRON_UNDER_15_MINUTES, vm.scheduleCadenceError)
            vm.onScheduleCronChange("0 0 31 2 *")
            assertEquals(ScheduleCadenceError.CRON_NEVER_MATCHES, vm.scheduleCadenceError)
            vm.onScheduleCronChange("0,30 9 * * 1-5")
            assertNull(vm.scheduleCadenceError)

            // Create schedule targeting existingChatId with locked Wikipedia opt-in ON.
            vm.onScheduleLabelChange("WeekdayBrief")
            vm.onSelectScheduleTargetChat(existingChatId)
            vm.onSelectScheduleContextMode(LockedContextMode.RECENT_CONTEXT)
            vm.onScheduleAllowLockedWikipediaChange(true)
            assertTrue(vm.canSaveSchedule)
            assertTrue(vm.saveSchedule())
            runCurrent()

            assertEquals("", vm.schedulePromptText)
            assertEquals("", vm.scheduleLabelText)
            assertFalse(vm.scheduleAllowLockedWikipedia)
            assertEquals(1, vm.state.value.savedSchedules.size)
            val saved = vm.state.value.savedSchedules.single()
            assertEquals("WeekdayBrief", saved.label)
            assertTrue(saved.enabled)
            assertTrue(saved.allowLockedWikipedia)
            assertTrue(scheduledAlarms.containsKey(saved.id))

            // Edit the saved schedule to Every 6 hours on Boris-2 (non-tool model automatically clears allowLockedWikipedia!).
            vm.startEditingSchedule(saved.id)
            assertEquals(saved.id, vm.editingScheduleId)
            assertEquals("WeekdayBrief", vm.scheduleLabelText)
            vm.onSelectScheduleCadenceChoice(ScheduleCadenceChoice.EVERY_N_HOURS)
            vm.onScheduleIntervalHoursChange("6")
            vm.onScheduleAnchorMinuteChange("15")
            vm.onSelectScheduleModel(ModelCatalog.BORIS_2_INSTRUCT.id)
            assertFalse("switching to non-tool model clears locked Wikipedia opt-in", vm.scheduleAllowLockedWikipedia)
            vm.onSchedulePromptChange("Updated 6-hour check")
            assertTrue(vm.saveSchedule())
            runCurrent()

            assertNull(vm.editingScheduleId)
            val edited = vm.state.value.savedSchedules.single()
            assertEquals(ScheduleCadence.EveryNHours(6, 15), edited.cadence)
            assertEquals("Updated 6-hour check", edited.prompt)
            assertFalse(edited.allowLockedWikipedia)

            // Pause and re-enable schedule.
            assertTrue(vm.setScheduleEnabled(edited.id, false))
            runCurrent()
            assertFalse(vm.state.value.savedSchedules.single().enabled)
            assertFalse(scheduledAlarms.containsKey(edited.id))

            assertTrue(vm.setScheduleEnabled(edited.id, true))
            runCurrent()
            assertTrue(vm.state.value.savedSchedules.single().enabled)
            assertTrue(scheduledAlarms.containsKey(edited.id))

            // Per-model Recurring schedules tool toggle updates SettingsStore and ignores non-tool models.
            assertFalse(vm.state.value.storedSettings.tools(ModelCatalog.QWEN35_0_8B.id).schedules)
            vm.setModelSchedulesEnabled(ModelCatalog.QWEN35_0_8B.id, true)
            vm.setModelSchedulesEnabled(ModelCatalog.BORIS_2_INSTRUCT.id, true)
            runCurrent()
            assertTrue(vm.state.value.storedSettings.tools(ModelCatalog.QWEN35_0_8B.id).schedules)
            assertFalse(vm.state.value.storedSettings.tools(ModelCatalog.BORIS_2_INSTRUCT.id).schedules)

            // Request delete -> dismiss -> request delete -> confirm delete removes schedule and cancels alarm.
            vm.requestDeleteSchedule(edited.id)
            runCurrent()
            assertEquals(edited.id, vm.state.value.deleteScheduleRequest?.id)
            vm.dismissDeleteSchedule()
            runCurrent()
            assertNull(vm.state.value.deleteScheduleRequest)
            assertEquals(1, vm.state.value.savedSchedules.size)

            vm.requestDeleteSchedule(edited.id)
            runCurrent()
            vm.confirmDeleteSchedule()
            runCurrent()
            assertTrue(vm.state.value.savedSchedules.isEmpty())
            assertFalse(scheduledAlarms.containsKey(edited.id))
        } finally {
            session.close(SessionClose.IMMEDIATE)
        }
    }
}
