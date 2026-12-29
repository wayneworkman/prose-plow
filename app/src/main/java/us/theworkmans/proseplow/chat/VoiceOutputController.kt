package us.theworkmans.proseplow.chat

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.SystemClock
import androidx.core.content.ContextCompat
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
import us.theworkmans.proseplow.core.speech.ProseSpeechCleaner
import us.theworkmans.proseplow.core.speech.SpeechSynthesizer
import us.theworkmans.proseplow.core.speech.TTS_SAMPLE_RATE_HZ
import us.theworkmans.proseplow.core.speech.TtsEngineFactory
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * One open 24 kHz mono 16-bit PCM audio output stream.
 *
 * Audio samples exist solely in caller-supplied in-memory buffers, never touch disk, and never
 * publish a system media session or lock-screen transport control.
 */
interface AudioPlaybackStream : AutoCloseable {
    /**
     * Writes [count] signed 16-bit PCM samples starting at [offset] at 24 kHz mono.
     * Returns the number of samples written, `0` when stopped, or a negative value on error.
     */
    fun writeBlocking(pcm16Bit: ShortArray, offset: Int, count: Int): Int

    /** Waits briefly for buffered hardware frames to finish playing at the natural end of readout. */
    fun drainGracefully()

    /** Immediately pauses and flushes the hardware output buffer so no further sample is heard. */
    fun stopAndFlushImmediately()

    override fun close()
}

/**
 * Factory opening a 24 kHz mono 16-bit speech playback stream on an explicit `"Read message aloud"`
 * tap, invoking [onBecomingNoisy] immediately if wired headphones or Bluetooth audio disconnect.
 */
fun interface AudioPlaybackSink {
    @Throws(IOException::class)
    fun open24kHzMono(onBecomingNoisy: () -> Unit): AudioPlaybackStream

    object Unavailable : AudioPlaybackSink {
        override fun open24kHzMono(onBecomingNoisy: () -> Unit): AudioPlaybackStream =
            throw IOException("Audio playback unavailable")
    }
}

/**
 * The single class in the app that touches Android's [AudioTrack] and
 * [AudioManager.ACTION_AUDIO_BECOMING_NOISY]. Opened only upon an explicit `"Read message aloud"`
 * tap, registered for sudden headphone/Bluetooth disconnect only while playing, and paused, flushed
 * and released immediately when stopped or interrupted. Never creates a system media session.
 */
class AndroidAudioPlaybackSink(context: Context) : AudioPlaybackSink {
    private val appContext = context.applicationContext

