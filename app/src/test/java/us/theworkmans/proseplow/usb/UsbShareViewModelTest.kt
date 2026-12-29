package us.theworkmans.proseplow.usb

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import us.theworkmans.proseplow.AppSession
import us.theworkmans.proseplow.DataLayout
import us.theworkmans.proseplow.SessionFixture
import us.theworkmans.proseplow.close
import us.theworkmans.proseplow.core.chat.Clock as ChatClock
import us.theworkmans.proseplow.core.chat.SequentialIds
import us.theworkmans.proseplow.core.engine.FakeInferenceEngine
import us.theworkmans.proseplow.core.model.ModelCatalog
import us.theworkmans.proseplow.core.usb.AdbBulkChannel
import us.theworkmans.proseplow.core.usb.AdbCancelledException
import us.theworkmans.proseplow.core.usb.AdbDisconnectedException
import us.theworkmans.proseplow.core.usb.AdbPacket
import us.theworkmans.proseplow.core.usb.AdbPacketHeader
import us.theworkmans.proseplow.core.usb.AdbRsaKey
import us.theworkmans.proseplow.core.usb.AdbWire
import us.theworkmans.proseplow.core.usb.ApkSlice
import us.theworkmans.proseplow.security.AppFiles
import us.theworkmans.proseplow.security.AppLock
import us.theworkmans.proseplow.security.Argon2id
import us.theworkmans.proseplow.security.BackupHeader
import us.theworkmans.proseplow.security.BackupRestoreError
import us.theworkmans.proseplow.security.BiometricStatus
import us.theworkmans.proseplow.security.FakeClock as LockClock
import us.theworkmans.proseplow.security.FakeScreenOffWatch
import us.theworkmans.proseplow.security.LockConfigStore
import us.theworkmans.proseplow.security.LockManager
import us.theworkmans.proseplow.security.LockState
import us.theworkmans.proseplow.security.ProcessEnder
import us.theworkmans.proseplow.security.ScreenshotAllowance
import us.theworkmans.proseplow.security.SoftwareKeyVault
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext

