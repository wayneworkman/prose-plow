package us.theworkmans.proseplow.core.speech

/**
 * Callback polled during a speech transcription so stopping voice input, switching chats or
 * locking the app abandons an in-flight Whisper computation within milliseconds.
 */
fun interface SpeechCancelCheck {
    fun isCancelled(): Boolean
}

/**
 * Stateful 16 kHz mono voice activity detector evaluating 512-sample (32 ms) float32 frames in
 * `[-1, 1]` and returning a speech probability in `[0, 1]`.
 */
interface VadDetector : AutoCloseable {
    fun reset()
    fun processFrame(pcm512: FloatArray): Float
    override fun close()
}

/**
 * Offline English speech-to-text transcriber accepting 16 kHz mono float32 PCM samples in
 * `[-1, 1]` (up to 30 seconds, 480,000 samples) and returning trimmed UTF-8 English text.
 */
interface SpeechTranscriber : AutoCloseable {
    fun transcribe(
        pcm16k: FloatArray,
        sampleCount: Int = pcm16k.size,
        cancelCheck: SpeechCancelCheck = SpeechCancelCheck { false },
    ): String

    override fun close()
}

/**
 * Factory opening the bundled Silero VAD and Whisper `base.en` models when carried by the build.
 */
interface SpeechEngineFactory {
    /** True when both bundled speech GGUF assets are present in this build. */
    val isAvailable: Boolean

    fun openVad(): VadDetector

    fun openTranscriber(): SpeechTranscriber

    object Unavailable : SpeechEngineFactory {
        override val isAvailable: Boolean = false
        override fun openVad(): VadDetector = error("Speech models are not bundled in this build")
        override fun openTranscriber(): SpeechTranscriber = error("Speech models are not bundled in this build")
    }
}

/** Native Kokoro-82M synthesis sample rate in Hz (24 kHz mono). */
const val TTS_SAMPLE_RATE_HZ: Int = 24_000

/**
 * Offline English text-to-speech synthesiser converting cleaned English prose into 24 kHz mono
 * signed 16-bit PCM samples. Implementations overwrite temporary native buffers with zeros before
 * returning and on [close].
 */
interface SpeechSynthesizer : AutoCloseable {
    fun synthesize(
        text: String,
        speed: Float = 1.0f,
        cancelCheck: SpeechCancelCheck = SpeechCancelCheck { false },
    ): ShortArray

    override fun close()
}

/**
 * Factory opening the bundled Kokoro-82M English TTS model when carried by the build.
 */
interface TtsEngineFactory {
    /** True when `assets/models/kokoro-82m.gguf.so` is present in this build. */
    val isAvailable: Boolean

    fun openSynthesizer(): SpeechSynthesizer

    object Unavailable : TtsEngineFactory {
        override val isAvailable: Boolean = false
        override fun openSynthesizer(): SpeechSynthesizer = error("TTS model is not bundled in this build")
    }
}
