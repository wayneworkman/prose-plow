package us.theworkmans.proseplow.usb

import androidx.lifecycle.ViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import us.theworkmans.proseplow.core.usb.AdbApkInstaller
import us.theworkmans.proseplow.core.usb.AdbBulkChannel
import us.theworkmans.proseplow.core.usb.AdbCancelledException
import us.theworkmans.proseplow.core.usb.AdbConnection
import us.theworkmans.proseplow.core.usb.AdbDisconnectedException
import us.theworkmans.proseplow.core.usb.AdbInstallFailureReason
import us.theworkmans.proseplow.core.usb.AdbInstallResult
import us.theworkmans.proseplow.core.usb.AdbReadTimeoutException
import us.theworkmans.proseplow.core.usb.AdbRsaKey
import us.theworkmans.proseplow.core.usb.AdbSyncPush
import us.theworkmans.proseplow.core.usb.AdbUnauthorizedException
import us.theworkmans.proseplow.core.usb.InvalidPpbBackupException
import us.theworkmans.proseplow.core.usb.PpbBackupValidator
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Validated `.proseplow` backup bundle staged in `cacheDir` for optional transfer alongside the APK. */
data class AttachedUsbBackup(
    val displayName: String,
    val sanitizedFileName: String,
    val sizeBytes: Long,
)

/** Why attaching an optional `.proseplow` backup file failed validation. */
enum class UsbBackupAttachError {
    INVALID_BACKUP_FILE,
    IO_FAILED,
}

/** Structured failure reasons displayed on the USB share screen. */
enum class UsbTransferError {
    USB_PERMISSION_DENIED,
    ADB_UNAUTHORIZED,
    SIGNATURE_CONFLICT,
    INSUFFICIENT_STORAGE,
    INCOMPATIBLE_DEVICE,
    REJECTED_ON_PEER,
    DISCONNECTED,
    BACKUP_PUSH_FAILED,
    GENERIC,
}

/** Step-by-step live-region states of the phone-to-phone USB ADB installer. */
sealed interface UsbTransferStage {
    data object Idle : UsbTransferStage

    data object RequestingUsbPermission : UsbTransferStage

    data object WaitingForPeerDebuggingAuth : UsbTransferStage

    data class InstallingApk(
        val bytesSent: Long,
        val totalBytes: Long,
        val committing: Boolean = false,
    ) : UsbTransferStage

    data class PushingBackup(
        val fileName: String,
        val bytesSent: Long,
        val totalBytes: Long,
    ) : UsbTransferStage

    data class Completed(val pushedBackupFileName: String?) : UsbTransferStage

    data class Failed(val error: UsbTransferError) : UsbTransferStage
}

/** Immutable UI state of [UsbShareScreen]. */
data class UsbShareUiState(
    val apkTotalBytes: Long = 0L,
    val devices: List<ConnectedAdbDevice> = emptyList(),
    val selectedDeviceId: String? = null,
    val attachedBackup: AttachedUsbBackup? = null,
    val backupError: UsbBackupAttachError? = null,
    val stage: UsbTransferStage = UsbTransferStage.Idle,
) {
    val selectedDevice: ConnectedAdbDevice?
        get() = devices.firstOrNull { it.id == selectedDeviceId } ?: devices.firstOrNull()

    val isTransferRunning: Boolean
        get() = when (stage) {
            UsbTransferStage.RequestingUsbPermission,
            UsbTransferStage.WaitingForPeerDebuggingAuth,
            is UsbTransferStage.InstallingApk,
            is UsbTransferStage.PushingBackup,
            -> true
            UsbTransferStage.Idle,
            is UsbTransferStage.Completed,
            is UsbTransferStage.Failed,
            -> false
        }
}

/**
 * Session-scoped coordinator for phone-to-phone USB Host ADB APK installation and optional
 * `"PPB"`-validated `.proseplow` backup copying.
 *
 * Lives inside `AppSession` so an in-progress multi-gigabyte APK stream survives screen rotations
 * and keeps the screen awake (`isTransferActive`), while locking (`AppSession.finishOnly` or
 * `AppSession.close`) calls [closeImmediately] to abort any active USB transfer, release the USB
 * interface, wipe the ephemeral in-memory RSA-2048 keypair, and delete any cached `.proseplow`
 * attachment at once.
 */
