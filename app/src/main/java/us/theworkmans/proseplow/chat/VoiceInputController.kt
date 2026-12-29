package us.theworkmans.proseplow.chat

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import us.theworkmans.proseplow.core.speech.SpeechEngineFactory
import us.theworkmans.proseplow.core.speech.SpeechTranscriber
import us.theworkmans.proseplow.core.speech.VadChunker
import us.theworkmans.proseplow.core.speech.VadDetector
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * One open 16 kHz mono 16-bit PCM capture stream from the device microphone.
 *
 * Audio samples exist solely in caller-supplied in-memory buffers and never touch disk.
 */
interface AudioCaptureStream : AutoCloseable {
    /**
     * Reads up to [buffer.size] signed 16-bit PCM samples at 16 kHz mono.
     * Returns the number of samples read, `0` when stopped, or a negative value on hardware error.
     */
    fun read(buffer: ShortArray): Int

    /** Stops capture immediately, unblocking any concurrent [read]. */
    fun stopCapture()

    override fun close()
}

/** Factory opening a 16 kHz mono 16-bit microphone stream when the user taps Start voice input. */
fun interface AudioCaptureSource {
    @Throws(IOException::class)
    fun open16kHzMono(): AudioCaptureStream

    object Unavailable : AudioCaptureSource {
        override fun open16kHzMono(): AudioCaptureStream = throw IOException("Microphone capture unavailable")
    }
}

/**
 * The single class in the app that touches Android's [AudioRecord]. Opened only upon an explicit
 * microphone tap in an authorised chat, and closed as soon as recording stops or is interrupted.
 */
class AndroidAudioCaptureSource : AudioCaptureSource {

    @SuppressLint("MissingPermission") // Checked by VoiceInputController immediately before opening.
    override fun open16kHzMono(): AudioCaptureStream {
        val minBytes = AudioRecord.getMinBufferSize(
            VadChunker.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBytes <= 0) {
            throw IOException("AudioRecord reported unsupported 16 kHz mono configuration ($minBytes)")
        }
        val bufferBytes = maxOf(minBytes * 2, VadChunker.FRAME_SAMPLES * 2 * 16)
        val record = openRecordingAudioRecord(bufferBytes)
        return object : AudioCaptureStream {
            private val closed = AtomicBoolean(false)

            override fun read(buffer: ShortArray): Int {
                if (closed.get()) return 0
                return try {
                    record.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
                } catch (_: RuntimeException) {
                    if (closed.get()) 0 else AudioRecord.ERROR_INVALID_OPERATION
                }
            }

            override fun stopCapture() {
                if (closed.get()) return
                runCatching {
                    if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        record.stop()
                    }
                }
            }

            override fun close() {
                if (!closed.compareAndSet(false, true)) return
                runCatching {
                    if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        record.stop()
                    }
                }
                runCatching { record.release() }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun openRecordingAudioRecord(bufferBytes: Int): AudioRecord {
        var lastError: IOException? = null
        for (source in intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC,
        )) {
            val candidate = try {
                AudioRecord(
                    source,
                    VadChunker.SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferBytes,
                )
            } catch (e: RuntimeException) {
                lastError = IOException("AudioRecord initialisation threw ${e.javaClass.simpleName}", e)
                continue
            }
            if (candidate.state != AudioRecord.STATE_INITIALIZED) {
                runCatching { candidate.release() }
                lastError = IOException("AudioRecord failed to initialise (source=$source)")
                continue
            }
            try {
                candidate.startRecording()
            } catch (e: RuntimeException) {
                runCatching { candidate.release() }
                lastError = IOException("AudioRecord failed to start recording", e)
                continue
            }
            if (candidate.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                runCatching { candidate.stop() }
                runCatching { candidate.release() }
                lastError = IOException("Microphone is unavailable or held by another app")
                continue
            }
            return candidate
        }
        throw lastError ?: IOException("AudioRecord failed to initialise")
    }
}

