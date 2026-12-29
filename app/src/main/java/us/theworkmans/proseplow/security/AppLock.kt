package us.theworkmans.proseplow.security

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentLinkedQueue
import javax.crypto.Cipher

sealed interface LockState<out S : UnlockedSession> {
    /** Reading the lock configuration (at start, on Try again, and while a reset runs). */
    data object Starting : LockState<Nothing>

    /** First run, and after every reset: nothing is stored and a passphrase must be created. */
    data object SetupRequired : LockState<Nothing>

    /**
     * The terms must be agreed to first: before the set-up ([beforeSetup], nothing is stored), or
     * before the lock screen, because the configuration records an older version of them or
     * none. Nothing else can be reached until they are ([AppLock.acceptTerms]).
     */
    data class TermsRequired(val beforeSetup: Boolean) : LockState<Nothing>

    /** [generation] counts locks, so the fingerprint prompt is shown automatically once per lock. */
    data class Locked(val generation: Int) : LockState<Nothing>

    class Unlocked<S : UnlockedSession>(val session: S) : LockState<S>

    data class Unrecoverable(val reason: UnrecoverableReason) : LockState<Nothing>

    /** Nothing is known to be lost, but the lock or the data could not be opened (for example the disk is full). */
    data class Failed(val detail: String) : LockState<Nothing>
}

/**
 * The readable copies that the lock configuration keeps of settings which live, encrypted, in
 * the session: handed to a session when it is opened, which uses them whenever its own settings
 * cannot say ([LockConfig.messageLifetimeHours], [LockConfig.keepModelMemory],
 * [LockConfig.pinnedLifetimeHours]).
 */
data class ReadableCopies(
    val messageLifetimeHours: Int,
    val keepModelMemory: Boolean,
    val pinnedLifetimeHours: Int = LockConfig.DEFAULT_PINNED_LIFETIME_HOURS,
    val inboxPublicKey: String? = null,
)

/** The security settings, readable while locked. */
data class SecurityStatus(
    val biometricEnabled: Boolean = false,
    val lockTimeoutSeconds: Int = LockConfig.DEFAULT_TIMEOUT_SECONDS,
    val fingerprintInvalidated: Boolean = false,
    /** An answer under way when the app locks by itself is finished behind the lock. */
    val finishAnswerAfterLocking: Boolean = true,
    /** How long the fingerprint opens the app after it last locked or was unlocked ([FingerprintPeriod]). */
    val fingerprintPeriodSeconds: Int = LockConfig.DEFAULT_FINGERPRINT_PERIOD_SECONDS,
    /**
     * Fingerprint unlock is set up, but its period has run out or the phone was restarted: only
     * the passphrase opens the app now, and the lock screen neither shows the prompt by itself
     * nor offers the fingerprint. As of the last time the lock manager was asked; the lock
     * manager decides again, at the moment of use, whatever this says.
     */
    val fingerprintPeriodOver: Boolean = false,
    /** The background maintenance job is to be scheduled ([LockConfig.backgroundMaintenance]). */
    val backgroundMaintenance: Boolean = true,
    /** The agreement to the terms on record ([LockConfig.acceptedTerms]); null when there is none. */
    val termsAgreement: TermsAgreement? = null,
)

enum class BiometricStatus {
    AVAILABLE,

    /** No strong biometric enrolled (any fingerprint wrap is of no further use). */
    NONE_ENROLLED,

    /**
     * Not usable now, for any other reason (no or unavailable hardware, a security update
     * required, unknown, unsupported): the wrap is kept and the passphrase is used meanwhile.
     */
    UNAVAILABLE,
}

enum class BiometricPurpose { UNLOCK, ENROLL }

/** Shows the biometric prompt for [cipher]; implemented by the activity. */
fun interface BiometricLauncher {
    /** False if the prompt could not be shown now (for example the activity's state was already saved). */
    fun authenticate(cipher: Cipher, purpose: BiometricPurpose): Boolean

    /** Dismisses an open biometric prompt when the passphrase is entered instead. */
    fun cancelAuthentication() = Unit
}

/**
 * Ends the app's process. In-place wiping cannot reach every copy of a conversation (strings
 * the runtime made, buffers a native library has freed); the end of the process releases them
 * all. [AppLock] decides when, and only ever calls this once nothing is unlocked, nothing is
 * being finished or written, and nothing of the app is on screen. The act itself is behind this
 * interface so that tests can see it happen, and so that a process that runs tests is never
 * the one that ends.
 */
fun interface ProcessEnder {
    fun end()
}

/**
 * Heavy work elsewhere in the process that can stand aside for a moment: the model, while it
 * writes an answer. Deriving a key from a passphrase takes more than a second of one processor
 * core at full speed, and a person is waiting for it; next to a model that keeps the fast cores
 * busy it takes several times as long. So the lock asks that work to stand aside for exactly as
 * long as a derivation runs. The calls come in pairs, [carryOn] always follows [standAside],
 * whatever became of the derivation; standing aside is not ending: what stood aside goes on
 * where it was.
 */
interface MakesWay {
    /** Returns at once; the work stops at its next safe point. */
    fun standAside()

    fun carryOn()

    /** For a lock beside which nothing heavy runs. */
    object None : MakesWay {
        override fun standAside() = Unit

        override fun carryOn() = Unit
    }
}

/**
 * Deletes, without the data key, what has expired of the stored messages: the clean-up that runs
 * while the app is locked ([AppLock] calls it, serialised with its own work). It needs only the
 * readable copy of how long messages are kept and the trusted time; what it deletes is the
 * storage's business, not the lock's.
 */
fun interface ExpiredDataSweep {
    /**
     * Deletes what has expired at [nowMillis] (trusted time) when chats are kept for
     * [lifetimeHours] ([LockConfig.messageLifetimeHours]). Blocking; best effort.
     */
    fun sweep(lifetimeHours: Int, nowMillis: Long)

    /**
     * Deletes what has expired at [nowMillis] (trusted time) when unpinned chats are kept for
     * [lifetimeHours] and pinned chats for [pinnedLifetimeHours]
     * ([LockConfig.pinnedLifetimeHours]). Blocking; best effort.
     */
    fun sweep(lifetimeHours: Int, nowMillis: Long, pinnedLifetimeHours: Int) =
        sweep(lifetimeHours, nowMillis)

    companion object {
        /** For a lock beside which nothing is stored. */
        val None = ExpiredDataSweep { _, _ -> }
    }
}

/**
 * Schedules or cancels the background maintenance job, as the setting and lifetimes say;
 * implemented over the platform's job scheduler outside this package. [apply] keeps a job that
 * is scheduled already as it is, so that applying the setting again at every start does not put
 * its next run off. Blocking; called off the main thread, under the lock's mutex; never throws.
 */
fun interface MaintenanceScheduling {
    fun apply(enabled: Boolean, lifetimeHours: Int)

    fun apply(enabled: Boolean, lifetimeHours: Int, pinnedLifetimeHours: Int) =
        apply(enabled, lifetimeHours)

    companion object {
        /** For a lock without a job. */
        val None = MaintenanceScheduling { _, _ -> }
    }
}

/** Messages about fingerprint use, shown once. */
enum class BiometricNotice {
    /** The wrap did not open with its own key and fingerprint unlock was removed. */
    UNLOCK_FAILED,

    /** It did not work this time; fingerprint unlock stays on. */
    UNLOCK_UNAVAILABLE,
    LOCKED_OUT,
    ENROLLED,
    ENROLL_FAILED,
    REMOVED,
}

/** Why fingerprint unlock is offered right after an unlock. */
enum class FingerprintOffer {
    /** The passphrase was just created. */
    FIRST_SETUP,

    /** It had been set up and was removed because its key was invalidated. */
    AGAIN,
}

/** The lock screen's transient state (kept here so it survives rotation). */
data class UnlockUi(
    val busy: Boolean = false,
    val wrongPassphrase: Boolean = false,
    /** The entered text was not checked: empty or longer than any passphrase. */
    val rejected: PassphraseProblem? = null,
    /** [AppLock.elapsedNow] until which attempts are refused (0: none). */
    val retryAtElapsed: Long = 0,
    val notice: BiometricNotice? = null,
    /** What went wrong unexpectedly, as a technical detail (an exception's name). */
    val error: String? = null,
    /** The fingerprint prompt is showing (its button is disabled meanwhile). */
    val biometricPromptShowing: Boolean = false,
)

/** Why inspecting or restoring a `.proseplow` backup bundle failed. */
enum class BackupRestoreError {
    INVALID_FILE,
    WRONG_CREDENTIALS,
    EXPORT_KEY_EMPTY,
    EXPORT_KEY_WORD_COUNT,
    EXPORT_KEY_UNKNOWN_WORD,
    EXPORT_KEY_CHECKSUM,
    PASSPHRASE_EMPTY,
    PASSPHRASE_TOO_SHORT,
    PASSPHRASE_TOO_LONG,
    PASSPHRASE_DIGITS_ONLY,
    IO_FAILED,
}

/** Pending first-run backup bundle awaiting the backup's passphrase (and optional 10-word export key). */
data class SetupRestorePrompt(
    val file: File,
    val header: BackupHeader,
    val error: BackupRestoreError? = null,
)

/** Activity-level request to launch the system `CreateDocument` saver for an already-sealed `.proseplow` file. */
data class PendingExportSaveRequest(
    val id: Int,
    val suggestedFileName: String,
)

/** Pending unlocked backup bundle awaiting the backup's passphrase (and optional 10-word export key). */
data class SettingsRestorePrompt(
    val file: File,
    val header: BackupHeader,
    val busy: Boolean = false,
    val error: BackupRestoreError? = null,
)

/** Outcome of inspecting the 33-byte outer header of a selected `.proseplow` file and caching its ciphertext. */
sealed interface BackupInspection {
    data class Ready(val file: File, val header: BackupHeader) : BackupInspection
    data object Invalid : BackupInspection
    data object IoFailed : BackupInspection
}

/** Outcome of exporting an encrypted `.proseplow` backup to the private cache before launching the document saver. */
sealed interface ExportBackupOutcome {
    class Ready(val tempFile: File, val exportKeyWords: List<String>?) : ExportBackupOutcome
    data class WrongPassphrase(val retryInMillis: Long) : ExportBackupOutcome
    data class Throttled(val retryInMillis: Long) : ExportBackupOutcome
    data class Rejected(val problem: PassphraseProblem) : ExportBackupOutcome
    data object Locked : ExportBackupOutcome
    data object Failed : ExportBackupOutcome
}

/** Outcome of verifying and committing a `.proseplow` backup restore from Security Settings. */
sealed interface SettingsRestoreOutcome {
    data object Restored : SettingsRestoreOutcome
    data class Failed(val error: BackupRestoreError) : SettingsRestoreOutcome
    data object Expired : SettingsRestoreOutcome
    data object Locked : SettingsRestoreOutcome
}

/** The first-run screen's transient state (kept here so it survives rotation). */
data class SetupUi(
    /** The key is being derived and stored, or a backup is being verified and restored. */
    val busy: Boolean = false,
    /** Why the entered passphrase was not accepted. */
    val problem: PassphraseProblem? = null,
    /** What went wrong unexpectedly, as a technical detail (an exception's name). */
    val error: String? = null,
    /** Active backup credentials dialog after a valid `.proseplow` header was chosen on first run. */
    val restorePrompt: SetupRestorePrompt? = null,
    /** Why a file picked with "Restore from backup" on first run could not be opened. */
    val restoreError: BackupRestoreError? = null,
)

/** The terms flow's transient state as far as the lock is concerned: recording the agreement before the lock screen. */
data class TermsUi(
    /** The agreement is being written. */
    val busy: Boolean = false,
    /** What went wrong unexpectedly, as a technical detail (an exception's name). */
    val error: String? = null,
)

/** Result of checking the passphrase from Settings. */
sealed interface PassphraseCheck {
    class Ok(val proof: PassphraseProof) : PassphraseCheck

    data class Wrong(val retryInMillis: Long) : PassphraseCheck

    data class Throttled(val retryInMillis: Long) : PassphraseCheck

    /** Not checked (and not counted): empty or too long. */
    data class Rejected(val problem: PassphraseProblem) : PassphraseCheck

    data object Failed : PassphraseCheck
}

/**
 * The app lock as the rest of the app sees it: owns the [LockManager] and the current
 * [UnlockedSession], locks after the configured time in the background, and drives the biometric
 * prompt through the activity. It has no Android dependency: the clock and both dispatchers are
 * passed in, so the unit tests run it on virtual time.
 *
 * Threads:
 * - The public functions that are not `suspend` are called on the main thread, and every change
 *   of [state] happens there, so a state seen on the main thread stays true until that code
 *   returns. (The one exception is the backstop for unexpected failures, [onUnexpected], which
 *   can only turn [LockState.Starting] into [LockState.Failed].)
 * - Every call into the lock manager runs off the main thread, inside [withManager], which holds
 *   one mutex: its calls are never concurrent, and neither are the things that must not overlap
 *   with them (opening a session, closing one, the reset's deletions).
 * - Sessions are closed, and their data keys destroyed, in exactly one place ([closeRetired]),
 *   under that mutex; and whether a session ends is decided in exactly one place ([endSession]).
 *
 * Finishing an answer behind the lock. When the app locks by itself (the background timeout,
 * or the check on coming back) while the session has unfinished work, the setting allows it, and
 * something really keeps the process running out of sight ([canFinishOutOfSight]), the screens
 * lock exactly as always, but the session is left alive, key included: a lease. It ends when
 * the work is finished, after [LEASE_MILLIS], or when what keeps the process running goes away
 * ([onKeepAliveEnded]), whichever comes first, and then the session is closed and its key
 * destroyed as at any lock (a close that is itself bounded, see [UnlockedSession.close]).
 * "Lock now" never leaves anything
 * alive. Nothing about unlocking changes: the passphrase or the fingerprint is checked in full,
 * with the same back-off and counters, and only a success whose key is the leased session's
 * key puts that same session back on screen.
 *
 * The lock by itself on time. Its timer is a delay in this process, and Android freezes a
 * process that is out of sight, and the phone sleeps, both of which stop it. So for as long as
 * that timer waits, [lockPending] asks whatever keeps the process alive and awake out of sight
 * to run; where it cannot, the lock is made up for when the app comes back ([onForeground]).
 * This class only publishes the wish; it neither starts nor knows the keep-alive.
 *
 * Closing out of sight. A session that the app locked by itself is closed as
 * [SessionClose.UNATTENDED] (the close that saves the model's memory, and may take seconds for
 * it) only while something keeps the process alive and awake ([canFinishOutOfSight], asked at
 * that moment); otherwise it is closed as [SessionClose.IMMEDIATE], which saves nothing and
 * destroys the key at once. That holds for the end of a lease too, also when the keep-alive was
 * lost. When the lock is due at the very moment the app leaves the screen ("Immediately", or an
 * unlock that completes after the screen was left) and no keep-alive runs yet, the session is
 * first asked whether an unattended close would keep anything more
 * ([UnlockedSession.unattendedCloseKeeps]); if not, it is closed as [SessionClose.IMMEDIATE] at
 * once. If so, its close waits, for at most [KEEP_ALIVE_ANSWER_MILLIS], to hear whether one runs:
 * [keepAliveForClose] asks for it, at the moment Android still allows it to be started, and
 * [onKeepAliveStarted] or [onKeepAliveEnded] answer. Started and running, the close is
 * unattended; refused, lost, or no answer in time, it is immediate. The keep-alive is then held,
 * as for every session that is ending ([sessionEnding]), until the close has returned and the key
 * is gone. Whether it runs is asked once more at the moment an unattended close begins
 * ([closeRetired]), and should it end while that close runs, the session is told to hurry
 * ([UnlockedSession.hurryClose]): the close then keeps nothing more and goes on as an immediate
 * one.
 *
 * Making way for the key derivation. Every time a passphrase is put through the key derivation
 * (an unlock, a check or a change in Settings, the first set-up), whatever else loads the
 * processor is asked to stand aside for just that long ([MakesWay]), so that the wait at the
 * lock screen is the same whether or not an answer is being written. It changes nothing else:
 * the answer is neither finished nor stopped by it, a lease's ten minutes go on counting, and
 * locking, a reset and stopping the answer work as they always do.
 *
 * The end of the process. A lock zeroes the key, but copies of a conversation stay in memory
 * that nothing can wipe. So whenever the app is locked, nothing is being finished, closed or
 * checked, and no activity is on screen, the process is ended ([ProcessEnder]); the next start
 * is a cold one, into the lock screen.
 *
 * The terms. Before the set-up, and before the lock screen whenever the configuration records a
 * version of the terms below [termsVersion], the state is [LockState.TermsRequired], from which
 * nothing can be unlocked or set up: only [acceptTerms] leads on. Before the set-up the agreement
 * is held in this object until the set-up writes it with the first configuration, so nothing is
 * stored before the passphrase is; before the lock screen it is written, durably, first. The
 * failure screens are never preceded by the terms. Where a person stands within the flow is not
 * the lock's business; only the agreement is.
 */