@OptIn(ExperimentalCoroutinesApi::class)
class UsbShareViewModelTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun discoversDevicesRequestsPermissionAndInstallsAppOnlyByDefault() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val apkBytes = ByteArray(9_000) { (it * 19 + 5).toByte() }
        val fakeChannel = FakePeerAdbChannel()
        val platform = FakeUsbHostPlatform(
            apkBytes = apkBytes,
            channelFactory = { fakeChannel },
        )
        val createdKeys = ArrayList<AdbRsaKey>()
        val controller = UsbShareController(
            platform = platform,
            cacheDir = temp.newFolder("usb-cache"),
            mainDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            generateRsaKey = { AdbRsaKey.generate().also(createdKeys::add) },
        )
        val viewModel = UsbShareViewModel(controller)

        // Initially no device connected.
        assertEquals(emptyList<ConnectedAdbDevice>(), viewModel.state.value.devices)
        assertNull(viewModel.state.value.selectedDevice)
        assertNull(viewModel.state.value.attachedBackup)
        assertEquals(apkBytes.size.toLong(), viewModel.state.value.apkTotalBytes)

        // Connect two devices and refresh; test selection.
        platform.devices = listOf(
            ConnectedAdbDevice(id = "/dev/bus/usb/001/002", productLabel = "Pixel 8"),
            ConnectedAdbDevice(id = "/dev/bus/usb/001/003", productLabel = null),
        )
        viewModel.refreshDevices()
        assertEquals("/dev/bus/usb/001/002", viewModel.state.value.selectedDeviceId)
        viewModel.selectDevice("/dev/bus/usb/001/003")
        assertEquals("/dev/bus/usb/001/003", viewModel.state.value.selectedDeviceId)

        // First attempt: user denies USB permission on this phone.
        platform.hasPerm = false
        val permissionGate = CompletableDeferred<Boolean>()
        platform.onRequestPermission = {
            assertEquals(UsbTransferStage.RequestingUsbPermission, viewModel.state.value.stage)
            assertTrue(controller.isTransferActive.value)
            permissionGate.await()
        }
        viewModel.startTransfer()
        permissionGate.complete(false)
        advanceUntilIdle()

        assertEquals(
            UsbTransferStage.Failed(UsbTransferError.USB_PERMISSION_DENIED),
            viewModel.state.value.stage,
        )
        assertFalse(controller.isTransferActive.value)

        // Dismiss error and grant USB permission -> installs app-only (zero personal data / sync).
        viewModel.dismissResult()
        assertEquals(UsbTransferStage.Idle, viewModel.state.value.stage)
        platform.onRequestPermission = {
            platform.hasPerm = true
            true
        }
        viewModel.startTransfer()
        advanceUntilIdle()

        assertEquals(UsbTransferStage.Completed(pushedBackupFileName = null), viewModel.state.value.stage)
        assertFalse(controller.isTransferActive.value)
        assertArrayEquals(apkBytes, fakeChannel.installedApkBytes)
        assertNull("App-only mode must never open sync: or push user files", fakeChannel.pushedSyncPath)
        assertTrue("Channel must be closed on completion", fakeChannel.closed.get())
        assertEquals(1, createdKeys.size)
        assertTrue("Ephemeral RSA keypair must be wiped on completion", createdKeys.single().isWiped)
    }

    @Test
    fun validatesPpbHeaderBeforeAttachingOrPushingBackupAndSupportsRemoval() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val cacheDir = temp.newFolder("usb-cache")
        val apkBytes = ByteArray(4_096) { it.toByte() }
        val fakeChannel = FakePeerAdbChannel()
        val platform = FakeUsbHostPlatform(
            devices = listOf(ConnectedAdbDevice("/dev/bus/usb/001/002", "Galaxy XCover")),
            hasPerm = true,
            apkBytes = apkBytes,
            channelFactory = { fakeChannel },
        )
        val controller = UsbShareController(
            platform = platform,
            cacheDir = cacheDir,
            minBackupMemoryKiB = 1024,
            mainDispatcher = dispatcher,
            ioDispatcher = dispatcher,
        )
        val viewModel = UsbShareViewModel(controller)

        // 1. Rejects plaintext / non-.proseplow files immediately.
        val plainBytes = "Plaintext notes that must never leave over USB".toByteArray(Charsets.UTF_8)
        viewModel.attachBackupDocument("secret.txt") { ByteArrayInputStream(plainBytes) }
        advanceUntilIdle()
        assertNull(viewModel.state.value.attachedBackup)
        assertEquals(UsbBackupAttachError.INVALID_BACKUP_FILE, viewModel.state.value.backupError)
        assertEquals(0, cacheDir.listFiles()?.size ?: 0)

        // 2. Accepts a valid 33-byte "PPB" v1 encrypted backup bundle and stages it in cacheDir.
        val validHeader = BackupHeader.create(
            requiresExportKey = true,
            memoryKiB = 1024,
            iterations = 2,
            parallelism = 1,
            minMemoryKiB = 1024,
        )
        val bundleBytes = validHeader.bytes() + ByteArray(2_048) { (it xor 0x5C).toByte() }
        viewModel.attachBackupDocument("prose-plow-backup-2026-12-28.proseplow") {
            ByteArrayInputStream(bundleBytes)
        }
        advanceUntilIdle()

        val attached = viewModel.state.value.attachedBackup
        assertNotNull(attached)
        assertNull(viewModel.state.value.backupError)
        assertEquals("prose-plow-backup-2026-12-28.proseplow", attached!!.sanitizedFileName)
        assertEquals(bundleBytes.size.toLong(), attached.sizeBytes)
        assertEquals(1, cacheDir.listFiles()?.size ?: 0)

        // 3. Remove switches back to App-only and deletes the cached file immediately.
        viewModel.removeAttachedBackup()
        assertNull(viewModel.state.value.attachedBackup)
        assertEquals(0, cacheDir.listFiles()?.size ?: 0)

        // 4. Re-attach and transfer both APK and encrypted backup to /sdcard/Download/.
        viewModel.attachBackupDocument("my_export.proseplow") { ByteArrayInputStream(bundleBytes) }
        advanceUntilIdle()
        viewModel.startTransfer()
        advanceUntilIdle()

        assertEquals(
            UsbTransferStage.Completed(pushedBackupFileName = "my_export.proseplow"),
            viewModel.state.value.stage,
        )
        assertArrayEquals(apkBytes, fakeChannel.installedApkBytes)
        assertEquals("/sdcard/Download/my_export.proseplow,33188", fakeChannel.pushedSyncPath)
        assertArrayEquals(bundleBytes, fakeChannel.pushedSyncBytes)
    }

    @Test
    fun surfacesSignatureConflictStorageFullDisconnectUnauthorizedAndCancellation() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val apkBytes = ByteArray(8_192) { it.toByte() }

        fun runWithChannel(channel: FakePeerAdbChannel): UsbTransferStage {
            val platform = FakeUsbHostPlatform(
                devices = listOf(ConnectedAdbDevice("/dev/bus/usb/001/002", "Peer Phone")),
                hasPerm = true,
                apkBytes = apkBytes,
                channelFactory = { channel },
            )
            val controller = UsbShareController(
                platform = platform,
                cacheDir = temp.newFolder(),
                mainDispatcher = dispatcher,
                ioDispatcher = dispatcher,
            )
            val vm = UsbShareViewModel(controller)
            vm.startTransfer()
            return vm.state.value.stage
        }

        // Signature mismatch when Phone B already has Prose Plow signed with another key.
        assertEquals(
            UsbTransferStage.Failed(UsbTransferError.SIGNATURE_CONFLICT),
            runWithChannel(
                FakePeerAdbChannel(
                    commitResponse = "Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE: signatures do not match]\n",
                ),
            ),
        )

        // Insufficient storage on Phone B.
        assertEquals(
            UsbTransferStage.Failed(UsbTransferError.INSUFFICIENT_STORAGE),
            runWithChannel(
                FakePeerAdbChannel(
                    commitResponse = "Failure [INSTALL_FAILED_INSUFFICIENT_STORAGE]\n",
                ),
            ),
        )

        // USB cable unplugged mid-stream.
        assertEquals(
            UsbTransferStage.Failed(UsbTransferError.DISCONNECTED),
            runWithChannel(FakePeerAdbChannel(disconnectDuringWrite = true)),
        )

        // Peer rejects USB debugging auth.
        assertEquals(
            UsbTransferStage.Failed(UsbTransferError.ADB_UNAUTHORIZED),
            runWithChannel(FakePeerAdbChannel(rejectAuth = true)),
        )

        // User cancellation during permission wait resets cleanly to Idle.
        val holdPerm = CompletableDeferred<Boolean>()
        val cancelPlatform = FakeUsbHostPlatform(
            devices = listOf(ConnectedAdbDevice("/dev/bus/usb/001/002", "Peer Phone")),
            hasPerm = false,
            apkBytes = apkBytes,
            channelFactory = { FakePeerAdbChannel() },
        ).apply {
            onRequestPermission = { holdPerm.await() }
        }
        val cancelController = UsbShareController(
            platform = cancelPlatform,
            cacheDir = temp.newFolder(),
            mainDispatcher = dispatcher,
            ioDispatcher = dispatcher,
        )
        val cancelVm = UsbShareViewModel(cancelController)
        cancelVm.startTransfer()
        assertEquals(UsbTransferStage.RequestingUsbPermission, cancelVm.state.value.stage)
        cancelVm.cancelTransfer()
        assertEquals(UsbTransferStage.Idle, cancelVm.state.value.stage)
        assertFalse(cancelController.isTransferActive.value)
    }

    @Test
    fun lockingOrClosingAppSessionImmediatelyAbortsUsbTransferClosesChannelAndWipesRsaKey() = runTest {
        val fixture = SessionFixture(temp.newFolder("session-lock"), testScheduler)
        val enteredBlockingRead = CountDownLatch(1)
        val releaseBlockingRead = CountDownLatch(1)

        val blockingChannel = object : AdbBulkChannel {
            val closed = AtomicBoolean(false)

            override fun writeBlock(buffer: ByteArray, offset: Int, length: Int) {
                if (closed.get()) throw AdbCancelledException()
            }

            override fun readSome(dest: ByteArray, offset: Int, length: Int, timeoutMillis: Int): Int {
                enteredBlockingRead.countDown()
                releaseBlockingRead.await(5, TimeUnit.SECONDS)
                if (closed.get()) throw AdbCancelledException()
                return 0
            }

            override fun close() {
                if (closed.compareAndSet(false, true)) {
                    releaseBlockingRead.countDown()
                }
            }
        }

        val apkBytes = ByteArray(4_096) { 0x42 }
        fixture.usbHostPlatform = FakeUsbHostPlatform(
            devices = listOf(ConnectedAdbDevice("/dev/bus/usb/001/009", "Locked Test Phone")),
            hasPerm = true,
            apkBytes = apkBytes,
            channelFactory = { blockingChannel },
        )

        val session = fixture.open()
        val validHeader = BackupHeader.create(requiresExportKey = false)
        val bundleBytes = validHeader.bytes() + ByteArray(512) { 0x11 }

        // Attach a valid backup file so we also verify staged cache cleanup on lock.
        session.usbShare.attachBackupDocument("lock-test.proseplow") {
            ByteArrayInputStream(bundleBytes)
        }
        testScheduler.advanceUntilIdle()
        assertNotNull(session.usbShare.state.value.attachedBackup)
        assertTrue(
            fixture.files.cacheDir.listFiles().orEmpty().any {
                it.name.startsWith(UsbShareController.CACHE_PREFIX)
            },
        )

        // Start a real background IO transfer using Dispatchers.Default so we can test live mid-flight lock cutoff.
        val createdKeys = ArrayList<AdbRsaKey>()
        val liveController = UsbShareController(
            platform = fixture.usbHostPlatform,
            cacheDir = fixture.files.cacheDir,
            mainDispatcher = kotlinx.coroutines.Dispatchers.Unconfined,
            ioDispatcher = kotlinx.coroutines.Dispatchers.Default,
            generateRsaKey = { AdbRsaKey.generate().also(createdKeys::add) },
        )
        liveController.startTransfer()
        assertTrue("Transfer should reach ADB handshake read", enteredBlockingRead.await(5, TimeUnit.SECONDS))
        assertTrue(liveController.isTransferActive.value)
        assertEquals(1, createdKeys.size)
        assertFalse(createdKeys.single().isWiped)

        // Simulate immediate lock cutoff on both the live controller and the session!
        liveController.closeImmediately()
        session.close()
        testScheduler.advanceUntilIdle()

        assertTrue("USB bulk channel must close immediately on lock", blockingChannel.closed.get())
        assertTrue("Ephemeral RSA keypair must be wiped immediately on lock", createdKeys.single().isWiped)
        assertFalse(liveController.isTransferActive.value)
        assertFalse(session.usbShare.isTransferActive.value)
        assertTrue(
            "Cached .proseplow temp file must be deleted on session close",
            fixture.files.cacheDir.listFiles().orEmpty().none {
                it.name.startsWith(UsbShareController.CACHE_PREFIX)
            },
        )
    }

    @Test
    fun finishOnlyPausesUsbShareAndResumeRestoresAttachmentDiscoveryAndTransfer() = runTest {
        val fixture = SessionFixture(temp.newFolder("lease-reattach"), testScheduler)
        val apkBytes = ByteArray(4_096) { (it + 3).toByte() }
        val peerChannel = FakePeerAdbChannel()
        val platform = FakeUsbHostPlatform(
            devices = listOf(ConnectedAdbDevice("/dev/bus/usb/001/004", "Lease Phone")),
            hasPerm = true,
            apkBytes = apkBytes,
            channelFactory = { peerChannel },
        )
        fixture.usbHostPlatform = platform

        val session = fixture.open()
        val header = BackupHeader.create(requiresExportKey = false)
        val bundleBytes = header.bytes() + ByteArray(512) { 0x2A }

        // Attach a backup and verify devices before entering LEASE-01 finishOnly().
        session.usbShare.refreshDevices()
        assertEquals(1, session.usbShare.state.value.devices.size)
        session.usbShare.attachBackupDocument("before-lease.proseplow") {
            ByteArrayInputStream(bundleBytes)
        }
        testScheduler.advanceUntilIdle()
        assertNotNull(session.usbShare.state.value.attachedBackup)

        // Entering finishOnly() behind the lock aborts/clears USB share state and deletes staged files.
        session.finishOnly()
        assertNull(session.usbShare.state.value.attachedBackup)
        assertEquals(emptyList<ConnectedAdbDevice>(), session.usbShare.state.value.devices)
        assertTrue(
            fixture.files.cacheDir.listFiles().orEmpty().none {
                it.name.startsWith(UsbShareController.CACHE_PREFIX)
            },
        )
        // While paused for lease, actions are ignored.
        session.usbShare.refreshDevices()
        assertEquals(emptyList<ConnectedAdbDevice>(), session.usbShare.state.value.devices)

        // Re-attaching the leased session via resume() restores UsbShareController completely!
        session.resume()
        session.usbShare.refreshDevices()
        assertEquals(1, session.usbShare.state.value.devices.size)
        session.usbShare.attachBackupDocument("after-lease.proseplow") {
            ByteArrayInputStream(bundleBytes)
        }
        testScheduler.advanceUntilIdle()
        assertNotNull(session.usbShare.state.value.attachedBackup)

        session.usbShare.startTransfer()
        testScheduler.advanceUntilIdle()
        assertEquals(
            UsbTransferStage.Completed(pushedBackupFileName = "after-lease.proseplow"),
            session.usbShare.state.value.stage,
        )
        assertArrayEquals(apkBytes, peerChannel.installedApkBytes)
        assertArrayEquals(bundleBytes, peerChannel.pushedSyncBytes)

        session.close()
        testScheduler.advanceUntilIdle()
    }

    @Test
    fun activityLevelUsbBackupPickerSurvivesImmediateLockAdoptsOnUnlockAndCleansUpOnDestroy() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val root = temp.newFolder("applock-usb-picker")
        val files = AppFiles(File(root, "files").apply { mkdirs() }, File(root, "cache").apply { mkdirs() })
        val layout = DataLayout(files)
        val vault = SoftwareKeyVault()
        val clock = LockClock()
        var processEndedCount = 0
        var sessionSeq = 0

        val apkBytes = ByteArray(2_048) { 0x17 }
        val peerChannel = FakePeerAdbChannel()
        val usbPlatform = FakeUsbHostPlatform(
            devices = listOf(ConnectedAdbDevice("/dev/bus/usb/001/007", "Immediate Lock Phone")),
            hasPerm = true,
            apkBytes = apkBytes,
            channelFactory = { peerChannel },
        )

        val lock = AppLock(
            manager = LockManager(
                store = LockConfigStore(files.lockConfig),
                vault = vault,
                clock = clock,
                iterations = 1_000,
                minIterations = 1,
                encryptedDataExists = files::encryptedDataExists,
                stretchBackupKey = Argon2id::derive,
                backupMemoryKiB = 64,
                minBackupMemoryKiB = 64,
                backupIterations = 2,
                backupParallelism = 1,
            ),
            files = files,
            clock = clock,
            openSession = { cipher, copies ->
                AppSession(
                    cipher = cipher,
                    layout = layout,
                    engine = FakeInferenceEngine(),
                    models = ModelCatalog.bundled,
                    mainDispatcher = dispatcher,
                    ioDispatcher = dispatcher,
                    clock = ChatClock { clock.wallMillis() },
                    ids = SequentialIds("s${++sessionSeq}-"),
                    lockedMessageLifetimeHours = copies.messageLifetimeHours,
                    lockedKeepModelMemory = copies.keepModelMemory,
                    lockedPinnedLifetimeHours = copies.pinnedLifetimeHours,
                    keyVault = vault,
                    wallClockMillis = clock::wallMillis,
                    usbHostPlatform = usbPlatform,
                    cacheDir = files.cacheDir,
                    minBackupMemoryKiB = 64,
                )
            },
            biometricStatus = { BiometricStatus.UNAVAILABLE },
            screenshots = ScreenshotAllowance(clock, FakeScreenOffWatch(), dispatcher),
            mainDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            processEnder = ProcessEnder { processEndedCount++ },
        )

        val activity1 = Any()
        lock.onActivityCreated(activity1)
        lock.onForeground(activity1)
        runCurrent()
        assertEquals(LockState.SetupRequired, lock.state.value)

        val passphrase = "correct horse battery staple"
        lock.setUp(passphrase.toCharArray(), passphrase.toCharArray())
        advanceUntilIdle()
        assertTrue(lock.state.value is LockState.Unlocked)

        // Configure "Lock after: Immediately" (0 seconds).
        lock.setLockTimeout(0)
        advanceUntilIdle()

        // 1. Launcher failure while unlocked sets backupError = IO_FAILED and releases hold cleanly.
        lock.requestOpenUsbShareBackupDocument()
        assertTrue(lock.pendingUsbShareBackupOpenRequest.value != 0)
        lock.onUsbShareBackupPickerLaunched()
        assertEquals(0, lock.pendingUsbShareBackupOpenRequest.value)
        lock.onUsbShareBackupPickerLaunchFailed()
        val firstSession = (lock.state.value as LockState.Unlocked).session
        assertEquals(UsbBackupAttachError.IO_FAILED, firstSession.usbShare.state.value.backupError)

        // 2. Launch OpenDocument, rotate inside DocumentsUI, and trigger immediate lock onStop.
        lock.requestOpenUsbShareBackupDocument()
        assertTrue(lock.pendingUsbShareBackupOpenRequest.value != 0)
        lock.onUsbShareBackupPickerLaunched()

        // DocumentsUI covers MainActivity -> MainActivity.onStop() -> LOCK-14 locks immediately!
        lock.onBackground(activity1)
        advanceUntilIdle()
        assertTrue("App must lock immediately under LOCK-14", lock.state.value is LockState.Locked)
        assertEquals(
            "BackgroundHold must prevent END-01 from killing the process while DocumentsUI is open",
            0,
            processEndedCount,
        )

        // Simulate background configuration change (rotation) of MainActivity while DocumentsUI is open.
        lock.onActivityDestroyed(finished = false, who = activity1)
        val activity2 = Any()
        lock.onActivityCreated(activity2)
        lock.onActivityCreatedStopped(activity2)
        assertEquals("Rotation while picker is open must not kill the process", 0, processEndedCount)

        // DocumentsUI returns a valid 64 KiB test "PPB" v1 backup file onto LockScreen.
        val validHeader = BackupHeader.create(
            requiresExportKey = true,
            memoryKiB = 64,
            iterations = 2,
            parallelism = 1,
            minMemoryKiB = 64,
        )
        val bundleBytes = validHeader.bytes() + ByteArray(1_024) { (it xor 0x33).toByte() }
        lock.onForeground(activity2)
        lock.onUsbShareBackupDocumentChosen("immediate-backup.proseplow") {
            ByteArrayInputStream(bundleBytes)
        }
        advanceUntilIdle()
        assertTrue(lock.state.value is LockState.Locked)

        // Unlock within 2 minutes -> new session adopts the backup and requests navigation to UsbShareRoute!
        lock.unlockWithPassphrase(passphrase.toCharArray())
        advanceUntilIdle()
        val resumedSession = (lock.state.value as LockState.Unlocked).session
        assertTrue(lock.openUsbShareRequested.value)
        lock.usbShareOpenRequestConsumed()
        assertFalse(lock.openUsbShareRequested.value)

        val adopted = resumedSession.usbShare.state.value.attachedBackup
        assertNotNull("Deferred backup picked across immediate lock must be attached on unlock", adopted)
        assertEquals("immediate-backup.proseplow", adopted!!.sanitizedFileName)
        assertEquals(bundleBytes.size.toLong(), adopted.sizeBytes)

        // Verify full transfer pushes both APK and the deferred .proseplow bundle!
        resumedSession.usbShare.refreshDevices()
        resumedSession.usbShare.startTransfer()
        advanceUntilIdle()
        assertEquals(
            UsbTransferStage.Completed(pushedBackupFileName = "immediate-backup.proseplow"),
            resumedSession.usbShare.state.value.stage,
        )
        assertArrayEquals(bundleBytes, peerChannel.pushedSyncBytes)

        // 3. Invalid non-PPB file chosen after immediate lock surfaces backupErrorToast = INVALID_FILE.
        lock.requestOpenUsbShareBackupDocument()
        lock.onUsbShareBackupPickerLaunched()
        lock.onBackground(activity2)
        advanceUntilIdle()
        lock.onForeground(activity2)
        lock.onUsbShareBackupDocumentChosen("bad.txt") {
            ByteArrayInputStream("not a backup".toByteArray(Charsets.UTF_8))
        }
        advanceUntilIdle()
        assertEquals(BackupRestoreError.INVALID_FILE, lock.backupErrorToast.value)
        lock.backupErrorToastShown()

        // 4. Activity finishing for good while a picker hold is open releases the hold and allows END-01.
        lock.unlockWithPassphrase(passphrase.toCharArray())
        advanceUntilIdle()
        lock.requestOpenUsbShareBackupDocument()
        lock.onUsbShareBackupPickerLaunched()
        lock.onActivityDestroyed(finished = true, who = activity2)
        advanceUntilIdle()
        assertTrue("Finishing the last activity must release the picker hold and end the locked process", processEndedCount > 0)
    }

    @Test
    fun cancellingAttachBackupDocumentAtDispatcherResumptionBoundaryDeletesStagedTempFile() {
        val cacheDir = temp.newFolder("resumption-cancel-cache")
        val platform = FakeUsbHostPlatform(
            apkBytes = ByteArray(1_024) { 1 },
            channelFactory = { FakePeerAdbChannel() },
        )

        val mainQueue = ArrayDeque<Runnable>()
        val ioQueue = ArrayDeque<Runnable>()
        val queuedMainDispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                mainQueue.addLast(block)
            }
        }
        val queuedIoDispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                ioQueue.addLast(block)
            }
        }

        val controller = UsbShareController(
            platform = platform,
            cacheDir = cacheDir,
            minBackupMemoryKiB = 64,
            mainDispatcher = queuedMainDispatcher,
            ioDispatcher = queuedIoDispatcher,
        )

        val validHeader = BackupHeader.create(
            requiresExportKey = false,
            memoryKiB = 64,
            iterations = 2,
            parallelism = 1,
            minMemoryKiB = 64,
        )
        val bundleBytes = validHeader.bytes() + ByteArray(512) { 0x55 }
        controller.attachBackupDocument("race.proseplow") { ByteArrayInputStream(bundleBytes) }

        // Step 1: Run initial launch task on mainQueue -> suspends into withContext(ioDispatcher).
        assertEquals(1, mainQueue.size)
        mainQueue.removeFirst().run()
        assertEquals(0, mainQueue.size)
        assertEquals(1, ioQueue.size)

        // Step 2: Run ioQueue -> writes tempFile on disk and queues resumption onto mainQueue.
        ioQueue.removeFirst().run()
        assertEquals(
            "tempFile was already written by ioDispatcher and awaits mainDispatcher resumption",
            1,
            cacheDir.listFiles().orEmpty().size,
        )
        assertEquals(1, mainQueue.size)

        // Step 3: Cancel attachJob at the exact resumption boundary before mainQueue drains!
        controller.removeAttachedBackup()

        // Step 4: Drain the cancelled resumption continuation; outer finally must delete tempFile.
        while (mainQueue.isNotEmpty()) {
            mainQueue.removeFirst().run()
        }

        assertNull(controller.state.value.attachedBackup)
        assertEquals(
            "Staged tempFile must be deleted even if cancelled right at withContext resumption",
            emptyList<String>(),
            cacheDir.listFiles().orEmpty().map(File::getName),
        )
        controller.closeImmediately()
    }

    @Test
    fun androidUsbBulkChannelChecksNegativeZeroLengthPacketResult() {
        val sentLengths = ArrayList<Int>()
        val okChannel = AndroidUsbBulkChannel(
            isDevicePresent = { true },
            outMaxPacketSize = 512,
            bulkOut = { _, _, len, _ ->
                sentLengths += len
                len
            },
            bulkIn = { _, _, _, _ -> 0 },
            releaseResources = {},
        )
        // 512 is an exact multiple of outMaxPacketSize (512), so writeBlock must emit 512 + 0 (ZLP).
        okChannel.writeBlock(ByteArray(512) { 0x11 })
        assertEquals(listOf(512, 0), sentLengths)

        // When ZLP bulkTransfer fails (< 0) on an open channel, AdbDisconnectedException must be thrown.
        val failZlpChannel = AndroidUsbBulkChannel(
            isDevicePresent = { true },
            outMaxPacketSize = 512,
            bulkOut = { _, _, len, _ -> if (len == 0) -1 else len },
            bulkIn = { _, _, _, _ -> 0 },
            releaseResources = {},
        )
        assertThrows(AdbDisconnectedException::class.java) {
            failZlpChannel.writeBlock(ByteArray(512) { 0x22 })
        }

        // When ZLP bulkTransfer fails because close() raced with it, AdbCancelledException is thrown.
        lateinit var closingZlpChannel: AndroidUsbBulkChannel
        closingZlpChannel = AndroidUsbBulkChannel(
            isDevicePresent = { true },
            outMaxPacketSize = 512,
            bulkOut = { _, _, len, _ ->
                if (len == 0) {
                    closingZlpChannel.close()
                    -1
                } else {
                    len
                }
            },
            bulkIn = { _, _, _, _ -> 0 },
            releaseResources = {},
        )
        assertThrows(AdbCancelledException::class.java) {
            closingZlpChannel.writeBlock(ByteArray(512) { 0x33 })
        }
    }

    private class FakeUsbHostPlatform(
        var devices: List<ConnectedAdbDevice> = emptyList(),
        var hasPerm: Boolean = false,
        private val apkBytes: ByteArray,
        private val channelFactory: () -> AdbBulkChannel,
    ) : UsbHostPlatform {

        var onRequestPermission: suspend (String) -> Boolean = { false }

        override fun listAdbDevices(): List<ConnectedAdbDevice> = devices

        override fun hasPermission(deviceId: String): Boolean = hasPerm

        override suspend fun requestPermission(deviceId: String): Boolean = onRequestPermission(deviceId)

        override fun openBulkChannel(deviceId: String): AdbBulkChannel = channelFactory()

        override fun localApkSlices(): List<ApkSlice> =
            listOf(ApkSlice(apkBytes.size.toLong()) { ByteArrayInputStream(apkBytes) })
    }

    private class FakePeerAdbChannel(
        private val commitResponse: String = "Success\n",
        private val disconnectDuringWrite: Boolean = false,
        private val rejectAuth: Boolean = false,
    ) : AdbBulkChannel {

        val closed = AtomicBoolean(false)
        var installedApkBytes: ByteArray = ByteArray(0)
        var pushedSyncPath: String? = null
        var pushedSyncBytes: ByteArray = ByteArray(0)

        private val toHost = ArrayDeque<ByteArray>()
        private var currentBlock: ByteArray? = null
        private var currentOffset: Int = 0
        private var awaitingPayloadFor: AdbPacketHeader? = null
        private var nextRemoteId: Int = 500
        private var execStreamId: Int = -1
        private var execLocalId: Int = -1
        private var execExpected: Long = 0L
        private val execBytes = ByteArrayOutputStream()

        private var syncStreamId: Int = -1
        private var syncLocalId: Int = -1
        private val syncRaw = ByteArrayOutputStream()
        private var syncConsumed: Int = 0
        private val syncFile = ByteArrayOutputStream()

        override fun writeBlock(buffer: ByteArray, offset: Int, length: Int) {
            if (closed.get()) throw AdbCancelledException()
            val bytes = buffer.copyOfRange(offset, offset + length)
            val header = awaitingPayloadFor
            if (header == null) {
                val parsed = AdbPacketHeader.decodeAndValidate(bytes)
                if (parsed.dataLength == 0) {
                    onPacket(AdbPacket(parsed, ByteArray(0)))
                } else {
                    awaitingPayloadFor = parsed
                }
            } else {
                awaitingPayloadFor = null
                onPacket(AdbPacket(header, bytes))
            }
        }

        override fun readSome(dest: ByteArray, offset: Int, length: Int, timeoutMillis: Int): Int {
            if (closed.get()) throw AdbCancelledException()
            var block = currentBlock
            while (block == null || currentOffset >= block.size) {
                block = toHost.pollFirst() ?: return 0
                currentBlock = block
                currentOffset = 0
            }
            val take = minOf(length, block.size - currentOffset)
            block.copyInto(dest, offset, currentOffset, currentOffset + take)
            currentOffset += take
            return take
        }

        override fun close() {
            closed.set(true)
        }

        private fun onPacket(packet: AdbPacket) {
            when (packet.command) {
                AdbWire.A_CNXN -> {
                    sendToHost(AdbWire.A_AUTH, AdbWire.ADB_AUTH_TOKEN, 0, ByteArray(20) { 1 })
                }
                AdbWire.A_AUTH -> {
                    when (packet.arg0) {
                        AdbWire.ADB_AUTH_SIGNATURE -> {
                            sendToHost(AdbWire.A_AUTH, AdbWire.ADB_AUTH_TOKEN, 0, ByteArray(20) { 2 })
                        }
                        AdbWire.ADB_AUTH_RSAPUBLICKEY -> {
                            if (rejectAuth) {
                                sendToHost(AdbWire.A_AUTH, AdbWire.ADB_AUTH_TOKEN, 0, ByteArray(20) { 3 })
                            } else {
                                sendToHost(
                                    AdbWire.A_CNXN,
                                    AdbWire.A_VERSION_SKIP_CHECKSUM.toInt(),
                                    256 * 1024,
                                    "device::ro.product.model=Peer;\u0000".toByteArray(Charsets.UTF_8),
                                )
                            }
                        }
                    }
                }
                AdbWire.A_OPEN -> {
                    val localId = packet.arg0
                    val remoteId = nextRemoteId++
                    val service = packet.payload.toString(Charsets.UTF_8).trimEnd('\u0000')
                    sendToHost(AdbWire.A_OKAY, remoteId, localId, ByteArray(0))
                    when {
                        service.startsWith("shell:cmd package install-create") -> {
                            sendToHost(
                                AdbWire.A_WRTE,
                                remoteId,
                                localId,
                                "Success: created install session [77]\n".toByteArray(Charsets.UTF_8),
                            )
                            sendToHost(AdbWire.A_CLSE, remoteId, localId, ByteArray(0))
                        }
                        service.startsWith("exec:cmd package install-write -S ") -> {
                            execStreamId = remoteId
                            execLocalId = localId
                            execExpected = service.removePrefix("exec:").split(' ')[4].toLong()
                            execBytes.reset()
                        }
                        service.startsWith("shell:cmd package install-commit ") -> {
                            sendToHost(
                                AdbWire.A_WRTE,
                                remoteId,
                                localId,
                                commitResponse.toByteArray(Charsets.UTF_8),
                            )
                            sendToHost(AdbWire.A_CLSE, remoteId, localId, ByteArray(0))
                        }
                        service.startsWith("shell:cmd package install-abandon ") -> {
                            sendToHost(
                                AdbWire.A_WRTE,
                                remoteId,
                                localId,
                                "Success\n".toByteArray(Charsets.UTF_8),
                            )
                            sendToHost(AdbWire.A_CLSE, remoteId, localId, ByteArray(0))
                        }
                        service == "sync:" -> {
                            syncStreamId = remoteId
                            syncLocalId = localId
                            syncRaw.reset()
                            syncConsumed = 0
                            syncFile.reset()
                        }
                    }
                }
                AdbWire.A_WRTE -> {
                    if (disconnectDuringWrite) {
                        throw AdbDisconnectedException("Cable unplugged")
                    }
                    when (packet.arg1) {
                        execStreamId -> {
                            execBytes.write(packet.payload)
                            sendToHost(AdbWire.A_OKAY, execStreamId, execLocalId, ByteArray(0))
                            if (execBytes.size().toLong() >= execExpected) {
                                installedApkBytes = execBytes.toByteArray()
                                sendToHost(
                                    AdbWire.A_WRTE,
                                    execStreamId,
                                    execLocalId,
                                    "Success\n".toByteArray(Charsets.UTF_8),
                                )
                                sendToHost(AdbWire.A_CLSE, execStreamId, execLocalId, ByteArray(0))
                            }
                        }
                        syncStreamId -> {
                            syncRaw.write(packet.payload)
                            sendToHost(AdbWire.A_OKAY, syncStreamId, syncLocalId, ByteArray(0))
                            parseSync()
                        }
                    }
                }
            }
        }

        private fun parseSync() {
            val raw = syncRaw.toByteArray()
            while (raw.size - syncConsumed >= 8) {
                val id = String(raw, syncConsumed, 4, Charsets.US_ASCII)
                val arg = ByteBuffer.wrap(raw, syncConsumed + 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
                when (id) {
                    "SEND" -> {
                        if (raw.size - syncConsumed < 8 + arg) return
                        pushedSyncPath = String(raw, syncConsumed + 8, arg, Charsets.UTF_8)
                        syncConsumed += 8 + arg
                    }
                    "DATA" -> {
                        if (raw.size - syncConsumed < 8 + arg) return
                        syncFile.write(raw, syncConsumed + 8, arg)
                        syncConsumed += 8 + arg
                    }
                    "DONE" -> {
                        syncConsumed += 8
                        pushedSyncBytes = syncFile.toByteArray()
                        val okay = ByteArray(8)
                        "OKAY".toByteArray(Charsets.US_ASCII).copyInto(okay, 0)
                        sendToHost(AdbWire.A_WRTE, syncStreamId, syncLocalId, okay)
                    }
                    "QUIT" -> {
                        syncConsumed += 8
                        sendToHost(AdbWire.A_CLSE, syncStreamId, syncLocalId, ByteArray(0))
                        return
                    }
                }
            }
        }

        private fun sendToHost(command: Int, arg0: Int, arg1: Int, payload: ByteArray) {
            toHost.addLast(
                AdbPacketHeader(
                    command = command,
                    arg0 = arg0,
                    arg1 = arg1,
                    dataLength = payload.size,
                    dataCheck = 0,
                ).encode(),
            )
            if (payload.isNotEmpty()) {
                toHost.addLast(payload)
            }
        }
    }
}
