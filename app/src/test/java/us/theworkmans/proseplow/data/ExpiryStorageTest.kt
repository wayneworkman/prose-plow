package us.theworkmans.proseplow.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import us.theworkmans.proseplow.DataLayout
import us.theworkmans.proseplow.core.chat.ChatMessage
import us.theworkmans.proseplow.core.chat.ChatSearchQuery
import us.theworkmans.proseplow.core.chat.ChatSearchScratch
import us.theworkmans.proseplow.core.chat.ChatSession
import us.theworkmans.proseplow.core.chat.MessageLifetime
import us.theworkmans.proseplow.core.chat.MessageLifetime.Companion.DAY_MILLIS
import us.theworkmans.proseplow.core.chat.MessageLifetime.Companion.HOUR_MILLIS
import us.theworkmans.proseplow.core.chat.PinnedChatLifetime
import us.theworkmans.proseplow.core.chat.Role
import us.theworkmans.proseplow.core.chat.SessionCodec
import us.theworkmans.proseplow.core.chat.SessionSummary
import us.theworkmans.proseplow.security.AppFiles
import us.theworkmans.proseplow.security.BlobCipher
import us.theworkmans.proseplow.security.LockConfig
import us.theworkmans.proseplow.security.TestKeys
import java.io.File

/**
 * Whole-chat expiry where it meets the disk: the first-message date every save gives a chat's
 * file, the locked clean-up that needs no key and goes by those dates alone, legacy upgrade from
 * newest-message file dates, and the unlocked pass over the stored chats that deletes expired
 * chats and reconciles the list of chats afterwards.
 */
class ExpiryStorageTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val cipher = TestKeys.cipher()
    private val files by lazy { AppFiles(temp.newFolder("files"), temp.newFolder("cache")) }
    private val layout by lazy { DataLayout(files) }

    /** A recent moment, in whole seconds: file systems keep dates to the second at least. */
    private val now = 1_700_000_000_000L
    private val week = 7 * DAY_MILLIS

    private var dateSetting: (File, Long) -> Boolean = { file, millis -> file.setLastModified(millis) }

    /** The chat files decrypted so far, by id: what a pass has read. */
    private val chatsRead = mutableListOf<String>()

    private val counting = object : BlobCipher {
        override fun seal(purpose: String, plaintext: ByteArray): ByteArray = cipher.seal(purpose, plaintext)

        override fun open(purpose: String, blob: ByteArray): ByteArray {
            if (purpose.startsWith("session:")) chatsRead += purpose.removePrefix("session:")
            return cipher.open(purpose, blob)
        }
    }

    private fun store() = SessionStore(
        sessions = SealedDirectory(layout.sessions, DataLayout::sessionPurpose, counting, layout.kept, "session"),
        indexFile = SealedFile(layout.sessionIndex, DataLayout.SESSION_INDEX_PURPOSE, counting, layout.kept, "session-index"),
        setFileDate = { file, millis -> dateSetting(file, millis) },
        pinnedSessions = SealedDirectory(layout.pinnedSessions, DataLayout::sessionPurpose, counting, layout.kept, "session"),
    )

    private fun sweep(
        lifetime: MessageLifetime = MessageLifetime.SEVEN_DAYS,
        at: Long = now,
        pinnedLifetime: PinnedChatLifetime = PinnedChatLifetime.UNTIL_UNPINNED,
    ) =
        ExpiredFiles(
            layout.sessions,
            layout.kept,
            layout.sessionIndex,
            ModelMemoryFiles(layout.modelMemory, layout.sessions, layout.pinnedSessions),
            layout.pinnedSessions,
        ).sweep(lifetime.storedHours, at, pinnedLifetime.storedHours)

    private fun file(id: String) = File(layout.sessions, "$id.enc")

    private fun pinnedFile(id: String) = File(layout.pinnedSessions, "$id.enc")

    private fun message(id: String, role: Role, at: Long, text: String = "text of $id") =
        ChatMessage(id = id, role = role, text = text, createdAtMillis = at)

    /** A chat of one or more turns; each pair is (question time, answer time). */
    private fun chat(id: String, vararg turns: Pair<Long, Long>): ChatSession {
        val messages = turns.flatMapIndexed { n, (asked, answered) ->
            listOf(message("$id-u$n", Role.USER, asked, "Question $n of $id"), message("$id-a$n", Role.ASSISTANT, answered, "Answer $n of $id"))
        }
        return ChatSession(
            id = id,
            title = ChatSession.deriveTitle(messages.first().text),
            createdAtMillis = turns.first().first,
            updatedAtMillis = turns.last().second,
            modelId = "m",
            messages = messages,
        )
    }

    /** A kept copy of the chat [id], dated [at], as [SealedFile.keepCopy] names one. */
    private fun keptCopy(id: String, at: Long, digest: String = "0011223344556677"): File {
        layout.kept.mkdirs()
        return File(layout.kept, "session-$id.$digest.enc").apply {
            writeBytes(cipher.seal(DataLayout.sessionPurpose(id), "old".toByteArray()))
            setLastModified(at)
        }
    }

    private fun stored(id: String): ChatSession =
        (SessionCodec.decode(cipher.open(DataLayout.sessionPurpose(id), file(id).readBytes()).toString(Charsets.UTF_8)) as SessionCodec.Decoded.Readable).session

    // --- The date of a chat's file ---

    @Test
    fun everySaveDatesTheFileByItsFirstMessageEvenAsNewerTurnsArrive() {
        val firstMessage = now - 5 * DAY_MILLIS
        val s = store()
        s.save(chat("c", firstMessage to now - 5 * DAY_MILLIS))
        assertEquals(firstMessage, file("c").lastModified())

        // Adding a new turn days later still stamps the file with the first message's timestamp.
        s.save(chat("c", firstMessage to now - 5 * DAY_MILLIS, now - HOUR_MILLIS to now))
        assertEquals(firstMessage, file("c").lastModified())
    }

    @Test
    fun wholeSecondFilesystemTruncationRoundsUpSoNearBoundaryChatsAreNotDeletedEarly() {
        // Simulate ext4 / f2fs whole-second timestamp flooring.
        dateSetting = { f, millis -> f.setLastModified(millis / 1_000L * 1_000L) }
        val nearCutoff = now - week + 500L
        store().save(chat("borderline", nearCutoff to now))
        assertEquals(now - week + 1_000L, file("borderline").lastModified())
        sweep(at = now)
        assertTrue("500 ms younger than the cutoff must survive the locked sweep", file("borderline").exists())
    }

    @Test
    fun aDateThatCannotBeSetLeavesTheTimeOfWritingWhichIsLater() {
        dateSetting = { _, _ -> false }
        val before = System.currentTimeMillis() / 1000 * 1000
        store().save(chat("c", now - 30 * DAY_MILLIS to now - 30 * DAY_MILLIS))
        assertTrue("the file keeps the time it was written", file("c").lastModified() >= before)
        sweep(at = now)
        assertTrue("so the locked clean-up deletes it later, not earlier", file("c").exists())
    }

    @Test
    fun aKeptCopyKeepsTheFirstMessageDateOfTheFileItWasMadeFrom() {
        val first = now - 4 * DAY_MILLIS
        store().save(chat("c", first to now - DAY_MILLIS))
        val copy = SealedDirectory(layout.sessions, DataLayout::sessionPurpose, cipher, layout.kept, "session").file("c").keepCopy()
        assertEquals(first, copy!!.lastModified())
    }

    // --- The clean-up without the key ---

    @Test
    fun aChatWhoseFirstMessageIsPastTheLimitGoesWholeWhileLockedEvenWithRecentReplies() {
        val s = store()
        // First message 7d + 2s ago, latest reply right now: whole chat expires while locked!
        s.save(chat("old", now - week - 2_000 to now - week - 1_000, now to now))
        // First message 7d - 1s ago: stays!
        s.save(chat("recent", now - week + 1_000 to now))
        val oldCopy = keptCopy("old", at = now)
        val recentCopy = keptCopy("recent", at = now)
        val oldKeptTemp = File(layout.kept, "session-old.0011223344556677.enc.tmp").apply { writeBytes(byteArrayOf(2)) }
        File(layout.sessions, "old.enc.tmp").writeBytes(byteArrayOf(1))

        sweep()

        assertFalse(file("old").exists())
        assertFalse("its copies go with it, however recent", oldCopy.exists())
        assertFalse(oldKeptTemp.exists())
        assertFalse(File(layout.sessions, "old.enc.tmp").exists())
        assertTrue(file("recent").exists())
        assertTrue(recentCopy.exists())
    }

    @Test
    fun subDayLockedSweepExpiresOneHourChatsAccurately() {
        val s = store()
        s.save(chat("over-1h", now - HOUR_MILLIS - 1_000 to now - 60_000))
        s.save(chat("under-1h", now - HOUR_MILLIS + 1_000 to now))

        sweep(MessageLifetime.ONE_HOUR, at = now)

        assertFalse(file("over-1h").exists())
        assertTrue(file("under-1h").exists())
    }

    @Test
    fun keptCopiesAndInterruptedWritesGoByTheirOwnDates() {
        store().save(chat("alive", now - DAY_MILLIS to now))
        val oldCopy = keptCopy("alive", at = now - week - 1_000, digest = "aaaaaaaaaaaaaaaa")
        val newCopy = keptCopy("alive", at = now - DAY_MILLIS, digest = "bbbbbbbbbbbbbbbb")
        val indexCopy = File(layout.kept, "session-index.cccccccccccccccc.enc").apply { writeBytes(byteArrayOf(1)); setLastModified(now - week - 1_000) }
        val settingsCopy = File(layout.kept, "settings.dddddddddddddddd.enc").apply { writeBytes(byteArrayOf(1)); setLastModified(now - week - 1_000) }
        val oldTemp = File(layout.sessions, "gone.enc.tmp").apply { writeBytes(byteArrayOf(1)); setLastModified(now - week - 1_000) }
        val newTemp = File(layout.sessions, "busy.enc.tmp").apply { writeBytes(byteArrayOf(1)); setLastModified(now) }
        val indexTemp = File(files.filesDir, "session-index.enc.tmp").apply { writeBytes(byteArrayOf(1)); setLastModified(now - week - 1_000) }

        sweep()

        assertTrue(file("alive").exists())
        assertFalse(oldCopy.exists())
        assertTrue(newCopy.exists())
        assertFalse("a copy of the list of chats holds titles", indexCopy.exists())
        assertTrue("a copy of the settings holds no message", settingsCopy.exists())
        assertFalse(oldTemp.exists())
        assertTrue(newTemp.exists())
        assertFalse(indexTemp.exists())
    }

    @Test
    fun neverDeletesNothingAndAFileWithoutADateIsLeftAlone() {
        store().save(chat("old", 1_000L to 1_000L))
        sweep(MessageLifetime.NEVER)
        assertTrue(file("old").exists())
        file("old").setLastModified(0)
        sweep()
        assertTrue(file("old").exists())
    }

    // --- The unlocked pass ---

    @Test
    fun aChatWhoseFirstMessageHasExpiredIsDeletedWholeEvenWithRecentTurnsAndDraft() {
        val c = chat("c", now - week - 1_000 to now - week - 1_000, now to now).withDraft("unsent draft")
        store().save(c)
        val copy = keptCopy("c", at = now)
        assertSame(SessionStore.Expiry.Deleted, store().expire("c", MessageLifetime.SEVEN_DAYS, now))
        assertFalse(file("c").exists())
        assertFalse(copy.exists())
    }

    @Test
    fun legacyFilesDatedByTheirNewestMessageAreExpiredOrRestampedToFirstMessageOnUnlock() {
        val s = store()
        // Legacy chat 1: first message 8 days ago, newest message 1 day ago (v0.3.0 stamped file with newest).
        val legacyExpired = chat("legacy-expired", now - 8 * DAY_MILLIS to now - 8 * DAY_MILLIS, now - DAY_MILLIS to now - DAY_MILLIS)
        s.save(legacyExpired)
        file("legacy-expired").setLastModified(now - DAY_MILLIS)

        // Legacy chat 2: first message 4 days ago, newest message 1 day ago, with oldestMessageAtMillis in index.
        val legacyAliveIndexed = chat("legacy-indexed", now - 4 * DAY_MILLIS to now - 4 * DAY_MILLIS, now - DAY_MILLIS to now - DAY_MILLIS)
        s.save(legacyAliveIndexed)
        file("legacy-indexed").setLastModified(now - DAY_MILLIS)

        // Legacy chat 3: first message 4 days ago, newest message 1 day ago, with oldestMessageAtMillis = null in index.
        val legacyAliveUnindexed = chat("legacy-unindexed", now - 4 * DAY_MILLIS to now - 4 * DAY_MILLIS, now - DAY_MILLIS to now - DAY_MILLIS)
        s.save(legacyAliveUnindexed)
        file("legacy-unindexed").setLastModified(now - DAY_MILLIS)

        s.saveIndex(
            SessionIndex(
                activeId = "legacy-expired",
                sessions = listOf(
                    legacyExpired.summary(),
                    legacyAliveIndexed.summary(),
                    legacyAliveUnindexed.summary().copy(oldestMessageAtMillis = null),
                ),
            ),
        )

        // While still locked before first unlock, none is deleted prematurely because legacy mtimes are now - 1d.
        sweep(MessageLifetime.SEVEN_DAYS, at = now)
        assertTrue(file("legacy-expired").exists())

        // On first unlock, legacy-expired is deleted whole, and both surviving files are re-stamped to now - 4d!
        val opened = store().let { it.expireAll(it.open(), MessageLifetime.SEVEN_DAYS, now) }
        assertFalse(file("legacy-expired").exists())
        assertNull(opened.index.activeId)
        assertEquals(listOf("legacy-indexed", "legacy-unindexed"), opened.index.sessions.map { it.id })
        assertEquals(now - 4 * DAY_MILLIS, file("legacy-indexed").lastModified())
        assertEquals(now - 4 * DAY_MILLIS, file("legacy-unindexed").lastModified())

        // Three days and 1 second later while locked, both re-stamped files expire accurately at 7 days from their first message!
        sweep(MessageLifetime.SEVEN_DAYS, at = now + 3 * DAY_MILLIS + 1_000)
        assertFalse(file("legacy-indexed").exists())
        assertFalse(file("legacy-unindexed").exists())
    }

    @Test
    fun aChatOfDraftOnlyOrUnreadableGoesByItsFileDate() {
        store().save(ChatSession(id = "draft", createdAtMillis = 1, modelId = "m", draft = "half a thought"))
        file("draft").setLastModified(now - DAY_MILLIS)
        assertSame(SessionStore.Expiry.Unchanged, store().expire("draft", MessageLifetime.SEVEN_DAYS, now))
        file("draft").setLastModified(now - week - 1_000)
        assertSame(SessionStore.Expiry.Deleted, store().expire("draft", MessageLifetime.SEVEN_DAYS, now))

        layout.sessions.mkdirs()
        file("bad").writeBytes(byteArrayOf(1, 2, 3))
        file("bad").setLastModified(now - DAY_MILLIS)
        assertSame(SessionStore.Expiry.Unchanged, store().expire("bad", MessageLifetime.SEVEN_DAYS, now))
        file("bad").setLastModified(now - week - 1_000)
        assertSame(SessionStore.Expiry.Deleted, store().expire("bad", MessageLifetime.SEVEN_DAYS, now))
        assertFalse(file("bad").exists())
    }

    @Test
    fun undatedAndFutureMessagesGetUsableDatesThatAreStored() {
        val undated = chat("c", 0L to 0L, now to now)
        store().save(undated)
        file("c").setLastModified(now - 2 * DAY_MILLIS)
        store().expire("c", MessageLifetime.SEVEN_DAYS, now)
        assertEquals(listOf(now - 2 * DAY_MILLIS, now - 2 * DAY_MILLIS, now, now), stored("c").messages.map { it.createdAtMillis })
        assertEquals(now - 2 * DAY_MILLIS, file("c").lastModified())

        store().save(chat("f", now + 365 * DAY_MILLIS to now + 365 * DAY_MILLIS))
        store().expire("f", MessageLifetime.SEVEN_DAYS, now)
        assertEquals(listOf(now, now), stored("f").messages.map { m -> m.createdAtMillis })
        assertEquals(now, file("f").lastModified())
    }

    @Test
    fun futureOldestMessageInSummaryIsDecryptedAndNormalisedByExpireAllAndNeverRestampedIntoTheFuture() {
        val s = store()
        val futureTime = now + 365 * DAY_MILLIS
        val futureChat = chat("future", futureTime to futureTime)
        s.save(futureChat)
        // Simulate an on-disk file whose mtime is already `now` while its summary and messages carry a future timestamp.
        file("future").setLastModified(now)
        s.saveIndex(SessionIndex(activeId = "future", sessions = listOf(futureChat.summary())))
        assertEquals(futureTime, futureChat.summary().oldestMessageAtMillis)

        // Under NEVER, expireAll must NOT re-stamp the file into the future.
        val underNever = store().let { it.expireAll(it.open(), MessageLifetime.NEVER, now) }
        assertEquals(now, file("future").lastModified())
        assertSame(underNever, store().expireAll(underNever, MessageLifetime.NEVER, now))

        // Under a finite lifetime, expireAll must NOT skip the future summary: it decrypts, normalises to `now`, and updates the index.
        chatsRead.clear()
        val opened = store().let { it.expireAll(it.open(), MessageLifetime.SEVEN_DAYS, now) }
        assertEquals(listOf("future"), chatsRead)
        assertEquals(listOf(now, now), stored("future").messages.map { it.createdAtMillis })
        assertEquals(now, file("future").lastModified())
        assertEquals(now, opened.index.sessions.single().oldestMessageAtMillis)
        assertTrue(opened.stale)
    }

    @Test
    fun theListIsCorrectedQuietlyAfterTheLockedCleanUp() {
        val s = store()
        val old = chat("old", now - week - 2_000 to now - HOUR_MILLIS)
        val recent = chat("recent", now - DAY_MILLIS to now)
        s.save(old)
        s.save(recent)
        s.saveIndex(SessionIndex(activeId = "old", sessions = listOf(old.summary(), recent.summary())))
        sweep()
        assertFalse(file("old").exists())

        val opened = store().let { it.expireAll(it.open(), MessageLifetime.SEVEN_DAYS, now) }
        assertEquals(listOf("recent"), opened.index.sessions.map { it.id })
        assertNull("the chat that was on screen is gone, so a new one is shown", opened.index.activeId)
        assertTrue("the list is written again", opened.stale)
    }

    @Test
    fun theUnlockedPassSkipsChatsTheirSummaryRulesOutAndDeletesExpiredOnes() {
        val s = store()
        val trusting = chat("trusting", now - week - 1_000 to now - week - 1_000, now to now)
        val doomed = chat("doomed", now - week - 1_000 to now - week - 1_000, now to now)
        s.save(trusting)
        s.save(doomed)
        // The summary of the first claims its oldest message is recent: the pass skips decrypting it.
        val claims = trusting.summary().copy(oldestMessageAtMillis = now)
        s.saveIndex(SessionIndex(sessions = listOf(claims, doomed.summary())))

        val opened = store().let { it.expireAll(it.open(), MessageLifetime.SEVEN_DAYS, now) }

        assertEquals(4, stored("trusting").messages.size)
        assertFalse(file("doomed").exists())
        assertEquals(listOf("trusting"), opened.index.sessions.map { it.id })
        assertSame("with Never nothing is read at all", opened, store().expireAll(opened, MessageLifetime.NEVER, now))
    }

    @Test
    fun aChatReadOnlyInPartIsNotDeletedOnWhatCouldBeReadAlone() {
        val readable = SessionCodec.encode(chat("p", now - week - 1_000 to now - week - 1_000))
        // Written by a newer version with an unknown role and a recent file date.
        val partial = readable.replace("\"messages\":[", "\"messages\":[{\"id\":\"x\",\"role\":\"MODERATOR\",\"text\":\"t\",\"createdAtMillis\":$now},")
        layout.sessions.mkdirs()
        file("p").writeBytes(cipher.seal(DataLayout.sessionPurpose("p"), partial.toByteArray()))
        file("p").setLastModified(now)
        assertTrue("kept, as read", store().expire("p", MessageLifetime.SEVEN_DAYS, now) is SessionStore.Expiry.Checked)
        assertTrue(file("p").exists())
        file("p").setLastModified(now - week - 1_000)
        assertSame(SessionStore.Expiry.Deleted, store().expire("p", MessageLifetime.SEVEN_DAYS, now))
    }

    /**
     * The lock keeps the limit as a number of hours it validates by itself, without knowing the
     * chats' choices: the two lists, and the rule of what deletes now, must be the same.
     */
    @Test
    fun theLockKnowsExactlyTheChoicesOfTheChats() {
        assertEquals(MessageLifetime.entries.map { it.storedHours }, LockConfig.MESSAGE_LIFETIME_CHOICES_HOURS)
        assertEquals(MessageLifetime.DEFAULT.storedHours, LockConfig.DEFAULT_MESSAGE_LIFETIME_HOURS)
        assertEquals(MessageLifetime.NEVER_STORED, LockConfig.MESSAGE_LIFETIME_NEVER)
        for (to in MessageLifetime.entries) for (from in MessageLifetime.entries) {
            assertEquals("$from to $to", to.isShorterThan(from), LockConfig.messageLifetimeDeletesNow(to.storedHours, from.storedHours))
        }
    }

    /**
     * A missing file is dropped from the list without a word only when its entry says the whole
     * chat had expired (its first message, or its last change when no first message is recorded,
     * is past the limit), as the locked clean-up leaves it. One whose first message is within the
     * limit was not known to have expired: it stays listed, and opening it says it is gone.
     */
    @Test
    fun aMissingFileIsDroppedQuietlyOnlyWhenItsEntrySaysTheWholeChatHadExpired() {
        val expired = SessionSummary(id = "expired", createdAtMillis = now - 9 * DAY_MILLIS, updatedAtMillis = now - DAY_MILLIS, oldestMessageAtMillis = now - 9 * DAY_MILLIS)
        val lost = SessionSummary(id = "lost", createdAtMillis = now - 3 * DAY_MILLIS, updatedAtMillis = now - DAY_MILLIS, oldestMessageAtMillis = now - 3 * DAY_MILLIS)
        val opened = SessionStore.Opened(SessionIndex(activeId = "lost", sessions = listOf(expired, lost)), stale = false)

        val result = store().expireAll(opened, MessageLifetime.SEVEN_DAYS, now)

        assertEquals(listOf("lost"), result.index.sessions.map { it.id })
        assertEquals("lost", result.index.activeId)
        assertTrue(result.stale)
    }

    /**
     * An entry without the date of its oldest message (every chat of an installation from
     * before it existed) is read once, and the date it learns is kept in the list: the next
     * unlock does not decrypt that chat again until its oldest message is past the limit.
     */
    @Test
    fun aChatReadOnceIsNotReadAgainAtTheNextUnlock() {
        val s = store()
        val recent = chat("recent", now - 2 * DAY_MILLIS to now - 2 * DAY_MILLIS)
        s.save(recent)
        s.saveIndex(SessionIndex(sessions = listOf(recent.summary().copy(oldestMessageAtMillis = null))))
        chatsRead.clear()

        val first = store().let { it.expireAll(it.open(), MessageLifetime.SEVEN_DAYS, now) }
        assertEquals(listOf("recent"), chatsRead)
        assertEquals(now - 2 * DAY_MILLIS, first.index.sessions.single().oldestMessageAtMillis)
        assertTrue("the list is written again with what was learned", first.stale)
        store().saveIndex(first.index)

        chatsRead.clear()
        val second = store().let { it.expireAll(it.open(), MessageLifetime.SEVEN_DAYS, now + DAY_MILLIS) }
        assertEquals(emptyList<String>(), chatsRead)
        assertFalse(second.stale)
    }

    @Test
    fun theLockKnowsExactlyThePinnedChoicesOfTheChats() {
        assertEquals(PinnedChatLifetime.entries.map { it.storedHours }, LockConfig.PINNED_LIFETIME_CHOICES_HOURS)
        assertEquals(PinnedChatLifetime.DEFAULT.storedHours, LockConfig.DEFAULT_PINNED_LIFETIME_HOURS)
        assertEquals(PinnedChatLifetime.UNTIL_UNPINNED_STORED, LockConfig.PINNED_LIFETIME_UNTIL_UNPINNED)
        for (to in PinnedChatLifetime.entries) for (from in PinnedChatLifetime.entries) {
            assertEquals("$from to $to", to.isShorterThan(from), LockConfig.pinnedLifetimeDeletesNow(to.storedHours, from.storedHours))
        }
    }

    @Test
    fun pinnedChatsLiveInPinnedSessionsAndSurviveRegularLockedAndUnlockedExpiryUntilPinnedCeilingApplies() {
        val s = store()
        val fortyDaysOldPinned = chat("pinned-40d", now - 40 * DAY_MILLIS to now - 40 * DAY_MILLIS).withPinned(true)
        val hundredDaysOldPinned = chat("pinned-100d", now - 100 * DAY_MILLIS to now - 100 * DAY_MILLIS).withPinned(true)
        val eightDaysOldUnpinned = chat("unpinned-8d", now - 8 * DAY_MILLIS to now - 8 * DAY_MILLIS)
        s.save(fortyDaysOldPinned)
        s.save(hundredDaysOldPinned)
        s.save(eightDaysOldUnpinned)
        s.saveIndex(
            SessionIndex(
                sessions = listOf(
                    fortyDaysOldPinned.summary(),
                    hundredDaysOldPinned.summary(),
                    eightDaysOldUnpinned.summary(),
                ),
            ),
        )
        val pinnedCopy = keptCopy("pinned-100d", at = now - 100 * DAY_MILLIS)

        assertTrue(pinnedFile("pinned-40d").exists())
        assertFalse(file("pinned-40d").exists())
        assertTrue(pinnedFile("pinned-100d").exists())
        assertTrue(file("unpinned-8d").exists())

        // Under 1-hour and 7-day regular lifetimes with "Until unpinned", both 40-day and 100-day pinned chats survive locked and unlocked passes!
        sweep(MessageLifetime.ONE_HOUR, at = now, pinnedLifetime = PinnedChatLifetime.UNTIL_UNPINNED)
        assertFalse(file("unpinned-8d").exists())
        assertTrue(pinnedFile("pinned-40d").exists())
        assertTrue(pinnedFile("pinned-100d").exists())
        assertTrue("kept copy of a pinned chat is protected under Until unpinned", pinnedCopy.exists())

        chatsRead.clear()
        val unlockedUntilUnpinned = store().let {
            it.expireAll(it.open(), MessageLifetime.ONE_HOUR, now, PinnedChatLifetime.UNTIL_UNPINNED)
        }
        assertEquals("neither pinned chat needed to be decrypted", emptyList<String>(), chatsRead)
        assertEquals(listOf("pinned-40d", "pinned-100d"), unlockedUntilUnpinned.index.sessions.map { it.id })

        // Under the 90-day pinned-chat ceiling, the 100-day pinned chat expires while the 40-day pinned chat stays!
        sweep(MessageLifetime.ONE_HOUR, at = now, pinnedLifetime = PinnedChatLifetime.NINETY_DAYS)
        assertTrue(pinnedFile("pinned-40d").exists())
        assertFalse(pinnedFile("pinned-100d").exists())
        assertFalse("kept copy of expired 100-day pinned chat goes with it", pinnedCopy.exists())

        val unlockedNinety = store().let {
            it.expireAll(it.open(), MessageLifetime.ONE_HOUR, now, PinnedChatLifetime.NINETY_DAYS)
        }
        assertEquals(listOf("pinned-40d"), unlockedNinety.index.sessions.map { it.id })
        assertTrue(unlockedNinety.index.sessions.single().pinned)
    }

    @Test
    fun pinningAndUnpinningMoveFilesAtomicallyAndInterruptedDuplicateResolvesDeterministicallyOnOpen() {
        val s = store()
        val firstAt = now - 3 * DAY_MILLIS
        val original = chat("movable", firstAt to now - DAY_MILLIS)
        s.save(original)
        assertTrue(file("movable").exists())
        assertFalse(pinnedFile("movable").exists())
        assertEquals(firstAt, file("movable").lastModified())

        // Pinning moves the file to pinned-sessions/ with its first-message mtime preserved and removes sessions/movable.enc.
        val pinned = original.withPinned(true)
        s.save(pinned)
        assertFalse(file("movable").exists())
        assertTrue(pinnedFile("movable").exists())
        assertEquals(firstAt, pinnedFile("movable").lastModified())

        // Unpinning moves it back to sessions/ and removes pinned-sessions/movable.enc without creating kept/ noise.
        s.save(pinned.withPinned(false))
        assertTrue(file("movable").exists())
        assertFalse(pinnedFile("movable").exists())
        assertEquals(firstAt, file("movable").lastModified())
        assertEquals(0, layout.kept.listFiles()?.size ?: 0)

        // Simulate an interrupted move that left movable.enc in BOTH sessions/ and pinned-sessions/:
        // open() reconciles deterministically to the newer pinned file and preserves the differing older file in kept/.
        val newerPinned = original.withPinned(true).copy(updatedAtMillis = now)
        layout.pinnedSessions.mkdirs()
        pinnedFile("movable").writeBytes(
            cipher.seal(DataLayout.sessionPurpose("movable"), SessionCodec.encode(newerPinned).toByteArray()),
        )
        assertTrue(file("movable").exists() && pinnedFile("movable").exists())

        val reconciled = store().open()
        assertFalse("duplicate unpinned file removed", file("movable").exists())
        assertTrue("newer pinned file kept", pinnedFile("movable").exists())
        assertTrue(reconciled.index.sessions.single { it.id == "movable" }.pinned)
        val firstKept = layout.kept.listFiles { f -> f.name.startsWith("session-movable.") && f.name.endsWith(".enc") }.orEmpty().toSet()
        assertEquals(1, firstKept.size)

        // An interrupted unpin whose two copies have identical content (apart from `pinned`) adds no redundant kept/ copy.
        file("movable").writeBytes(
            cipher.seal(DataLayout.sessionPurpose("movable"), SessionCodec.encode(newerPinned.withPinned(false)).toByteArray()),
        )
        store().saveIndex(SessionIndex(activeId = "movable", sessions = listOf(newerPinned.withPinned(false).summary())))
        val cleanUnpin = store().open()
        assertTrue(file("movable").exists())
        assertFalse(pinnedFile("movable").exists())
        assertFalse(cleanUnpin.index.sessions.single { it.id == "movable" }.pinned)
        assertEquals(
            "identical content across interrupted move writes no extra kept/ copy",
            firstKept,
            layout.kept.listFiles { f -> f.name.startsWith("session-movable.") && f.name.endsWith(".enc") }.orEmpty().toSet(),
        )

        // Simulate an interrupted UNPIN where updatedAtMillis ties, session-index.enc already
        // recorded pinned = false, and the pinned copy had a different draft: open() keeps the
        // unpinned copy in sessions/ AND preserves the differing losing copy in kept/!
        val pinnedWithOldDraft = newerPinned.withDraft("draft before unpin")
        val unpinnedWithNewDraft = newerPinned.withPinned(false).withDraft("draft after unpin")
        assertEquals(pinnedWithOldDraft.updatedAtMillis, unpinnedWithNewDraft.updatedAtMillis)
        pinnedFile("movable").writeBytes(
            cipher.seal(DataLayout.sessionPurpose("movable"), SessionCodec.encode(pinnedWithOldDraft).toByteArray()),
        )
        file("movable").writeBytes(
            cipher.seal(DataLayout.sessionPurpose("movable"), SessionCodec.encode(unpinnedWithNewDraft).toByteArray()),
        )
        store().saveIndex(SessionIndex(activeId = "movable", sessions = listOf(unpinnedWithNewDraft.summary())))

        val unpinReconciled = store().open()
        assertTrue("unpinned file kept per index tie-breaker", file("movable").exists())
        assertFalse("duplicate pinned file removed", pinnedFile("movable").exists())
        assertFalse(unpinReconciled.index.sessions.single { it.id == "movable" }.pinned)
        assertEquals("draft after unpin", (store().load("movable") as SessionStore.Loaded.Readable).session.draft)
        val allKept = layout.kept.listFiles { f -> f.name.startsWith("session-movable.") && f.name.endsWith(".enc") }.orEmpty().toSet()
        val newlyKept = (allKept - firstKept).single()
        val keptDecoded = SessionCodec.decode(cipher.open(DataLayout.sessionPurpose("movable"), newlyKept.readBytes()).toString(Charsets.UTF_8))
        assertEquals("draft before unpin", (keptDecoded as SessionCodec.Decoded.Readable).session.draft)
    }

    @Test
    fun scanBodyZeroesEveryDecryptedByteArrayAfterMatchingAndNonMatchingScans() {
        val openedBuffers = mutableListOf<ByteArray>()
        val trackingCipher = object : BlobCipher {
            override fun seal(purpose: String, plaintext: ByteArray): ByteArray = cipher.seal(purpose, plaintext)

            override fun open(purpose: String, blob: ByteArray): ByteArray =
                cipher.open(purpose, blob).also { openedBuffers += it }
        }
        val trackingStore = SessionStore(
            sessions = SealedDirectory(layout.sessions, DataLayout::sessionPurpose, trackingCipher, layout.kept, "session"),
            indexFile = SealedFile(layout.sessionIndex, DataLayout.SESSION_INDEX_PURPOSE, trackingCipher, layout.kept, "session-index"),
            pinnedSessions = SealedDirectory(layout.pinnedSessions, DataLayout::sessionPurpose, trackingCipher, layout.kept, "session"),
        )
        val c1 = ChatSession(id = "c1", createdAtMillis = now, modelId = "m", pinned = true)
            .copy(messages = listOf(message("u1", Role.USER, now, "Secret recipe for cardamom buns")))
        val c2 = ChatSession(id = "c2", createdAtMillis = now, modelId = "m")
            .copy(messages = listOf(message("u2", Role.USER, now, "Plain bread schedule")))
        trackingStore.save(c1)
        trackingStore.save(c2)

        openedBuffers.clear()
        val scratch = ChatSearchScratch()
        val query = checkNotNull(ChatSearchQuery.compile("cardamom"))
        val hit = trackingStore.scanBody("c1", query, scratch)
        val miss = trackingStore.scanBody("c2", query, scratch)
        query.wipe()

        assertEquals("Secret recipe for cardamom buns", hit)
        assertNull(miss)
        assertEquals(2, openedBuffers.size)
        for ((idx, buf) in openedBuffers.withIndex()) {
            assertTrue("decrypted buffer $idx must be completely zeroed after scanBody returns", buf.all { it == 0.toByte() })
        }
    }
}
