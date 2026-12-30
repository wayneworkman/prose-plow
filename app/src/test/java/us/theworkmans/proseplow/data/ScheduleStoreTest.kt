package us.theworkmans.proseplow.data

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import us.theworkmans.proseplow.DataLayout
import us.theworkmans.proseplow.core.brave.BraveApiKeyProvider
import us.theworkmans.proseplow.core.chat.ChatSession
import us.theworkmans.proseplow.core.chat.Clock
import us.theworkmans.proseplow.core.chat.Role
import us.theworkmans.proseplow.core.chat.SequentialIds
import us.theworkmans.proseplow.core.engine.DeviceContextLimits
import us.theworkmans.proseplow.core.model.ModelCatalog
import us.theworkmans.proseplow.core.tools.ScheduleCadence
import us.theworkmans.proseplow.core.tools.ScheduleCreateRequest
import us.theworkmans.proseplow.core.tools.ScheduleTargetContext
import us.theworkmans.proseplow.core.tools.ScheduleTools
import us.theworkmans.proseplow.security.AppFiles
import us.theworkmans.proseplow.security.InboxCrypto
import us.theworkmans.proseplow.security.KeyUnavailableException
import us.theworkmans.proseplow.security.KeyVault
import us.theworkmans.proseplow.security.SoftwareKeyVault
import us.theworkmans.proseplow.security.TestKeys
import java.io.File
import java.time.ZoneId
import java.time.ZonedDateTime

@OptIn(ExperimentalCoroutinesApi::class)
class ScheduleStoreTest {

    @get:Rule
    val temp = TemporaryFolder()

    private class RecordingRegistrar : TimerAlarmRegistrar {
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

    @Test
    fun enablesPausesEditsDeletesRemovesEmptySchedulesFileAndPreservesRecurringJobsAcrossExpiredFilesSweep() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val writer = CoalescingWriter(backgroundScope, lazyMillis = 1_000L) { _, _ -> }
        val files = AppFiles(temp.newFolder("files"), temp.newFolder("cache"))
        val layout = DataLayout(files)
        val cipher = TestKeys.cipher()
        val vault = SoftwareKeyVault()
        val scheduleStoreIndex = ArmedScheduleStore(layout.armedJobs)
        val stagingStore = ArmedJobStagingStore(layout.armedJobs, vault, scheduleStoreIndex)
        val registrar = RecordingRegistrar()
        val chicago = ZoneId.of("America/Chicago")
        var nowMillis = ZonedDateTime.of(2026, 6, 15, 7, 0, 0, 0, chicago).toInstant().toEpochMilli()
        val ids = SequentialIds()
        val chats = HashMap<String, ChatSession>()

        val chatA = ChatSession(
            id = "chat-a",
            createdAtMillis = nowMillis,
            updatedAtMillis = nowMillis,
            modelId = ModelCatalog.QWEN35_0_8B.id,
        ).withUserMessage("Prior question in A", Clock { nowMillis }, ids)
        chats["chat-a"] = chatA

        var activeSettings = AppSettings()
            .withWikipediaTool(ModelCatalog.QWEN35_0_8B.id, true)
            .withWikipediaAllowWhileLocked(true)
            .withBraveSearchTool(ModelCatalog.QWEN35_0_8B.id, true)
            .withBraveAllowWhileLocked(true)
            .withWebFetchTool(ModelCatalog.QWEN35_0_8B.id, true)
            .withAddedWebFetchDomain("docs.example.com")
            .withWebFetchAllowWhileLocked(true)
        val fakeKeyProvider = object : BraveApiKeyProvider {
            override val isConfigured: Boolean = true
            override fun <T> useKey(block: (ByteArray) -> T): T {
                val k = "BSA_sched_key".toByteArray(Charsets.UTF_8)
                return try {
                    block(k)
                } finally {
                    k.fill(0)
                }
            }
        }

        val store = ScheduleStore.open(
            file = SealedFile(layout.schedules, DataLayout.SCHEDULES_PURPOSE, cipher, layout.kept, "schedules"),
            writer = writer,
            stagingStore = stagingStore,
            alarmRegistrar = registrar,
            settingsProvider = { activeSettings },
            braveApiKeyProvider = fakeKeyProvider,
            models = listOf(ModelCatalog.QWEN35_0_8B, ModelCatalog.BORIS_2_INSTRUCT),
            contextLimits = DeviceContextLimits(),
            loadChatSession = { chats[it] },
            wallClockMillis = { nowMillis },
            zoneProvider = { chicago },
            ids = ids,
        )

