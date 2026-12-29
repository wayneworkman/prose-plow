package us.theworkmans.proseplow.core.speech

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceSegmentationTest {

    @Test
    fun `appendSegment inserts single space when existing text does not end in whitespace`() {
        assertEquals("Hello world.", VoiceDraftAppender.appendSegment("", "  Hello world. "))
        assertEquals("", VoiceDraftAppender.appendSegment("", "   "))
        assertEquals("Existing", VoiceDraftAppender.appendSegment("Existing", "   "))

        // Trailing punctuation: period, question mark, exclamation mark, comma, colon, semicolon, quote, bracket.
        assertEquals("First sentence. Second sentence.", VoiceDraftAppender.appendSegment("First sentence.", "Second sentence."))
        assertEquals("Are you ready? Yes I am.", VoiceDraftAppender.appendSegment("Are you ready?", "Yes I am."))
        assertEquals("Watch out! Incoming.", VoiceDraftAppender.appendSegment("Watch out!", "Incoming."))
        assertEquals("Apples, oranges, bananas", VoiceDraftAppender.appendSegment("Apples, oranges,", "bananas"))
        assertEquals("Note: check this", VoiceDraftAppender.appendSegment("Note:", "check this"))
        assertEquals("Part one; part two", VoiceDraftAppender.appendSegment("Part one;", "part two"))
        assertEquals("\"Quoted.\" Next.", VoiceDraftAppender.appendSegment("\"Quoted.\"", "Next."))
        assertEquals("(aside) Main point.", VoiceDraftAppender.appendSegment("(aside)", "Main point."))
        assertEquals("typed word dictated word", VoiceDraftAppender.appendSegment("typed word", "dictated word"))

        // Existing trailing space or newline is preserved without doubling whitespace.
        assertEquals("Already spaced. Next.", VoiceDraftAppender.appendSegment("Already spaced. ", "Next."))
        assertEquals("First line\nSecond line", VoiceDraftAppender.appendSegment("First line\n", "Second line"))
    }

    @Test
    fun `VadChunker includes pre-roll, segments on 0_8s sentence pause, ignores brief inter-word pauses and zeroes buffers`() {
        val chunker = VadChunker(
            preRollFrames = 4,
            pauseFramesToEmit = 25,
            minSpeechFrames = 4,
            maxChunkFrames = 875,
        )
        val emitted = ArrayList<FloatArray>()
        val frame = FloatArray(VadChunker.FRAME_SAMPLES)

        fun feedFrames(count: Int, amplitude: Float, prob: Float) {
            repeat(count) {
                frame.fill(amplitude)
                chunker.acceptFloatFrame(frame, prob) { chunk -> emitted += chunk }
            }
        }

        // 6 frames of pre-speech quiet background (amplitude 0.01): last 4 frames sit in pre-roll.
        feedFrames(count = 6, amplitude = 0.01f, prob = 0.02f)
        assertTrue(emitted.isEmpty())

        // First phrase: 10 voiced frames + 8 frames (256 ms) short inter-word pause + 10 voiced frames.
        feedFrames(count = 10, amplitude = 0.40f, prob = 0.92f)
        feedFrames(count = 8, amplitude = 0.02f, prob = 0.05f)
        assertTrue("Short 256 ms inter-word pause must not split the sentence", emitted.isEmpty())
        feedFrames(count = 10, amplitude = 0.45f, prob = 0.95f)

        // 25 frames (0.8 s) of inter-sentence pause triggers emission of the first sentence chunk!
        feedFrames(count = 25, amplitude = 0.0f, prob = 0.01f)
        assertEquals(1, emitted.size)
        val firstChunk = emitted[0]
        // Expected frames: 4 pre-roll + 10 voiced + 8 short pause + 10 voiced + 8 gentle tail = 40 frames.
        assertEquals(40 * VadChunker.FRAME_SAMPLES, firstChunk.size)
        assertEquals(0.01f, firstChunk[0], 1e-6f)
        assertEquals(0.40f, firstChunk[4 * VadChunker.FRAME_SAMPLES], 1e-6f)

        // Second phrase spoken after pause, then stopped by user before another 0.8 s pause completes.
        feedFrames(count = 8, amplitude = 0.35f, prob = 0.88f)
        assertEquals(1, emitted.size)
        val tail = chunker.flushTail()
        assertNotNull(tail)
        assertTrue(tail!!.isNotEmpty())
        assertNull("Second flush after wipe returns null", chunker.flushTail())
    }

    @Test
    fun `VadChunker enforces 28-second continuous speech ceiling and discards single-frame pops`() {
        val chunker = VadChunker(
            preRollFrames = 2,
            pauseFramesToEmit = 25,
            minSpeechFrames = 4,
            maxChunkFrames = 20,
        )
        val emitted = ArrayList<FloatArray>()
        val frame = FloatArray(VadChunker.FRAME_SAMPLES) { 0.25f }

        // Single-frame pop followed by 25 silent frames is discarded.
        chunker.acceptFloatFrame(frame, 0.80f) { emitted += it }
        val silent = FloatArray(VadChunker.FRAME_SAMPLES)
        repeat(25) {
            chunker.acceptFloatFrame(silent, 0.01f) { emitted += it }
        }
        assertTrue("1-frame click pop below minSpeechFrames must be discarded", emitted.isEmpty())

        // Continuous speech reaching maxChunkFrames emits cleanly at the cap.
        repeat(20) {
            chunker.acceptFloatFrame(frame, 0.90f) { emitted += it }
        }
        assertEquals(1, emitted.size)
        assertEquals(20 * VadChunker.FRAME_SAMPLES, emitted[0].size)
    }
}
