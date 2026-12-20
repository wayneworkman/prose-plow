package us.theworkmans.proseplow.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

/**
 * Android 17 (API 37) runtime permission check for local-network connections
 * (`android.permission.ACCESS_LOCAL_NETWORK`). On Android 16 and older no separate local-network
 * runtime permission exists.
 */
object LocalNetworkPermission {

    const val ANDROID_17_API: Int = 37
    const val PERMISSION: String = Manifest.permission.ACCESS_LOCAL_NETWORK

    /** True when the platform needs no separate local-network permission or the user has granted it. */
    fun isGranted(context: Context): Boolean =
        Build.VERSION.SDK_INT < ANDROID_17_API ||
            ContextCompat.checkSelfPermission(context, PERMISSION) == PackageManager.PERMISSION_GRANTED
}
