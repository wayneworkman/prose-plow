package us.theworkmans.proseplow.chat

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import us.theworkmans.proseplow.core.speech.SpeechCancelCheck
import us.theworkmans.proseplow.core.speech.SpeechSynthesizer
import us.theworkmans.proseplow.core.speech.TtsEngineFactory
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceOutputControllerTest {

    private class FakePlaybackStream : AudioPlaybackStream {
        val writtenSamples = AtomicInteger(0)
        val flushed = AtomicBoolean(false)
        val closed = AtomicBoolean(false)
        val drained = AtomicBoolean(false)
        var blockOnWriteLatch: CountDownLatch? = null
        val enteredWriteLatch = CountDownLatch(1)

        override fun writeBlocking(pcm16Bit: ShortArray, offset: Int, count: Int): Int {
            enteredWriteLatch.countDown()
            blockOnWriteLatch?.await(2, TimeUnit.SECONDS)
            if (flushed.get() || closed.get()) return 0
            writtenSamples.addAndGet(count)
            return count
        }

        override fun drainGracefully() {
            if (!flushed.get() && !closed.get()) {
                drained.set(true)
            }
        }

        override fun stopAndFlushImmediately() {
            flushed.set(true)
            blockOnWriteLatch?.countDown()
        }

        override fun close() {
            stopAndFlushImmediately()
            closed.set(true)
        }
    }

    private class FakePlaybackSink : AudioPlaybackSink {
        val streams = CopyOnWriteArrayList<FakePlaybackStream>()
        var latestNoisyCallback: (() -> Unit)? = null
        var nextStreamFactory: () -> FakePlaybackStream = { FakePlaybackStream() }

        override fun open24kHzMono(onBecomingNoisy: () -> Unit): AudioPlaybackStream {
            latestNoisyCallback = onBecomingNoisy
            val s = nextStreamFactory()
            streams += s
            return s
        }
    }

    private class TrackingSynthesizer(
        private val onSynthesize: (String, SpeechCancelCheck) -> ShortArray,
    ) : SpeechSynthesizer {
        val closed = AtomicBoolean(false)
        val synthesizedInputs = CopyOnWriteArrayList<String>()
        val allocatedBuffers = CopyOnWriteArrayList<ShortArray>()

        override fun synthesize(text: String, speed: Float, cancelCheck: SpeechCancelCheck): ShortArray {
            synthesizedInputs += text
            val pcm = onSynthesize(text, cancelCheck)
            allocatedBuffers += pcm
            return pcm
        }

        override fun close() {
            closed.set(true)
        }
    }

    private fun factoryFor(synthesizer: TrackingSynthesizer): TtsEngineFactory = object : TtsEngineFactory {
        override val isAvailable: Boolean = true
        override fun openSynthesizer(): SpeechSynthesizer = synthesizer
    }

    @Test
    fun `never auto-speaks and pipelines cleaned sentences while wiping pcm buffers after playback`() = runBlocking {
        val dispatcher = UnconfinedTestDispatcher()
        val synth = TrackingSynthesizer { _, _ -> ShortArray(2_400) { 1234 } }
        val sink = FakePlaybackSink()
        var voiceInputAborts = 0
        var screenOffWatcher: (() -> Unit)? = null

        val controller = VoiceOutputController(
            ttsFactory = factoryFor(synth),
            audioSink = sink,
            onBeforeSpeak = { voiceInputAborts++ },
            onWatchScreenOff = { screenOffWatcher = it },
            mainDispatcher = dispatcher,
            synthDispatcher = dispatcher,
            playbackDispatcher = dispatcher,
        )

        // Idle until an explicit tap.
        assertEquals(VoiceOutputPhase.Idle, controller.state.value.phase)
        assertEquals(0, sink.streams.size)

        val reply = "<think>internal reasoning</think>First spoken sentence. Second **bold** [sentence](https://example.com)!"
        controller.toggleReadAloud(chatId = "chat-1", messageId = "msg-1", rawMessageText = reply)

        assertEquals(1, voiceInputAborts)
        assertEquals(listOf("First spoken sentence.", "Second bold sentence!"), synth.synthesizedInputs.toList())
        assertEquals(1, sink.streams.size)
        assertTrue(sink.streams.single().drained.get())
        assertTrue(sink.streams.single().closed.get())
        assertEquals(VoiceOutputPhase.Idle, controller.state.value.phase)
        assertNull(screenOffWatcher)

        // Every PCM buffer allocated by synthesis was wiped to all zeros after writing.
        for (buf in synth.allocatedBuffers) {
            assertTrue("synthesized PCM buffer must be wiped to zero", buf.all { it == 0.toShort() })
        }
        controller.close()
        assertTrue(synth.closed.get())
    }

    @Test
    fun `sudden headphone unplug ACTION_AUDIO_BECOMING_NOISY immediately stops flushes and wipes buffers`() {
        val writeGate = CountDownLatch(1)
        val synth = TrackingSynthesizer { _, _ -> ShortArray(4_800) { 777 } }
        val sink = FakePlaybackSink().apply {
            nextStreamFactory = { FakePlaybackStream().apply { blockOnWriteLatch = writeGate } }
        }
        val main = UnconfinedTestDispatcher()
        val controller = VoiceOutputController(
            ttsFactory = factoryFor(synth),
            audioSink = sink,
            mainDispatcher = main,
        )

        controller.toggleReadAloud("chat-1", "msg-1", "First sentence plays in headphones. Second sentence queues behind it.")
        val stream = sink.streams.single()
        assertTrue(stream.enteredWriteLatch.await(2, TimeUnit.SECONDS))
        assertEquals("msg-1", controller.state.value.activeMessageIdIn("chat-1"))

        // Simulate wired headphone unplug / Bluetooth disconnect.
        sink.latestNoisyCallback?.invoke()

        assertTrue(stream.flushed.get())
        assertTrue(stream.closed.get())
        assertEquals(VoiceOutputPhase.Idle, controller.state.value.phase)

        // Give background coroutines a moment to unwind their finally blocks and verify zeroing.
        val deadline = System.currentTimeMillis() + 2_000L
        while (System.currentTimeMillis() < deadline && synth.allocatedBuffers.any { buf -> buf.any { it != 0.toShort() } }) {
            Thread.sleep(10L)
        }
        for (buf in synth.allocatedBuffers) {
            assertTrue("unplug must wipe every PCM buffer to zero", buf.all { it == 0.toShort() })
        }
        controller.close()
    }

    @Test
    fun `tapping stop switching chats screen-off and close immediately abort active readout`() {
        val gate1 = CountDownLatch(1)
        val synth = TrackingSynthesizer { _, cancel ->
            if (cancel.isCancelled()) ShortArray(0) else ShortArray(3_600) { 555 }
        }
        val sink = FakePlaybackSink().apply {
            nextStreamFactory = { FakePlaybackStream().apply { blockOnWriteLatch = gate1 } }
        }
        var screenOffCallback: (() -> Unit)? = null
        val main = UnconfinedTestDispatcher()
        val controller = VoiceOutputController(
            ttsFactory = factoryFor(synth),
            audioSink = sink,
            onWatchScreenOff = { screenOffCallback = it },
            mainDispatcher = main,
        )

        // 1. Tapping toggleReadAloud again on the same message acts as "Stop reading".
        controller.toggleReadAloud("chat-1", "msg-1", "Sentence one.")
        assertTrue(sink.streams[0].enteredWriteLatch.await(2, TimeUnit.SECONDS))
        controller.toggleReadAloud("chat-1", "msg-1", "Sentence one.")
        assertEquals(VoiceOutputPhase.Idle, controller.state.value.phase)
        assertTrue(sink.streams[0].flushed.get())
        assertNull(screenOffCallback)

        // 2. Switching chats stops immediately.
        val gate2 = CountDownLatch(1)
        sink.nextStreamFactory = { FakePlaybackStream().apply { blockOnWriteLatch = gate2 } }
        controller.toggleReadAloud("chat-1", "msg-2", "Sentence two.")
        assertTrue(sink.streams[1].enteredWriteLatch.await(2, TimeUnit.SECONDS))
        controller.onActiveChatChanged("chat-2")
        assertEquals(VoiceOutputPhase.Idle, controller.state.value.phase)
        assertTrue(sink.streams[1].flushed.get())

        // 3. Screen-off broadcast listener stops immediately and detaches listener.
        val gate3 = CountDownLatch(1)
        sink.nextStreamFactory = { FakePlaybackStream().apply { blockOnWriteLatch = gate3 } }
        controller.toggleReadAloud("chat-2", "msg-3", "Sentence three.")
        assertTrue(sink.streams[2].enteredWriteLatch.await(2, TimeUnit.SECONDS))
        val watched = screenOffCallback
        assertFalse(watched == null)
        watched?.invoke()
        assertEquals(VoiceOutputPhase.Idle, controller.state.value.phase)
        assertTrue(sink.streams[2].flushed.get())
        assertNull(screenOffCallback)

        // 4. Session lock (close) stops immediately and releases native handle.
        val gate4 = CountDownLatch(1)
        sink.nextStreamFactory = { FakePlaybackStream().apply { blockOnWriteLatch = gate4 } }
        controller.toggleReadAloud("chat-2", "msg-4", "Sentence four.")
        assertTrue(sink.streams[3].enteredWriteLatch.await(2, TimeUnit.SECONDS))
        controller.close()
        assertTrue(sink.streams[3].flushed.get())
        assertTrue(synth.closed.get())

        @Suppress("UNUSED_VARIABLE")
        val unused = CompletableDeferred<Unit>()
    }
}
