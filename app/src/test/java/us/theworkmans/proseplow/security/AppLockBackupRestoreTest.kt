package us.theworkmans.proseplow.security

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import us.theworkmans.proseplow.AppSession
import us.theworkmans.proseplow.DataLayout
import us.theworkmans.proseplow.WakeupRunner
import us.theworkmans.proseplow.core.chat.Clock as ChatClock
import us.theworkmans.proseplow.core.chat.SequentialIds
import us.theworkmans.proseplow.core.engine.FakeInferenceEngine
import us.theworkmans.proseplow.core.model.ModelCatalog
import us.theworkmans.proseplow.core.tools.ScheduleCadence
import us.theworkmans.proseplow.data.ArmedJobStagingStore
import us.theworkmans.proseplow.data.ArmedScheduleStore
import us.theworkmans.proseplow.data.BackupBundle
import us.theworkmans.proseplow.data.LockedContextMode
import us.theworkmans.proseplow.data.PendingInboxItem
import us.theworkmans.proseplow.data.PendingInboxStore
import us.theworkmans.proseplow.data.PendingTurnStep
import us.theworkmans.proseplow.data.ScheduleStore
import us.theworkmans.proseplow.data.TimerAlarmRegistrar
import us.theworkmans.proseplow.data.TimerStore
import us.theworkmans.proseplow.lock.ProtectedAction
import us.theworkmans.proseplow.lock.SecurityDialog
import us.theworkmans.proseplow.lock.SecurityError
import us.theworkmans.proseplow.lock.SecurityViewModel
import us.theworkmans.proseplow.settings.AndroidRuntimePermissionPlatform
import us.theworkmans.proseplow.settings.ManagedPermissionId
import us.theworkmans.proseplow.settings.PermissionsViewModel
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher

/**
 * End-to-end JVM tests of `.proseplow` encrypted backup export and restore through [AppLock] and
 * [SecurityViewModel] across both entry points:
 * - First-run set-up ("Restore from backup", `LockState.SetupRequired`), including `SETUP-10`
 *   refusal when `.enc` data already exists, `MakesWay` generation pausing, key rotation and
 *   fresh Keystore + P-256 inbox provisioning;
 * - Security Settings ("Export encrypted backup" and "Restore backup"), including mandatory
 *   current-passphrase proof (`PASS-12`) with shared wrong-attempt backoff, pending locked-wakeup
 *   drop-box ingestion before export, atomic rollback on failure, and DataKey + Keystore key
 *   rotation keeping the current phone's unlock passphrase.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AppLockBackupRestoreTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val scheduler = TestCoroutineScheduler()
    private val dispatcher = StandardTestDispatcher(scheduler)
    private val testMemoryKiB = 64

    @Before
    fun setMainDispatcher() = Dispatchers.setMain(dispatcher)

    @After
    fun resetMainDispatcher() = Dispatchers.resetMain()

    private class PhoneHarness(
        root: File,
        private val dispatcher: TestDispatcher,
        private val memoryKiB: Int,
        val termsVersion: Int = 1,
        private val customStretchBackupKey: ((ByteArray, ByteArray, Int, Int, Int, Int) -> ByteArray)? = null,
        private val customArchiveFactory: ((AppFiles) -> BackupArchive)? = null,
        private val customIoDispatcher: CoroutineDispatcher = dispatcher,
    ) {
        val files = AppFiles(File(root, "files").apply { mkdirs() }, File(root, "cache").apply { mkdirs() })
        val layout = DataLayout(files)
        val vault = SoftwareKeyVault()
        val clock = FakeClock()
        val screenWatch = FakeScreenOffWatch()
        val scheduleIndex = ArmedScheduleStore(layout.armedJobs)
        val stagingStore = ArmedJobStagingStore(layout.armedJobs, vault, scheduleIndex)
        val scheduledAlarms = LinkedHashMap<String, Long>()
        val alarmRegistrar = object : TimerAlarmRegistrar {
            override fun schedule(jobId: String, fireAtWallMillis: Long) {
                scheduledAlarms[jobId] = fireAtWallMillis
            }

            override fun cancel(jobId: String) {
                scheduledAlarms.remove(jobId)
            }
        }
        var biometric = BiometricStatus.AVAILABLE
        var promptCipher: Cipher? = null
        var processEndedCount = 0
        val standAsideEvents = ArrayList<String>()
        var standingAsideDepth = 0
        private var sessionSeq = 0

        val lock: AppLock<AppSession> = AppLock(
            manager = LockManager(
                store = LockConfigStore(files.lockConfig),
                vault = vault,
                clock = clock,
                iterations = 1_000,
                minIterations = 1,
                encryptedDataExists = files::encryptedDataExists,
                stretchBackupKey = customStretchBackupKey ?: Argon2id::derive,
                backupMemoryKiB = memoryKiB,
                minBackupMemoryKiB = memoryKiB,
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
                    ids = SequentialIds("p${++sessionSeq}-"),
                    lockedMessageLifetimeHours = copies.messageLifetimeHours,
                    lockedKeepModelMemory = copies.keepModelMemory,
                    lockedPinnedLifetimeHours = copies.pinnedLifetimeHours,
                    keyVault = vault,
                    armedScheduleStore = scheduleIndex,
                    armedJobStagingStore = stagingStore,
                    alarmRegistrar = alarmRegistrar,
                    wallClockMillis = clock::wallMillis,
                )
            },
            biometricStatus = { biometric },
            screenshots = ScreenshotAllowance(clock, screenWatch, dispatcher),
            mainDispatcher = dispatcher,
            ioDispatcher = customIoDispatcher,
            processEnder = ProcessEnder { processEndedCount++ },
            heavyWork = object : MakesWay {
                override fun standAside() {
                    standingAsideDepth++
                    standAsideEvents += "standAside"
                }

                override fun carryOn() {
                    standingAsideDepth--
                    standAsideEvents += "carryOn"
                }
            },
            termsVersion = termsVersion,
            onBeforeReset = {
                for (entry in scheduleIndex.read().entries) {
                    alarmRegistrar.cancel(entry.jobId)
                }
            },
            backupArchive = customArchiveFactory?.invoke(files) ?: BackupBundle(files, minMemoryKiB = memoryKiB),
            appVersionCode = 300L,
        ).also { created ->
            created.attach(
                BiometricLauncher { cipher, _ ->
                    promptCipher = cipher
                    true
                },
            )
        }
    }

    private fun TestScope.exportFromPhone(
        phone: PhoneHarness,
        passphrase: String,
        requireExportKey: Boolean,
    ): Pair<ByteArray, String?> {
        val session = (phone.lock.state.value as LockState.Unlocked<AppSession>).session
        val vm = SecurityViewModel(phone.lock, session, session, ioDispatcher = dispatcher)
        vm.onExportBackup()
        assertEquals(SecurityDialog.ExportBackupOptions(requireExportKey = true), vm.state.value.dialog)
        if (!requireExportKey) {
            vm.setExportRequireKey(false)
        }
        vm.continueExportBackup()
        assertEquals(SecurityDialog.Confirm(ProtectedAction.EXPORT_BACKUP), vm.state.value.dialog)

        vm.submitCurrentPassphrase(passphrase.toCharArray())
        runCurrent()

        val wordsPhrase: String? = if (requireExportKey) {
            val keyDialog = vm.state.value.dialog as SecurityDialog.ExportBackupKey
            val phrase = keyDialog.words.joinToString(" ")
            vm.chooseExportSaveLocation()
            phrase
        } else {
            null
        }
        assertTrue(vm.state.value.pendingSaveExportRequestId > 0)
        vm.onExportSaveLaunched()

        val savedBytes = ByteArrayOutputStream()
        vm.saveExportedBackupTo { savedBytes }
        runCurrent()
        assertTrue(vm.state.value.backupExported)
        assertTrue(
            "temporary export file in cacheDir must be deleted after saving",
            phone.files.cacheDir.listFiles().orEmpty().none { it.name.startsWith("backup-export-") },
        )
        return savedBytes.toByteArray() to wordsPhrase
    }

    @Test
    fun exportEnforcesPassphraseProofAndBackoffIngestsPendingInboxAndRestoresOnFirstRunSetup() = runTest(dispatcher) {
        val sourcePhone = PhoneHarness(temp.newFolder("phone-a"), dispatcher, testMemoryKiB)
        runCurrent()
        assertEquals(LockState.TermsRequired(beforeSetup = true), sourcePhone.lock.state.value)
        sourcePhone.lock.acceptTerms()
        assertEquals(LockState.SetupRequired, sourcePhone.lock.state.value)

        val passA = "source-alpha-passphrase"
        sourcePhone.lock.setUp(passA.toCharArray(), passA.toCharArray())
        runCurrent()
        val sessionA = (sourcePhone.lock.state.value as LockState.Unlocked<AppSession>).session

        // Customise lock preferences, Markdown notes, Brave key, an active timer, and drop a locked
        // wakeup result into pending-inbox/ to verify export ingests pending-inbox/ first!
        sourcePhone.lock.setLockTimeout(900)
        sourcePhone.lock.setFinishAnswerAfterLocking(false)
        sourcePhone.lock.setFingerprintPeriod(24 * 3600)
        sourcePhone.lock.setBackgroundMaintenance(false)
        sessionA.markdownVault.writeFile("journal.md", "Entry from phone A")
        sessionA.braveApiKeyStore.save("BSA_phone_a_token".toCharArray())
        val createdTimer = sessionA.timerStore.createFromUi(
            label = "PhoneATimer",
            durationSeconds = 3600L,
            prompt = "Check oven",
            modelId = ModelCatalog.QWEN35_0_8B.id,
            targetChatId = null,
            contextMode = LockedContextMode.STANDALONE,
        ) as TimerStore.CreateResult.Created

        val pubSpki = Base64.getDecoder().decode(sessionA.inboxPublicKeyBase64)
        val pendingInbox = PendingInboxStore(sourcePhone.layout.pendingInbox, DataLayout::pendingInboxPurpose)
        pendingInbox.sealWhileLocked(
            recipientPublicKeySpki = pubSpki,
            item = PendingInboxItem(
                itemId = "wakeup-1",
                jobId = "job-wakeup-1",
                targetChatId = "wakeup-chat-1",
                createsNewChat = true,
                modelId = ModelCatalog.QWEN35_0_8B.id,
                prompt = "Morning wakeup question",
                steps = listOf(
                    PendingTurnStep(
                        role = us.theworkmans.proseplow.core.chat.Role.ASSISTANT,
                        text = "Morning wakeup answer",
                        createdAtMillis = sourcePhone.clock.wallMillis(),
                        status = us.theworkmans.proseplow.core.chat.MessageStatus.COMPLETE,
                        finishReason = us.theworkmans.proseplow.core.engine.FinishReason.END_OF_TURN,
                    ),
                ),
                startedAtWallMillis = sourcePhone.clock.wallMillis() - 1_000L,
                completedAtWallMillis = sourcePhone.clock.wallMillis(),
            ),
        )
        assertTrue(pendingInbox.hasPendingItems())

        // Verify wrong passphrase during Export increments shared failure streak and triggers backoff!
        val vmA = SecurityViewModel(sourcePhone.lock, sessionA, sessionA, ioDispatcher = dispatcher)
        vmA.onExportBackup()
        vmA.continueExportBackup()
        repeat(5) {
            vmA.submitCurrentPassphrase("wrong-passphrase-guess".toCharArray())
            runCurrent()
            assertEquals(SecurityError.WRONG, vmA.state.value.error)
        }
        assertEquals(sourcePhone.clock.elapsed + 30_000L, sourcePhone.lock.unlockUi.value.retryAtElapsed)
        sourcePhone.clock.elapsed += 31_000L
        vmA.dismissDialog()

        val (bundleBytes, exportWords) = exportFromPhone(sourcePhone, passA, requireExportKey = true)
        assertNotNull(exportWords)
        assertFalse("export must ingest pending-inbox items into sessions first", pendingInbox.hasPendingItems())

        // Verify MakesWay stood aside and carried on in balanced pairs for every key derivation.
        assertEquals(0, sourcePhone.standingAsideDepth)
        assertTrue(sourcePhone.standAsideEvents.size >= 4)

        // First-run restore MUST be refused if .enc data already exists without lock.json (SETUP-10)!
        val dirtyPhoneRoot = temp.newFolder("phone-dirty")
        File(dirtyPhoneRoot, "files").mkdirs()
        File(dirtyPhoneRoot, "files/orphan.enc").writeBytes(ByteArray(40) { 1 })
        val dirtyPhone = PhoneHarness(dirtyPhoneRoot, dispatcher, testMemoryKiB)
        runCurrent()
        assertTrue("SETUP-10: existing .enc without lock.json enters Unrecoverable", dirtyPhone.lock.state.value is LockState.Unrecoverable)

        // Now restore on a clean brand-new phone B from First-Run Set-Up ("Restore from backup")!
        val targetPhone = PhoneHarness(temp.newFolder("phone-b"), dispatcher, testMemoryKiB)
        runCurrent()
        assertEquals(LockState.TermsRequired(beforeSetup = true), targetPhone.lock.state.value)
        targetPhone.lock.acceptTerms()
        assertEquals(LockState.SetupRequired, targetPhone.lock.state.value)

        // 1. Invalid non-backup file shows INVALID_FILE and creates no keys or files.
        targetPhone.lock.beginSetupRestore { ByteArrayInputStream("not a backup".toByteArray()) }
        runCurrent()
        assertEquals(BackupRestoreError.INVALID_FILE, targetPhone.lock.setupUi.value.restoreError)
        assertNull(targetPhone.lock.setupUi.value.restorePrompt)
        assertFalse(targetPhone.files.lockConfig.exists())
        assertTrue(targetPhone.vault.keys().isEmpty())

        // 2. Valid .proseplow file opens SetupRestorePrompt requiring the 10-word export key.
        targetPhone.lock.beginSetupRestore { ByteArrayInputStream(bundleBytes) }
        runCurrent()
        val prompt = targetPhone.lock.setupUi.value.restorePrompt
        assertNotNull(prompt)
        assertTrue(prompt!!.header.requiresExportKey)

        // 3. Mistyped 10-word export key fails fast before Argon2id without closing the prompt!
        targetPhone.lock.submitSetupRestore(passA.toCharArray(), "one two three".toCharArray())
        assertEquals(BackupRestoreError.EXPORT_KEY_WORD_COUNT, targetPhone.lock.setupUi.value.restorePrompt?.error)
        assertFalse(targetPhone.files.lockConfig.exists())

        // 4. Wrong backup passphrase fails authentication cleanly and keeps SetupRequired intact!
        targetPhone.lock.submitSetupRestore("wrong-passphrase-for-bundle".toCharArray(), exportWords!!.toCharArray())
        runCurrent()
        assertEquals(BackupRestoreError.WRONG_CREDENTIALS, targetPhone.lock.setupUi.value.restorePrompt?.error)
        assertEquals(LockState.SetupRequired, targetPhone.lock.state.value)
        assertFalse(targetPhone.files.lockConfig.exists())
        assertFalse(targetPhone.files.encryptedDataExists())

        // 5. Right backup passphrase + 10-word export key restores atomically into Unlocked!
        val passChars = passA.toCharArray()
        val keyChars = exportWords.toCharArray()
        targetPhone.lock.submitSetupRestore(passChars, keyChars)
        runCurrent()
        assertTrue("submitted credentials must be wiped", passChars.all { it == '\u0000' } && keyChars.all { it == '\u0000' })
        assertTrue(targetPhone.lock.state.value is LockState.Unlocked)
        assertTrue(targetPhone.lock.backupRestored.value)
        assertEquals(FingerprintOffer.FIRST_SETUP, targetPhone.lock.fingerprintOffer.value)
        assertEquals(0, targetPhone.standingAsideDepth)

        // Verify LockConfig policy settings, terms agreement, fresh binding key, fresh inbox key, and stores!
        val targetConfig = LockConfigStore(targetPhone.files.lockConfig).read()!!
        assertEquals(900, targetConfig.lockTimeoutSeconds)
        assertFalse(targetConfig.finishAnswerAfterLocking)
        assertEquals(24 * 3600, targetConfig.fingerprintPeriodSeconds)
        assertFalse(targetConfig.backgroundMaintenance)
        assertEquals(1, targetConfig.acceptedTermsVersion)
        assertNotNull(targetConfig.inboxPublicKey)
        assertNotEquals(sessionA.inboxPublicKeyBase64, targetConfig.inboxPublicKey)

        val sessionB = (targetPhone.lock.state.value as LockState.Unlocked<AppSession>).session
        assertEquals("Entry from phone A", sessionB.markdownVault.readFile("journal.md"))
        assertTrue(sessionB.braveApiKeyStore.hasKey.value)
        assertTrue("ingested wakeup chat must be present in restored chats", sessionB.chat.state.value.chats.any { it.title.contains("Morning wakeup") })
        assertTrue("unexpired timer must be re-armed on target phone", targetPhone.vault.hasJobKey(createdTimer.record.id))
        assertTrue(targetPhone.scheduledAlarms.containsKey(createdTimer.record.id))

        // Lock and unlock target phone with passA to verify the new hardware binding wrap works!
        targetPhone.lock.lock()
        runCurrent()
        targetPhone.lock.unlockWithPassphrase(passA.toCharArray())
        runCurrent()
        assertTrue(targetPhone.lock.state.value is LockState.Unlocked)
    }

    @Test
    fun restoreFromSecuritySettingsRotatesKeysKeepsCurrentPhonePassphraseAndRollsBackOnFailure() = runTest(dispatcher) {
        // Phone 1 exports a passphrase-only backup under pass1.
        val phone1 = PhoneHarness(temp.newFolder("settings-phone-1"), dispatcher, testMemoryKiB, termsVersion = 0)
        runCurrent()
        val pass1 = "first-device-passphrase"
        phone1.lock.setUp(pass1.toCharArray(), pass1.toCharArray())
        runCurrent()
        val s1 = (phone1.lock.state.value as LockState.Unlocked<AppSession>).session
        phone1.lock.setLockTimeout(0)
        s1.markdownVault.writeFile("from-phone-1.md", "Restored content from phone 1")
        val (bundleFromPhone1, nullWords) = exportFromPhone(phone1, pass1, requireExportKey = false)
        assertNull(nullWords)

        // Phone 2 is already set up with a DIFFERENT passphrase (pass2), fingerprint unlock enabled,
        // an armed timer key, and local notes of its own.
        val phone2 = PhoneHarness(temp.newFolder("settings-phone-2"), dispatcher, testMemoryKiB, termsVersion = 1)
        runCurrent()
        phone2.lock.acceptTerms()
        val pass2 = "second-device-own-passphrase"
        phone2.lock.setUp(pass2.toCharArray(), pass2.toCharArray())
        runCurrent()
        // Enrol biometric on phone 2 so we can verify old biometric keys are cleaned up on restore.
        phone2.lock.acceptFingerprintOffer()
        runCurrent()
        phone2.lock.onBiometricSucceeded(phone2.promptCipher)
        runCurrent()
        assertTrue(phone2.lock.status.value.biometricEnabled)

        val s2Before = (phone2.lock.state.value as LockState.Unlocked<AppSession>).session
        s2Before.markdownVault.writeFile("phone-2-local.md", "Local note on phone 2")
        val oldTimer = (s2Before.timerStore.createFromUi(
            label = "OldPhone2Timer",
            durationSeconds = 1800L,
            prompt = "Old timer on phone 2",
            modelId = ModelCatalog.QWEN35_0_8B.id,
            targetChatId = null,
            contextMode = LockedContextMode.STANDALONE,
        ) as TimerStore.CreateResult.Created).record
        assertTrue(phone2.vault.hasJobKey(oldTimer.id))
        val oldBindingGen = LockConfigStore(phone2.files.lockConfig).read()!!.passphrase.bindingGeneration
        val oldInboxPub = s2Before.inboxPublicKeyBase64

        val vm2 = SecurityViewModel(phone2.lock, s2Before, s2Before, ioDispatcher = dispatcher)

        // 1. Tapping "Restore backup" requires confirming phone 2's CURRENT passphrase first (PASS-12).
        vm2.onRestoreBackup()
        assertEquals(SecurityDialog.Confirm(ProtectedAction.RESTORE_BACKUP), vm2.state.value.dialog)
        vm2.submitCurrentPassphrase("wrong-current-pass".toCharArray())
        runCurrent()
        assertEquals(SecurityError.WRONG, vm2.state.value.error)
        assertEquals(0, vm2.state.value.pendingOpenRestoreRequestId)

        // 2. Confirming pass2 prepares the rotated key wrap and requests SAF OpenDocument.
        vm2.submitCurrentPassphrase(pass2.toCharArray())
        runCurrent()
        assertTrue(vm2.state.value.pendingOpenRestoreRequestId > 0)
        vm2.onRestorePickerLaunched()

        // 3. Selecting a corrupt file cancels the prepared ticket and leaves phone 2 untouched!
        vm2.onRestoreDocumentChosen { ByteArrayInputStream(ByteArray(50) { 0x77 }) }
        runCurrent()
        assertEquals(BackupRestoreError.INVALID_FILE, vm2.state.value.backupError)
        assertEquals("Local note on phone 2", s2Before.markdownVault.readFile("phone-2-local.md"))
        assertEquals(setOf(KeyId(KeyKind.BINDING, oldBindingGen), KeyId(KeyKind.BIOMETRIC, 2)), phone2.vault.keys())

        // 4. Start restore again, pick the valid bundle from phone 1, first try wrong backup passphrase,
        //    verify phone 2 is STILL untouched, then submit pass1 to complete the atomic swap!
        vm2.onRestoreBackup()
        vm2.submitCurrentPassphrase(pass2.toCharArray())
        runCurrent()
        vm2.onRestorePickerLaunched()
        vm2.onRestoreDocumentChosen { ByteArrayInputStream(bundleFromPhone1) }
        runCurrent()
        val credDialog = vm2.state.value.dialog as SecurityDialog.RestoreBackupCredentials
        assertFalse(credDialog.requiresExportKey)

        vm2.submitRestoreCredentials("wrong-phone1-passphrase".toCharArray(), null)
        runCurrent()
        assertEquals(
            BackupRestoreError.WRONG_CREDENTIALS,
            (vm2.state.value.dialog as SecurityDialog.RestoreBackupCredentials).restoreError,
        )
        assertEquals("Local note on phone 2", s2Before.markdownVault.readFile("phone-2-local.md"))
        assertTrue(phone2.vault.hasJobKey(oldTimer.id))

        // Now enter pass1 (the backup's passphrase):
        vm2.submitRestoreCredentials(pass1.toCharArray(), null)
        runCurrent()

        assertTrue(phone2.lock.backupRestored.value)
        val s2After = (phone2.lock.state.value as LockState.Unlocked<AppSession>).session
        assertNotEquals("old session must be closed and replaced by a new session", s2Before, s2After)
        assertEquals("Restored content from phone 1", s2After.markdownVault.readFile("from-phone-1.md"))
        assertNull("old local note on phone 2 must be replaced", s2After.markdownVault.readFile("phone-2-local.md"))

        // Old binding key, old biometric key, and old per-job timer key are all deleted!
        val updatedConfig = LockConfigStore(phone2.files.lockConfig).read()!!
        val newBindingGen = updatedConfig.passphrase.bindingGeneration
        assertTrue(newBindingGen > oldBindingGen)
        assertEquals(setOf(KeyId(KeyKind.BINDING, newBindingGen)), phone2.vault.keys())
        assertFalse(phone2.vault.hasJobKey(oldTimer.id))
        assertFalse(phone2.scheduledAlarms.containsKey(oldTimer.id))
        assertNull(updatedConfig.biometric)
        assertEquals("backup's lockTimeoutSeconds (0) was adopted", 0, updatedConfig.lockTimeoutSeconds)
        assertEquals("phone 2's terms agreement was preserved", 1, updatedConfig.acceptedTermsVersion)
        assertNotEquals("fresh P-256 inbox keypair provisioned", oldInboxPub, s2After.inboxPublicKeyBase64)

        // Most importantly: unlocking phone 2 still uses phone 2's current passphrase (pass2), NOT pass1!
        phone2.lock.lock()
        runCurrent()
        phone2.lock.unlockWithPassphrase(pass1.toCharArray())
        runCurrent()
        assertTrue(phone2.lock.state.value is LockState.Locked)
        phone2.lock.unlockWithPassphrase(pass2.toCharArray())
        runCurrent()
        assertTrue(phone2.lock.state.value is LockState.Unlocked)
    }

    @Test
    fun restoreFromSettingsInSessionViewModelStoreSurvivesViewModelClearanceAndTransitionsThroughStarting() = runTest(dispatcher) {
        val src = PhoneHarness(temp.newFolder("vmstore-src"), dispatcher, testMemoryKiB, termsVersion = 0)
        runCurrent()
        val srcPass = "source-vmstore-passphrase"
        src.lock.setUp(srcPass.toCharArray(), srcPass.toCharArray())
        runCurrent()
        val srcSession = (src.lock.state.value as LockState.Unlocked<AppSession>).session
        srcSession.markdownVault.writeFile("survived.md", "Restored despite viewModelStore.clear()!")
        val (bundleBytes, _) = exportFromPhone(src, srcPass, requireExportKey = false)

        val dst = PhoneHarness(temp.newFolder("vmstore-dst"), dispatcher, testMemoryKiB, termsVersion = 0)
        runCurrent()
        val dstPass = "target-vmstore-passphrase"
        dst.lock.setUp(dstPass.toCharArray(), dstPass.toCharArray())
        runCurrent()
        val oldSession = (dst.lock.state.value as LockState.Unlocked<AppSession>).session

        // Register SecurityViewModel inside oldSession.viewModelStore, matching real AppNavigation/MainActivity!
        var vmCleared = false
        var sentinelCleared = false
        val sentinelFactory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = when {
                SecurityViewModel::class.java.isAssignableFrom(modelClass) ->
                    SecurityViewModel(dst.lock, oldSession, oldSession, ioDispatcher = dispatcher).also {
                        it.addCloseable { vmCleared = true }
                    } as T
                else -> object : ViewModel() {
                    public override fun onCleared() {
                        sentinelCleared = true
                    }
                } as T
            }
        }
        val provider = ViewModelProvider(oldSession.viewModelStore, sentinelFactory)
        val vm = provider[SecurityViewModel::class.java]
        provider["sentinel", ViewModel::class.java]

        val observedStates = ArrayList<LockState<AppSession>>()
        val collector = backgroundScope.launch {
            dst.lock.state.collect { observedStates += it }
        }
        runCurrent()

        vm.onRestoreBackup()
        vm.submitCurrentPassphrase(dstPass.toCharArray())
        runCurrent()
        vm.onRestorePickerLaunched()
        vm.onRestoreDocumentChosen { ByteArrayInputStream(bundleBytes) }
        runCurrent()
        assertTrue(vm.state.value.dialog is SecurityDialog.RestoreBackupCredentials)

        vm.submitRestoreCredentials(srcPass.toCharArray(), null)
        runCurrent()
        collector.cancel()

        assertTrue("SecurityViewModel itself must have been cleared during leaveUnlocked", vmCleared)
        assertTrue("oldSession.viewModelStore.clear() must have fired during leaveUnlocked", sentinelCleared)
        assertTrue("AppLock must transition through Starting during settings restore swap", observedStates.any { it == LockState.Starting })
        val restoredSession = (dst.lock.state.value as LockState.Unlocked<AppSession>).session
        assertNotEquals(oldSession, restoredSession)
        assertEquals("Restored despite viewModelStore.clear()!", restoredSession.markdownVault.readFile("survived.md"))
        assertTrue(dst.lock.backupRestored.value)
    }

    @Test
    fun restoreOfDefaultSettingsBackupWithoutSettingsEncResetsTargetPhonesShortChatExpiry() = runTest(dispatcher) {
        // Source phone NEVER modifies settings (so files/settings.enc does not exist!) and has a 3-day-old chat.
        val src = PhoneHarness(temp.newFolder("defsettings-src"), dispatcher, testMemoryKiB, termsVersion = 0)
        runCurrent()
        val srcPass = "default-settings-passphrase"
        src.lock.setUp(srcPass.toCharArray(), srcPass.toCharArray())
        runCurrent()
        val srcSession = (src.lock.state.value as LockState.Unlocked<AppSession>).session
        assertFalse("source phone has no settings.enc on disk", src.layout.settings.exists())

        val threeDaysAgo = src.clock.wallMillis() - 3L * 24L * 3600_000L
        src.clock.wall = threeDaysAgo
        val openChatId = srcSession.chat.state.value.open.id
        assertTrue(srcSession.chat.send(openChatId, "Three-day-old important message"))
        srcSession.chat.stop(openChatId)
        srcSession.chat.flush()
        runCurrent()
        src.layout.sessions.listFiles().orEmpty().forEach { it.setLastModified(threeDaysAgo) }
        assertEquals(1, srcSession.chat.state.value.chats.size)
        src.clock.wall = threeDaysAgo + 3L * 24L * 3600_000L
        assertFalse("still no settings.enc on source phone", src.layout.settings.exists())
        val (bundleBytes, _) = exportFromPhone(src, srcPass, requireExportKey = false)

        // Target phone previously set Delete chats after = 1 hour, Keep pinned chats = 90 days,
        // Keep model memory = false, and had 2 failed passphrase attempts.
        val dst = PhoneHarness(temp.newFolder("defsettings-dst"), dispatcher, testMemoryKiB, termsVersion = 0)
        dst.clock.wall = src.clock.wall
        runCurrent()
        val dstPass = "target-short-expiry-passphrase"
        dst.lock.setUp(dstPass.toCharArray(), dstPass.toCharArray())
        runCurrent()
        val dstOldSession = (dst.lock.state.value as LockState.Unlocked<AppSession>).session
        val dstVm = SecurityViewModel(dst.lock, dstOldSession, dstOldSession, ioDispatcher = dispatcher)
        dstVm.selectMessageLifetime(1)
        dstVm.confirmMessageLifetime()
        dstVm.selectPinnedLifetime(90 * 24)
        dstVm.confirmPinnedLifetime()
        dstVm.setKeepModelMemory(false)
        runCurrent()
        assertEquals(1, LockConfigStore(dst.files.lockConfig).read()!!.messageLifetimeHours)

        // Record 2 wrong passphrase attempts before confirming properly.
        dstVm.onRestoreBackup()
        repeat(2) {
            dstVm.submitCurrentPassphrase("wrong-guess-pass".toCharArray())
            runCurrent()
        }
        dstVm.submitCurrentPassphrase(dstPass.toCharArray())
        runCurrent()
        dstVm.onRestorePickerLaunched()
        dstVm.onRestoreDocumentChosen { ByteArrayInputStream(bundleBytes) }
        runCurrent()
        dstVm.submitRestoreCredentials(srcPass.toCharArray(), null)
        runCurrent()

        val restoredConfig = LockConfigStore(dst.files.lockConfig).read()!!
        assertEquals("default 7-day (168h) lifetime must be restored when settings.enc is absent", 168, restoredConfig.messageLifetimeHours)
        assertEquals("default Until unpinned (0h) pinned lifetime must be restored", 0, restoredConfig.pinnedLifetimeHours)
        assertTrue("default keepModelMemory (true) must be restored", restoredConfig.keepModelMemory)
        assertEquals(0, restoredConfig.failedAttempts)

        val dstNewSession = (dst.lock.state.value as LockState.Unlocked<AppSession>).session
        assertEquals(
            "3-day-old chat MUST survive restore instead of being deleted by target phone's old 1-hour expiry!",
            1,
            dstNewSession.chat.state.value.chats.size,
        )
    }

    @Test
    fun exceptionSafetyAcrossInspectDeriveOomAndPartialFirstRunInstall() = runTest(dispatcher) {
        // Build a valid bundle first.
        val src = PhoneHarness(temp.newFolder("exc-src"), dispatcher, testMemoryKiB, termsVersion = 0)
        runCurrent()
        val srcPass = "exception-test-passphrase"
        src.lock.setUp(srcPass.toCharArray(), srcPass.toCharArray())
        runCurrent()
        val (bundleBytes, _) = exportFromPhone(src, srcPass, requireExportKey = false)

        // 1. inspectBackup catches unexpected RuntimeExceptions from buggy third-party DocumentsProviders.
        var stretchCalls = 0
        var failStretch = false
        val dst = PhoneHarness(
            root = temp.newFolder("exc-dst"),
            dispatcher = dispatcher,
            memoryKiB = testMemoryKiB,
            termsVersion = 0,
            customStretchBackupKey = { pw, salt, mem, iters, par, len ->
                stretchCalls++
                if (failStretch) throw IllegalStateException("Simulated native Argon2id OOM")
                Argon2id.derive(pw, salt, mem, iters, par, len)
            },
        )
        runCurrent()
        val inspectedRuntimeThrow = dst.lock.inspectBackup { throw UnsupportedOperationException("Provider crashed") }
        assertEquals(BackupInspection.IoFailed, inspectedRuntimeThrow)

        // 2. First-run submitSetupRestore handles Argon2id runtime/OOM failure cleanly inside dialog.
        dst.lock.beginSetupRestore { ByteArrayInputStream(bundleBytes) }
        runCurrent()
        failStretch = true
        dst.lock.submitSetupRestore(srcPass.toCharArray(), null)
        runCurrent()
        assertEquals(BackupRestoreError.IO_FAILED, dst.lock.setupUi.value.restorePrompt?.error)
        assertEquals(LockState.SetupRequired, dst.lock.state.value)
        failStretch = false
        dst.lock.cancelSetupRestore()

        // 3. Partial installStagedRestore failure during commitFirstRunRestore cleans partial .enc files
        //    so restart stays in clean SetupRequired (never Unrecoverable(CONFIG_MISSING))!
        val partialInstallPhone = PhoneHarness(
            root = temp.newFolder("exc-partial-first-run"),
            dispatcher = dispatcher,
            memoryKiB = testMemoryKiB,
            termsVersion = 0,
            customArchiveFactory = { appFiles ->
                val delegate = BackupBundle(appFiles, minMemoryKiB = testMemoryKiB)
                object : BackupArchive by delegate {
                    override fun installStagedRestore() {
                        File(appFiles.filesDir, "sessions").mkdirs()
                        File(appFiles.filesDir, "sessions/half-installed.enc").writeBytes(ByteArray(48) { 0x33 })
                        throw java.io.IOException("Disk full mid-rename")
                    }
                }
            },
        )
        runCurrent()
        partialInstallPhone.lock.beginSetupRestore { ByteArrayInputStream(bundleBytes) }
        runCurrent()
        partialInstallPhone.lock.submitSetupRestore(srcPass.toCharArray(), null)
        runCurrent()
        assertFalse("partial .enc file must be cleaned up on first-run install failure", partialInstallPhone.files.encryptedDataExists())
        assertFalse("lock.json must be removed on first-run install failure", partialInstallPhone.files.lockConfig.exists())

        // 4. In-settings restore pre-checks PassphraseRules.check (short / digits-only rejected without running Argon2id!)
        //    and catches Argon2id OOM without touching live session!
        dst.lock.setUp("target-live-passphrase".toCharArray(), "target-live-passphrase".toCharArray())
        runCurrent()
        val liveSession = (dst.lock.state.value as LockState.Unlocked<AppSession>).session
        liveSession.markdownVault.writeFile("keep.md", "Still alive")
        val vm = SecurityViewModel(dst.lock, liveSession, liveSession, ioDispatcher = dispatcher)
        vm.onRestoreBackup()
        vm.submitCurrentPassphrase("target-live-passphrase".toCharArray())
        runCurrent()
        vm.onRestoreDocumentChosen { ByteArrayInputStream(bundleBytes) }
        runCurrent()

        val callsBeforeShort = stretchCalls
        vm.submitRestoreCredentials("short".toCharArray(), null)
        runCurrent()
        assertEquals(callsBeforeShort, stretchCalls)
        assertEquals(BackupRestoreError.PASSPHRASE_TOO_SHORT, (vm.state.value.dialog as SecurityDialog.RestoreBackupCredentials).restoreError)

        vm.submitRestoreCredentials("123456789012".toCharArray(), null)
        runCurrent()
        assertEquals(callsBeforeShort, stretchCalls)
        assertEquals(BackupRestoreError.PASSPHRASE_DIGITS_ONLY, (vm.state.value.dialog as SecurityDialog.RestoreBackupCredentials).restoreError)

        failStretch = true
        vm.submitRestoreCredentials(srcPass.toCharArray(), null)
        runCurrent()
        assertEquals(BackupRestoreError.IO_FAILED, (vm.state.value.dialog as SecurityDialog.RestoreBackupCredentials).restoreError)
        assertEquals("Still alive", liveSession.markdownVault.readFile("keep.md"))

        // 5. Post-leaveUnlocked install failure transitions cleanly to LockState.Failed (never stuck on Starting!).
        val postSwapFailPhone = PhoneHarness(
            root = temp.newFolder("exc-post-swap"),
            dispatcher = dispatcher,
            memoryKiB = testMemoryKiB,
            termsVersion = 0,
            customArchiveFactory = { appFiles ->
                val delegate = BackupBundle(appFiles, minMemoryKiB = testMemoryKiB)
                object : BackupArchive by delegate {
                    override fun installStagedRestore() {
                        throw java.io.IOException("Simulated disk failure during atomic swap")
                    }
                }
            },
        )
        runCurrent()
        postSwapFailPhone.lock.setUp("post-swap-passphrase".toCharArray(), "post-swap-passphrase".toCharArray())
        runCurrent()
        val psSession = (postSwapFailPhone.lock.state.value as LockState.Unlocked<AppSession>).session
        val psVm = SecurityViewModel(postSwapFailPhone.lock, psSession, psSession, ioDispatcher = dispatcher)
        psVm.onRestoreBackup()
        psVm.submitCurrentPassphrase("post-swap-passphrase".toCharArray())
        runCurrent()
        psVm.onRestoreDocumentChosen { ByteArrayInputStream(bundleBytes) }
        runCurrent()
        psVm.submitRestoreCredentials(srcPass.toCharArray(), null)
        runCurrent()
        assertTrue("post-swap failure must enter LockState.Failed, never stay stuck on Starting", postSwapFailPhone.lock.state.value is LockState.Failed)
    }

    @Test
    fun safDocumentPickersSurviveSetupPostResetAndLockAfterImmediatelyExportAndRestore() = runTest(dispatcher) {
        // 5A. SetupScreen picker hold after Reset app data (everOpened == true): END-01 must NOT kill process while DocumentsUI is open!
        val phoneA = PhoneHarness(temp.newFolder("picker-phone-a"), dispatcher, testMemoryKiB, termsVersion = 0)
        val activityToken = Any()
        phoneA.lock.onActivityCreated(activityToken)
        phoneA.lock.onForeground(activityToken)
        runCurrent()
        val passA = "picker-source-passphrase"
        phoneA.lock.setUp(passA.toCharArray(), passA.toCharArray())
        runCurrent()
        val sessionA = (phoneA.lock.state.value as LockState.Unlocked<AppSession>).session
        sessionA.markdownVault.writeFile("immediate.md", "Exported under Lock after: Immediately!")

        // 5B. Set "Lock after: Immediately" (0s) and export a backup when CreateDocument puts MainActivity in onBackground()!
        phoneA.lock.setLockTimeout(0)
        runCurrent()
        val vmA = SecurityViewModel(phoneA.lock, sessionA, sessionA, ioDispatcher = dispatcher)
        vmA.onExportBackup()
        vmA.continueExportBackup()
        vmA.submitCurrentPassphrase(passA.toCharArray())
        runCurrent()
        val exportWords = (vmA.state.value.dialog as SecurityDialog.ExportBackupKey).words.joinToString(" ")
        vmA.chooseExportSaveLocation()
        assertNotNull(phoneA.lock.pendingExportSaveRequest.value)
        vmA.onExportSaveLaunched()

        // DocumentsUI opens -> MainActivity.onStop() -> LOCK-14 locks the app immediately!
        phoneA.lock.onBackground(activityToken)
        runCurrent()
        assertTrue("LOCK-14 must still lock immediately when DocumentsUI opens", phoneA.lock.state.value is LockState.Locked)
        assertEquals("END-01 must NOT kill process while CreateDocument hold is active", 0, phoneA.processEndedCount)

        // User taps Save in DocumentsUI while app is locked -> full ciphertext bundle is written (never 0 bytes)!
        val exportedOut = ByteArrayOutputStream()
        phoneA.lock.completeSaveExportedBackup { exportedOut }
        runCurrent()
        val bundleBytes = exportedOut.toByteArray()
        assertTrue("saved backup must be full non-empty ciphertext", bundleBytes.size > BackupHeader.SIZE)
        assertTrue(phoneA.lock.backupExportedToast.value)
        assertEquals("once CreateDocument finishes while still off screen and locked, END-01 ends process", 1, phoneA.processEndedCount)

        // Also test 5A: Reset phoneA (everOpened == true), advance to SetupRequired, open SetupScreen OpenDocument!
        phoneA.lock.onForeground(activityToken)
        phoneA.lock.reset()
        runCurrent()
        assertEquals(LockState.SetupRequired, phoneA.lock.state.value)
        phoneA.lock.requestOpenSetupRestoreDocument()
        assertTrue(phoneA.lock.pendingSetupRestoreOpenRequest.value > 0)
        phoneA.lock.onSetupRestorePickerLaunched()
        phoneA.lock.onBackground(activityToken)
        runCurrent()
        assertEquals("SetupScreen picker hold prevents END-01 while DocumentsUI is open after a reset", 1, phoneA.processEndedCount)
        phoneA.lock.onForeground(activityToken)
        phoneA.lock.onSetupRestoreDocumentChosen { ByteArrayInputStream(bundleBytes) }
        runCurrent()
        assertNotNull(phoneA.lock.setupUi.value.restorePrompt)
        phoneA.lock.cancelSetupRestore()

        // 5C. Target phone has "Lock after: Immediately" (0s) and runs "Restore backup" from Security Settings!
        val phoneB = PhoneHarness(temp.newFolder("picker-phone-b"), dispatcher, testMemoryKiB, termsVersion = 0)
        val tokenB = Any()
        phoneB.lock.onActivityCreated(tokenB)
        phoneB.lock.onForeground(tokenB)
        runCurrent()
        val passB = "picker-target-passphrase"
        phoneB.lock.setUp(passB.toCharArray(), passB.toCharArray())
        runCurrent()
        phoneB.lock.setLockTimeout(0)
        runCurrent()

        val sessionB1 = (phoneB.lock.state.value as LockState.Unlocked<AppSession>).session
        val vmB = SecurityViewModel(phoneB.lock, sessionB1, sessionB1, ioDispatcher = dispatcher)
        vmB.onRestoreBackup()
        vmB.submitCurrentPassphrase(passB.toCharArray())
        runCurrent()
        assertTrue(phoneB.lock.pendingSettingsRestoreOpenRequest.value > 0)
        phoneB.lock.onSettingsRestorePickerLaunched()

        // DocumentsUI opens -> MainActivity.onStop() -> LOCK-14 locks phone B immediately!
        phoneB.lock.onBackground(tokenB)
        runCurrent()
        assertTrue("LOCK-14 locks immediately when OpenDocument opens", phoneB.lock.state.value is LockState.Locked)
        assertEquals("picker hold prevents END-01 while OpenDocument is open", 0, phoneB.processEndedCount)

        // DocumentsUI returns chosen .proseplow URI and MainActivity comes back to foreground on LockScreen.
        phoneB.lock.onForeground(tokenB)
        phoneB.lock.onSettingsRestoreDocumentChosen { ByteArrayInputStream(bundleBytes) }
        runCurrent()
        assertNull("must not bypass lock screen while locked", phoneB.lock.settingsRestorePrompt.value)

        // User unlocks LockScreen with passB -> RestoreBackupDialog opens immediately upon unlock without re-opening DocumentsUI!
        phoneB.lock.unlockWithPassphrase(passB.toCharArray())
        runCurrent()
        assertTrue(phoneB.lock.state.value is LockState.Unlocked)
        val resumedPrompt = phoneB.lock.settingsRestorePrompt.value
        assertNotNull("RestoreBackupDialog must open automatically after unlocking from immediate-lock picker", resumedPrompt)
        assertTrue(resumedPrompt!!.header.requiresExportKey)

        // User submits Phone A's backup passphrase + 10-word export key -> atomic restore succeeds!
        phoneB.lock.submitSettingsRestore(passA.toCharArray(), exportWords.toCharArray())
        runCurrent()
        assertTrue(phoneB.lock.backupRestored.value)
        val sessionB2 = (phoneB.lock.state.value as LockState.Unlocked<AppSession>).session
        assertEquals("Exported under Lock after: Immediately!", sessionB2.markdownVault.readFile("immediate.md"))
    }

    @Test
    fun setupPickerRotationRecentsDestroyAndLauncherFailuresCleanUpHoldsAndFiles() = runTest(dispatcher) {
        val src = PhoneHarness(temp.newFolder("r2-lifecycle-src"), dispatcher, testMemoryKiB, termsVersion = 0)
        runCurrent()
        val srcPass = "r2-lifecycle-passphrase"
        src.lock.setUp(srcPass.toCharArray(), srcPass.toCharArray())
        runCurrent()
        val (bundleBytes, _) = exportFromPhone(src, srcPass, requireExportKey = false)

        // 1. Post-reset SetupScreen OpenDocument survives background Activity recreation (rotation in DocumentsUI)
        //    without releasing the picker hold or triggering END-01 prematurely!
        val phone = PhoneHarness(temp.newFolder("r2-lifecycle-dst"), dispatcher, testMemoryKiB, termsVersion = 0)
        val act1 = Any()
        phone.lock.onActivityCreated(act1)
        phone.lock.onForeground(act1)
        runCurrent()
        val phonePass = "r2-target-passphrase"
        phone.lock.setUp(phonePass.toCharArray(), phonePass.toCharArray())
        runCurrent()
        phone.lock.reset()
        runCurrent()
        assertEquals(LockState.SetupRequired, phone.lock.state.value)

        phone.lock.requestOpenSetupRestoreDocument()
        assertTrue(phone.lock.pendingSetupRestoreOpenRequest.value > 0)
        phone.lock.onSetupRestorePickerLaunched()
        phone.lock.onBackground(act1)
        runCurrent()
        // Android destroys the stopped MainActivity on rotation inside DocumentsUI (finished = false, wasOnScreen = false).
        phone.lock.onActivityDestroyed(finished = false, who = act1)
        runCurrent()
        assertEquals("background configuration change inside DocumentsUI must NOT trigger END-01!", 0, phone.processEndedCount)

        // Recreated MainActivity receives the chosen URI on return from DocumentsUI.
        val act2 = Any()
        phone.lock.onActivityCreated(act2)
        phone.lock.onForeground(act2)
        phone.lock.onSetupRestoreDocumentChosen { ByteArrayInputStream(bundleBytes) }
        runCurrent()
        assertNotNull("recreated MainActivity must open SetupRestorePrompt cleanly", phone.lock.setupUi.value.restorePrompt)
        phone.lock.cancelSetupRestore()

        // 2. Launcher failure on SetupScreen (ActivityNotFoundException) surfaces IO_FAILED and releases hold.
        phone.lock.requestOpenSetupRestoreDocument()
        phone.lock.onSetupRestorePickerLaunched()
        phone.lock.onSetupRestorePickerLaunchFailed()
        runCurrent()
        assertEquals(BackupRestoreError.IO_FAILED, phone.lock.setupUi.value.restoreError)

        // Set up phone again with "Lock after: Immediately" (0s) to test launcher failures and Recents task swipe!
        phone.lock.setUp(phonePass.toCharArray(), phonePass.toCharArray())
        runCurrent()
        phone.lock.setLockTimeout(0)
        runCurrent()
        val session = (phone.lock.state.value as LockState.Unlocked<AppSession>).session
        val vm = SecurityViewModel(phone.lock, session, session, ioDispatcher = dispatcher)

        // 3. Export CreateDocument launcher failure deletes temp file, releases hold, and surfaces IO_FAILED.
        vm.onExportBackup()
        vm.setExportRequireKey(false)
        vm.continueExportBackup()
        vm.submitCurrentPassphrase(phonePass.toCharArray())
        runCurrent()
        val reqId = phone.lock.pendingExportSaveRequest.value!!.id
        phone.lock.onExportSavePickerLaunched(reqId)
        phone.lock.onExportSavePickerLaunchFailed()
        runCurrent()
        assertEquals(BackupRestoreError.IO_FAILED, phone.lock.settingsBackupError.value)
        assertTrue(phone.files.cacheDir.listFiles().orEmpty().none { it.name.startsWith("backup-export-") })

        // 4. Settings Restore OpenDocument launcher failure cancels uncommitted Keystore key, releases hold, and surfaces IO_FAILED.
        val bindingGenBeforeFail = LockConfigStore(phone.files.lockConfig).read()!!.passphrase.bindingGeneration
        vm.onRestoreBackup()
        vm.submitCurrentPassphrase(phonePass.toCharArray())
        runCurrent()
        assertTrue("uncommitted binding key generation exists while restore picker is pending", phone.vault.keys().size > 1)
        phone.lock.onSettingsRestorePickerLaunched()
        phone.lock.onSettingsRestorePickerLaunchFailed()
        runCurrent()
        assertEquals(BackupRestoreError.IO_FAILED, phone.lock.settingsBackupError.value)
        assertEquals("uncommitted binding key generation must be deleted on picker launch failure", setOf(KeyId(KeyKind.BINDING, bindingGenBeforeFail)), phone.vault.keys())

        // 5. Swiping task from Recents (finished = true, activities == 0) while Export CreateDocument is open
        //    deletes pendingExportSaveFile, releases hold, and runs END-01!
        vm.onExportBackup()
        vm.setExportRequireKey(false)
        vm.continueExportBackup()
        vm.submitCurrentPassphrase(phonePass.toCharArray())
        runCurrent()
        val swipeExportReq = phone.lock.pendingExportSaveRequest.value!!
        phone.lock.onExportSavePickerLaunched(swipeExportReq.id)
        assertTrue(phone.files.cacheDir.listFiles().orEmpty().any { it.name.startsWith("backup-export-") })
        phone.lock.onBackground(act2)
        runCurrent()
        assertEquals(0, phone.processEndedCount)
        phone.lock.onActivityDestroyed(finished = true, who = act2)
        runCurrent()
        assertTrue("Recents swipe must delete temp export file", phone.files.cacheDir.listFiles().orEmpty().none { it.name.startsWith("backup-export-") })
        assertEquals("Recents swipe must release hold and end locked process once", 1, phone.processEndedCount)

        // 6. Swiping task from Recents while Settings Restore OpenDocument is open cancels prepared restore and runs END-01!
        val act3 = Any()
        phone.lock.onActivityCreated(act3)
        phone.lock.onForeground(act3)
        phone.lock.unlockWithPassphrase(phonePass.toCharArray())
        runCurrent()
        val session2 = (phone.lock.state.value as LockState.Unlocked<AppSession>).session
        val vm2 = SecurityViewModel(phone.lock, session2, session2, ioDispatcher = dispatcher)
        val genBeforeSwipe = LockConfigStore(phone.files.lockConfig).read()!!.passphrase.bindingGeneration
        vm2.onRestoreBackup()
        vm2.submitCurrentPassphrase(phonePass.toCharArray())
        runCurrent()
        phone.lock.onSettingsRestorePickerLaunched()
        phone.lock.onBackground(act3)
        runCurrent()
        assertEquals(1, phone.processEndedCount)
        phone.lock.onActivityDestroyed(finished = true, who = act3)
        runCurrent()
        assertEquals(setOf(KeyId(KeyKind.BINDING, genBeforeSwipe)), phone.vault.keys())
        assertEquals("Recents swipe during Settings Restore picker must release hold and end locked process", 2, phone.processEndedCount)
    }

    @Test
    fun immediateLockRestoreSuppressesBiometricHandlesMidStreamPassphraseUnlockAndPublishesStatusBeforeShow() = runTest(dispatcher) {
        // Source phone has distinct policy preferences so we can assert appLock.status on the very first unlocked frame!
        val src = PhoneHarness(temp.newFolder("r2-race-src"), dispatcher, testMemoryKiB, termsVersion = 0)
        runCurrent()
        val srcPass = "r2-race-source-passphrase"
        src.lock.setUp(srcPass.toCharArray(), srcPass.toCharArray())
        runCurrent()
        src.lock.setLockTimeout(900)
        src.lock.setFinishAnswerAfterLocking(false)
        src.lock.setBackgroundMaintenance(false)
        runCurrent()
        val srcSession = (src.lock.state.value as LockState.Unlocked<AppSession>).session
        srcSession.markdownVault.writeFile("streamed.md", "Restored after mid-stream unlock!")
        val (bundleBytes, _) = exportFromPhone(src, srcPass, requireExportKey = false)

        val ioExecutor = Executors.newFixedThreadPool(2) as java.util.concurrent.ThreadPoolExecutor
        try {
            val dst = PhoneHarness(
                root = temp.newFolder("r2-race-dst"),
                dispatcher = dispatcher,
                memoryKiB = testMemoryKiB,
                termsVersion = 0,
                customIoDispatcher = ioExecutor.asCoroutineDispatcher(),
            )
            val act = Any()
            dst.lock.onActivityCreated(act)
            dst.lock.onForeground(act)
            drainWithIoExecutor(ioExecutor)

            val dstPass = "r2-race-target-passphrase"
            dst.lock.setUp(dstPass.toCharArray(), dstPass.toCharArray())
            drainWithIoExecutor(ioExecutor)
            // Enrol fingerprint unlock and set "Lock after: Immediately" (0s)!
            assertNotNull(dst.lock.fingerprintOffer.value)
            dst.lock.acceptFingerprintOffer()
            drainWithIoExecutor(ioExecutor)
            assertNotNull(dst.promptCipher)
            dst.lock.onBiometricSucceeded(dst.promptCipher)
            drainWithIoExecutor(ioExecutor)
            assertTrue("fingerprint unlock is enabled before restore", dst.lock.status.value.biometricEnabled)
            dst.promptCipher = null
            dst.lock.setLockTimeout(0)
            drainWithIoExecutor(ioExecutor)

            val session1 = (dst.lock.state.value as LockState.Unlocked<AppSession>).session
            val vm1 = SecurityViewModel(dst.lock, session1, session1, ioDispatcher = dispatcher)
            vm1.onRestoreBackup()
            vm1.submitCurrentPassphrase(dstPass.toCharArray())
            drainWithIoExecutor(ioExecutor)
            assertTrue(dst.lock.pendingSettingsRestoreOpenRequest.value > 0)
            dst.lock.onSettingsRestorePickerLaunched()

            // DocumentsUI opens -> LOCK-14 locks immediately AND requires passphrase right away!
            dst.lock.onBackground(act)
            drainWithIoExecutor(ioExecutor)
            val lockedState = dst.lock.state.value as LockState.Locked
            assertTrue("fingerprintPeriodOver must be true immediately on lock for Settings Restore picker", dst.lock.status.value.fingerprintPeriodOver)
            dst.lock.onForeground(act)
            dst.lock.autoPromptBiometric(lockedState.generation)
            drainWithIoExecutor(ioExecutor)
            assertNull("autoPromptBiometric must NOT launch biometric prompt while Settings Restore is pending", dst.promptCipher)

            // Return a slow InputStream that pauses mid-stream after the 33-byte PPB header!
            val headerReadLatch = CountDownLatch(1)
            val finishStreamLatch = CountDownLatch(1)
            val slowStream = object : InputStream() {
                private val delegate = ByteArrayInputStream(bundleBytes)
                private var readSoFar = 0
                private var latched = false

                override fun read(): Int {
                    val b = delegate.read()
                    if (b >= 0) onBytes(1)
                    return b
                }

                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (!latched && readSoFar >= BackupHeader.SIZE) {
                        latched = true
                        headerReadLatch.countDown()
                        assertTrue(finishStreamLatch.await(5, TimeUnit.SECONDS))
                    }
                    val step = if (!latched) minOf(len, BackupHeader.SIZE - readSoFar) else len
                    val n = delegate.read(b, off, step)
                    if (n > 0) onBytes(n)
                    return n
                }

                private fun onBytes(n: Int) {
                    readSoFar += n
                    if (!latched && readSoFar >= BackupHeader.SIZE) {
                        latched = true
                        headerReadLatch.countDown()
                        assertTrue(finishStreamLatch.await(5, TimeUnit.SECONDS))
                    }
                }
            }

            dst.lock.onSettingsRestoreDocumentChosen { slowStream }
            runCurrent()
            assertTrue("inspectBackup must reach mid-stream copy", headerReadLatch.await(5, TimeUnit.SECONDS))

            // User unlocks with passphrase WHILE inspectBackup is still streaming on ioExecutor!
            dst.lock.unlockWithPassphrase(dstPass.toCharArray())
            awaitUnlockedWhileStreaming(dst)
            assertTrue("user unlocked while inspectBackup is still copying", dst.lock.state.value is LockState.Unlocked)
            assertNull("prompt not yet shown until inspectBackup finishes streaming", dst.lock.settingsRestorePrompt.value)

            // Now let inspectBackup finish copying -> SettingsRestorePrompt opens with prepared pendingRestore intact!
            finishStreamLatch.countDown()
            awaitCondition { runCurrent(); dst.lock.settingsRestorePrompt.value != null }
            assertNotNull(dst.lock.settingsRestorePrompt.value)

            // Observe appLock.status synchronously at the exact moment LockState.Unlocked is emitted by restore!
            var statusAtFirstRestoredFrame: SecurityStatus? = null
            var seenStarting = false
            val watcher = backgroundScope.launch {
                dst.lock.state.collect { st ->
                    if (st == LockState.Starting) seenStarting = true
                    if (seenStarting && st is LockState.Unlocked) {
                        statusAtFirstRestoredFrame = dst.lock.status.value
                    }
                }
            }
            runCurrent()

            dst.lock.submitSettingsRestore(srcPass.toCharArray(), null)
            awaitCondition { runCurrent(); seenStarting && dst.lock.state.value is LockState.Unlocked }
            watcher.cancel()

            val firstFrameStatus = statusAtFirstRestoredFrame
            assertNotNull("must capture SecurityStatus on the very first Unlocked emission", firstFrameStatus)
            assertEquals(900, firstFrameStatus!!.lockTimeoutSeconds)
            assertFalse(firstFrameStatus.finishAnswerAfterLocking)
            assertFalse(firstFrameStatus.backgroundMaintenance)
            assertFalse("restored session clears old phone biometric enrolment immediately", firstFrameStatus.biometricEnabled)

            val restoredSession = (dst.lock.state.value as LockState.Unlocked<AppSession>).session
            assertEquals("Restored after mid-stream unlock!", restoredSession.markdownVault.readFile("streamed.md"))
        } finally {
            ioExecutor.shutdownNow()
        }
    }

    @Test
    fun resetAndSettingsRestoreQuiesceWakeupRunnerBeforeCancellingAlarmsAndSyncRestoredExactAlarmSuppression() = runTest(dispatcher) {
        // Prepare two backups: one with exactAlarmsSuppressed = true and one with exactAlarmsSuppressed = false,
        // each carrying an unexpired timer and an enabled recurring schedule.
        val suppressedSrc = PhoneHarness(temp.newFolder("src-suppressed"), dispatcher, testMemoryKiB)
        runCurrent()
        suppressedSrc.lock.acceptTerms()
        val pass = "shared-restore-passphrase"
        suppressedSrc.lock.setUp(pass.toCharArray(), pass.toCharArray())
        runCurrent()
        val s1 = (suppressedSrc.lock.state.value as LockState.Unlocked<AppSession>).session
        s1.timerStore.createFromUi("T-Supp", 3600L, "Prompt T1", ModelCatalog.QWEN35_0_8B.id, null, LockedContextMode.STANDALONE)
        s1.scheduleStore.createFromUi("S-Supp", ScheduleCadence.Daily(8, 0), "Prompt S1", ModelCatalog.QWEN35_0_8B.id, null, LockedContextMode.STANDALONE)
        s1.settings.update(urgent = true) {
            it.withExactAlarmsSuppressed(true)
                .withNotificationsSuppressed(true)
                .withMicrophoneSuppressed(true)
        }
        runCurrent()
        val (suppressedBundle, _) = exportFromPhone(suppressedSrc, pass, requireExportKey = false)

        val allowedSrc = PhoneHarness(temp.newFolder("src-allowed"), dispatcher, testMemoryKiB)
        runCurrent()
        allowedSrc.lock.acceptTerms()
        allowedSrc.lock.setUp(pass.toCharArray(), pass.toCharArray())
        runCurrent()
        val s2 = (allowedSrc.lock.state.value as LockState.Unlocked<AppSession>).session
        s2.timerStore.createFromUi("T-Allow", 3600L, "Prompt T2", ModelCatalog.QWEN35_0_8B.id, null, LockedContextMode.STANDALONE)
        s2.scheduleStore.createFromUi("S-Allow", ScheduleCadence.Daily(9, 0), "Prompt S2", ModelCatalog.QWEN35_0_8B.id, null, LockedContextMode.STANDALONE)
        s2.settings.update(urgent = true) { it.withExactAlarmsSuppressed(false) }
        runCurrent()
        val (allowedBundle, _) = exportFromPhone(allowedSrc, pass, requireExportKey = false)

        // Destination Android 14 phone wiring AndroidRuntimePermissionPlatform + WakeupRunner + onBeforeReset / onAfterReset.
        val dstRoot = temp.newFolder("dst-phone")
        val files = AppFiles(File(dstRoot, "files").apply { mkdirs() }, File(dstRoot, "cache").apply { mkdirs() })
        val layout = DataLayout(files)
        val vault = SoftwareKeyVault()
        val clock = FakeClock()
        val scheduleIndex = ArmedScheduleStore(layout.armedJobs)
        val stagingStore = ArmedJobStagingStore(layout.armedJobs, vault, scheduleIndex)
        val liveSession = AtomicReference<AppSession?>(null)
        val events = ArrayList<String>()
        val scheduledExactFlags = ArrayList<Pair<String, Boolean>>()

        lateinit var permissionPlatform: AndroidRuntimePermissionPlatform
        val alarmRegistrar = object : TimerAlarmRegistrar {
            override fun canScheduleExactAlarms(): Boolean = permissionPlatform.allowsExactAlarms()
            override fun schedule(jobId: String, fireAtWallMillis: Long) {
                val exact = canScheduleExactAlarms()
                events += "schedule:$jobId:exact=$exact"
                scheduledExactFlags += jobId to exact
            }
            override fun cancel(jobId: String) {
                events += "cancel:$jobId"
            }
        }
        permissionPlatform = AndroidRuntimePermissionPlatform(
            sdkInt = 34,
            isOsGranted = { true },
            rescheduleActiveTimers = {
                val active = liveSession.get()
                active?.timerStore?.rescheduleAllAlarms()
                active?.scheduleStore?.rescheduleAllAlarms()
            },
        )
        val wakeupRunnerRef = AtomicReference<WakeupRunner?>(null)
        val dstLock = AppLock(
            manager = LockManager(
                store = LockConfigStore(files.lockConfig),
                vault = vault,
                clock = clock,
                iterations = 1_000,
                minIterations = 1,
                encryptedDataExists = files::encryptedDataExists,
                stretchBackupKey = Argon2id::derive,
                backupMemoryKiB = testMemoryKiB,
                minBackupMemoryKiB = testMemoryKiB,
                backupIterations = 2,
                backupParallelism = 1,
            ),
            files = files,
            clock = clock,
            openSession = { cipher, copies ->
                val openedRef = AtomicReference<AppSession?>(null)
                AppSession(
                    cipher = cipher,
                    layout = layout,
                    engine = FakeInferenceEngine(),
                    models = ModelCatalog.bundled,
                    mainDispatcher = dispatcher,
                    ioDispatcher = dispatcher,
                    clock = ChatClock { clock.wallMillis() },
                    ids = SequentialIds("dst-"),
                    lockedMessageLifetimeHours = copies.messageLifetimeHours,
                    lockedKeepModelMemory = copies.keepModelMemory,
                    lockedPinnedLifetimeHours = copies.pinnedLifetimeHours,
                    onClosing = { liveSession.compareAndSet(openedRef.get(), null) },
                    keyVault = vault,
                    armedScheduleStore = scheduleIndex,
                    armedJobStagingStore = stagingStore,
                    alarmRegistrar = alarmRegistrar,
                    wallClockMillis = clock::wallMillis,
                    onSettingsOpened = { loaded ->
                        events += "onSettingsOpened:exactSuppressed=${loaded.exactAlarmsSuppressed}"
                        PermissionsViewModel.syncPlatformOnSettingsOpened(permissionPlatform, loaded)
                    },
                ).also { session ->
                    openedRef.set(session)
                    liveSession.set(session)
                    PermissionsViewModel.migrateSessionPermissionsOnOpen(permissionPlatform, session.settings)
                }
            },
            biometricStatus = { BiometricStatus.NONE_ENROLLED },
            screenshots = ScreenshotAllowance(clock, FakeScreenOffWatch(), dispatcher),
            mainDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            termsVersion = 1,
            onBeforeReset = {
                events += "pauseWakeupRunner"
                wakeupRunnerRef.get()?.pauseAndAwaitIdle()
                // Prove WakeupRunner rejects incoming boot events while paused inside the critical section!
                var bootFinishedWhilePaused = false
                wakeupRunnerRef.get()?.rescheduleOnBoot { bootFinishedWhilePaused = true }
                assertTrue(bootFinishedWhilePaused)
                for (entry in scheduleIndex.read().entries) {
                    alarmRegistrar.cancel(entry.jobId)
                }
            },
            onAfterReset = {
                events += "resumeWakeupRunner"
                wakeupRunnerRef.get()?.resumeAfterReset()
            },
            backupArchive = BackupBundle(files, minMemoryKiB = testMemoryKiB),
            appVersionCode = 300L,
        )
        val runner = WakeupRunner(
            lockConfigStore = LockConfigStore(files.lockConfig),
            scheduleStore = scheduleIndex,
            stagingStore = stagingStore,
            pendingInboxStore = PendingInboxStore(layout.pendingInbox, DataLayout::pendingInboxPurpose),
            alarmRegistrar = alarmRegistrar,
            engine = FakeInferenceEngine(),
            availableModels = { ModelCatalog.bundled },
            clock = clock,
            trustedNowMillis = clock::wallMillis,
            liveSession = liveSession::get,
            awaitForegroundIdle = {},
            acquireProcessHold = dstLock::acquireBackgroundHold,
            onKeepAliveActive = {},
            onNotifyReady = {},
            mainDispatcher = dispatcher,
            ioDispatcher = dispatcher,
        )
        wakeupRunnerRef.set(runner)

        runCurrent()
        dstLock.acceptTerms()
        dstLock.setUp(pass.toCharArray(), pass.toCharArray())
        runCurrent()
        val initialSession = (dstLock.state.value as LockState.Unlocked<AppSession>).session
        val preExistingTimer = (initialSession.timerStore.createFromUi(
            "PreExisting",
            1800L,
            "Old timer",
            ModelCatalog.QWEN35_0_8B.id,
            null,
            LockedContextMode.STANDALONE,
        ) as TimerStore.CreateResult.Created).record
        assertTrue(permissionPlatform.allowsExactAlarms())

        // 1. Restore suppressedBundle (exactAlarmsSuppressed = true + legacy pre-33 notification/mic suppression)
        // over a session that had exactAlarmsSuppressed = false!
        events.clear()
        scheduledExactFlags.clear()
        assertTrue(dstLock.prepareRestoreFromSettings(pass.toCharArray()) is PassphraseCheck.Ok)
        dstLock.requestOpenSettingsRestoreDocument()
        dstLock.onSettingsRestorePickerLaunched()
        dstLock.onSettingsRestoreDocumentChosen { ByteArrayInputStream(suppressedBundle) }
        runCurrent()
        dstLock.submitSettingsRestore(pass.toCharArray(), null)
        runCurrent()

        val pauseIdx = events.indexOf("pauseWakeupRunner")
        val cancelIdx = events.indexOf("cancel:${preExistingTimer.id}")
        val settingsIdx = events.indexOf("onSettingsOpened:exactSuppressed=true")
        val resumeIdx = events.indexOf("resumeWakeupRunner")
        assertTrue("pauseAndAwaitIdle must precede alarm cancellation", pauseIdx in 0 until cancelIdx)
        assertTrue("alarm cancellation must precede restored session open", cancelIdx < settingsIdx)
        assertTrue("resumeAfterReset must run in finally after restore critical section", settingsIdx < resumeIdx)
        assertEquals("both restored schedule and timer registered", 2, scheduledExactFlags.size)
        assertTrue("zero transient exact registrations when restoring exactAlarmsSuppressed = true", scheduledExactFlags.all { !it.second })

        val restoredSuppressedSession = (dstLock.state.value as LockState.Unlocked<AppSession>).session
        assertFalse("API 34 startup migrated notificationsSuppressed immediately", permissionPlatform.allowsAppNotifications())
        assertFalse("API 34 startup migrated microphoneSuppressed immediately", permissionPlatform.allowsMicrophone())
        assertFalse(restoredSuppressedSession.notificationsSuppressed())
        assertFalse(restoredSuppressedSession.microphoneSuppressed())

        // 2. Restore allowedBundle (exactAlarmsSuppressed = false) over the session that had exactAlarmsSuppressed = true!
        events.clear()
        scheduledExactFlags.clear()
        assertTrue(dstLock.prepareRestoreFromSettings(pass.toCharArray()) is PassphraseCheck.Ok)
        dstLock.requestOpenSettingsRestoreDocument()
        dstLock.onSettingsRestorePickerLaunched()
        dstLock.onSettingsRestoreDocumentChosen { ByteArrayInputStream(allowedBundle) }
        runCurrent()
        dstLock.submitSettingsRestore(pass.toCharArray(), null)
        runCurrent()

        assertTrue(permissionPlatform.allowsExactAlarms())
        assertTrue("restoring exactAlarmsSuppressed = false upgrades restored alarms back to exact", scheduledExactFlags.isNotEmpty() && scheduledExactFlags.all { it.second })

        // 3. Reset app data -> pauses WakeupRunner first, cancels restored alarms, wipes files, and resumes WakeupRunner in finally!
        events.clear()
        dstLock.reset()
        runCurrent()
        val resetPauseIdx = events.indexOf("pauseWakeupRunner")
        val firstResetCancelIdx = events.indexOfFirst { it.startsWith("cancel:") }
        val resetResumeIdx = events.lastIndexOf("resumeWakeupRunner")
        assertTrue(resetPauseIdx in 0 until firstResetCancelIdx)
        assertTrue(firstResetCancelIdx < resetResumeIdx)
    }

    private fun TestScope.drainWithIoExecutor(ioExecutor: java.util.concurrent.ThreadPoolExecutor) {
        repeat(4) {
            awaitCondition {
                runCurrent()
                ioExecutor.activeCount == 0 && ioExecutor.queue.isEmpty()
            }
            Thread.sleep(2)
        }
        runCurrent()
    }

    private fun TestScope.awaitUnlockedWhileStreaming(phone: PhoneHarness) {
        awaitCondition {
            runCurrent()
            phone.lock.state.value is LockState.Unlocked && !phone.lock.unlockUi.value.busy
        }
    }

    private fun awaitCondition(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            if (condition()) return
            Thread.sleep(5)
        }
        assertTrue("Timed out waiting for asynchronous condition", condition())
    }
}