        val created = store.createFromUi(
            label = "DailyDigest",
            cadence = ScheduleCadence.Daily(8, 30),
            prompt = "Summarise my action items",
            modelId = ModelCatalog.QWEN35_0_8B.id,
            targetChatId = "chat-a",
            contextMode = LockedContextMode.RECENT_CONTEXT,
        ) as ScheduleStore.SaveResult.Saved
        runCurrent()

        val id = created.record.id
        assertTrue("schedules.enc must exist when a schedule is saved", layout.schedules.isFile)
        assertTrue("Keystore job key must exist while enabled", vault.hasJobKey(id))
        assertTrue("staged bundle must exist while enabled", stagingStore.jobFile(id).isFile)
        assertTrue("OS alarm must be registered while enabled", registrar.scheduled.containsKey(id))

        // schedule.json holds ONLY opaque jobId, kind, timestamps and recurrence (never prompt, label, model or chat id).
        val rawIndexJson = File(layout.armedJobs, ArmedScheduleStore.FILE_NAME).readText()
        assertTrue(rawIndexJson.contains("\"schedule\""))
        assertFalse(rawIndexJson.contains("DailyDigest"))
        assertFalse(rawIndexJson.contains("Summarise my action items"))
        assertFalse(rawIndexJson.contains("chat-a"))

        val stagedBundle = stagingStore.peekArmedBundle(id)!!
        assertEquals(1, stagedBundle.stagedHistory.size)
        assertTrue(stagedBundle.wikipediaEnabled)
        assertEquals("https://en.wikipedia.org", stagedBundle.wikipediaEndpointUrl)
        assertTrue(stagedBundle.braveSearchEnabled)
        assertEquals("BSA_sched_key", String(stagedBundle.braveApiKeyBytes!!, Charsets.UTF_8))
        assertTrue(stagedBundle.webFetchEnabled)
        assertEquals(listOf("docs.example.com"), stagedBundle.webFetchPreferences.allowedDomains)
        // Verify ArmedJobBundle.toString() redacts prompt, label, stagedHistory, domains and API key bytes!
        val bundleStr = stagedBundle.toString()
        assertFalse(bundleStr.contains("DailyDigest"))
        assertFalse(bundleStr.contains("Summarise my action items"))
        assertFalse(bundleStr.contains("Prior question in A"))
        assertFalse(bundleStr.contains("BSA_sched_key"))
        assertFalse(bundleStr.contains("docs.example.com"))
        // Verify ByteArray value equality/hashCode and wipeSecrets().
        val secondPeek = stagingStore.peekArmedBundle(id)!!
        assertEquals(stagedBundle, secondPeek)
        assertEquals(stagedBundle.hashCode(), secondPeek.hashCode())
        secondPeek.wipeSecrets()
        assertTrue(secondPeek.braveApiKeyBytes!!.all { it == 0.toByte() })
        assertNotEquals(stagedBundle, secondPeek)
        stagedBundle.wipeSecrets()

        // Create an expired pending-inbox item and an expired .tmp file in armed-jobs/, then advance 30 days!
        val inboxPair = InboxCrypto.generateKeyPair()
        val pendingInbox = PendingInboxStore(layout.pendingInbox, DataLayout::pendingInboxPurpose)
        val agedInboxFile = pendingInbox.sealWhileLocked(
            inboxPair.publicKeySpki,
            PendingInboxItem(
                itemId = "old-inbox",
                jobId = id,
                kind = ArmedScheduleEntry.KIND_SCHEDULE,
                targetChatId = "chat-a",
                createsNewChat = false,
                modelId = ModelCatalog.QWEN35_0_8B.id,
                prompt = "Old output",
                startedAtWallMillis = nowMillis,
                completedAtWallMillis = nowMillis + 1_000L,
            ),
        )
        inboxPair.wipePrivate()
        val leftoverTemp = File(layout.armedJobs, "stale.enc.tmp").apply {
            parentFile?.mkdirs()
            writeBytes(byteArrayOf(1, 2, 3))
            setLastModified(nowMillis)
        }

