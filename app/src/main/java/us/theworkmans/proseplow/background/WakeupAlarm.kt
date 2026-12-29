package us.theworkmans.proseplow.background

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Application-level host that handles wakeup alarm broadcasts and post-boot alarm re-registration
 * without exposing app stores, chats or settings to the `background` package.
 */
interface WakeupHost {
    /**
     * Called on the main thread when a scheduled wakeup alarm for [jobId] fires; [onHandedOff] is
     * invoked once foreground keep-alive startup (or refusal, or fast completion) is confirmed so
     * the receiver's broadcast wake-lock bridges cleanly into [AnswerService]'s wake-lock.
     */
    fun onWakeupAlarm(jobId: String, onHandedOff: () -> Unit = {})

    /**
     * Called on the main thread when `ACTION_BOOT_COMPLETED` arrives so armed wakeup alarms in the
     * unencrypted schedule index are re-registered with `AlarmManager`; [onFinished] is invoked
     * once re-registration completes.
     */
    fun onWakeupBootCompleted(onFinished: () -> Unit)

    /**
     * Called on the main thread when `ACTION_TIME_CHANGED` or `ACTION_TIMEZONE_CHANGED` arrives so
     * recurring wall-clock schedules recompute their next fire timestamp in the active time zone
     * and update `AlarmManager`; [onFinished] is invoked once complete.
     */
    fun onWakeupTimeChanged(onFinished: () -> Unit) = onWakeupBootCompleted(onFinished)
}

/**
 * Android `AlarmManager` scheduler for background wakeup jobs.
 *
 * Uses `setExactAndAllowWhileIdle` when `SCHEDULE_EXACT_ALARM` is permitted (always below Android
 * 12, and when `AlarmManager.canScheduleExactAlarms()` is true and not suppressed in Permissions on
 * Android 12+), falling back gracefully to `setAndAllowWhileIdle` whenever exact alarms are not
 * granted or were revoked.
 */
class AndroidWakeupAlarmScheduler(
    context: Context,
    private val allowsExactInApp: () -> Boolean = { true },
) {
    private val app = context.applicationContext
    private val alarmManager: AlarmManager?
        get() = app.getSystemService(AlarmManager::class.java)

    /** True when Android currently grants exact alarm scheduling at the OS level. */
    fun isOsExactAlarmGranted(): Boolean =
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            true
        } else {
            alarmManager?.canScheduleExactAlarms() == true
        }

    /** True when both Android and the app's Permissions gate currently permit exact alarms. */
    fun canScheduleExactAlarms(): Boolean = isOsExactAlarmGranted() && allowsExactInApp()

    /** Registers or updates a non-exported broadcast wakeup alarm for [jobId] at [fireAtWallMillis]. */
    fun schedule(jobId: String, fireAtWallMillis: Long) {
        if (!isSafeJobId(jobId)) return
        val manager = alarmManager ?: return
        val pending = pendingIntentFor(jobId, create = true) ?: return
        if (canScheduleExactAlarms()) {
            try {
                manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, fireAtWallMillis, pending)
                return
            } catch (_: SecurityException) {
                // Exact-alarm access was revoked concurrently; fall back to inexact idle-safe alarm.
            }
        }
        manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, fireAtWallMillis, pending)
    }

    /** Cancels any registered `AlarmManager` pending intent for [jobId]. */
    fun cancel(jobId: String) {
        if (!isSafeJobId(jobId)) return
        val pending = pendingIntentFor(jobId, create = false) ?: return
        alarmManager?.cancel(pending)
        pending.cancel()
    }

    private fun pendingIntentFor(jobId: String, create: Boolean): PendingIntent? {
        val intent = Intent(app, WakeupAlarmReceiver::class.java).apply {
            action = ACTION_WAKEUP_ALARM
            data = Uri.parse("$DATA_SCHEME://$DATA_HOST/$jobId")
            putExtra(EXTRA_JOB_ID, jobId)
        }
        val flags = if (create) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        }
        return PendingIntent.getBroadcast(app, 0, intent, flags)
    }

    companion object {
        const val ACTION_WAKEUP_ALARM: String = "us.theworkmans.proseplow.action.WAKEUP_ALARM"
        const val EXTRA_JOB_ID: String = "job_id"
        private const val DATA_SCHEME: String = "proseplow"
        private const val DATA_HOST: String = "wakeup"
        private val SAFE_ID = Regex("[A-Za-z0-9_-]{1,64}")

        internal fun isSafeJobId(jobId: String): Boolean = SAFE_ID.matches(jobId)
    }
}

/**
 * Non-exported receiver triggered exclusively by the app's immutable `PendingIntent` when an armed
 * wakeup alarm expires.
 */
class WakeupAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != AndroidWakeupAlarmReceiverAction) return
        val jobId = intent.getStringExtra(AndroidWakeupAlarmScheduler.EXTRA_JOB_ID) ?: return
        if (!AndroidWakeupAlarmScheduler.isSafeJobId(jobId)) return
        val host = context.applicationContext as? WakeupHost ?: return
        val pendingResult = goAsync()
        val finished = AtomicBoolean(false)
        host.onWakeupAlarm(jobId) {
            if (finished.compareAndSet(false, true)) {
                pendingResult?.finish()
            }
        }
    }
}

private const val AndroidWakeupAlarmReceiverAction: String = AndroidWakeupAlarmScheduler.ACTION_WAKEUP_ALARM

/**
 * Non-exported receiver that re-registers armed `AlarmManager` wakeup entries from the minimal
 * unencrypted schedule index after a phone restart (`Intent.ACTION_BOOT_COMPLETED`) or system
 * clock / time-zone change (`Intent.ACTION_TIME_CHANGED`, `Intent.ACTION_TIMEZONE_CHANGED`).
 */
class WakeupBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val host = context.applicationContext as? WakeupHost ?: return
        when (action) {
            Intent.ACTION_BOOT_COMPLETED -> {
                val pendingResult = goAsync()
                host.onWakeupBootCompleted {
                    pendingResult?.finish()
                }
            }
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            -> {
                val pendingResult = goAsync()
                host.onWakeupTimeChanged {
                    pendingResult?.finish()
                }
            }
        }
    }
}
