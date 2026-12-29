package us.theworkmans.proseplow.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import us.theworkmans.proseplow.DataLayout
import us.theworkmans.proseplow.core.chat.ChatSession
import us.theworkmans.proseplow.core.chat.Clock
import us.theworkmans.proseplow.core.chat.MessageLifetime
import us.theworkmans.proseplow.core.chat.MessageStatus
import us.theworkmans.proseplow.core.chat.PinnedChatLifetime
import us.theworkmans.proseplow.core.chat.Role
import us.theworkmans.proseplow.core.chat.SequentialIds
import us.theworkmans.proseplow.core.engine.FinishReason
import us.theworkmans.proseplow.core.model.ModelCatalog
import us.theworkmans.proseplow.security.AppFiles
import us.theworkmans.proseplow.security.InboxCrypto
import us.theworkmans.proseplow.security.TestKeys
import java.util.Base64

class PendingInboxStoreTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun seals16KiBAlignedFilesWhileLockedAndIngestsChronologicallyIntoExistingPinnedAndNewChatsOnUnlock() {
        val files = AppFiles(temp.newFolder("files"), temp.newFolder("cache"))
        val layout = DataLayout(files)
        val cipher = TestKeys.cipher()
        val ids = SequentialIds()

        val inboxKeyStore = InboxKeyStore(
            SealedFile(layout.inboxPrivateKey, DataLayout.INBOX_PRIV_PURPOSE, cipher, layout.kept, "inbox-priv"),
        )
        val publicKeyBase64 = inboxKeyStore.ensurePublicKeyBase64()
        val publicKeySpki = Base64.getDecoder().decode(publicKeyBase64)
        assertTrue(InboxCrypto.isValidPublicKey(publicKeySpki))

        val memoryFiles = ModelMemoryFiles(layout.modelMemory, layout.sessions, layout.pinnedSessions)
        val sessionStore = SessionStore(
            sessions = SealedDirectory(layout.sessions, DataLayout::sessionPurpose, cipher, layout.kept, "session"),
            indexFile = SealedFile(layout.sessionIndex, DataLayout.SESSION_INDEX_PURPOSE, cipher, layout.kept, "session-index"),
            memory = memoryFiles,
            pinnedSessions = SealedDirectory(layout.pinnedSessions, DataLayout::sessionPurpose, cipher, layout.kept, "session"),
        )

        val baseTime = 1_750_000_000_000L
        val existingChat = ChatSession(
            id = "chat-existing",
            createdAtMillis = baseTime,
            updatedAtMillis = baseTime,
            modelId = ModelCatalog.QWEN35_0_8B.id,
        ).withUserMessage("Initial user question", Clock { baseTime }, ids)
            .withDraft("Unsent user draft that must survive")
        sessionStore.save(existingChat)

        val pinnedChat = ChatSession(
            id = "chat-pinned",
            createdAtMillis = baseTime,
            updatedAtMillis = baseTime,
            modelId = ModelCatalog.QWEN35_0_8B.id,
            pinned = true,
        ).withUserMessage("Pinned topic", Clock { baseTime }, ids)
        sessionStore.save(pinnedChat)

        val pendingStore = PendingInboxStore(layout.pendingInbox, DataLayout::pendingInboxPurpose)

        // Seal three items out of chronological order while simulating a locked state (using only publicKeySpki):
        // 1. Late item for existing chat (t + 30_000)
        // 2. Early item for existing chat (t + 10_000) -> must be appended BEFORE item 1!
        // 3. Item for pinned chat + item for new chat + item targeting a deleted/missing chat ID.
        val lateExisting = PendingInboxItem(
            itemId = "drop-late",
            jobId = "job-2",
            targetChatId = "chat-existing",
            createsNewChat = false,
            modelId = ModelCatalog.QWEN35_0_8B.id,
            prompt = "Second timer prompt",
            steps = listOf(
                PendingTurnStep(
                    role = Role.ASSISTANT,
                    text = "Second timer reply",
                    createdAtMillis = baseTime + 30_000L,
                    status = MessageStatus.COMPLETE,
                    finishReason = FinishReason.END_OF_TURN,
                ),
            ),
            startedAtWallMillis = baseTime + 25_000L,
            completedAtWallMillis = baseTime + 30_000L,
        )
        val earlyExisting = PendingInboxItem(
            itemId = "drop-early",
            jobId = "job-1",
            targetChatId = "chat-existing",
            createsNewChat = false,
            modelId = ModelCatalog.QWEN35_0_8B.id,
            prompt = "First timer prompt",
            steps = listOf(
                PendingTurnStep(
                    role = Role.ASSISTANT,
                    text = "First timer reply",
                    createdAtMillis = baseTime + 10_000L,
                    status = MessageStatus.COMPLETE,
                    finishReason = FinishReason.END_OF_TURN,
                ),
            ),
            startedAtWallMillis = baseTime + 5_000L,
            completedAtWallMillis = baseTime + 10_000L,
        )
        val forPinned = PendingInboxItem(
            itemId = "drop-pinned",
            jobId = "job-3",
            targetChatId = "chat-pinned",
            createsNewChat = false,
            modelId = ModelCatalog.QWEN35_0_8B.id,
            prompt = "Pinned wakeup prompt",
            steps = listOf(
                PendingTurnStep(
                    role = Role.ASSISTANT,
                    text = "Pinned wakeup reply",
                    createdAtMillis = baseTime + 15_000L,
                    status = MessageStatus.COMPLETE,
                    finishReason = FinishReason.END_OF_TURN,
                ),
            ),
            startedAtWallMillis = baseTime + 12_000L,
            completedAtWallMillis = baseTime + 15_000L,
        )
        val forNew = PendingInboxItem(
            itemId = "drop-new",
            jobId = "job-4",
            targetChatId = "preallocated-new-chat",
            createsNewChat = true,
            modelId = ModelCatalog.QWEN35_0_8B.id,
            prompt = "Morning briefing in new chat",
            steps = listOf(
                PendingTurnStep(
                    role = Role.ASSISTANT,
                    text = "Here is your offline briefing.",
                    createdAtMillis = baseTime + 20_000L,
                    status = MessageStatus.COMPLETE,
                    finishReason = FinishReason.END_OF_TURN,
                ),
            ),
            startedAtWallMillis = baseTime + 18_000L,
            completedAtWallMillis = baseTime + 20_000L,
        )

