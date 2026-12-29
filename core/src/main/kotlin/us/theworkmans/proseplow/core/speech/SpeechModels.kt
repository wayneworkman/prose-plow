package us.theworkmans.proseplow.core.speech

/**
 * Metadata of a bundled on-device speech model (`"purpose": "bundled-speech"` in
 * `models/manifest.json`), kept separate from [us.theworkmans.proseplow.core.model.ModelCatalog]
 * so speech models never appear in the chat model picker while still being tied to the manifest
 * and third-party notices by tests.
 */
data class SpeechModelSpec(
    val id: String,
    val sourceRepository: String,
    val licence: String,
)

/** The three speech models carried by full builds for offline English voice input and voice readout. */
object SpeechModels {
    val WHISPER_BASE_EN = SpeechModelSpec(
        id = "whisper-base.en",
        sourceRepository = "openai/whisper-base.en",
        licence = "MIT",
    )

    val SILERO_VAD = SpeechModelSpec(
        id = "silero-vad",
        sourceRepository = "onnx-community/silero-vad",
        licence = "MIT",
    )

    val KOKORO_82M = SpeechModelSpec(
        id = "kokoro-82m",
        sourceRepository = "hexgrad/Kokoro-82M",
        licence = "Apache-2.0",
    )

    val all: List<SpeechModelSpec> = listOf(WHISPER_BASE_EN, SILERO_VAD, KOKORO_82M)

    fun find(id: String): SpeechModelSpec? = all.firstOrNull { it.id == id }
}