        val thirtyDaysLater = nowMillis + 30L * 24L * 3_600_000L
        val memoryFiles = ModelMemoryFiles(layout.modelMemory, layout.sessions, layout.pinnedSessions)
        val expiredSweep = ExpiredFiles(
            sessionsDir = layout.sessions,
            keptDir = layout.kept,
            indexFile = layout.sessionIndex,
            memory = memoryFiles,
            pinnedSessionsDir = layout.pinnedSessions,
            pendingInboxDir = layout.pendingInbox,
            armedJobsDir = layout.armedJobs,
        )
        // Sweep under a 1-hour message lifetime 30 days after schedule creation!
        expiredSweep.sweep(lifetimeHours = 1, nowMillis = thirtyDaysLater, pinnedLifetimeHours = 0)

        assertFalse("aged pending-inbox output must expire normally", agedInboxFile.exists())
        assertFalse("aged armed-jobs temp artefact must be swept", leftoverTemp.exists())
        assertTrue("active recurring armed-jobs/<id>.enc MUST survive past messageLifetimeHours", stagingStore.jobFile(id).isFile)
        assertTrue("active recurring Keystore key MUST survive past messageLifetimeHours", vault.hasJobKey(id))
        assertEquals(1, scheduleStoreIndex.read().entries.size)

        // Pausing (disabling) the schedule immediately destroys its Keystore key, armed-jobs/<id>.enc, schedule.json entry, and OS alarm!
        val paused = store.setEnabled(id, enabled = false)
        assertTrue(paused is ScheduleStore.SaveResult.Saved)
        runCurrent()
        assertFalse(store.schedules.value.single().enabled)
        assertFalse("disabling must delete Keystore job key immediately", vault.hasJobKey(id))
        assertFalse("disabling must delete armed-jobs/<id>.enc immediately", stagingStore.jobFile(id).exists())
        assertTrue("disabling must remove schedule.json entry immediately", scheduleStoreIndex.read().entries.isEmpty())
        assertFalse("disabling must cancel OS alarm immediately", registrar.scheduled.containsKey(id))
        assertTrue("schedules.enc still holds the paused schedule for later re-enabling", layout.schedules.isFile)

        // Re-enabling at thirtyDaysLater mints a fresh Keystore key, stages the bundle and schedules the next future alarm!
        nowMillis = thirtyDaysLater
        val resumed = store.setEnabled(id, enabled = true) as ScheduleStore.SaveResult.Saved
        runCurrent()
        assertTrue(resumed.record.enabled)
        assertTrue(resumed.record.nextFireAtWallMillis > thirtyDaysLater)
        assertTrue(vault.hasJobKey(id))
        assertTrue(stagingStore.jobFile(id).isFile)
        assertEquals(resumed.record.nextFireAtWallMillis, registrar.scheduled[id])

        // Deleting target chatA detaches schedule to createsNewChat = true and wipes stagedHistory immediately!
        chats.remove("chat-a")
        store.onChatRemoved("chat-a")
        runCurrent()
        assertTrue(store.schedules.value.single().createsNewChat)
        val afterDetach = stagingStore.peekArmedBundle(id)!!
        assertTrue(afterDetach.stagedHistory.isEmpty())
        afterDetach.wipeSecrets()

        // Turning off "Allow while locked" in settings leaves new model-created schedules offline while locked.
        activeSettings = activeSettings
            .withWikipediaAllowWhileLocked(false)
            .withBraveAllowWhileLocked(false)
            .withWebFetchAllowWhileLocked(false)
        store.createSchedule(
            ScheduleCreateRequest(
                chatId = "chat-m",
                modelId = ModelCatalog.QWEN35_0_8B.id,
                cadence = ScheduleCadence.EveryNHours(intervalHours = 6, anchorMinute = 0),
                prompt = "Model check",
                targetContext = ScheduleTargetContext.OWN,
                label = "ModelSched",
            ),
        )
        runCurrent()
        val modelSched = store.schedules.value.first { it.label == "ModelSched" }
        val modelBundle = stagingStore.peekArmedBundle(modelSched.id)!!
        assertFalse(modelBundle.wikipediaEnabled)
        assertFalse(modelBundle.braveSearchEnabled)
        assertNull(modelBundle.braveApiKeyBytes)
        assertFalse(modelBundle.webFetchEnabled)
        modelBundle.wipeSecrets()

