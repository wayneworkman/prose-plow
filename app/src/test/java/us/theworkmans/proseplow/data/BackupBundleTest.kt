package us.theworkmans.proseplow.data

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import us.theworkmans.proseplow.AppSession
import us.theworkmans.proseplow.DataLayout
import us.theworkmans.proseplow.core.brave.BraveSafeSearch
import us.theworkmans.proseplow.core.brave.BraveSearchPreferences
import us.theworkmans.proseplow.core.chat.ChatSession
import us.theworkmans.proseplow.core.chat.Clock
import us.theworkmans.proseplow.core.chat.MessageLifetime
import us.theworkmans.proseplow.core.chat.PinnedChatLifetime
import us.theworkmans.proseplow.core.chat.SequentialIds
import us.theworkmans.proseplow.core.engine.FakeInferenceEngine
import us.theworkmans.proseplow.core.model.ModelCatalog
import us.theworkmans.proseplow.core.tools.ModelTools
import us.theworkmans.proseplow.core.tools.ScheduleCadence
import us.theworkmans.proseplow.core.web.WebFetchPreferences
import us.theworkmans.proseplow.core.wikipedia.CertificateInspector
import us.theworkmans.proseplow.core.wikipedia.WikipediaEndpoint
import us.theworkmans.proseplow.security.AppFiles
import us.theworkmans.proseplow.security.Argon2id
import us.theworkmans.proseplow.security.BackupHeader
import us.theworkmans.proseplow.security.BackupKeyDerivation
import us.theworkmans.proseplow.security.BackupPolicyMetadata
import us.theworkmans.proseplow.security.DataCrypto
import us.theworkmans.proseplow.security.DataKey
import us.theworkmans.proseplow.security.ExportKey
import us.theworkmans.proseplow.security.ExportKeyWords
import us.theworkmans.proseplow.security.InvalidBackupBundleException
import us.theworkmans.proseplow.security.KeyVault
import us.theworkmans.proseplow.security.SealedStream
import us.theworkmans.proseplow.security.SessionClose
import us.theworkmans.proseplow.security.SoftwareKeyVault
import us.theworkmans.proseplow.security.StreamSealer
import us.theworkmans.proseplow.security.UndecryptableException
import us.theworkmans.proseplow.security.wipe
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * Verifies `.proseplow` (`PPB` v1) portable encrypted backup export and atomic restore across
 * every store on `dev`, including 10-word export-key and passphrase-only modes, unexpired vs
 * past-due countdown timer re-provisioning, enabled vs paused recurring schedule re-provisioning,
 * session `lastModified` timestamp preservation, outer-header authentication, and adversarial /
 * malformed bundle rejection without touching existing live state.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BackupBundleTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val testMemoryKiB = 64

    private class RecordingAlarmRegistrar : TimerAlarmRegistrar {
        val scheduled = LinkedHashMap<String, Long>()
        val cancelled = ArrayList<String>()

        override fun schedule(jobId: String, fireAtWallMillis: Long) {
            scheduled[jobId] = fireAtWallMillis
        }

        override fun cancel(jobId: String) {
            scheduled.remove(jobId)
            cancelled += jobId
        }
    }

    private fun generateSelfSignedCertDer(cn: String = "CN=192.168.1.50"): ByteArray {
        val ksFile = File(temp.root, "cert-${System.nanoTime()}.p12")
        val javaHome = System.getProperty("java.home")
        val keytool = File(javaHome, "bin/keytool").takeIf { it.isFile }?.absolutePath ?: "keytool"
        val cmd = listOf(
            keytool, "-genkeypair", "-alias", "srv", "-keyalg", "EC", "-groupname", "secp256r1",
            "-sigalg", "SHA256withECDSA", "-storetype", "PKCS12",
            "-keystore", ksFile.absolutePath, "-storepass", "changeit", "-keypass", "changeit",
            "-dname", cn, "-startdate", "2026/01/01 00:00:00", "-validity", "3650",
            "-ext", "SAN=ip:192.168.1.50",
        )
        val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
        val output = proc.inputStream.bufferedReader().readText()
        assertEquals("keytool failed: $output", 0, proc.waitFor())
        val ks = KeyStore.getInstance("PKCS12")
        ksFile.inputStream().use { ks.load(it, "changeit".toCharArray()) }
        return (ks.getCertificate("srv") as X509Certificate).encoded
    }

    @Test
    fun backupBundlePathsAndPurposesAgreeWithDataLayout() {
        val files = AppFiles(temp.newFolder("files"), temp.newFolder("cache"))
        val layout = DataLayout(files)

        assertEquals(layout.settings.name, BackupBundle.FILE_SETTINGS)
        assertEquals(layout.sessionIndex.name, BackupBundle.FILE_SESSION_INDEX)
        assertEquals(layout.noteIndex.name, BackupBundle.FILE_NOTE_INDEX)
        assertEquals(layout.trustedCertificates.name, BackupBundle.FILE_TRUSTED_CERTS)
        assertEquals(layout.braveKey.name, BackupBundle.FILE_BRAVE_KEY)
        assertEquals(layout.timers.name, BackupBundle.FILE_TIMERS)
        assertEquals(layout.schedules.name, BackupBundle.FILE_SCHEDULES)
        assertEquals(layout.sessions.name, BackupBundle.DIR_SESSIONS)
        assertEquals(layout.pinnedSessions.name, BackupBundle.DIR_PINNED_SESSIONS)
        assertEquals(layout.notes.name, BackupBundle.DIR_NOTES)
        assertEquals(layout.armedJobs.name, BackupBundle.DIR_ARMED_JOBS)

        assertEquals(DataLayout.SETTINGS_PURPOSE, BackupBundle.PURPOSE_SETTINGS)
        assertEquals(DataLayout.SESSION_INDEX_PURPOSE, BackupBundle.PURPOSE_SESSION_INDEX)
        assertEquals(DataLayout.NOTE_INDEX_PURPOSE, BackupBundle.PURPOSE_NOTE_INDEX)
        assertEquals(DataLayout.TRUSTED_CERTIFICATES_PURPOSE, BackupBundle.PURPOSE_TRUSTED_CERTS)
        assertEquals(DataLayout.BRAVE_KEY_PURPOSE, BackupBundle.PURPOSE_BRAVE_KEY)
        assertEquals(DataLayout.TIMERS_PURPOSE, BackupBundle.PURPOSE_TIMERS)
        assertEquals(DataLayout.SCHEDULES_PURPOSE, BackupBundle.PURPOSE_SCHEDULES)
        assertEquals(DataLayout.sessionPurpose("abc_123"), BackupBundle.sessionPurpose("abc_123"))
        assertEquals(DataLayout.notePurpose("note_456"), BackupBundle.notePurpose("note_456"))
    }

    @Test
    fun fullRoundTripAcrossEveryStoreWithExportKeyAndPassphraseOnlyModes() = runTest {
        for (useExportKey in listOf(true, false)) {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val srcFiles = AppFiles(temp.newFolder("src-files-$useExportKey"), temp.newFolder("src-cache-$useExportKey"))
            val srcLayout = DataLayout(srcFiles)
            val srcDataKey = DataKey.generate(SecureRandom())
            val srcCrypto = DataCrypto(srcDataKey)
            val srcVault = SoftwareKeyVault()
            val srcScheduleStoreIndex = ArmedScheduleStore(srcLayout.armedJobs)
            val srcStaging = ArmedJobStagingStore(srcLayout.armedJobs, srcVault, srcScheduleStoreIndex)
            val srcAlarms = RecordingAlarmRegistrar()
            val chicago = ZoneId.of("America/Chicago")
            val exportTimeMillis = ZonedDateTime.of(2026, 7, 10, 9, 0, 0, 0, chicago).toInstant().toEpochMilli()
            var nowMillis = exportTimeMillis
            val ids = SequentialIds("s-")

            val srcSession = AppSession(
                cipher = srcCrypto,
                layout = srcLayout,
                engine = FakeInferenceEngine(),
                models = ModelCatalog.bundled,
                mainDispatcher = dispatcher,
                ioDispatcher = dispatcher,
                clock = Clock { nowMillis },
                ids = ids,
                keyVault = srcVault,
                armedScheduleStore = srcScheduleStoreIndex,
                armedJobStagingStore = srcStaging,
                alarmRegistrar = srcAlarms,
                wallClockMillis = { nowMillis },
                zoneProvider = { chicago },
            )
            val srcInboxPublicKey = srcSession.inboxPublicKeyBase64

            // 1. Populate settings.enc across models, tools, endpoints, Brave/WebFetch prefs, lifetimes and permissions.
            val qwenId = ModelCatalog.QWEN35_0_8B.id
            val customWiki = (WikipediaEndpoint.parse("https://192.168.1.50:8443") as WikipediaEndpoint.Parsed.Valid).endpoint
            srcSession.settings.update(urgent = true) { current ->
                current
                    .withSystemPrompt(qwenId, "Always reply in crisp British English.")
                    .withTemperature(qwenId, 0.35f)
                    .withMaxNewTokens(qwenId, 512)
                    .withContextTokens(qwenId, 8192)
                    .copy(
                        modelTools = mapOf(
                            qwenId to ModelTools(
                                markdownFiles = true,
                                wikipedia = true,
                                calculator = true,
                                braveSearch = true,
                                webFetch = true,
                                timers = true,
                                schedules = true,
                            ),
                        ),
                        wikipediaEndpoint = customWiki,
                        wikipediaEmail = "owner@example.com",
                        wikipediaEmailHistory = listOf("owner@example.com"),
                        wikipediaAllowWhileLocked = true,
                        braveSearch = BraveSearchPreferences(
                            defaultCount = 10,
                            safeSearch = BraveSafeSearch.STRICT,
                            allowWhileLocked = true,
                        ),
                        webFetch = WebFetchPreferences(
                            allowedDomains = listOf("docs.example.com"),
                            blockPrivateAddresses = true,
                            allowWhileLocked = true,
                        ),
                        notificationsAsked = true,
                        exactAlarmsSuppressed = true,
                        messageLifetime = MessageLifetime.THIRTY_DAYS,
                        pinnedChatLifetime = PinnedChatLifetime.NINETY_DAYS,
                        keepModelMemory = false,
                    )
                    .withPermissionLastUsed(AppSettings.PERMISSION_NOTIFICATIONS, exportTimeMillis - 5_000L)
            }

            // 2. Populate unpinned and pinned chats with distinct first-message timestamps and drafts.
            val unpinnedStartMillis = exportTimeMillis - 3L * 24L * 3600_000L
            val pinnedStartMillis = exportTimeMillis - 10L * 24L * 3600_000L
            val sessionStore = SessionStore(
                sessions = SealedDirectory(srcLayout.sessions, DataLayout::sessionPurpose, srcCrypto, srcLayout.kept, "session"),
                indexFile = SealedFile(srcLayout.sessionIndex, DataLayout.SESSION_INDEX_PURPOSE, srcCrypto, srcLayout.kept, "session-index"),
                memory = srcSession.memoryFiles,
                pinnedSessions = SealedDirectory(srcLayout.pinnedSessions, DataLayout::sessionPurpose, srcCrypto, srcLayout.kept, "session"),
            )
            val unpinnedChat = ChatSession(
                id = "chat-unpinned",
                createdAtMillis = unpinnedStartMillis,
                updatedAtMillis = exportTimeMillis - 60_000L,
                modelId = qwenId,
            ).withUserMessage("Hello from unpinned chat", Clock { unpinnedStartMillis }, ids)
                .withDraft("Draft waiting in unpinned chat")
            val pinnedChat = ChatSession(
                id = "chat-pinned",
                createdAtMillis = pinnedStartMillis,
                updatedAtMillis = exportTimeMillis - 30_000L,
                modelId = qwenId,
                pinned = true,
            ).withUserMessage("Important pinned note", Clock { pinnedStartMillis }, ids)
            sessionStore.save(unpinnedChat)
            sessionStore.save(pinnedChat)
            sessionStore.saveIndex(
                SessionIndex(
                    activeId = unpinnedChat.id,
                    sessions = listOf(pinnedChat.summary(), unpinnedChat.summary()),
                ),
            )
            val expectedUnpinnedMtime = File(srcLayout.sessions, "chat-unpinned.enc").lastModified()
            val expectedPinnedMtime = File(srcLayout.pinnedSessions, "chat-pinned.enc").lastModified()
            assertTrue(expectedUnpinnedMtime >= unpinnedStartMillis)
            assertTrue(expectedPinnedMtime >= pinnedStartMillis)

            // 3. Populate Markdown files and an empty folder.
            srcSession.markdownVault.createDirectory("projects/empty-sub")
            srcSession.markdownVault.writeFile("projects/plan.md", "# Backup Plan\nAll notes encrypted.")

            // 4. Populate trusted-certs.enc with real self-signed leaf certificates for custom LAN
            //    MediaWiki (192.168.1.50:8443) and an allowed Web fetch domain (docs.example.com:443).
            val certDer = generateSelfSignedCertDer()
            val trustedCert = CertificateInspector.fromDer("192.168.1.50", 8443, exportTimeMillis, certDer)
            val webTrustedCert = CertificateInspector.fromDer("docs.example.com", 443, exportTimeMillis, certDer)
            srcSession.trustedCertificateStore.trust(trustedCert)
            srcSession.trustedCertificateStore.trust(webTrustedCert)

            // 5. Populate brave-key.enc.
            val apiToken = "BSA_test_secret_token_12345".toCharArray()
            srcSession.braveApiKeyStore.save(apiToken)

            // 6. Populate timers.enc with ONE unexpired timer (fires at T + 2 hours) AND ONE timer
            //    that will become past-due before the restore happens (fires at T + 5 minutes).
            val futureTimerCreated = srcSession.timerStore.createFromUi(
                label = "FutureTea",
                durationSeconds = 2 * 3600L,
                prompt = "Remind me to steep tea",
                modelId = qwenId,
                targetChatId = unpinnedChat.id,
                contextMode = LockedContextMode.RECENT_CONTEXT,
            ) as TimerStore.CreateResult.Created
            val soonExpiredTimerCreated = srcSession.timerStore.createFromUi(
                label = "SoonPastDue",
                durationSeconds = 5 * 60L,
                prompt = "Stale timer that passed while phone was off",
                modelId = qwenId,
                targetChatId = null,
                contextMode = LockedContextMode.STANDALONE,
            ) as TimerStore.CreateResult.Created

            // 7. Populate schedules.enc with ONE enabled schedule and ONE paused schedule.
            val enabledSchedule = (srcSession.scheduleStore.createFromUi(
                label = "MorningBrief",
                cadence = ScheduleCadence.Daily(8, 30),
                prompt = "Give morning summary",
                modelId = qwenId,
                targetChatId = pinnedChat.id,
                contextMode = LockedContextMode.RECENT_CONTEXT,
            ) as ScheduleStore.SaveResult.Saved).record
            val pausedSchedule = (srcSession.scheduleStore.createFromUi(
                label = "PausedWeekly",
                cadence = ScheduleCadence.Weekly(setOf(1, 5), 17, 0),
                prompt = "Friday wrap-up",
                modelId = qwenId,
                targetChatId = null,
                contextMode = LockedContextMode.STANDALONE,
            ) as ScheduleStore.SaveResult.Saved).record
            srcSession.scheduleStore.setEnabled(pausedSchedule.id, false)

            // 8. Also plant files in model-memory/ and kept/ to verify they are excluded from export.
            srcLayout.modelMemory.mkdirs()
            File(srcLayout.modelMemory, "${unpinnedChat.id}.enc").writeBytes(ByteArray(128) { 0x42 })
            srcLayout.kept.mkdirs()
            File(srcLayout.kept, "settings.deadbeef01234567.enc").writeBytes(ByteArray(64) { 0x24 })

            runCurrent()
            srcSession.prepareForBackupExport()
            runCurrent()

            // Export the .proseplow bundle.
            val passphrase = "source-phone-passphrase"
            val exportKey = if (useExportKey) ExportKey.generate(SecureRandom()) else null
            val header = BackupHeader.create(
                requiresExportKey = useExportKey,
                memoryKiB = testMemoryKiB,
                iterations = 2,
                parallelism = 1,
                minMemoryKiB = testMemoryKiB,
            )
            val policyMeta = BackupPolicyMetadata(
                lockTimeoutSeconds = 300,
                finishAnswerAfterLocking = false,
                fingerprintPeriodSeconds = 8 * 3600,
                backgroundMaintenance = false,
                exportedAtWallMillis = exportTimeMillis,
                appVersionCode = 300L,
            )
            val exportBundleKey = BackupKeyDerivation.deriveBundleKey(
                header = header,
                passphrase = passphrase.toCharArray(),
                exportKeyRaw = exportKey?.rawBytes,
                minMemoryKiB = testMemoryKiB,
            )
            val exportBundleCrypto = DataCrypto(exportBundleKey)
            val srcArchive = BackupBundle(srcFiles, minMemoryKiB = testMemoryKiB)
            val bundleOut = ByteArrayOutputStream()
            srcArchive.export(bundleOut, header, policyMeta, srcCrypto, exportBundleCrypto)
            exportBundleCrypto.destroy()
            srcSession.close(SessionClose.IMMEDIATE)
            srcCrypto.destroy()

            val bundleBytes = bundleOut.toByteArray()
            assertTrue(bundleBytes.size > BackupHeader.SIZE + SealedStream.HEADER_SIZE)
            // Verify nothing plaintext leaked into the raw bundle bytes.
            val rawAscii = String(bundleBytes, Charsets.ISO_8859_1)
            assertFalse(rawAscii.contains("Always reply in crisp British English"))
            assertFalse(rawAscii.contains("BSA_test_secret_token_12345"))
            assertFalse(rawAscii.contains("Backup Plan"))
            assertFalse(rawAscii.contains("Hello from unpinned chat"))

            // Advance wall clock by 20 minutes before restoring on a brand-new phone:
            // - soonExpiredTimerCreated (5 min) is now past-due and MUST be dropped!
            // - futureTimerCreated (2 hours) is still 100 minutes in the future and MUST be re-staged!
            val restoreTimeMillis = exportTimeMillis + 20 * 60_000L

            val dstFiles = AppFiles(temp.newFolder("dst-files-$useExportKey"), temp.newFolder("dst-cache-$useExportKey"))
            val dstLayout = DataLayout(dstFiles)
            val dstArchive = BackupBundle(dstFiles, minMemoryKiB = testMemoryKiB)
            val dstVault = SoftwareKeyVault()
            val dstScheduleIndex = ArmedScheduleStore(dstLayout.armedJobs)
            val dstStaging = ArmedJobStagingStore(dstLayout.armedJobs, dstVault, dstScheduleIndex)
            val dstAlarms = RecordingAlarmRegistrar()

            val peekedHeader = BackupHeader.readAndValidate(ByteArrayInputStream(bundleBytes), minMemoryKiB = testMemoryKiB)
            assertEquals(useExportKey, peekedHeader.requiresExportKey)
            assertEquals(header, peekedHeader)

            val parsedExportKey = exportKey?.let {
                (ExportKey.parse(it.phrase.toCharArray()) as ExportKey.ParseResult.Valid).rawBytes
            }
            val restoreBundleKey = BackupKeyDerivation.deriveBundleKey(
                header = peekedHeader,
                passphrase = passphrase.toCharArray(),
                exportKeyRaw = parsedExportKey,
                minMemoryKiB = testMemoryKiB,
            )
            parsedExportKey?.fill(0)
            exportKey?.wipeRaw()

            val rotatedDstDataKey = DataKey.generate(SecureRandom())
            assertFalse("restored device must use a brand-new DataKey", MessageDigestEquals(srcDataKey, rotatedDstDataKey))
            val dstCrypto = DataCrypto(rotatedDstDataKey)
            val restoreBundleCrypto = DataCrypto(restoreBundleKey)

            val restoredMeta = dstArchive.stageRestore(
                input = ByteArrayInputStream(bundleBytes),
                expectedHeader = peekedHeader,
                bundleCipher = restoreBundleCrypto,
                stagedCipher = dstCrypto,
                nowWallMillis = restoreTimeMillis,
            )
            restoreBundleCrypto.destroy()
            assertEquals(policyMeta, restoredMeta)

            // Before installStagedRestore(), encryptedDataExists() must still be false!
            assertFalse("uncommitted staging directory must not count as committed .enc data", dstFiles.encryptedDataExists())

            dstArchive.installStagedRestore()
            assertTrue(dstFiles.encryptedDataExists())
            assertFalse("model-memory must not be copied from backup", dstLayout.modelMemory.exists())
            assertFalse("kept copies must not be copied from backup", dstLayout.kept.exists())

            // Verify session file lastModified timestamps were preserved for locked expiry!
            assertEquals(expectedUnpinnedMtime, File(dstLayout.sessions, "chat-unpinned.enc").lastModified())
            assertEquals(expectedPinnedMtime, File(dstLayout.pinnedSessions, "chat-pinned.enc").lastModified())

            // Open AppSession on the target phone with rotatedDstDataKey and brand-new KeyVault.
            val dstSession = AppSession(
                cipher = dstCrypto,
                layout = dstLayout,
                engine = FakeInferenceEngine(),
                models = ModelCatalog.bundled,
                mainDispatcher = dispatcher,
                ioDispatcher = dispatcher,
                clock = Clock { restoreTimeMillis },
                ids = SequentialIds("d-"),
                keyVault = dstVault,
                armedScheduleStore = dstScheduleIndex,
                armedJobStagingStore = dstStaging,
                alarmRegistrar = dstAlarms,
                wallClockMillis = { restoreTimeMillis },
                zoneProvider = { chicago },
            )
            runCurrent()

            // Fresh NIST P-256 inbox keypair was generated on the target device!
            assertTrue(dstLayout.inboxPrivateKey.isFile)
            assertNotEquals(srcInboxPublicKey, dstSession.inboxPublicKeyBase64)

            // Verify settings round-tripped completely.
            val restoredSettings = dstSession.settings.settings.value
            assertEquals("Always reply in crisp British English.", restoredSettings.systemPrompt(qwenId))
            assertEquals(0.35f, restoredSettings.sampling(ModelCatalog.QWEN35_0_8B).temperature, 0.0001f)
            assertEquals(8192, restoredSettings.contextTokens(qwenId))
            assertTrue(restoredSettings.tools(qwenId).allEnabled())
            assertEquals("https://192.168.1.50:8443", restoredSettings.wikipediaEndpoint.baseUrl)
            assertEquals("owner@example.com", restoredSettings.wikipediaEmail)
            assertTrue(restoredSettings.wikipediaAllowWhileLocked)
            assertEquals(10, restoredSettings.braveSearch.defaultCount)
            assertEquals(BraveSafeSearch.STRICT, restoredSettings.braveSearch.safeSearch)
            assertTrue(restoredSettings.braveSearch.allowWhileLocked)
            assertEquals(listOf("docs.example.com"), restoredSettings.webFetch.allowedDomains)
            assertTrue(restoredSettings.webFetch.allowWhileLocked)
            assertTrue(restoredSettings.exactAlarmsSuppressed)
            assertEquals(MessageLifetime.THIRTY_DAYS, restoredSettings.messageLifetime)
            assertEquals(PinnedChatLifetime.NINETY_DAYS, restoredSettings.pinnedChatLifetime)
            assertFalse(restoredSettings.keepModelMemory)

            // Verify unpinned and pinned chats and drafts round-tripped.
            val dstSessionStore = SessionStore(
                sessions = SealedDirectory(dstLayout.sessions, DataLayout::sessionPurpose, dstCrypto, dstLayout.kept, "session"),
                indexFile = SealedFile(dstLayout.sessionIndex, DataLayout.SESSION_INDEX_PURPOSE, dstCrypto, dstLayout.kept, "session-index"),
                memory = dstSession.memoryFiles,
                pinnedSessions = SealedDirectory(dstLayout.pinnedSessions, DataLayout::sessionPurpose, dstCrypto, dstLayout.kept, "session"),
            )
            val loadedUnpinned = (dstSessionStore.load("chat-unpinned") as SessionStore.Loaded.Readable).session
            assertEquals("Hello from unpinned chat", loadedUnpinned.messages.single().text)
            assertEquals("Draft waiting in unpinned chat", loadedUnpinned.draft)
            assertFalse(loadedUnpinned.pinned)

            val loadedPinned = (dstSessionStore.load("chat-pinned") as SessionStore.Loaded.Readable).session
            assertEquals("Important pinned note", loadedPinned.messages.single().text)
            assertTrue(loadedPinned.pinned)

            // Verify Markdown files and empty directory round-tripped.
            assertEquals("# Backup Plan\nAll notes encrypted.", dstSession.markdownVault.readFile("projects/plan.md"))
            val rootListing = dstSession.markdownVault.browse("projects")
            assertTrue(rootListing.subdirectories.any { it.path == "projects/empty-sub" })

            // Verify pinned TLS certificates round-tripped.
            val restoredCerts = dstSession.trustedCertificateStore.certificates.value
            assertEquals(2, restoredCerts.size)
            val restoredLanCert = restoredCerts.single { it.host == "192.168.1.50" }
            assertEquals(8443, restoredLanCert.port)
            assertEquals(trustedCert.details.sha256Fingerprint, restoredLanCert.details.sha256Fingerprint)
            assertEquals(443, restoredCerts.single { it.host == "docs.example.com" }.port)

            // Verify Brave API key round-tripped in zeroable store.
            assertTrue(dstSession.braveApiKeyStore.hasKey.value)
            var readToken = ""
            dstSession.braveApiKeyStore.useKey { bytes -> readToken = String(bytes, Charsets.UTF_8) }
            assertEquals("BSA_test_secret_token_12345", readToken)

            // Verify countdown timers: unexpired future timer SURVIVED & was re-provisioned with a
            // fresh Keystore job key and OS alarm, while past-due timer was DROPPED!
            val survivingTimers = dstSession.timerStore.timers.value
            assertEquals(listOf(futureTimerCreated.record.id), survivingTimers.map { it.id })
            assertFalse(survivingTimers.any { it.id == soonExpiredTimerCreated.record.id })
            assertTrue("restored unexpired timer must have a fresh Keystore job key", dstVault.hasJobKey(futureTimerCreated.record.id))
            assertFalse("past-due timer must not have a Keystore job key", dstVault.hasJobKey(soonExpiredTimerCreated.record.id))
            assertTrue("restored unexpired timer must have staged bundle", dstStaging.jobFile(futureTimerCreated.record.id).isFile)
            assertTrue("restored unexpired timer must register OS alarm", dstAlarms.scheduled.containsKey(futureTimerCreated.record.id))
            assertFalse("restored marker file must be cleaned up after re-staging", dstStaging.restoredTimersMarkerFile().exists())
            val restagedTimerBundle = dstStaging.peekArmedBundle(futureTimerCreated.record.id)
            assertNotNull(restagedTimerBundle)
            assertEquals(1, restagedTimerBundle!!.stagedHistory.size)
            assertTrue(restagedTimerBundle.wikipediaEnabled)
            assertEquals(1, restagedTimerBundle.wikipediaPinnedCertDersBase64.size)
            assertTrue(restagedTimerBundle.braveSearchEnabled)
            assertEquals("BSA_test_secret_token_12345", String(restagedTimerBundle.braveApiKeyBytes!!, Charsets.UTF_8))
            assertTrue(restagedTimerBundle.webFetchEnabled)
            assertEquals(listOf("docs.example.com"), restagedTimerBundle.webFetchPreferences.allowedDomains)
            assertEquals(listOf("docs.example.com"), restagedTimerBundle.webFetchPinnedCerts.map { it.host })
            restagedTimerBundle.wipeSecrets()

            // Verify recurring schedules: enabled schedule was re-staged with a fresh Keystore job
            // key, locked tool flags, pinned cert DERs, API key and OS alarm; paused schedule remained paused without key/alarm!
            val restoredSchedules = dstSession.scheduleStore.schedules.value
            assertEquals(2, restoredSchedules.size)
            val restoredEnabled = restoredSchedules.single { it.id == enabledSchedule.id }
            val restoredPaused = restoredSchedules.single { it.id == pausedSchedule.id }
            assertTrue(restoredEnabled.enabled)
            assertFalse(restoredPaused.enabled)
            assertTrue("enabled schedule must have a fresh Keystore job key", dstVault.hasJobKey(enabledSchedule.id))
            assertFalse("paused schedule must not have a Keystore job key", dstVault.hasJobKey(pausedSchedule.id))
            assertTrue("enabled schedule must register OS alarm", dstAlarms.scheduled.containsKey(enabledSchedule.id))
            assertFalse("paused schedule must not register OS alarm", dstAlarms.scheduled.containsKey(pausedSchedule.id))
            val restagedSchedBundle = dstStaging.peekArmedBundle(enabledSchedule.id)
            assertNotNull(restagedSchedBundle)
            assertTrue(restagedSchedBundle!!.wikipediaEnabled)
            assertEquals(1, restagedSchedBundle.wikipediaPinnedCertDersBase64.size)
            assertTrue(restagedSchedBundle.braveSearchEnabled)
            assertEquals("BSA_test_secret_token_12345", String(restagedSchedBundle.braveApiKeyBytes!!, Charsets.UTF_8))
            assertTrue(restagedSchedBundle.webFetchEnabled)
            assertEquals(listOf("docs.example.com"), restagedSchedBundle.webFetchPreferences.allowedDomains)
            assertEquals(listOf("docs.example.com"), restagedSchedBundle.webFetchPinnedCerts.map { it.host })
            restagedSchedBundle.wipeSecrets()

            dstSession.close(SessionClose.IMMEDIATE)
            dstCrypto.destroy()
        }
    }

    @Test
    fun tamperWrongCredentialsExcessiveKdfAndTruncatedBundlesFailLeavingLiveFilesUntouched() {
        val srcFiles = AppFiles(temp.newFolder("tamper-src"), temp.newFolder("tamper-src-cache"))
        val srcCrypto = DataCrypto(DataKey.generate(SecureRandom()))
        writeAtomicallyFile(File(srcFiles.filesDir, BackupBundle.FILE_SETTINGS), srcCrypto.seal(BackupBundle.PURPOSE_SETTINGS, "{\"schemaVersion\":1,\"settings\":{}}".toByteArray()))

        val passphrase = "correct-backup-passphrase"
        val exportKey = ExportKey.generate(SecureRandom())
        val header = BackupHeader.create(
            requiresExportKey = true,
            memoryKiB = testMemoryKiB,
            iterations = 2,
            parallelism = 1,
            minMemoryKiB = testMemoryKiB,
        )
        val meta = BackupPolicyMetadata(exportedAtWallMillis = 1_760_000_000_000L, appVersionCode = 100L)
        val bundleKey = BackupKeyDerivation.deriveBundleKey(header, passphrase.toCharArray(), exportKey.rawBytes, testMemoryKiB)
        val bundleCrypto = DataCrypto(bundleKey)
        val archive = BackupBundle(srcFiles, minMemoryKiB = testMemoryKiB)
        val out = ByteArrayOutputStream()
        archive.export(out, header, meta, srcCrypto, bundleCrypto)
        bundleCrypto.destroy()
        srcCrypto.destroy()
        val validBundle = out.toByteArray()

        // Target phone already has live data that MUST survive every failed restore attempt!
        val dstFiles = AppFiles(temp.newFolder("tamper-dst"), temp.newFolder("tamper-dst-cache"))
        val liveKey = DataKey.generate(SecureRandom())
        val liveCrypto = DataCrypto(liveKey)
        val liveSettingsPlain = "{\"schemaVersion\":1,\"settings\":{\"notificationsAsked\":true}}".toByteArray()
        val liveSettingsFile = File(dstFiles.filesDir, BackupBundle.FILE_SETTINGS)
        writeAtomicallyFile(liveSettingsFile, liveCrypto.seal(BackupBundle.PURPOSE_SETTINGS, liveSettingsPlain))
        val originalSettingsBytes = liveSettingsFile.readBytes()
        val dstArchive = BackupBundle(dstFiles, minMemoryKiB = testMemoryKiB)

        fun assertRestoreFailsAndLeavesLiveUntouched(
            bytes: ByteArray,
            tryPassphrase: String = passphrase,
            tryExportKeyRaw: ByteArray? = exportKey.rawBytes,
        ) {
            val h = BackupHeader.readAndValidate(ByteArrayInputStream(bytes), minMemoryKiB = testMemoryKiB)
            val k = BackupKeyDerivation.deriveBundleKey(h, tryPassphrase.toCharArray(), tryExportKeyRaw, testMemoryKiB)
            val bc = DataCrypto(k)
            val sc = DataCrypto(DataKey.generate(SecureRandom()))
            try {
                assertThrows(Exception::class.java) {
                    dstArchive.stageRestore(ByteArrayInputStream(bytes), h, bc, sc, 1_760_000_000_000L)
                }
            } finally {
                bc.destroy()
                sc.destroy()
            }
            assertArrayEquals("live settings file must be byte-for-byte untouched", originalSettingsBytes, liveSettingsFile.readBytes())
            assertFalse("staging directory must be cleaned up on failure", File(dstFiles.filesDir, BackupBundle.STAGING_DIR_NAME).exists())
        }

        // 1. Wrong passphrase.
        assertRestoreFailsAndLeavesLiveUntouched(validBundle, tryPassphrase = "wrong-backup-passphrase")

        // 2. Wrong 10-word export key that STILL has a valid 2-bit checksum.
        val otherValidKey = ExportKey.generate(SecureRandom())
        assertRestoreFailsAndLeavesLiveUntouched(validBundle, tryExportKeyRaw = otherValidKey.rawBytes)
        otherValidKey.wipeRaw()

        // 3. Bit flip in outer 33-byte header:
        //    - magic / version / flags rejected by BackupHeader.readAndValidate;
        //    - valid-range change to iterations, memoryKiB or salt rejected by HKDF->GCM tag!
        for (badMagicOffset in 0..3) {
            val mutated = validBundle.copyOf().also { it[badMagicOffset] = (it[badMagicOffset].toInt() xor 0x01).toByte() }
            assertThrows(InvalidBackupBundleException::class.java) {
                BackupHeader.readAndValidate(ByteArrayInputStream(mutated), minMemoryKiB = testMemoryKiB)
            }
        }
        val badFlags = validBundle.copyOf().also { it[4] = 0x02 }
        assertThrows(InvalidBackupBundleException::class.java) {
            BackupHeader.readAndValidate(ByteArrayInputStream(badFlags), minMemoryKiB = testMemoryKiB)
        }
        // Valid-range change to iterations (2 -> 3) in outer header changes HKDF info + Argon2id -> GCM tag fails!
        val tamperedIterations = validBundle.copyOf().also { ByteBuffer.wrap(it, 9, 4).putInt(3) }
        assertRestoreFailsAndLeavesLiveUntouched(tamperedIterations)

        // Valid-range change to memoryKiB (64 -> 128) in outer header -> GCM tag fails!
        val tamperedMemory = validBundle.copyOf().also { ByteBuffer.wrap(it, 5, 4).putInt(128) }
        assertRestoreFailsAndLeavesLiveUntouched(tamperedMemory)

        // Bit flip in salt byte -> GCM tag fails!
        val tamperedSalt = validBundle.copyOf().also { it[25] = (it[25].toInt() xor 0x80).toByte() }
        assertRestoreFailsAndLeavesLiveUntouched(tamperedSalt)

        // 4. Excessive memoryKiB DoS header (> 512 MiB) rejected before any allocation!
        val dosHeader = validBundle.copyOf().also { ByteBuffer.wrap(it, 5, 4).putInt(Argon2id.MAX_MEMORY_KIB + 4) }
        assertThrows(InvalidBackupBundleException::class.java) {
            BackupHeader.readAndValidate(ByteArrayInputStream(dosHeader), minMemoryKiB = testMemoryKiB)
        }

        // 5. Corrupted chunk ciphertext / tag byte.
        val tamperedCiphertext = validBundle.copyOf().also { it[it.size - 5] = (it[it.size - 5].toInt() xor 0x01).toByte() }
        assertRestoreFailsAndLeavesLiveUntouched(tamperedCiphertext)

        // 6. Truncated streams.
        assertThrows(InvalidBackupBundleException::class.java) {
            BackupHeader.readAndValidate(ByteArrayInputStream(validBundle.copyOf(12)), minMemoryKiB = testMemoryKiB)
        }
        assertRestoreFailsAndLeavesLiveUntouched(validBundle.copyOf(BackupHeader.SIZE + 10))
        assertRestoreFailsAndLeavesLiveUntouched(validBundle.copyOf(validBundle.size - 8))

        exportKey.wipeRaw()
        liveCrypto.destroy()
    }

    @Test
    fun malformedInnerRecordsAndDamagedSourceFilesAreRefused() {
        val files = AppFiles(temp.newFolder("inner-records"), temp.newFolder("inner-cache"))
        val archive = BackupBundle(files, minMemoryKiB = testMemoryKiB)
        val passphrase = "valid-test-passphrase"

        fun buildCustomInnerBundle(rawInnerPlaintext: ByteArray): Pair<BackupHeader, ByteArray> {
            val header = BackupHeader.create(
                requiresExportKey = false,
                memoryKiB = testMemoryKiB,
                iterations = 1,
                parallelism = 1,
                minMemoryKiB = testMemoryKiB,
            )
            val key = BackupKeyDerivation.deriveBundleKey(header, passphrase.toCharArray(), null, testMemoryKiB)
            val crypto = DataCrypto(key)
            val sealer = StreamSealer(crypto, BackupKeyDerivation.STREAM_PURPOSE, 1_760_000_000_000L)
            val plain = ByteBuffer.allocateDirect(rawInnerPlaintext.size)
            plain.put(rawInnerPlaintext)
            plain.flip()
            val sealed = ByteBuffer.allocateDirect(rawInnerPlaintext.size + SealedStream.CHUNK_OVERHEAD)
            sealer.seal(plain, last = true, sealed = sealed)
            plain.wipe()
            sealed.flip()
            val out = ByteArrayOutputStream()
            out.write(header.bytes())
            out.write(sealer.header.bytes())
            val chunkBytes = ByteArray(sealed.remaining())
            sealed.get(chunkBytes)
            out.write(chunkBytes)
            crypto.destroy()
            return header to out.toByteArray()
        }

        fun assertCustomInnerRejected(rawInnerPlaintext: ByteArray) {
            val (header, bundle) = buildCustomInnerBundle(rawInnerPlaintext)
            val key = BackupKeyDerivation.deriveBundleKey(header, passphrase.toCharArray(), null, testMemoryKiB)
            val bc = DataCrypto(key)
            val sc = DataCrypto(DataKey.generate(SecureRandom()))
            try {
                assertThrows(InvalidBackupBundleException::class.java) {
                    archive.stageRestore(ByteArrayInputStream(bundle), header, bc, sc, 1_760_000_000_000L)
                }
            } finally {
                bc.destroy()
                sc.destroy()
            }
            assertFalse(File(files.filesDir, BackupBundle.STAGING_DIR_NAME).exists())
        }

        val validMetaRecord = ByteArrayOutputStream().apply {
            write(byteArrayOf('P'.code.toByte(), 'P'.code.toByte(), 'R'.code.toByte(), 0x01))
            write(0x01) // TYPE_METADATA
            write(byteArrayOf(0, 0)) // idLen = 0
            write(ByteBuffer.allocate(8).putLong(1_760_000_000_000L).array())
            write(ByteBuffer.allocate(4).putInt(32).array())
            val meta = ByteArray(32)
            ByteBuffer.wrap(meta, 0, 4).putInt(60)
            meta[4] = 1
            ByteBuffer.wrap(meta, 5, 4).putInt(3600)
            meta[9] = 1
            ByteBuffer.wrap(meta, 16, 8).putLong(1_760_000_000_000L)
            ByteBuffer.wrap(meta, 24, 8).putLong(1L)
            write(meta)
        }.toByteArray()

        // Missing trailing END record.
        assertCustomInnerRejected(validMetaRecord)

        // Unknown record type 0x7E.
        val unknownType = ByteArrayOutputStream().apply {
            write(validMetaRecord)
            write(0x7E)
            write(byteArrayOf(0, 0))
            write(ByteArray(8))
            write(ByteArray(4))
        }.toByteArray()
        assertCustomInnerRejected(unknownType)

        // Duplicate singleton settings record (0x02 twice).
        val duplicateSettings = ByteArrayOutputStream().apply {
            write(validMetaRecord)
            repeat(2) {
                write(0x02)
                write(byteArrayOf(0, 0))
                write(ByteArray(8))
                write(ByteBuffer.allocate(4).putInt(2).array())
                write(byteArrayOf('{'.code.toByte(), '}'.code.toByte()))
            }
        }.toByteArray()
        assertCustomInnerRejected(duplicateSettings)

        // Invalid path-traversal chat id ("../bad").
        val badIdBytes = "../bad".toByteArray(Charsets.UTF_8)
        val traversalId = ByteArrayOutputStream().apply {
            write(validMetaRecord)
            write(0x04) // TYPE_SESSION
            write(byteArrayOf(0, badIdBytes.size.toByte()))
            write(badIdBytes)
            write(ByteArray(8))
            write(ByteBuffer.allocate(4).putInt(2).array())
            write(byteArrayOf('{'.code.toByte(), '}'.code.toByte()))
        }.toByteArray()
        assertCustomInnerRejected(traversalId)

        // Trailing garbage byte after END record.
        val trailingAfterEnd = ByteArrayOutputStream().apply {
            write(validMetaRecord)
            write(0xFF) // TYPE_END
            write(byteArrayOf(0, 0))
            write(ByteArray(8))
            write(ByteArray(4))
            write(0x00) // extra byte!
        }.toByteArray()
        assertCustomInnerRejected(trailingAfterEnd)

        // Damaged / tampered .enc file on the source disk is refused during export!
        val damagedSrc = AppFiles(temp.newFolder("damaged-src"), temp.newFolder("damaged-cache"))
        File(damagedSrc.filesDir, BackupBundle.FILE_SETTINGS).writeBytes(ByteArray(64) { 0x11 })
        val liveCrypto = DataCrypto(DataKey.generate(SecureRandom()))
        val header = BackupHeader.create(false, memoryKiB = testMemoryKiB, iterations = 1, parallelism = 1, minMemoryKiB = testMemoryKiB)
        val bundleCrypto = DataCrypto(BackupKeyDerivation.deriveBundleKey(header, passphrase.toCharArray(), null, testMemoryKiB))
        try {
            assertThrows(UndecryptableException::class.java) {
                BackupBundle(damagedSrc, minMemoryKiB = testMemoryKiB).export(
                    ByteArrayOutputStream(),
                    header,
                    BackupPolicyMetadata(exportedAtWallMillis = 1_760_000_000_000L),
                    liveCrypto,
                    bundleCrypto,
                )
            }
        } finally {
            liveCrypto.destroy()
            bundleCrypto.destroy()
        }
    }

    @Test
    fun multiChunkPayloadsRoundTripAt4MiBBoundariesAndBeyond8MiB() {
        val chunk = SealedStream.CHUNK_SIZE // 4,194,304 bytes
        val passphrase = "multi-chunk-backup-passphrase"
        // Fixed overhead of PPR v1 stream with metadata + 1 session ("bigchat" = 7B id) + END record:
        // 4 (preamble) + (15 + 32) (metadata) + (15 + 7 + payloadLen) (session) + 15 (END) = 88 + payloadLen.
        val fixedInnerOverhead = 88
        val payloadLengths = listOf(
            chunk - fixedInnerOverhead,     // Exact 4 MiB single-chunk boundary
            chunk - fixedInnerOverhead + 1, // Exact 4 MiB + 1 two-chunk boundary
            2 * chunk + 321_987,            // > 8 MiB three-chunk stream
        )

        for ((caseIdx, targetPayloadLen) in payloadLengths.withIndex()) {
            val srcFiles = AppFiles(temp.newFolder("mc-src-$caseIdx"), temp.newFolder("mc-src-cache-$caseIdx"))
            val dstFiles = AppFiles(temp.newFolder("mc-dst-$caseIdx"), temp.newFolder("mc-dst-cache-$caseIdx"))
            val srcCrypto = DataCrypto(DataKey.generate(SecureRandom()))
            val dstCrypto = DataCrypto(DataKey.generate(SecureRandom()))

            val expectedPayload = ByteArray(targetPayloadLen) { idx ->
                ((idx * 31 + caseIdx * 17 + (idx ushr 11)) and 0x7f).coerceAtLeast(0x20).toByte()
            }
            val srcSessionFile = File(File(srcFiles.filesDir, BackupBundle.DIR_SESSIONS), "bigchat.enc")
            writeAtomicallyFile(srcSessionFile, srcCrypto.seal(BackupBundle.sessionPurpose("bigchat"), expectedPayload))

            val header = BackupHeader.create(
                requiresExportKey = false,
                memoryKiB = testMemoryKiB,
                iterations = 1,
                parallelism = 1,
                minMemoryKiB = testMemoryKiB,
            )
            val meta = BackupPolicyMetadata(exportedAtWallMillis = 1_760_000_000_000L + caseIdx)
            val exportKey = BackupKeyDerivation.deriveBundleKey(header, passphrase.toCharArray(), null, testMemoryKiB)
            val exportBundleCrypto = DataCrypto(exportKey)
            val bundleOut = ByteArrayOutputStream()
            BackupBundle(srcFiles, minMemoryKiB = testMemoryKiB).export(bundleOut, header, meta, srcCrypto, exportBundleCrypto)
            exportBundleCrypto.destroy()
            srcCrypto.destroy()

            val bundleBytes = bundleOut.toByteArray()
            val restoreKey = BackupKeyDerivation.deriveBundleKey(header, passphrase.toCharArray(), null, testMemoryKiB)
            val restoreBundleCrypto = DataCrypto(restoreKey)
            val dstArchive = BackupBundle(dstFiles, minMemoryKiB = testMemoryKiB)
            val restoredMeta = dstArchive.stageRestore(
                input = ByteArrayInputStream(bundleBytes),
                expectedHeader = header,
                bundleCipher = restoreBundleCrypto,
                stagedCipher = dstCrypto,
                nowWallMillis = 1_760_000_000_000L,
            )
            restoreBundleCrypto.destroy()
            assertEquals(meta, restoredMeta)
            dstArchive.installStagedRestore()

            val restoredFile = File(File(dstFiles.filesDir, BackupBundle.DIR_SESSIONS), "bigchat.enc")
            val restoredPlain = dstCrypto.open(BackupBundle.sessionPurpose("bigchat"), restoredFile.readBytes())
            assertArrayEquals("case $caseIdx (payloadLen=$targetPayloadLen) must round-trip byte-for-byte", expectedPayload, restoredPlain)
            dstCrypto.destroy()
        }
    }

    @Test
    fun exportDeduplicatesLeftoverDuplicateSessionAcrossPinnedAndUnpinnedPreferringPinned() {
        val srcFiles = AppFiles(temp.newFolder("dup-src"), temp.newFolder("dup-src-cache"))
        val dstFiles = AppFiles(temp.newFolder("dup-dst"), temp.newFolder("dup-dst-cache"))
        val srcCrypto = DataCrypto(DataKey.generate(SecureRandom()))
        val dstCrypto = DataCrypto(DataKey.generate(SecureRandom()))
        val id = "shared-chat-id"
        val purpose = BackupBundle.sessionPurpose(id)
        val pinnedPlain = "{\"schemaVersion\":1,\"session\":{\"id\":\"$id\",\"title\":\"PinnedWinner\"}}".toByteArray()
        val unpinnedPlain = "{\"schemaVersion\":1,\"session\":{\"id\":\"$id\",\"title\":\"StaleUnpinned\"}}".toByteArray()

        writeAtomicallyFile(File(File(srcFiles.filesDir, BackupBundle.DIR_PINNED_SESSIONS), "$id.enc"), srcCrypto.seal(purpose, pinnedPlain))
        writeAtomicallyFile(File(File(srcFiles.filesDir, BackupBundle.DIR_SESSIONS), "$id.enc"), srcCrypto.seal(purpose, unpinnedPlain))

        val passphrase = "dedup-session-passphrase"
        val header = BackupHeader.create(false, memoryKiB = testMemoryKiB, iterations = 1, parallelism = 1, minMemoryKiB = testMemoryKiB)
        val meta = BackupPolicyMetadata(exportedAtWallMillis = 1_760_000_000_000L)
        val exportBundleCrypto = DataCrypto(BackupKeyDerivation.deriveBundleKey(header, passphrase.toCharArray(), null, testMemoryKiB))
        val out = ByteArrayOutputStream()
        BackupBundle(srcFiles, minMemoryKiB = testMemoryKiB).export(out, header, meta, srcCrypto, exportBundleCrypto)
        exportBundleCrypto.destroy()
        srcCrypto.destroy()

        val restoreBundleCrypto = DataCrypto(BackupKeyDerivation.deriveBundleKey(header, passphrase.toCharArray(), null, testMemoryKiB))
        val dstArchive = BackupBundle(dstFiles, minMemoryKiB = testMemoryKiB)
        dstArchive.stageRestore(ByteArrayInputStream(out.toByteArray()), header, restoreBundleCrypto, dstCrypto, 1_760_000_000_000L)
        restoreBundleCrypto.destroy()
        dstArchive.installStagedRestore()

        val pinnedRestored = File(File(dstFiles.filesDir, BackupBundle.DIR_PINNED_SESSIONS), "$id.enc")
        val unpinnedRestored = File(File(dstFiles.filesDir, BackupBundle.DIR_SESSIONS), "$id.enc")
        assertTrue(pinnedRestored.isFile)
        assertFalse(unpinnedRestored.exists())
        assertArrayEquals(pinnedPlain, dstCrypto.open(purpose, pinnedRestored.readBytes()))
        dstCrypto.destroy()
    }

    @Test
    fun timerStoreRetainsRestoredTimersMarkerWhenKeystoreStagingFailsAndRetriesOnNextOpen() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val files = AppFiles(temp.newFolder("flaky-timer-files"), temp.newFolder("flaky-timer-cache"))
        val layout = DataLayout(files)
        val crypto = DataCrypto(DataKey.generate(SecureRandom()))
        val baseVault = SoftwareKeyVault()
        var failCreateJobKey = true
        val flakyVault = object : KeyVault by baseVault {
            override fun createJobKey(jobId: String) {
                if (failCreateJobKey) throw java.security.GeneralSecurityException("Transient Keystore busy")
                baseVault.createJobKey(jobId)
            }
        }
        val scheduleIndex = ArmedScheduleStore(layout.armedJobs)
        val staging = ArmedJobStagingStore(layout.armedJobs, flakyVault, scheduleIndex)
        val alarms = RecordingAlarmRegistrar()
        val nowMillis = 1_760_000_000_000L

        // Seed a restored timers.enc + restored-timers.pending marker directly (as installStagedRestore produces).
        val timerJson = """{"schemaVersion":1,"timers":[{"id":"restored-t1","label":"RetryMe","prompt":"Hello","modelId":"${ModelCatalog.QWEN35_0_8B.id}","targetChatId":"new-chat-1","createsNewChat":true,"contextMode":"STANDALONE","durationSeconds":3600,"createdAtWallMillis":$nowMillis,"fireAtWallMillis":${nowMillis + 3_600_000L},"unattendedDepth":0}]}"""
        val timersSealedFile = SealedFile(layout.timers, DataLayout.TIMERS_PURPOSE, crypto, layout.kept, "timers")
        timersSealedFile.write(timerJson.toByteArray(Charsets.UTF_8))
        layout.armedJobs.mkdirs()
        staging.restoredTimersMarkerFile().writeBytes(byteArrayOf(1))

        val writer = CoalescingWriter(backgroundScope, 0L) { _, _ -> }
        val contextLimits = us.theworkmans.proseplow.core.engine.DeviceContextLimits(
            us.theworkmans.proseplow.core.engine.ContextPolicy(),
            8L * 1024 * 1024 * 1024,
        )

        // First open: Keystore fails transiently -> marker MUST stay on disk so timer is not lost!
        val firstOpen = TimerStore.open(
            file = timersSealedFile,
            writer = writer,
            stagingStore = staging,
            alarmRegistrar = alarms,
            settingsProvider = { AppSettings() },
            models = ModelCatalog.bundled,
            contextLimits = contextLimits,
            loadChatSession = { null },
            clock = Clock { nowMillis },
        )
        assertEquals(listOf("restored-t1"), firstOpen.timers.value.map { it.id })
        assertTrue("marker must be retained when staging failed", staging.restoredTimersMarkerFile().isFile)
        assertFalse(baseVault.hasJobKey("restored-t1"))

        // Second open: Keystore recovers -> timer is re-staged, alarm registered, and marker deleted!
        failCreateJobKey = false
        val secondOpen = TimerStore.open(
            file = timersSealedFile,
            writer = writer,
            stagingStore = staging,
            alarmRegistrar = alarms,
            settingsProvider = { AppSettings() },
            models = ModelCatalog.bundled,
            contextLimits = contextLimits,
            loadChatSession = { null },
            clock = Clock { nowMillis },
        )
        assertEquals(listOf("restored-t1"), secondOpen.timers.value.map { it.id })
        assertTrue("timer must now have its Keystore job key", baseVault.hasJobKey("restored-t1"))
        assertTrue("timer must now have its OS alarm registered", alarms.scheduled.containsKey("restored-t1"))
        assertFalse("marker must be deleted once all restored timers are staged", staging.restoredTimersMarkerFile().exists())

        writer.closeAndJoin()
        crypto.destroy()
    }

    private fun ModelTools.allEnabled(): Boolean =
        markdownFiles && wikipedia && calculator && braveSearch && webFetch && timers && schedules

    private fun MessageDigestEquals(a: DataKey, b: DataKey): Boolean =
        a === b

    private fun writeAtomicallyFile(file: File, bytes: ByteArray) {
        file.parentFile?.mkdirs()
        file.writeBytes(bytes)
    }
}