/** Permission state seam used by [VoiceInputController] before opening the microphone. */
interface VoicePermissionGate {
    val isOsPermissionGranted: Boolean
    val isRemovedWhenLocked: Boolean
    val isBlockedInApp: Boolean
    fun ensureRevokeOnKillRegistered()
}

/** Live phase of on-device voice-to-text dictation. */
sealed interface VoiceInputPhase {
    data object Idle : VoiceInputPhase
    data class Recording(val chatId: String) : VoiceInputPhase
    data class TranscribingTail(val chatId: String) : VoiceInputPhase
}

/** User-facing status/error notices emitted by [VoiceInputController]. */
enum class VoiceNotice {
    PERMISSION_NEEDED,
    REMOVED_WHEN_LOCKED,
    BLOCKED_IN_APP,
    MICROPHONE_FAILED,
    MODEL_FAILED,
}

/** Result of tapping the microphone button in [ChatScreen]. */
enum class VoiceTapOutcome {
    HANDLED,
    REQUEST_OS_PERMISSION,
}

/** Immutable UI snapshot of [VoiceInputController]. */
data class VoiceInputUiState(
    val available: Boolean = false,
    val phase: VoiceInputPhase = VoiceInputPhase.Idle,
    val pendingChatConfirmationId: String? = null,
    val notice: VoiceNotice? = null,
) {
    val isActive: Boolean
        get() = phase !is VoiceInputPhase.Idle

    fun isRecordingIn(chatId: String): Boolean =
        (phase as? VoiceInputPhase.Recording)?.chatId == chatId

    fun isTranscribingTailIn(chatId: String): Boolean =
        (phase as? VoiceInputPhase.TranscribingTail)?.chatId == chatId
}

/**
 * Session-scoped coordinator for tap-to-start / tap-to-stop English voice input.
 *
 * Enforces:
 * - Per-conversation authorisation within the unlocked session: switching chats stops recording at
 *   once and requires an explicit tap (and confirmation when the OS already holds `RECORD_AUDIO`)
 *   before recording in the new chat.
 * - Background Silero VAD sentence segmentation (~0.8 s pause, 28 s continuous ceiling) streaming
 *   transcribed words live into the active chat's input field without auto-sending.
 * - Immediate hardware release and `0`-overwriting of all Kotlin and native PCM buffers on Stop,
 *   backgrounding (`leftScreen`), screen-off (`ACTION_SCREEN_OFF`), chat switch, chat deletion,
 *   permission removal in Settings, or session lock (`close`).
 */
