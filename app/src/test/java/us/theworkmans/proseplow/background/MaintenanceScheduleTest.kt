package us.theworkmans.proseplow.background

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The rules of the background maintenance job without Android: scheduled while the setting is
 * on and a finite lifetime is chosen (15 minutes for 1 hour, 1 hour for 12 hours, 6 hours for
 * 24 hours and longer), cancelled when off or when Never is chosen, and a job that is scheduled
 * as it should be is left alone, so that applying the setting at every start does not put its
 * next run off.
 */
class MaintenanceScheduleTest {

    private class FakeSlot : MaintenanceSlot {
        var job: ScheduledMaintenance? = null
        val calls = mutableListOf<String>()
        var failure: RuntimeException? = null

        override fun pending(): ScheduledMaintenance? = job

        override fun schedule(intervalMillis: Long) {
            calls += "schedule:$intervalMillis"
            failure?.let { throw it }
            job = ScheduledMaintenance(intervalMillis, persisted = true)
        }

        override fun cancel() {
            calls += "cancel"
            job = null
        }
    }

    private val slot = FakeSlot()
    private val schedule = MaintenanceSchedule(slot)

    @Test
    fun onSchedulesIntervalMatchedToLifetimeAndKeepsWhatIsScheduledAlready() {
        // 7 days (168 hours) -> every 6 hours.
        schedule.apply(enabled = true, lifetimeHours = 168)
        assertEquals(ScheduledMaintenance(6 * 60 * 60 * 1000L, persisted = true), slot.job)
        schedule.apply(enabled = true, lifetimeHours = 168)
        schedule.apply(enabled = true, lifetimeHours = 24)
        schedule.apply(enabled = true, lifetimeHours = 72)
        schedule.apply(enabled = true, lifetimeHours = 720)
        schedule.apply(enabled = true, lifetimeHours = 2160)
        assertEquals("scheduled once for all >=24h intervals, not again at every start", listOf("schedule:21600000"), slot.calls)

        // 12 hours -> every 1 hour.
        schedule.apply(enabled = true, lifetimeHours = 12)
        assertEquals(ScheduledMaintenance(60 * 60 * 1000L, persisted = true), slot.job)
        schedule.apply(enabled = true, lifetimeHours = 12)
        assertEquals(listOf("schedule:21600000", "schedule:3600000"), slot.calls)

        // 1 hour -> every 15 minutes.
        schedule.apply(enabled = true, lifetimeHours = 1)
        assertEquals(ScheduledMaintenance(15 * 60 * 1000L, persisted = true), slot.job)
        schedule.apply(enabled = true, lifetimeHours = 1)
        assertEquals(listOf("schedule:21600000", "schedule:3600000", "schedule:900000"), slot.calls)
    }

    @Test
    fun aJobScheduledDifferentlyIsReplaced() {
        slot.job = ScheduledMaintenance(15 * 60 * 1000L, persisted = false)
        schedule.apply(enabled = true, lifetimeHours = 168)
        assertEquals(listOf("schedule:21600000"), slot.calls)
        assertEquals(ScheduledMaintenance(MaintenanceSchedule.DEFAULT_INTERVAL_MILLIS, persisted = true), slot.job)
    }

    @Test
    fun offOrNeverCancels() {
        schedule.apply(enabled = true, lifetimeHours = 168)
        schedule.apply(enabled = true, lifetimeHours = 0)
        assertNull("Never cancels the periodic job", slot.job)

        schedule.apply(enabled = true, lifetimeHours = 1)
        assertEquals(ScheduledMaintenance(MaintenanceSchedule.MIN_INTERVAL_MILLIS, persisted = true), slot.job)
        schedule.apply(enabled = false, lifetimeHours = 1)
        assertNull(slot.job)
        assertEquals(listOf("schedule:21600000", "cancel", "schedule:900000", "cancel"), slot.calls)
    }

    @Test
    fun aPlatformThatRefusesStopsNothing() {
        slot.failure = IllegalStateException("too many jobs")
        schedule.apply(enabled = true, lifetimeHours = 168)
        assertNull(slot.job)
        schedule.apply(enabled = false, lifetimeHours = 168)
        assertEquals(listOf("schedule:21600000", "cancel"), slot.calls)
    }

    @Test
    fun pinnedLifetimeKeepsJobScheduledUnderNeverAndUsesShorterActiveLimit() {
        // Regular = Never (0), Pinned = 90 days (2160) -> scheduled every 6 hours.
        schedule.apply(enabled = true, lifetimeHours = 0, pinnedLifetimeHours = 2160)
        assertEquals(ScheduledMaintenance(MaintenanceSchedule.DEFAULT_INTERVAL_MILLIS, persisted = true), slot.job)

        // Regular = 1 hour (1), Pinned = 90 days (2160) -> shorter limit wins (every 15 minutes).
        schedule.apply(enabled = true, lifetimeHours = 1, pinnedLifetimeHours = 2160)
        assertEquals(ScheduledMaintenance(MaintenanceSchedule.MIN_INTERVAL_MILLIS, persisted = true), slot.job)

        // Both off (Never + Until unpinned) -> cancelled.
        schedule.apply(enabled = true, lifetimeHours = 0, pinnedLifetimeHours = 0)
        assertNull(slot.job)
    }
}
