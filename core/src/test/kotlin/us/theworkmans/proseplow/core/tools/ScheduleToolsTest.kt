package us.theworkmans.proseplow.core.tools

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.DayOfWeek
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime

class ScheduleToolsTest {

    private class FakeScheduleBackend(
        val zone: ZoneId = ZoneOffset.UTC,
    ) : ScheduleBackend {
        private var nextSeq = 1
        val records = ArrayList<Stored>()
        var currentNowMillis = ZonedDateTime.of(2026, 6, 15, 10, 0, 0, 0, zone).toInstant().toEpochMilli()

        data class Stored(
            val id: String,
            val request: ScheduleCreateRequest,
            val enabled: Boolean = true,
            val nextFireAtMillis: Long,
        ) {
            fun toSummary(): RecurringScheduleSummary = RecurringScheduleSummary(
                id = id,
                label = request.label,
                prompt = request.prompt,
                cadence = request.cadence,
                enabled = enabled,
                targetContext = request.targetContext,
                ownerChatId = request.chatId,
                targetChatId = if (request.targetContext == ScheduleTargetContext.NEW) null else request.chatId,
                nextFireAtWallMillis = nextFireAtMillis,
            )
        }

        override suspend fun createSchedule(request: ScheduleCreateRequest): ScheduleCreateOutcome {
            if (records.count { it.enabled } >= ScheduleTools.MAX_ACTIVE_SCHEDULES) {
                return ScheduleCreateOutcome.Rejected("At most ${ScheduleTools.MAX_ACTIVE_SCHEDULES} active recurring schedules can be enabled at once.")
            }
            val nextFire = request.cadence.nextFireAfter(currentNowMillis, zone, anchorWallMillis = currentNowMillis)
                ?: return ScheduleCreateOutcome.Rejected("Schedule cadence has no future occurrence.")
            val id = "sched-${nextSeq++}"
            val stored = Stored(id = id, request = request, nextFireAtMillis = nextFire)
            records += stored
            return ScheduleCreateOutcome.Created(stored.toSummary())
        }

        override suspend fun listSchedulesForChat(chatId: String): List<RecurringScheduleSummary> =
            records.map { it.toSummary() }.filter { it.isVisibleToChat(chatId) }

        override suspend fun deleteScheduleForChat(chatId: String, scheduleId: String): Boolean {
            val idx = records.indexOfFirst {
                it.id == scheduleId && it.toSummary().isVisibleToChat(chatId)
            }
            if (idx < 0) return false
            records.removeAt(idx)
            return true
        }
    }