        for (item in listOf(lateExisting, earlyExisting, forPinned, forNew)) {
            val written = pendingStore.sealWhileLocked(publicKeySpki, item)
            assertTrue(written.isFile)
            assertEquals("on-disk file must be 16 KiB aligned", 0L, written.length() % InboxCrypto.BUCKET_BYTES.toLong())
            val rawDisk = written.readBytes().toString(Charsets.ISO_8859_1)
            assertFalse("prompt must never appear in cleartext on disk", rawDisk.contains(item.prompt))
        }
        assertTrue(files.encryptedDataExists())
        assertTrue(pendingStore.hasPendingItems())

        // Ingest on unlock!
        val count = pendingStore.ingestAll(
            keyStore = inboxKeyStore,
            sessionStore = sessionStore,
            defaultModelId = ModelCatalog.QWEN35_0_8B.id,
            messageLifetime = MessageLifetime.SEVEN_DAYS,
            pinnedLifetime = PinnedChatLifetime.UNTIL_UNPINNED,
            nowMillis = baseTime + 40_000L,
            ids = ids,
        )
        assertEquals(4, count)
        assertFalse("all pending-inbox files must be deleted after ingestion", pendingStore.hasPendingItems())

        // Verify chronological order and draft preservation on existing chat.
        val loadedExisting = (sessionStore.load("chat-existing") as SessionStore.Loaded.Readable).session
        assertEquals("Unsent user draft that must survive", loadedExisting.draft)
        assertEquals(
            listOf(
                "Initial user question",
                "First timer prompt",
                "First timer reply",
                "Second timer prompt",
                "Second timer reply",
            ),
            loadedExisting.messages.map { it.text },
        )

        // Verify pinned chat stayed pinned in pinned-sessions/.
        val loadedPinned = (sessionStore.load("chat-pinned") as SessionStore.Loaded.Readable).session
        assertTrue(loadedPinned.pinned)
        assertEquals(
            listOf("Pinned topic", "Pinned wakeup prompt", "Pinned wakeup reply"),
            loadedPinned.messages.map { it.text },
        )

        // Verify new chat was created with derived title.
        val loadedNew = (sessionStore.load("preallocated-new-chat") as SessionStore.Loaded.Readable).session
        assertEquals("Morning briefing in new chat", loadedNew.title)
        assertEquals(2, loadedNew.messages.size)
    }

    @Test
    fun expiredFilesSweepsAgedPendingInboxFilesWhileLocked() {
        val files = AppFiles(temp.newFolder("files"), temp.newFolder("cache"))
        val layout = DataLayout(files)
        val memoryFiles = ModelMemoryFiles(layout.modelMemory, layout.sessions, layout.pinnedSessions)
        val pair = InboxCrypto.generateKeyPair()
        val pendingStore = PendingInboxStore(layout.pendingInbox, DataLayout::pendingInboxPurpose)

        val base = 1_750_000_000_000L
        val oldFile = pendingStore.sealWhileLocked(
            pair.publicKeySpki,
            PendingInboxItem(
                itemId = "expired-drop",
                jobId = "job-old",
                targetChatId = "chat-old",
                createsNewChat = true,
                modelId = ModelCatalog.QWEN35_0_8B.id,
                prompt = "Old prompt",
                startedAtWallMillis = base,
                completedAtWallMillis = base + 1_000L,
            ),
        )
        val freshTime = base + 2 * 3_600_000L
        val freshFile = pendingStore.sealWhileLocked(
            pair.publicKeySpki,
            PendingInboxItem(
                itemId = "fresh-drop",
                jobId = "job-fresh",
                targetChatId = "chat-fresh",
                createsNewChat = true,
                modelId = ModelCatalog.QWEN35_0_8B.id,
                prompt = "Fresh prompt",
                startedAtWallMillis = freshTime,
                completedAtWallMillis = freshTime + 1_000L,
            ),
        )
        pair.wipePrivate()

        val sweep = ExpiredFiles(
            sessionsDir = layout.sessions,
            keptDir = layout.kept,
            indexFile = layout.sessionIndex,
            memory = memoryFiles,
            pinnedSessionsDir = layout.pinnedSessions,
            pendingInboxDir = layout.pendingInbox,
            armedJobsDir = layout.armedJobs,
        )
        // Under a 1-hour lifetime at base + 2.5 hours, oldFile is expired and freshFile survives.
        sweep.sweep(lifetimeHours = 1, nowMillis = base + 150 * 60_000L, pinnedLifetimeHours = 0)

        assertFalse("expired pending-inbox item must be deleted while locked", oldFile.exists())
        assertTrue("fresh pending-inbox item must survive locked sweep", freshFile.exists())
    }
}