        // Deleting all schedules removes files/schedules.enc and destroys all per-schedule keys & staged files!
        assertTrue(store.deleteSchedule(id))
        assertTrue(store.deleteSchedule(modelSched.id))
        runCurrent()
        assertTrue(store.schedules.value.isEmpty())
        assertFalse("files/schedules.enc must be removed when empty", layout.schedules.exists())
        assertTrue(vault.jobKeyIds().isEmpty())
        assertTrue(scheduleStoreIndex.read().entries.isEmpty())

        // Legacy schedules.enc written with the retired "allowLockedWikipedia":true JSON key still decodes cleanly!
        val legacyJson = """
            {"schemaVersion":1,"schedules":[{
              "id":"legacy-sched-1",
              "label":"LegacyWiki",
              "prompt":"Legacy scheduled prompt",
              "cadence":{"type":"daily","hour":9,"minute":15},
              "enabled":true,
              "modelId":"${ModelCatalog.QWEN35_0_8B.id}",
              "targetChatId":"legacy-chat",
              "createsNewChat":true,
              "contextMode":"STANDALONE",
              "allowLockedWikipedia":true,
              "createdAtWallMillis":$nowMillis,
              "nextFireAtWallMillis":${nowMillis + 3_600_000L}
            }]}
        """.trimIndent()
        layout.schedules.writeBytes(cipher.seal(DataLayout.SCHEDULES_PURPOSE, legacyJson.toByteArray(Charsets.UTF_8)))
        val legacyStore = ScheduleStore.open(
            file = SealedFile(layout.schedules, DataLayout.SCHEDULES_PURPOSE, cipher, layout.kept, "schedules"),
            writer = writer,
            stagingStore = stagingStore,
            alarmRegistrar = registrar,
            settingsProvider = { activeSettings },
            models = listOf(ModelCatalog.QWEN35_0_8B),
            contextLimits = DeviceContextLimits(),
            loadChatSession = { null },
            wallClockMillis = { nowMillis },
            zoneProvider = { chicago },
            ids = ids,
        )
        assertEquals(1, legacyStore.schedules.value.size)
        assertEquals("LegacyWiki", legacyStore.schedules.value.single().label)
        assertTrue("legacy schedules.enc must be understood without keeping an unreadable backup copy", layout.kept.listFiles().isNullOrEmpty())
        assertTrue(legacyStore.deleteSchedule("legacy-sched-1"))
        runCurrent()
    }

