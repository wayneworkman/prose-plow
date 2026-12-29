package us.theworkmans.proseplow.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import us.theworkmans.proseplow.data.AppSettings
import us.theworkmans.proseplow.data.SettingsStore
import us.theworkmans.proseplow.ui.LocalNetworkPermission

/**
 * Runtime or revocable system permissions audited in the Permissions sub-panel under Security
 * settings. Each entry maps to a stable lowercase key in [AppSettings.permissionLastUsedMillis]
 * (`files/settings.enc`).
 */
enum class ManagedPermissionId(val storageKey: String) {
    /** Posting foreground-service and answer-ready status notifications (`POST_NOTIFICATIONS` on Android 13+). */
    NOTIFICATIONS(AppSettings.PERMISSION_NOTIFICATIONS),

    /** Contacting LAN MediaWiki endpoints, LAN TLS certificates or LAN web pages (`ACCESS_LOCAL_NETWORK` on Android 17+). */
    LOCAL_NETWORK(AppSettings.PERMISSION_LOCAL_NETWORK),

    /** Recording 16 kHz mono audio in memory for on-device English voice input (`RECORD_AUDIO`). */
    MICROPHONE(AppSettings.PERMISSION_MICROPHONE),

    /** Punctual background countdown wakeup alarms (`SCHEDULE_EXACT_ALARM` on Android 12+). */
    EXACT_ALARMS(AppSettings.PERMISSION_EXACT_ALARMS),
}

/** Current grant or removal state of one [ManagedPermissionId] on the running Android version. */
sealed interface PermissionGrantStatus {
    /** Granted at the OS level and active in Prose Plow; offers the remove action. */
    data object Granted : PermissionGrantStatus

    /** Not granted at the OS level; no action button is offered (permissions are never added here). */
    data object NotGranted : PermissionGrantStatus

    /**
     * Blocked immediately inside Prose Plow and queued via `Context.revokeSelfPermissionOnKill` so
     * Android removes the OS grant once the app locks and ends its process.
     */
    data object RemovedWhenLocked : PermissionGrantStatus

    /**
     * Blocked immediately inside Prose Plow on Android 9 to 12 (API 28 to 32), where notifications
     * have no runtime permission for the app to self-revoke and are switched off in system App info.
     */
    data object BlockedInApp : PermissionGrantStatus

    /** Not a separate runtime permission on the device's Android version (such as Local network below Android 17). */
    data object NotSeparateOnThisAndroid : PermissionGrantStatus
}

/**
 * Immutable UI row model for one audited permission on [PermissionsScreen].
 *
 * @property id which permission this row represents.
 * @property status current grant, removal or platform-applicability state.
 * @property lastUsedMillis last-used timestamp from `files/settings.enc`, or null when never used.
 * @property formattedLastUsed [lastUsedMillis] formatted in the user's locale when applicable, or null.
 */
data class PermissionAuditItem(
    val id: ManagedPermissionId,
    val status: PermissionGrantStatus,
    val lastUsedMillis: Long?,
    val formattedLastUsed: String?,
) {
    /** True when the `"Remove"` button is offered (never an `"Add"` button). */
    val canRemove: Boolean
        get() = status == PermissionGrantStatus.Granted

    /** True when the one-tap `"Lock now to finish removing"` shortcut is offered. */
    val showLockToFinish: Boolean
        get() = status == PermissionGrantStatus.RemovedWhenLocked

    /** True when the `"Open system App info"` fallback button is offered on Android 9 to 12. */
    val showOpenAppInfo: Boolean
        get() = status == PermissionGrantStatus.BlockedInApp

    /** True when `"Last used: {time}"` or `"Never used"` applies on this Android version. */
    val showLastUsed: Boolean
        get() = status != PermissionGrantStatus.NotSeparateOnThisAndroid
}

/** Concise counts displayed on the `"Permissions"` row under Security on [SettingsScreen]. */
data class PermissionsSummary(
    val grantedCount: Int = 0,
    val removedWhenLockedCount: Int = 0,
    val blockedInAppCount: Int = 0,
)

/** Immutable screen state published by [PermissionsViewModel]. */
data class PermissionsUiState(
    val items: List<PermissionAuditItem> = emptyList(),
) {
    /** Summary counts derived from [items] for the `"Permissions"` row in Settings. */
    val summary: PermissionsSummary
        get() = PermissionsSummary(
            grantedCount = items.count { it.status == PermissionGrantStatus.Granted },
            removedWhenLockedCount = items.count { it.status == PermissionGrantStatus.RemovedWhenLocked },
            blockedInAppCount = items.count { it.status == PermissionGrantStatus.BlockedInApp },
        )
}