    @Test
    fun dailyWeeklyEveryNHoursAndCronComputeAccurateNextOccurrencesAndRoundTripJson() {
        val zone = ZoneId.of("America/Chicago")
        // Monday 2026-06-15 10:20:00 CDT (-05:00)
        val now = ZonedDateTime.of(2026, 6, 15, 10, 20, 0, 0, zone).toInstant().toEpochMilli()

        // 1. Daily: 08:30 already passed today -> tomorrow 2026-06-16 08:30; 14:45 -> today 14:45.
        val dailyPast = ScheduleCadence.Daily(8, 30)
        assertEquals(
            ZonedDateTime.of(2026, 6, 16, 8, 30, 0, 0, zone).toInstant().toEpochMilli(),
            dailyPast.nextFireAfter(now, zone),
        )
        val dailyLater = ScheduleCadence.Daily(14, 45)
        assertEquals(
            ZonedDateTime.of(2026, 6, 15, 14, 45, 0, 0, zone).toInstant().toEpochMilli(),
            dailyLater.nextFireAfter(now, zone),
        )

        // 2. Weekly: Wed & Fri at 09:00 from Monday -> Wednesday 2026-06-17 09:00.
        val weekly = ScheduleCadence.Weekly.of(listOf(DayOfWeek.FRIDAY, DayOfWeek.WEDNESDAY), 9, 0)
        assertEquals(listOf(3, 5), weekly.daysIso.toList())
        assertEquals(
            ZonedDateTime.of(2026, 6, 17, 9, 0, 0, 0, zone).toInstant().toEpochMilli(),
            weekly.nextFireAfter(now, zone),
        )

        // 3. EveryNHours: every 4 hours anchored at :15 from 10:20 -> 14:15, then 18:15, then 22:15.
        val every4h = ScheduleCadence.EveryNHours(intervalHours = 4, anchorMinute = 15)
        val first4h = every4h.nextFireAfter(now, zone, anchorWallMillis = now)!!
        assertEquals(
            ZonedDateTime.of(2026, 6, 15, 14, 15, 0, 0, zone).toInstant().toEpochMilli(),
            first4h,
        )
        val second4h = every4h.nextFireAfterReArm(nowMillis = first4h, scheduledFireMillis = first4h, zone = zone, anchorWallMillis = now)!!
        assertEquals(
            ZonedDateTime.of(2026, 6, 15, 18, 15, 0, 0, zone).toInstant().toEpochMilli(),
            second4h,
        )

        // 4. Cron: steps, ranges, comma lists, Sunday=0 and Sunday=7, and leap-day Feb 29.
        val weekdayQuarter = ScheduleCadence.Cron("*/15 9-17 * * 1-5")
        assertTrue(weekdayQuarter.isValid())
        assertEquals(
            ZonedDateTime.of(2026, 6, 15, 10, 30, 0, 0, zone).toInstant().toEpochMilli(),
            weekdayQuarter.nextFireAfter(now, zone),
        )

        val sundayZero = ScheduleCadence.Cron("0,30 8 * * 0")
        val sundaySeven = ScheduleCadence.Cron("0,30 8 * * 7")
        val expectedSunday = ZonedDateTime.of(2026, 6, 21, 8, 0, 0, 0, zone).toInstant().toEpochMilli()
        assertEquals(expectedSunday, sundayZero.nextFireAfter(now, zone))
        assertEquals(expectedSunday, sundaySeven.nextFireAfter(now, zone))

        val leapDayCron = ScheduleCadence.Cron("0 12 29 2 *")
        assertTrue(leapDayCron.isValid())
        assertEquals(
            ZonedDateTime.of(2028, 2, 29, 12, 0, 0, 0, zone).toInstant().toEpochMilli(),
            leapDayCron.nextFireAfter(now, zone),
        )

        // JSON polymorphic round-trip for all 4 cadences.
        for (cadence in listOf(dailyPast, weekly, every4h, weekdayQuarter)) {
            val encoded = Json.encodeToString(ScheduleCadence.serializer(), cadence)
            assertEquals(cadence, Json.decodeFromString(ScheduleCadence.serializer(), encoded))
        }
    }

    @Test
    fun cronRejectsImpossibleDatesSubFifteenMinuteIntervalsAndMalformedExpressions() {
        // Impossible calendar dates must be rejected cleanly without infinite loops.
        for (impossible in listOf("0 0 31 2 *", "0 0 30 2 *", "0 0 31 4 *", "0 0 31 6 *", "0 0 31 9 *", "0 0 31 11 *")) {
            val res = CronSchedule.parse(impossible)
            assertTrue("$impossible must be rejected", res is CronSchedule.ParseResult.Invalid)
        }

        // Sub-15-minute intervals (both intra-hour and cross-hour wrap-around) must be rejected.
        for (tooFrequent in listOf(
            "* * * * *",
            "*/1 * * * *",
            "*/5 * * * *",
            "*/14 * * * *",
            "0,10 8 * * *",
            "*/25 * * * *",
            "0,55 * * * *",
            "0,50 23,0 * * 1,2",
        )) {
            val res = CronSchedule.parse(tooFrequent)
            assertTrue("$tooFrequent must be rejected under 15-min floor", res is CronSchedule.ParseResult.Invalid)
            val reason = (res as CronSchedule.ParseResult.Invalid).reason
            assertTrue("Expected 15-minute message for $tooFrequent, got: $reason", reason.contains("15 minutes"))
        }

        // Valid >= 15-minute intervals succeed (including 0,50 on a single non-adjacent hour, or Monday-only 23/0).
        for (valid in listOf(
            "*/15 * * * *",
            "*/20 * * * *",
            "*/30 * * * *",
            "0,50 8 * * *",
            "0,50 8,12 * * *",
            "0,55 23,0 * * 1",
            "15 6 1,15 JAN-DEC MON-FRI",
        )) {
            val res = CronSchedule.parse(valid)
            assertTrue("$valid should be valid, got $res", res is CronSchedule.ParseResult.Valid)
        }

        // Malformed field counts, ranges, steps and out-of-range values are rejected.
        for (malformed in listOf(
            "",
            "0 8 * *",
            "0 8 * * * *",
            "60 8 * * *",
            "0 24 * * *",
            "0 8 0 * *",
            "0 8 32 * *",
            "0 8 * 13 *",
            "0 8 * * 8",
            "30-10 8 * * *",
            "*/0 8 * * *",
            "0,,30 8 * * *",
        )) {
            assertTrue("$malformed must fail parse", CronSchedule.parse(malformed) is CronSchedule.ParseResult.Invalid)
        }
    }

