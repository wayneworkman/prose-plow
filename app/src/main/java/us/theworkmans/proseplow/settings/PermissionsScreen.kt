package us.theworkmans.proseplow.settings

import android.Manifest
import android.app.AlarmManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import us.theworkmans.proseplow.R
import us.theworkmans.proseplow.ui.AppToasts
import us.theworkmans.proseplow.ui.LocalNetworkPermission
import us.theworkmans.proseplow.ui.ProtectWindow
import java.util.Collections
import java.util.EnumSet

/**
 * Process-scoped Android implementation of [RuntimePermissionPlatform].
 *
 * Permissions queued via `Context.revokeSelfPermissionOnKill` continue to be reported as granted by
 * `PackageManager` until the app's process ends (after locking and leaving the screen). Holding the
 * pending-revocation set at the application-container level ensures Prose Plow refuses to use a
 * removed capability immediately across screen changes and same-process re-unlocks until Android
 * completes the revocation.
 */
class AndroidRuntimePermissionPlatform private constructor(
    private val app: Context?,
    private val sdkIntProvider: () -> Int,
    private val osPermissionProbe: ((ManagedPermissionId) -> Boolean)?,
    private val clearReadyNotification: () -> Unit,
    private val stopActiveVoiceInput: () -> Unit,
    private val rescheduleActiveTimers: () -> Unit,
) : RuntimePermissionPlatform {
    constructor(
        context: Context,
        clearReadyNotification: () -> Unit = {},
        stopActiveVoiceInput: () -> Unit = {},
        rescheduleActiveTimers: () -> Unit = {},
    ) : this(
        app = context.applicationContext,
        sdkIntProvider = { Build.VERSION.SDK_INT },
        osPermissionProbe = null,
        clearReadyNotification = clearReadyNotification,
        stopActiveVoiceInput = stopActiveVoiceInput,
        rescheduleActiveTimers = rescheduleActiveTimers,
    )

    internal constructor(
        sdkInt: Int,
        isOsGranted: (ManagedPermissionId) -> Boolean,
        clearReadyNotification: () -> Unit = {},
        stopActiveVoiceInput: () -> Unit = {},
        rescheduleActiveTimers: () -> Unit = {},
    ) : this(
        app = null,
        sdkIntProvider = { sdkInt },
        osPermissionProbe = isOsGranted,
        clearReadyNotification = clearReadyNotification,
        stopActiveVoiceInput = stopActiveVoiceInput,
        rescheduleActiveTimers = rescheduleActiveTimers,
    )

    private val pendingKillRevocations: MutableSet<ManagedPermissionId> =
        Collections.synchronizedSet(EnumSet.noneOf(ManagedPermissionId::class.java))

    @Volatile
    private var pre33NotificationsBlocked: Boolean = false

    @Volatile
    private var pre33MicrophoneBlocked: Boolean = false

    @Volatile
    private var exactAlarmsBlocked: Boolean = false

    override val sdkInt: Int
        get() = sdkIntProvider()

    /** True when optional notifications are not blocked by an in-app removal or pre-API-33 block. */
    fun allowsAppNotifications(): Boolean =
        ManagedPermissionId.NOTIFICATIONS !in pendingKillRevocations && !pre33NotificationsBlocked

    /** True when microphone voice input is not blocked by an in-app removal or pre-API-33 block. */
    fun allowsMicrophone(): Boolean =
        ManagedPermissionId.MICROPHONE !in pendingKillRevocations && !pre33MicrophoneBlocked

    /** True when exact alarms are not blocked by an in-app removal in Permissions. */
    fun allowsExactAlarms(): Boolean = !exactAlarmsBlocked

    override fun onPre33NotificationsBlockedInApp(blocked: Boolean) {
        pre33NotificationsBlocked = blocked
        if (blocked) {
            clearReadyNotification()
        }
    }

    override fun onPre33MicrophoneBlockedInApp(blocked: Boolean) {
        pre33MicrophoneBlocked = blocked
        if (blocked) {
            stopActiveVoiceInput()
        }
    }

    override fun onExactAlarmsBlockedInApp(blocked: Boolean) {
        val changed = exactAlarmsBlocked != blocked
        exactAlarmsBlocked = blocked
        if (changed) {
            rescheduleActiveTimers()
        }
    }

    override fun ensureMicrophoneRevokeOnKill() {
        if (isOsPermissionGranted(ManagedPermissionId.MICROPHONE)) {
            requestRevokeOnKill(Manifest.permission.RECORD_AUDIO)
        }
    }

    override fun isOsPermissionGranted(id: ManagedPermissionId): Boolean {
        osPermissionProbe?.let { return it(id) }
        val context = checkNotNull(app)
        return when (id) {
            ManagedPermissionId.NOTIFICATIONS -> {
                val runtimeGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                    ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
                runtimeGranted && NotificationManagerCompat.from(context).areNotificationsEnabled()
            }
            ManagedPermissionId.LOCAL_NETWORK -> {
                Build.VERSION.SDK_INT >= LocalNetworkPermission.ANDROID_17_API &&
                    LocalNetworkPermission.isOsGranted(context)
            }
            ManagedPermissionId.MICROPHONE -> {
                ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            }
            ManagedPermissionId.EXACT_ALARMS -> {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    context.getSystemService(AlarmManager::class.java)?.canScheduleExactAlarms() == true
            }
        }
    }

    override fun isPendingKillRevocation(id: ManagedPermissionId): Boolean =
        id in pendingKillRevocations

    override fun clearPendingKillRevocation(id: ManagedPermissionId) {
        pendingKillRevocations.remove(id)
        if (id == ManagedPermissionId.LOCAL_NETWORK) {
            LocalNetworkPermission.syncWithOsGrant(osGranted = false)
        }
    }

    override fun revokeOnKillAndBlockInSession(id: ManagedPermissionId) {
        pendingKillRevocations.add(id)
        when (id) {
            ManagedPermissionId.NOTIFICATIONS -> {
                clearReadyNotification()
                requestRevokeOnKill(Manifest.permission.POST_NOTIFICATIONS)
            }
            ManagedPermissionId.LOCAL_NETWORK -> {
                LocalNetworkPermission.markRemovedUntilKill()
                requestRevokeOnKill(LocalNetworkPermission.PERMISSION)
            }
            ManagedPermissionId.MICROPHONE -> {
                stopActiveVoiceInput()
                requestRevokeOnKill(Manifest.permission.RECORD_AUDIO)
            }
            ManagedPermissionId.EXACT_ALARMS -> {
                onExactAlarmsBlockedInApp(true)
            }
        }
    }

    private fun requestRevokeOnKill(permission: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && app != null) {
            try {
                app.revokeSelfPermissionOnKill(permission)
            } catch (_: RuntimeException) {
                // Android throws if the permission was revoked concurrently; the in-app block still holds.
            }
        }
    }
}