class UsbShareController(
    private val platform: UsbHostPlatform,
    private val cacheDir: File,
    private val minBackupMemoryKiB: Int = PpbBackupValidator.DEFAULT_MIN_MEMORY_KIB,
    private val wallClockMillis: () -> Long = System::currentTimeMillis,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val generateRsaKey: () -> AdbRsaKey = AdbRsaKey::generate,
    private val authTimeoutMillis: Long = DEFAULT_AUTH_TIMEOUT_MILLIS,
    private val packetTimeoutMillis: Long = DEFAULT_PACKET_TIMEOUT_MILLIS,
    private val commitTimeoutMillis: Long = AdbApkInstaller.DEFAULT_COMMIT_TIMEOUT_MILLIS,
) {

    private val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
    private val sessionClosed = AtomicBoolean(false)

    @Volatile
    private var pausedForLease: Boolean = false

    private val transferCancelled = AtomicBoolean(false)

    private val activeChannel = AtomicReference<AdbBulkChannel?>(null)
    private val activeRsaKey = AtomicReference<AdbRsaKey?>(null)
    private val stagedBackupFile = AtomicReference<File?>(null)

    private var transferJob: Job? = null
    private var attachJob: Job? = null

    private val _state = MutableStateFlow(UsbShareUiState())
    val state: StateFlow<UsbShareUiState> = _state.asStateFlow()

    private val _isTransferActive = MutableStateFlow(false)

    /** True while a USB permission prompt, ADB handshake, APK stream or backup copy is running. */
    val isTransferActive: StateFlow<Boolean> = _isTransferActive.asStateFlow()

    private fun isUnavailable(): Boolean = sessionClosed.get() || pausedForLease

    /** Scans attached USB devices for ADB interfaces and refreshes the local APK byte total. */
    fun refreshDevices() {
        if (isUnavailable()) return
        val found = platform.listAdbDevices()
        val apkBytes = platform.localApkSlices().sumOf { it.sizeBytes }
        _state.update { current ->
            val keptSelection = current.selectedDeviceId?.takeIf { id -> found.any { it.id == id } }
                ?: found.firstOrNull()?.id
            current.copy(
                apkTotalBytes = apkBytes,
                devices = found,
                selectedDeviceId = keptSelection,
            )
        }
    }

    /** Selects [deviceId] when multiple ADB USB devices are connected. */
    fun selectDevice(deviceId: String) {
        if (isUnavailable() || _state.value.isTransferRunning) return
        _state.update { current ->
            if (current.devices.any { it.id == deviceId }) current.copy(selectedDeviceId = deviceId) else current
        }
    }

    /**
     * Validates the outer 33-byte `"PPB"` v1 header of [openStream] and copies its bounded
     * encrypted bytes into a private temporary file in [cacheDir] so time-of-check matches
     * time-of-use and configuration changes preserve the attachment while unlocked.
     */
    fun attachBackupDocument(displayName: String?, openStream: () -> InputStream?) {
        if (isUnavailable() || _state.value.isTransferRunning) return
        attachJob?.cancel()
        _state.update { it.copy(backupError = null) }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val tempHolder = AtomicReference<File?>(null)
            var handedOff = false
            try {
                val outcome = withContext(ioDispatcher) {
                    try {
                        val stream = openStream() ?: return@withContext AttachResult.IoFailed
                        stream.use { input ->
                            val header = PpbBackupValidator.readAndValidateHeader(input, minBackupMemoryKiB)
                            val out = newStagedBackupFile()
                            tempHolder.set(out)
                            var total = header.size.toLong()
                            FileOutputStream(out).use { sink ->
                                sink.write(header)
                                val buffer = ByteArray(COPY_BUFFER_BYTES)
                                while (true) {
                                    if (isUnavailable()) throw AdbCancelledException()
                                    val n = input.read(buffer)
                                    if (n < 0) break
                                    if (n == 0) continue
                                    total += n
                                    if (total > PpbBackupValidator.MAX_BACKUP_FILE_BYTES) {
                                        throw InvalidPpbBackupException("Backup file exceeds maximum size")
                                    }
                                    sink.write(buffer, 0, n)
                                }
                                sink.fd.sync()
                            }
                            if (total <= PpbBackupValidator.HEADER_BYTES) {
                                throw InvalidPpbBackupException("Truncated backup payload")
                            }
                            val sanitized = PpbBackupValidator.sanitizeFileName(displayName)
                            val shown = displayName?.trim()?.takeIf { it.isNotEmpty() } ?: sanitized
                            AttachResult.Ready(
                                file = out,
                                meta = AttachedUsbBackup(
                                    displayName = shown,
                                    sanitizedFileName = sanitized,
                                    sizeBytes = total,
                                ),
                            )
                        }
                    } catch (e: CancellationException) {
                        tempHolder.getAndSet(null)?.delete()
                        throw e
                    } catch (_: AdbCancelledException) {
                        tempHolder.getAndSet(null)?.delete()
                        AttachResult.Cancelled
                    } catch (_: InvalidPpbBackupException) {
                        tempHolder.getAndSet(null)?.delete()
                        AttachResult.Invalid
                    } catch (_: IOException) {
                        tempHolder.getAndSet(null)?.delete()
                        AttachResult.IoFailed
                    } catch (_: RuntimeException) {
                        tempHolder.getAndSet(null)?.delete()
                        AttachResult.IoFailed
                    }
                }

                ensureActive()
                if (isUnavailable()) {
                    return@launch
                }
                when (outcome) {
                    is AttachResult.Ready -> {
                        stagedBackupFile.getAndSet(outcome.file)?.delete()
                        handedOff = true
                        if (isUnavailable()) {
                            stagedBackupFile.getAndSet(null)?.delete()
                            return@launch
                        }
                        _state.update {
                            it.copy(
                                attachedBackup = outcome.meta,
                                backupError = null,
                            )
                        }
                    }
                    AttachResult.Invalid -> {
                        _state.update { it.copy(backupError = UsbBackupAttachError.INVALID_BACKUP_FILE) }
                    }
                    AttachResult.IoFailed -> {
                        _state.update { it.copy(backupError = UsbBackupAttachError.IO_FAILED) }
                    }
                    AttachResult.Cancelled -> Unit
                }
            } finally {
                if (!handedOff) {
                    tempHolder.getAndSet(null)?.delete()
                }
            }
        }
        attachJob = job
        job.start()
    }

    /**
     * Adopts an already-validated `.proseplow` ciphertext file staged by `AppLock` from the
     * activity-level `OpenDocument` picker (including across `"Lock after: Immediately"` unlocks).
     */
    fun adoptValidatedBackupFile(displayName: String?, stagedFile: File) {
        if (isUnavailable() || _state.value.isTransferRunning || !stagedFile.isFile) {
            stagedFile.delete()
            return
        }
        val size = stagedFile.length()
        if (size <= PpbBackupValidator.HEADER_BYTES || size > PpbBackupValidator.MAX_BACKUP_FILE_BYTES) {
            stagedFile.delete()
            _state.update { it.copy(backupError = UsbBackupAttachError.INVALID_BACKUP_FILE) }
            return
        }
        attachJob?.cancel()
        attachJob = null
        stagedBackupFile.getAndSet(stagedFile)?.delete()
        if (isUnavailable()) {
            stagedBackupFile.getAndSet(null)?.delete()
            return
        }
        val sanitized = PpbBackupValidator.sanitizeFileName(displayName)
        val shown = displayName?.trim()?.takeIf { it.isNotEmpty() } ?: sanitized
        _state.update {
            it.copy(
                attachedBackup = AttachedUsbBackup(
                    displayName = shown,
                    sanitizedFileName = sanitized,
                    sizeBytes = size,
                ),
                backupError = null,
            )
        }
    }

    /** Records an error reported by the activity-level `OpenDocument` picker while unlocked. */
    fun onExternalBackupPickFailed(invalidFile: Boolean) {
        if (isUnavailable() || _state.value.isTransferRunning) return
        _state.update {
            it.copy(
                backupError = if (invalidFile) {
                    UsbBackupAttachError.INVALID_BACKUP_FILE
                } else {
                    UsbBackupAttachError.IO_FAILED
                },
            )
        }
    }

    /** Removes any attached `.proseplow` backup file and switches back to `"App only"`. */
    fun removeAttachedBackup() {
        if (isUnavailable() || _state.value.isTransferRunning) return
        attachJob?.cancel()
        attachJob = null
        stagedBackupFile.getAndSet(null)?.delete()
        _state.update { it.copy(attachedBackup = null, backupError = null) }
    }

    /** Starts the USB permission, ephemeral RSA ADB auth, APK stream and optional backup push flow. */
    fun startTransfer() {
        if (isUnavailable() || _state.value.isTransferRunning) return
        refreshDevices()
        val current = _state.value
        val device = current.selectedDevice ?: return
        val slices = platform.localApkSlices()
        if (slices.isEmpty()) {
            _state.update { it.copy(stage = UsbTransferStage.Failed(UsbTransferError.GENERIC)) }
            return
        }
        val totalApkBytes = slices.sumOf { it.sizeBytes }
        val backupMeta = current.attachedBackup
        val backupFile = if (backupMeta != null) stagedBackupFile.get() else null
        if (backupMeta != null && (backupFile == null || !backupFile.isFile)) {
            _state.update {
                it.copy(
                    attachedBackup = null,
                    backupError = UsbBackupAttachError.IO_FAILED,
                )
            }
            return
        }

        transferCancelled.set(false)
        val alreadyPermitted = platform.hasPermission(device.id)
        _isTransferActive.value = true
        _state.update {
            it.copy(
                apkTotalBytes = totalApkBytes,
                backupError = null,
                stage = if (alreadyPermitted) {
                    UsbTransferStage.WaitingForPeerDebuggingAuth
                } else {
                    UsbTransferStage.RequestingUsbPermission
                },
            )
        }

        transferJob = scope.launch {
            val checkCancel: () -> Unit = {
                if (isUnavailable() || transferCancelled.get()) {
                    throw AdbCancelledException()
                }
            }
            var rsaKey: AdbRsaKey? = null
            var channel: AdbBulkChannel? = null
            try {
                if (!alreadyPermitted) {
                    val granted = platform.requestPermission(device.id)
                    checkCancel()
                    if (!granted) {
                        finishWithStage(UsbTransferStage.Failed(UsbTransferError.USB_PERMISSION_DENIED))
                        return@launch
                    }
                }

                updateStageIfRunning(UsbTransferStage.WaitingForPeerDebuggingAuth)

                val finalStage = withContext(ioDispatcher) {
                    checkCancel()
                    val generatedKey = generateRsaKey()
                    rsaKey = generatedKey
                    activeRsaKey.set(generatedKey)
                    if (isUnavailable() || transferCancelled.get()) {
                        generatedKey.close()
                        throw AdbCancelledException()
                    }

                    val openedChannel = platform.openBulkChannel(device.id)
                    channel = openedChannel
                    activeChannel.set(openedChannel)
                    if (isUnavailable() || transferCancelled.get()) {
                        openedChannel.close()
                        throw AdbCancelledException()
                    }

                    AdbConnection(
                        channel = openedChannel,
                        packetTimeoutMillis = packetTimeoutMillis,
                        authTimeoutMillis = authTimeoutMillis,
                    ).use { connection ->
                        connection.connect(
                            rsaKey = generatedKey,
                            onAwaitingAuthorization = {
                                scope.launch {
                                    updateStageIfRunning(UsbTransferStage.WaitingForPeerDebuggingAuth)
                                }
                            },
                            checkCancelled = checkCancel,
                        )

                        checkCancel()
                        withContext(mainDispatcher) {
                            updateStageIfRunning(
                                UsbTransferStage.InstallingApk(
                                    bytesSent = 0L,
                                    totalBytes = totalApkBytes,
                                    committing = false,
                                ),
                            )
                        }

                        val installResult = AdbApkInstaller.install(
                            connection = connection,
                            slices = slices,
                            commitTimeoutMillis = commitTimeoutMillis,
                            onProgress = { sent, total ->
                                _state.update { s ->
                                    if (s.isTransferRunning) {
                                        s.copy(stage = UsbTransferStage.InstallingApk(sent, total, committing = false))
                                    } else {
                                        s
                                    }
                                }
                            },
                            onCommitting = {
                                _state.update { s ->
                                    if (s.isTransferRunning) {
                                        s.copy(
                                            stage = UsbTransferStage.InstallingApk(
                                                bytesSent = totalApkBytes,
                                                totalBytes = totalApkBytes,
                                                committing = true,
                                            ),
                                        )
                                    } else {
                                        s
                                    }
                                }
                            },
                            checkCancelled = checkCancel,
                        )

                        when (installResult) {
                            AdbInstallResult.Cancelled -> return@withContext null
                            is AdbInstallResult.Failure -> {
                                return@withContext UsbTransferStage.Failed(installResult.reason.toUiError())
                            }
                            AdbInstallResult.Success -> Unit
                        }

                        var pushedFileName: String? = null
                        if (backupMeta != null && backupFile != null) {
                            checkCancel()
                            _state.update { s ->
                                if (s.isTransferRunning) {
                                    s.copy(
                                        stage = UsbTransferStage.PushingBackup(
                                            fileName = backupMeta.sanitizedFileName,
                                            bytesSent = 0L,
                                            totalBytes = backupMeta.sizeBytes,
                                        ),
                                    )
                                } else {
                                    s
                                }
                            }
                            pushedFileName = try {
                                AdbSyncPush.pushEncryptedBackup(
                                    connection = connection,
                                    fileName = backupMeta.sanitizedFileName,
                                    totalBytes = backupMeta.sizeBytes,
                                    mtimeSeconds = (wallClockMillis() / 1_000L)
                                        .coerceIn(0L, Int.MAX_VALUE.toLong())
                                        .toInt(),
                                    openStream = { FileInputStream(backupFile) },
                                    minMemoryKiB = minBackupMemoryKiB,
                                    onProgress = { sent, total ->
                                        _state.update { s ->
                                            if (s.isTransferRunning) {
                                                s.copy(
                                                    stage = UsbTransferStage.PushingBackup(
                                                        fileName = backupMeta.sanitizedFileName,
                                                        bytesSent = sent,
                                                        totalBytes = total,
                                                    ),
                                                )
                                            } else {
                                                s
                                            }
                                        }
                                    },
                                    checkCancelled = checkCancel,
                                )
                            } catch (e: AdbCancelledException) {
                                throw e
                            } catch (_: IOException) {
                                return@withContext UsbTransferStage.Failed(UsbTransferError.BACKUP_PUSH_FAILED)
                            }
                        }

                        UsbTransferStage.Completed(pushedFileName)
                    }
                }

                if (finalStage != null && !transferCancelled.get() && !isUnavailable()) {
                    finishWithStage(finalStage)
                } else {
                    finishCancelled()
                }
            } catch (_: AdbCancelledException) {
                finishCancelled()
            } catch (e: CancellationException) {
                finishCancelled()
                throw e
            } catch (_: AdbUnauthorizedException) {
                finishWithStage(UsbTransferStage.Failed(UsbTransferError.ADB_UNAUTHORIZED))
            } catch (_: AdbReadTimeoutException) {
                finishWithStage(UsbTransferStage.Failed(UsbTransferError.ADB_UNAUTHORIZED))
            } catch (_: AdbDisconnectedException) {
                finishWithStage(UsbTransferStage.Failed(UsbTransferError.DISCONNECTED))
            } catch (_: IOException) {
                finishWithStage(UsbTransferStage.Failed(UsbTransferError.GENERIC))
            } catch (_: RuntimeException) {
                finishWithStage(UsbTransferStage.Failed(UsbTransferError.GENERIC))
            } finally {
                activeChannel.getAndSet(null)?.close()
                channel?.close()
                activeRsaKey.getAndSet(null)?.close()
                rsaKey?.close()
                _isTransferActive.value = false
            }
        }
    }

    /** Cancels an active USB transfer, closes the USB connection and wipes the ephemeral RSA key. */
    fun cancelTransfer() {
        transferCancelled.set(true)
        activeChannel.getAndSet(null)?.close()
        activeRsaKey.getAndSet(null)?.close()
        transferJob?.cancel()
        transferJob = null
        _isTransferActive.value = false
        if (!isUnavailable()) {
            _state.update { it.copy(stage = UsbTransferStage.Idle) }
            refreshDevices()
        }
    }

    /** Dismisses a completion or failure notice card and returns to [UsbTransferStage.Idle]. */
    fun dismissResult() {
        if (isUnavailable() || _state.value.isTransferRunning) return
        _state.update { it.copy(stage = UsbTransferStage.Idle) }
        refreshDevices()
    }

    /**
     * Pauses this controller while `AppSession` finishes an answer behind the lock (`LEASE-01`):
     * aborts any active USB transfer, closes the USB interface, wipes the ephemeral RSA-2048
     * keypair and deletes any staged `.proseplow` attachment without cancelling [scope], so
     * [resumeFromLease] restores full usability if the user unlocks before the lease expires.
     */
    fun pauseForLease() {
        if (sessionClosed.get()) return
        pausedForLease = true
        transferCancelled.set(true)
        _isTransferActive.value = false
        activeChannel.getAndSet(null)?.close()
        activeRsaKey.getAndSet(null)?.close()
        stagedBackupFile.getAndSet(null)?.delete()
        attachJob?.cancel()
        attachJob = null
        transferJob?.cancel()
        transferJob = null
        _state.value = UsbShareUiState()
    }

    /** Re-enables this controller when a leased `AppSession` is re-attached on unlock (`LEASE-01`). */
    fun resumeFromLease() {
        if (sessionClosed.get()) return
        pausedForLease = false
        transferCancelled.set(false)
    }

    /**
     * Permanently closes this controller when `AppSession` closes (`LOCK-17`), aborting any
     * running USB transfer, releasing the USB interface, wiping the ephemeral RSA-2048 keypair,
     * deleting any cached `.proseplow` attachment and cancelling [scope].
     */
    fun closeImmediately() {
        sessionClosed.set(true)
        pausedForLease = false
        transferCancelled.set(true)
        _isTransferActive.value = false
        activeChannel.getAndSet(null)?.close()
        activeRsaKey.getAndSet(null)?.close()
        stagedBackupFile.getAndSet(null)?.delete()
        attachJob?.cancel()
        attachJob = null
        transferJob?.cancel()
        transferJob = null
        scope.cancel()
        _state.value = UsbShareUiState()
    }

    private fun updateStageIfRunning(next: UsbTransferStage) {
        if (isUnavailable() || transferCancelled.get()) return
        _state.update { current ->
            if (current.isTransferRunning) current.copy(stage = next) else current
        }
    }

    private fun finishWithStage(stage: UsbTransferStage) {
        _isTransferActive.value = false
        if (!isUnavailable()) {
            _state.update { it.copy(stage = stage) }
        }
    }

    private fun finishCancelled() {
        _isTransferActive.value = false
        if (!isUnavailable()) {
            _state.update { it.copy(stage = UsbTransferStage.Idle) }
        }
    }

    private fun newStagedBackupFile(): File {
        if (!cacheDir.isDirectory && !cacheDir.mkdirs() && !cacheDir.isDirectory) {
            throw IOException("Could not create USB share cache directory")
        }
        val hex = ByteArray(8).also(SecureRandom()::nextBytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        return File(cacheDir, "$CACHE_PREFIX$hex.proseplow.tmp")
    }

    private fun AdbInstallFailureReason.toUiError(): UsbTransferError = when (this) {
        AdbInstallFailureReason.SIGNATURE_CONFLICT -> UsbTransferError.SIGNATURE_CONFLICT
        AdbInstallFailureReason.INSUFFICIENT_STORAGE -> UsbTransferError.INSUFFICIENT_STORAGE
        AdbInstallFailureReason.INCOMPATIBLE_DEVICE -> UsbTransferError.INCOMPATIBLE_DEVICE
        AdbInstallFailureReason.REJECTED_ON_PEER -> UsbTransferError.REJECTED_ON_PEER
        AdbInstallFailureReason.UNAUTHORIZED -> UsbTransferError.ADB_UNAUTHORIZED
        AdbInstallFailureReason.DISCONNECTED -> UsbTransferError.DISCONNECTED
        AdbInstallFailureReason.PROTOCOL_OR_IO -> UsbTransferError.GENERIC
    }

    private sealed interface AttachResult {
        class Ready(val file: File, val meta: AttachedUsbBackup) : AttachResult
        data object Invalid : AttachResult
        data object IoFailed : AttachResult
        data object Cancelled : AttachResult
    }

    companion object {
        const val CACHE_PREFIX: String = "backup-usb-share-"
        private const val COPY_BUFFER_BYTES: Int = 64 * 1024
        const val DEFAULT_AUTH_TIMEOUT_MILLIS: Long = 120_000L
        const val DEFAULT_PACKET_TIMEOUT_MILLIS: Long = 15_000L
    }
}

/**
 * ViewModel for [UsbShareScreen], delegating to the session-scoped [UsbShareController] so active
 * USB transfers survive screen navigation and configuration changes while ending immediately on
 * lock.
 */
class UsbShareViewModel(
    private val controller: UsbShareController,
) : ViewModel() {

    val state: StateFlow<UsbShareUiState> = controller.state

    init {
        controller.refreshDevices()
    }

    fun refreshDevices() = controller.refreshDevices()

    fun selectDevice(deviceId: String) = controller.selectDevice(deviceId)

    fun attachBackupDocument(displayName: String?, openStream: () -> InputStream?) =
        controller.attachBackupDocument(displayName, openStream)

    fun removeAttachedBackup() = controller.removeAttachedBackup()

    fun startTransfer() = controller.startTransfer()

    fun cancelTransfer() = controller.cancelTransfer()

    fun dismissResult() = controller.dismissResult()
}
