package us.theworkmans.proseplow.llama

import android.content.Context
import us.theworkmans.proseplow.core.engine.GenerationGate
import us.theworkmans.proseplow.core.engine.NativeLlamaException
import us.theworkmans.proseplow.core.speech.SpeechCancelCheck
import us.theworkmans.proseplow.core.speech.SpeechEngineFactory
import us.theworkmans.proseplow.core.speech.SpeechSynthesizer
import us.theworkmans.proseplow.core.speech.SpeechTranscriber
import us.theworkmans.proseplow.core.speech.TtsEngineFactory
import us.theworkmans.proseplow.core.speech.VadDetector

/**
 * [SpeechEngineFactory] backed by the native `ggml` Silero VAD and Whisper `base.en` models
 * mapped directly from their uncompressed 16 KiB-aligned APK assets.
 */
internal class NativeSpeechFactory(
    private val context: Context,
    private val gate: GenerationGate,
    private val threadPlan: ThreadPlan = ThreadPlanner.plan(CpuSysfs().capacities(), Runtime.getRuntime().availableProcessors()),
) : SpeechEngineFactory {

    override val isAvailable: Boolean
        get() = ModelFiles.isSpeechPresent(context)

    override fun openVad(): VadDetector {
        NativeRuntime.start(context)
        val location = ModelFiles.locateSpeech(context, ModelFiles.SILERO_VAD_MODEL_ID)
            ?: throw NativeLlamaException(NativeLlamaException.LOAD_FAILED, "This build does not carry ${ModelFiles.SILERO_VAD_MODEL_ID}")
        val handle = ModelFiles.open(context, location) { fd, offset, length ->
            LlamaJni.vadOpenFd(fd, offset, length)
        }
        return NativeVadDetector(handle)
    }

    override fun openTranscriber(): SpeechTranscriber {
        NativeRuntime.start(context)
        val location = ModelFiles.locateSpeech(context, ModelFiles.WHISPER_MODEL_ID)
            ?: throw NativeLlamaException(NativeLlamaException.LOAD_FAILED, "This build does not carry ${ModelFiles.WHISPER_MODEL_ID}")
        val handle = ModelFiles.open(context, location) { fd, offset, length ->
            LlamaJni.whisperOpenFd(fd, offset, length)
        }
        val threads = threadPlan.pinnedCpus.size.takeIf { it >= 2 } ?: threadPlan.unpinnedThreads
        return NativeSpeechTranscriber(handle, threads.coerceIn(2, 6), gate)
    }
}

private class NativeVadDetector(handle: Long) : VadDetector {
    @Volatile
    private var handle: Long = handle

    @Synchronized
    override fun reset() {
        val h = handle
        if (h != 0L) LlamaJni.vadReset(h)
    }

    @Synchronized
    override fun processFrame(pcm512: FloatArray): Float {
        val h = handle
        if (h == 0L) throw NativeLlamaException(NativeLlamaException.INVALID_ARGUMENT, "VAD detector is closed")
        return LlamaJni.vadProcess(h, pcm512)
    }

    @Synchronized
    override fun close() {
        val h = handle
        if (h != 0L) {
            handle = 0L
            LlamaJni.vadClose(h)
        }
    }
}

private class NativeSpeechTranscriber(
    handle: Long,
    private val threads: Int,
    private val gate: GenerationGate,
) : SpeechTranscriber {
    @Volatile
    private var handle: Long = handle

    @Synchronized
    override fun transcribe(pcm16k: FloatArray, sampleCount: Int, cancelCheck: SpeechCancelCheck): String {
        val h = handle
        if (h == 0L) return ""
        gate.pass { cancelCheck.isCancelled() || Thread.currentThread().isInterrupted }
        if (cancelCheck.isCancelled() || Thread.currentThread().isInterrupted) return ""
        val utf8 = try {
            LlamaJni.whisperTranscribe(
                handle = h,
                pcm = pcm16k,
                sampleCount = sampleCount,
                threads = threads,
                cancelCheck = { cancelCheck.isCancelled() || Thread.currentThread().isInterrupted },
            )
        } catch (e: NativeLlamaException) {
            if (e.code == NativeLlamaException.LOAD_CANCELLED) return ""
            throw e
        }
        return try {
            String(utf8, Charsets.UTF_8)
        } finally {
            utf8.fill(0)
        }
    }

    @Synchronized
    override fun close() {
        val h = handle
        if (h != 0L) {
            handle = 0L
            LlamaJni.whisperClose(h)
        }
    }
}

/**
 * [TtsEngineFactory] backed by the native `ggml` Kokoro-82M English TTS model mapped directly from
 * its uncompressed 16 KiB-aligned APK asset (`assets/models/kokoro-82m.gguf.so`).
 */
internal class NativeTtsFactory(
    private val context: Context,
    private val gate: GenerationGate,
    private val threadPlan: ThreadPlan = ThreadPlanner.plan(CpuSysfs().capacities(), Runtime.getRuntime().availableProcessors()),
) : TtsEngineFactory {

    override val isAvailable: Boolean
        get() = ModelFiles.isTtsPresent(context)

    override fun openSynthesizer(): SpeechSynthesizer {
        NativeRuntime.start(context)
        val location = ModelFiles.locateSpeech(context, ModelFiles.KOKORO_MODEL_ID)
            ?: throw NativeLlamaException(NativeLlamaException.LOAD_FAILED, "This build does not carry ${ModelFiles.KOKORO_MODEL_ID}")
        val handle = ModelFiles.open(context, location) { fd, offset, length ->
            LlamaJni.ttsOpenFd(fd, offset, length)
        }
        val threads = threadPlan.pinnedCpus.size.takeIf { it >= 2 } ?: threadPlan.unpinnedThreads
        return NativeSpeechSynthesizer(handle, threads.coerceIn(2, 6), gate)
    }
}

private class NativeSpeechSynthesizer(
    handle: Long,
    private val threads: Int,
    private val gate: GenerationGate,
) : SpeechSynthesizer {
    @Volatile
    private var handle: Long = handle

    @Synchronized
    override fun synthesize(text: String, speed: Float, cancelCheck: SpeechCancelCheck): ShortArray {
        val h = handle
        if (h == 0L || text.isBlank()) return ShortArray(0)
        gate.pass { cancelCheck.isCancelled() || Thread.currentThread().isInterrupted }
        if (cancelCheck.isCancelled() || Thread.currentThread().isInterrupted) return ShortArray(0)
        val utf8 = text.toByteArray(Charsets.UTF_8)
        return try {
            LlamaJni.ttsSynthesize(
                handle = h,
                utf8 = utf8,
                speed = speed,
                threads = threads,
                cancelCheck = { cancelCheck.isCancelled() || Thread.currentThread().isInterrupted },
            )
        } catch (e: NativeLlamaException) {
            if (e.code == NativeLlamaException.LOAD_CANCELLED) ShortArray(0) else throw e
        } finally {
            utf8.fill(0)
        }
    }

    @Synchronized
    override fun close() {
        val h = handle
        if (h != 0L) {
            handle = 0L
            LlamaJni.ttsClose(h)
        }
    }
}
