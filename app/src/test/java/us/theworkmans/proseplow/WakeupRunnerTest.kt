package us.theworkmans.proseplow

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import us.theworkmans.proseplow.background.AnswerWork
import us.theworkmans.proseplow.background.KeepAliveProbe
import us.theworkmans.proseplow.background.ReadyNotice
import us.theworkmans.proseplow.core.chat.Clock as MessageClock
import us.theworkmans.proseplow.core.chat.MessageStatus
import us.theworkmans.proseplow.core.chat.Role
import us.theworkmans.proseplow.core.chat.SequentialIds
import us.theworkmans.proseplow.core.engine.FakeInferenceEngine
import us.theworkmans.proseplow.core.engine.FakeInferenceEngine.Step
import us.theworkmans.proseplow.core.engine.GenerationEvent
import us.theworkmans.proseplow.core.model.ModelCatalog
import us.theworkmans.proseplow.core.tools.ScheduleCadence
import us.theworkmans.proseplow.core.wikipedia.TrustedCertificate
import us.theworkmans.proseplow.core.wikipedia.WikipediaEndpoint
import us.theworkmans.proseplow.core.wikipedia.WikipediaTransport
import us.theworkmans.proseplow.data.ArmedJobStagingStore
import us.theworkmans.proseplow.data.ArmedScheduleStore
import us.theworkmans.proseplow.data.ExpiredFiles
import us.theworkmans.proseplow.data.LockedContextMode
import us.theworkmans.proseplow.data.ModelMemoryFiles
import us.theworkmans.proseplow.data.PendingInboxStore
import us.theworkmans.proseplow.data.ScheduleStore
import us.theworkmans.proseplow.data.TimerAlarmRegistrar
import us.theworkmans.proseplow.data.TimerStore
import us.theworkmans.proseplow.security.AppFiles
import us.theworkmans.proseplow.security.AppLock
import us.theworkmans.proseplow.security.BiometricStatus
import us.theworkmans.proseplow.security.FakeClock
import us.theworkmans.proseplow.security.FakeScreenOffWatch
import us.theworkmans.proseplow.security.InboxCrypto
import us.theworkmans.proseplow.security.LockConfigStore
import us.theworkmans.proseplow.security.LockManager
import us.theworkmans.proseplow.security.LockState
import us.theworkmans.proseplow.security.ScreenshotAllowance
import us.theworkmans.proseplow.security.SoftwareKeyVault
import us.theworkmans.proseplow.security.TrustedClock
import java.io.IOException
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.atomic.AtomicReference

@OptIn(ExperimentalCoroutinesApi::class)
class WakeupRunnerTest {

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

    private class RecordingAlarmRegistrar(var exactAllowed: Boolean = true) : TimerAlarmRegistrar {
        val scheduled = LinkedHashMap<String, Long>()
        val cancelled = ArrayList<String>()

        override fun canScheduleExactAlarms(): Boolean = exactAllowed

        override fun schedule(jobId: String, fireAtWallMillis: Long) {
            scheduled[jobId] = fireAtWallMillis
        }

        override fun cancel(jobId: String) {
            scheduled.remove(jobId)
            cancelled += jobId
        }
    }

    private class Harness(
        rootDir: java.io.File,
        val dispatcher: kotlinx.coroutines.CoroutineDispatcher,
        val runTimeoutMillis: Long = WakeupRunner.MAX_WAKEUP_RUN_MILLIS,
    ) {
        val files = AppFiles(java.io.File(rootDir, "files").apply { mkdirs() }, java.io.File(rootDir, "cache").apply { mkdirs() })
        val layout = DataLayout(files)
        val vault = SoftwareKeyVault()
        val clock = FakeClock()
        val trustedClock = TrustedClock(clock)
        val ids = SequentialIds()
        val engine = FakeInferenceEngine()
        val models = listOf(ModelCatalog.QWEN35_0_8B, ModelCatalog.BORIS_2_INSTRUCT)
        val scheduleStore = ArmedScheduleStore(layout.armedJobs)
        val stagingStore = ArmedJobStagingStore(layout.armedJobs, vault, scheduleStore)
        val pendingInboxStore = PendingInboxStore(layout.pendingInbox, DataLayout::pendingInboxPurpose)
        val alarmRegistrar = RecordingAlarmRegistrar()
        val memoryFiles = ModelMemoryFiles(layout.modelMemory, layout.sessions, layout.pinnedSessions)
        val liveSession = AtomicReference<AppSession?>(null)
        var processEndedCount = 0
        var readyNotifications = 0
        var keepAliveServiceRunning = false
        var activeZone: ZoneId = ZoneId.of("America/Chicago")
        var lockedWikiHandler: suspend (WikipediaEndpoint, List<TrustedCertificate>, Map<String, String>) -> String =
            { _, _, _ -> throw IOException("Locked Wikipedia unexpected") }

        val answerWork = AnswerWork(
            keepAlive = {
                keepAliveServiceRunning = true
                true
            },
            readyNotice = object : ReadyNotice {
                override fun show() {
                    readyNotifications++
                }
                override fun clear() = Unit
            },
            probe = object : KeepAliveProbe {
                override fun backgroundRestricted(): Boolean = false
                override fun serviceInForeground(): Boolean = keepAliveServiceRunning
            },
        )

        val lockConfigStore = LockConfigStore(files.lockConfig)
        val wakeupRunnerRef = AtomicReference<WakeupRunner?>(null)

        val appLock: AppLock<AppSession> = AppLock(
            manager = LockManager(
                store = lockConfigStore,
                vault = vault,
                clock = clock,
                iterations = 1_000,
                minIterations = 1_000,
                encryptedDataExists = files::encryptedDataExists,
                trustedClock = trustedClock,
            ),
            files = files,
            clock = clock,
            openSession = { cipher, copies ->
                AppSession(
                    cipher = cipher,
                    layout = layout,
                    engine = engine,
                    models = models,
                    mainDispatcher = dispatcher,
                    ioDispatcher = dispatcher,
                    clock = MessageClock { trustedClock.nowMillis() },
                    ids = ids,
                    answerEvents = answerWork,
                    lockedMessageLifetimeHours = copies.messageLifetimeHours,
                    lockedKeepModelMemory = copies.keepModelMemory,
                    memoryFiles = memoryFiles,
                    lockedPinnedLifetimeHours = copies.pinnedLifetimeHours,
                    onClosing = { liveSession.set(null) },
                    keyVault = vault,
                    armedScheduleStore = scheduleStore,
                    armedJobStagingStore = stagingStore,
                    alarmRegistrar = alarmRegistrar,
                    monotonicMillis = clock::elapsedMillis,
                    isExternalEngineActive = { wakeupRunnerRef.get()?.isLockedRunActive?.value == true },
                    awaitExternalEngineIdle = { wakeupRunnerRef.get()?.awaitLockedRunIdle() },
                    wallClockMillis = clock::wallMillis,
                    zoneProvider = { activeZone },
                ).also {
                    liveSession.set(it)
                    if (it.hasPendingInboxItems()) {
                        it.ingestPendingInboxAsync()
                    }
                }
            },
            biometricStatus = { BiometricStatus.NONE_ENROLLED },
            screenshots = ScreenshotAllowance(clock, FakeScreenOffWatch(), dispatcher),
            mainDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            processEnder = { processEndedCount++ },
            canFinishOutOfSight = answerWork::canFinishOutOfSight,
            expiredData = ExpiredFiles(
                layout.sessions,
                layout.kept,
                layout.sessionIndex,
                memoryFiles,
                layout.pinnedSessions,
                layout.pendingInbox,
                layout.armedJobs,
            ),
            onBeforeReset = {
                wakeupRunnerRef.get()?.pauseAndAwaitIdle()
                for (entry in scheduleStore.read().entries) {
                    alarmRegistrar.cancel(entry.jobId)
                }
            },
            onAfterReset = {
                wakeupRunnerRef.get()?.resumeAfterReset()
            },
        )

        val wakeupRunner = WakeupRunner(
            lockConfigStore = lockConfigStore,
            scheduleStore = scheduleStore,
            stagingStore = stagingStore,
            pendingInboxStore = pendingInboxStore,
            alarmRegistrar = alarmRegistrar,
            engine = engine,
            availableModels = { models },
            clock = clock,
            trustedNowMillis = trustedClock::nowMillis,
            ids = ids,
            liveSession = liveSession::get,
            awaitForegroundIdle = {
                while (true) {
                    if (appLock.sessionEnding.value) {
                        appLock.sessionEnding.first { !it }
                        continue
                    }
                    val current = liveSession.get()
                    if (current != null && current.hasUnfinishedWork()) {
                        current.awaitWorkFinished()
                        continue
                    }
                    break
                }
            },
            acquireProcessHold = appLock::acquireBackgroundHold,
            onKeepAliveActive = answerWork::onWakeupRunning,
            onNotifyReady = answerWork::notifyBackgroundReplyReady,
            awaitKeepAliveHandoff = answerWork::awaitKeepAliveHandoff,
            mainDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            runTimeoutMillis = runTimeoutMillis,
            zoneProvider = { activeZone },
            lockedWikipediaTransport = { endpoint, certs ->
                WikipediaTransport { params -> lockedWikiHandler(endpoint, certs, params) }
            },
        ).also { wakeupRunnerRef.set(it) }
    }

    @Test
    fun lockedWakeupDestroysOneShotKeyImmediatelyRestrictsToolsSeals16KiBInboxForgetsEngineAndEndsProcess() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val h = Harness(temp.root, testDispatcher)
        val activity = Any()
        h.appLock.onActivityCreated(activity)
        h.appLock.onForeground(activity)
        h.answerWork.onInFront(true)
        runCurrent()

