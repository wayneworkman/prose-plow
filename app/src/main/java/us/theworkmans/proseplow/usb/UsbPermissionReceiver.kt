package us.theworkmans.proseplow.usb

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import androidx.core.content.IntentCompat
import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Non-exported receiver (`android:exported="false"`) invoked solely by the app's own mutable
 * explicit [android.app.PendingIntent] when Android's `UsbManager.requestPermission` dialog
 * finishes on this phone.
 */
class UsbPermissionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_USB_PERMISSION) return
        val device = IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
        UsbPermissionWaiters.complete(device?.deviceName, granted)
    }

    companion object {
        const val ACTION_USB_PERMISSION: String = "us.theworkmans.proseplow.action.USB_PERMISSION"
    }
}

/**
 * Thread-safe registry pairing an active `UsbManager.requestPermission` request with its
 * non-exported [UsbPermissionReceiver] callback.
 */
internal object UsbPermissionWaiters {

    private data class Entry(
        val id: Long,
        val deviceName: String,
        val deferred: CompletableDeferred<Boolean>,
    )

    private val nextId = AtomicLong(1L)
    private val waiters = ConcurrentHashMap<Long, Entry>()

    fun register(deviceName: String): Pair<Long, CompletableDeferred<Boolean>> {
        val id = nextId.getAndIncrement()
        val deferred = CompletableDeferred<Boolean>()
        waiters[id] = Entry(id, deviceName, deferred)
        return id to deferred
    }

    fun unregister(id: Long) {
        waiters.remove(id)
    }

    fun complete(deviceName: String?, granted: Boolean) {
        for ((id, entry) in waiters.entries) {
            if (deviceName == null || entry.deviceName == deviceName) {
                if (waiters.remove(id, entry)) {
                    entry.deferred.complete(granted)
                }
            }
        }
    }
}
