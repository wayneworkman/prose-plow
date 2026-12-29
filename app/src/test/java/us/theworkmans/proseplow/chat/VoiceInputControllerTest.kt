package us.theworkmans.proseplow.chat

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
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
import us.theworkmans.proseplow.core.speech.SpeechCancelCheck
import us.theworkmans.proseplow.core.speech.SpeechEngineFactory
import us.theworkmans.proseplow.core.speech.SpeechTranscriber
import us.theworkmans.proseplow.core.speech.VadChunker
import us.theworkmans.proseplow.core.speech.VadDetector
import us.theworkmans.proseplow.data.AppSettings
import us.theworkmans.proseplow.security.AppFiles
import us.theworkmans.proseplow.security.SessionClose
import us.theworkmans.proseplow.security.TestKeys
import java.util.concurrent.ConcurrentLinkedQueue

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceInputControllerTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val mainDispatcher = StandardTestDispatcher()
    private val cipher = TestKeys.cipher()
    private val files by lazy { AppFiles(temp.newFolder("files"), temp.newFolder("cache")) }
    private val layout by lazy { DataLayout(files) }

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private class ScriptedAudioSource : AudioCaptureSource {
        private val pendingFrames = ConcurrentLinkedQueue<ShortArray>()

        @Volatile
        var streamClosed = false

        @Volatile
        var stopCalled = false

        fun enqueueFrames(count: Int, sampleValue: Short) {
            repeat(count) {
                pendingFrames.add(ShortArray(VadChunker.FRAME_SAMPLES) { sampleValue })
            }
        }

        override fun open16kHzMono(): AudioCaptureStream {
            streamClosed = false
            stopCalled = false
            return object : AudioCaptureStream {
                override fun read(buffer: ShortArray): Int {
                    if (stopCalled || streamClosed) return 0
                    val next = pendingFrames.poll() ?: return 0
                    next.copyInto(buffer, 0, 0, buffer.size)
                    return buffer.size
                }

                override fun stopCapture() {
                    stopCalled = true
                }

                override fun close() {
                    streamClosed = true
                }
            }
        }
    }

    private class FakeSpeechFactory(
        override val isAvailable: Boolean = true,
        private val transcripts: ArrayDeque<String> = ArrayDeque(),
    ) : SpeechEngineFactory {
        val observedChunks = ArrayList<FloatArray>()

        override fun openVad(): VadDetector = object : VadDetector {
            override fun reset() = Unit
            override fun processFrame(pcm512: FloatArray): Float {
                val peak = pcm512.maxOfOrNull { kotlin.math.abs(it) } ?: 0f
                return if (peak > 0.05f) 0.95f else 0.01f
            }
            override fun close() = Unit
        }

        override fun openTranscriber(): SpeechTranscriber = object : SpeechTranscriber {
            override fun transcribe(pcm16k: FloatArray, sampleCount: Int, cancelCheck: SpeechCancelCheck): String {
                observedChunks += pcm16k
                if (cancelCheck.isCancelled()) return ""
                return if (transcripts.isEmpty()) "transcribed segment" else transcripts.removeFirst()
            }
            override fun close() = Unit
        }
    }

    private class FakeVoiceGate(
        override var isOsPermissionGranted: Boolean = false,
        override var isRemovedWhenLocked: Boolean = false,
        override var isBlockedInApp: Boolean = false,
    ) : VoicePermissionGate {
        var revokeOnKillRegistrations = 0
        override fun ensureRevokeOnKillRegistered() {
            revokeOnKillRegistrations++
        }
    }

    private fun TestScope.openTestSession(
        speechFactory: SpeechEngineFactory,
        audioSource: AudioCaptureSource,
        gate: FakeVoiceGate,
        nowMillis: Long = 1_700_000_000_000L,
        onWatchScreenOff: ((() -> Unit)?) -> Unit = {},
    ): AppSession {
        val io = StandardTestDispatcher(testScheduler)
        return AppSession(
            cipher = cipher,
            layout = layout,
            engine = FakeInferenceEngine(),
            models = listOf(ModelCatalog.BORIS_2_INSTRUCT),
            mainDispatcher = mainDispatcher,
            ioDispatcher = io,
            clock = Clock { nowMillis },
            speechFactory = speechFactory,
            audioCaptureSource = audioSource,
            voicePermissionGate = gate,
            onWatchVoiceScreenOff = onWatchScreenOff,
        )
    }

    @Test
    fun `mic tap requests RECORD_AUDIO once, registers revokeOnKill, streams sentences with smart spacing and never auto-sends`() = runTest {
        val speech = FakeSpeechFactory(transcripts = ArrayDeque(listOf("How are you?", "I am well.")))
        val audio = ScriptedAudioSource()
        // Sentence 1: 8 voiced frames + 25 silent pause frames; Sentence 2: 8 voiced frames (flushed at end/stop).
        audio.enqueueFrames(count = 8, sampleValue = 12000)
        audio.enqueueFrames(count = 25, sampleValue = 0)
        audio.enqueueFrames(count = 8, sampleValue = 12000)

        val gate = FakeVoiceGate(isOsPermissionGranted = false)
        val session = openTestSession(speech, audio, gate, nowMillis = 1_777_000_123_000L)
        val vm = ChatViewModel(
            controller = session.chat,
            settings = session.settings,
            writeFailure = MutableStateFlow(null),
            onWriteFailureShown = {},
            voiceInput = session.voiceInput,
        )
        runCurrent()

        // Pre-existing typed text ending in a period without trailing space.
        vm.onInputChange("Hello.")
        assertTrue(vm.state.value.voiceAvailable)

        // First tap when OS permission is not yet granted requests RECORD_AUDIO.
        assertEquals(VoiceTapOutcome.REQUEST_OS_PERMISSION, vm.onVoiceMicTapped())

        // User grants RECORD_AUDIO -> revokeSelfPermissionOnKill registered, last-used stamped, live streaming runs.
        gate.isOsPermissionGranted = true
        vm.onVoicePermissionResult(granted = true)
        advanceUntilIdle()

        assertTrue("revokeSelfPermissionOnKill must be registered immediately on grant", gate.revokeOnKillRegistrations >= 1)
        assertEquals(1_777_000_123_000L, session.settings.settings.value.permissionLastUsed(AppSettings.PERMISSION_MICROPHONE))
        assertEquals("Hello. How are you? I am well.", vm.inputText)
        assertEquals("Draft is updated live", "Hello. How are you? I am well.", vm.state.value.session?.draft)
        assertTrue("Voice input must NEVER auto-send messages", vm.state.value.session?.messages.orEmpty().isEmpty())
        assertTrue("Audio stream closed after capture completes", audio.streamClosed)
        assertEquals(2, speech.observedChunks.size)
        for (chunk in speech.observedChunks) {
            assertTrue("Every consumed PCM chunk must be overwritten with zeros", chunk.all { it == 0f })
        }

        session.close(SessionClose.IMMEDIATE)
    }

    @Test
    fun `switching chats enforces per-conversation confirmation gate and screen-off or leftScreen aborts immediately`() = runTest {
        val speech = FakeSpeechFactory(transcripts = ArrayDeque(listOf("First chat words.", "Second chat words.")))
        val audio = ScriptedAudioSource()
        val gate = FakeVoiceGate(isOsPermissionGranted = true)
        var screenOffListener: (() -> Unit)? = null
        val session = openTestSession(
            speechFactory = speech,
            audioSource = audio,
            gate = gate,
            onWatchScreenOff = { screenOffListener = it },
        )
        val vm = ChatViewModel(
            controller = session.chat,
            settings = session.settings,
            writeFailure = MutableStateFlow(null),
            onWriteFailureShown = {},
            voiceInput = session.voiceInput,
        )
        runCurrent()

        // OS already holds RECORD_AUDIO on entry to Chat A -> tapping mic asks per-conversation confirmation first!
        assertEquals(VoiceTapOutcome.HANDLED, vm.onVoiceMicTapped())
        runCurrent()
        assertTrue("Per-chat confirmation dialog must be shown when OS permission is already held", vm.state.value.voiceChatConfirmNeeded)

        audio.enqueueFrames(count = 8, sampleValue = 10000)
        vm.confirmVoiceInChat()
        advanceUntilIdle()
        assertEquals("First chat words.", vm.inputText)

        // Switching to a new chat clears authorisation so Chat B cannot record without confirmation.
        vm.newChat()
        runCurrent()
        assertEquals("", vm.inputText)
        assertEquals(VoiceTapOutcome.HANDLED, vm.onVoiceMicTapped())
        runCurrent()
        assertTrue("New chat must require fresh per-conversation confirmation", vm.state.value.voiceChatConfirmNeeded)
        vm.dismissVoiceInChat()
        runCurrent()
        assertFalse(vm.state.value.voiceChatConfirmNeeded)
        assertEquals("", vm.inputText)

        // Confirming in Chat B and triggering screen-off aborts immediately.
        val slowAudio = object : AudioCaptureSource {
            @Volatile var closed = false
            override fun open16kHzMono(): AudioCaptureStream = object : AudioCaptureStream {
                override fun read(buffer: ShortArray): Int = 0
                override fun stopCapture() = Unit
                override fun close() { closed = true }
            }
        }
        val screenOffController = VoiceInputController(
            speechFactory = speech,
            audioSource = slowAudio,
            permissionGate = gate,
            onRecordPermissionUsed = {},
            onWatchScreenOff = { screenOffListener = it },
            mainDispatcher = mainDispatcher,
            captureDispatcher = StandardTestDispatcher(testScheduler),
            transcribeDispatcher = StandardTestDispatcher(testScheduler),
        )
        screenOffController.onActiveChatChanged("chat-b")
        screenOffController.onMicTapped("chat-b")
        screenOffController.confirmChatMicrophone()
        assertTrue(screenOffController.state.value.isRecordingIn("chat-b"))
        assertTrue(screenOffListener != null)

        // Screen turns off -> aborts immediately and unregisters listener.
        screenOffListener?.invoke()
        assertFalse(screenOffController.state.value.isActive)
        assertTrue(slowAudio.closed)
        assertNull(screenOffListener)

        screenOffController.close()
        session.close(SessionClose.IMMEDIATE)
    }

    @Test
    fun `startEdit, cancelEdit, retry, regenerate, continueReply, negative read and blocked confirmation abort or report cleanly`() = runTest {
        val speech = FakeSpeechFactory()
        val gate = FakeVoiceGate(isOsPermissionGranted = true)
        val openStreams = ArrayList<BooleanArray>() // [0] = closed
        val blockingAudio = AudioCaptureSource {
            val state = booleanArrayOf(false)
            openStreams += state
            object : AudioCaptureStream {
                override fun read(buffer: ShortArray): Int = 0
                override fun stopCapture() = Unit
                override fun close() {
                    state[0] = true
                }
            }
        }

        val session = openTestSession(
            speechFactory = speech,
            audioSource = blockingAudio,
            gate = gate,
        )
        val vm = ChatViewModel(
            controller = session.chat,
            settings = session.settings,
            writeFailure = MutableStateFlow(null),
            onWriteFailureShown = {},
            voiceInput = session.voiceInput,
        )
        runCurrent()

        // Seed one completed exchange so startEdit, regenerate, continueReply, and retry are available.
        vm.onInputChange("Initial question")
        vm.send()
        advanceUntilIdle()
        val chatId = vm.state.value.chat.open.id
        val userMsgId = vm.state.value.session!!.messages.first { it.role == us.theworkmans.proseplow.core.chat.Role.USER }.id
        val assistantMsgId = vm.state.value.session!!.messages.first { it.role == us.theworkmans.proseplow.core.chat.Role.ASSISTANT }.id

        fun startRecordingNow() {
            // Check session.voiceInput.state synchronously so captureDispatcher does not advance to EOF yet.
            vm.onVoiceMicTapped()
            if (session.voiceInput.state.value.pendingChatConfirmationId != null) {
                vm.confirmVoiceInChat()
            }
            assertTrue("Voice input must be actively recording", session.voiceInput.state.value.isRecordingIn(chatId))
        }

        // 1. startEdit aborts active voice input immediately.
        startRecordingNow()
        vm.startEdit(userMsgId)
        assertFalse("startEdit must abort active voice recording", session.voiceInput.state.value.isActive)
        assertTrue("startEdit must close AudioCaptureStream", openStreams.last()[0])

        // 2. cancelEdit aborts active voice input immediately.
        startRecordingNow()
        vm.cancelEdit()
        assertFalse("cancelEdit must abort active voice recording", session.voiceInput.state.value.isActive)
        assertTrue("cancelEdit must close AudioCaptureStream", openStreams.last()[0])

        // 3. regenerate aborts active voice input immediately.
        startRecordingNow()
        vm.regenerate(assistantMsgId)
        assertFalse("regenerate must abort active voice recording", session.voiceInput.state.value.isActive)
        assertTrue("regenerate must close AudioCaptureStream", openStreams.last()[0])
        advanceUntilIdle()

        // 4. continueReply aborts active voice input immediately.
        val latestAssistantId = vm.state.value.session!!.messages.last { it.role == us.theworkmans.proseplow.core.chat.Role.ASSISTANT }.id
        startRecordingNow()
        vm.continueReply(latestAssistantId)
        assertFalse("continueReply must abort active voice recording", session.voiceInput.state.value.isActive)
        assertTrue("continueReply must close AudioCaptureStream", openStreams.last()[0])
        advanceUntilIdle()

        // 5. retry aborts active voice input immediately.
        startRecordingNow()
        vm.retry()
        assertFalse("retry must abort active voice recording", session.voiceInput.state.value.isActive)
        assertTrue("retry must close AudioCaptureStream", openStreams.last()[0])
        advanceUntilIdle()

        // 6. Generation starting via ChatController directly also aborts active voice input via ChatViewModel collector.
        startRecordingNow()
        assertTrue(session.chat.send(chatId, "Controller-initiated turn"))
        mainDispatcher.scheduler.runCurrent()
        assertFalse("Controller generation start must abort active voice recording", session.voiceInput.state.value.isActive)
        assertTrue(openStreams.last()[0])
        advanceUntilIdle()

        // 7. stopVoiceInputImmediately (called on in-app route navigation away from ChatRoute) aborts immediately.
        startRecordingNow()
        session.stopVoiceInputImmediately()
        assertFalse("stopVoiceInputImmediately must abort active voice recording", session.voiceInput.state.value.isActive)
        assertTrue(openStreams.last()[0])

        // 7. confirmChatMicrophone emits BLOCKED_IN_APP when blocked in-app between tap and confirmation.
        val blockedController = VoiceInputController(
            speechFactory = speech,
            audioSource = blockingAudio,
            permissionGate = gate,
            onRecordPermissionUsed = {},
            mainDispatcher = mainDispatcher,
            captureDispatcher = StandardTestDispatcher(testScheduler),
            transcribeDispatcher = StandardTestDispatcher(testScheduler),
        )
        blockedController.onActiveChatChanged("chat-blocked")
        blockedController.onMicTapped("chat-blocked")
        assertEquals("chat-blocked", blockedController.state.value.pendingChatConfirmationId)
        gate.isBlockedInApp = true
        blockedController.confirmChatMicrophone()
        assertEquals(VoiceNotice.BLOCKED_IN_APP, blockedController.state.value.notice)
        gate.isBlockedInApp = false
        blockedController.close()

        // 8. Negative AudioRecord.read error code emits MICROPHONE_FAILED notice.
        val errorAudio = AudioCaptureSource {
            object : AudioCaptureStream {
                override fun read(buffer: ShortArray): Int = -3 // ERROR_INVALID_OPERATION
                override fun stopCapture() = Unit
                override fun close() = Unit
            }
        }
        val errController = VoiceInputController(
            speechFactory = speech,
            audioSource = errorAudio,
            permissionGate = gate,
            onRecordPermissionUsed = {},
            mainDispatcher = mainDispatcher,
            captureDispatcher = StandardTestDispatcher(testScheduler),
            transcribeDispatcher = StandardTestDispatcher(testScheduler),
        )
        errController.onActiveChatChanged("chat-err")
        errController.onMicTapped("chat-err")
        errController.confirmChatMicrophone()
        advanceUntilIdle()
        assertFalse(errController.state.value.isActive)
        assertEquals(VoiceNotice.MICROPHONE_FAILED, errController.state.value.notice)
        errController.close()

        session.close(SessionClose.IMMEDIATE)
    }
}