    @Test
    fun stagingGuardsPreventResurrectingPausedDeletedOrSupersededSchedulesAcrossAdvanceAndRetimeRaces() {
        val files = AppFiles(temp.newFolder("files-race"), temp.newFolder("cache-race"))
        val layout = DataLayout(files)
        val baseVault = SoftwareKeyVault()
        var deleteKeyBeforeNextJobSeal = false
        val faultVault = object : KeyVault by baseVault {
            override fun sealWithJobKey(jobId: String, aad: ByteArray, plaintext: ByteArray): ByteArray {
                if (deleteKeyBeforeNextJobSeal) {
                    deleteKeyBeforeNextJobSeal = false
                    baseVault.deleteJobKey(jobId)
                    throw KeyUnavailableException("Job key $jobId deleted concurrently")
                }
                return baseVault.sealWithJobKey(jobId, aad, plaintext)
            }
        }
        val scheduleIndex = ArmedScheduleStore(layout.armedJobs)
        val staging = ArmedJobStagingStore(layout.armedJobs, faultVault, scheduleIndex)
        val registrar = RecordingRegistrar()
        val chicago = ZoneId.of("America/Chicago")
        val mon7am = ZonedDateTime.of(2026, 6, 15, 7, 0, 0, 0, chicago).toInstant().toEpochMilli()
        val mon8am = ZonedDateTime.of(2026, 6, 15, 8, 0, 0, 0, chicago).toInstant().toEpochMilli()

        val record1 = RecurringScheduleRecord(
            id = "sched-race-1",
            label = "Race1",
            prompt = "Original prompt",
            cadence = ScheduleCadence.Daily(8, 0),
            enabled = true,
            modelId = ModelCatalog.QWEN35_0_8B.id,
            targetChatId = "chat-1",
            createsNewChat = false,
            contextMode = LockedContextMode.STANDALONE,
            createdAtWallMillis = mon7am,
            nextFireAtWallMillis = mon8am,
        )
        val bundle1 = ArmedJobStagingStore.buildScheduleBundle(
            record = record1,
            settings = AppSettings(),
            models = listOf(ModelCatalog.QWEN35_0_8B),
            contextLimits = DeviceContextLimits(),
            targetSession = null,
        )
        staging.stageNewJob(bundle1, recurrence = record1.cadence, alarmRegistrar = registrar)

        // 1. If the job key disappears right before writeSealedBundle in openRecurringJobAndAdvance,
        // it must return null WITHOUT upserting schedule.json!
        val snapshotBeforeFault = scheduleIndex.read().entries.single()
        deleteKeyBeforeNextJobSeal = true
        scheduleIndex.remove("sched-race-1")
        // Put entry back temporarily to simulate concurrent delete removing the key mid-advance:
        scheduleIndex.upsert(snapshotBeforeFault)
        val faultAdvance = staging.openRecurringJobAndAdvance("sched-race-1", mon8am, chicago)
        assertNull("must abort advance when Keystore key was deleted before reseal", faultAdvance)
        assertEquals(
            "must NOT advance fireAtWallMillis in schedule.json when key was deleted",
            mon8am,
            scheduleIndex.read().entries.single().fireAtWallMillis,
        )
        staging.destroyJob("sched-race-1", registrar)

        // 2. If openRecurringJobAndAdvance succeeds on IO, and an EDIT (even with identical cadence & timestamps!)
        // or PAUSE/DELETE happens before confirmRecurringAdvanceAndSchedule, confirmation MUST fail and schedule nothing!
        staging.stageNewJob(bundle1, recurrence = record1.cadence, alarmRegistrar = registrar)
        val advancedForEdit = staging.openRecurringJobAndAdvance("sched-race-1", mon8am, chicago)!!
        // User edits only the prompt (keeping same cadence, createdAtWallMillis, and even same nextFireAtWallMillis!).
        val editedBundleSameTimes = bundle1.copy(
            prompt = "Edited prompt",
            fireAtWallMillis = advancedForEdit.updatedEntry.fireAtWallMillis,
        )
        staging.refreshExistingJob(
            editedBundleSameTimes,
            recurrence = record1.cadence,
            alarmRegistrar = registrar,
            allowCreateKeyIfMissing = true,
        )
        registrar.scheduled.clear()
        assertFalse(
            "confirmRecurringAdvanceAndSchedule must reject an advance superseded by an edit",
            staging.confirmRecurringAdvanceAndSchedule(
                expectedEntry = advancedForEdit.updatedEntry,
                expectedMutationSeq = advancedForEdit.mutationSeq,
                alarmRegistrar = registrar,
            ),
        )
        assertTrue("superseded advance must not overwrite alarm", registrar.scheduled.isEmpty())

        // Same check when paused/deleted across the hop:
        val advancedForPause = staging.openRecurringJobAndAdvance("sched-race-1", mon8am + 86_400_000L, chicago)!!
        staging.destroyJob("sched-race-1", registrar)
        assertFalse(
            "confirmRecurringAdvanceAndSchedule must reject an advance after pause/delete",
            staging.confirmRecurringAdvanceAndSchedule(
                expectedEntry = advancedForPause.updatedEntry,
                expectedMutationSeq = advancedForPause.mutationSeq,
                alarmRegistrar = registrar,
            ),
        )
        assertFalse(registrar.scheduled.containsKey("sched-race-1"))
        assertFalse(baseVault.hasJobKey("sched-race-1"))

        // 3. retimeExistingJobIfArmed with a stale snapshot entry after pause/delete MUST NOT mint a Keystore key or schedule an alarm!
        assertNull(
            staging.retimeExistingJobIfArmed(
                expectedEntry = snapshotBeforeFault,
                nowWallMillis = mon8am + 3_600_000L,
                zone = ZoneId.of("UTC"),
                alarmRegistrar = registrar,
            ),
        )
        assertFalse("retime must never mint a new Keystore key for a deleted/paused schedule", baseVault.hasJobKey("sched-race-1"))
        assertTrue(scheduleIndex.read().entries.isEmpty())
        assertFalse(registrar.scheduled.containsKey("sched-race-1"))
    }
}