class VoiceInputController(
    private val speechFactory: SpeechEngineFactory,
    private val audioSource: AudioCaptureSource,
    private val permissionGate: VoicePermissionGate,
    private val onRecordPermissionUsed: () -> Unit,
    private val onWatchScreenOff: ((() -> Unit)?) -> Unit = {},
    private val onDeliverFallbackDraft: (chatId: String, segment: String) -> Unit = { _, _ -> },
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val captureDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val transcribeDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
    private val _state = MutableStateFlow(VoiceInputUiState(available = speechFactory.isAvailable))
    val state: StateFlow<VoiceInputUiState> = _state.asStateFlow()

    private val runGeneration = AtomicLong(0L)
    private var authorizedChatId: String? = null
    private var activeChatId: String? = null
    private var activeStream: AudioCaptureStream? = null
    private var activeAbortFlag: AtomicBoolean? = null
    private var activeChunkQueue: Channel<FloatArray>? = null
    private var captureJob: Job? = null
    private var transcribeJob: Job? = null
    private var liveSink: ((chatId: String, segment: String) -> Boolean)? = null

    private val engineLock = Any()
    private var cachedVad: VadDetector? = null
    private var cachedTranscriber: SpeechTranscriber? = null
    private var closed = false

    /** Registers the active [ChatViewModel] sink that appends streamed words to `inputText`. */
    fun setLiveSegmentSink(sink: ((chatId: String, segment: String) -> Boolean)?) {
        liveSink = sink
    }

    /**
     * Notifies the controller which chat is currently open on screen. Switching to another chat
     * aborts any active recording immediately and clears per-chat microphone authorisation so the
     * next chat requires its own explicit confirmation.
     */
    fun onActiveChatChanged(chatId: String) {
        if (activeChatId == chatId) return
        val previous = activeChatId
        activeChatId = chatId
        if (previous != null && previous != chatId) {
            abortImmediately()
            authorizedChatId = null
        }
        val pending = _state.value.pendingChatConfirmationId
        if (pending != null && pending != chatId) {
            _state.update { it.copy(pendingChatConfirmationId = null) }
        }
    }

    /** Notifies the controller that [chatId] is being deleted; aborts if recording in [chatId]. */
    fun onChatDeleted(chatId: String) {
        if (authorizedChatId == chatId) {
            authorizedChatId = null
        }
        val phase = _state.value.phase
        if ((phase is VoiceInputPhase.Recording && phase.chatId == chatId) ||
            (phase is VoiceInputPhase.TranscribingTail && phase.chatId == chatId)
        ) {
            abortImmediately()
        }
        if (_state.value.pendingChatConfirmationId == chatId) {
            _state.update { it.copy(pendingChatConfirmationId = null) }
        }
    }

    /** Handles a tap on the microphone button in [chatId]. */
    fun onMicTapped(chatId: String, isBlockedBySettingsStore: Boolean = false): VoiceTapOutcome {
        if (closed || !speechFactory.isAvailable) return VoiceTapOutcome.HANDLED
        activeChatId = chatId

        when (val phase = _state.value.phase) {
            is VoiceInputPhase.Recording -> {
                if (phase.chatId == chatId) {
                    stopAndFlush()
                } else {
                    abortImmediately()
                }
                return VoiceTapOutcome.HANDLED
            }
            is VoiceInputPhase.TranscribingTail -> {
                abortImmediately()
                return VoiceTapOutcome.HANDLED
            }
            VoiceInputPhase.Idle -> Unit
        }

        if (permissionGate.isRemovedWhenLocked) {
            _state.update { it.copy(notice = VoiceNotice.REMOVED_WHEN_LOCKED) }
            return VoiceTapOutcome.HANDLED
        }
        if (permissionGate.isBlockedInApp || isBlockedBySettingsStore) {
            _state.update { it.copy(notice = VoiceNotice.BLOCKED_IN_APP) }
            return VoiceTapOutcome.HANDLED
        }
        if (!permissionGate.isOsPermissionGranted) {
            return VoiceTapOutcome.REQUEST_OS_PERMISSION
        }
        if (authorizedChatId != chatId) {
            _state.update { it.copy(pendingChatConfirmationId = chatId) }
            return VoiceTapOutcome.HANDLED
        }

        permissionGate.ensureRevokeOnKillRegistered()
        startRecording(chatId)
        return VoiceTapOutcome.HANDLED
    }

    /** Handles the result of Android's `RECORD_AUDIO` runtime permission prompt for [chatId]. */
    fun onOsPermissionResult(chatId: String, granted: Boolean) {
        if (closed || !speechFactory.isAvailable) return
        if (!granted) {
            _state.update { it.copy(notice = VoiceNotice.PERMISSION_NEEDED) }
            return
        }
        permissionGate.ensureRevokeOnKillRegistered()
        if (activeChatId != null && activeChatId != chatId) {
            return
        }
        activeChatId = chatId
        authorizedChatId = chatId
        startRecording(chatId)
    }

    /** User tapped `"Allow"` on `"Use microphone in this chat?"`. */
    fun confirmChatMicrophone(isBlockedBySettingsStore: Boolean = false) {
        val chatId = _state.value.pendingChatConfirmationId ?: return
        _state.update { it.copy(pendingChatConfirmationId = null) }
        if (closed || activeChatId != null && activeChatId != chatId) return
        if (permissionGate.isRemovedWhenLocked) {
            _state.update { it.copy(notice = VoiceNotice.REMOVED_WHEN_LOCKED) }
            return
        }
        if (permissionGate.isBlockedInApp || isBlockedBySettingsStore) {
            _state.update { it.copy(notice = VoiceNotice.BLOCKED_IN_APP) }
            return
        }
        if (!permissionGate.isOsPermissionGranted) {
            _state.update { it.copy(notice = VoiceNotice.PERMISSION_NEEDED) }
            return
        }
        authorizedChatId = chatId
        permissionGate.ensureRevokeOnKillRegistered()
        startRecording(chatId)
    }

    /** User dismissed `"Use microphone in this chat?"`. */
    fun dismissChatMicrophone() {
        _state.update { it.copy(pendingChatConfirmationId = null) }
    }

    fun noticeShown() {
        _state.update { it.copy(notice = null) }
    }

    /**
     * User tapped `"Stop voice input"`: stops microphone capture immediately, flushes and
     * transcribes any trailing spoken tail, zeroes all PCM buffers, and leaves the text in the
     * input field without sending.
     */
    fun stopAndFlush() {
        val phase = _state.value.phase
        if (phase !is VoiceInputPhase.Recording) return
        activeStream?.stopCapture()
        _state.update { it.copy(phase = VoiceInputPhase.TranscribingTail(phase.chatId)) }
    }

    /**
     * Immediately stops microphone capture, cancels any in-flight Whisper transcription, and
     * overwrites all pending PCM buffers without appending further text. Called on app
     * backgrounding (`leftScreen`), screen-off (`ACTION_SCREEN_OFF`), chat switch, chat deletion,
     * permission removal in Settings, and session lock (`close`).
     */
    fun abortImmediately() {
        val gen = runGeneration.incrementAndGet()
        activeAbortFlag?.set(true)
        activeAbortFlag = null

        val stream = activeStream
        activeStream = null
        runCatching { stream?.close() }

        val queue = activeChunkQueue
        activeChunkQueue = null
        if (queue != null) {
            queue.close()
            drainAndWipeQueue(queue)
        }

        captureJob?.cancel()
        captureJob = null
        transcribeJob?.cancel()
        transcribeJob = null

        onWatchScreenOff(null)
        if (!closed) {
            _state.update {
                it.copy(
                    phase = VoiceInputPhase.Idle,
                    pendingChatConfirmationId = null,
                )
            }
        }
        @Suppress("UNUSED_VARIABLE")
        val ignored = gen
    }

    /** Releases all native speech handles and cancels the controller scope when the session ends. */
    fun close() {
        if (closed) return
        closed = true
        authorizedChatId = null
        liveSink = null
        abortImmediately()
        scope.cancel()
        synchronized(engineLock) {
            runCatching { cachedVad?.close() }
            cachedVad = null
            runCatching { cachedTranscriber?.close() }
            cachedTranscriber = null
        }
    }

    private fun startRecording(chatId: String) {
        abortImmediately()
        val gen = runGeneration.incrementAndGet()
        val abortFlag = AtomicBoolean(false)

        val stream = try {
            audioSource.open16kHzMono()
        } catch (_: IOException) {
            _state.update { it.copy(phase = VoiceInputPhase.Idle, notice = VoiceNotice.MICROPHONE_FAILED) }
            return
        }

        activeStream = stream
        activeAbortFlag = abortFlag
        val queue = Channel<FloatArray>(capacity = MAX_QUEUED_CHUNKS)
        activeChunkQueue = queue

        onRecordPermissionUsed()
        onWatchScreenOff { abortImmediately() }
        _state.update {
            it.copy(
                phase = VoiceInputPhase.Recording(chatId),
                pendingChatConfirmationId = null,
                notice = null,
            )
        }

        transcribeJob = scope.launch(transcribeDispatcher) {
            try {
                val transcriber = obtainTranscriber()
                for (chunk in queue) {
                    try {
                        if (abortFlag.get() || runGeneration.get() != gen) continue
                        val text = transcriber.transcribe(
                            pcm16k = chunk,
                            sampleCount = chunk.size,
                            cancelCheck = { abortFlag.get() || runGeneration.get() != gen },
                        )
                        if (!abortFlag.get() && runGeneration.get() == gen && text.isNotBlank()) {
                            withContext(mainDispatcher) {
                                if (!abortFlag.get() && runGeneration.get() == gen) {
                                    deliverSegment(chatId, text)
                                }
                            }
                        }
                    } finally {
                        chunk.fill(0f)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                withContext(mainDispatcher) {
                    if (runGeneration.get() == gen && !closed) {
                        abortImmediately()
                        _state.update { it.copy(notice = VoiceNotice.MODEL_FAILED) }
                    }
                }
            } finally {
                drainAndWipeQueue(queue)
                withContext(mainDispatcher) {
                    if (runGeneration.get() == gen && !closed) {
                        onWatchScreenOff(null)
                        _state.update { it.copy(phase = VoiceInputPhase.Idle) }
                    }
                }
            }
        }

        captureJob = scope.launch(captureDispatcher) {
            val readBuffer = ShortArray(VadChunker.FRAME_SAMPLES)
            val chunker = VadChunker()
            try {
                val vad = obtainVad()
                synchronized(engineLock) { vad.reset() }
                while (!abortFlag.get() && runGeneration.get() == gen) {
                    val read = stream.read(readBuffer)
                    if (read < 0) {
                        if (!abortFlag.get() && runGeneration.get() == gen) {
                            withContext(mainDispatcher) {
                                if (!abortFlag.get() && runGeneration.get() == gen && !closed) {
                                    _state.update { it.copy(notice = VoiceNotice.MICROPHONE_FAILED) }
                                }
                            }
                        }
                        break
                    }
                    if (read == 0) break
                    if (abortFlag.get() || runGeneration.get() != gen) break
                    synchronized(engineLock) {
                        chunker.acceptPcm16(
                            pcm16Bit = readBuffer,
                            offset = 0,
                            count = read,
                            vad = vad,
                            onChunkReady = { chunk ->
                                if (abortFlag.get() || queue.trySend(chunk).isFailure) {
                                    chunk.fill(0f)
                                }
                            },
                        )
                    }
                    readBuffer.fill(0)
                }
                if (!abortFlag.get() && runGeneration.get() == gen) {
                    val tail = chunker.flushTail()
                    if (tail != null) {
                        if (abortFlag.get() || queue.trySend(tail).isFailure) {
                            tail.fill(0f)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                withContext(mainDispatcher) {
                    if (runGeneration.get() == gen && !closed) {
                        abortImmediately()
                        _state.update { it.copy(notice = VoiceNotice.MODEL_FAILED) }
                    }
                }
            } finally {
                readBuffer.fill(0)
                chunker.wipe()
                synchronized(engineLock) { runCatching { cachedVad?.reset() } }
                runCatching { stream.close() }
                queue.close()
            }
        }
    }

    private fun deliverSegment(chatId: String, segment: String) {
        val sink = liveSink
        if (sink == null || !sink(chatId, segment)) {
            onDeliverFallbackDraft(chatId, segment)
        }
    }

    private fun obtainVad(): VadDetector = synchronized(engineLock) {
        check(!closed) { "VoiceInputController is closed" }
        cachedVad ?: speechFactory.openVad().also { cachedVad = it }
    }

    private fun obtainTranscriber(): SpeechTranscriber = synchronized(engineLock) {
        check(!closed) { "VoiceInputController is closed" }
        cachedTranscriber ?: speechFactory.openTranscriber().also { cachedTranscriber = it }
    }

    private fun drainAndWipeQueue(queue: Channel<FloatArray>) {
        while (true) {
            val pending = queue.tryReceive().getOrNull() ?: break
            pending.fill(0f)
        }
    }

    private companion object {
        const val MAX_QUEUED_CHUNKS: Int = 16
    }
}