    @Test
    fun dstSpringForwardNeverSkipsDayAndDstFallBackNeverDoubleFires() {
        val chicago = ZoneId.of("America/Chicago")
        val dailyTwoThirty = ScheduleCadence.Daily(2, 30)
        val cronOneThirty = ScheduleCadence.Cron("30 1 * * *")

        // 1. DST Spring-Forward in America/Chicago: Sunday 2026-03-08 jumps 01:59:59 CST (-06:00) -> 03:00:00 CDT (-05:00).
        // 02:30 does not exist on 2026-03-08; schedule must fire once at the transition 03:00:00 CDT on 2026-03-08 (not skip to March 9!),
        // and re-arming from that fire must advance to 2026-03-09 02:30:00 CDT without double-firing!
        val beforeSpringForward = ZonedDateTime.of(2026, 3, 8, 1, 0, 0, 0, chicago).toInstant().toEpochMilli()
        val springFire = dailyTwoThirty.nextFireAfter(beforeSpringForward, chicago)!!
        val expectedSpringTransition = ZonedDateTime.of(2026, 3, 8, 3, 0, 0, 0, chicago).toInstant().toEpochMilli()
        assertEquals(expectedSpringTransition, springFire)

        val afterSpringReArm = dailyTwoThirty.nextFireAfterReArm(
            nowMillis = springFire,
            scheduledFireMillis = springFire,
            zone = chicago,
        )!!
        assertEquals(
            ZonedDateTime.of(2026, 3, 9, 2, 30, 0, 0, chicago).toInstant().toEpochMilli(),
            afterSpringReArm,
        )

        // Same spring-forward guarantee for Cron("30 2 * * *").
        val cronTwoThirty = ScheduleCadence.Cron("30 2 * * *")
        assertEquals(expectedSpringTransition, cronTwoThirty.nextFireAfter(beforeSpringForward, chicago))
        assertEquals(
            ZonedDateTime.of(2026, 3, 9, 2, 30, 0, 0, chicago).toInstant().toEpochMilli(),
            cronTwoThirty.nextFireAfterReArm(springFire, springFire, chicago),
        )

        // 2. DST Fall-Back in America/Chicago: Sunday 2026-11-01 repeats 01:00..01:59 (first -05:00 CDT, then -06:00 CST).
        // A 01:30 schedule fires once at the FIRST 01:30 (-05:00 CDT) and re-arms directly to Monday 2026-11-02 01:30 (-06:00 CST) (25 hours later, never double-firing 1 hour later!).
        val beforeFallBack = ZonedDateTime.of(2026, 11, 1, 0, 15, 0, 0, chicago).toInstant().toEpochMilli()
        val fallFirstFire = cronOneThirty.nextFireAfter(beforeFallBack, chicago)!!
        val firstOneThirtyCdt = ZonedDateTime.of(2026, 11, 1, 1, 30, 0, 0, chicago).withEarlierOffsetAtOverlap().toInstant().toEpochMilli()
        assertEquals(firstOneThirtyCdt, fallFirstFire)

        val nextAfterFallBack = cronOneThirty.nextFireAfterReArm(
            nowMillis = fallFirstFire,
            scheduledFireMillis = fallFirstFire,
            zone = chicago,
        )!!
        val mondayOneThirtyCst = ZonedDateTime.of(2026, 11, 2, 1, 30, 0, 0, chicago).toInstant().toEpochMilli()
        assertEquals("must fire 25 hours later on Nov 2, never double-firing on Nov 1", mondayOneThirtyCst, nextAfterFallBack)
        assertEquals(25L * 3_600_000L, nextAfterFallBack - fallFirstFire)

        // Early alarm jitter (waking 400 ms before scheduledFireMillis) still advances to the next slot and never double-fires!
        val quarterCron = ScheduleCadence.Cron("*/15 * * * *")
        val slotNine = ZonedDateTime.of(2026, 6, 15, 9, 0, 0, 0, chicago).toInstant().toEpochMilli()
        val slotNineFifteen = ZonedDateTime.of(2026, 6, 15, 9, 15, 0, 0, chicago).toInstant().toEpochMilli()
        assertEquals(
            slotNineFifteen,
            quarterCron.nextFireAfterReArm(nowMillis = slotNine - 400L, scheduledFireMillis = slotNine, zone = chicago),
        )
    }