/**
 * Opens Android's system App info screen for this application package so a user on Android 9 to 12
 * can switch off notifications at the OS level as well.
 *
 * @return false when no system settings activity handled the intent.
 */
fun openSystemAppInfo(context: Context): Boolean = try {
    val intent = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.fromParts("package", context.packageName, null),
    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    context.startActivity(intent)
    true
} catch (_: ActivityNotFoundException) {
    false
} catch (_: SecurityException) {
    false
}

/**
 * Opens Android 12+'s system Alarms & reminders special-access screen for this package so the user
 * can grant or revoke `SCHEDULE_EXACT_ALARM`, falling back to [openSystemAppInfo] if no dedicated
 * screen handles the action.
 */
fun openSystemExactAlarmSettings(context: Context): Boolean {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        try {
            val intent = Intent(
                Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                Uri.fromParts("package", context.packageName, null),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            return true
        } catch (_: ActivityNotFoundException) {
            // Fall through to system App info below.
        } catch (_: SecurityException) {
            // Fall through to system App info below.
        }
    }
    return openSystemAppInfo(context)
}

/**
 * Dedicated remove-only Permissions sub-panel opened from Settings -> Security: shows each
 * revocable permission's current status, its encrypted last-used timestamp (`files/settings.enc`),
 * and a `"Remove"` action when granted (never an `"Add"` action).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PermissionsScreen(
    viewModel: PermissionsViewModel,
    onBack: () -> Unit,
    onLockNow: () -> Unit,
    onOpenAppInfo: (Context) -> Boolean = ::openSystemAppInfo,
    onOpenExactAlarmSettings: (Context) -> Boolean = ::openSystemExactAlarmSettings,
) {
    ProtectWindow()
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val appInfoUnavailable = stringResource(R.string.permissions_app_info_unavailable)
    val exactAlarmsUnavailable = stringResource(R.string.timers_exact_alarm_unavailable)

    LifecycleResumeEffect(viewModel) {
        viewModel.refresh()
        onPauseOrDispose { }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.permissions_title), modifier = Modifier.semantics { heading() }) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = stringResource(R.string.back))
                    }
                },
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                stringResource(R.string.permissions_intro),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            for (item in state.items) {
                PermissionAuditCard(
                    item = item,
                    onRemove = { viewModel.removePermission(item.id) },
                    onLockNow = onLockNow,
                    onOpenAppInfo = {
                        if (item.id == ManagedPermissionId.EXACT_ALARMS) {
                            if (!onOpenExactAlarmSettings(context)) {
                                AppToasts.show(context, exactAlarmsUnavailable)
                            }
                        } else if (!onOpenAppInfo(context)) {
                            AppToasts.show(context, appInfoUnavailable)
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun PermissionAuditCard(
    item: PermissionAuditItem,
    onRemove: () -> Unit,
    onLockNow: () -> Unit,
    onOpenAppInfo: () -> Unit,
) {
    val title = stringResource(
        when (item.id) {
            ManagedPermissionId.NOTIFICATIONS -> R.string.permission_notifications_title
            ManagedPermissionId.LOCAL_NETWORK -> R.string.permission_local_network_title
            ManagedPermissionId.MICROPHONE -> R.string.permission_microphone_title
            ManagedPermissionId.EXACT_ALARMS -> R.string.permission_exact_alarms_title
        },
    )
    val support = stringResource(
        when (item.id) {
            ManagedPermissionId.NOTIFICATIONS -> R.string.permission_notifications_support
            ManagedPermissionId.LOCAL_NETWORK -> R.string.permission_local_network_support
            ManagedPermissionId.MICROPHONE -> R.string.permission_microphone_support
            ManagedPermissionId.EXACT_ALARMS -> R.string.permission_exact_alarms_support
        },
    )
    val statusText = stringResource(
        when (item.status) {
            PermissionGrantStatus.Granted -> R.string.permissions_status_granted
            PermissionGrantStatus.NotGranted -> R.string.permissions_status_not_granted
            PermissionGrantStatus.RemovedWhenLocked -> R.string.permissions_status_removed_when_locked
            PermissionGrantStatus.BlockedInApp -> R.string.permissions_status_blocked_in_app
            PermissionGrantStatus.NotSeparateOnThisAndroid -> R.string.permissions_status_not_separate
        },
    )
    val statusColor = when (item.status) {
        PermissionGrantStatus.Granted -> MaterialTheme.colorScheme.primary
        PermissionGrantStatus.RemovedWhenLocked,
        PermissionGrantStatus.BlockedInApp,
        -> MaterialTheme.colorScheme.tertiary
        PermissionGrantStatus.NotGranted,
        PermissionGrantStatus.NotSeparateOnThisAndroid,
        -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.medium)
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(title, style = MaterialTheme.typography.titleMedium)
        Text(
            support,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Column(
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                statusText,
                style = MaterialTheme.typography.labelLarge,
                color = statusColor,
            )
            if (item.status == PermissionGrantStatus.RemovedWhenLocked) {
                Text(
                    stringResource(R.string.permissions_removed_when_locked_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else if (item.status == PermissionGrantStatus.BlockedInApp) {
                Text(
                    stringResource(
                        when (item.id) {
                            ManagedPermissionId.MICROPHONE -> R.string.permission_microphone_blocked_in_app_note
                            ManagedPermissionId.EXACT_ALARMS -> R.string.permission_exact_alarms_blocked_in_app_note
                            else -> R.string.permissions_blocked_in_app_note
                        },
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        if (item.showLastUsed) {
            val lastUsedText = if (item.formattedLastUsed != null) {
                stringResource(R.string.permissions_last_used, item.formattedLastUsed)
            } else {
                stringResource(R.string.permissions_never_used)
            }
            Text(
                lastUsedText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        when {
            item.canRemove -> {
                val removeDescription = stringResource(R.string.permissions_remove_named, title)
                OutlinedButton(
                    onClick = onRemove,
                    modifier = Modifier.semantics { contentDescription = removeDescription },
                ) {
                    Text(stringResource(R.string.permissions_remove))
                }
            }
            item.showLockToFinish -> {
                OutlinedButton(onClick = onLockNow) {
                    Text(stringResource(R.string.permissions_lock_to_finish))
                }
            }
            item.showOpenAppInfo -> {
                OutlinedButton(onClick = onOpenAppInfo) {
                    Text(
                        stringResource(
                            if (item.id == ManagedPermissionId.EXACT_ALARMS) {
                                R.string.permissions_open_exact_alarms
                            } else {
                                R.string.permissions_open_app_info
                            },
                        ),
                    )
                }
            }
        }
    }
}
