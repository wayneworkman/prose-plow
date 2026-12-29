package us.theworkmans.proseplow.core.speech

/**
 * Appends transcribed speech segments to an existing chat draft or message edit buffer without
 * jamming words against prior text or punctuation.
 */
object VoiceDraftAppender {

    /**
     * Appends [transcribedSegment] to [existingDraft], inserting a single ASCII space whenever
     * [existingDraft] is non-empty and does not already end in whitespace (covering trailing
     * full stops, question marks, exclamation marks, commas, colons, semicolons, quotes,
     * brackets, letters and digits alike).
     */
    fun appendSegment(existingDraft: String, transcribedSegment: String): String {
        val cleaned = transcribedSegment.trim()
        if (cleaned.isEmpty()) return existingDraft
        if (existingDraft.isEmpty()) return cleaned
        return if (existingDraft.last().isWhitespace()) {
            existingDraft + cleaned
        } else {
            "$existingDraft $cleaned"
        }
    }
}

/**
 * Zeroable 16 kHz mono speech chunker driven by frame-by-frame Silero VAD probabilities.
 *
 * Collects 512-sample (32 ms) frames into a bounded in-memory buffer (at most 28 seconds,
 * 448,000 samples), keeps a short 256 ms pre-roll ring buffer so initial consonants before VAD
 * onset are preserved, emits completed sentence chunks after ~0.8 s (25 frames) of post-speech
 * silence (or when continuous speech reaches the 28 s ceiling), flushes any remaining spoken
 * tail when the user stops recording, and overwrites every consumed or discarded PCM sample
 * buffer with zeros immediately.
 */