    override fun open24kHzMono(onBecomingNoisy: () -> Unit): AudioPlaybackStream {
        val minBytes = AudioTrack.getMinBufferSize(
            TTS_SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBytes <= 0) {
            throw IOException("AudioTrack reported unsupported 24 kHz mono configuration ($minBytes)")
        }
        val bufferBytes = maxOf(minBytes * 2, WRITE_SLICE_SAMPLES * 2 * 4)
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(TTS_SAMPLE_RATE_HZ)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()
        val track = try {
            AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufferBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (e: RuntimeException) {
            throw IOException("AudioTrack initialisation threw ${e.javaClass.simpleName}", e)
        }
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            runCatching { track.release() }
            throw IOException("AudioTrack failed to initialise")
        }

        val stopped = AtomicBoolean(false)
        val closed = AtomicBoolean(false)
        val receiverRegistered = AtomicBoolean(false)
        var totalFramesWritten = 0L

        val noisyReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                    if (stopped.compareAndSet(false, true)) {
                        runCatching {
                            track.pause()
                            track.flush()
                            track.stop()
                        }
                    }
                    onBecomingNoisy()
                }
            }
        }

        fun unregisterNoisyReceiver() {
            if (receiverRegistered.compareAndSet(true, false)) {
                runCatching { appContext.unregisterReceiver(noisyReceiver) }
            }
        }

        try {
            ContextCompat.registerReceiver(
                appContext,
                noisyReceiver,
                IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            receiverRegistered.set(true)
            track.play()
        } catch (e: RuntimeException) {
            unregisterNoisyReceiver()
            runCatching { track.release() }
            throw IOException("AudioTrack failed to start playback", e)
        }

        return object : AudioPlaybackStream {
            override fun writeBlocking(pcm16Bit: ShortArray, offset: Int, count: Int): Int {
                if (stopped.get() || closed.get() || count <= 0) return 0
                return try {
                    val written = track.write(pcm16Bit, offset, count, AudioTrack.WRITE_BLOCKING)
                    if (written > 0) {
                        totalFramesWritten += written.toLong()
                    }
                    if (stopped.get()) 0 else written
                } catch (_: RuntimeException) {
                    if (stopped.get() || closed.get()) 0 else AudioTrack.ERROR_INVALID_OPERATION
                }
            }

            override fun drainGracefully() {
                if (stopped.get() || closed.get() || totalFramesWritten <= 0L) return
                val maxWaitMs = ((bufferBytes / 2) * 1000L / TTS_SAMPLE_RATE_HZ) + 120L
                val deadline = SystemClock.elapsedRealtime() + maxWaitMs.coerceAtMost(1_500L)
                while (!stopped.get() && !closed.get() && SystemClock.elapsedRealtime() < deadline) {
                    val head = runCatching { track.playbackHeadPosition.toLong() and 0xFFFF_FFFFL }.getOrDefault(totalFramesWritten)
                    if (head >= totalFramesWritten) break
                    try {
                        Thread.sleep(15L)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                }
            }

            override fun stopAndFlushImmediately() {
                unregisterNoisyReceiver()
                if (!stopped.compareAndSet(false, true)) return
                runCatching {
                    if (track.playState == AudioTrack.PLAYSTATE_PLAYING || track.playState == AudioTrack.PLAYSTATE_PAUSED) {
                        track.pause()
                        track.flush()
                        track.stop()
                    }
                }
            }

            override fun close() {
                stopAndFlushImmediately()
                if (!closed.compareAndSet(false, true)) return
                runCatching { track.release() }
            }
        }
    }

    companion object {
        /** 50 ms write slice at 24 kHz so Stop and headphone-unplug mute react immediately. */
        const val WRITE_SLICE_SAMPLES: Int = TTS_SAMPLE_RATE_HZ / 20
    }
}

/** Live phase of on-device English text-to-voice readout. */
sealed interface VoiceOutputPhase {
    data object Idle : VoiceOutputPhase
    data class Speaking(val chatId: String, val messageId: String) : VoiceOutputPhase
}

/** User-facing failure notice emitted by [VoiceOutputController]. */
enum class VoiceOutputNotice {
    PLAYBACK_FAILED,
}

/** Immutable UI snapshot of [VoiceOutputController]. */
data class VoiceOutputUiState(
    val available: Boolean = false,
    val phase: VoiceOutputPhase = VoiceOutputPhase.Idle,
    val notice: VoiceOutputNotice? = null,
) {
    val isActive: Boolean
        get() = phase !is VoiceOutputPhase.Idle

    fun activeMessageIdIn(chatId: String): String? =
        (phase as? VoiceOutputPhase.Speaking)?.takeIf { it.chatId == chatId }?.messageId
}

/**
 * Session-scoped coordinator for user-initiated English voice readout of assistant replies.
 *
 * Enforces:
 * - Never auto-speaks; starts solely on an explicit `"Read message aloud"` tap.
 * - Sentence-by-sentence pipelined synthesis and 24 kHz [AudioTrack] playback so Sentence 1 begins
 *   playing promptly while Sentence 2 synthesises ahead.
 * - Mutual exclusion with microphone dictation ([onBeforeSpeak] aborts active voice input before
 *   speaking, and tapping the microphone calls [stopImmediately]).
 * - Instant mute, hardware buffer flush, native synthesis cancellation, and `0`-overwriting of all
 *   queued and active PCM buffers on `"Stop reading"`, headphone/Bluetooth unplug
 *   (`ACTION_AUDIO_BECOMING_NOISY`), switching messages or chats, editing/regenerating/deleting,
 *   leaving the chat screen, backgrounding (`leftScreen`), screen-off (`ACTION_SCREEN_OFF`), or
 *   session lock (`close`).
 */
