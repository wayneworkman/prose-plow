package us.theworkmans.proseplow.core.tools

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TimerToolsTest {

    private class FakeTimerBackend : TimerBackend {
        private var nextSeq = 1
        val records = ArrayList<Stored>()
        var currentNowMillis = 1_700_000_000_000L

        data class Stored(
            val id: String,
            val request: TimerSetRequest,
            val fireAtMillis: Long,
        ) {
            fun toSummary(nowMillis: Long): ArmedTimerSummary = ArmedTimerSummary(
                id = id,
                label = request.label,
                prompt = request.prompt,
                targetContext = request.targetContext,
                ownerChatId = request.chatId,
                targetChatId = if (request.targetContext == TimerTargetContext.NEW) null else request.chatId,
                fireAtWallMillis = fireAtMillis,
                remainingSeconds = ((fireAtMillis - nowMillis + 999L).coerceAtLeast(0L)) / 1_000L,
                unattendedDepth = request.unattendedDepth,
            )
        }

        override suspend fun setTimer(request: TimerSetRequest): TimerSetOutcome {
            if (records.size >= TimerTools.MAX_ACTIVE_TIMERS) {
                return TimerSetOutcome.Rejected("At most ${TimerTools.MAX_ACTIVE_TIMERS} active timers can be armed at once.")
            }
            val id = "timer-${nextSeq++}"
            val stored = Stored(
                id = id,
                request = request,
                fireAtMillis = currentNowMillis + request.durationSeconds * 1_000L,
            )
            records += stored
            return TimerSetOutcome.Armed(stored.toSummary(currentNowMillis))
        }

        override suspend fun listTimersForChat(chatId: String): List<ArmedTimerSummary> =
            records.map { it.toSummary(currentNowMillis) }.filter { it.isVisibleToChat(chatId) }

        override suspend fun cancelTimerForChat(chatId: String, timerId: String): Boolean {
            val idx = records.indexOfFirst {
                it.id == timerId && it.toSummary(currentNowMillis).isVisibleToChat(chatId)
            }
            if (idx < 0) return false
            records.removeAt(idx)
            return true
        }
    }

    @Test
    fun stopwatchMeasuresMonotonicElapsedTimeAcrossReadsRestartsCapsAndIsolatesChats() = runTest {
        var monotonicMs = 10_000L
        val books = HashMap<String, StopwatchBook>()
        var activeChat = "chat-a"
        val tools = TimerTools(
            stopwatchForChat = { id -> books.getOrPut(id) { StopwatchBook { monotonicMs } } },
            backend = TimerBackend.Unavailable,
            currentChatId = { activeChat },
            currentModelId = { "qwen3.5-0.8b" },
        )

        // Reading or stopping before start fails cleanly.
        val beforeStart = tools.execute(ToolCall(TimerTools.STOPWATCH_READ))
        assertTrue(beforeStart.isError)
        assertTrue(beforeStart.output.contains("not running"))

        // Start default stopwatch, advance clock, read without stopping, advance again, stop.
        val started = tools.execute(ToolCall(TimerTools.STOPWATCH_START))
        assertFalse(started.isError)
        assertTrue(started.output.contains("Started stopwatch 'default'"))

        monotonicMs += 12_345L
        val midRead = tools.execute(ToolCall(TimerTools.STOPWATCH_READ))
        assertFalse(midRead.isError)
        assertTrue(midRead.output.contains("12.345s"))
        assertTrue(midRead.output.contains("12345 ms"))

        monotonicMs += 50_000L
        val stopped = tools.execute(ToolCall(TimerTools.STOPWATCH_STOP))
        assertFalse(stopped.isError)
        assertTrue(stopped.output.contains("1m 02.345s"))
        assertTrue(stopped.output.contains("62345 ms"))

        // Reading after stop fails because it was removed.
        assertTrue(tools.execute(ToolCall(TimerTools.STOPWATCH_READ)).isError)

        // Named stopwatches are isolated per chat and capped at 16 concurrent labels per chat.
        for (i in 1..StopwatchBook.MAX_STOPWATCHES) {
            val res = tools.execute(ToolCall(TimerTools.STOPWATCH_START, mapOf("label" to "step-$i")))
            assertFalse("label $i should succeed", res.isError)
        }
        val overflow = tools.execute(ToolCall(TimerTools.STOPWATCH_START, mapOf("label" to "step-17")))
        assertTrue(overflow.isError)
        assertTrue(overflow.output.contains("${StopwatchBook.MAX_STOPWATCHES}"))

        // Restarting an existing label at full capacity resets it to zero without failing.
        monotonicMs += 5_000L
        val restarted = tools.execute(ToolCall(TimerTools.STOPWATCH_START, mapOf("label" to "step-1")))
        assertFalse(restarted.isError)
        assertTrue(restarted.output.contains("Restarted"))

        // Another chat does not see Chat A's running stopwatches and has its own quota.
        activeChat = "chat-b"
        assertTrue(tools.execute(ToolCall(TimerTools.STOPWATCH_READ, mapOf("label" to "step-1"))).isError)
        assertFalse(tools.execute(ToolCall(TimerTools.STOPWATCH_START, mapOf("label" to "step-1"))).isError)
    }

    @Test
    fun timerSetAllowsOnlyOwnOrNewContextAndRejectsForeignChatTargetsAndOutOfRangeDurations() = runTest {
        val backend = FakeTimerBackend()
        val tools = TimerTools(
            stopwatchForChat = { StopwatchBook { 0L } },
            backend = backend,
            currentChatId = { "chat-alpha" },
            currentModelId = { "qwen3.5-0.8b" },
        )

        // Foreign chat IDs, chat titles, or arbitrary context strings are strictly rejected.
        for (forbidden in listOf("chat-beta", "other", "all", "pinned-chat-1", "Secret Notes")) {
            val rejected = tools.execute(
                ToolCall(
                    TimerTools.TIMER_SET,
                    mapOf(
                        "duration_seconds" to "60",
                        "prompt" to "Check status",
                        "context" to forbidden,
                    ),
                ),
            )
            assertTrue("context='$forbidden' must be rejected", rejected.isError)
            assertTrue(rejected.output.contains("'own'") && rejected.output.contains("'new'"))
        }
        assertTrue(backend.records.isEmpty())

        // Duration bounds: < 30s and > 30 days are rejected.
        val tooShort = tools.execute(
            ToolCall(TimerTools.TIMER_SET, mapOf("duration_seconds" to "29", "prompt" to "Too soon")),
        )
        assertTrue(tooShort.isError)
        val tooLong = tools.execute(
            ToolCall(TimerTools.TIMER_SET, mapOf("duration_seconds" to "2592001", "prompt" to "Too far")),
        )
        assertTrue(tooLong.isError)
        val blankPrompt = tools.execute(
            ToolCall(TimerTools.TIMER_SET, mapOf("duration_seconds" to "60", "prompt" to "   ")),
        )
        assertTrue(blankPrompt.isError)

        // Valid default ("own") and explicit "new" succeed.
        val ownTimer = tools.execute(
            ToolCall(
                TimerTools.TIMER_SET,
                mapOf("duration_seconds" to "30", "prompt" to "Remind me in this chat", "label" to "Quick check"),
            ),
        )
        assertFalse(ownTimer.isError)
        assertEquals(TimerTargetContext.OWN, backend.records[0].request.targetContext)
        assertEquals(0, backend.records[0].request.unattendedDepth)

        val newTimer = tools.execute(
            ToolCall(
                TimerTools.TIMER_SET,
                mapOf("duration_seconds" to "300", "prompt" to "Start fresh digest", "context" to "NEW"),
            ),
        )
        assertFalse(newTimer.isError)
        assertEquals(TimerTargetContext.NEW, backend.records[1].request.targetContext)
    }

    @Test
    fun unattendedWakeupLoopGuardCapsConsecutiveBackgroundChainsUntilHumanTurn() = runTest {
        val backend = FakeTimerBackend()
        var parentDepth: Int? = null
        val tools = TimerTools(
            stopwatchForChat = { StopwatchBook { 0L } },
            backend = backend,
            currentChatId = { "chat-loop" },
            currentModelId = { "qwen3.5-0.8b" },
            parentUnattendedDepth = { parentDepth },
        )

        suspend fun armOne(): ToolResult = tools.execute(
            ToolCall(
                TimerTools.TIMER_SET,
                mapOf("duration_seconds" to "60", "prompt" to "Chained check"),
            ),
        )

        // Human turn -> depth 0.
        assertFalse(armOne().isError)
        assertEquals(0, backend.records.last().request.unattendedDepth)

        // Wakeup #1 (from depth 0) -> arms depth 1.
        parentDepth = 0
        assertFalse(armOne().isError)
        assertEquals(1, backend.records.last().request.unattendedDepth)

        // Wakeup #2 (from depth 1) -> arms depth 2.
        parentDepth = 1
        assertFalse(armOne().isError)
        assertEquals(2, backend.records.last().request.unattendedDepth)

        // Wakeup #3 (from depth 2) -> arms depth 3.
        parentDepth = 2
        assertFalse(armOne().isError)
        assertEquals(3, backend.records.last().request.unattendedDepth)

        // Wakeup #4 (from depth 3 >= MAX_UNATTENDED_CHAIN) -> refused!
        parentDepth = 3
        val capped = armOne()
        assertTrue(capped.isError)
        assertTrue(capped.output.contains("unattended wakeup limit"))
        assertEquals(4, backend.records.size)

        // Human sends a message (parentDepth = null) -> resets back to depth 0!
        parentDepth = null
        assertFalse(armOne().isError)
        assertEquals(0, backend.records.last().request.unattendedDepth)
    }

    @Test
    fun timerListAndCancelAreStrictlyScopedToCallingChat() = runTest {
        val backend = FakeTimerBackend()
        var activeChat = "chat-a"
        val tools = TimerTools(
            stopwatchForChat = { StopwatchBook { 0L } },
            backend = backend,
            currentChatId = { activeChat },
            currentModelId = { "qwen3.5-0.8b" },
        )

        // Chat A sets one "own" timer and one "new" timer.
        assertFalse(
            tools.execute(
                ToolCall(
                    TimerTools.TIMER_SET,
                    mapOf("duration_seconds" to "120", "prompt" to "Secret A own prompt", "label" to "SecretA"),
                ),
            ).isError,
        )
        assertFalse(
            tools.execute(
                ToolCall(
                    TimerTools.TIMER_SET,
                    mapOf("duration_seconds" to "240", "prompt" to "Secret A new prompt", "context" to "new"),
                ),
            ).isError,
        )

        // Chat B sets one timer of its own.
        activeChat = "chat-b"
        assertFalse(
            tools.execute(
                ToolCall(
                    TimerTools.TIMER_SET,
                    mapOf("duration_seconds" to "180", "prompt" to "Chat B prompt", "label" to "LabelB"),
                ),
            ).isError,
        )

        // Listing from Chat B shows ONLY Chat B's timer (timer-3), never Chat A's prompts or labels!
        val listB = tools.execute(ToolCall(TimerTools.TIMER_LIST))
        assertFalse(listB.isError)
        assertTrue(listB.output.contains("timer-3"))
        assertTrue(listB.output.contains("LabelB"))
        assertFalse(listB.output.contains("SecretA"))
        assertFalse(listB.output.contains("Secret A"))
        assertFalse(listB.output.contains("timer-1"))
        assertFalse(listB.output.contains("timer-2"))

        // Chat B attempting to cancel Chat A's timer-1 fails without leaking existence.
        val cancelForeign = tools.execute(ToolCall(TimerTools.TIMER_CANCEL, mapOf("timer_id" to "timer-1")))
        assertTrue(cancelForeign.isError)
        assertEquals(3, backend.records.size)

        // Switching back to Chat A sees both of Chat A's timers and can cancel them.
        activeChat = "chat-a"
        val listA = tools.execute(ToolCall(TimerTools.TIMER_LIST))
        assertTrue(listA.output.contains("timer-1"))
        assertTrue(listA.output.contains("timer-2"))
        assertFalse(listA.output.contains("LabelB"))

        val cancelOwn = tools.execute(ToolCall(TimerTools.TIMER_CANCEL, mapOf("timer_id" to "timer-1")))
        assertFalse(cancelOwn.isError)
        assertEquals(2, backend.records.size)
    }

    @Test
    fun sessionToolExecutorAdvertisesAndRoutesTimersOnlyWhenEnabled() = runTest {
        val backend = FakeTimerBackend()
        val timerTools = TimerTools(
            stopwatchForChat = { StopwatchBook { 1_000L } },
            backend = backend,
            currentChatId = { "chat-1" },
            currentModelId = { "qwen3.5-0.8b" },
        )

        val disabledExec = SessionToolExecutor(
            enabled = ModelTools(timers = false),
            markdownTools = null,
            wikipediaTools = null,
            timerTools = timerTools,
        )
        assertTrue(disabledExec.definitions.isEmpty())
        assertTrue(disabledExec.execute(ToolCall(TimerTools.STOPWATCH_START)).isError)

        val enabledExec = SessionToolExecutor(
            enabled = ModelTools(timers = true),
            markdownTools = null,
            wikipediaTools = null,
            timerTools = timerTools,
        )
        assertEquals(6, enabledExec.definitions.size)
        val preamble = enabledExec.extraSystemText
        assertNotNull(preamble)
        assertTrue(preamble!!.contains("stopwatch_start"))
        assertTrue(preamble.contains("timer_set"))
        assertTrue(preamble.contains("Timers are enabled:"))
        assertFalse(enabledExec.execute(ToolCall(TimerTools.STOPWATCH_START)).isError)
    }
}
