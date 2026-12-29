package us.theworkmans.proseplow.background

/**
 * The one periodic job of the app as the platform holds it: whether it is scheduled, and with
 * what. Implemented over Android's job scheduler ([AndroidMaintenanceSlot]); the unit tests use
 * a fake.
 */
interface MaintenanceSlot {
    /** The job as it is scheduled now, or null when it is not. */
    fun pending(): ScheduledMaintenance?

    /** Schedules the job, every [intervalMillis] and kept across restarts of the phone, in place of any before it. */
    fun schedule(intervalMillis: Long)

    /** Cancels the job; nothing when it is not scheduled. */
    fun cancel()
}

/**
 * What a scheduled job looks like to [MaintenanceSchedule].
 *
 * @property intervalMillis how often it runs.
 * @property persisted it is kept across restarts of the phone.
 */
data class ScheduledMaintenance(val intervalMillis: Long, val persisted: Boolean)

/**
 * The rules of the background maintenance job, in plain Kotlin: with the setting on and a finite
 * chat lifetime chosen, it is scheduled across restarts at an interval suited to that lifetime
 * (every [MIN_INTERVAL_MILLIS] for 1 hour, [HOURLY_INTERVAL_MILLIS] for 12 hours, and
 * [DEFAULT_INTERVAL_MILLIS] for 24 hours and longer); with the setting off or the lifetime set
 * to Never (0), it is cancelled, so that nothing of the app runs in the background. A job that
 * is scheduled already as it should be is left alone: scheduling it again would put its next run
 * off by a whole period, and this is applied at every start of the app. One scheduled
 * differently (by an earlier version or for an earlier lifetime) is replaced.
 *
 * A failure of the platform's scheduler (it refuses, or throws) is swallowed: the setting stays as
 * it is stored, and the next start tries again. Nothing here may stop the lock.
 */
class MaintenanceSchedule(private val slot: MaintenanceSlot) {

    /**
     * Makes the schedule follow [enabled], [lifetimeHours] (0 for Never) and
     * [pinnedLifetimeHours] (0 for Until unpinned). Blocking (a call into the system); never
     * throws.
     */
    fun apply(enabled: Boolean, lifetimeHours: Int, pinnedLifetimeHours: Int = 0) {
        try {
            val interval = intervalMillis(enabled, lifetimeHours, pinnedLifetimeHours)
            if (interval == null) {
                slot.cancel()
                return
            }
            if (slot.pending() == ScheduledMaintenance(interval, persisted = true)) return
            slot.schedule(interval)
        } catch (_: RuntimeException) {
            // See the class comment.
        }
    }

    companion object {
        /** Every fifteen minutes (Android's shortest periodic job interval), for the 1-hour limit. */
        const val MIN_INTERVAL_MILLIS: Long = 15 * 60 * 1000L

        /** Every hour, for the 12-hour limit. */
        const val HOURLY_INTERVAL_MILLIS: Long = 60 * 60 * 1000L

        /** Every six hours, for limits of 24 hours and longer. */
        const val DEFAULT_INTERVAL_MILLIS: Long = 6 * 60 * 60 * 1000L

        /**
         * The shorter positive lifetime among [lifetimeHours] and [pinnedLifetimeHours], or 0
         * when neither is finite.
         */
        fun effectiveLifetimeHours(lifetimeHours: Int, pinnedLifetimeHours: Int = 0): Int = when {
            lifetimeHours > 0 && pinnedLifetimeHours > 0 -> minOf(lifetimeHours, pinnedLifetimeHours)
            lifetimeHours > 0 -> lifetimeHours
            pinnedLifetimeHours > 0 -> pinnedLifetimeHours
            else -> 0
        }

        /**
         * How often the job runs for [enabled], [lifetimeHours] (0 for Never) and
         * [pinnedLifetimeHours] (0 for Until unpinned), or null when no job is to run.
         */
        fun intervalMillis(enabled: Boolean, lifetimeHours: Int, pinnedLifetimeHours: Int = 0): Long? {
            val activeHours = effectiveLifetimeHours(lifetimeHours, pinnedLifetimeHours)
            return when {
                !enabled || activeHours <= 0 -> null
                activeHours <= 1 -> MIN_INTERVAL_MILLIS
                activeHours <= 12 -> HOURLY_INTERVAL_MILLIS
                else -> DEFAULT_INTERVAL_MILLIS
            }
        }
    }
}
