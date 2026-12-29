package us.theworkmans.proseplow.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

/**
 * Android 17 (API 37) runtime permission check and in-process revocation flag for local-network
 * connections (`android.permission.ACCESS_LOCAL_NETWORK`). On Android 16 and older no separate
 * local-network runtime permission exists.
 */
object LocalNetworkPermission {

    const val ANDROID_17_API: Int = 37
    const val PERMISSION: String = Manifest.permission.ACCESS_LOCAL_NETWORK

    @Volatile
    private var removedUntilKill: Boolean = false

    /** True when the platform needs no separate local-network permission or Android currently holds it granted. */
    fun isOsGranted(context: Context): Boolean =
        Build.VERSION.SDK_INT < ANDROID_17_API ||
            ContextCompat.checkSelfPermission(context, PERMISSION) == PackageManager.PERMISSION_GRANTED

    /** True while the user has removed local-network access in the Permissions panel and the process has not yet ended. */
    fun isRemovedUntilKill(): Boolean = removedUntilKill

    /** Blocks local-network access in the current process immediately after `revokeSelfPermissionOnKill` is requested. */
    fun markRemovedUntilKill() {
        removedUntilKill = true
    }

    /** Clears the in-process removal flag once Android reports that the system permission is no longer granted. */
    fun syncWithOsGrant(osGranted: Boolean) {
        if (!osGranted) removedUntilKill = false
    }

    /** True when local-network connections are permitted by both Android and this process's revocation state. */
    fun isGranted(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < ANDROID_17_API) return true
        val osGranted = isOsGranted(context)
        syncWithOsGrant(osGranted)
        return osGranted && !removedUntilKill
    }
}