    @Test
    fun scheduleToolsEnforceContextIsolationRefuseUnattendedBackgroundRunsScopeToChatAndEnforce32Cap() = runTest {
        val backend = FakeScheduleBackend()
        var activeChat = "chat-a"
        var depth = 0
        val tools = ScheduleTools(
            backend = backend,
            currentChatId = { activeChat },
            currentModelId = { "qwen3.5-0.8b" },
            unattendedDepth = { depth },
            zoneProvider = { backend.zone },
        )

        // Foreign chat contexts are strictly rejected.
        for (forbidden in listOf("chat-b", "other", "all", "pinned", "Journal")) {
            val res = tools.execute(
                ToolCall(
                    ScheduleTools.SCHEDULE_CREATE,
                    mapOf(
                        "cadence" to "daily",
                        "time" to "08:00",
                        "prompt" to "Daily briefing",
                        "context" to forbidden,
                    ),
                ),
            )
            assertTrue("context='$forbidden' must be rejected", res.isError)
            assertTrue(res.output.contains("'own'") && res.output.contains("'new'"))
        }
        assertTrue(backend.records.isEmpty())

        // Create 'own' daily schedule and 'new' weekly schedule from Chat A.
        val createdOwn = tools.execute(
            ToolCall(
                ScheduleTools.SCHEDULE_CREATE,
                mapOf(
                    "cadence" to "daily",
                    "time" to "08:30",
                    "prompt" to "Chat A morning check-in",
                    "label" to "MorningA",
                ),
            ),
        )
        assertFalse(createdOwn.isError)
        assertEquals(ScheduleTargetContext.OWN, backend.records[0].request.targetContext)

        val createdNew = tools.execute(
            ToolCall(
                ScheduleTools.SCHEDULE_CREATE,
                mapOf(
                    "cadence" to "weekly",
                    "day_of_week" to "mon,wed,fri",
                    "time" to "17:00",
                    "prompt" to "Chat A standalone digest",
                    "context" to "new",
                ),
            ),
        )
        assertFalse(createdNew.isError)
        assertEquals(ScheduleTargetContext.NEW, backend.records[1].request.targetContext)

        // Create every_n_hours schedule from Chat B.
        activeChat = "chat-b"
        val createdB = tools.execute(
            ToolCall(
                ScheduleTools.SCHEDULE_CREATE,
                mapOf(
                    "cadence" to "every_n_hours",
                    "interval_hours" to "6",
                    "time" to "00:15",
                    "prompt" to "Chat B 6h status",
                    "label" to "SixHourB",
                ),
            ),
        )
        assertFalse(createdB.isError)

        // Chat B listing sees ONLY sched-3, never Chat A's schedules, prompts or labels!
        val listB = tools.execute(ToolCall(ScheduleTools.SCHEDULE_LIST))
        assertFalse(listB.isError)
        assertTrue(listB.output.contains("sched-3"))
        assertTrue(listB.output.contains("SixHourB"))
        assertFalse(listB.output.contains("MorningA"))
        assertFalse(listB.output.contains("Chat A"))
        assertFalse(listB.output.contains("sched-1"))
        assertFalse(listB.output.contains("sched-2"))

        // Chat B cannot delete Chat A's sched-1.
        assertTrue(tools.execute(ToolCall(ScheduleTools.SCHEDULE_DELETE, mapOf("schedule_id" to "sched-1"))).isError)
        assertEquals(3, backend.records.size)

        // Inside an unattended background wakeup run (unattendedDepth > 0), BOTH schedule_create and schedule_delete are refused!
        activeChat = "chat-a"
        depth = 1
        val bgCreate = tools.execute(
            ToolCall(
                ScheduleTools.SCHEDULE_CREATE,
                mapOf("cadence" to "daily", "time" to "09:00", "prompt" to "Autonomous spawn attempt"),
            ),
        )
        assertTrue(bgCreate.isError)
        assertTrue(bgCreate.output.contains("unattended background wakeup"))

        val bgDelete = tools.execute(
            ToolCall(ScheduleTools.SCHEDULE_DELETE, mapOf("schedule_id" to "sched-1")),
        )
        assertTrue(bgDelete.isError)
        assertTrue(bgDelete.output.contains("unattended background wakeup"))
        assertEquals(3, backend.records.size)

        // Back on a human turn (depth = 0), Chat A can delete sched-1 and cap is enforced at 32 active schedules.
        depth = 0
        assertFalse(tools.execute(ToolCall(ScheduleTools.SCHEDULE_DELETE, mapOf("schedule_id" to "sched-1"))).isError)
        assertEquals(2, backend.records.size)

        while (backend.records.size < ScheduleTools.MAX_ACTIVE_SCHEDULES) {
            val fill = tools.execute(
                ToolCall(
                    ScheduleTools.SCHEDULE_CREATE,
                    mapOf("cadence" to "cron", "cron" to "0,30 * * * *", "prompt" to "Fill slot"),
                ),
            )
            assertFalse(fill.isError)
        }
        val overCap = tools.execute(
            ToolCall(
                ScheduleTools.SCHEDULE_CREATE,
                mapOf("cadence" to "daily", "time" to "12:00", "prompt" to "Slot 33"),
            ),
        )
        assertTrue(overCap.isError)
        assertTrue(overCap.output.contains("${ScheduleTools.MAX_ACTIVE_SCHEDULES}"))
    }