        // Set up passphrase -> opens first AppSession and records inboxPublicKey in lock.json.
        h.appLock.setUp("correct horse battery".toCharArray(), "correct horse battery".toCharArray())
        runCurrent()
        val session1 = (h.appLock.state.value as LockState.Unlocked).session
        assertNotNull("inboxPublicKey must be stored in lock.json", h.lockConfigStore.read()?.inboxPublicKey)

        // Enable ALL tools on Qwen (including network & Markdown vault) to prove locked runs disable network & vault!
        session1.settings.update(urgent = true) {
            it.withMarkdownFilesTool(ModelCatalog.QWEN35_0_8B.id, true)
                .withWikipediaTool(ModelCatalog.QWEN35_0_8B.id, true)
                .withBraveSearchTool(ModelCatalog.QWEN35_0_8B.id, true)
                .withWebFetchTool(ModelCatalog.QWEN35_0_8B.id, true)
                .withCalculatorTool(ModelCatalog.QWEN35_0_8B.id, true)
                .withTimersTool(ModelCatalog.QWEN35_0_8B.id, true)
        }

        // Send one prior turn in the existing chat so RECENT_CONTEXT and STANDALONE differ.
        val chatId = session1.chat.state.value.open.id
        h.engine.enqueueReply(listOf("Earlier context reply."))
        session1.chat.send(chatId, "Earlier context question.")
        runCurrent()

        // Arm Timer A (RECENT_CONTEXT: "Include recent chat context") and Timer B (STANDALONE: "Standalone prompt only") on that same chat.
        val createdA = session1.timerStore.createFromUi(
            label = "ContextTimer",
            durationSeconds = 60L,
            prompt = "Compute 6*7 with context",
            modelId = ModelCatalog.QWEN35_0_8B.id,
            targetChatId = chatId,
            contextMode = LockedContextMode.RECENT_CONTEXT,
        ) as TimerStore.CreateResult.Created
        val createdB = session1.timerStore.createFromUi(
            label = "StandaloneTimer",
            durationSeconds = 120L,
            prompt = "Standalone wakeup prompt",
            modelId = ModelCatalog.QWEN35_0_8B.id,
            targetChatId = chatId,
            contextMode = LockedContextMode.STANDALONE,
        ) as TimerStore.CreateResult.Created

        assertTrue(h.vault.hasJobKey(createdA.record.id))
        assertTrue(h.vault.hasJobKey(createdB.record.id))
        assertArrayEquals(
            "proseplow:job:${createdA.record.id}:v1".toByteArray(Charsets.UTF_8),
            ArmedJobStagingStore.aadFor(createdA.record.id),
        )
        assertTrue(h.stagingStore.jobFile(createdA.record.id).isFile)
        val scheduleJsonOnDisk = java.io.File(h.layout.armedJobs, ArmedScheduleStore.FILE_NAME).readText()
        assertFalse("schedule.json must never contain prompts", scheduleJsonOnDisk.contains("Compute 6*7"))
        assertFalse("schedule.json must never contain labels", scheduleJsonOnDisk.contains("ContextTimer"))
        assertFalse("schedule.json must never contain chat ids", scheduleJsonOnDisk.contains(chatId))

        // Lock the app and take the activity off screen -> initial processEnd fires once locked.
        h.appLock.lock()
        h.answerWork.onInFront(false)
        h.appLock.onBackground(activity)
        h.appLock.onActivityDestroyed(finished = true, who = activity)
        runCurrent()
        assertNull(h.liveSession.get())
        val endsBeforeWakeup = h.processEndedCount
        assertTrue(endsBeforeWakeup >= 1)

        // Verify boot re-registration works while locked without the DataKey.
        h.alarmRegistrar.scheduled.clear()
        var bootDone = false
        h.wakeupRunner.rescheduleOnBoot { bootDone = true }
        runCurrent()
        assertTrue(bootDone)
        assertTrue(h.alarmRegistrar.scheduled.containsKey(createdA.record.id))
        assertTrue(h.alarmRegistrar.scheduled.containsKey(createdB.record.id))
        val endsAfterBoot = h.processEndedCount
        assertTrue("process ends again after boot re-registration finishes", endsAfterBoot > endsBeforeWakeup)

        // Fire Timer A while locked, holding engine generation mid-flight to verify ProcessEnd WAITS!
        val reqStartA = h.engine.requests.size
        h.engine.enqueueReply(
            listOf("<tool_call>\n<function=calculate>\n<parameter=expression>\n6 * 7\n</parameter>\n</function>\n</tool_call>"),
        )
        h.engine.enqueueReply(
            pieces = listOf(" Halfway", " answer: 42."),
            millisBetween = 1_000L,
        )

        val endsBeforeTimerA = h.processEndedCount
        val forgetsBefore = h.engine.forgetCount
        h.wakeupRunner.enqueueAlarm(createdA.record.id)
        runCurrent()

        // While Timer A is actively generating (paused on the 1,000 ms virtual wait of round 2):
        // 1. Its one-shot Keystore key and staged file are ALREADY destroyed!
        assertFalse("one-shot Keystore key must be deleted immediately on fire", h.vault.hasJobKey(createdA.record.id))
        assertFalse("one-shot staged file must be deleted immediately on fire", h.stagingStore.jobFile(createdA.record.id).exists())
        // 2. ProcessEnd is HELD (has not fired while wakeup is running)!
        assertEquals("ProcessEnd must wait while locked wakeup runs", endsBeforeTimerA, h.processEndedCount)

        // Advance virtual time so generation finishes -> seals 16 KiB pending-inbox file, forgets engine, posts ready notice, and triggers END-01!
        advanceTimeBy(2_500L)
        runCurrent()

        assertTrue("engine.forget() must wipe native buffers after locked wakeup", h.engine.forgetCount > forgetsBefore)
        assertEquals("ready notice posted once", 1, h.readyNotifications)
        assertEquals("END-01 process kill fires immediately after locked wakeup finishes", endsBeforeTimerA + 1, h.processEndedCount)

        // Check locked tool isolation & RECENT_CONTEXT staged context on the request sent to engine:
        val firstLockedReq = h.engine.requests[reqStartA]
        assertEquals("RECENT_CONTEXT includes prior turn + wakeup prompt", 3, firstLockedReq.messages.size)
        val preamble = firstLockedReq.extraSystemText.orEmpty()
        assertTrue(preamble.contains("calculate"))
        assertTrue(preamble.contains("timer_set"))
        assertFalse("Markdown vault tools must be disabled while locked", preamble.contains("read_file"))
        assertFalse("Wikipedia tools must be disabled while locked", preamble.contains("wiki_search"))
        assertFalse("Brave Search must be disabled while locked", preamble.contains("brave_search"))
        assertFalse("Web fetch must be disabled while locked", preamble.contains("web_fetch"))

        // Now fire Timer B (STANDALONE) while locked.
        val reqStartB = h.engine.requests.size
        h.engine.enqueueReply(listOf("Standalone locked reply."))
        h.wakeupRunner.enqueueAlarm(createdB.record.id)
        runCurrent()
        assertEquals("STANDALONE stages zero prior chat messages while locked", 1, h.engine.requests[reqStartB].messages.size)

        // Every file in files/pending-inbox/ is an exact multiple of 16,384 bytes.
        val dropFiles = h.layout.pendingInbox.listFiles().orEmpty().filter { it.name.endsWith(".enc") }
        assertEquals(2, dropFiles.size)
        for (drop in dropFiles) {
            assertEquals(0L, drop.length() % InboxCrypto.BUCKET_BYTES.toLong())
        }

        // Unlock the app -> both pending-inbox items are ingested into the target chat and deleted!
        val activity2 = Any()
        h.appLock.onActivityCreated(activity2)
        h.appLock.onForeground(activity2)
        h.appLock.unlockWithPassphrase("correct horse battery".toCharArray())
        runCurrent()

