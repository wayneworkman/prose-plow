package us.theworkmans.proseplow.llama

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.os.ParcelFileDescriptor
import us.theworkmans.proseplow.core.engine.NativeLlamaException
import us.theworkmans.proseplow.core.model.ModelCatalog
import us.theworkmans.proseplow.core.model.ModelSpec
import us.theworkmans.proseplow.core.speech.SpeechModelSpec
import us.theworkmans.proseplow.core.speech.SpeechModels
import java.io.File
import java.io.IOException

/** Where the file of a model is. */
internal sealed interface ModelLocation {

    /** An asset of the APK, stored without compression: `assets/[path]`. */
    data class Asset(val path: String) : ModelLocation

    /**
     * A file in private storage. [ModelFiles.locate] never returns one, so no build of the app
     * opens such a file: only this module's device tests do, through a locator of their own
     * that they hand to [LlamaFactory].
     */
    data class PrivateFile(val file: File) : ModelLocation
}

/**
 * Finds the model files of this build.
 *
 * A model is an asset named `models/<ggufFileName>.so`, put there by the build
 * (`package<Variant>Models` in this module's build file) from a conversion whose hash the
 * repository pins. The `.so` suffix is there for the packaging tools: they align uncompressed
 * entries of that name to a page, which lets the model be mapped straight out of the APK. Which
 * models a build carries is the builder's choice, so nothing here assumes that any is present.
 *
 * Invariant: no model is ever copied. It is handed to native code as an open descriptor with
 * the offset and length of its bytes, wherever those bytes are.
 */
internal object ModelFiles {

    /** The directory of the model assets. The build file of this module writes the same name. */
    const val ASSET_DIRECTORY: String = "models"

    /** Manifest ids of the three bundled speech models (`"purpose": "bundled-speech"`). */
    const val WHISPER_MODEL_ID: String = "whisper-base.en"
    const val SILERO_VAD_MODEL_ID: String = "silero-vad"
    const val KOKORO_MODEL_ID: String = "kokoro-82m"

    /** All bundled speech model ids, tied to `models/manifest.json` by `BundledModelNamesTest`. */
    fun speechModelIds(): List<String> = listOf(WHISPER_MODEL_ID, SILERO_VAD_MODEL_ID, KOKORO_MODEL_ID)

    /** The asset path of a bundled speech model [id], relative to the assets directory. */
    fun speechAssetPath(id: String): String = "$ASSET_DIRECTORY/$id.gguf.so"

    /** The asset of [model], relative to the assets directory. */
    fun assetPath(model: ModelSpec): String = "$ASSET_DIRECTORY/${model.ggufFileName}.so"

    /**
     * Where the speech model [id] (`whisper-base.en` or `silero-vad`) is in this APK, or null
     * when this build omitted it (`-Pproseplow.models=none`).
     */
    fun locateSpeech(context: Context, id: String): ModelLocation? {
        val bundled = try {
            context.assets.list(ASSET_DIRECTORY)
        } catch (_: IOException) {
            null
        }
        return if (bundled != null && "$id.gguf.so" in bundled) ModelLocation.Asset(speechAssetPath(id)) else null
    }

    /** True when both bundled voice-input models (Whisper `base.en` and Silero VAD) are present in the APK. */
    fun isSpeechPresent(context: Context): Boolean {
        val bundled = try {
            context.assets.list(ASSET_DIRECTORY)
        } catch (_: IOException) {
            null
        } ?: return false
        return "$WHISPER_MODEL_ID.gguf.so" in bundled && "$SILERO_VAD_MODEL_ID.gguf.so" in bundled
    }

    /** True when the bundled Kokoro-82M English TTS model (`kokoro-82m.gguf.so`) is present in the APK. */
    fun isTtsPresent(context: Context): Boolean = locateSpeech(context, KOKORO_MODEL_ID) != null

    /** The bundled speech models whose GGUF assets are actually carried by this APK, in [SpeechModels.all] order. */
    fun presentSpeechModels(context: Context): List<SpeechModelSpec> {
        val bundled = try {
            context.assets.list(ASSET_DIRECTORY)
        } catch (_: IOException) {
            null
        } ?: return emptyList()
        return SpeechModels.all.filter { "${it.id}.gguf.so" in bundled }
    }

    /**
     * Where [model] is, or null when this build does not have it: the asset of the APK and
     * nothing else, in every build type alike, so that a debug build runs exactly the models a
     * release build of the same sources runs.
     */
    fun locate(context: Context, model: ModelSpec): ModelLocation? {
        val bundled = try {
            context.assets.list(ASSET_DIRECTORY)
        } catch (_: IOException) {
            null
        }
        return if (bundled != null && "${model.ggufFileName}.so" in bundled) ModelLocation.Asset(assetPath(model)) else null
    }

    /**
     * The models this installation offers: those of [ModelCatalog.offered], the bundled models
     * whose files this build has, in catalogue order. A model that is not bundled is left out
     * even when [locate] finds its file; a factory still opens it when asked for it directly,
     * as the device tests do.
     */
    fun present(context: Context): List<ModelSpec> = ModelCatalog.offered { locate(context, it) != null }

    /** The length of [model]'s asset, or null when this build does not carry it or it cannot be opened as a file. */
    fun packagedLength(context: Context, model: ModelSpec): Long? {
        val location = locate(context, model) as? ModelLocation.Asset ?: return null
        return try {
            context.assets.openFd(location.path).use { it.length }
        } catch (_: IOException) {
            null
        }
    }

    /**
     * Opens [location] and passes the descriptor with the offset and length of the model's bytes
     * to [use]; the descriptor is closed when [use] returns.
     *
     * @throws NativeLlamaException with [NativeLlamaException.LOAD_FAILED] when the file cannot
     *   be opened as a descriptor, which for an asset means that it is missing or was compressed
     *   by the build.
     */
    fun <T> open(context: Context, location: ModelLocation, use: (fd: Int, offset: Long, length: Long) -> T): T = when (location) {
        is ModelLocation.Asset -> {
            val descriptor: AssetFileDescriptor = try {
                context.assets.openFd(location.path)
            } catch (_: IOException) {
                throw NativeLlamaException(
                    NativeLlamaException.LOAD_FAILED,
                    "The asset ${location.path} cannot be opened as a file: it is missing, or the build compressed it",
                )
            }
            descriptor.use { use(it.parcelFileDescriptor.fd, it.startOffset, it.length) }
        }
        is ModelLocation.PrivateFile -> {
            val descriptor = try {
                ParcelFileDescriptor.open(location.file, ParcelFileDescriptor.MODE_READ_ONLY)
            } catch (_: IOException) {
                throw NativeLlamaException(NativeLlamaException.LOAD_FAILED, "The file ${location.file.name} cannot be opened")
            }
            descriptor.use { use(it.fd, 0L, it.statSize.takeIf { size -> size >= 0L } ?: location.file.length()) }
        }
    }
}