/**
 * Seam isolating Android `PackageManager`, `NotificationManagerCompat` and
 * `Context.revokeSelfPermissionOnKill` calls from [PermissionsViewModel] so grant and revocation
 * transitions across API 28 to 32, API 33 to 36 and API 37+ are unit-tested on the JVM.
 */
interface RuntimePermissionPlatform {
    /** Running Android SDK level (`Build.VERSION.SDK_INT`). */
    val sdkInt: Int

    /** True when Android currently holds [id] granted/enabled at the OS level. */
    fun isOsPermissionGranted(id: ManagedPermissionId): Boolean

    /** True when [id] has been queued for `revokeSelfPermissionOnKill` in this process. */
    fun isPendingKillRevocation(id: ManagedPermissionId): Boolean

    /** Clears the in-process pending-revocation flag for [id] once the OS grant is already gone. */
    fun clearPendingKillRevocation(id: ManagedPermissionId)

    /**
     * Immediately blocks [id] in the current session and requests `Context.revokeSelfPermissionOnKill`
     * on Android 13 and later so the OS grant is stripped when the process ends after locking.
     */
    fun revokeOnKillAndBlockInSession(id: ManagedPermissionId)

    /** Updates the process-level in-app notification suppression state used on Android 9 to 12. */
    fun onPre33NotificationsBlockedInApp(blocked: Boolean)

    /** Updates the process-level in-app microphone suppression state used on Android 9 to 12. */
    fun onPre33MicrophoneBlockedInApp(blocked: Boolean) {}

    /** Updates the process-level in-app exact-alarm suppression state used on Android 12 and later. */
    fun onExactAlarmsBlockedInApp(blocked: Boolean) {}

    /**
     * Registers `Context.revokeSelfPermissionOnKill` for `RECORD_AUDIO` on Android 13+ without
     * blocking microphone use in the current unlocked session, so locking and ending the process
     * automatically strips the OS grant.
     */
    fun ensureMicrophoneRevokeOnKill() {}
}

/**
 * ViewModel for the remove-only Permissions sub-panel under Security settings.
 *
 * Inspects current OS grant states via [platform], combines them with encrypted last-used
 * timestamps and pre-API-33 notification suppression from [settings], refreshes whenever the screen
 * resumes (`ON_RESUME`), and executes immediate in-session blocking plus self-revocation when the
 * user taps `"Remove"`. No method exists to request or add any permission here.
 */