class VoiceOutputController(
    private val ttsFactory: TtsEngineFactory,
    private val audioSink: AudioPlaybackSink,
    private val onBeforeSpeak: () -> Unit = {},
    private val onWatchScreenOff: ((() -> Unit)?) -> Unit = {},
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val synthDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val playbackDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
    private val _state = MutableStateFlow(VoiceOutputUiState(available = ttsFactory.isAvailable))
    val state: StateFlow<VoiceOutputUiState> = _state.asStateFlow()

    private val runGeneration = AtomicLong(0L)
    private var activeChatId: String? = null
    private var activeStream: AudioPlaybackStream? = null
    private var activeAbortFlag: AtomicBoolean? = null
    private var activePcmQueue: Channel<ShortArray>? = null
    private var synthJob: Job? = null
    private var playJob: Job? = null

    private val engineLock = Any()
    private var cachedSynthesizer: SpeechSynthesizer? = null
    private var closed = false

    /** Notifies the controller which chat is currently open; switching chats stops readout at once. */
    fun onActiveChatChanged(chatId: String) {
        if (activeChatId == chatId) return
        val previous = activeChatId
        activeChatId = chatId
        if (previous != null && previous != chatId) {
            stopImmediately()
        }
    }

    /** Stops readout if [chatId] is deleted while being read. */
    fun onChatDeleted(chatId: String) {
        val phase = _state.value.phase
        if (phase is VoiceOutputPhase.Speaking && phase.chatId == chatId) {
            stopImmediately()
        }
    }

    /**
     * Toggles readout for the finished assistant message [messageId] in [chatId].
     * Tapping `"Stop reading"` on the active message stops immediately; tapping `"Read message
     * aloud"` on another message stops any prior readout or voice input and starts reading the new
     * message from its first sentence.
     */
    fun toggleReadAloud(chatId: String, messageId: String, rawMessageText: String) {
        if (closed || !ttsFactory.isAvailable) return
        activeChatId = chatId

        val current = _state.value.phase
        if (current is VoiceOutputPhase.Speaking && current.chatId == chatId && current.messageId == messageId) {
            stopImmediately()
            return
        }

        onBeforeSpeak()
        stopImmediately()

        val sentences = ProseSpeechCleaner.segmentSentences(rawMessageText)
        if (sentences.isEmpty()) return

        val gen = runGeneration.incrementAndGet()
        val abortFlag = AtomicBoolean(false)

        val stream = try {
            audioSink.open24kHzMono(onBecomingNoisy = ::stopImmediately)
        } catch (_: IOException) {
            _state.update { it.copy(phase = VoiceOutputPhase.Idle, notice = VoiceOutputNotice.PLAYBACK_FAILED) }
            return
        }

        activeStream = stream
        activeAbortFlag = abortFlag
        val pcmQueue = Channel<ShortArray>(capacity = 1)
        activePcmQueue = pcmQueue

        onWatchScreenOff { stopImmediately() }
        _state.update {
            it.copy(
                phase = VoiceOutputPhase.Speaking(chatId = chatId, messageId = messageId),
                notice = null,
            )
        }

        synthJob = scope.launch(synthDispatcher) {
            try {
                val synthesizer = obtainSynthesizer()
                for ((index, sentence) in sentences.withIndex()) {
                    if (abortFlag.get() || runGeneration.get() != gen) break
                    val pcm = synthesizer.synthesize(
                        text = sentence,
                        speed = 1.0f,
                        cancelCheck = { abortFlag.get() || runGeneration.get() != gen },
                    )
                    if (pcm.isEmpty()) continue
                    if (abortFlag.get() || runGeneration.get() != gen) {
                        pcm.fill(0)
                        break
                    }
                    val packet = if (index + 1 < sentences.size) {
                        val withPause = ShortArray(pcm.size + INTER_SENTENCE_PAUSE_SAMPLES)
                        pcm.copyInto(withPause)
                        pcm.fill(0)
                        withPause
                    } else {
                        pcm
                    }
                    try {
                        pcmQueue.send(packet)
                    } catch (e: Throwable) {
                        packet.fill(0)
                        throw e
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                withContext(mainDispatcher) {
                    if (runGeneration.get() == gen && !closed) {
                        stopImmediately()
                        _state.update { it.copy(notice = VoiceOutputNotice.PLAYBACK_FAILED) }
                    }
                }
            } finally {
                pcmQueue.close()
            }
        }

        playJob = scope.launch(playbackDispatcher) {
            var completedAll = false
            try {
                var hadFailure = false
                for (pcm in pcmQueue) {
                    try {
                        var offset = 0
                        while (offset < pcm.size && !abortFlag.get() && runGeneration.get() == gen) {
                            val slice = minOf(AndroidAudioPlaybackSink.WRITE_SLICE_SAMPLES, pcm.size - offset)
                            val written = stream.writeBlocking(pcm, offset, slice)
                            if (written < 0) {
                                hadFailure = true
                                break
                            }
                            if (written == 0) break
                            offset += written
                        }
                        if (hadFailure) break
                    } finally {
                        pcm.fill(0)
                    }
                }
                if (hadFailure && !abortFlag.get() && runGeneration.get() == gen) {
                    withContext(mainDispatcher) {
                        if (runGeneration.get() == gen && !closed) {
                            stopImmediately()
                            _state.update { it.copy(notice = VoiceOutputNotice.PLAYBACK_FAILED) }
                        }
                    }
                } else if (!abortFlag.get() && runGeneration.get() == gen) {
                    completedAll = true
                    stream.drainGracefully()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                withContext(mainDispatcher) {
                    if (runGeneration.get() == gen && !closed) {
                        stopImmediately()
                        _state.update { it.copy(notice = VoiceOutputNotice.PLAYBACK_FAILED) }
                    }
                }
            } finally {
                if (!completedAll) {
                    runCatching { stream.stopAndFlushImmediately() }
                }
                runCatching { stream.close() }
                drainAndWipeQueue(pcmQueue)
                withContext(mainDispatcher) {
                    if (runGeneration.get() == gen && !closed) {
                        onWatchScreenOff(null)
                        activeStream = null
                        activeAbortFlag = null
                        activePcmQueue = null
                        _state.update { it.copy(phase = VoiceOutputPhase.Idle) }
                    }
                }
            }
        }
    }

    fun noticeShown() {
        _state.update { it.copy(notice = null) }
    }

    /**
     * Immediately pauses, flushes and closes [AudioTrack], cancels any in-flight Kokoro synthesis,
     * and overwrites all queued and active PCM buffers with zeros.
     */
    fun stopImmediately() {
        runGeneration.incrementAndGet()
        activeAbortFlag?.set(true)
        activeAbortFlag = null

        val stream = activeStream
        activeStream = null
        runCatching { stream?.stopAndFlushImmediately() }
        runCatching { stream?.close() }

        val queue = activePcmQueue
        activePcmQueue = null
        if (queue != null) {
            queue.close()
            drainAndWipeQueue(queue)
        }

        synthJob?.cancel()
        synthJob = null
        playJob?.cancel()
        playJob = null

        onWatchScreenOff(null)
        if (!closed) {
            _state.update { it.copy(phase = VoiceOutputPhase.Idle) }
        }
    }

    /** Stops playback, wipes buffers, releases the native Kokoro handle, and ends the scope. */
    fun close() {
        if (closed) return
        closed = true
        stopImmediately()
        scope.cancel()
        synchronized(engineLock) {
            runCatching { cachedSynthesizer?.close() }
            cachedSynthesizer = null
        }
    }

    private fun obtainSynthesizer(): SpeechSynthesizer = synchronized(engineLock) {
        check(!closed) { "VoiceOutputController is closed" }
        cachedSynthesizer ?: ttsFactory.openSynthesizer().also { cachedSynthesizer = it }
    }

    private fun drainAndWipeQueue(queue: Channel<ShortArray>) {
        while (true) {
            val pending = queue.tryReceive().getOrNull() ?: break
            pending.fill(0)
        }
    }

    private companion object {
        /** 140 ms natural pause between spoken sentences at 24 kHz. */
        const val INTER_SENTENCE_PAUSE_SAMPLES: Int = (TTS_SAMPLE_RATE_HZ * 14) / 100
    }
}