class VadChunker(
    private val speechStartProb: Float = DEFAULT_SPEECH_START_PROB,
    private val speechContinueProb: Float = DEFAULT_SPEECH_CONTINUE_PROB,
    private val preRollFrames: Int = DEFAULT_PRE_ROLL_FRAMES,
    private val pauseFramesToEmit: Int = DEFAULT_PAUSE_FRAMES,
    private val minSpeechFrames: Int = DEFAULT_MIN_SPEECH_FRAMES,
    private val maxChunkFrames: Int = DEFAULT_MAX_CHUNK_FRAMES,
) {
    init {
        require(preRollFrames in 0..32) { "preRollFrames out of range" }
        require(pauseFramesToEmit >= 1) { "pauseFramesToEmit must be positive" }
        require(minSpeechFrames >= 1) { "minSpeechFrames must be positive" }
        require(maxChunkFrames in minSpeechFrames..MAX_WHISPER_FRAMES) { "maxChunkFrames out of Whisper 30 s window" }
    }

    private val partialFrame = FloatArray(FRAME_SAMPLES)
    private var partialLen = 0

    private val preRoll = FloatArray(preRollFrames * FRAME_SAMPLES)
    private var preRollWriteFrame = 0
    private var preRollCountFrames = 0

    private val chunkBuffer = FloatArray(maxChunkFrames * FRAME_SAMPLES)
    private var chunkFrames = 0

    private var inSpeech = false
    private var voicedFramesInChunk = 0
    private var trailingSilenceFrames = 0

    /**
     * Feeds [count] 16-bit signed mono 16 kHz PCM samples from [pcm16Bit] (starting at [offset]),
     * scoring each complete 512-sample frame with [vad] and calling [onChunkReady] whenever a
     * sentence pause (~0.8 s) or the 28 s chunk ceiling is reached.
     *
     * The [FloatArray] passed to [onChunkReady] is a dedicated exact-sized copy that the
     * receiver must wipe (`fill(0f)`) once transcribed; this chunker wipes its own internal
     * ring and accumulation buffers before invoking [onChunkReady].
     */
    fun acceptPcm16(
        pcm16Bit: ShortArray,
        offset: Int = 0,
        count: Int = pcm16Bit.size - offset,
        vad: VadDetector,
        onChunkReady: (FloatArray) -> Unit,
    ) {
        require(offset >= 0 && count >= 0 && offset + count <= pcm16Bit.size) { "PCM slice out of bounds" }
        var idx = offset
        val end = offset + count
        val frameScratch = FloatArray(FRAME_SAMPLES)
        try {
            while (idx < end) {
                val space = FRAME_SAMPLES - partialLen
                val take = minOf(space, end - idx)
                for (i in 0 until take) {
                    partialFrame[partialLen + i] = pcm16Bit[idx + i] * PCM16_TO_FLOAT
                }
                partialLen += take
                idx += take
                if (partialLen == FRAME_SAMPLES) {
                    partialFrame.copyInto(frameScratch, 0, 0, FRAME_SAMPLES)
                    partialFrame.fill(0f)
                    partialLen = 0
                    processFrame(frameScratch, vad.processFrame(frameScratch), onChunkReady)
                }
            }
        } finally {
            frameScratch.fill(0f)
        }
    }

    /**
     * Feeds one already-converted 512-sample float32 frame in `[-1, 1]` with its VAD speech
     * probability [speechProb].
     */
    fun acceptFloatFrame(
        frame512: FloatArray,
        speechProb: Float,
        onChunkReady: (FloatArray) -> Unit,
    ) {
        require(frame512.size == FRAME_SAMPLES) { "frame512 must hold $FRAME_SAMPLES samples" }
        processFrame(frame512, speechProb, onChunkReady)
    }

    /**
     * Flushes any spoken audio remaining when the user stops voice input, then zeroes every
     * internal buffer. Returns null when no speech met [minSpeechFrames].
     */
    fun flushTail(): FloatArray? {
        try {
            if (!inSpeech || voicedFramesInChunk < minSpeechFrames || chunkFrames == 0) {
                return null
            }
            // Trim excess trailing silence beyond ~0.25 s (8 frames) so the tail stays crisp.
            val excessSilence = (trailingSilenceFrames - TAIL_KEEP_SILENCE_FRAMES).coerceAtLeast(0)
            val keepFrames = (chunkFrames - excessSilence).coerceAtLeast(1)
            var totalSamples = keepFrames * FRAME_SAMPLES
            if (partialLen > 0 && trailingSilenceFrames == 0 && totalSamples + partialLen <= MAX_WHISPER_SAMPLES) {
                val out = FloatArray(totalSamples + partialLen)
                chunkBuffer.copyInto(out, 0, 0, totalSamples)
                partialFrame.copyInto(out, totalSamples, 0, partialLen)
                return out
            }
            totalSamples = totalSamples.coerceAtMost(chunkFrames * FRAME_SAMPLES)
            return chunkBuffer.copyOfRange(0, totalSamples)
        } finally {
            wipe()
        }
    }

    /** Immediately zeroes all internal audio buffers and resets segmentation state. */
    fun wipe() {
        partialFrame.fill(0f)
        partialLen = 0
        preRoll.fill(0f)
        preRollWriteFrame = 0
        preRollCountFrames = 0
        if (chunkFrames > 0) {
            chunkBuffer.fill(0f, 0, chunkFrames * FRAME_SAMPLES)
        } else {
            chunkBuffer.fill(0f)
        }
        chunkFrames = 0
        inSpeech = false
        voicedFramesInChunk = 0
        trailingSilenceFrames = 0
    }

    private fun processFrame(
        frame512: FloatArray,
        speechProb: Float,
        onChunkReady: (FloatArray) -> Unit,
    ) {
        if (!inSpeech) {
            if (speechProb >= speechStartProb) {
                inSpeech = true
                voicedFramesInChunk = 1
                trailingSilenceFrames = 0
                copyPreRollIntoChunk()
                appendFrameToChunk(frame512)
                clearPreRoll()
                if (chunkFrames >= maxChunkFrames) {
                    emitCurrentChunk(keepFrames = chunkFrames, onChunkReady = onChunkReady)
                }
            } else {
                pushPreRoll(frame512)
            }
            return
        }

        appendFrameToChunk(frame512)
        if (speechProb >= speechContinueProb) {
            voicedFramesInChunk++
            trailingSilenceFrames = 0
        } else {
            trailingSilenceFrames++
        }

        if (trailingSilenceFrames >= pauseFramesToEmit) {
            if (voicedFramesInChunk >= minSpeechFrames) {
                val excessSilence = (trailingSilenceFrames - TAIL_KEEP_SILENCE_FRAMES).coerceAtLeast(0)
                val keepFrames = (chunkFrames - excessSilence).coerceAtLeast(1)
                emitCurrentChunk(keepFrames = keepFrames, onChunkReady = onChunkReady)
            } else {
                resetActiveChunkOnly()
            }
        } else if (chunkFrames >= maxChunkFrames) {
            if (voicedFramesInChunk >= minSpeechFrames) {
                emitCurrentChunk(keepFrames = chunkFrames, onChunkReady = onChunkReady)
            } else {
                resetActiveChunkOnly()
            }
        }
    }

    private fun pushPreRoll(frame512: FloatArray) {
        if (preRollFrames == 0) return
        val dstOffset = preRollWriteFrame * FRAME_SAMPLES
        frame512.copyInto(preRoll, dstOffset, 0, FRAME_SAMPLES)
        preRollWriteFrame = (preRollWriteFrame + 1) % preRollFrames
        if (preRollCountFrames < preRollFrames) {
            preRollCountFrames++
        }
    }

    private fun copyPreRollIntoChunk() {
        if (preRollCountFrames == 0 || preRollFrames == 0) return
        val oldest = if (preRollCountFrames == preRollFrames) preRollWriteFrame else 0
        for (i in 0 until preRollCountFrames) {
            if (chunkFrames >= maxChunkFrames) break
            val slot = (oldest + i) % preRollFrames
            preRoll.copyInto(
                destination = chunkBuffer,
                destinationOffset = chunkFrames * FRAME_SAMPLES,
                startIndex = slot * FRAME_SAMPLES,
                endIndex = (slot + 1) * FRAME_SAMPLES,
            )
            chunkFrames++
        }
    }

    private fun clearPreRoll() {
        if (preRollFrames > 0) {
            preRoll.fill(0f)
        }
        preRollWriteFrame = 0
        preRollCountFrames = 0
    }

    private fun appendFrameToChunk(frame512: FloatArray) {
        if (chunkFrames >= maxChunkFrames) return
        frame512.copyInto(chunkBuffer, chunkFrames * FRAME_SAMPLES, 0, FRAME_SAMPLES)
        chunkFrames++
    }

    private fun emitCurrentChunk(keepFrames: Int, onChunkReady: (FloatArray) -> Unit) {
        val sampleCount = (keepFrames.coerceIn(1, chunkFrames)) * FRAME_SAMPLES
        val emitted = chunkBuffer.copyOfRange(0, sampleCount)
        resetActiveChunkOnly()
        onChunkReady(emitted)
    }

    private fun resetActiveChunkOnly() {
        if (chunkFrames > 0) {
            chunkBuffer.fill(0f, 0, chunkFrames * FRAME_SAMPLES)
        }
        chunkFrames = 0
        inSpeech = false
        voicedFramesInChunk = 0
        trailingSilenceFrames = 0
    }

    companion object {
        const val SAMPLE_RATE: Int = 16000
        const val FRAME_SAMPLES: Int = 512
        const val MAX_WHISPER_SAMPLES: Int = 30 * SAMPLE_RATE
        const val MAX_WHISPER_FRAMES: Int = MAX_WHISPER_SAMPLES / FRAME_SAMPLES

        const val DEFAULT_SPEECH_START_PROB: Float = 0.50f
        const val DEFAULT_SPEECH_CONTINUE_PROB: Float = 0.35f
        const val DEFAULT_PRE_ROLL_FRAMES: Int = 8       // 256 ms pre-roll
        const val DEFAULT_PAUSE_FRAMES: Int = 25         // 800 ms (0.8 s) sentence pause
        const val DEFAULT_MIN_SPEECH_FRAMES: Int = 4     // 128 ms minimum voiced speech
        const val DEFAULT_MAX_CHUNK_FRAMES: Int = 875    // 28.0 s continuous speech cap
        private const val TAIL_KEEP_SILENCE_FRAMES: Int = 8 // ~256 ms gentle tail padding
        private const val PCM16_TO_FLOAT: Float = 1.0f / 32768.0f
    }
}
