package us.theworkmans.proseplow.chat

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import us.theworkmans.proseplow.AppSession
import us.theworkmans.proseplow.DataLayout
import us.theworkmans.proseplow.SessionFixture
import us.theworkmans.proseplow.close
import us.theworkmans.proseplow.core.chat.MessageLifetime
import us.theworkmans.proseplow.core.chat.MessageLifetime.Companion.DAY_MILLIS
import us.theworkmans.proseplow.core.chat.MessageLifetime.Companion.HOUR_MILLIS
import us.theworkmans.proseplow.core.chat.PinnedChatLifetime
import us.theworkmans.proseplow.core.chat.SequentialIds
import us.theworkmans.proseplow.core.model.ModelCatalog
import us.theworkmans.proseplow.data.ExpiredFiles
import us.theworkmans.proseplow.data.ModelMemoryFiles
import us.theworkmans.proseplow.data.SealedDirectory
import us.theworkmans.proseplow.data.SealedFile
import us.theworkmans.proseplow.data.SessionIndex
import us.theworkmans.proseplow.data.SessionStore
import us.theworkmans.proseplow.openSession
import java.io.File

/**
 * Whole-chat expiry measured from the chat's first message in an unlocked session, through the
 * real stores and writer with a scripted engine on virtual time: at the unlock, when a chat is
 * opened, on the periodic timer, when the setting is shortened, and around a reply that is being
 * written.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MessageExpiryChatTest {

    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var app: SessionFixture
    private val week = 7 * DAY_MILLIS

    private fun TestScope.unlocked(expiryIntervalMillis: Long? = null): AppSession {
        if (!::app.isInitialized) app = SessionFixture(temp.root, testScheduler)
        val session = if (expiryIntervalMillis == null) {
            app.open()
        } else {
            AppSession(app.cipher, app.layout, app.engine, app.models, app.dispatcher, app.dispatcher, app.clock, SequentialIds("t-"), expiryIntervalMillis = expiryIntervalMillis)
        }
        runCurrent()
        return session
    }

    private val AppSession.state: ChatState get() = chat.state.value

    private fun TestScope.exchange(session: AppSession, text: String, reply: String = "An answer to $text") {
        app.engine.enqueueReply(listOf(reply))
        assertTrue(session.chat.send(session.state.open.id, text))
        runCurrent()
    }

    private suspend fun AppSession.nextNotice(): ChatNotice? = withTimeoutOrNull(1) { chat.notices.first() }

    @Test
    fun aChatWhoseFirstMessageExpiredBeforeUnlockIsDeletedWholeEvenWithRecentMessages() = runTest {
        val first = unlocked()
        exchange(first, "First question")
        app.clock.advance(6 * DAY_MILLIS)
        exchange(first, "Recent follow-up")
        val expiredId = first.state.open.id

        first.chat.newChat()
        exchange(first, "Fresh chat")
        val freshId = first.state.open.id
        first.close()

        app.clock.advance(DAY_MILLIS + 1)
        val second = unlocked()
        assertNull("the whole chat is gone, recent follow-up included", app.stored(expiredId))
        assertEquals(listOf(freshId), second.state.chats.map { it.id })
        assertEquals(freshId, second.openSession.id)
        second.close()
    }

    @Test
    fun aChatDoesNotExpireWhileItsReplyIsWrittenAndExpiresWholeAsSoonAsItEnds() = runTest {
        val session = unlocked()
        exchange(session, "Old first question")
        val id = session.state.open.id
        app.clock.advance(week + 1)
        val forgotten = app.engine.forgetCount
        app.engine.enqueueReply(listOf("Slow ", "answer"), millisBetween = 100)
        assertTrue(session.chat.send(id, "New question"))
        runCurrent()
        advanceTimeBy(100)
        runCurrent()

        session.chat.expireMessages()
        runCurrent()
        assertEquals("nothing is removed from a chat whose reply is being written", 4, session.openSession.messages.size)
        assertEquals(forgotten, app.engine.forgetCount)

        advanceTimeBy(200)
        runCurrent()
        assertNull(session.state.turn)
        assertNotEquals(id, session.state.open.id)
        assertTrue("the whole chat expired once its reply ended", session.openSession.messages.isEmpty())
        assertNull(app.stored(id))
        assertEquals("the engine forgets the conversation of the expired chat", forgotten + 1, app.engine.forgetCount)
        session.close()
    }

    @Test
    fun aChatThatExpiresWholeWhileUnlockedIsDeletedQuietlyAndTheEngineForgetsIt() = runTest {
        val session = unlocked()
        exchange(session, "Soon gone")
        val gone = session.state.open.id
        session.chat.newChat()
        app.clock.advance(week + 1)
        val forgotten = app.engine.forgetCount

        session.chat.expireMessages()
        runCurrent()

        assertTrue(session.state.chats.none { it.id == gone })
        assertNull(app.stored(gone))
        assertNull("nothing is said about it", session.nextNotice())
        assertEquals(forgotten + 1, app.engine.forgetCount)
        session.close()
    }

    @Test
    fun theChatOnScreenThatExpiresWholeDeletesItsDraftAndGivesWayToAFreshEmptyChat() = runTest {
        val session = unlocked()
        exchange(session, "On screen")
        val gone = session.state.open.id
        val model = session.openSession.modelId
        session.chat.setDraft(gone, "unsent draft belonging to the expired chat")
        app.clock.advance(week + 1)
        session.chat.expireMessages()
        runCurrent()

        val replacement = session.openSession
        assertNotEquals(gone, replacement.id)
        assertEquals(model, replacement.modelId)
        assertTrue(replacement.messages.isEmpty())
        assertEquals("the draft of the expired chat is deleted with it", "", replacement.draft)
        assertTrue(session.state.chats.isEmpty())
        assertNull(app.stored(gone))
        session.close()
    }

    @Test
    fun theTimerDeletesExpiredOneHourChatsPromptlyWhileTheSessionLives() = runTest {
        val session = unlocked(expiryIntervalMillis = ChatController.EXPIRY_INTERVAL_MILLIS)
        session.changeMessageLifetime(MessageLifetime.ONE_HOUR)
        exchange(session, "One hour chat")
        val id = session.state.open.id
        app.clock.advance(HOUR_MILLIS + 1)
        advanceTimeBy(ChatController.EXPIRY_INTERVAL_MILLIS - 1)
        runCurrent()
        assertEquals(1, session.state.chats.size)
        advanceTimeBy(2)
        runCurrent()
        assertTrue(session.state.chats.isEmpty())
        assertNull(app.stored(id))
        session.close()
    }

    @Test
    fun openingAStoredChatWhoseFirstMessageExpiredDeletesItAndReportsChatGone() = runTest {
        val first = unlocked()
        exchange(first, "First message")
        app.clock.advance(3 * DAY_MILLIS)
        exchange(first, "Newer message in same chat")
        val stored = first.state.open.id
        first.chat.newChat()
        exchange(first, "Another chat")
        val other = first.state.open.id
        first.close()

        // Not expired yet at unlock; stored is not loaded into memory.
        val second = unlocked()
        app.clock.advance(4 * DAY_MILLIS + 1)
        second.chat.openChat(stored)
        runCurrent()
        assertEquals(other, second.state.open.id)
        assertTrue(second.state.chats.none { it.id == stored })
        assertNull(app.stored(stored))
        assertEquals(ChatNotice.CHAT_GONE, second.nextNotice())
        second.close()
    }

    @Test
    fun openingAnAlreadyLoadedChatThatExpiredInMemoryDeletesItAndReportsChatGone() = runTest {
        val session = unlocked()
        session.changeMessageLifetime(MessageLifetime.TWELVE_HOURS)
        exchange(session, "Chat A")
        val chatA = session.state.open.id
        session.chat.newChat()
        app.clock.advance(6 * HOUR_MILLIS)
        exchange(session, "Chat B")
        val chatB = session.state.open.id

        // Advance past Chat A's 12h lifetime while Chat B is still only 6h+ old.
        app.clock.advance(6 * HOUR_MILLIS + 1)
        session.chat.openChat(chatA)
        runCurrent()

        assertEquals(chatB, session.state.open.id)
        assertEquals(listOf(chatB), session.state.chats.map { it.id })
        assertNull(app.stored(chatA))
        assertEquals(ChatNotice.CHAT_GONE, session.nextNotice())
        session.close()
    }

    @Test
    fun aStoredChatNotInMemoryIsDeletedByThePassWhenItsFirstMessageExpires() = runTest {
        val first = unlocked()
        exchange(first, "Old first question")
        app.clock.advance(3 * DAY_MILLIS)
        exchange(first, "Newer follow-up")
        val stored = first.state.open.id
        first.chat.newChat()
        app.clock.advance(2 * DAY_MILLIS)
        exchange(first, "Younger chat")
        val younger = first.state.open.id
        first.close()

        val second = unlocked()
        app.clock.advance(2 * DAY_MILLIS + 1)
        second.chat.expireMessages()
        second.chat.flush()
        runCurrent()
        assertEquals(listOf(younger), second.state.chats.map { it.id })
        assertNull(app.stored(stored))
        second.close()
    }

    @Test
    fun shorteningTheSettingDeletesOlderChatsAtOnceAndNeverKeepsEverything() = runTest {
        val session = unlocked()
        exchange(session, "Four days old")
        app.clock.advance(2 * DAY_MILLIS)
        exchange(session, "Still in the four-day-old chat")
        app.clock.advance(2 * DAY_MILLIS)
        session.changeMessageLifetime(MessageLifetime.NEVER)
        app.clock.advance(400 * DAY_MILLIS)
        session.chat.expireMessages()
        runCurrent()
        assertEquals("Never removes nothing", 4, session.openSession.messages.size)

        session.changeMessageLifetime(MessageLifetime.THREE_DAYS)
        runCurrent()
        assertTrue(session.openSession.messages.isEmpty())
        assertEquals(MessageLifetime.THREE_DAYS, session.messageLifetime)
        session.close()
    }

    /**
     * Regression for Defect 2: upgrading with `lifetime = NEVER` and a legacy active chat whose
     * file was dated by its newest message (`day 20`) and whose index entry lacked
     * `oldestMessageAtMillis` (`null`), then switching `NEVER -> THIRTY_DAYS` on `day 25` and
     * locking without editing the chat, must re-stamp `sessions/<id>.enc` to `firstMessageMillis`
     * (`day 1`) and record `oldestMessageAtMillis` in the index so locked clean-up deletes it
     * right after `day 1 + 30 days`.
     */
    @Test
    fun switchingFromNeverToFiniteLifetimeRestampsInMemoryLegacyChatFileToFirstMessage() = runTest {
        val setup = unlocked()
        setup.changeMessageLifetime(MessageLifetime.NEVER)
        val firstMessageAt = app.clock.nowMillis()
        exchange(setup, "Day 1 first message")
        app.clock.advance(19 * DAY_MILLIS)
        val newestMessageAt = app.clock.nowMillis()
        exchange(setup, "Day 20 follow-up")
        val id = setup.state.open.id
        val summary = setup.openSession.summary()
        setup.close()

        // Plant legacy v0.3.0 disk state: file dated by newest message, index summary without oldestMessageAtMillis.
        val chatFile = File(app.layout.sessions, "$id.enc")
        assertTrue(chatFile.setLastModified(newestMessageAt))
        val rawStore = SessionStore(
            sessions = SealedDirectory(app.layout.sessions, DataLayout::sessionPurpose, app.cipher, app.layout.kept, "session"),
            indexFile = SealedFile(app.layout.sessionIndex, DataLayout.SESSION_INDEX_PURPOSE, app.cipher, app.layout.kept, "session-index"),
        )
        rawStore.saveIndex(SessionIndex(activeId = id, sessions = listOf(summary.copy(oldestMessageAtMillis = null))))

        // Advance to day 25 and unlock while still on NEVER: active chat is loaded into ChatController.sessions.
        app.clock.advance(5 * DAY_MILLIS)
        val upgraded = unlocked()
        assertEquals(id, upgraded.openSession.id)
        assertEquals(newestMessageAt, chatFile.lastModified())

        // Switch NEVER -> 30 days in Settings and lock without sending any message in the chat.
        upgraded.changeMessageLifetime(MessageLifetime.THIRTY_DAYS)
        runCurrent()
        assertEquals(firstMessageAt, upgraded.state.chats.single { it.id == id }.oldestMessageAtMillis)
        upgraded.close()

        assertEquals("session file was re-stamped to firstMessageAt", firstMessageAt, chatFile.lastModified())
        assertEquals(firstMessageAt, rawStore.open().index.sessions.single { it.id == id }.oldestMessageAtMillis)

        // Locked sweep at firstMessageAt + 30 days (boundary) keeps it; 1 second later deletes it!
        val sweep = ExpiredFiles(
            app.layout.sessions,
            app.layout.kept,
            app.layout.sessionIndex,
            ModelMemoryFiles(app.layout.modelMemory, app.layout.sessions),
        )
        sweep.sweep(MessageLifetime.THIRTY_DAYS.storedHours, firstMessageAt + 30 * DAY_MILLIS)
        assertTrue(chatFile.exists())
        sweep.sweep(MessageLifetime.THIRTY_DAYS.storedHours, firstMessageAt + 30 * DAY_MILLIS + 1_000)
        assertFalse("deleted right after 30 days from first message, not 30 days from day 20", chatFile.exists())
    }

    /** A session as the lock opens one, handed the readable copy of the limit, [lockedHours]. */
    private fun TestScope.unlockedWithCopy(lockedHours: Int): AppSession {
        val session = AppSession(
            app.cipher, app.layout, app.engine, app.models, app.dispatcher, app.dispatcher, app.clock, SequentialIds("c$lockedHours-"),
            lockedMessageLifetimeHours = lockedHours,
        )
        runCurrent()
        return session
    }

    /** One chat with one exchange, ten days old by the time this returns; then the session is closed. */
    private suspend fun TestScope.aTenDayOldChat(): String {
        val first = unlocked()
        first.changeMessageLifetime(MessageLifetime.NEVER)
        exchange(first, "Ten days old")
        val id = first.state.open.id
        runCurrent()
        first.close()
        app.clock.advance(10 * DAY_MILLIS)
        return id
    }

    private fun storedSettings(): String =
        app.cipher.open(DataLayout.SETTINGS_PURPOSE, app.layout.settings.readBytes()).toString(Charsets.UTF_8)

    /**
     * Settings that cannot be read must never make the default delete what the user chose to
     * keep: the limit is the lock's readable copy, Never here, which then stays as it was, and
     * the settings get it back with their next change.
     */
    @Test
    fun unreadableSettingsTakeTheLocksCopyAndNeverDeletesNothing() = runTest {
        val id = aTenDayOldChat()
        app.layout.settings.writeBytes(byteArrayOf(1, 2, 3))

        val session = unlockedWithCopy(lockedHours = 0)
        assertEquals(2, session.openSession.messages.size)
        assertEquals("what the lock is told, and so writes back: the copy as it was", 0, session.messageLifetimeHours)
        session.chat.expireMessages()
        runCurrent()
        assertEquals(2, app.stored(id)!!.messages.size)

        session.settings.update(urgent = true) { it.withSystemPrompt(ModelCatalog.default.id, "Be brief.") }
        session.close()
        assertTrue("the settings agree with the copy again", storedSettings().contains("\"messageLifetimeHours\":0"))
    }

    @Test
    fun unreadableSettingsWithACopyOfThirtyDaysUseThirty() = runTest {
        val id = aTenDayOldChat()
        app.layout.settings.writeBytes(byteArrayOf(1, 2, 3))
        val session = unlockedWithCopy(lockedHours = 720)
        assertEquals(2, app.stored(id)!!.messages.size)
        assertEquals(720, session.messageLifetimeHours)
        session.close()
    }

    @Test
    fun aStoredLimitThatIsNotAChoiceIsTreatedAsUnreadable() = runTest {
        val id = aTenDayOldChat()
        val text = """{"schemaVersion":1,"settings":{"systemPrompts":{},"models":{},"messageLifetimeHours":2}}"""
        app.layout.settings.writeBytes(app.cipher.seal(DataLayout.SETTINGS_PURPOSE, text.toByteArray()))
        val session = unlockedWithCopy(lockedHours = 720)
        assertEquals(2, app.stored(id)!!.messages.size)
        assertEquals(720, session.messageLifetimeHours)
        session.close()
    }

    @Test
    fun readableSettingsWithoutALimitMeanSevenDaysWhateverTheCopySays() = runTest {
        val id = aTenDayOldChat()
        val text = """{"schemaVersion":1,"settings":{"systemPrompts":{},"models":{}}}"""
        app.layout.settings.writeBytes(app.cipher.seal(DataLayout.SETTINGS_PURPOSE, text.toByteArray()))
        val session = unlockedWithCopy(lockedHours = 720)
        assertNull("seven days: the ten-day-old chat is gone", app.stored(id))
        assertEquals(168, session.messageLifetimeHours)
        session.close()
    }

    /** How long ago a chat changed is measured on the clock it was dated by, not on the phone's wall clock. */
    @Test
    fun theDrawerMeasuresAgainstTheTrustedTime() = runTest {
        val session = unlocked()
        app.clock.advance(12_345)
        assertEquals(app.clock.now, session.chat.nowMillis())
        session.close()
    }

    @Test
    fun pinnedChatsBypassRegularExpiryAcrossTimersUnlocksAndShorteningUntilPinnedCeilingApplies() = runTest {
        val first = unlocked(expiryIntervalMillis = ChatController.EXPIRY_INTERVAL_MILLIS)
        exchange(first, "Pinned reference")
        val pinnedId = first.state.open.id
        first.chat.setPinned(pinnedId, pinned = true)
        first.chat.newChat()
        exchange(first, "Ephemeral chat")
        val ephemeralId = first.state.open.id
        runCurrent()

        assertTrue(File(app.layout.pinnedSessions, "$pinnedId.enc").exists())
        assertFalse(File(app.layout.sessions, "$pinnedId.enc").exists())

        // Advance 30 days and shorten regular chat lifetime to 1 hour: ephemeral chat dies, pinned chat survives!
        app.clock.advance(30 * DAY_MILLIS)
        first.changeMessageLifetime(MessageLifetime.ONE_HOUR)
        advanceTimeBy(ChatController.EXPIRY_INTERVAL_MILLIS + 10)
        runCurrent()
        assertEquals(listOf(pinnedId), first.state.chats.map { it.id })
        assertNull(app.stored(ephemeralId))
        assertEquals(2, app.stored(pinnedId)!!.messages.size)
        first.close()

        // Locked sweep under 1-hour regular lifetime + Until unpinned leaves pinned chat untouched.
        ExpiredFiles(
            app.layout.sessions,
            app.layout.kept,
            app.layout.sessionIndex,
            ModelMemoryFiles(app.layout.modelMemory, app.layout.sessions, app.layout.pinnedSessions),
            app.layout.pinnedSessions,
        ).sweep(MessageLifetime.ONE_HOUR.storedHours, app.clock.nowMillis(), PinnedChatLifetime.UNTIL_UNPINNED.storedHours)
        assertTrue(File(app.layout.pinnedSessions, "$pinnedId.enc").exists())

        // Unlocking and advancing past 90 days still keeps it while Until unpinned, and deletes it once 90-day ceiling is chosen.
        val second = unlocked()
        app.clock.advance(65 * DAY_MILLIS)
        second.chat.expireMessages()
        runCurrent()
        assertEquals(listOf(pinnedId), second.state.chats.map { it.id })

        second.changePinnedChatLifetime(PinnedChatLifetime.NINETY_DAYS)
        runCurrent()
        assertTrue(second.state.chats.isEmpty())
        assertNull(app.stored(pinnedId))
        second.close()
    }
}