        val session2 = (h.appLock.state.value as LockState.Unlocked).session
        assertFalse("pending-inbox must be empty after unlock ingestion", h.pendingInboxStore.hasPendingItems())
        assertTrue("both fired one-shot timers reconciled out of timers.enc", session2.timerStore.timers.value.isEmpty())
        assertFalse("timers.enc must be removed when no timers survive", h.layout.timers.exists())
        val reopenedChat = session2.chat.sessionSnapshot(chatId)!!
        val texts = reopenedChat.messages.map { it.text }
        assertTrue(texts.contains("Compute 6*7 with context"))
        assertTrue(texts.any { it.contains("42") })
        assertTrue(texts.contains("Standalone wakeup prompt"))
        assertTrue(texts.contains("Standalone locked reply."))
    }

    @Test
    fun wakeupQueuesFifoBehindActiveForegroundGenerationWithoutInterruptingUserReply() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val h = Harness(temp.root, testDispatcher)
        val activity = Any()
        h.appLock.onActivityCreated(activity)
        h.appLock.onForeground(activity)
        h.answerWork.onInFront(true)
        runCurrent()

        h.appLock.setUp("correct horse battery".toCharArray(), "correct horse battery".toCharArray())
        runCurrent()
        val session = (h.appLock.state.value as LockState.Unlocked).session
        val userChatId = session.chat.state.value.open.id

        val timer = (session.timerStore.createFromUi(
            label = "BackgroundTask",
            durationSeconds = 30L,
            prompt = "Timer prompt for new chat",
            modelId = ModelCatalog.QWEN35_0_8B.id,
            targetChatId = null,
            contextMode = LockedContextMode.STANDALONE,
        ) as TimerStore.CreateResult.Created).record

        // Start a foreground user generation and pause it mid-stream.
        val reqStart = h.engine.requests.size
        h.engine.enqueueReply(
            pieces = listOf("Foreground part 1", " and part 2."),
            millisBetween = 1_000L,
        )
        h.engine.enqueueReply(listOf("Wakeup answer after foreground finished."))

        assertTrue(session.chat.send(userChatId, "Important user question"))
        runCurrent()
        advanceTimeBy(1_000L)
        runCurrent()
        assertTrue(session.hasUnfinishedWork())

        // Alarm fires while foreground generation is mid-stream!
        h.wakeupRunner.enqueueAlarm(timer.id)
        runCurrent()

        // Foreground reply is still streaming and has NOT been cancelled or stopped!
        val midUserSession = session.chat.sessionSnapshot(userChatId)!!
        assertEquals(MessageStatus.STREAMING, midUserSession.messages.last().status)
        assertEquals(1, h.engine.requests.size - reqStart)

        // Finish foreground generation -> queued wakeup now runs automatically right after!
        advanceTimeBy(1_500L)
        runCurrent()

        val finishedUserSession = session.chat.sessionSnapshot(userChatId)!!
        assertEquals(MessageStatus.COMPLETE, finishedUserSession.messages.last().status)
        assertEquals("Foreground part 1 and part 2.", finishedUserSession.messages.last().text)

        assertEquals("both foreground and queued wakeup ran in FIFO order", 2, h.engine.requests.size - reqStart)
        assertEquals(2, session.chat.state.value.chats.size)
        val newChatSummary = session.chat.state.value.chats.first { it.id != userChatId }
        val wakeupSession = session.chat.sessionSnapshot(newChatSummary.id)!!
        assertEquals("Wakeup answer after foreground finished.", wakeupSession.messages.last().text)
    }

    @Test
    fun lockedWakeupEnforcesHardWallClockTimeoutCapAndStillWipesEngineAndEndsProcess() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val shortCapMillis = 5_000L
        val h = Harness(temp.root, testDispatcher, runTimeoutMillis = shortCapMillis)
        val activity = Any()
        h.appLock.onActivityCreated(activity)
        h.appLock.onForeground(activity)
        runCurrent()

        h.appLock.setUp("correct horse battery".toCharArray(), "correct horse battery".toCharArray())
        runCurrent()
        val session = (h.appLock.state.value as LockState.Unlocked).session
        val timer = (session.timerStore.createFromUi(
            label = "Runaway",
            durationSeconds = 30L,
            prompt = "Infinite generation",
            modelId = ModelCatalog.QWEN35_0_8B.id,
            targetChatId = null,
            contextMode = LockedContextMode.STANDALONE,
        ) as TimerStore.CreateResult.Created).record

        h.appLock.lock()
        h.appLock.onBackground(activity)
        h.appLock.onActivityDestroyed(finished = true, who = activity)
        runCurrent()

        h.engine.enqueue(
            listOf(
                Step.Emit(GenerationEvent.TextDelta("Partial before timeout")),
                Step.Hang,
            ),
        )

        val endsBefore = h.processEndedCount
        val forgetsBefore = h.engine.forgetCount
        h.wakeupRunner.enqueueAlarm(timer.id)
        runCurrent()
        assertEquals(endsBefore, h.processEndedCount)

        // Advance virtual clock past the wall-clock cap -> cancels generation, seals partial reply, wipes engine, ends process!
        advanceTimeBy(shortCapMillis + 100L)
        runCurrent()

        assertTrue(h.engine.forgetCount > forgetsBefore)
        assertTrue(h.pendingInboxStore.hasPendingItems())
        assertEquals(endsBefore + 1, h.processEndedCount)
    }

    @Test
    fun unlockingMidLockedWakeupWithDifferentModelDoesNotClobberWakeupAndIngestsLive() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val h = Harness(temp.root, testDispatcher)
        val activity1 = Any()
        h.appLock.onActivityCreated(activity1)
        h.appLock.onForeground(activity1)
        h.answerWork.onInFront(true)
        runCurrent()

        h.appLock.setUp("correct horse battery".toCharArray(), "correct horse battery".toCharArray())
        runCurrent()
        val session1 = (h.appLock.state.value as LockState.Unlocked).session

        // Active chat uses BORIS_2_INSTRUCT (M2), while the wakeup timer uses QWEN35_0_8B (M1).
        val borisChatId = session1.chat.state.value.open.id
        session1.chat.selectModel(borisChatId, ModelCatalog.BORIS_2_INSTRUCT.id)
        h.engine.enqueueReply(listOf("Initial Boris reply."))
        assertTrue(session1.chat.send(borisChatId, "Initial Boris prompt"))
        runCurrent()

        val timer = (session1.timerStore.createFromUi(
            label = "QwenWakeup",
            durationSeconds = 30L,
            prompt = "Qwen wakeup prompt",
            modelId = ModelCatalog.QWEN35_0_8B.id,
            targetChatId = null,
            contextMode = LockedContextMode.STANDALONE,
        ) as TimerStore.CreateResult.Created).record

        h.appLock.lock()
        h.answerWork.onInFront(false)
        h.appLock.onBackground(activity1)
        h.appLock.onActivityDestroyed(finished = true, who = activity1)
        runCurrent()

        val cancelledBefore = h.engine.cancelledGenerations
        h.engine.enqueueReply(
            pieces = listOf("Qwen locked part 1", " and part 2."),
            millisBetween = 1_000L,
        )
        h.engine.enqueueReply(listOf("Boris foreground follow-up."))

        var handoffFinished = false
        h.wakeupRunner.enqueueAlarm(timer.id) { handoffFinished = true }
        runCurrent()
        assertFalse("goAsync handoff waits until keep-alive confirms startup or refusal", handoffFinished)
        h.answerWork.onKeepAlive(true)
        runCurrent()
        assertTrue("goAsync handoff completes once keep-alive confirms foreground", handoffFinished)

        // Advance partway into the locked Qwen wakeup so it actively holds the shared engine.
        advanceTimeBy(500L)
        runCurrent()
        assertTrue(h.wakeupRunner.isLockedRunActive.value)

        // User unlocks MID-WAKEUP into the BORIS_2_INSTRUCT chat!
        val activity2 = Any()
        h.appLock.onActivityCreated(activity2)
        h.appLock.onForeground(activity2)
        h.answerWork.onInFront(true)
        h.appLock.unlockWithPassphrase("correct horse battery".toCharArray())
        runCurrent()

        assertEquals("unlocking into Boris chat must not cancel active locked Qwen wakeup", cancelledBefore, h.engine.cancelledGenerations)

        // Let the locked Qwen wakeup complete, forget, seal, and live-ingest into session2.
        advanceTimeBy(2_000L)
        runCurrent()

        assertFalse(h.wakeupRunner.isLockedRunActive.value)
        assertFalse("pending-inbox item must be ingested into live unlocked session", h.pendingInboxStore.hasPendingItems())

        val session2 = (h.appLock.state.value as LockState.Unlocked).session
        assertEquals(2, session2.chat.state.value.chats.size)
        val wakeupChatSummary = session2.chat.state.value.chats.first { it.id != borisChatId }
        val wakeupChat = session2.chat.sessionSnapshot(wakeupChatSummary.id)!!
        assertEquals(listOf("Qwen wakeup prompt", "Qwen locked part 1 and part 2."), wakeupChat.messages.map { it.text })
        assertEquals(MessageStatus.COMPLETE, wakeupChat.messages.last().status)

        // Subsequent foreground turn on Boris runs cleanly without interference from wakeup teardown.
        assertTrue(session2.chat.send(borisChatId, "Follow-up for Boris"))
        runCurrent()
        val borisChat = session2.chat.sessionSnapshot(borisChatId)!!
        assertEquals("Boris foreground follow-up.", borisChat.messages.last().text)
        assertEquals(MessageStatus.COMPLETE, borisChat.messages.last().status)
        assertEquals(cancelledBefore, h.engine.cancelledGenerations)
    }

    @Test
    fun lockingMidUnlockedWakeupRollsBackPartialTurnAndCompletesOfflineIntoPendingInbox() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val h = Harness(temp.root, testDispatcher)
        val activity1 = Any()
        h.appLock.onActivityCreated(activity1)
        h.appLock.onForeground(activity1)
        h.answerWork.onInFront(true)
        runCurrent()

        h.appLock.setUp("correct horse battery".toCharArray(), "correct horse battery".toCharArray())
        runCurrent()
        val session1 = (h.appLock.state.value as LockState.Unlocked).session
        val chatId = session1.chat.state.value.open.id

        h.engine.enqueueReply(listOf("First answer."))
        assertTrue(session1.chat.send(chatId, "First question"))
        runCurrent()

        val timer = (session1.timerStore.createFromUi(
            label = "MidLockTimer",
            durationSeconds = 60L,
            prompt = "Wakeup prompt",
            modelId = ModelCatalog.QWEN35_0_8B.id,
            targetChatId = chatId,
            contextMode = LockedContextMode.RECENT_CONTEXT,
        ) as TimerStore.CreateResult.Created).record

        // User sends a second turn AFTER arming the timer.
        h.engine.enqueueReply(listOf("Second answer."))
        assertTrue(session1.chat.send(chatId, "Second question"))
        runCurrent()

        // Timer fires while unlocked; pause partway through its unlocked generation.
        h.engine.enqueueReply(
            pieces = listOf("Halfway unlocked ", "never finished unlocked"),
            millisBetween = 2_000L,
        )
        h.engine.enqueueReply(listOf("Completed offline in pending-inbox."))

        h.wakeupRunner.enqueueAlarm(timer.id)
        runCurrent()
        advanceTimeBy(500L)
        runCurrent()
        assertTrue("wakeup started running against live unlocked session", session1.hasUnfinishedWork())

        // User taps Lock now MID-WAKEUP -> rolls back partial unlocked wakeup and falls back to locked pending-inbox!
        val reqBeforeLockedFallback = h.engine.requests.size
        h.appLock.lock()
        h.answerWork.onInFront(false)
        h.appLock.onBackground(activity1)
        h.appLock.onActivityDestroyed(finished = true, who = activity1)
        runCurrent()
        advanceTimeBy(500L)
        runCurrent()

        assertTrue("fallback locked wakeup sealed result to pending-inbox", h.pendingInboxStore.hasPendingItems())
        assertEquals("locked fallback included both prior unlocked turns + wakeup prompt", 5, h.engine.requests[reqBeforeLockedFallback].messages.size)

        // Unlock and verify clean single wakeup turn with no duplicate half-written message.
        val activity2 = Any()
        h.appLock.onActivityCreated(activity2)
        h.appLock.onForeground(activity2)
        h.appLock.unlockWithPassphrase("correct horse battery".toCharArray())
        runCurrent()

        val session2 = (h.appLock.state.value as LockState.Unlocked).session
        val restored = session2.chat.sessionSnapshot(chatId)!!
        assertEquals(
            listOf(
                "First question",
                "First answer.",
                "Second question",
                "Second answer.",
                "Wakeup prompt",
                "Completed offline in pending-inbox.",
            ),
            restored.messages.map { it.text },
        )
    }

    @Test
    fun recentContextModeRefreshesNewTurnsOnLockPurgesDeletedChatImmediatelyAndRemovesEmptyTimersFile() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val h = Harness(temp.root, testDispatcher)
        val activity1 = Any()
        h.appLock.onActivityCreated(activity1)
        h.appLock.onForeground(activity1)
        runCurrent()

        h.appLock.setUp("correct horse battery".toCharArray(), "correct horse battery".toCharArray())
        runCurrent()
        val session1 = (h.appLock.state.value as LockState.Unlocked).session

        val chatX = session1.chat.state.value.open.id
        h.engine.enqueueReply(listOf("Secret X reply 1."))
        assertTrue(session1.chat.send(chatX, "Secret X turn 1"))
        runCurrent()

        session1.chat.newChat()
        val chatY = session1.chat.state.value.open.id
        h.engine.enqueueReply(listOf("Y reply 1."))
        assertTrue(session1.chat.send(chatY, "Y turn 1"))
        runCurrent()

        val timerX = (session1.timerStore.createFromUi(
            label = "TimerX",
            durationSeconds = 60L,
            prompt = "Check X",
            modelId = ModelCatalog.QWEN35_0_8B.id,
            targetChatId = chatX,
            contextMode = LockedContextMode.RECENT_CONTEXT,
        ) as TimerStore.CreateResult.Created).record
        val timerY = (session1.timerStore.createFromUi(
            label = "TimerY",
            durationSeconds = 120L,
            prompt = "Check Y",
            modelId = ModelCatalog.QWEN35_0_8B.id,
            targetChatId = chatY,
            contextMode = LockedContextMode.RECENT_CONTEXT,
        ) as TimerStore.CreateResult.Created).record
        runCurrent()

        assertTrue("timers.enc exists while timers are armed", h.layout.timers.isFile)
        assertEquals(2, h.stagingStore.peekArmedBundle(timerX.id)!!.stagedHistory.size)
        assertEquals(2, h.stagingStore.peekArmedBundle(timerY.id)!!.stagedHistory.size)

        // Add a second turn to Chat Y AFTER arming Timer Y.
        h.engine.enqueueReply(listOf("Y reply 2."))
        assertTrue(session1.chat.send(chatY, "Y turn 2"))
        runCurrent()

        // Delete Chat X -> stagedHistory in armed-jobs/<timerX>.enc MUST be purged immediately!
        session1.chat.deleteChat(chatX)
        val purgedBundleX = h.stagingStore.peekArmedBundle(timerX.id)!!
        assertTrue("deleted target chat detaches timer to createsNewChat", purgedBundleX.createsNewChat)
        assertTrue("deleted target chat immediately wipes stagedHistory from armed-jobs", purgedBundleX.stagedHistory.isEmpty())

        // Lock the app -> Chat X stays purged (never resurrected from disk!), while Chat Y refreshes to 4 staged messages!
        h.appLock.lock()
        h.appLock.onBackground(activity1)
        h.appLock.onActivityDestroyed(finished = true, who = activity1)
        runCurrent()

        val afterLockX = h.stagingStore.peekArmedBundle(timerX.id)!!
        assertTrue("locking must never resurrect deleted chat messages into armed-jobs", afterLockX.stagedHistory.isEmpty())
        val afterLockY = h.stagingStore.peekArmedBundle(timerY.id)!!
        assertEquals("locking must refresh RECENT_CONTEXT stagedHistory with newly added turns", 4, afterLockY.stagedHistory.size)

        // Fire Timer Y while locked and confirm all 4 turns of Chat Y + wakeup prompt reach the engine.
        val reqStartY = h.engine.requests.size
        h.engine.enqueueReply(listOf("Locked Y wakeup answer."))
        h.wakeupRunner.enqueueAlarm(timerY.id)
        runCurrent()
        assertEquals(5, h.engine.requests[reqStartY].messages.size)

        // Unlock, cancel Timer X (the last remaining timer), and verify files/timers.enc is removed!
        val activity2 = Any()
        h.appLock.onActivityCreated(activity2)
        h.appLock.onForeground(activity2)
        h.appLock.unlockWithPassphrase("correct horse battery".toCharArray())
        runCurrent()

        val session2 = (h.appLock.state.value as LockState.Unlocked).session
        assertEquals(listOf(timerX.id), session2.timerStore.timers.value.map { it.id })
        assertTrue(session2.timerStore.cancelTimer(timerX.id))
        runCurrent()
        assertFalse("cancelling the last timer removes files/timers.enc", h.layout.timers.exists())
    }

    @Test
    fun recurringScheduleMultiFiresWhileLockedAcrossDaysWithoutDestroyingJobKeyReArmsNextAlarmAndRespectsLockedWikipediaOptIn() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val h = Harness(temp.root, testDispatcher)
        val chicago = ZoneId.of("America/Chicago")
        h.activeZone = chicago
        // Start Monday 2026-06-15 07:00 CDT
        val baseMon7am = ZonedDateTime.of(2026, 6, 15, 7, 0, 0, 0, chicago).toInstant().toEpochMilli()
        h.clock.advance(baseMon7am - h.clock.wallMillis())

        var wikiNetworkCalls = 0
        h.lockedWikiHandler = { endpoint, _, params ->
            wikiNetworkCalls++
            assertEquals("https://en.wikipedia.org", endpoint.baseUrl)
            when (params["action"]) {
                "parse" ->
                    """{"parse":{"title":"Solar power","displaytitle":"Solar power","revid":1,"text":"<div class=\"mw-parser-output\"><p><b>Solar power</b> converts sunlight into electricity.</p></div>"}}"""
                else -> """{"query":{"search":[{"title":"Solar power","snippet":"Sunlight electricity"}]}}"""
            }
        }

        val activity1 = Any()
        h.appLock.onActivityCreated(activity1)
        h.appLock.onForeground(activity1)
        h.answerWork.onInFront(true)
        runCurrent()

        h.appLock.setUp("correct horse battery".toCharArray(), "correct horse battery".toCharArray())
        runCurrent()
        val session1 = (h.appLock.state.value as LockState.Unlocked).session

        // Turn ON ALL model tools globally on Qwen (Markdown, Wikipedia, Brave, WebFetch, Calculator, Timers, Schedules).
        session1.settings.update(urgent = true) {
            it.withMarkdownFilesTool(ModelCatalog.QWEN35_0_8B.id, true)
                .withWikipediaTool(ModelCatalog.QWEN35_0_8B.id, true)
                .withBraveSearchTool(ModelCatalog.QWEN35_0_8B.id, true)
                .withWebFetchTool(ModelCatalog.QWEN35_0_8B.id, true)
                .withCalculatorTool(ModelCatalog.QWEN35_0_8B.id, true)
                .withTimersTool(ModelCatalog.QWEN35_0_8B.id, true)
                .withSchedulesTool(ModelCatalog.QWEN35_0_8B.id, true)
        }

        val existingChatId = session1.chat.state.value.open.id
        h.engine.enqueueReply(listOf("Initial conversation context."))
        assertTrue(session1.chat.send(existingChatId, "Hello assistant"))
        runCurrent()

        // Schedule 1: Daily 08:00 targeting existingChatId with allowLockedWikipedia = FALSE (default).
        val offlineSchedule = (session1.scheduleStore.createFromUi(
            label = "DailyOffline",
            cadence = ScheduleCadence.Daily(8, 0),
            prompt = "Daily offline check-in",
            modelId = ModelCatalog.QWEN35_0_8B.id,
            targetChatId = existingChatId,
            contextMode = LockedContextMode.RECENT_CONTEXT,
            allowLockedWikipedia = false,
        ) as ScheduleStore.SaveResult.Saved).record

        // Schedule 2: Daily 09:00 targeting New chat ("createsNewChat = true") with allowLockedWikipedia = TRUE.
        val wikiSchedule = (session1.scheduleStore.createFromUi(
            label = "DailyWiki",
            cadence = ScheduleCadence.Daily(9, 0),
            prompt = "Read Solar power on Wikipedia",
            modelId = ModelCatalog.QWEN35_0_8B.id,
            targetChatId = null,
            contextMode = LockedContextMode.STANDALONE,
            allowLockedWikipedia = true,
        ) as ScheduleStore.SaveResult.Saved).record

        val mon8am = ZonedDateTime.of(2026, 6, 15, 8, 0, 0, 0, chicago).toInstant().toEpochMilli()
        val tue8am = ZonedDateTime.of(2026, 6, 16, 8, 0, 0, 0, chicago).toInstant().toEpochMilli()
        val wed8am = ZonedDateTime.of(2026, 6, 17, 8, 0, 0, 0, chicago).toInstant().toEpochMilli()
        assertEquals(mon8am, offlineSchedule.nextFireAtWallMillis)
        assertEquals(mon8am, h.alarmRegistrar.scheduled[offlineSchedule.id])

        // Lock app and leave screen -> END-01 fires.
        h.appLock.lock()
        h.answerWork.onInFront(false)
        h.appLock.onBackground(activity1)
        h.appLock.onActivityDestroyed(finished = true, who = activity1)
        runCurrent()
        assertNull(h.liveSession.get())

        // --- Day 1 (Monday 08:00): Fire offlineSchedule while locked ---
        h.clock.advance(mon8am - h.clock.wallMillis())
        val reqDay1 = h.engine.requests.size
        h.engine.enqueueReply(listOf("Monday offline summary."))
        val endsBeforeDay1 = h.processEndedCount
        h.wakeupRunner.enqueueAlarm(offlineSchedule.id)
        runCurrent()

        // CRITICAL: Per-schedule Keystore key and staged file MUST remain intact, and Tuesday 08:00 alarm MUST be armed!
        assertTrue("recurring Keystore key must NOT be deleted on locked firing", h.vault.hasJobKey(offlineSchedule.id))
        assertTrue("recurring staged file must NOT be deleted on locked firing", h.stagingStore.jobFile(offlineSchedule.id).isFile)
        assertEquals("next OS alarm must re-arm for Tuesday 08:00", tue8am, h.alarmRegistrar.scheduled[offlineSchedule.id])
        assertEquals(
            tue8am,
            h.scheduleStore.read().entries.first { it.jobId == offlineSchedule.id }.fireAtWallMillis,
        )
        assertEquals("END-01 must terminate process after locked scheduled run", endsBeforeDay1 + 1, h.processEndedCount)

        // Verify default locked tool isolation on offlineSchedule: Wikipedia, Markdown, Brave, WebFetch and Schedules are all OFF!
        val day1Preamble = h.engine.requests[reqDay1].extraSystemText.orEmpty()
        assertTrue(day1Preamble.contains("calculate"))
        assertFalse("Wikipedia must be OFF when allowLockedWikipedia is false", day1Preamble.contains("wiki_read"))
        assertFalse("Markdown vault must be OFF while locked", day1Preamble.contains("read_file"))
        assertFalse("Brave Search must be OFF while locked", day1Preamble.contains("brave_search"))
        assertFalse("Web fetch must be OFF while locked", day1Preamble.contains("web_fetch"))
        assertFalse("Schedule tools must be OFF while locked", day1Preamble.contains("schedule_create"))

        // --- Day 1 (Monday 09:00): Fire wikiSchedule (opted-in Wikipedia, New chat) while locked ---
        val mon9am = ZonedDateTime.of(2026, 6, 15, 9, 0, 0, 0, chicago).toInstant().toEpochMilli()
        h.clock.advance(mon9am - h.clock.wallMillis())
        val reqWiki1 = h.engine.requests.size
        h.engine.enqueueReply(
            listOf("<tool_call>\n<function=wiki_read>\n<parameter=title>\nSolar power\n</parameter>\n</function>\n</tool_call>"),
        )
        h.engine.enqueueReply(listOf("Monday solar briefing."))
        h.wakeupRunner.enqueueAlarm(wikiSchedule.id)
        runCurrent()

        val wikiPreamble = h.engine.requests[reqWiki1].extraSystemText.orEmpty()
        assertTrue("opted-in schedule exposes wiki_read while locked", wikiPreamble.contains("wiki_read"))
        assertFalse("save_article_to_local_storage stays OFF because .md vault is locked", wikiPreamble.contains("save_article_to_local_storage"))
        assertFalse("Brave Search stays OFF even when Wikipedia is opted in", wikiPreamble.contains("brave_search"))
        assertFalse("Web fetch stays OFF even when Wikipedia is opted in", wikiPreamble.contains("web_fetch"))
        assertEquals(1, wikiNetworkCalls)

        // --- Day 2 (Tuesday 08:00 & 09:00): Phone is STILL locked! Both schedules fire a SECOND time! ---
        h.clock.advance(tue8am - h.clock.wallMillis())
        h.engine.enqueueReply(listOf("Tuesday offline summary."))
        h.wakeupRunner.enqueueAlarm(offlineSchedule.id)
        runCurrent()

        assertTrue("Keystore key still intact after 2nd locked day", h.vault.hasJobKey(offlineSchedule.id))
        assertEquals("re-armed for Wednesday 08:00", wed8am, h.alarmRegistrar.scheduled[offlineSchedule.id])

        val tue9am = ZonedDateTime.of(2026, 6, 16, 9, 0, 0, 0, chicago).toInstant().toEpochMilli()
        h.clock.advance(tue9am - h.clock.wallMillis())
        h.engine.enqueueReply(
            listOf("<tool_call>\n<function=wiki_read>\n<parameter=title>\nSolar power\n</parameter>\n</function>\n</tool_call>"),
        )
        h.engine.enqueueReply(listOf("Tuesday solar briefing."))
        h.wakeupRunner.enqueueAlarm(wikiSchedule.id)
        runCurrent()
        assertEquals(2, wikiNetworkCalls)

        // Simulate travelling to UTC (ACTION_TIMEZONE_CHANGED) while still locked!
        h.activeZone = ZoneId.of("UTC")
        var tzDone = false
        h.wakeupRunner.rescheduleOnTimeChange { tzDone = true }
        runCurrent()
        assertTrue(tzDone)
        val expectedUtc8am = ZonedDateTime.of(2026, 6, 17, 8, 0, 0, 0, ZoneId.of("UTC")).toInstant().toEpochMilli()
        assertEquals(expectedUtc8am, h.alarmRegistrar.scheduled[offlineSchedule.id])

        // Now unlock! All 4 locked runs ingest cleanly:
        // - existingChatId has initial turn + Monday offline + Tuesday offline in chronological order;
        // - wikiSchedule ("New chat") created TWO separate new chats (one for Monday, one for Tuesday), each with verified Wikipedia Sources!
        val activity2 = Any()
        h.appLock.onActivityCreated(activity2)
        h.appLock.onForeground(activity2)
        h.appLock.unlockWithPassphrase("correct horse battery".toCharArray())
        runCurrent()

        val session2 = (h.appLock.state.value as LockState.Unlocked).session
        assertFalse(h.pendingInboxStore.hasPendingItems())
        assertEquals("existing chat + 2 separate new chats for DailyWiki", 3, session2.chat.state.value.chats.size)

        val existingRestored = session2.chat.sessionSnapshot(existingChatId)!!
        assertEquals(
            listOf(
                "Hello assistant",
                "Initial conversation context.",
                "Daily offline check-in",
                "Monday offline summary.",
                "Daily offline check-in",
                "Tuesday offline summary.",
            ),
            existingRestored.messages.map { it.text },
        )

        val wikiChats = session2.chat.state.value.chats
            .filter { it.id != existingChatId }
            .map { session2.chat.sessionSnapshot(it.id)!! }
        assertEquals(2, wikiChats.size)
        for (wc in wikiChats) {
            val finalAssistant = wc.messages.last { it.role == Role.ASSISTANT }
            assertEquals("https://en.wikipedia.org/wiki/Solar_power", finalAssistant.sources.single().url)
        }

        // ScheduleStore reconciled nextFireAtWallMillis with schedule.json!
        val reconciledOffline = session2.scheduleStore.schedules.value.first { it.id == offlineSchedule.id }
        assertEquals(expectedUtc8am, reconciledOffline.nextFireAtWallMillis)
    }

    @Test
    fun recurringScheduleSurvivesUnlockMidRunAndLockMidRunWithKeystoreKeyAndNextAlarmIntact() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val h = Harness(temp.root, testDispatcher)
        val chicago = ZoneId.of("America/Chicago")
        h.activeZone = chicago
        val baseMon7am = ZonedDateTime.of(2026, 6, 15, 7, 0, 0, 0, chicago).toInstant().toEpochMilli()
        h.clock.advance(baseMon7am - h.clock.wallMillis())

        val activity1 = Any()
        h.appLock.onActivityCreated(activity1)
        h.appLock.onForeground(activity1)
        h.answerWork.onInFront(true)
        runCurrent()

        h.appLock.setUp("correct horse battery".toCharArray(), "correct horse battery".toCharArray())
        runCurrent()
        val session1 = (h.appLock.state.value as LockState.Unlocked).session
        val chatId = session1.chat.state.value.open.id

        h.engine.enqueueReply(listOf("Base reply."))
        assertTrue(session1.chat.send(chatId, "Base question"))
        runCurrent()

        val sched = (session1.scheduleStore.createFromUi(
            label = "DailyMidTransition",
            cadence = ScheduleCadence.Daily(8, 0),
            prompt = "Scheduled check",
            modelId = ModelCatalog.QWEN35_0_8B.id,
            targetChatId = chatId,
            contextMode = LockedContextMode.RECENT_CONTEXT,
            allowLockedWikipedia = false,
        ) as ScheduleStore.SaveResult.Saved).record

        val mon8am = ZonedDateTime.of(2026, 6, 15, 8, 0, 0, 0, chicago).toInstant().toEpochMilli()
        val tue8am = ZonedDateTime.of(2026, 6, 16, 8, 0, 0, 0, chicago).toInstant().toEpochMilli()
        val wed8am = ZonedDateTime.of(2026, 6, 17, 8, 0, 0, 0, chicago).toInstant().toEpochMilli()

        // 1. Lock the app, fire Monday 08:00 while locked, and UNLOCK MID-RUN.
        h.appLock.lock()
        h.answerWork.onInFront(false)
        h.appLock.onBackground(activity1)
        h.appLock.onActivityDestroyed(finished = true, who = activity1)
        runCurrent()

        h.clock.advance(mon8am - h.clock.wallMillis())
        h.engine.enqueueReply(
            pieces = listOf("Monday mid-unlock part 1", " and part 2."),
            millisBetween = 1_000L,
        )
        h.wakeupRunner.enqueueAlarm(sched.id)
        runCurrent()
        advanceTimeBy(500L)
        runCurrent()
        assertTrue(h.wakeupRunner.isLockedRunActive.value)
        assertTrue("recurring Keystore key stays alive during locked run", h.vault.hasJobKey(sched.id))
        assertEquals("Tuesday alarm already re-armed while locked run streams", tue8am, h.alarmRegistrar.scheduled[sched.id])

        val activity2 = Any()
        h.appLock.onActivityCreated(activity2)
        h.appLock.onForeground(activity2)
        h.answerWork.onInFront(true)
        h.appLock.unlockWithPassphrase("correct horse battery".toCharArray())
        runCurrent()

        advanceTimeBy(2_000L)
        runCurrent()
        assertFalse(h.wakeupRunner.isLockedRunActive.value)
        assertFalse(h.pendingInboxStore.hasPendingItems())

        val session2 = (h.appLock.state.value as LockState.Unlocked).session
        assertTrue(h.vault.hasJobKey(sched.id))
        assertEquals(tue8am, session2.scheduleStore.schedules.value.single().nextFireAtWallMillis)

        // 2. While STILL UNLOCKED, fire Tuesday 08:00, and LOCK MID-RUN -> rolls back partial unlocked turn & finishes offline!
        h.clock.advance(tue8am - h.clock.wallMillis())
        h.engine.enqueueReply(
            pieces = listOf("Tuesday partial unlocked ", "never completed unlocked"),
            millisBetween = 2_000L,
        )
        h.engine.enqueueReply(listOf("Tuesday completed offline after mid-run lock."))

        h.wakeupRunner.enqueueAlarm(sched.id)
        runCurrent()
        advanceTimeBy(500L)
        runCurrent()
        assertTrue(session2.hasUnfinishedWork())
        assertEquals("Wednesday alarm already re-armed on fire", wed8am, h.alarmRegistrar.scheduled[sched.id])

        h.appLock.lock()
        h.answerWork.onInFront(false)
        h.appLock.onBackground(activity2)
        h.appLock.onActivityDestroyed(finished = true, who = activity2)
        runCurrent()
        advanceTimeBy(500L)
        runCurrent()

        assertTrue("recurring Keystore key stays intact after mid-run lock fallback", h.vault.hasJobKey(sched.id))
        assertTrue("recurring staged file stays intact after mid-run lock fallback", h.stagingStore.jobFile(sched.id).isFile)
        assertEquals(wed8am, h.alarmRegistrar.scheduled[sched.id])
        assertTrue(h.pendingInboxStore.hasPendingItems())

        // 3. Unlock and verify both Monday and Tuesday runs appear cleanly without half-written duplicates.
        val activity3 = Any()
        h.appLock.onActivityCreated(activity3)
        h.appLock.onForeground(activity3)
        h.appLock.unlockWithPassphrase("correct horse battery".toCharArray())
        runCurrent()

        val session3 = (h.appLock.state.value as LockState.Unlocked).session
        val finalMessages = session3.chat.sessionSnapshot(chatId)!!.messages.map { it.text }
        assertEquals(
            listOf(
                "Base question",
                "Base reply.",
                "Scheduled check",
                "Monday mid-unlock part 1 and part 2.",
                "Scheduled check",
                "Tuesday completed offline after mid-run lock.",
            ),
            finalMessages,
        )
        assertEquals(wed8am, session3.scheduleStore.schedules.value.single().nextFireAtWallMillis)
    }

    @Test
    fun concurrentPauseDeleteOrEditDuringRecurringWakeupAndTimeChangeNeverResurrectsKeyClobbersStateOrExecutesStaleRun() = runTest {
        val sessionDispatcher = StandardTestDispatcher(testScheduler)
        val h = Harness(temp.root, sessionDispatcher)
        val chicago = ZoneId.of("America/Chicago")
        h.activeZone = chicago
        val baseMon7am = ZonedDateTime.of(2026, 6, 15, 7, 0, 0, 0, chicago).toInstant().toEpochMilli()
        h.clock.advance(baseMon7am - h.clock.wallMillis())

        // Manual queueing dispatchers let us freeze execution at the exact ioDispatcher -> mainDispatcher hop!
        class ManualDispatcher : kotlinx.coroutines.CoroutineDispatcher() {
            val pending = ArrayDeque<Runnable>()
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                pending.addLast(block)
            }
            fun runNext(): Boolean {
                val r = pending.removeFirstOrNull() ?: return false
                r.run()
                return true
            }
            fun drainAll() {
                while (runNext()) {
                    // keep draining
                }
            }
        }
        val runnerMain = ManualDispatcher()
        val runnerIo = ManualDispatcher()

        val splitRunner = WakeupRunner(
            lockConfigStore = h.lockConfigStore,
            scheduleStore = h.scheduleStore,
            stagingStore = h.stagingStore,
            pendingInboxStore = h.pendingInboxStore,
            alarmRegistrar = h.alarmRegistrar,
            engine = h.engine,
            availableModels = { h.models },
            clock = h.clock,
            trustedNowMillis = h.trustedClock::nowMillis,
            ids = h.ids,
            liveSession = h.liveSession::get,
            awaitForegroundIdle = {},
            acquireProcessHold = h.appLock::acquireBackgroundHold,
            onKeepAliveActive = h.answerWork::onWakeupRunning,
            onNotifyReady = h.answerWork::notifyBackgroundReplyReady,
            awaitKeepAliveHandoff = h.answerWork::awaitKeepAliveHandoff,
            mainDispatcher = runnerMain,
            ioDispatcher = runnerIo,
            zoneProvider = { h.activeZone },
        )

        val activity = Any()
        h.appLock.onActivityCreated(activity)
        h.appLock.onForeground(activity)
        h.answerWork.onInFront(true)
        runCurrent()

        h.appLock.setUp("correct horse battery".toCharArray(), "correct horse battery".toCharArray())
        runCurrent()
        val session = (h.appLock.state.value as LockState.Unlocked).session

        val schedPause = (session.scheduleStore.createFromUi(
            label = "ToPause",
            cadence = ScheduleCadence.Daily(8, 0),
            prompt = "Should not run after pause",
            modelId = ModelCatalog.QWEN35_0_8B.id,
            targetChatId = null,
            contextMode = LockedContextMode.STANDALONE,
        ) as ScheduleStore.SaveResult.Saved).record

        val schedEdit = (session.scheduleStore.createFromUi(
            label = "ToEdit",
            cadence = ScheduleCadence.Daily(9, 0),
            prompt = "Stale prompt before edit",
            modelId = ModelCatalog.QWEN35_0_8B.id,
            targetChatId = null,
            contextMode = LockedContextMode.STANDALONE,
        ) as ScheduleStore.SaveResult.Saved).record

        val mon8am = ZonedDateTime.of(2026, 6, 15, 8, 0, 0, 0, chicago).toInstant().toEpochMilli()
        val tue8am = ZonedDateTime.of(2026, 6, 16, 8, 0, 0, 0, chicago).toInstant().toEpochMilli()
        h.clock.advance(mon8am - h.clock.wallMillis())
        val reqBefore = h.engine.requests.size

        // --- Race A: Pause schedPause across the exact ioDispatcher -> mainDispatcher hop of processOneAlarm ---
        splitRunner.enqueueAlarm(schedPause.id)
        runnerMain.drainAll() // enters first withContext(ioDispatcher) (isRecurring check)
        runnerIo.drainAll()   // finishes isRecurring check -> queues back to runnerMain
        runnerMain.drainAll() // enters second withContext(ioDispatcher) (openRecurringJobAndAdvance)
        runnerIo.drainAll()   // finishes openRecurringJobAndAdvance on IO! Now waiting on runnerMain for confirmRecurringAdvanceAndSchedule!

        assertEquals(
            "openRecurringJobAndAdvance just advanced schedule.json on IO before the main-thread hop",
            tue8am,
            h.scheduleStore.read().entries.first { it.jobId == schedPause.id }.fireAtWallMillis,
        )

        // User pauses schedPause RIGHT NOW during the io -> main hop!
        assertTrue(session.scheduleStore.setEnabled(schedPause.id, false) is ScheduleStore.SaveResult.Saved)
        runCurrent()

        // Resume runnerMain + runnerIo to completion: must abort without re-scheduling alarm, clobbering pause, or running engine!
        while (runnerMain.pending.isNotEmpty() || runnerIo.pending.isNotEmpty()) {
            runnerMain.drainAll()
            runnerIo.drainAll()
        }
        runCurrent()

        assertFalse("paused schedule must not retain Keystore key", h.vault.hasJobKey(schedPause.id))
        assertFalse("paused schedule must not have alarm re-registered", h.alarmRegistrar.scheduled.containsKey(schedPause.id))
        assertFalse("paused schedule must stay paused in ScheduleStore", session.scheduleStore.schedules.value.first { it.id == schedPause.id }.enabled)
        assertEquals("paused schedule must NOT execute inference", reqBefore, h.engine.requests.size)

        // --- Race B: Edit schedEdit across the exact ioDispatcher -> mainDispatcher hop of processOneAlarm ---
        val mon9am = ZonedDateTime.of(2026, 6, 15, 9, 0, 0, 0, chicago).toInstant().toEpochMilli()
        val mon14pm = ZonedDateTime.of(2026, 6, 15, 14, 0, 0, 0, chicago).toInstant().toEpochMilli()
        h.clock.advance(mon9am - h.clock.wallMillis())

        splitRunner.enqueueAlarm(schedEdit.id)
        runnerMain.drainAll()
        runnerIo.drainAll()
        runnerMain.drainAll()
        runnerIo.drainAll() // openRecurringJobAndAdvance finished on IO; now paused before runnerMain confirmation!

        // User edits schedEdit to 14:00 with a new prompt RIGHT NOW during the io -> main hop!
        val updated = (session.scheduleStore.updateFromUi(
            scheduleId = schedEdit.id,
            label = "EditedLabel",
            cadence = ScheduleCadence.Daily(14, 0),
            prompt = "Fresh edited prompt",
            modelId = ModelCatalog.QWEN35_0_8B.id,
            targetChatId = null,
            contextMode = LockedContextMode.STANDALONE,
            allowLockedWikipedia = false,
        ) as ScheduleStore.SaveResult.Saved).record
        assertEquals(mon14pm, updated.nextFireAtWallMillis)
        runCurrent()

        while (runnerMain.pending.isNotEmpty() || runnerIo.pending.isNotEmpty()) {
            runnerMain.drainAll()
            runnerIo.drainAll()
        }
        runCurrent()

        assertEquals("edited alarm at 14:00 must NOT be clobbered by stale 09:00 advance", mon14pm, h.alarmRegistrar.scheduled[schedEdit.id])
        assertEquals(mon14pm, session.scheduleStore.schedules.value.first { it.id == schedEdit.id }.nextFireAtWallMillis)
        assertEquals("stale pre-edit run must NOT execute", reqBefore, h.engine.requests.size)

        // --- Race C: Delete schedEdit while rescheduleOnTimeChange is queued for IO ---
        h.activeZone = ZoneId.of("UTC")
        splitRunner.rescheduleOnTimeChange()
        runnerMain.drainAll() // queues IO block onto runnerIo
        assertTrue(session.scheduleStore.deleteSchedule(schedEdit.id))
        runCurrent()

        while (runnerMain.pending.isNotEmpty() || runnerIo.pending.isNotEmpty()) {
            runnerMain.drainAll()
            runnerIo.drainAll()
        }
        runCurrent()

        assertFalse("rescheduleOnTimeChange must NEVER resurrect Keystore key for deleted schedule", h.vault.hasJobKey(schedEdit.id))
        assertFalse("rescheduleOnTimeChange must NEVER resurrect alarm for deleted schedule", h.alarmRegistrar.scheduled.containsKey(schedEdit.id))
        assertTrue("deleted schedule must stay absent from schedule.json", h.scheduleStore.read().entries.none { it.jobId == schedEdit.id })
        assertTrue("paused schedule must also stay absent from schedule.json", h.scheduleStore.read().entries.none { it.jobId == schedPause.id })
    }

    @Test
    fun pauseAndAwaitIdleCancelsInFlightBootAndTimeChangeReschedulingAndBlocksIncomingEventsUntilResumed() = runTest {
        val sessionDispatcher = StandardTestDispatcher(testScheduler)
        val h = Harness(temp.root, sessionDispatcher)
        val chicago = ZoneId.of("America/Chicago")
        h.activeZone = chicago
        val baseMon7am = ZonedDateTime.of(2026, 6, 15, 7, 0, 0, 0, chicago).toInstant().toEpochMilli()
        h.clock.advance(baseMon7am - h.clock.wallMillis())

        class ManualDispatcher : kotlinx.coroutines.CoroutineDispatcher() {
            val pending = ArrayDeque<Runnable>()
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                pending.addLast(block)
            }
            fun drainAll() {
                while (true) {
                    val next = pending.removeFirstOrNull() ?: break
                    next.run()
                }
            }
        }
        val runnerIo = ManualDispatcher()
        var activeHolds = 0
        val runner = WakeupRunner(
            lockConfigStore = h.lockConfigStore,
            scheduleStore = h.scheduleStore,
            stagingStore = h.stagingStore,
            pendingInboxStore = h.pendingInboxStore,
            alarmRegistrar = h.alarmRegistrar,
            engine = h.engine,
            availableModels = { h.models },
            clock = h.clock,
            trustedNowMillis = h.trustedClock::nowMillis,
            ids = h.ids,
            liveSession = h.liveSession::get,
            awaitForegroundIdle = {},
            acquireProcessHold = {
                activeHolds++
                val baseRelease = h.appLock.acquireBackgroundHold()
                var released = false
                {
                    if (!released) {
                        released = true
                        activeHolds--
                        baseRelease()
                    }
                }
            },
            onKeepAliveActive = h.answerWork::onWakeupRunning,
            onNotifyReady = h.answerWork::notifyBackgroundReplyReady,
            awaitKeepAliveHandoff = h.answerWork::awaitKeepAliveHandoff,
            mainDispatcher = sessionDispatcher,
            ioDispatcher = runnerIo,
            zoneProvider = { h.activeZone },
        )

        val activity = Any()
        h.appLock.onActivityCreated(activity)
        h.appLock.onForeground(activity)
        h.answerWork.onInFront(true)
        runCurrent()

        h.appLock.setUp("correct horse battery".toCharArray(), "correct horse battery".toCharArray())
        runCurrent()
        val session = (h.appLock.state.value as LockState.Unlocked).session

        val timer = (session.timerStore.createFromUi(
            label = "BootTimer",
            durationSeconds = 300L,
            prompt = "Timer check",
            modelId = ModelCatalog.QWEN35_0_8B.id,
            targetChatId = null,
            contextMode = LockedContextMode.STANDALONE,
        ) as TimerStore.CreateResult.Created).record
        val schedule = (session.scheduleStore.createFromUi(
            label = "TimeChangeSchedule",
            cadence = ScheduleCadence.Daily(8, 0),
            prompt = "Schedule check",
            modelId = ModelCatalog.QWEN35_0_8B.id,
            targetChatId = null,
            contextMode = LockedContextMode.STANDALONE,
        ) as ScheduleStore.SaveResult.Saved).record

        // Start in-flight boot rescheduling, time-change rescheduling, and an alarm, all paused on runnerIo!
        var bootFinished = false
        var timeChangeFinished = false
        var alarmHandedOff = false
        runner.rescheduleOnBoot { bootFinished = true }
        runner.rescheduleOnTimeChange { timeChangeFinished = true }
        runner.enqueueAlarm(schedule.id) { alarmHandedOff = true }
        runCurrent()
        assertFalse("IO work is still in flight on runnerIo", bootFinished)
        assertFalse("IO work is still in flight on runnerIo", timeChangeFinished)
        assertEquals(3, activeHolds)

        // Execute ProsePlowApp's exact onBeforeReset order: pauseAndAwaitIdle FIRST, then cancel OS alarms.
        val pauseJob = kotlinx.coroutines.CoroutineScope(sessionDispatcher).launch {
            runner.pauseAndAwaitIdle()
            for (entry in h.scheduleStore.read().entries) {
                h.alarmRegistrar.cancel(entry.jobId)
            }
        }
        runCurrent()
        runnerIo.drainAll()
        runCurrent()
        assertTrue("pauseAndAwaitIdle must finish once cancelled IO jobs unwind", pauseJob.isCompleted)
        assertTrue("rescheduleOnBoot finally callback must complete before pauseAndAwaitIdle returns", bootFinished)
        assertTrue("rescheduleOnTimeChange finally callback must complete before pauseAndAwaitIdle returns", timeChangeFinished)
        assertTrue("queued alarm handoff must complete before pauseAndAwaitIdle returns", alarmHandedOff)
        assertEquals("all background process holds must be released", 0, activeHolds)
        assertTrue("zero OS alarms may remain or be re-registered after onBeforeReset", h.alarmRegistrar.scheduled.isEmpty())

        // While paused (before resumeAfterReset), incoming alarm, boot and time-change calls are rejected immediately.
        var rejectedAlarmHandedOff = false
        var rejectedBootFinished = false
        var rejectedTimeFinished = false
        runner.enqueueAlarm(timer.id) { rejectedAlarmHandedOff = true }
        runner.rescheduleOnBoot { rejectedBootFinished = true }
        runner.rescheduleOnTimeChange { rejectedTimeFinished = true }
        assertTrue(rejectedAlarmHandedOff)
        assertTrue(rejectedBootFinished)
        assertTrue(rejectedTimeFinished)
        assertEquals(0, activeHolds)
        runnerIo.drainAll()
        runCurrent()
        assertTrue("paused WakeupRunner must not register any alarms", h.alarmRegistrar.scheduled.isEmpty())

        // Once resumeAfterReset() runs (onAfterReset), boot rescheduling works normally again.
        runner.resumeAfterReset()
        var resumedBootFinished = false
        runner.rescheduleOnBoot { resumedBootFinished = true }
        runCurrent()
        runnerIo.drainAll()
        runCurrent()
        assertTrue(resumedBootFinished)
        assertEquals(setOf(timer.id, schedule.id), h.alarmRegistrar.scheduled.keys)
    }

    @Test
    fun unlockedWakeupLockBeforeToolRollsBackToOfflineWhileLockAfterMutatingToolKeepsCommittedStepsWithoutRerunning() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val h = Harness(temp.root, testDispatcher)
        val activity1 = Any()
        h.appLock.onActivityCreated(activity1)
        h.appLock.onForeground(activity1)
        h.answerWork.onInFront(true)
        runCurrent()

        h.appLock.setUp("correct horse battery".toCharArray(), "correct horse battery".toCharArray())
        runCurrent()
        val session1 = (h.appLock.state.value as LockState.Unlocked).session
        session1.settings.update(urgent = true) {
            it.withMarkdownFilesTool(ModelCatalog.QWEN35_0_8B.id, true)
                .withTimersTool(ModelCatalog.QWEN35_0_8B.id, true)
                .withCalculatorTool(ModelCatalog.QWEN35_0_8B.id, true)
        }
        val chatId = session1.chat.state.value.open.id
        h.engine.enqueueReply(listOf("Initial answer."))
        assertTrue(session1.chat.send(chatId, "Initial prompt"))
        runCurrent()

        // --- Part (a): Lock BEFORE any tool executes -> rolls back and runs offline into pending-inbox/ ---
        val timerBeforeTool = (session1.timerStore.createFromUi(
            label = "LockBeforeTool",
            durationSeconds = 60L,
            prompt = "Calculate before lock",
            modelId = ModelCatalog.QWEN35_0_8B.id,
            targetChatId = chatId,
            contextMode = LockedContextMode.RECENT_CONTEXT,
        ) as TimerStore.CreateResult.Created).record

        h.engine.enqueueReply(
            pieces = listOf(
                "<tool_call>\n<function=calculate>\n",
                "<parameter=expression>\n6 * 7\n</parameter>\n</function>\n</tool_call>",
            ),
            millisBetween = 2_000L,
        )
        h.engine.enqueueReply(listOf("Offline answer after pre-tool rollback: 42."))

        h.wakeupRunner.enqueueAlarm(timerBeforeTool.id)
        runCurrent()
        advanceTimeBy(500L)
        runCurrent()
        assertTrue(session1.hasUnfinishedWork())

        // Lock while Round 0 is still streaming its <tool_call> (before activeTools.execute runs)!
        h.appLock.lock()
        h.answerWork.onInFront(false)
        h.appLock.onBackground(activity1)
        h.appLock.onActivityDestroyed(finished = true, who = activity1)
        runCurrent()
        advanceTimeBy(500L)
        runCurrent()

        assertTrue("pre-tool lock interruption must fall back to locked pending-inbox execution", h.pendingInboxStore.hasPendingItems())

        val activity2 = Any()
        h.appLock.onActivityCreated(activity2)
        h.appLock.onForeground(activity2)
        h.answerWork.onInFront(true)
        h.appLock.unlockWithPassphrase("correct horse battery".toCharArray())
        runCurrent()

        val session2 = (h.appLock.state.value as LockState.Unlocked).session
        assertEquals(
            listOf(
                "Initial prompt",
                "Initial answer.",
                "Calculate before lock",
                "Offline answer after pre-tool rollback: 42.",
            ),
            session2.chat.sessionSnapshot(chatId)!!.messages.map { it.text },
        )

        // --- Part (b1): Lock AFTER Round 0 executed mutating tools (write_file + timer_set) via "Lock now" (shutdown) ---
        val timerAfterTool = (session2.timerStore.createFromUi(
            label = "LockAfterMutatingTool",
            durationSeconds = 60L,
            prompt = "Log wakeup note and arm follow-up timer",
            modelId = ModelCatalog.QWEN35_0_8B.id,
            targetChatId = chatId,
            contextMode = LockedContextMode.RECENT_CONTEXT,
        ) as TimerStore.CreateResult.Created).record

        // Round 0 emits BOTH write_file and timer_set; Round 1 streams slowly so we can lock mid-Round-1!
        h.engine.enqueueReply(
            listOf(
                "<tool_call>\n<function=write_file>\n<parameter=path>\nwakeup-log.md\n</parameter>\n<parameter=content>\nLogged once.\n</parameter>\n</function>\n</tool_call>\n" +
                    "<tool_call>\n<function=timer_set>\n<parameter=duration_seconds>\n300\n</parameter>\n<parameter=prompt>\nFollow-up check\n</parameter>\n<parameter=label>\nChainedOnce\n</parameter>\n</function>\n</tool_call>",
            ),
        )
        h.engine.enqueueReply(
            pieces = listOf("Saved note and armed ", "follow-up timer."),
            millisBetween = 2_000L,
        )

        val requestsBeforePartB = h.engine.requests.size
        h.wakeupRunner.enqueueAlarm(timerAfterTool.id)
        runCurrent()
        advanceTimeBy(2_500L)
        runCurrent()

        // Verify Round 0 already executed both mutating tools and entered Round 1 streaming:
        assertEquals("Logged once.", session2.markdownVault.readFile("wakeup-log.md"))
        assertEquals("exactly one follow-up timer armed in Round 0", 1, session2.timerStore.timers.value.size)
        val singleChainedTimerId = session2.timerStore.timers.value.single().id
        assertEquals("Round 0 + Round 1 started", requestsBeforePartB + 2, h.engine.requests.size)

        // User taps "Lock now" mid-Round-1! Must NOT roll back and must NOT re-run into pending-inbox/!
        h.appLock.lock()
        h.answerWork.onInFront(false)
        h.appLock.onBackground(activity2)
        h.appLock.onActivityDestroyed(finished = true, who = activity2)
        runCurrent()
        advanceTimeBy(1_000L)
        runCurrent()

        assertFalse("post-tool lock interruption must NEVER re-run wakeup into pending-inbox", h.pendingInboxStore.hasPendingItems())
        assertEquals("WakeupRunner must not issue any locked re-run request", requestsBeforePartB + 2, h.engine.requests.size)
        assertEquals(
            "chained timer from Round 0 must still exist once in schedule.json without duplicate execution",
            listOf(singleChainedTimerId),
            h.scheduleStore.read().entries.map { it.jobId },
        )

        // Unlock and verify committed wakeup prompt, Round 0 tool calls + tool results, and stopped Round 1 partial reply are preserved!
        val activity3 = Any()
        h.appLock.onActivityCreated(activity3)
        h.appLock.onForeground(activity3)
        h.answerWork.onInFront(true)
        h.appLock.unlockWithPassphrase("correct horse battery".toCharArray())
        runCurrent()

        val session3 = (h.appLock.state.value as LockState.Unlocked).session
        assertEquals("Logged once.", session3.markdownVault.readFile("wakeup-log.md"))
        assertEquals(listOf(singleChainedTimerId), session3.timerStore.timers.value.map { it.id })
        val restoredMessages = session3.chat.sessionSnapshot(chatId)!!.messages
        assertEquals(
            listOf(
                Role.USER,
                Role.ASSISTANT,
                Role.USER,
                Role.ASSISTANT,
                Role.USER,
                Role.ASSISTANT,
                Role.TOOL,
                Role.TOOL,
                Role.ASSISTANT,
            ),
            restoredMessages.map { it.role },
        )
        assertEquals("Log wakeup note and arm follow-up timer", restoredMessages[4].text)
        assertEquals(MessageStatus.STOPPED, restoredMessages.last().status)
        assertEquals("Saved note and armed ", restoredMessages.last().text)

        // --- Part (b2): Background auto-lock with lease (finishingOnly) during Round 1 when Round 1 emits another tool call ---
        val timerLeaseTool = (session3.timerStore.createFromUi(
            label = "LeasePostTool",
            durationSeconds = 60L,
            prompt = "Update log then try second tool",
            modelId = ModelCatalog.QWEN35_0_8B.id,
            targetChatId = chatId,
            contextMode = LockedContextMode.RECENT_CONTEXT,
        ) as TimerStore.CreateResult.Created).record

        h.engine.enqueueReply(
            listOf("<tool_call>\n<function=write_file>\n<parameter=path>\nlease-log.md\n</parameter>\n<parameter=content>\nLease round 0 write.\n</parameter>\n</function>\n</tool_call>"),
        )
        h.engine.enqueueReply(
            pieces = listOf(
                "<tool_call>\n<function=calculate>\n",
                "<parameter=expression>\n9 * 9\n</parameter>\n</function>\n</tool_call>",
            ),
            millisBetween = 2_000L,
        )

        val requestsBeforeLease = h.engine.requests.size
        h.wakeupRunner.enqueueAlarm(timerLeaseTool.id)
        runCurrent()
        advanceTimeBy(500L)
        runCurrent()
        assertEquals("Lease round 0 write.", session3.markdownVault.readFile("lease-log.md"))

        // Set "Lock after: Immediately" (0 s) and move to background while keepAliveServiceRunning == true
        // so session3 enters a finishingOnly lease BEFORE Round 1 finishes streaming its <tool_call>!
        h.appLock.setLockTimeout(0)
        h.keepAliveServiceRunning = true
        h.answerWork.onInFront(false)
        h.appLock.onBackground(activity3)
        runCurrent()
        assertTrue(h.appLock.state.value is LockState.Locked)
        assertTrue("session3 is leased in finishingOnly mode", session3.isClosingOrFinishingOnly)

        advanceTimeBy(5_000L) // Round 1 finishes with <tool_call> while finishingOnly == true!
        runCurrent()

        assertFalse("post-tool finishingOnly wakeup must NOT roll back or run into pending-inbox", h.pendingInboxStore.hasPendingItems())
        assertEquals("Round 1 <tool_call> must not execute behind lock or trigger re-run", requestsBeforeLease + 2, h.engine.requests.size)

        val activity4 = Any()
        h.appLock.onActivityCreated(activity4)
        h.appLock.onForeground(activity4)
        h.answerWork.onInFront(true)
        h.appLock.unlockWithPassphrase("correct horse battery".toCharArray())
        runCurrent()

        val session4 = (h.appLock.state.value as LockState.Unlocked).session
        assertEquals("Lease round 0 write.", session4.markdownVault.readFile("lease-log.md"))
        val afterLeaseMessages = session4.chat.sessionSnapshot(chatId)!!.messages
        assertTrue(afterLeaseMessages.any { it.role == Role.USER && it.text == "Update log then try second tool" })
        assertTrue(afterLeaseMessages.any { it.role == Role.TOOL && it.text.contains("lease-log.md") })
    }

}