    @Test
    fun sessionToolExecutorAdvertisesAndRoutesSchedulesOnlyWhenEnabled() = runTest {
        val backend = FakeScheduleBackend()
        val scheduleTools = ScheduleTools(
            backend = backend,
            currentChatId = { "chat-1" },
            currentModelId = { "qwen3.5-0.8b" },
        )

        val disabled = SessionToolExecutor(
            enabled = ModelTools(schedules = false),
            markdownTools = null,
            wikipediaTools = null,
            scheduleTools = scheduleTools,
        )
        assertTrue(disabled.definitions.isEmpty())
        assertTrue(disabled.execute(ToolCall(ScheduleTools.SCHEDULE_LIST)).isError)

        val enabled = SessionToolExecutor(
            enabled = ModelTools(schedules = true),
            markdownTools = null,
            wikipediaTools = null,
            scheduleTools = scheduleTools,
        )
        assertEquals(3, enabled.definitions.size)
        val preamble = enabled.extraSystemText
        assertNotNull(preamble)
        assertTrue(preamble!!.contains("schedule_create"))
        assertTrue(preamble.contains("schedule_list"))
        assertTrue(preamble.contains("schedule_delete"))
        assertTrue(preamble.contains("Recurring schedules are enabled:"))
        assertFalse(enabled.execute(ToolCall(ScheduleTools.SCHEDULE_LIST)).isError)
    }
}