class AppLock<S : UnlockedSession>(
    private val manager: LockManager,
    private val files: AppFiles,
    private val clock: Clock,
    /**
     * Makes the session of an unlock, from its cipher and the readable copies of settings that
     * the session falls back on when its own cannot be read ([ReadableCopies]). Called off the
     * main thread, under the mutex; may read the stores and may fail.
     */
    private val openSession: (DataCipher, ReadableCopies) -> S,
    private val biometricStatus: () -> BiometricStatus,
    /**
     * The temporary permission to take screenshots. It is not part of the lock (locking leaves
     * it alone), but the lock is where two of its ends are: a reset ends it, and coming to the
     * foreground is when an allowance whose timer could not run is found to be over.
     */
    val screenshots: ScreenshotAllowance,
    private val mainDispatcher: CoroutineDispatcher,
    private val ioDispatcher: CoroutineDispatcher,
    /** Ends the process once nothing needs it any more; see the class comment. The default does nothing. */
    private val processEnder: ProcessEnder = ProcessEnder { },
    /** What stands aside while a key is derived; see the class comment. */
    private val heavyWork: MakesWay = MakesWay.None,
    /**
     * True while something keeps the process alive and awake out of sight (the answer service,
     * in the foreground, as Android says at the moment of asking). Asked at the moment the app
     * locks by itself: without it no lease starts, because a process that is frozen or asleep
     * runs none of the timers that end a lease, and its key would stay in memory for as long as
     * nobody comes back. Its end is told through [onKeepAliveEnded]. The default, for a lock with
     * nothing beside it, is that nothing does.
     */
    private val canFinishOutOfSight: () -> Boolean = { false },
    /**
     * The clean-up of expired messages that needs no key, run under the mutex at every start of
     * the lock (the start of the process, Try again, the start after a reset) before anything can
     * be unlocked, and only while no session is alive; see [cleanUpWhileLocked].
     */
    private val expiredData: ExpiredDataSweep = ExpiredDataSweep.None,
    /** Schedules the background maintenance job while its setting is on; see [startMaintenance]. */
    private val maintenanceScheduling: MaintenanceScheduling = MaintenanceScheduling.None,
    /**
     * The version of the terms this build asks for; see the class comment. The app passes the
     * version of its terms. 0 asks for none: the default, for a lock beside which no terms are
     * shown (the unit tests of everything else).
     */
    private val termsVersion: Int = 0,
    /**
     * Stops any background wakeup work outside the session before a reset or Settings restore
     * deletes keys and replaces files, so no wakeup run writes to disk after [DataReset] begins.
     */
    private val onBeforeReset: suspend () -> Unit = {},
    /**
     * Resumes external background wakeup handling once a reset or Settings restore critical
     * section has finished.
     */
    private val onAfterReset: () -> Unit = {},
    /** Exports and stages `.proseplow` encrypted backup bundles across all stores. */
    private val backupArchive: BackupArchive = BackupArchive.Unsupported,
    /** Numeric version code of this build recorded in exported backup metadata. */
    private val appVersionCode: Long = 0L,
) {
    private val mutex = Mutex()
    private val main = CoroutineScope(SupervisorJob() + mainDispatcher)

    /**
     * Where this class runs its own work. Every job catches what it expects; this handler is for
     * the rest (a key store can throw unexpected runtime exceptions, a disk can fail): it ends
     * up on the screen as an error instead of crashing the app. Nothing about the passphrase or
     * the keys is in such an exception.
     */
    private val work = CoroutineScope(SupervisorJob() + ioDispatcher + CoroutineExceptionHandler { _, e -> onUnexpected(e) })

    private val _state = MutableStateFlow<LockState<S>>(LockState.Starting)
    val state: StateFlow<LockState<S>> = _state.asStateFlow()

    private val _status = MutableStateFlow(SecurityStatus())
    val status: StateFlow<SecurityStatus> = _status.asStateFlow()

    private val _unlockUi = MutableStateFlow(UnlockUi())
    val unlockUi: StateFlow<UnlockUi> = _unlockUi.asStateFlow()

    private val _setupUi = MutableStateFlow(SetupUi())
    val setupUi: StateFlow<SetupUi> = _setupUi.asStateFlow()

    private val _termsUi = MutableStateFlow(TermsUi())
    val termsUi: StateFlow<TermsUi> = _termsUi.asStateFlow()

    /**
     * The agreement to the terms given before the set-up, held until the set-up writes it with the
     * first configuration ([setUp]); never written by itself. Dropped at every start of the lock
     * and by a reset, so that a new process, a Try again and a reset all ask again. Main thread only.
     */
    private var pendingTerms: TermsAgreement? = null

    /**
     * "I do not agree" was pressed in this process and no screen of the app was created since.
     * The flow then counts as settled for the end of the process ([considerEndingProcess]): the
     * person has left, and nothing of the flow is to be kept. Main thread only.
     */
    private var termsDeclined = false

    /** Set after an unlock when fingerprint unlock can be offered with that unlock's proof. */
    private val _fingerprintOffer = MutableStateFlow<FingerprintOffer?>(null)
    val fingerprintOffer: StateFlow<FingerprintOffer?> = _fingerprintOffer.asStateFlow()

    /** Incremented by every reset, so the activity can drop state it keeps for the old data. */
    private val _resets = MutableStateFlow(0)
    val resets: StateFlow<Int> = _resets.asStateFlow()

    /** What the last reset could not delete, until the user has been told ([resetFailureShown]). */
    private val _resetFailure = MutableStateFlow<ResetReport?>(null)
    val resetFailure: StateFlow<ResetReport?> = _resetFailure.asStateFlow()

    /** Set once after a backup restore replaces the unlocked session so the UI can confirm it. */
    private val _backupRestored = MutableStateFlow(false)
    val backupRestored: StateFlow<Boolean> = _backupRestored.asStateFlow()

    /** Set once when a sealed backup export finishes saving after the app locked during the picker. */
    private val _backupExportedToast = MutableStateFlow(false)
    val backupExportedToast: StateFlow<Boolean> = _backupExportedToast.asStateFlow()

    /** Set once when a backup picker or save fails after the app locked during the picker. */
    private val _backupErrorToast = MutableStateFlow<BackupRestoreError?>(null)
    val backupErrorToast: StateFlow<BackupRestoreError?> = _backupErrorToast.asStateFlow()

    private val _pendingExportSaveRequest = MutableStateFlow<PendingExportSaveRequest?>(null)
    val pendingExportSaveRequest: StateFlow<PendingExportSaveRequest?> = _pendingExportSaveRequest.asStateFlow()

    private val _pendingSetupRestoreOpenRequest = MutableStateFlow(0)
    val pendingSetupRestoreOpenRequest: StateFlow<Int> = _pendingSetupRestoreOpenRequest.asStateFlow()

    private val _pendingSettingsRestoreOpenRequest = MutableStateFlow(0)
    val pendingSettingsRestoreOpenRequest: StateFlow<Int> = _pendingSettingsRestoreOpenRequest.asStateFlow()

    private val _pendingUsbShareBackupOpenRequest = MutableStateFlow(0)
    val pendingUsbShareBackupOpenRequest: StateFlow<Int> = _pendingUsbShareBackupOpenRequest.asStateFlow()

    private val _openUsbShareRequested = MutableStateFlow(false)
    val openUsbShareRequested: StateFlow<Boolean> = _openUsbShareRequested.asStateFlow()

    private val _settingsRestorePrompt = MutableStateFlow<SettingsRestorePrompt?>(null)
    val settingsRestorePrompt: StateFlow<SettingsRestorePrompt?> = _settingsRestorePrompt.asStateFlow()

    private val _settingsBackupExported = MutableStateFlow(false)
    val settingsBackupExported: StateFlow<Boolean> = _settingsBackupExported.asStateFlow()

    private val _settingsBackupError = MutableStateFlow<BackupRestoreError?>(null)
    val settingsBackupError: StateFlow<BackupRestoreError?> = _settingsBackupError.asStateFlow()

    /**
     * Encrypted `.proseplow` ciphertext file picked when `"Lock after: Immediately"` (or a
     * background lock timeout) locked the app while `DocumentsUI` was open; promoted to
     * [settingsRestorePrompt] upon passphrase unlock within [LockManager.PROOF_VALIDITY_MILLIS].
     */
    private class DeferredLockedRestore(val file: File, val header: BackupHeader, val pickedAtElapsedMillis: Long)

    /**
     * Validated `.proseplow` ciphertext file picked on "Share app over USB" when `"Lock after:
     * Immediately"` (or a background lock timeout) locked the app while `DocumentsUI` was open;
     * adopted into the unlocked session's USB share coordinator on unlock within
     * [LockManager.PROOF_VALIDITY_MILLIS].
     */
    private class DeferredUsbShareBackup(
        val displayName: String?,
        val file: File,
        val pickedAtElapsedMillis: Long,
    )

    private inner class BackgroundHold {
        private var active = true

        init {
            backgroundWorkHolds++
        }

        fun release(checkEnd: Boolean = true) {
            if (active) {
                active = false
                backgroundWorkHolds--
                if (checkEnd) considerEndingProcess()
            }
        }
    }

    private var pendingExportSaveFile: File? = null
    private var pendingExportSaveHold: BackgroundHold? = null
    private var setupRestorePickerHold: BackgroundHold? = null
    private var settingsRestorePickerHold: BackgroundHold? = null
    private var usbShareBackupPickerHold: BackgroundHold? = null
    private var deferredLockedRestore: DeferredLockedRestore? = null
    private var deferredUsbShareBackup: DeferredUsbShareBackup? = null
    private var inspectingLockedRestore: Boolean = false
    private var inspectingLockedRestoreStartedAtElapsed: Long = 0L
    private var nextBackupDocumentRequestId: Int = 0

    /**
     * Changes whenever previously saved screen state must not come back: at every lock, every
     * unlock and every reset. The activity keys the unlocked screens' composition with it (see
     * ActivityState.contentKey).
     */
    private val _sessionGeneration = MutableStateFlow(0)
    val sessionGeneration: StateFlow<Int> = _sessionGeneration.asStateFlow()

    /** An open session with the cipher it was given and the key inside that cipher. */
    private class Live<S>(val session: S, val crypto: DataCrypto, val key: DataKey)

    /** The session behind [LockState.Unlocked]. Written on the main thread only. */
    @Volatile private var live: Live<S>? = null

    /**
     * A session that is left alive behind the lock until its work is finished, and no later than
     * [untilElapsed] ([Clock.elapsedMillis]). [watcher] waits for the work, [timer] for the time.
     *
     * [latestPeriodStart] is the latest moment its end may start the period of fingerprint
     * unlock: the moment the lock that started it was due, plus [LEASE_MILLIS]. It differs from
     * [untilElapsed] only when that lock ran late (a timer that could not run): the lease then
     * lasts as always, but its end cannot make up for the hours the app was really unused.
     */
    private class Lease<S>(val live: Live<S>, val untilElapsed: Long, val latestPeriodStart: Long) {
        var watcher: Job? = null
        var timer: Job? = null
    }

    /** The lease that is running, if one is. Main thread only. */
    private var lease: Lease<S>? = null

    /** Sessions that have ended and have not stopped yet: retired, closing, or still writing. Main thread only. */
    private var unfinished = 0

    /** A session was shown in this process: something decrypted has been in its memory. Main thread only. */
    private var everOpened = false

    private val _sessionEnding = MutableStateFlow(false)

    /**
     * True while a session that is no longer on screen is still alive: a lease is running, or a
     * session is being closed. Whatever keeps the process working out of sight (the answer
     * service) must not let go before this is false, or the data key could stay in the memory
     * of a process that was put to sleep on its way to destroying it.
     */
    val sessionEnding: StateFlow<Boolean> = _sessionEnding.asStateFlow()

    private val _leaseRunning = MutableStateFlow(false)

    /**
     * True while a lease is running: an answer is being finished behind the lock, its session
     * and key alive. The lock screen offers to stop it ([stopAnswerBehindLock]) from this, and
     * from nothing that belongs to the session, which the locked screens never see.
     */
    val leaseRunning: StateFlow<Boolean> = _leaseRunning.asStateFlow()

    private val _lockPending = MutableStateFlow(false)

    /**
     * True while the app is unlocked and out of sight with a lock by itself waiting on its timer
     * (a timeout above zero): from the moment the app leaves the screen until the lock fires,
     * the app comes back, or it locks in any other way. Whatever keeps the process alive and
     * awake out of sight (the answer service) is wanted for exactly that time, so that the timer
     * can fire on time: a process that is frozen or asleep runs no timer, and the data key would
     * stay in its memory until the app is next opened. When the lock fires, this turns false
     * only after [sessionEnding] has turned true for the session it ended, so that nothing that
     * follows both lets go of the keep-alive in between, while the key is still in memory.
     */
    val lockPending: StateFlow<Boolean> = _lockPending.asStateFlow()

    private val _keepAliveForClose = MutableStateFlow(false)

    /**
     * True while a session that the app locked by itself, at the moment it left the screen, waits
     * to hear whether the keep-alive runs before it is closed (see the class comment). Whatever
     * keeps the process alive and awake out of sight (the answer service) is to be started when
     * this turns true, which happens inside the call that tells this class that the app left the
     * screen ([onBackground]), when Android still allows that; its start is told through
     * [onKeepAliveStarted], its refusal or end through [onKeepAliveEnded]. It turns false once
     * the answer is known; the keep-alive is then held through [sessionEnding], which turned true
     * before this did.
     */
    val keepAliveForClose: StateFlow<Boolean> = _keepAliveForClose.asStateFlow()

    /** The closes that wait to hear whether the keep-alive runs ([keepAliveForClose]). Main thread only. */
    private val awaitingKeepAlive = ArrayList<CompletableDeferred<SessionClose>>()

    /**
     * A session that has ended, and how [closeRetired] is to close it ([UnlockedSession.close]):
     * known when it is retired, or, for one that waits for the keep-alive, once that is known.
     */
    private class Retired<S>(val live: Live<S>, val how: CompletableDeferred<SessionClose>)

    /** Sessions that have ended and wait to be closed by [closeRetired]. */
    private val retired = ConcurrentLinkedQueue<Retired<S>>()

    /**
     * The session whose close as [SessionClose.UNATTENDED] is running, from the moment it was
     * found that the keep-alive runs until the close has returned; null otherwise. Closes run one
     * at a time under the mutex, so there is at most one. [onKeepAliveEnded] tells it to hurry.
     * Main thread only.
     */
    private var closingUnattended: S? = null

    /**
     * One job for every closed session, which ends when that session has really stopped
     * ([UnlockedSession.awaitStopped]); normally at once. Only touched under the mutex.
     */
    private val stopping = ArrayList<Job>()

    /**
     * Runs of the background maintenance job that have not finished yet ([startMaintenance]).
     * The process is not ended while there is one. Main thread only.
     */
    private var maintenanceRuns = 0

    /**
     * Holds taken for background wakeup or boot-reschedule runs ([acquireBackgroundHold]).
     * While positive, [considerEndingProcess] does not end the process. Main thread only.
     */
    private var backgroundWorkHolds = 0

    /** The lock's latest start ([start]); a maintenance run that started the process waits for it. */
    private var starting: Job? = null

    /** Main thread only. */
    private var lockGeneration = 0
    private var activeUnlockAttempt = 0
    private var autoPromptedGeneration = -1
    private var unlockPromptPreparing = false
    private var launcher: BiometricLauncher? = null
    private val backgroundPolicy = BackgroundLockPolicy()
    private var lockTimer: Job? = null

    /**
     * True from "Lock & require passphrase" until a passphrase check succeeds (or the lock starts
     * afresh or resets): keeps every concurrent work item from starting, offering or completing a
     * fingerprint unlock before or after [LockManager.expireFingerprintPeriod] has run.
     */
    @Volatile private var passphraseRequired = false

    /** MainActivity instances alive (created and not destroyed). Main thread only. */
    private var activities = 0

    /** The activities that are on screen (started and not stopped). Main thread only. */
    private val onScreen = HashSet<Any>()

    /**
     * The activities on their way to the screen: created and not yet shown. One that is
     * destroyed without being shown leaves this, so it cannot keep the process alive for ever.
     * Main thread only.
     */
    private val arriving = HashSet<Any>()

    /**
     * Activities that were destroyed on screen and not for good (a rotation, a recreation): each
     * has a successor on its way, which is not created yet. Counted until it is. Main thread only.
     */
    private var successors = 0

    @Volatile private var pendingPurpose: BiometricPurpose? = null
    @Volatile private var enrollmentProof: PassphraseProof? = null
    @Volatile private var offerProof: PassphraseProof? = null

    init {
        start()
    }

    /** The only way to the lock manager: one caller at a time, see the class comment. */
    private suspend inline fun <T> withManager(block: (LockManager) -> T): T = mutex.withLock { block(manager) }

    /**
     * Runs [derivation], a call of the lock manager that puts a passphrase through the key
     * derivation, while the heavy work of the process stands aside. It carries on when the
     * derivation has returned or thrown, so a pause can never outlive the derivation it was for.
     */
    private inline fun <T> whileOthersStandAside(derivation: () -> T): T {
        heavyWork.standAside()
        try {
            return derivation()
        } finally {
            heavyWork.carryOn()
        }
    }

    /** True while something is using the lock manager. For the unit tests, which assert it from inside the manager's calls. */
    internal val managerInUse: Boolean get() = mutex.isLocked

    /** The time [UnlockUi.retryAtElapsed] is measured in. */
    fun elapsedNow(): Long = clock.elapsedMillis()

    private fun start() {
        _state.value = LockState.Starting
        starting = launchWork {
            withManager { m ->
                closeRetired()
                backupArchive.cleanTemporaryFiles()
                var waitMillis = 0L
                var termsOnRecord = 0
                val next: LockState<Nothing> = try {
                    when (val result = m.start()) {
                        StartResult.SetupRequired -> {
                            // Nothing is stored, and nothing will be until a passphrase is: no job.
                            maintenanceScheduling.apply(
                                false,
                                LockConfig.MESSAGE_LIFETIME_NEVER,
                                LockConfig.PINNED_LIFETIME_UNTIL_UNPINNED,
                            )
                            LockState.SetupRequired
                        }
                        StartResult.Locked -> {
                            dropBiometricIfGone(m)
                            // At every start, so that an update or a schedule that was lost is put right.
                            maintenanceScheduling.apply(
                                m.config?.backgroundMaintenance != false,
                                m.messageLifetimeHours,
                                m.pinnedLifetimeHours,
                            )
                            cleanUpWhileLocked(m)
                            waitMillis = m.backoffRemainingMillis()
                            termsOnRecord = m.config?.acceptedTermsVersion ?: 0
                            LockState.Locked(0)
                        }
                        is StartResult.Unrecoverable -> LockState.Unrecoverable(result.reason)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // For example a key store that is not ready, or files that cannot be read; Try again starts over.
                    LockState.Failed(describe(e))
                }
                if (passphraseRequired) {
                    if (m.config != null) m.expireFingerprintPeriod()
                    passphraseRequired = false
                }
                publishStatus(m)
                withContext(mainDispatcher) {
                    _setupUi.value = SetupUi()
                    _termsUi.value = TermsUi()
                    // Every start asks again for an agreement that was only held in memory.
                    pendingTerms = null
                    inspectingLockedRestore = false
                    when {
                        next == LockState.SetupRequired && termsVersion > 0 -> _state.value = LockState.TermsRequired(beforeSetup = true)
                        next is LockState.Locked && termsOnRecord < termsVersion -> _state.value = LockState.TermsRequired(beforeSetup = false)
                        next is LockState.Locked -> enterLocked(waitMillis)
                        else -> _state.value = next
                    }
                }
            }
        }
    }

    /**
     * Under the mutex, with the app locked: stores the trusted time (which advances it) and
     * deletes what has expired without the key ([expiredData]), by the readable copy of how long
     * messages are kept. Holding the mutex keeps it from overlapping an unlock, which takes the
     * mutex to check the passphrase and to open the session, and a reset.
     *
     * Skipped, apart from the trusted time, while a session is alive (one that is being finished
     * behind the lock, or one that is still closing or writing): its files are that session's,
     * and its own expiry covers them; a late write could otherwise put back what was just
     * deleted. A failure deletes less, never stops the lock.
     */
    private suspend fun cleanUpWhileLocked(m: LockManager) {
        val sessionOrWakeupAlive = withContext(mainDispatcher) {
            live != null || lease != null || unfinished != 0 || backgroundWorkHolds > 0
        }
        val now = m.recordTrustedTime()
        if (sessionOrWakeupAlive) return
        try {
            expiredData.sweep(m.messageLifetimeHours, now, m.pinnedLifetimeHours)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // What could not be deleted now is tried again at the next start.
        }
    }

    /**
     * Under the mutex, at an unlock: writes the readable copies of how long messages and pinned
     * chats are kept and of whether the model's memory is kept from [session]'s own settings,
     * which are the truth. Best effort: a copy that cannot be written stays as it was until the
     * next unlock; only what is deleted while locked, and a session whose settings cannot be read,
     * follow it.
     */
    private fun copySettings(m: LockManager, session: S) {
        var scheduleNeedsUpdate = false
        session.messageLifetimeHours?.let { hours ->
            val before = m.messageLifetimeHours
            try {
                m.setMessageLifetimeHours(hours)
                if (m.messageLifetimeHours != before) scheduleNeedsUpdate = true
            } catch (_: IOException) {
                // See above.
            } catch (_: IllegalStateException) {
                // No configuration (a reset began meanwhile): nothing to copy into.
            } catch (_: IllegalArgumentException) {
                // Not one of the choices: the copy keeps what it had.
            }
        }
        session.pinnedLifetimeHours?.let { hours ->
            val before = m.pinnedLifetimeHours
            try {
                m.setPinnedLifetimeHours(hours)
                if (m.pinnedLifetimeHours != before) scheduleNeedsUpdate = true
            } catch (_: IOException) {
                // See above.
            } catch (_: IllegalStateException) {
                // No configuration (a reset began meanwhile): nothing to copy into.
            } catch (_: IllegalArgumentException) {
                // Not one of the choices: the copy keeps what it had.
            }
        }
        if (scheduleNeedsUpdate) {
            maintenanceScheduling.apply(
                m.config?.backgroundMaintenance != false,
                m.messageLifetimeHours,
                m.pinnedLifetimeHours,
            )
        }
        session.keepModelMemorySetting?.let { keep ->
            try {
                m.setKeepModelMemory(keep)
            } catch (_: IOException) {
                // See above.
            } catch (_: IllegalStateException) {
                // No configuration (a reset began meanwhile): nothing to copy into.
            }
        }
        session.inboxPublicKeyBase64?.let { publicKey ->
            try {
                m.setInboxPublicKey(publicKey)
            } catch (_: IOException) {
                // Retried on the next unlock.
            } catch (_: IllegalStateException) {
                // No configuration (a reset began meanwhile): nothing to copy into.
            } catch (_: IllegalArgumentException) {
                // Not a valid P-256 SPKI key: leave the stored value untouched.
            }
        }
    }

    /** Main thread. */
    private fun enterLocked(waitMillis: Long) {
        lockGeneration++
        activeUnlockAttempt++
        _unlockUi.value = UnlockUi(retryAtElapsed = retryAt(waitMillis))
        _state.value = LockState.Locked(lockGeneration)
    }

    private fun publishStatus(m: LockManager) {
        val config = m.config
        _status.value = SecurityStatus(
            biometricEnabled = config?.biometric != null,
            lockTimeoutSeconds = config?.lockTimeoutSeconds ?: LockConfig.DEFAULT_TIMEOUT_SECONDS,
            fingerprintInvalidated = config?.fingerprintInvalidated == true,
            finishAnswerAfterLocking = config?.finishAnswerAfterLocking != false,
            fingerprintPeriodSeconds = config?.fingerprintPeriodSeconds ?: LockConfig.DEFAULT_FINGERPRINT_PERIOD_SECONDS,
            fingerprintPeriodOver = config?.biometric != null && (passphraseRequired || !m.fingerprintPeriodRunning()),
            backgroundMaintenance = config?.backgroundMaintenance != false,
            termsAgreement = config?.acceptedTerms,
        )
    }

    /**
     * Fingerprint unlock is removed quietly only when no strong biometric is enrolled any more.
     * Any other reason it is unavailable (no or busy hardware, a security update required,
     * unknown) keeps it: the passphrase is used until it works again.
     */
    private fun dropBiometricIfGone(m: LockManager) {
        if (m.config?.biometric == null) return
        when (biometricStatus()) {
            BiometricStatus.NONE_ENROLLED -> m.biometricLost()
            BiometricStatus.AVAILABLE, BiometricStatus.UNAVAILABLE -> Unit
        }
    }

    fun biometricAvailable(): Boolean = biometricStatus() == BiometricStatus.AVAILABLE

    // --- Sessions -------------------------------------------------------------------------------

    /** Why an open session's screens are going away. */
    private enum class SessionEnd {
        /** "Lock now": the user's own, strongest action. */
        LOCK_NOW,

        /** The app locks by itself: the background timeout, or the check on coming back. */
        LOCK_BY_ITSELF,

        /** All data is about to be deleted. */
        RESET,

        /** The screen it was unlocked from was gone by the time it opened; it was never shown. */
        NEVER_SHOWN,
    }

    /**
     * The single place where it is decided what becomes of an open session when the app leaves
     * the unlocked state (main thread). Its screens are cleared at once, whatever follows.
     *
     * Then, in one case only, the session is left alive behind the lock (a lease, see the class
     * comment): the app locked by itself, the user has left "finish the answer after locking"
     * on, the session says it has unfinished work, and the keep-alive is really running
     * ([canFinishOutOfSight]). In every other case it ends now: it is
     * handed to [closeRetired], and with it goes the data key, which stops anything still
     * working on decrypted data. "Lock now" always ends it, and so does a reset, which deletes
     * the files under it.
     *
     * How it is closed is decided here too. A lock by itself closes it as
     * [SessionClose.UNATTENDED] (it may take one more bounded wait to keep what it can for the
     * next unlock) only while the keep-alive really runs ([canFinishOutOfSight]): that wait must
     * not happen in a process that may be put to sleep in the middle of it with the key in
     * memory. When it does not run yet and [askForKeepAlive] is true (the lock is due at the
     * moment the app leaves the screen, when the keep-alive can still be started), the session is
     * asked whether an unattended close would keep anything more
     * ([UnlockedSession.unattendedCloseKeeps]); if so, the close waits to hear whether the
     * keep-alive runs ([retireAwaitingKeepAlive]). Otherwise the lock by itself closes as
     * [SessionClose.IMMEDIATE], with nothing asked for and nothing waited for. "Lock now", a reset
     * and a session that was never shown always close as [SessionClose.IMMEDIATE].
     */
    private fun endSession(session: Live<S>, reason: SessionEnd, lockedAt: Long, askForKeepAlive: Boolean = false) {
        session.session.clearScreens()
        val byItself = reason == SessionEnd.LOCK_BY_ITSELF
        val keptAlive = byItself && canFinishOutOfSight()
        val finishBehindTheLock = keptAlive && _status.value.finishAnswerAfterLocking && session.session.hasUnfinishedWork()
        when {
            finishBehindTheLock -> startLease(session, lockedAt)
            keptAlive -> retire(session, SessionClose.UNATTENDED)
            // Asked only here, before the keep-alive would be asked for: a close that would keep
            // nothing more is not worth the service, its notification or the wait for it.
            byItself && askForKeepAlive && session.session.unattendedCloseKeeps() -> retireAwaitingKeepAlive(session)
            else -> retire(session, SessionClose.IMMEDIATE)
        }
    }

    /** Main thread: [session] has ended, to be closed as [how]. It waits for [closeRetired], which whoever called this arranges. */
    private fun retire(session: Live<S>, how: SessionClose) {
        unfinished++
        retired.add(Retired(session, CompletableDeferred(how)))
        refreshSessionEnding()
    }

    /**
     * Main thread: [session] has ended by a lock by itself at the moment the app left the screen,
     * with no keep-alive running yet. It is closed once it is known whether one runs (see the
     * class comment), and is ending from now on ([sessionEnding] before [keepAliveForClose], so
     * that the keep-alive, once started, is held until the key is gone).
     */
    private fun retireAwaitingKeepAlive(session: Live<S>) {
        val how = CompletableDeferred<SessionClose>()
        awaitingKeepAlive += how
        unfinished++
        retired.add(Retired(session, how))
        refreshSessionEnding()
        _keepAliveForClose.value = true
    }

    /** Main thread: every close that waits for the keep-alive is to be [how]; none waits any more. */
    private fun answerKeepAliveQuestion(how: SessionClose) {
        for (waiting in awaitingKeepAlive) waiting.complete(how)
        awaitingKeepAlive.clear()
        _keepAliveForClose.value = false
    }

    /**
     * The keep-alive has started: the answer service says that it is in the foreground (main
     * thread). A close that waits for it ([keepAliveForClose]) is unattended if the keep-alive
     * really runs now, as [canFinishOutOfSight] says, and immediate if not.
     */
    fun onKeepAliveStarted() {
        if (awaitingKeepAlive.isEmpty()) return
        answerKeepAliveQuestion(if (canFinishOutOfSight()) SessionClose.UNATTENDED else SessionClose.IMMEDIATE)
    }

    private fun refreshSessionEnding() {
        _leaseRunning.value = lease != null
        _sessionEnding.value = lease != null || unfinished > 0
    }

    /**
     * Main thread: publishes whether the lock's timer is waiting ([lockPending]). Called after
     * every change of [lockTimer], and, where a lock follows, only after that lock has handed
     * its session on ([leaveUnlocked]).
     */
    private fun refreshLockPending() {
        _lockPending.value = lockTimer != null
    }

    /**
     * Main thread: leaves [session] alive behind the lock. It is told to start nothing new; when
     * its work is finished, or [LEASE_MILLIS] have passed, it ends like any other session. The
     * timer could be late (a process that was not allowed to run), so the deadline itself is
     * looked at wherever the lease matters: when the app comes to the front, and before a
     * session is handed back.
     */
    private fun startLease(session: Live<S>, lockedAt: Long) {
        session.session.finishOnly()
        val parked = Lease(session, clock.elapsedMillis() + LEASE_MILLIS, latestPeriodStart = lockedAt + LEASE_MILLIS)
        lease = parked
        refreshSessionEnding()
        parked.timer = main.launch {
            delay(LEASE_MILLIS)
            endLease(parked)
        }
        parked.watcher = main.launch {
            session.session.awaitWorkFinished()
            endLease(parked)
        }
    }

    /**
     * What kept the process alive and awake out of sight has ended (main thread): the answer
     * service was refused, could not be started, left the foreground or was stopped. A lease that
     * is running depends on it (without it the process may be frozen and none of its timers run),
     * so it ends now, by the same path as the ceiling: the work is stopped, the session closed and
     * its key destroyed; and, with nothing keeping the process awake, closed as
     * [SessionClose.IMMEDIATE] ([endLease]). A close that waits to hear whether the keep-alive
     * runs is immediate too. An unattended close that is already running is told to hurry
     * ([UnlockedSession.hurryClose]): it keeps nothing more and goes on as an immediate one.
     * Sessions retired as unattended whose close has not begun yet are closed as immediate,
     * because the keep-alive is asked for again when their close begins ([closeRetired]).
     * Otherwise this changes nothing.
     */
    fun onKeepAliveEnded() {
        if (awaitingKeepAlive.isNotEmpty()) answerKeepAliveQuestion(SessionClose.IMMEDIATE)
        closingUnattended?.let {
            closingUnattended = null
            it.hurryClose()
        }
        lease?.let { endLease(it) }
    }

    /**
     * Main thread: ends [parked] if it is still the lease. Its session is closed, and its key
     * destroyed, from here. The end of a lease is a lock, so the period of fingerprint unlock
     * starts again unless [passphraseRequired] expires it instead; that is stored after the key is
     * gone (see [lockAs]). It starts at the moment the lease was due to end at the latest, never
     * later: every caller may run late (a timer that could not run, the check when the app comes
     * to the front, an unlock), and a late end must not count as recent use. See
     * [Lease.latestPeriodStart] for a lease that began late.
     *
     * The session is closed as [how]: [SessionClose.UNATTENDED] for every end but "Lock now",
     * which passes [SessionClose.IMMEDIATE]; and as [SessionClose.IMMEDIATE] in any case when no
     * keep-alive runs at this moment ([canFinishOutOfSight]), as when it was lost.
     */
    private fun endLease(parked: Lease<S>, how: SessionClose = SessionClose.UNATTENDED) {
        if (!release(parked)) return
        retire(parked.live, if (how == SessionClose.UNATTENDED && canFinishOutOfSight()) SessionClose.UNATTENDED else SessionClose.IMMEDIATE)
        if (passphraseRequired) {
            _status.update { if (it.biometricEnabled) it.copy(fingerprintPeriodOver = true) else it }
        }
        val endedAt = minOf(clock.elapsedMillis(), parked.untilElapsed, parked.latestPeriodStart)
        launchWork {
            withManager { m ->
                closeRetired()
                if (passphraseRequired) {
                    if (live == null) m.expireFingerprintPeriod()
                } else {
                    m.startFingerprintPeriod(endedAt)
                }
                m.recordTrustedTime()
                publishStatus(m)
            }
        }
    }

    /** Main thread: [parked] is the lease no longer; false if it was not. What becomes of its session is the caller's to say. */
    private fun release(parked: Lease<S>): Boolean {
        if (lease !== parked) return false
        lease = null
        parked.timer?.cancel()
        parked.watcher?.cancel()
        refreshSessionEnding()
        return true
    }

    /**
     * Runs a piece of the lock's own work off the main thread, and afterwards, on the main
     * thread, looks whether the process is still needed.
     */
    private fun launchWork(block: suspend () -> Unit): Job = work.launch {
        try {
            block()
        } finally {
            withContext(NonCancellable + mainDispatcher) { considerEndingProcess() }
        }
    }

    /**
     * Main thread: ends the process if nothing needs it any more. That is when no activity is on
     * screen or on its way there; no session is open, leased or still stopping (a session only
     * counts as stopped once its last write has returned, so nothing is lost); nothing is using
     * the lock manager; no run of background maintenance is under way ([startMaintenance]);
     * and the app is locked. The screens that are neither unlocked nor
     * locked (set-up, the terms, the error screens) count as locked once a session has been open
     * in this process, which is the case after a reset: there is something in memory to release.
     * The terms also count as locked once the person has left them with "I do not agree"
     * ([declineTerms]).
     */
    private fun considerEndingProcess() {
        if (onScreen.isNotEmpty() || arriving.isNotEmpty() || successors > 0) return
        if (live != null || lease != null || unfinished != 0) return
        if (mutex.isLocked || _unlockUi.value.busy || _setupUi.value.busy || _termsUi.value.busy || pendingPurpose != null) return
        if (maintenanceRuns > 0 || backgroundWorkHolds > 0) return
        val settled = when (_state.value) {
            is LockState.Locked -> true
            LockState.SetupRequired, is LockState.Unrecoverable, is LockState.Failed -> everOpened
            // As the set-up; and once the person has left with "I do not agree".
            is LockState.TermsRequired -> everOpened || termsDeclined
            LockState.Starting, is LockState.Unlocked -> false
        }
        if (settled) {
            deferredLockedRestore?.file?.delete()
            deferredLockedRestore = null
            inspectingLockedRestore = false
            deferredUsbShareBackup?.file?.delete()
            deferredUsbShareBackup = null
        }
        if (settled) processEnder.end()
    }

    /**
     * Under the mutex: closes every session that has ended, then destroys its data key. The only
     * place either happens. The session gets a bounded time to finish its queued writes (they
     * still need the key); the key is destroyed whatever the close did and however it ended, so
     * a write that hangs cannot keep the key alive, and anything left running fails from then
     * on. Everything that opens a session, reads the configuration afresh or deletes files calls
     * this first.
     *
     * What a closed session may still be doing (one write that was already on its way to the
     * disk when its time ran out) is remembered in [stopping], for the reset.
     */
    private suspend fun closeRetired() {
        stopping.removeAll { it.isCompleted }
        while (true) {
            val next = retired.poll() ?: return
            val ended = next.live
            try {
                ended.session.close(howToClose(next))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // A session that fails to close has still lost its key below.
            } finally {
                ended.crypto.destroy()
                withContext(NonCancellable + mainDispatcher) { if (closingUnattended === ended.session) closingUnattended = null }
            }
            val session = ended.session
            stopping += work.launch {
                try {
                    session.awaitStopped()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Whatever it was doing has ended, if not well.
                } finally {
                    withContext(NonCancellable + mainDispatcher) {
                        unfinished--
                        refreshSessionEnding()
                        considerEndingProcess()
                    }
                }
            }
        }
    }

    /**
     * How [next] is to be closed: as it was retired, or, for a close that waits to hear whether
     * the keep-alive runs, as that answer says, and [SessionClose.IMMEDIATE] when no answer has
     * come within [KEEP_ALIVE_ANSWER_MILLIS]. The key stays in memory for that wait, which is
     * normally a fraction of a second (the answer service is created right after it was asked
     * for); bounding it means that a service that never answers cannot keep the key.
     *
     * An unattended close is unattended only if the keep-alive still runs at the moment it
     * begins ([canFinishOutOfSight], asked on the main thread): the keep-alive may have ended
     * since the session was retired, while it waited for an earlier close. In the same step on
     * the main thread the session becomes [closingUnattended], so that an end of the keep-alive
     * from then on reaches it ([onKeepAliveEnded]), and one before was seen here.
     */
    private suspend fun howToClose(next: Retired<S>): SessionClose {
        val answered = withTimeoutOrNull(KEEP_ALIVE_ANSWER_MILLIS) { next.how.await() }
        if (answered == null) withContext(NonCancellable + mainDispatcher) { answerKeepAliveQuestion(SessionClose.IMMEDIATE) }
        val how = answered ?: next.how.await()
        if (how != SessionClose.UNATTENDED) return how
        return withContext(NonCancellable + mainDispatcher) {
            if (canFinishOutOfSight()) {
                closingUnattended = next.live.session
                SessionClose.UNATTENDED
            } else {
                SessionClose.IMMEDIATE
            }
        }
    }

    /**
     * Under the mutex: returns only when no closed session can touch a file any more, however
     * long that takes. A lock does not wait for this (it must not: the key is to go); a reset
     * does, because it deletes the files, and a write that landed afterwards would put one back.
     */
    private suspend fun awaitSessionsStopped() {
        for (job in stopping.toList()) job.join()
        stopping.clear()
    }

    /**
     * Under the mutex: opens the session for [key] and shows it, unless the screen it was
     * unlocked from ([from]) is no longer the current one (a reset began meanwhile), in which
     * case the session is ended again unseen. [offer] is made with the new session.
     */
    private suspend fun open(m: LockManager, key: DataKey, from: LockState<S>, offer: Pair<FingerprintOffer, PassphraseProof>?) {
        // The session of the unlock before may still be closing: its last writes get their
        // (bounded) time to land before this one reads.
        closeRetired()
        if (!withContext(mainDispatcher) { _state.value == from }) {
            key.destroy()
            return
        }
        val crypto = DataCrypto(key)
        val session = try {
            openSession(crypto, ReadableCopies(m.messageLifetimeHours, m.keepModelMemory, m.pinnedLifetimeHours, m.inboxPublicKey))
        } catch (e: CancellationException) {
            crypto.destroy()
            throw e
        } catch (e: Exception) {
            crypto.destroy()
            withContext(mainDispatcher) {
                if (_state.value == from) _state.value = LockState.Failed(describe(e))
            }
            return
        }
        copySettings(m, session)
        val opened = Live(session, crypto, key)
        withContext(mainDispatcher) {
            if (_state.value != from) {
                endSession(opened, SessionEnd.NEVER_SHOWN, lockedAt = clock.elapsedMillis())
                return@withContext
            }
            show(opened, offer)
        }
        closeRetired()
    }

    /** Main thread: [opened] becomes the session on screen. */
    private fun show(opened: Live<S>, offer: Pair<FingerprintOffer, PassphraseProof>?) {
        live = opened
        everOpened = true
        _unlockUi.value = UnlockUi()
        _setupUi.value = SetupUi()
        if (offer != null) {
            offerProof = offer.second
            _fingerprintOffer.value = offer.first
        }
        _sessionGeneration.update { it + 1 }
        _state.value = LockState.Unlocked(opened.session)
        // The activity may have left while the key was being derived: the timeout has been
        // running since then, and with "immediately" this locks again before anything shows.
        backgroundPolicy.remainingMillis(clock.elapsedMillis())?.let(::scheduleLock)
        if (_state.value is LockState.Unlocked && live === opened) {
            val deferredUsb = deferredUsbShareBackup.also { deferredUsbShareBackup = null }
            if (deferredUsb != null) {
                if (clock.elapsedMillis() - deferredUsb.pickedAtElapsedMillis <= LockManager.PROOF_VALIDITY_MILLIS) {
                    opened.session.adoptStagedUsbShareBackup(deferredUsb.displayName, deferredUsb.file)
                    _openUsbShareRequested.value = true
                } else {
                    deferredUsb.file.delete()
                }
            }
        }
    }

    /**
     * Under the mutex, after the passphrase or the fingerprint has been checked in full and
     * gave [key]: shows the session of that key. Normally that is a new session ([open]). While
     * a lease is running it is the leased session itself, so the answer that is being written
     * is neither lost nor begun again: but only if [key] is that session's key (it always is,
     * unless the stored configuration was replaced behind the app's back; compared without
     * regard to where they differ), and only within the lease's time. [key] is then a second
     * copy of a key the session already has, and is destroyed.
     */
    private suspend fun openOrReattach(m: LockManager, key: DataKey, from: LockState<S>, offer: Pair<FingerprintOffer, PassphraseProof>?) {
        val reattached: S? = withContext(mainDispatcher) {
            val parked = lease ?: return@withContext null
            if (_state.value != from) return@withContext null
            if (clock.elapsedMillis() >= parked.untilElapsed || !MessageDigest.isEqual(key.bytes, parked.live.key.bytes)) {
                endLease(parked)
                return@withContext null
            }
            release(parked)
            parked.live.session.resume()
            show(parked.live, offer)
            parked.live.session
        }
        if (reattached != null) {
            key.destroy()
            copySettings(m, reattached)
        } else {
            open(m, key, from, offer)
        }
    }

    // --- Locking ----------------------------------------------------------------------------

    /**
     * "Lock now" (main thread): the user's own, strongest action. The state changes at once, so
     * the activity tears the screens down before this returns; then, off the main thread, the
     * session's queued writes get their (bounded) time to finish, it closes, and the data key
     * is zeroed whether or not they did. Nothing is left alive, whatever the settings say: an
     * answer that is being written is stopped, and a lease that is running ends here too.
     */
    fun lock() {
        // A session of a lock by itself that waits to hear about the keep-alive saves nothing either.
        if (awaitingKeepAlive.isNotEmpty()) answerKeepAliveQuestion(SessionClose.IMMEDIATE)
        if (_state.value is LockState.Unlocked) lockAs(SessionEnd.LOCK_NOW, lockedAt = clock.elapsedMillis()) else lease?.let { endLease(it, SessionClose.IMMEDIATE) }
    }

    /**
     * "Lock & require passphrase" (main thread): locks at once as [lock] does (stopping any
     * answer, saving no model memory and destroying the data key), and expires the period of
     * fingerprint unlock ([LockManager.expireFingerprintPeriod]) instead of starting it again, so
     * that only the passphrase opens the app until the next passphrase check starts a new period.
     */
    fun lockAndRequirePassphrase() {
        if (awaitingKeepAlive.isNotEmpty()) answerKeepAliveQuestion(SessionClose.IMMEDIATE)
        when (_state.value) {
            is LockState.Unlocked -> {
                passphraseRequired = true
                lockAs(SessionEnd.LOCK_NOW, lockedAt = clock.elapsedMillis())
            }
            is LockState.Locked -> {
                passphraseRequired = true
                if (pendingPurpose == BiometricPurpose.UNLOCK) {
                    pendingPurpose = null
                    launcher?.cancelAuthentication()
                }
                val knownWait = (_unlockUi.value.retryAtElapsed - clock.elapsedMillis()).coerceAtLeast(0)
                _status.update { if (it.biometricEnabled) it.copy(fingerprintPeriodOver = true) else it }
                enterLocked(waitMillis = knownWait)
                val parked = lease
                if (parked != null) {
                    endLease(parked, SessionClose.IMMEDIATE)
                } else {
                    launchWork {
                        withManager { m ->
                            closeRetired()
                            if (passphraseRequired && live == null) m.expireFingerprintPeriod()
                            publishStatus(m)
                        }
                    }
                }
            }
            else -> Unit
        }
    }

    /**
     * "Stop the answer" on the lock screen (main thread): ends a running lease at once. The
     * answer written so far is kept as a stopped answer, and the session is closed as every other
     * end of a lease closes it ([endLease]): unattended while the keep-alive runs, so the model's
     * memory is saved first, unlike "Lock now". It asks for no passphrase, because it only ever
     * takes away what an attacker could otherwise wait for. Only while the app is locked: it never
     * locks an app that an unlock has opened in the meantime, and without a lease it does nothing.
     */
    fun stopAnswerBehindLock() {
        if (_state.value is LockState.Locked) lease?.let { endLease(it) }
    }

    /**
     * The app locks by itself (main thread): the background timer, and the check on coming back
     * to the foreground. As [lock], except that [endSession] may leave the session alive to
     * finish its work. No-op unless unlocked.
     */
    private fun lockByItself(dueAt: Long? = backgroundPolicy.dueAt(), askForKeepAlive: Boolean = false) {
        if (_state.value !is LockState.Unlocked) return
        val now = clock.elapsedMillis()
        // A lock by itself is due when the app left the screen plus the timeout; it may run
        // later (a timer that could not run while the process was frozen or the phone slept),
        // and then it counts as having happened when it was due. Without a due moment (none is
        // expected) it is now.
        lockAs(SessionEnd.LOCK_BY_ITSELF, lockedAt = dueAt?.let { minOf(it, now) } ?: now, askForKeepAlive = askForKeepAlive)
    }

    /**
     * Main thread: the app locks. Every lock starts the period of fingerprint unlock again, from
     * [lockedAt], the moment the lock was due ([Clock.elapsedMillis]), never later, except when
     * [passphraseRequired] is true ("Lock & require passphrase"), which expires the period at once
     * instead. For "Lock now" [lockedAt] is now, and for a lock by itself the moment the app left
     * the screen plus the timeout, if that is earlier than now (see [lockByItself]). A lock that
     * ran late must not count as recent use. The start or expiry is stored only after
     * [closeRetired] has destroyed the key (or, for a lease, left it to the lease), so the write
     * never holds the key in memory. It is done under the mutex inside [launchWork], and the
     * process is only ended when nothing holds the mutex ([considerEndingProcess]), so the write
     * is finished before the process can be ended.
     */
    /** Main thread: forces passphrase unlock on [LockScreen] and dismisses any active biometric unlock prompt. */
    private fun requirePassphraseWhileLocked() {
        passphraseRequired = true
        if (pendingPurpose == BiometricPurpose.UNLOCK) {
            pendingPurpose = null
            launcher?.cancelAuthentication()
            _unlockUi.update { it.copy(biometricPromptShowing = false) }
        }
        _status.update { if (it.biometricEnabled) it.copy(fingerprintPeriodOver = true) else it }
    }

    private fun lockAs(reason: SessionEnd, lockedAt: Long, askForKeepAlive: Boolean = false) {
        val knownWait = (_unlockUi.value.retryAtElapsed - clock.elapsedMillis()).coerceAtLeast(0)
        if (settingsRestorePickerHold != null || inspectingLockedRestore || deferredLockedRestore != null) {
            requirePassphraseWhileLocked()
        }
        leaveUnlocked(reason, lockedAt, askForKeepAlive)
        if (passphraseRequired) {
            _status.update { if (it.biometricEnabled) it.copy(fingerprintPeriodOver = true) else it }
        }
        enterLocked(waitMillis = knownWait)
        launchWork {
            withManager { m ->
                closeRetired()
                // Unless the user is already back in: an enrolment of the new session is not this lock's to cancel.
                if (live == null) {
                    m.cancelBiometricEnrollment()
                    m.cancelPendingRestore()
                }
                if (passphraseRequired) {
                    if (live == null) m.expireFingerprintPeriod()
                } else {
                    m.startFingerprintPeriod(lockedAt)
                }
                m.recordTrustedTime()
                // Wrong passphrases entered in Settings count too; the lock screen shows their wait.
                val waitMillis = m.backoffRemainingMillis()
                _unlockUi.update { it.copy(retryAtElapsed = retryAt(waitMillis)) }
                publishStatus(m)
            }
        }
    }

    /** Main thread: everything that belongs to the unlocked state goes, whatever the state is now. */
    private fun leaveUnlocked(reason: SessionEnd, lockedAt: Long = clock.elapsedMillis(), askForKeepAlive: Boolean = false) {
        // Cancelled here, but said only at the end, once the session has been handed on: see [lockPending].
        lockTimer?.cancel()
        lockTimer = null
        backgroundPolicy.reset()
        enrollmentProof = null
        offerProof = null
        _fingerprintOffer.value = null
        _settingsRestorePrompt.value?.file?.delete()
        _settingsRestorePrompt.value = null
        _settingsBackupExported.value = false
        _settingsBackupError.value = null
        _openUsbShareRequested.value = false
        // An enrolment prompt belongs to the unlocked state; the lock cancels its new key. It is
        // pending no longer, so that it cannot keep the locked, idle process alive, and a
        // callback that arrives late is ignored without a message.
        if (pendingPurpose == BiometricPurpose.ENROLL) {
            pendingPurpose = null
            _unlockUi.update { it.copy(biometricPromptShowing = false) }
        }
        // The reference goes before the session is retired: from this line on nothing can pick
        // its key up for a new wrap (a passphrase change, a fingerprint enrolment), whatever
        // order the work that follows runs in.
        val ending = live
        live = null
        ending?.let { endSession(it, reason, lockedAt, askForKeepAlive) }
        _sessionGeneration.update { it + 1 }
        refreshLockPending()
    }

    /** True while another activity is on screen, or one destroyed on screen is being replaced. Main thread. */
    fun hasOtherOnScreen(who: Any): Boolean = (onScreen - who).isNotEmpty() || successors > 0

    /**
     * The activity [who] went to the background (not for a configuration change). Main thread.
     * With nothing unlocked and nothing left to finish, this is where the process ends.
     */
    fun onBackground(who: Any = Unit) {
        onScreen.remove(who)
        if (onScreen.isEmpty() && successors == 0) {
            val delayMillis = backgroundPolicy.onBackground(clock.elapsedMillis(), _status.value.lockTimeoutSeconds * 1000L)
            if (_state.value is LockState.Unlocked) scheduleLock(delayMillis)
        }
        dropUnlockPromptOutOfSight()
        considerEndingProcess()
    }

    /**
     * Main thread: with nothing of the app on screen or on its way there, a fingerprint prompt
     * for unlocking is no longer showing, whatever its callback said or did not say. Android
     * takes such a prompt away when its app leaves the screen, and normally reports that; when
     * the report never comes, a pending unlock would keep the locked, idle process alive for
     * ever. So it is dropped here, and a callback that arrives late is ignored as any callback
     * without a pending purpose is. An enrolment is not touched: it happens while unlocked, and
     * the lock drops it ([leaveUnlocked]).
     */
    private fun dropUnlockPromptOutOfSight() {
        if (onScreen.isNotEmpty() || arriving.isNotEmpty() || successors > 0) return
        if (pendingPurpose != BiometricPurpose.UNLOCK) return
        pendingPurpose = null
        _unlockUi.update { it.copy(biometricPromptShowing = false) }
    }

    /**
     * Main thread. A lock that is due now (a timeout of zero, "Immediately") is taken at once,
     * and when nothing of the app is on screen its close asks for the keep-alive (see the class
     * comment). The timer runs on the main dispatcher's clock, which may stand still while the
     * phone sleeps or the process is frozen. While it waits, [lockPending] is true, and that is
     * what asks for the keep-alive that lets it run on time; where the keep-alive is refused or
     * lost, [onForeground] makes up for the timer before anything of the session can be seen
     * again, and until then the key stays in memory longer than the timeout.
     */
    private fun scheduleLock(delayMillis: Long) {
        lockTimer?.cancel()
        lockTimer = null
        if (delayMillis <= 0L) {
            // Due now, out of sight: the moment the keep-alive for its close can still be started.
            lockByItself(askForKeepAlive = onScreen.isEmpty() && arriving.isEmpty() && successors == 0)
        } else {
            lockTimer = main.launch {
                delay(delayMillis)
                // Fired: no longer pending, whatever the lock below finds (it publishes the change itself).
                lockTimer = null
                lockByItself()
                refreshLockPending()
            }
        }
        refreshLockPending()
    }

    /**
     * The activity [who] is visible again. Also catches the timers that could not run (process
     * frozen, phone asleep): the lock's own, the one that ends a screenshot allowance, and the
     * one that ends a lease.
     */
    fun onForeground(who: Any = Unit) {
        onScreen.add(who)
        arriving.remove(who)
        lockTimer?.cancel()
        lockTimer = null
        screenshots.current()
        lease?.let { if (clock.elapsedMillis() >= it.untilElapsed) endLease(it) }
        // Read before onForeground clears it: a lock made up for here counts from when it was due.
        val dueAt = backgroundPolicy.dueAt()
        if (backgroundPolicy.onForeground(clock.elapsedMillis())) lockByItself(dueAt)
        // After the lock made up for, if there was one, as at every lock (see lockPending).
        refreshLockPending()
    }

    /**
     * A MainActivity ([who]) was created. Main thread. Until it reaches the screen, or is
     * destroyed, the process is expected to be seen. If it is the successor of one destroyed on
     * screen, that one's place is taken.
     */
    fun onActivityCreated(who: Any = Unit) {
        // Someone is back: what they leave from now on is judged afresh.
        termsDeclined = false
        activities++
        if (successors > 0) successors--
        arriving.add(who)
    }

    /**
     * A MainActivity ([who]) that was created settled in the stopped state without reaching the
     * screen (for example when the screen turned off or the user left while [MainActivity] was
     * being recreated). Main thread.
     */
    fun onActivityCreatedStopped(who: Any = Unit) {
        if (!arriving.remove(who)) return
        if (onScreen.isEmpty() && arriving.isEmpty() && successors == 0 && backgroundPolicy.dueAt() == null) {
            val delayMillis = backgroundPolicy.onBackground(clock.elapsedMillis(), _status.value.lockTimeoutSeconds * 1000L)
            if (_state.value is LockState.Unlocked) scheduleLock(delayMillis)
        }
        dropUnlockPromptOutOfSight()
        considerEndingProcess()
    }

    /**
     * A MainActivity was destroyed; [finished]: for good (back pressed), not for a configuration
     * change. The screens' state is shared by every instance (it lives in the session), so it is
     * cleared only when the last instance finishes; the session stays until the lock engages.
     *
     * Then it looks again, as when the app leaves the screen: an activity that was on its way
     * there may have been all that held an unlock prompt or the process. During a rotation this
     * changes nothing, since the instance destroyed on screen leaves a successor counted.
     */
    fun onActivityDestroyed(finished: Boolean, who: Any = Unit) {
        activities = (activities - 1).coerceAtLeast(0)
        // One that never reached the screen is on its way there no longer.
        arriving.remove(who)
        // Destroyed while still on screen and not for good: a rotation, or the activity being
        // built again. Its successor is on its way, so the app has not left the screen.
        val wasOnScreen = onScreen.remove(who)
        if (wasOnScreen && !finished) successors++
        if (finished && activities == 0) {
            arriving.clear()
            successors = 0
            // A prompt that was showing went with the activity; none is pending any more.
            if (pendingPurpose != null) {
                if (pendingPurpose == BiometricPurpose.ENROLL) cancelEnrollment()
                pendingPurpose = null
                _unlockUi.update { it.copy(biometricPromptShowing = false) }
            }
            pendingExportSaveFile?.delete()
            pendingExportSaveFile = null
            pendingExportSaveHold?.release(checkEnd = false)
            pendingExportSaveHold = null
            _pendingExportSaveRequest.value = null
            setupRestorePickerHold?.release(checkEnd = false)
            setupRestorePickerHold = null
            _pendingSetupRestoreOpenRequest.value = 0
            val hadPendingSettingsRestore = settingsRestorePickerHold != null ||
                deferredLockedRestore != null ||
                inspectingLockedRestore
            settingsRestorePickerHold?.release(checkEnd = false)
            settingsRestorePickerHold = null
            _pendingSettingsRestoreOpenRequest.value = 0
            deferredLockedRestore?.file?.delete()
            deferredLockedRestore = null
            inspectingLockedRestore = false
            usbShareBackupPickerHold?.release(checkEnd = false)
            usbShareBackupPickerHold = null
            _pendingUsbShareBackupOpenRequest.value = 0
            deferredUsbShareBackup?.file?.delete()
            deferredUsbShareBackup = null
            _openUsbShareRequested.value = false
            if (hadPendingSettingsRestore) {
                val cleanupHold = BackgroundHold()
                work.launch {
                    try {
                        cancelPreparedSettingsRestore()
                    } finally {
                        withContext(NonCancellable + mainDispatcher) { cleanupHold.release() }
                    }
                }
            }
            live?.session?.clearScreens()
        }
        if (wasOnScreen && finished && onScreen.isEmpty() && successors == 0 && backgroundPolicy.dueAt() == null) {
            val delayMillis = backgroundPolicy.onBackground(clock.elapsedMillis(), _status.value.lockTimeoutSeconds * 1000L)
            if (_state.value is LockState.Unlocked) scheduleLock(delayMillis)
        }
        dropUnlockPromptOutOfSight()
        considerEndingProcess()
    }

    // --- First run ----------------------------------------------------------------------------

    /**
     * Creates the passphrase from the two entries of the first-run screen (main thread), then
     * opens the first session. Both arrays are cleared here. The rules are checked before
     * anything is made; while they are not met nothing exists on disk or in the key store. The
     * agreement to the terms that was given before ([acceptTerms]) is written with the first
     * configuration; when this lock asks for terms and none was given, nothing is done.
     */
    fun setUp(first: CharArray, second: CharArray) {
        val from = _state.value
        // The agreement given before the set-up goes into the first configuration; without one
        // (a lock that asks for terms) there is no set-up.
        val terms = pendingTerms
        if (from != LockState.SetupRequired || _setupUi.value.busy || (termsVersion > 0 && terms?.version != termsVersion)) {
            first.wipe()
            second.wipe()
            return
        }
        val problem = PassphraseRules.checkNew(first, second)
        second.wipe()
        if (problem != null) {
            first.wipe()
            _setupUi.value = SetupUi(problem = problem)
            return
        }
        _setupUi.value = SetupUi(busy = true)
        launchWork {
            try {
                withManager { m ->
                    closeRetired()
                    val result = whileOthersStandAside { m.setUp(first, terms) }
                    passphraseRequired = false
                    maintenanceScheduling.apply(
                        m.config?.backgroundMaintenance != false,
                        m.messageLifetimeHours,
                        m.pinnedLifetimeHours,
                    )
                    publishStatus(m)
                    open(m, result.key, from, if (biometricAvailable()) FingerprintOffer.FIRST_SETUP to result.proof else null)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _setupUi.update { it.copy(error = describe(e)) }
            } finally {
                first.wipe()
                _setupUi.update { it.copy(busy = false) }
            }
        }
    }

    /**
     * Requests the activity-level `OpenDocument` picker for `"Restore from backup"` on the
     * first-run set-up screen, holding [BackgroundHold] in [AppLock] so configuration changes
     * inside `DocumentsUI` never release the hold prematurely after a reset (`END-01`).
     */
    fun requestOpenSetupRestoreDocument() {
        val from = _state.value
        val terms = pendingTerms
        if (from != LockState.SetupRequired || _setupUi.value.busy || (termsVersion > 0 && terms?.version != termsVersion)) {
            return
        }
        _setupUi.value.restorePrompt?.file?.delete()
        _setupUi.update { it.copy(restorePrompt = null, restoreError = null) }
        setupRestorePickerHold?.release(checkEnd = false)
        setupRestorePickerHold = BackgroundHold()
        _pendingSetupRestoreOpenRequest.value = ++nextBackupDocumentRequestId
    }

    fun onSetupRestorePickerLaunched() {
        _pendingSetupRestoreOpenRequest.value = 0
    }

    fun onSetupRestorePickerLaunchFailed() {
        val hold = setupRestorePickerHold
        setupRestorePickerHold = null
        _pendingSetupRestoreOpenRequest.value = 0
        if (_state.value == LockState.SetupRequired) {
            _setupUi.update { it.copy(restoreError = BackupRestoreError.IO_FAILED) }
        }
        hold?.release()
    }

    fun onSetupRestoreDocumentChosen(openInput: (() -> InputStream?)?) {
        val hold = setupRestorePickerHold
        setupRestorePickerHold = null
        _pendingSetupRestoreOpenRequest.value = 0
        if (openInput == null) {
            hold?.release()
            return
        }
        beginSetupRestore(openInput, hold)
    }

    /**
     * "Restore from backup" on the first-run set-up screen (main thread): inspects the selected
     * `.proseplow` document's outer 33-byte `PPB` header and, when valid, caches the ciphertext
     * file and opens the secure backup credentials dialog.
     */
    fun beginSetupRestore(openStream: () -> InputStream?) {
        beginSetupRestore(openStream, pickerHold = null)
    }

    private fun beginSetupRestore(openStream: () -> InputStream?, pickerHold: BackgroundHold?) {
        val from = _state.value
        val terms = pendingTerms
        if (from != LockState.SetupRequired || _setupUi.value.busy || (termsVersion > 0 && terms?.version != termsVersion)) {
            pickerHold?.release()
            return
        }
        _setupUi.value.restorePrompt?.file?.delete()
        _setupUi.value = SetupUi(busy = true)
        work.launch {
            try {
                when (val inspected = inspectBackup(openStream)) {
                    is BackupInspection.Ready -> {
                        val stillSetup = withContext(mainDispatcher) { _state.value == from }
                        if (!stillSetup) {
                            inspected.file.delete()
                        } else {
                            _setupUi.value = SetupUi(restorePrompt = SetupRestorePrompt(inspected.file, inspected.header))
                        }
                    }
                    BackupInspection.Invalid -> _setupUi.value = SetupUi(restoreError = BackupRestoreError.INVALID_FILE)
                    BackupInspection.IoFailed -> _setupUi.value = SetupUi(restoreError = BackupRestoreError.IO_FAILED)
                }
            } finally {
                withContext(NonCancellable + mainDispatcher) {
                    _setupUi.update { it.copy(busy = false) }
                    if (pickerHold != null) pickerHold.release() else considerEndingProcess()
                }
            }
        }
    }

    /** Dismisses the first-run backup restore dialog and deletes its temporary cached ciphertext file. */
    fun cancelSetupRestore() {
        if (_setupUi.value.busy) return
        _setupUi.value.restorePrompt?.file?.delete()
        _setupUi.update { it.copy(restorePrompt = null, restoreError = null) }
    }

    /**
     * Verifies and atomically restores the pending first-run `.proseplow` bundle under a freshly
     * generated [DataKey] and new hardware Keystore binding key, wiping [backupPassphrase] and
     * [exportKey] before returning.
     */
    fun submitSetupRestore(backupPassphrase: CharArray, exportKey: CharArray?) {
        val from = _state.value
        val terms = pendingTerms
        val prompt = _setupUi.value.restorePrompt
        if (from != LockState.SetupRequired || prompt == null || _setupUi.value.busy || (termsVersion > 0 && terms?.version != termsVersion)) {
            backupPassphrase.wipe()
            exportKey?.wipe()
            return
        }
        val passphraseProblem = PassphraseRules.check(backupPassphrase)
        if (passphraseProblem != null) {
            backupPassphrase.wipe()
            exportKey?.wipe()
            _setupUi.update { it.copy(restorePrompt = prompt.copy(error = passphraseProblem.toBackupRestoreError())) }
            return
        }
        val exportKeyRaw: ByteArray? = if (prompt.header.requiresExportKey) {
            val parsed = ExportKey.parse(exportKey ?: CharArray(0))
            exportKey?.wipe()
            when (parsed) {
                is ExportKey.ParseResult.Valid -> parsed.rawBytes
                ExportKey.ParseResult.Empty -> {
                    backupPassphrase.wipe()
                    _setupUi.update { it.copy(restorePrompt = prompt.copy(error = BackupRestoreError.EXPORT_KEY_EMPTY)) }
                    return
                }
                is ExportKey.ParseResult.WrongWordCount -> {
                    backupPassphrase.wipe()
                    _setupUi.update { it.copy(restorePrompt = prompt.copy(error = BackupRestoreError.EXPORT_KEY_WORD_COUNT)) }
                    return
                }
                is ExportKey.ParseResult.UnknownWord -> {
                    backupPassphrase.wipe()
                    _setupUi.update { it.copy(restorePrompt = prompt.copy(error = BackupRestoreError.EXPORT_KEY_UNKNOWN_WORD)) }
                    return
                }
                ExportKey.ParseResult.ChecksumMismatch -> {
                    backupPassphrase.wipe()
                    _setupUi.update { it.copy(restorePrompt = prompt.copy(error = BackupRestoreError.EXPORT_KEY_CHECKSUM)) }
                    return
                }
            }
        } else {
            exportKey?.wipe()
            null
        }

        _setupUi.update { it.copy(busy = true, error = null, restorePrompt = prompt.copy(error = null)) }
        launchWork {
            try {
                withManager { m ->
                    closeRetired()
                    if (!m.canSetUp()) {
                        prompt.file.delete()
                        _setupUi.update { it.copy(restorePrompt = null, error = "The app is already set up") }
                        return@withManager
                    }
                    val bundleKey = try {
                        whileOthersStandAside { m.deriveBackupKey(prompt.header, backupPassphrase, exportKeyRaw) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        _setupUi.update { it.copy(restorePrompt = prompt.copy(error = BackupRestoreError.IO_FAILED)) }
                        return@withManager
                    }
                    exportKeyRaw?.fill(0)
                    val bundleCrypto = DataCrypto(bundleKey)
                    val newDataKey = m.generateDataKey()
                    val stageCrypto = DataCrypto(DataKey(newDataKey.bytes))
                    val metadata = try {
                        FileInputStream(prompt.file).use { stream ->
                            backupArchive.stageRestore(stream, prompt.header, bundleCrypto, stageCrypto, clock.wallMillis())
                        }
                    } catch (_: UndecryptableException) {
                        newDataKey.destroy()
                        _setupUi.update { it.copy(restorePrompt = prompt.copy(error = BackupRestoreError.WRONG_CREDENTIALS)) }
                        return@withManager
                    } catch (_: InvalidBackupBundleException) {
                        newDataKey.destroy()
                        _setupUi.update { it.copy(restorePrompt = prompt.copy(error = BackupRestoreError.WRONG_CREDENTIALS)) }
                        return@withManager
                    } catch (_: IOException) {
                        newDataKey.destroy()
                        _setupUi.update { it.copy(restorePrompt = prompt.copy(error = BackupRestoreError.IO_FAILED)) }
                        return@withManager
                    } finally {
                        bundleCrypto.destroy()
                        stageCrypto.destroy()
                    }

                    val cleanupPartialInstall = {
                        DataReset.deleteAllData(files)
                        backupArchive.cleanTemporaryFiles()
                    }
                    val result = try {
                        whileOthersStandAside { m.commitFirstRunRestore(newDataKey, backupPassphrase, metadata, terms, cleanupPartialInstall) { backupArchive.installStagedRestore() } }
                    } catch (e: Exception) {
                        newDataKey.destroy()
                        backupArchive.cleanTemporaryFiles()
                        throw e
                    }
                    prompt.file.delete()
                    passphraseRequired = false
                    maintenanceScheduling.apply(
                        m.config?.backgroundMaintenance != false,
                        m.messageLifetimeHours,
                        m.pinnedLifetimeHours,
                    )
                    publishStatus(m)
                    _backupRestored.value = true
                    open(m, result.key, from, if (biometricAvailable()) FingerprintOffer.FIRST_SETUP to result.proof else null)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _setupUi.update { it.copy(error = describe(e)) }
            } finally {
                exportKeyRaw?.fill(0)
                backupPassphrase.wipe()
                _setupUi.update { it.copy(busy = false) }
            }
        }
    }

    // --- The terms ----------------------------------------------------------------------------

    /**
     * "Agree and continue" on the terms' confirmation screen (main thread): the terms of
     * [termsVersion] are agreed to now, by the date and time a person can set ([Clock.wallMillis],
     * kept within what a configuration accepts). Only from [LockState.TermsRequired], and once
     * at a time.
     *
     * Before the set-up the agreement is only held ([pendingTerms]) and the set-up screen follows;
     * nothing is stored until a passphrase is. Before the lock screen it is written and made
     * durable first, and the lock screen follows only then; when that fails, the flow stays and
     * says so ([termsUi]), and pressing again tries again. A reset or another start in between
     * wins: the lock screen is only shown if the flow is still what is on screen.
     */
    fun acceptTerms() {
        val from = _state.value as? LockState.TermsRequired ?: return
        if (termsVersion <= 0 || _termsUi.value.busy) return
        val agreement = TermsAgreement(termsVersion, clock.wallMillis().coerceIn(0, TrustedTime.MAX_WALL_MILLIS))
        if (from.beforeSetup) {
            pendingTerms = agreement
            _setupUi.value = SetupUi()
            _state.value = LockState.SetupRequired
            return
        }
        _termsUi.value = TermsUi(busy = true)
        launchWork {
            try {
                withManager { m ->
                    m.acceptTerms(agreement)
                    val waitMillis = m.backoffRemainingMillis()
                    publishStatus(m)
                    withContext(mainDispatcher) { if (_state.value == from) enterLocked(waitMillis) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _termsUi.update { it.copy(error = describe(e)) }
            } finally {
                _termsUi.update { it.copy(busy = false) }
            }
        }
    }

    /**
     * "I do not agree" (main thread): nothing is recorded, and an agreement held for the set-up is
     * dropped. The screen leaves the app; once nothing of it is on screen any more, the process
     * ends ([considerEndingProcess]), so that the next start begins the flow afresh. Only from
     * [LockState.TermsRequired].
     */
    fun declineTerms() {
        if (_state.value !is LockState.TermsRequired) return
        pendingTerms = null
        termsDeclined = true
        _termsUi.value = TermsUi()
        considerEndingProcess()
    }

    // --- Unlocking ----------------------------------------------------------------------------

    /**
     * Checks [passphrase] off the main thread and clears it afterwards. An empty entry is not
     * looked at: there is nothing to check or to count, and nothing to say (the lock screen never
     * submits one; this is the safeguard).
     */
    fun unlockWithPassphrase(passphrase: CharArray) {
        val from = _state.value
        if (_unlockUi.value.busy || from !is LockState.Locked || passphrase.isEmpty()) {
            passphrase.wipe()
            return
        }
        if (pendingPurpose == BiometricPurpose.UNLOCK) {
            pendingPurpose = null
            launcher?.cancelAuthentication()
        }
        val attempt = ++activeUnlockAttempt
        _unlockUi.update { it.copy(busy = true, wrongPassphrase = false, rejected = null, notice = null, error = null, biometricPromptShowing = false) }
        launchWork {
            try {
                withManager { m ->
                    if (!withContext(mainDispatcher) { _state.value == from }) return@withManager
                    when (val result = whileOthersStandAside { m.checkPassphrase(passphrase) }) {
                        is PassphraseResult.Success -> {
                            if (!withContext(mainDispatcher) { _state.value == from }) {
                                result.key.destroy()
                                if (passphraseRequired && live == null) m.expireFingerprintPeriod()
                                publishStatus(m)
                                return@withManager
                            }
                            val (deferred, inspectingWhileUnlocking) = withContext(mainDispatcher) {
                                val d = deferredLockedRestore.also { deferredLockedRestore = null }
                                val insp = inspectingLockedRestore &&
                                    (clock.elapsedMillis() - inspectingLockedRestoreStartedAtElapsed <= LockManager.PROOF_VALIDITY_MILLIS)
                                d to insp
                            }
                            val freshDeferred = deferred?.takeIf {
                                clock.elapsedMillis() - it.pickedAtElapsedMillis <= LockManager.PROOF_VALIDITY_MILLIS
                            }
                            if (deferred != null && freshDeferred == null) {
                                deferred.file.delete()
                            }
                            val shouldPrepareRestore = freshDeferred != null || inspectingWhileUnlocking
                            val preparedRestoreOk = if (shouldPrepareRestore) {
                                try {
                                    whileOthersStandAside { m.prepareSettingsRestoreAfterUnlock(passphrase) }
                                    true
                                } catch (e: CancellationException) {
                                    freshDeferred?.file?.delete()
                                    throw e
                                } catch (_: Exception) {
                                    freshDeferred?.file?.delete()
                                    false
                                }
                            } else {
                                false
                            }
                            val resumeRestore = if (preparedRestoreOk) freshDeferred else null
                            passphraseRequired = false
                            val again = !preparedRestoreOk && m.config?.fingerprintInvalidated == true && biometricAvailable()
                            publishStatus(m)
                            openOrReattach(m, result.key, from, if (again) FingerprintOffer.AGAIN to result.proof else null)
                            if (resumeRestore != null) {
                                withContext(mainDispatcher) {
                                    if (_state.value is LockState.Unlocked && live != null) {
                                        _settingsRestorePrompt.value = SettingsRestorePrompt(resumeRestore.file, resumeRestore.header)
                                    } else {
                                        resumeRestore.file.delete()
                                    }
                                }
                            }
                        }
                        is PassphraseResult.Wrong -> _unlockUi.update {
                            it.copy(wrongPassphrase = true, retryAtElapsed = retryAt(result.retryInMillis))
                        }
                        is PassphraseResult.Throttled -> _unlockUi.update { it.copy(retryAtElapsed = retryAt(result.retryInMillis)) }
                        is PassphraseResult.Rejected -> _unlockUi.update { it.copy(rejected = result.problem) }
                        is PassphraseResult.Unrecoverable -> withContext(mainDispatcher) {
                            if (_state.value == from) _state.value = LockState.Unrecoverable(result.reason)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _unlockUi.update { it.copy(error = describe(e)) }
            } finally {
                passphrase.wipe()
                withContext(NonCancellable + mainDispatcher) {
                    if (activeUnlockAttempt == attempt) _unlockUi.update { it.copy(busy = false) }
                }
            }
        }
    }

    /**
     * Shows the fingerprint prompt automatically, once per lock (main thread; called on every
     * resume of the lock screen). If it could not be shown, the next resume tries again. Not
     * while the period of fingerprint unlock has run out ([SecurityStatus.fingerprintPeriodOver]);
     * should that have changed since it was published, the lock manager refuses the cipher, and
     * no prompt is shown either.
     */
    fun autoPromptBiometric(forGeneration: Int) {
        if (autoPromptedGeneration == forGeneration) return
        autoPromptedGeneration = forGeneration
        val status = _status.value
        if (!passphraseRequired && status.biometricEnabled && !status.fingerprintPeriodOver) requestBiometricUnlock()
    }

    fun requestBiometricUnlock() {
        if (passphraseRequired || unlockPromptPreparing || _unlockUi.value.biometricPromptShowing || _unlockUi.value.busy || _state.value !is LockState.Locked) return
        unlockPromptPreparing = true
        launchWork {
            try {
                val cipher = withManager { m ->
                    dropBiometricIfGone(m)
                    val result = if (passphraseRequired) BiometricCipherResult.PeriodOver else m.biometricUnlockCipher()
                    publishStatus(m)
                    (result as? BiometricCipherResult.Ready)?.cipher
                }
                if (cipher != null && !passphraseRequired) launchPrompt(BiometricPurpose.UNLOCK, cipher)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _unlockUi.update { it.copy(error = describe(e)) }
            } finally {
                withContext(NonCancellable + mainDispatcher) { unlockPromptPreparing = false }
            }
        }
    }

    /**
     * Shows the prompt through the attached activity. When that is not possible (no activity, or
     * its state is already saved, in which case androidx.biometric would silently not show it),
     * nothing stays pending: an unlock prompt is offered again on the next resume, an enrolment
     * is cancelled.
     */
    private suspend fun launchPrompt(purpose: BiometricPurpose, cipher: Cipher) {
        val shown = withContext(mainDispatcher) {
            // An unlock prompt is only for the lock screen; the passphrase may have been faster.
            val wanted = if (purpose == BiometricPurpose.UNLOCK) {
                _state.value is LockState.Locked && !_unlockUi.value.busy && pendingPurpose == null && !passphraseRequired && !_status.value.fingerprintPeriodOver
            } else {
                live != null && pendingPurpose == null
            }
            if (!wanted) {
                if (purpose == BiometricPurpose.UNLOCK) autoPromptedGeneration = -1
                return@withContext false
            }
            pendingPurpose = purpose
            val ok = try {
                launcher?.authenticate(cipher, purpose) == true
            } catch (_: Exception) {
                false
            }
            if (ok) {
                _unlockUi.update { it.copy(biometricPromptShowing = true) }
            } else {
                pendingPurpose = null
                if (purpose == BiometricPurpose.UNLOCK) autoPromptedGeneration = -1
            }
            ok
        }
        if (!shown && purpose == BiometricPurpose.ENROLL) {
            enrollmentProof = null
            withManager { m -> m.cancelBiometricEnrollment() }
            _unlockUi.update { it.copy(notice = BiometricNotice.ENROLL_FAILED) }
        }
    }

    /** The activity's prompt callback (main thread): the user authenticated and [cipher] may be used. */
    fun onBiometricSucceeded(cipher: Cipher?) {
        val purpose = pendingPurpose ?: return
        pendingPurpose = null
        val from = _state.value
        val unlocking = purpose == BiometricPurpose.UNLOCK
        if (unlocking && (passphraseRequired || _unlockUi.value.busy || from !is LockState.Locked)) {
            _unlockUi.update { it.copy(biometricPromptShowing = false) }
            return
        }
        val attempt = if (unlocking) ++activeUnlockAttempt else 0
        _unlockUi.update { it.copy(busy = if (unlocking) true else it.busy, biometricPromptShowing = false) }
        launchWork {
            try {
                withManager { m ->
                    if (purpose == BiometricPurpose.ENROLL) {
                        val proof = enrollmentProof
                        val key = live?.key
                        enrollmentProof = null
                        val ok = cipher != null && proof != null && key != null && try {
                            m.completeBiometricEnrollment(proof, key, cipher)
                            true
                        } catch (_: Exception) {
                            false
                        }
                        if (!ok) m.cancelBiometricEnrollment()
                        _unlockUi.update { it.copy(notice = if (ok) BiometricNotice.ENROLLED else BiometricNotice.ENROLL_FAILED) }
                    } else if (cipher != null && !passphraseRequired && withContext(mainDispatcher) { !passphraseRequired && _state.value == from }) {
                        when (val result = m.unlockWithBiometric(cipher)) {
                            is BiometricUnlockResult.Unlocked -> openOrReattach(m, result.key, from, offer = null)
                            BiometricUnlockResult.NotEnabled, BiometricUnlockResult.Removed ->
                                _unlockUi.update { it.copy(notice = BiometricNotice.UNLOCK_FAILED) }
                            BiometricUnlockResult.Failed -> _unlockUi.update { it.copy(notice = BiometricNotice.UNLOCK_UNAVAILABLE) }
                            // The period ran out while the prompt was showing. Nothing to say but
                            // what the lock screen now shows (publishStatus below): the passphrase
                            // is needed, and fingerprint unlock stays set up.
                            BiometricUnlockResult.PeriodOver -> Unit
                        }
                    }
                    publishStatus(m)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _unlockUi.update { it.copy(error = describe(e)) }
            } finally {
                if (unlocking) {
                    withContext(NonCancellable + mainDispatcher) {
                        if (activeUnlockAttempt == attempt) _unlockUi.update { it.copy(busy = false) }
                    }
                }
            }
        }
    }

    /** The prompt ended without success (main thread). Codes are androidx.biometric.BiometricPrompt's. */
    fun onBiometricError(code: Int) {
        val purpose = pendingPurpose ?: return
        pendingPurpose = null
        _unlockUi.update { it.copy(biometricPromptShowing = false) }
        launchWork {
            try {
                withManager { m ->
                    when (code) {
                        ERROR_NO_BIOMETRICS, ERROR_HW_NOT_PRESENT, ERROR_HW_UNAVAILABLE, ERROR_SECURITY_UPDATE_REQUIRED -> {
                            if (purpose == BiometricPurpose.UNLOCK) {
                                // Kept unless no strong biometric is enrolled any more; the passphrase is used meanwhile.
                                val hadFingerprint = m.config?.biometric != null
                                dropBiometricIfGone(m)
                                val removed = hadFingerprint && m.config?.biometric == null
                                _unlockUi.update { it.copy(notice = if (removed) BiometricNotice.REMOVED else BiometricNotice.UNLOCK_UNAVAILABLE) }
                            }
                        }
                        ERROR_LOCKOUT, ERROR_LOCKOUT_PERMANENT -> _unlockUi.update { it.copy(notice = BiometricNotice.LOCKED_OUT) }
                        else -> Unit
                    }
                    if (purpose == BiometricPurpose.ENROLL) {
                        enrollmentProof = null
                        // The new key goes; a fingerprint unlock already set up stays as it was.
                        m.cancelBiometricEnrollment()
                        if (code != ERROR_NEGATIVE_BUTTON && code != ERROR_USER_CANCELED) {
                            _unlockUi.update { it.copy(notice = BiometricNotice.ENROLL_FAILED) }
                        }
                    }
                    publishStatus(m)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _unlockUi.update { it.copy(error = describe(e)) }
            }
        }
    }

    fun attach(launcher: BiometricLauncher) {
        this.launcher = launcher
    }

    fun detach(launcher: BiometricLauncher) {
        if (this.launcher === launcher) this.launcher = null
    }

    fun noticeShown() = _unlockUi.update { it.copy(notice = null) }

    /**
     * The activity found no prompt fragment of androidx.biometric although the lock screen
     * thinks a prompt is showing (main thread, on resume): the prompt ended without a callback.
     * Only the "showing" flag is cleared, which re-enables the fingerprint button. The pending
     * purpose stays, so a callback that is merely late (it is posted separately from the
     * fragment's removal) is still handled.
     */
    fun onBiometricPromptAbsent() {
        if (_unlockUi.value.biometricPromptShowing) _unlockUi.update { it.copy(biometricPromptShowing = false) }
    }

    private fun cancelEnrollment() {
        enrollmentProof = null
        launchWork { withManager { m -> m.cancelBiometricEnrollment() } }
    }

    // --- Settings (only while unlocked) -------------------------------------------------------

    /**
     * Checks the passphrase for a change in Settings (counted like a lock screen attempt). A wait
     * that follows is published in [unlockUi] ([UnlockUi.retryAtElapsed]) exactly as at the lock
     * screen, so that both count down the same wait from the same source.
     */
    suspend fun checkPassphrase(passphrase: CharArray): PassphraseCheck = op { m ->
        when (val result = whileOthersStandAside { m.checkPassphrase(passphrase) }) {
            is PassphraseResult.Success -> {
                result.key.destroy() // The session already has the key.
                if (live != null) passphraseRequired = false
                else if (passphraseRequired) m.expireFingerprintPeriod()
                PassphraseCheck.Ok(result.proof)
            }
            is PassphraseResult.Wrong -> {
                _unlockUi.update { it.copy(retryAtElapsed = retryAt(result.retryInMillis)) }
                PassphraseCheck.Wrong(result.retryInMillis)
            }
            is PassphraseResult.Throttled -> {
                _unlockUi.update { it.copy(retryAtElapsed = retryAt(result.retryInMillis)) }
                PassphraseCheck.Throttled(result.retryInMillis)
            }
            is PassphraseResult.Rejected -> PassphraseCheck.Rejected(result.problem)
            is PassphraseResult.Unrecoverable -> PassphraseCheck.Failed
        }
    }

    /** False if the app locked meanwhile (nothing was changed). */
    suspend fun changePassphrase(proof: PassphraseProof, newPassphrase: CharArray): Boolean = op { m ->
        val key = live?.key ?: return@op false
        whileOthersStandAside { m.changePassphrase(proof, key, newPassphrase) }
        true
    }

    suspend fun disableBiometric(proof: PassphraseProof) = op { m -> m.disableBiometric(proof) }

    /** Creates the biometric key and shows the prompt that authorises wrapping the data key. */
    suspend fun startBiometricEnrollment(proof: PassphraseProof): Boolean {
        val cipher = op { m ->
            if (live == null) return@op null
            try {
                enrollmentProof = proof
                m.prepareBiometricEnrollment(proof)
            } catch (e: Exception) {
                enrollmentProof = null
                throw e
            }
        } ?: return false
        launchPrompt(BiometricPurpose.ENROLL, cipher)
        return true
    }

    /** Accepts the offer made after an unlock: set fingerprint unlock up. */
    suspend fun acceptFingerprintOffer(): Boolean {
        _fingerprintOffer.value = null
        val proof = offerProof ?: return false
        offerProof = null
        return try {
            startBiometricEnrollment(proof)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            _unlockUi.update { it.copy(notice = BiometricNotice.ENROLL_FAILED) }
            false
        }
    }

    suspend fun declineFingerprintOffer() {
        _fingerprintOffer.value = null
        offerProof = null
        try {
            op { m -> m.dismissFingerprintInvalidated() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Not written: the offer comes again after the next passphrase unlock.
        }
    }

    suspend fun setLockTimeout(seconds: Int) = op { m -> m.setLockTimeout(seconds) }

    /** How long the fingerprint works after a lock; one of [LockConfig.FINGERPRINT_PERIOD_CHOICES_SECONDS]. */
    suspend fun setFingerprintPeriod(seconds: Int) = op { m -> m.setFingerprintPeriod(seconds) }

    /**
     * The readable copy of how long chats are kept, written when the user changes the setting
     * (the setting itself is the session's), and updating the maintenance job's schedule to
     * match. @throws IOException when it could not be written.
     */
    suspend fun setMessageLifetimeHours(hours: Int) = op { m ->
        m.setMessageLifetimeHours(hours)
        maintenanceScheduling.apply(m.config?.backgroundMaintenance != false, m.messageLifetimeHours, m.pinnedLifetimeHours)
    }

    /**
     * The readable copy of how long pinned chats are kept, written when the user changes the
     * setting (the setting itself is the session's), and updating the maintenance job's schedule
     * to match. @throws IOException when it could not be written.
     */
    suspend fun setPinnedLifetimeHours(hours: Int) = op { m ->
        m.setPinnedLifetimeHours(hours)
        maintenanceScheduling.apply(m.config?.backgroundMaintenance != false, m.messageLifetimeHours, m.pinnedLifetimeHours)
    }

    /**
     * The readable copy of the switch that keeps the model's memory, written when the user
     * changes the switch (the setting itself is the session's). @throws IOException when it
     * could not be written.
     */
    suspend fun setKeepModelMemory(keep: Boolean) = op { m -> m.setKeepModelMemory(keep) }

    /**
     * "Background maintenance": stores the setting, then schedules the job or cancels it.
     * @throws IOException when the setting could not be stored; nothing is scheduled or cancelled then.
     */
    suspend fun setBackgroundMaintenance(enabled: Boolean) = op { m ->
        m.setBackgroundMaintenance(enabled)
        maintenanceScheduling.apply(enabled, m.messageLifetimeHours, m.pinnedLifetimeHours)
    }

    // --- Background maintenance -----------------------------------------------------------------

    /**
     * A run of the background maintenance job (main thread). The work is the lock's own
     * clean-up of what has expired ([cleanUpWhileLocked]), under the mutex as always, and the
     * run holds the process until that work is done: while it lasts, [considerEndingProcess]
     * does not end the process. Then [onFinished] is called with a `release`, and the hold ends
     * only when `release` is called, never in the same step as [onFinished]: telling the
     * platform that a job is finished may itself only queue a message on the main thread, and
     * the process must not end before that message has been handled. The caller therefore
     * calls `release` from a later message of the main thread, queued after the platform's own.
     * `release` then looks at the process again, so it ends exactly as it would have without the
     * job. Calling `release` more than once does nothing more; if [onFinished] throws, the hold
     * is released at once.
     *
     * [startedForIt]: the process was started for this run, and this lock with it. Its [start]
     * runs the clean-up already, so the run waits for that start to end and does nothing more;
     * the clean-up is not run twice. In a process that was alive before (the app is open, or a
     * session is alive behind the lock) the run asks for the clean-up itself, through the mutex;
     * with a session alive that only stores the trusted time.
     *
     * It never touches a key or the stores, and opens nothing. Cancelling the returned job (the
     * platform stopped the run, or its service is destroyed) before the work is done stops
     * waiting; whatever the lock is doing goes on as its own work, [onFinished] is not called,
     * and the hold is released at once. Every way the run can end therefore either releases the
     * hold or hands `release` to [onFinished].
     */
    @OptIn(DelicateCoroutinesApi::class)
    fun startMaintenance(startedForIt: Boolean, onFinished: (release: () -> Unit) -> Unit): Job {
        maintenanceRuns++
        val start = starting
        var released = false
        // Main thread, like the count it lowers; once only.
        val release = {
            if (!released) {
                released = true
                maintenanceRuns--
                considerEndingProcess()
            }
        }
        // Atomic: a run that is cancelled before it began still passes its finally block, so it
        // can never go on holding the process.
        return main.launch(start = CoroutineStart.ATOMIC) {
            var done = false
            try {
                if (startedForIt && start != null) {
                    start.join()
                } else {
                    launchWork { withManager { m -> if (m.config != null) cleanUpWhileLocked(m) } }.join()
                }
                done = true
            } finally {
                withContext(NonCancellable) {
                    if (!done) {
                        release()
                    } else {
                        try {
                            onFinished(release)
                        } catch (e: RuntimeException) {
                            release()
                            throw e
                        }
                    }
                }
            }
        }
    }

    /**
     * Acquires a hold on the process for a background wakeup or boot-reschedule run (main thread).
     * While held, [considerEndingProcess] does not end the process; calling the returned release
     * callback on the main thread drops the hold once and re-evaluates [considerEndingProcess] so
     * a locked, off-screen process ends immediately when the wakeup finishes.
     */
    fun acquireBackgroundHold(): () -> Unit {
        val hold = BackgroundHold()
        return { hold.release() }
    }

    /** Whether an answer under way is finished behind the app's own lock; see the class comment. */
    suspend fun setFinishAnswerAfterLocking(enabled: Boolean) = op { m -> m.setFinishAnswerAfterLocking(enabled) }

    fun backupRestoredShown() {
        _backupRestored.value = false
    }

    fun backupExportedToastShown() {
        _backupExportedToast.value = false
    }

    fun backupErrorToastShown() {
        _backupErrorToast.value = null
    }

    fun clearSettingsBackupFeedback() {
        _settingsBackupExported.value = false
        _settingsBackupError.value = null
    }

    fun usbShareOpenRequestConsumed() {
        _openUsbShareRequested.value = false
    }

    /**
     * Requests the activity-level `OpenDocument` picker for attaching an optional encrypted
     * `.proseplow` backup on `"Share app over USB"`, holding [BackgroundHold] so `"Lock after:
     * Immediately"` (`LOCK-14`) or rotation inside `DocumentsUI` never lets `END-01` terminate the
     * process before the picker returns.
     */
    fun requestOpenUsbShareBackupDocument() {
        if (_state.value !is LockState.Unlocked || live == null) return
        deferredUsbShareBackup?.file?.delete()
        deferredUsbShareBackup = null
        usbShareBackupPickerHold?.release(checkEnd = false)
        usbShareBackupPickerHold = BackgroundHold()
        _pendingUsbShareBackupOpenRequest.value = ++nextBackupDocumentRequestId
    }

    fun onUsbShareBackupPickerLaunched() {
        _pendingUsbShareBackupOpenRequest.value = 0
    }

    fun onUsbShareBackupPickerLaunchFailed() {
        val hold = usbShareBackupPickerHold
        usbShareBackupPickerHold = null
        _pendingUsbShareBackupOpenRequest.value = 0
        val active = live
        if (_state.value is LockState.Unlocked && active != null) {
            active.session.onUsbShareBackupPickFailed(invalidFile = false)
        } else {
            _backupErrorToast.value = BackupRestoreError.IO_FAILED
        }
        hold?.release()
    }

    /**
     * Validates the outer 33-byte `"PPB"` v1 header and size bounds (`34 B..256 MiB`) of the
     * document chosen for `"Share app over USB"`, adopting the staged ciphertext immediately when
     * still unlocked or holding it for up to [LockManager.PROOF_VALIDITY_MILLIS] across an
     * immediate lock (`LOCK-14`).
     */
    fun onUsbShareBackupDocumentChosen(
        displayName: String?,
        openInput: (() -> InputStream?)?,
    ) {
        val hold = usbShareBackupPickerHold
        usbShareBackupPickerHold = null
        _pendingUsbShareBackupOpenRequest.value = 0
        if (openInput == null) {
            if (hold != null) hold.release() else considerEndingProcess()
            return
        }
        work.launch {
            try {
                val inspected = inspectBackup(openInput)
                withContext(NonCancellable + mainDispatcher) {
                    when (inspected) {
                        is BackupInspection.Ready -> {
                            if (inspected.file.length() <= BackupHeader.SIZE) {
                                inspected.file.delete()
                                val active = live
                                if (_state.value is LockState.Unlocked && active != null) {
                                    active.session.onUsbShareBackupPickFailed(invalidFile = true)
                                } else {
                                    _backupErrorToast.value = BackupRestoreError.INVALID_FILE
                                }
                            } else {
                                val active = live
                                when {
                                    _state.value is LockState.Unlocked && active != null -> {
                                        active.session.adoptStagedUsbShareBackup(displayName, inspected.file)
                                    }
                                    _state.value is LockState.Locked -> {
                                        deferredUsbShareBackup?.file?.delete()
                                        deferredUsbShareBackup = DeferredUsbShareBackup(
                                            displayName = displayName,
                                            file = inspected.file,
                                            pickedAtElapsedMillis = clock.elapsedMillis(),
                                        )
                                    }
                                    else -> inspected.file.delete()
                                }
                            }
                        }
                        BackupInspection.Invalid -> {
                            val active = live
                            if (_state.value is LockState.Unlocked && active != null) {
                                active.session.onUsbShareBackupPickFailed(invalidFile = true)
                            } else {
                                _backupErrorToast.value = BackupRestoreError.INVALID_FILE
                            }
                        }
                        BackupInspection.IoFailed -> {
                            val active = live
                            if (_state.value is LockState.Unlocked && active != null) {
                                active.session.onUsbShareBackupPickFailed(invalidFile = false)
                            } else {
                                _backupErrorToast.value = BackupRestoreError.IO_FAILED
                            }
                        }
                    }
                }
            } finally {
                withContext(NonCancellable + mainDispatcher) {
                    if (hold != null) hold.release() else considerEndingProcess()
                }
            }
        }
    }

    /**
     * Hands an already-sealed `.proseplow` ciphertext temp file to [AppLock] and requests the
     * activity-level `CreateDocument` launcher, holding [acquireBackgroundHold] so `"Lock after:
     * Immediately"` can lock the session (`LOCK-14`) without deleting the ciphertext or letting
     * `END-01` abort the file copy.
     */
    fun requestSaveExportedBackup(sealedTempFile: File, suggestedFileName: String) {
        pendingExportSaveFile?.delete()
        pendingExportSaveFile = sealedTempFile
        pendingExportSaveHold?.release(checkEnd = false)
        pendingExportSaveHold = BackgroundHold()
        _settingsBackupExported.value = false
        _settingsBackupError.value = null
        _pendingExportSaveRequest.value = PendingExportSaveRequest(++nextBackupDocumentRequestId, suggestedFileName)
    }

    fun onExportSavePickerLaunched(requestId: Int) {
        if (_pendingExportSaveRequest.value?.id == requestId) {
            _pendingExportSaveRequest.value = null
        }
    }

    fun onExportSavePickerLaunchFailed() {
        val tempFile = pendingExportSaveFile
        pendingExportSaveFile = null
        val hold = pendingExportSaveHold
        pendingExportSaveHold = null
        _pendingExportSaveRequest.value = null
        tempFile?.delete()
        if (_state.value is LockState.Unlocked) {
            _settingsBackupError.value = BackupRestoreError.IO_FAILED
        } else {
            _backupErrorToast.value = BackupRestoreError.IO_FAILED
        }
        hold?.release()
    }

    /**
     * Streams the sealed `.proseplow` ciphertext file queued by [requestSaveExportedBackup] to
     * [openOutput] (or deletes it on `null` cancellation) and releases the background picker hold.
     */
    fun completeSaveExportedBackup(openOutput: (() -> OutputStream?)?) {
        val tempFile = pendingExportSaveFile
        pendingExportSaveFile = null
        val hold = pendingExportSaveHold
        pendingExportSaveHold = null
        _pendingExportSaveRequest.value = null
        if (tempFile == null) {
            hold?.release()
            return
        }
        if (openOutput == null) {
            tempFile.delete()
            hold?.release()
            return
        }
        work.launch {
            var saved = false
            try {
                saved = try {
                    val out = openOutput() ?: throw IOException("Could not open destination output stream")
                    out.use { sink ->
                        FileInputStream(tempFile).use { source ->
                            source.copyTo(sink, bufferSize = 64 * 1024)
                        }
                        sink.flush()
                    }
                    true
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    false
                } finally {
                    tempFile.delete()
                }
                withContext(NonCancellable + mainDispatcher) {
                    if (_state.value is LockState.Unlocked) {
                        if (saved) {
                            _settingsBackupExported.value = true
                        } else {
                            _settingsBackupError.value = BackupRestoreError.IO_FAILED
                        }
                    } else if (saved) {
                        _backupExportedToast.value = true
                    } else {
                        _backupErrorToast.value = BackupRestoreError.IO_FAILED
                    }
                }
            } finally {
                withContext(NonCancellable + mainDispatcher) {
                    if (hold != null) hold.release() else considerEndingProcess()
                }
            }
        }
    }

    /**
     * Requests the activity-level `OpenDocument` picker for `"Restore backup"` in Security
     * Settings after current-passphrase confirmation, holding [BackgroundHold] across the picker
     * transition.
     */
    fun requestOpenSettingsRestoreDocument() {
        _settingsRestorePrompt.value?.file?.delete()
        _settingsRestorePrompt.value = null
        deferredLockedRestore?.file?.delete()
        deferredLockedRestore = null
        inspectingLockedRestore = false
        settingsRestorePickerHold?.release(checkEnd = false)
        settingsRestorePickerHold = BackgroundHold()
        _settingsBackupExported.value = false
        _settingsBackupError.value = null
        _pendingSettingsRestoreOpenRequest.value = ++nextBackupDocumentRequestId
    }

    fun onSettingsRestorePickerLaunched() {
        _pendingSettingsRestoreOpenRequest.value = 0
    }

    fun onSettingsRestorePickerLaunchFailed() {
        val hold = settingsRestorePickerHold ?: BackgroundHold()
        settingsRestorePickerHold = null
        _pendingSettingsRestoreOpenRequest.value = 0
        inspectingLockedRestore = false
        work.launch {
            try {
                cancelPreparedSettingsRestore()
                withContext(NonCancellable + mainDispatcher) {
                    if (_state.value is LockState.Unlocked) {
                        _settingsBackupError.value = BackupRestoreError.IO_FAILED
                    } else {
                        _backupErrorToast.value = BackupRestoreError.IO_FAILED
                    }
                }
            } finally {
                withContext(NonCancellable + mainDispatcher) { hold.release() }
            }
        }
    }

    /**
     * Handles the document returned by the activity-level `OpenDocument` picker for Settings
     * restore, either opening [settingsRestorePrompt] immediately while unlocked or deferring it
     * across an immediate lock (`LOCK-14`) for the next passphrase unlock within 2 minutes.
     */
    fun onSettingsRestoreDocumentChosen(openInput: (() -> InputStream?)?) {
        val hold = settingsRestorePickerHold
        settingsRestorePickerHold = null
        _pendingSettingsRestoreOpenRequest.value = 0
        if (openInput == null) {
            inspectingLockedRestore = false
            work.launch {
                try {
                    cancelPreparedSettingsRestore()
                } finally {
                    withContext(NonCancellable + mainDispatcher) {
                        if (hold != null) hold.release() else considerEndingProcess()
                    }
                }
            }
            return
        }
        if (_state.value !is LockState.Unlocked) {
            inspectingLockedRestore = true
            inspectingLockedRestoreStartedAtElapsed = clock.elapsedMillis()
            requirePassphraseWhileLocked()
        }
        work.launch {
            try {
                when (val inspected = inspectBackup(openInput)) {
                    is BackupInspection.Ready -> withManager { m ->
                        val hasPending = m.hasPendingRestore()
                        withContext(mainDispatcher) {
                            inspectingLockedRestore = false
                            when (_state.value) {
                                is LockState.Unlocked -> {
                                    if (hasPending) {
                                        _settingsRestorePrompt.value?.file?.delete()
                                        _settingsRestorePrompt.value = SettingsRestorePrompt(inspected.file, inspected.header)
                                    } else {
                                        inspected.file.delete()
                                        _settingsBackupError.value = BackupRestoreError.IO_FAILED
                                    }
                                }
                                is LockState.Locked -> {
                                    deferredLockedRestore?.file?.delete()
                                    deferredLockedRestore = DeferredLockedRestore(inspected.file, inspected.header, clock.elapsedMillis())
                                    requirePassphraseWhileLocked()
                                }
                                else -> inspected.file.delete()
                            }
                        }
                    }
                    BackupInspection.Invalid -> {
                        cancelPreparedSettingsRestore()
                        withContext(mainDispatcher) {
                            inspectingLockedRestore = false
                            if (_state.value is LockState.Unlocked) {
                                _settingsBackupError.value = BackupRestoreError.INVALID_FILE
                            } else {
                                _backupErrorToast.value = BackupRestoreError.INVALID_FILE
                            }
                        }
                    }
                    BackupInspection.IoFailed -> {
                        cancelPreparedSettingsRestore()
                        withContext(mainDispatcher) {
                            inspectingLockedRestore = false
                            if (_state.value is LockState.Unlocked) {
                                _settingsBackupError.value = BackupRestoreError.IO_FAILED
                            } else {
                                _backupErrorToast.value = BackupRestoreError.IO_FAILED
                            }
                        }
                    }
                }
            } finally {
                withContext(NonCancellable + mainDispatcher) {
                    inspectingLockedRestore = false
                    if (hold != null) hold.release() else considerEndingProcess()
                }
            }
        }
    }

    /** Dismisses [settingsRestorePrompt] and cancels the prepared restore ticket. */
    fun cancelSettingsRestorePrompt() {
        val current = _settingsRestorePrompt.value ?: return
        if (current.busy) return
        current.file.delete()
        _settingsRestorePrompt.value = null
        launchWork { cancelPreparedSettingsRestore() }
    }

    /**
     * Submits [backupPassphrase] and optional [exportKey] for [settingsRestorePrompt] on
     * [AppLock]'s own work scope so `session.viewModelStore.clear()` during session swap never
     * cancels the restore mid-commit.
     */
    fun submitSettingsRestore(backupPassphrase: CharArray, exportKey: CharArray?) {
        val prompt = _settingsRestorePrompt.value
        if (prompt == null || prompt.busy) {
            backupPassphrase.wipe()
            exportKey?.wipe()
            return
        }
        _settingsRestorePrompt.value = prompt.copy(busy = true, error = null)
        launchWork {
            val outcome = try {
                commitRestoreFromSettings(prompt.file, prompt.header, backupPassphrase, exportKey)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                SettingsRestoreOutcome.Failed(BackupRestoreError.IO_FAILED)
            }
            withContext(NonCancellable + mainDispatcher) {
                when (outcome) {
                    SettingsRestoreOutcome.Restored -> {
                        _settingsRestorePrompt.value = null
                    }
                    is SettingsRestoreOutcome.Failed -> {
                        if (_state.value is LockState.Unlocked) {
                            _settingsRestorePrompt.update { cur -> cur?.copy(busy = false, error = outcome.error) }
                        } else {
                            prompt.file.delete()
                            _settingsRestorePrompt.value = null
                        }
                    }
                    SettingsRestoreOutcome.Expired -> {
                        prompt.file.delete()
                        _settingsRestorePrompt.value = null
                        if (_state.value is LockState.Unlocked) {
                            _settingsBackupError.value = BackupRestoreError.IO_FAILED
                        }
                    }
                    SettingsRestoreOutcome.Locked -> {
                        prompt.file.delete()
                        _settingsRestorePrompt.value = null
                    }
                }
            }
        }
    }

    /**
     * Reads and validates the 33-byte outer `PPB` v1 header from [openStream] and caches the
     * bounded ciphertext stream into `cacheDir` so the credentials dialog can retry on typos
     * without re-opening the system document picker.
     */
    suspend fun inspectBackup(openStream: () -> InputStream?): BackupInspection = withContext(ioDispatcher) {
        val minMem = withManager { m -> m.minBackupMemoryKiB }
        var tempFile: File? = null
        try {
            val stream = openStream() ?: return@withContext BackupInspection.IoFailed
            stream.use { input ->
                val header = BackupHeader.readAndValidate(input, minMem)
                val cacheFile = newBackupCacheFile("import")
                tempFile = cacheFile
                FileOutputStream(cacheFile).use { out ->
                    out.write(header.bytes())
                    val buf = ByteArray(64 * 1024)
                    var total = BackupHeader.SIZE.toLong()
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > MAX_BACKUP_FILE_BYTES) {
                            throw InvalidBackupBundleException("Backup file exceeds maximum supported size")
                        }
                        if (n > 0) out.write(buf, 0, n)
                    }
                    out.fd.sync()
                }
                BackupInspection.Ready(cacheFile, header)
            }
        } catch (e: CancellationException) {
            tempFile?.delete()
            throw e
        } catch (_: InvalidBackupBundleException) {
            tempFile?.delete()
            BackupInspection.Invalid
        } catch (_: IOException) {
            tempFile?.delete()
            BackupInspection.IoFailed
        } catch (_: RuntimeException) {
            tempFile?.delete()
            BackupInspection.IoFailed
        }
    }

    /**
     * Verifies [currentPassphrase] (`PASS-12`), flushes the unlocked session's stores, derives the
     * portable Argon2id + HKDF bundle key (with a fresh 10-word [ExportKey] when
     * [requireExportKey] is true), seals the `.proseplow` bundle to a private temp file in
     * `cacheDir`, and wipes [currentPassphrase] and raw key material before returning.
     */
    suspend fun exportBackupToCache(
        currentPassphrase: CharArray,
        requireExportKey: Boolean,
    ): ExportBackupOutcome {
        var generated: ExportKey.Generated? = null
        var tempFile: File? = null
        try {
            val activeSnapshot = withContext(mainDispatcher) { live } ?: return ExportBackupOutcome.Locked
            val checkOutcome = op { m ->
                if (live !== activeSnapshot) return@op null
                when (val res = whileOthersStandAside { m.checkPassphrase(currentPassphrase) }) {
                    is PassphraseResult.Success -> {
                        res.key.destroy()
                        passphraseRequired = false
                        ExportBackupOutcome.Ready(File(""), null)
                    }
                    is PassphraseResult.Wrong -> {
                        _unlockUi.update { it.copy(retryAtElapsed = retryAt(res.retryInMillis)) }
                        ExportBackupOutcome.WrongPassphrase(res.retryInMillis)
                    }
                    is PassphraseResult.Throttled -> {
                        _unlockUi.update { it.copy(retryAtElapsed = retryAt(res.retryInMillis)) }
                        ExportBackupOutcome.Throttled(res.retryInMillis)
                    }
                    is PassphraseResult.Rejected -> ExportBackupOutcome.Rejected(res.problem)
                    is PassphraseResult.Unrecoverable -> ExportBackupOutcome.Failed
                }
            } ?: return ExportBackupOutcome.Locked
            if (checkOutcome !is ExportBackupOutcome.Ready) return checkOutcome

            activeSnapshot.session.prepareForBackupExport()

            return op { m ->
                val active = live
                if (active !== activeSnapshot) return@op ExportBackupOutcome.Locked
                val header = m.newBackupHeader(requireExportKey)
                val metadata = m.currentPolicyMetadata(appVersionCode)
                if (requireExportKey) {
                    generated = ExportKey.generate()
                }
                val bundleKey = whileOthersStandAside { m.deriveBackupKey(header, currentPassphrase, generated?.rawBytes) }
                generated?.wipeRaw()
                val bundleCrypto = DataCrypto(bundleKey)
                val outFile = newBackupCacheFile("export")
                tempFile = outFile
                try {
                    FileOutputStream(outFile).use { out ->
                        backupArchive.export(out, header, metadata, active.crypto, bundleCrypto)
                        out.fd.sync()
                    }
                    val words = generated?.words
                    tempFile = null // Handed over to the caller.
                    ExportBackupOutcome.Ready(outFile, words)
                } finally {
                    bundleCrypto.destroy()
                }
            }
        } catch (e: CancellationException) {
            tempFile?.delete()
            throw e
        } catch (_: Exception) {
            tempFile?.delete()
            return ExportBackupOutcome.Failed
        } finally {
            generated?.wipeRaw()
            currentPassphrase.wipe()
        }
    }

    /**
     * Step 1 of restoring a backup from Security Settings: confirms [currentPassphrase] (`PASS-12`)
     * and pre-wraps a rotated [DataKey] under a fresh binding key generation so [currentPassphrase]
     * is wiped immediately before the system document picker opens.
     */
    suspend fun prepareRestoreFromSettings(currentPassphrase: CharArray): PassphraseCheck {
        try {
            return op { m ->
                if (live == null) return@op PassphraseCheck.Failed
                when (val result = whileOthersStandAside { m.prepareSettingsRestore(currentPassphrase) }) {
                    is PassphraseResult.Success -> {
                        passphraseRequired = false
                        PassphraseCheck.Ok(result.proof)
                    }
                    is PassphraseResult.Wrong -> {
                        _unlockUi.update { it.copy(retryAtElapsed = retryAt(result.retryInMillis)) }
                        PassphraseCheck.Wrong(result.retryInMillis)
                    }
                    is PassphraseResult.Throttled -> {
                        _unlockUi.update { it.copy(retryAtElapsed = retryAt(result.retryInMillis)) }
                        PassphraseCheck.Throttled(result.retryInMillis)
                    }
                    is PassphraseResult.Rejected -> PassphraseCheck.Rejected(result.problem)
                    is PassphraseResult.Unrecoverable -> PassphraseCheck.Failed
                }
            }
        } finally {
            currentPassphrase.wipe()
        }
    }

    /** Discards any uncommitted Settings restore key and binding key generation. */
    suspend fun cancelPreparedSettingsRestore() {
        try {
            op { m -> m.cancelPendingRestore() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    /**
     * Step 2 of restoring a backup from Security Settings: verifies and stages the entire
     * [bundleFile] under the pre-rotated [DataKey] without touching live state, then closes the
     * old session, replaces the stores atomically, deletes old Keystore keys, and opens the
     * restored unlocked session.
     */
    suspend fun commitRestoreFromSettings(
        bundleFile: File,
        header: BackupHeader,
        backupPassphrase: CharArray,
        exportKey: CharArray?,
    ): SettingsRestoreOutcome {
        var exportKeyRaw: ByteArray? = null
        try {
            PassphraseRules.check(backupPassphrase)?.let { problem ->
                return SettingsRestoreOutcome.Failed(problem.toBackupRestoreError())
            }
            if (header.requiresExportKey) {
                when (val parsed = ExportKey.parse(exportKey ?: CharArray(0))) {
                    is ExportKey.ParseResult.Valid -> exportKeyRaw = parsed.rawBytes
                    ExportKey.ParseResult.Empty -> return SettingsRestoreOutcome.Failed(BackupRestoreError.EXPORT_KEY_EMPTY)
                    is ExportKey.ParseResult.WrongWordCount -> return SettingsRestoreOutcome.Failed(BackupRestoreError.EXPORT_KEY_WORD_COUNT)
                    is ExportKey.ParseResult.UnknownWord -> return SettingsRestoreOutcome.Failed(BackupRestoreError.EXPORT_KEY_UNKNOWN_WORD)
                    ExportKey.ParseResult.ChecksumMismatch -> return SettingsRestoreOutcome.Failed(BackupRestoreError.EXPORT_KEY_CHECKSUM)
                }
            }

            return withContext(ioDispatcher) {
                withManager { m ->
                    try {
                        val stillUnlocked = withContext(mainDispatcher) { _state.value is LockState.Unlocked && live != null }
                        if (!stillUnlocked) {
                            m.cancelPendingRestore()
                            bundleFile.delete()
                            return@withManager SettingsRestoreOutcome.Locked
                        }
                        if (!m.hasPendingRestore()) {
                            bundleFile.delete()
                            return@withManager SettingsRestoreOutcome.Expired
                        }

                        val bundleKey = try {
                            whileOthersStandAside { m.deriveBackupKey(header, backupPassphrase, exportKeyRaw) }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            return@withManager SettingsRestoreOutcome.Failed(BackupRestoreError.IO_FAILED)
                        }
                        exportKeyRaw?.fill(0)
                        val bundleCrypto = DataCrypto(bundleKey)
                        val stageCrypto = try {
                            m.pendingRestoreStagingCrypto()
                        } catch (e: CancellationException) {
                            bundleCrypto.destroy()
                            throw e
                        } catch (_: Exception) {
                            bundleCrypto.destroy()
                            return@withManager SettingsRestoreOutcome.Failed(BackupRestoreError.IO_FAILED)
                        }
                        val metadata = try {
                            FileInputStream(bundleFile).use { stream ->
                                backupArchive.stageRestore(stream, header, bundleCrypto, stageCrypto, clock.wallMillis())
                            }
                        } catch (_: UndecryptableException) {
                            return@withManager SettingsRestoreOutcome.Failed(BackupRestoreError.WRONG_CREDENTIALS)
                        } catch (_: InvalidBackupBundleException) {
                            return@withManager SettingsRestoreOutcome.Failed(BackupRestoreError.WRONG_CREDENTIALS)
                        } catch (_: IOException) {
                            return@withManager SettingsRestoreOutcome.Failed(BackupRestoreError.IO_FAILED)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            return@withManager SettingsRestoreOutcome.Failed(BackupRestoreError.IO_FAILED)
                        } finally {
                            bundleCrypto.destroy()
                            stageCrypto.destroy()
                        }

                        // Bundle authenticated completely in staging. From this point on, run under
                        // NonCancellable so viewModelStore.clear() during leaveUnlocked can never
                        // abort the atomic commit mid-flight.
                        withContext(NonCancellable) {
                            val readyToSwap = withContext(mainDispatcher) {
                                if (_state.value !is LockState.Unlocked || live == null) {
                                    false
                                } else {
                                    if (awaitingKeepAlive.isNotEmpty()) answerKeepAliveQuestion(SessionClose.IMMEDIATE)
                                    leaveUnlocked(SessionEnd.RESET)
                                    lease?.let { if (release(it)) retire(it.live, SessionClose.IMMEDIATE) }
                                    _unlockUi.value = UnlockUi()
                                    _state.value = LockState.Starting
                                    true
                                }
                            }
                            bundleFile.delete()
                            if (!readyToSwap) {
                                backupArchive.cleanTemporaryFiles()
                                m.cancelPendingRestore()
                                return@withContext SettingsRestoreOutcome.Locked
                            }

                            var rotatedKey: DataKey? = null
                            var newCrypto: DataCrypto? = null
                            var resetBegun = false
                            try {
                                closeRetired()
                                awaitSessionsStopped()
                                resetBegun = true
                                onBeforeReset()

                                val committedKey = m.commitSettingsRestore(metadata) {
                                    backupArchive.installStagedRestore()
                                }
                                rotatedKey = committedKey
                                maintenanceScheduling.apply(
                                    m.config?.backgroundMaintenance != false,
                                    m.messageLifetimeHours,
                                    m.pinnedLifetimeHours,
                                )
                                val openedCrypto = DataCrypto(committedKey)
                                newCrypto = openedCrypto
                                val newSession = openSession(
                                    openedCrypto,
                                    ReadableCopies(m.messageLifetimeHours, m.keepModelMemory, m.pinnedLifetimeHours, m.inboxPublicKey),
                                )
                                copySettings(m, newSession)
                                publishStatus(m)
                                val opened = Live(newSession, openedCrypto, committedKey)
                                rotatedKey = null
                                newCrypto = null
                                withContext(mainDispatcher) {
                                    _backupRestored.value = true
                                    show(opened, offer = null)
                                }
                                closeRetired()
                                SettingsRestoreOutcome.Restored
                            } catch (e: Exception) {
                                newCrypto?.destroy()
                                rotatedKey?.destroy()
                                backupArchive.cleanTemporaryFiles()
                                withContext(mainDispatcher) {
                                    _state.value = LockState.Failed(describe(e))
                                }
                                SettingsRestoreOutcome.Failed(BackupRestoreError.IO_FAILED)
                            } finally {
                                if (resetBegun) {
                                    onAfterReset()
                                }
                            }
                        }
                    } finally {
                        publishStatus(m)
                    }
                }
            }
        } finally {
            exportKeyRaw?.fill(0)
            backupPassphrase.wipe()
            exportKey?.wipe()
        }
    }

    private fun newBackupCacheFile(tag: String): File {
        if (!files.cacheDir.isDirectory && !files.cacheDir.mkdirs() && !files.cacheDir.isDirectory) {
            throw IOException("Could not create cache directory")
        }
        val hex = ByteArray(8).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
        return File(files.cacheDir, "backup-$tag-$hex.proseplow.tmp")
    }

    private fun PassphraseProblem.toBackupRestoreError(): BackupRestoreError = when (this) {
        PassphraseProblem.EMPTY -> BackupRestoreError.PASSPHRASE_EMPTY
        PassphraseProblem.TOO_SHORT -> BackupRestoreError.PASSPHRASE_TOO_SHORT
        PassphraseProblem.TOO_LONG -> BackupRestoreError.PASSPHRASE_TOO_LONG
        PassphraseProblem.DIGITS_ONLY -> BackupRestoreError.PASSPHRASE_DIGITS_ONLY
        PassphraseProblem.MISMATCH -> BackupRestoreError.WRONG_CREDENTIALS
    }

    private suspend fun <T> op(block: (LockManager) -> T): T = withContext(ioDispatcher) {
        withManager { m ->
            try {
                block(m)
            } finally {
                publishStatus(m)
            }
        }
    }

    // --- Reset and retry ----------------------------------------------------------------------

    /**
     * "Reset app data" (main thread), from the lock screen (the forgotten-passphrase path), the
     * error screens, or Settings while unlocked: deletes every Keystore key of the app, every
     * file it has stored and the lock configuration, then starts again, which leads to the
     * terms and then the first-run set-up: an agreement is never carried over a reset.
     *
     * An unlocked session ends here first, and the deletion only begins once it is closed, its
     * key destroyed, and every session before it has really stopped writing, so no late write
     * can put a file back. Unlike a lock, this waits for a write that hangs for as long as it
     * hangs. What could not be deleted is published in [resetFailure]; the start that follows
     * then finds what is left and says so.
     */
    fun reset() {
        if (_state.value == LockState.Starting) return
        // After a reset the app is as it was when first installed: nothing may be captured.
        screenshots.end()
        // A close that waits to hear about the keep-alive keeps nothing either: the files are about to go.
        if (awaitingKeepAlive.isNotEmpty()) answerKeepAliveQuestion(SessionClose.IMMEDIATE)
        leaveUnlocked(SessionEnd.RESET)
        // A session that was being finished behind the lock ends with the rest: its files are about to go.
        lease?.let { if (release(it)) retire(it.live, SessionClose.IMMEDIATE) }
        pendingPurpose = null
        passphraseRequired = false
        activeUnlockAttempt++
        pendingExportSaveFile?.delete()
        pendingExportSaveFile = null
        pendingExportSaveHold?.release(checkEnd = false)
        pendingExportSaveHold = null
        _pendingExportSaveRequest.value = null
        setupRestorePickerHold?.release(checkEnd = false)
        setupRestorePickerHold = null
        _pendingSetupRestoreOpenRequest.value = 0
        settingsRestorePickerHold?.release(checkEnd = false)
        settingsRestorePickerHold = null
        _pendingSettingsRestoreOpenRequest.value = 0
        deferredLockedRestore?.file?.delete()
        deferredLockedRestore = null
        inspectingLockedRestore = false
        usbShareBackupPickerHold?.release(checkEnd = false)
        usbShareBackupPickerHold = null
        _pendingUsbShareBackupOpenRequest.value = 0
        deferredUsbShareBackup?.file?.delete()
        deferredUsbShareBackup = null
        _openUsbShareRequested.value = false
        // The terms are asked for again after every reset.
        pendingTerms = null
        _unlockUi.value = UnlockUi()
        _setupUi.value = SetupUi()
        _termsUi.value = TermsUi()
        _state.value = LockState.Starting
        launchWork {
            val report = try {
                withManager { m ->
                    closeRetired()
                    awaitSessionsStopped()
                    try {
                        onBeforeReset()
                        m.reset { DataReset.deleteAllData(files) }
                    } finally {
                        onAfterReset()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                ResetReport(keysDeleted = false, dataDeleted = false, configDeleted = false)
            }
            withContext(mainDispatcher) {
                _resets.update { it + 1 }
                if (!report.complete) _resetFailure.value = report
                start()
            }
        }
    }

    fun resetFailureShown() {
        _resetFailure.value = null
    }

    /** Tries again after [LockState.Failed] or [LockState.Unrecoverable]. */
    fun retry() {
        if (_state.value is LockState.Failed || _state.value is LockState.Unrecoverable) start()
    }

    private fun onUnexpected(e: Throwable) {
        val detail = describe(e)
        _unlockUi.update { it.copy(busy = false, error = detail) }
        _setupUi.update { it.copy(busy = false, error = detail) }
        _termsUi.update { it.copy(busy = false, error = detail) }
        // The app is never left on its spinner: a start that died this way can be tried again.
        _state.compareAndSet(LockState.Starting, LockState.Failed(detail))
    }

    /** A technical detail for the error screens: the exception's name and, if it has one, its own message. */
    private fun describe(e: Throwable): String = e.message?.let { "${e.javaClass.simpleName}: $it" } ?: e.javaClass.simpleName

    private fun retryAt(retryInMillis: Long) = if (retryInMillis > 0) clock.elapsedMillis() + retryInMillis else 0L

    companion object {
        /** The longest a session is left alive behind the lock to finish its work. */
        const val LEASE_MINUTES = 10
        const val LEASE_MILLIS = LEASE_MINUTES * 60_000L

        /**
         * The longest the close of a lock by itself waits to hear whether the keep-alive it asked
         * for runs ([keepAliveForClose]); without an answer by then it closes as
         * [SessionClose.IMMEDIATE].
         */
        const val KEEP_ALIVE_ANSWER_MILLIS = 5_000L
        const val MAX_BACKUP_FILE_BYTES: Long = 256L * 1024L * 1024L

        // androidx.biometric.BiometricPrompt error codes (kept here so this file needs no Android UI library).
        const val ERROR_HW_UNAVAILABLE = 1
        const val ERROR_SECURITY_UPDATE_REQUIRED = 15
        const val ERROR_HW_NOT_PRESENT = 12
        const val ERROR_LOCKOUT = 7
        const val ERROR_LOCKOUT_PERMANENT = 9
        const val ERROR_NO_BIOMETRICS = 11
        const val ERROR_NEGATIVE_BUTTON = 13
        const val ERROR_USER_CANCELED = 10
    }
}