class PermissionsViewModel(
    private val settings: SettingsStore,
    private val platform: RuntimePermissionPlatform,
    private val formatTimestamp: (Long) -> String,
) : ViewModel() {

    private val _state = MutableStateFlow(PermissionsUiState())
    val state: StateFlow<PermissionsUiState> = _state.asStateFlow()

    init {
        refresh()
        viewModelScope.launch {
            settings.settings.collect { stored ->
                publishFor(stored)
            }
        }
    }

    /**
     * Re-queries OS permission grant states (called on initial load, after `"Remove"`, and on
     * `ON_RESUME` when returning from system App info) and publishes the updated [PermissionsUiState].
     */
    fun refresh() {
        publishFor(settings.settings.value)
    }

    /**
     * Removes [id] immediately inside Prose Plow and schedules OS-level self-revocation on Android
     * 13+ (`revokeSelfPermissionOnKill`), or records persistent in-app notification blocking on
     * Android 9 to 12 where no runtime notification permission exists.
     */
    fun removePermission(id: ManagedPermissionId) {
        val current = _state.value.items.firstOrNull { it.id == id } ?: return
        if (current.status != PermissionGrantStatus.Granted) return

        when (id) {
            ManagedPermissionId.NOTIFICATIONS -> {
                if (platform.sdkInt >= FIRST_RUNTIME_REVOKE_SDK) {
                    platform.revokeOnKillAndBlockInSession(ManagedPermissionId.NOTIFICATIONS)
                    // Keep notificationsAsked = true (BG-09) so starting an answer never auto-prompts again.
                    settings.update(urgent = true) { it.withNotificationsAsked() }
                } else {
                    platform.onPre33NotificationsBlockedInApp(true)
                    settings.update(urgent = true) {
                        it.withNotificationsAsked().withNotificationsSuppressed(true)
                    }
                }
            }
            ManagedPermissionId.LOCAL_NETWORK -> {
                if (platform.sdkInt >= LocalNetworkPermission.ANDROID_17_API) {
                    platform.revokeOnKillAndBlockInSession(ManagedPermissionId.LOCAL_NETWORK)
                }
            }
            ManagedPermissionId.MICROPHONE -> {
                if (platform.sdkInt >= FIRST_RUNTIME_REVOKE_SDK) {
                    platform.revokeOnKillAndBlockInSession(ManagedPermissionId.MICROPHONE)
                } else {
                    platform.onPre33MicrophoneBlockedInApp(true)
                    settings.update(urgent = true) { it.withMicrophoneSuppressed(true) }
                }
            }
            ManagedPermissionId.EXACT_ALARMS -> {
                if (platform.sdkInt >= FIRST_EXACT_ALARM_SDK) {
                    platform.onExactAlarmsBlockedInApp(true)
                    settings.update(urgent = true) { it.withExactAlarmsSuppressed(true) }
                }
            }
        }
        refresh()
    }

    private fun publishFor(stored: AppSettings) {
        var effectiveStored = stored
        val items = ManagedPermissionId.entries.map { id ->
            val status = resolveStatus(id, effectiveStored) { transform ->
                settings.update(urgent = true, transform = transform)
                effectiveStored = settings.settings.value
            }
            val lastUsed = effectiveStored.permissionLastUsed(id.storageKey)
            val formatted = if (status != PermissionGrantStatus.NotSeparateOnThisAndroid && lastUsed != null) {
                formatTimestamp(lastUsed)
            } else {
                null
            }
            PermissionAuditItem(
                id = id,
                status = status,
                lastUsedMillis = lastUsed,
                formattedLastUsed = formatted,
            )
        }
        _state.value = PermissionsUiState(items = items)
    }

    private fun resolveStatus(
        id: ManagedPermissionId,
        stored: AppSettings,
        updateSettings: ((AppSettings) -> AppSettings) -> Unit,
    ): PermissionGrantStatus = when (id) {
        ManagedPermissionId.NOTIFICATIONS -> {
            val osGranted = platform.isOsPermissionGranted(ManagedPermissionId.NOTIFICATIONS)
            if (!osGranted) {
                platform.clearPendingKillRevocation(ManagedPermissionId.NOTIFICATIONS)
                platform.onPre33NotificationsBlockedInApp(false)
                if (stored.notificationsSuppressed) {
                    updateSettings { it.withNotificationsSuppressed(false) }
                }
                PermissionGrantStatus.NotGranted
            } else if (platform.sdkInt >= FIRST_RUNTIME_REVOKE_SDK) {
                if (stored.notificationsSuppressed) {
                    // Migrate an Android 9-12 in-app block after an OS upgrade to Android 13+.
                    platform.revokeOnKillAndBlockInSession(ManagedPermissionId.NOTIFICATIONS)
                    updateSettings { it.withNotificationsSuppressed(false) }
                }
                if (platform.isPendingKillRevocation(ManagedPermissionId.NOTIFICATIONS)) {
                    PermissionGrantStatus.RemovedWhenLocked
                } else {
                    PermissionGrantStatus.Granted
                }
            } else {
                platform.onPre33NotificationsBlockedInApp(stored.notificationsSuppressed)
                if (stored.notificationsSuppressed) {
                    PermissionGrantStatus.BlockedInApp
                } else {
                    PermissionGrantStatus.Granted
                }
            }
        }
        ManagedPermissionId.LOCAL_NETWORK -> {
            if (platform.sdkInt < LocalNetworkPermission.ANDROID_17_API) {
                PermissionGrantStatus.NotSeparateOnThisAndroid
            } else {
                val osGranted = platform.isOsPermissionGranted(ManagedPermissionId.LOCAL_NETWORK)
                if (!osGranted) {
                    platform.clearPendingKillRevocation(ManagedPermissionId.LOCAL_NETWORK)
                    PermissionGrantStatus.NotGranted
                } else if (platform.isPendingKillRevocation(ManagedPermissionId.LOCAL_NETWORK)) {
                    PermissionGrantStatus.RemovedWhenLocked
                } else {
                    PermissionGrantStatus.Granted
                }
            }
        }
        ManagedPermissionId.MICROPHONE -> {
            val osGranted = platform.isOsPermissionGranted(ManagedPermissionId.MICROPHONE)
            if (!osGranted) {
                platform.clearPendingKillRevocation(ManagedPermissionId.MICROPHONE)
                platform.onPre33MicrophoneBlockedInApp(false)
                if (stored.microphoneSuppressed) {
                    updateSettings { it.withMicrophoneSuppressed(false) }
                }
                PermissionGrantStatus.NotGranted
            } else if (platform.sdkInt >= FIRST_RUNTIME_REVOKE_SDK) {
                platform.ensureMicrophoneRevokeOnKill()
                if (stored.microphoneSuppressed) {
                    platform.revokeOnKillAndBlockInSession(ManagedPermissionId.MICROPHONE)
                    updateSettings { it.withMicrophoneSuppressed(false) }
                }
                if (platform.isPendingKillRevocation(ManagedPermissionId.MICROPHONE)) {
                    PermissionGrantStatus.RemovedWhenLocked
                } else {
                    PermissionGrantStatus.Granted
                }
            } else {
                platform.onPre33MicrophoneBlockedInApp(stored.microphoneSuppressed)
                if (stored.microphoneSuppressed) {
                    PermissionGrantStatus.BlockedInApp
                } else {
                    PermissionGrantStatus.Granted
                }
            }
        }
        ManagedPermissionId.EXACT_ALARMS -> {
            if (platform.sdkInt < FIRST_EXACT_ALARM_SDK) {
                PermissionGrantStatus.NotSeparateOnThisAndroid
            } else {
                val osGranted = platform.isOsPermissionGranted(ManagedPermissionId.EXACT_ALARMS)
                if (!osGranted) {
                    platform.onExactAlarmsBlockedInApp(false)
                    if (stored.exactAlarmsSuppressed) {
                        updateSettings { it.withExactAlarmsSuppressed(false) }
                    }
                    PermissionGrantStatus.NotGranted
                } else {
                    platform.onExactAlarmsBlockedInApp(stored.exactAlarmsSuppressed)
                    if (stored.exactAlarmsSuppressed) {
                        PermissionGrantStatus.BlockedInApp
                    } else {
                        PermissionGrantStatus.Granted
                    }
                }
            }
        }
    }

    companion object {
        /** Android 12 (API 31), where `SCHEDULE_EXACT_ALARM` became a user-controlled special access. */
        const val FIRST_EXACT_ALARM_SDK: Int = 31

        /** Android 13 (API 33), where `POST_NOTIFICATIONS` and `Context.revokeSelfPermissionOnKill` were introduced. */
        const val FIRST_RUNTIME_REVOKE_SDK: Int = 33

        /**
         * Synchronises process-level permission suppression gates with [loadedSettings] right after
         * `SettingsStore.open` and before `ScheduleStore.open` or `TimerStore.open` registers OS
         * alarms, so suppressed exact alarms never transiently call `setExactAndAllowWhileIdle`
         * during session opening or `.proseplow` restore.
         */
        fun syncPlatformOnSettingsOpened(
            platform: RuntimePermissionPlatform,
            loadedSettings: AppSettings,
        ) {
            platform.onExactAlarmsBlockedInApp(loadedSettings.exactAlarmsSuppressed)
            if (platform.sdkInt < FIRST_RUNTIME_REVOKE_SDK) {
                platform.onPre33NotificationsBlockedInApp(loadedSettings.notificationsSuppressed)
                platform.onPre33MicrophoneBlockedInApp(loadedSettings.microphoneSuppressed)
            } else {
                platform.onPre33NotificationsBlockedInApp(false)
                platform.onPre33MicrophoneBlockedInApp(false)
            }
        }

        /**
         * Applies Android 13+ (`API 33+`) session-open permission registrations and migrates any
         * legacy Android 9 to 12 `notificationsSuppressed` or `microphoneSuppressed` flags (from an
         * OS upgrade or a restored `.proseplow` backup) immediately without waiting for the user to
         * open `PermissionsScreen`.
         */
        fun migrateSessionPermissionsOnOpen(
            platform: RuntimePermissionPlatform,
            settings: SettingsStore,
        ) {
            if (platform.sdkInt < FIRST_RUNTIME_REVOKE_SDK) return
            platform.ensureMicrophoneRevokeOnKill()
            val current = settings.settings.value
            val migrateNotifications = current.notificationsSuppressed
            val migrateMicrophone = current.microphoneSuppressed
            if (migrateNotifications) {
                if (platform.isOsPermissionGranted(ManagedPermissionId.NOTIFICATIONS)) {
                    platform.revokeOnKillAndBlockInSession(ManagedPermissionId.NOTIFICATIONS)
                } else {
                    platform.clearPendingKillRevocation(ManagedPermissionId.NOTIFICATIONS)
                }
            }
            if (migrateMicrophone) {
                if (platform.isOsPermissionGranted(ManagedPermissionId.MICROPHONE)) {
                    platform.revokeOnKillAndBlockInSession(ManagedPermissionId.MICROPHONE)
                } else {
                    platform.clearPendingKillRevocation(ManagedPermissionId.MICROPHONE)
                }
            }
            if (migrateNotifications || migrateMicrophone) {
                settings.update(urgent = true) { stored ->
                    var updated = stored
                    if (migrateNotifications) {
                        updated = updated.withNotificationsSuppressed(false)
                    }
                    if (migrateMicrophone) {
                        updated = updated.withMicrophoneSuppressed(false)
                    }
                    updated
                }
            }
        }
    }
}
