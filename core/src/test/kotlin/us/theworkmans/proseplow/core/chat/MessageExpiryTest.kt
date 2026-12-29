package us.theworkmans.proseplow.core.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import us.theworkmans.proseplow.core.chat.MessageLifetime.Companion.DAY_MILLIS
import us.theworkmans.proseplow.core.chat.MessageLifetime.Companion.HOUR_MILLIS

class MessageExpiryTest {

    private val now = 1_000 * DAY_MILLIS
    private val week = 7 * DAY_MILLIS

    private fun user(id: String, at: Long, text: String = id) = ChatMessage(id = id, role = Role.USER, text = text, createdAtMillis = at)

    private fun reply(id: String, at: Long) = ChatMessage(id = id, role = Role.ASSISTANT, text = id, createdAtMillis = at, modelId = "m")

    private fun chat(vararg messages: ChatMessage) =
        ChatSession(
            id = "c",
            title = ChatSession.deriveTitle(messages.firstOrNull { it.role == Role.USER }?.text.orEmpty()),
            createdAtMillis = 1,
            modelId = "m",
            messages = messages.toList(),
        )

    private fun expired(session: ChatSession, lifetime: MessageLifetime = MessageLifetime.SEVEN_DAYS, at: Long = now) =
        MessageExpiry.isExpired(session, lifetime, at)

    // --- The choices ---

    @Test
    fun `the eight choices and their limits`() {
        assertEquals(HOUR_MILLIS, MessageLifetime.ONE_HOUR.limitMillis)
        assertEquals(12 * HOUR_MILLIS, MessageLifetime.TWELVE_HOURS.limitMillis)
        assertEquals(24 * HOUR_MILLIS, MessageLifetime.TWENTY_FOUR_HOURS.limitMillis)
        assertEquals(3 * DAY_MILLIS, MessageLifetime.THREE_DAYS.limitMillis)
        assertEquals(7 * DAY_MILLIS, MessageLifetime.SEVEN_DAYS.limitMillis)
        assertEquals(30 * DAY_MILLIS, MessageLifetime.THIRTY_DAYS.limitMillis)
        assertEquals(90 * DAY_MILLIS, MessageLifetime.NINETY_DAYS.limitMillis)
        assertNull(MessageLifetime.NEVER.limitMillis)
        assertEquals(MessageLifetime.SEVEN_DAYS, MessageLifetime.DEFAULT)
    }

    @Test
    fun `stored hours name exactly the eight choices`() {
        assertEquals(listOf(1, 12, 24, 72, 168, 720, 2160, 0), MessageLifetime.entries.map { it.storedHours })
        for (lifetime in MessageLifetime.entries) {
            assertEquals(lifetime, MessageLifetime.fromStoredHours(lifetime.storedHours))
        }
        assertEquals(MessageLifetime.NEVER, MessageLifetime.fromStoredHours(0))
        for (bad in listOf(2, 3, 6, 48, -1, -168)) {
            assertNull("hours $bad", MessageLifetime.fromStoredHours(bad))
        }
    }

    @Test
    fun `legacy stored days migrate losslessly and reject non-choices`() {
        assertEquals(MessageLifetime.TWENTY_FOUR_HOURS, MessageLifetime.fromLegacyStoredDays(1))
        assertEquals(MessageLifetime.SEVEN_DAYS, MessageLifetime.fromLegacyStoredDays(7))
        assertEquals(MessageLifetime.THIRTY_DAYS, MessageLifetime.fromLegacyStoredDays(30))
        assertEquals(MessageLifetime.NINETY_DAYS, MessageLifetime.fromLegacyStoredDays(90))
        assertEquals(MessageLifetime.NEVER, MessageLifetime.fromLegacyStoredDays(0))
        for (bad in listOf(2, 3, 12, 24, 72, 168, -7, 365)) {
            assertNull("legacy days $bad", MessageLifetime.fromLegacyStoredDays(bad))
        }
    }

    @Test
    fun `shorter is a limit below the one before, or any limit after Never`() {
        val ordered = listOf(
            MessageLifetime.ONE_HOUR,
            MessageLifetime.TWELVE_HOURS,
            MessageLifetime.TWENTY_FOUR_HOURS,
            MessageLifetime.THREE_DAYS,
            MessageLifetime.SEVEN_DAYS,
            MessageLifetime.THIRTY_DAYS,
            MessageLifetime.NINETY_DAYS,
            MessageLifetime.NEVER,
        )
        for (i in ordered.indices) {
            for (j in ordered.indices) {
                assertEquals("${ordered[i]} vs ${ordered[j]}", i < j, ordered[i].isShorterThan(ordered[j]))
            }
        }
    }

    @Test
    fun `pinned chat lifetime choices map cleanly to stored hours and MessageLifetime`() {
        assertEquals(PinnedChatLifetime.UNTIL_UNPINNED, PinnedChatLifetime.DEFAULT)
        assertEquals(0, PinnedChatLifetime.UNTIL_UNPINNED.storedHours)
        assertNull(PinnedChatLifetime.UNTIL_UNPINNED.limitMillis)
        assertEquals(MessageLifetime.NEVER, PinnedChatLifetime.UNTIL_UNPINNED.asMessageLifetime)

        assertEquals(90 * 24, PinnedChatLifetime.NINETY_DAYS.storedHours)
        assertEquals(90 * DAY_MILLIS, PinnedChatLifetime.NINETY_DAYS.limitMillis)
        assertEquals(MessageLifetime.NINETY_DAYS, PinnedChatLifetime.NINETY_DAYS.asMessageLifetime)

        assertEquals(PinnedChatLifetime.UNTIL_UNPINNED, PinnedChatLifetime.fromStoredHours(0))
        assertEquals(PinnedChatLifetime.NINETY_DAYS, PinnedChatLifetime.fromStoredHours(90 * 24))
        for (bad in listOf(1, 12, 24, 168, 720, -1)) {
            assertNull("pinned hours $bad", PinnedChatLifetime.fromStoredHours(bad))
        }

        assertTrue(PinnedChatLifetime.NINETY_DAYS.isShorterThan(PinnedChatLifetime.UNTIL_UNPINNED))
        assertFalse(PinnedChatLifetime.UNTIL_UNPINNED.isShorterThan(PinnedChatLifetime.NINETY_DAYS))
        assertFalse(PinnedChatLifetime.NINETY_DAYS.isShorterThan(PinnedChatLifetime.NINETY_DAYS))
        assertFalse(PinnedChatLifetime.UNTIL_UNPINNED.isShorterThan(PinnedChatLifetime.UNTIL_UNPINNED))
    }

    // --- Whole-chat expiry from the first message ---

    @Test
    fun `a chat whose first message is within or exactly at the limit stays, one millisecond past it expires whole`() {
        val within = chat(user("u1", now - week + 1), reply("a1", now - week + 1), user("u2", now))
        assertFalse(expired(within))

        val atLimit = chat(user("u1", now - week), reply("a1", now - week), user("u2", now))
        assertFalse(expired(atLimit))

        // Even with a brand-new message sent right now, a first message 1 ms past the limit expires the whole chat.
        val past = chat(user("u1", now - week - 1), reply("a1", now - week - 1), user("u2", now), reply("a2", now))
        assertTrue(expired(past))
    }

    @Test
    fun `every finite interval measures strictly from the oldest message`() {
        val finite = MessageLifetime.entries.filter { it != MessageLifetime.NEVER }
        for (lifetime in finite) {
            val limit = checkNotNull(lifetime.limitMillis)
            assertFalse(lifetime.name, expired(chat(user("u1", now - limit), reply("a1", now)), lifetime))
            assertTrue(lifetime.name, expired(chat(user("u1", now - limit - 1), reply("a1", now)), lifetime))
        }
    }

    @Test
    fun `Never expires nothing however old`() {
        val session = chat(user("u1", 1), reply("a1", 1))
        assertFalse(expired(session, MessageLifetime.NEVER))
        assertFalse(MessageExpiry.fileExpired(0, MessageLifetime.NEVER, now))
        assertFalse(MessageExpiry.mayHaveExpired(null, MessageLifetime.NEVER, now))
    }

    @Test
    fun `a chat whose reply is being generated does not expire while streaming`() {
        val session = chat(user("u1", now - week - 1), reply("a1", now).copy(status = MessageStatus.STREAMING))
        assertFalse(expired(session))
    }

    @Test
    fun `a chat without messages is not judged by message rules`() {
        assertFalse(expired(chat().copy(draft = "typed long ago")))
    }

    @Test
    fun `the summary carries the oldest message date and the skip test follows it`() {
        val session = chat(user("u1", now - 3 * DAY_MILLIS), user("u2", now))
        assertEquals(now - 3 * DAY_MILLIS, session.summary().oldestMessageAtMillis)
        assertFalse(MessageExpiry.mayHaveExpired(now - week, MessageLifetime.SEVEN_DAYS, now))
        assertTrue(MessageExpiry.mayHaveExpired(now - week - 1, MessageLifetime.SEVEN_DAYS, now))
        assertTrue("unknown must be read", MessageExpiry.mayHaveExpired(null, MessageLifetime.SEVEN_DAYS, now))
        assertTrue("an undated message must be read", MessageExpiry.mayHaveExpired(0, MessageLifetime.SEVEN_DAYS, now))
        assertTrue("a future message date must be read and normalised", MessageExpiry.mayHaveExpired(now + 1, MessageLifetime.SEVEN_DAYS, now))
        assertTrue("a far-future message date must be read and normalised", MessageExpiry.mayHaveExpired(now + 365 * DAY_MILLIS, MessageLifetime.SEVEN_DAYS, now))
        assertFalse("Never skips future summaries too", MessageExpiry.mayHaveExpired(now + 365 * DAY_MILLIS, MessageLifetime.NEVER, now))
    }

    // --- Dates that cannot be used as they are ---

    @Test
    fun `an undated message takes its file's date, so the chat expires once the file does`() {
        val session = chat(user("u1", 0), user("u2", now))
        val recentFile = MessageExpiry.normalised(session, now, fileMillis = now - DAY_MILLIS)
        assertEquals(now - DAY_MILLIS, recentFile.messages[0].createdAtMillis)
        assertFalse(expired(recentFile))
        val oldFile = MessageExpiry.normalised(session, now, fileMillis = now - week - 1)
        assertTrue(expired(oldFile))
    }

    @Test
    fun `a message dated in the future counts as written now`() {
        val session = chat(user("u1", now + 365 * DAY_MILLIS))
        val normalised = MessageExpiry.normalised(session, now, fileMillis = now)
        assertEquals(now, normalised.messages[0].createdAtMillis)
        assertSame("nothing to change is the same object", normalised, MessageExpiry.normalised(normalised, now, now))
    }

    @Test
    fun `a file date in the future is no better than now`() {
        val normalised = MessageExpiry.normalised(chat(user("u1", 0)), now, fileMillis = now + DAY_MILLIS)
        assertEquals(now, normalised.messages[0].createdAtMillis)
    }

    @Test
    fun `the file rule is strict at the limit, and the oldest message date dates the file`() {
        assertFalse(MessageExpiry.fileExpired(now - HOUR_MILLIS, MessageLifetime.ONE_HOUR, now))
        assertTrue(MessageExpiry.fileExpired(now - HOUR_MILLIS - 1, MessageLifetime.ONE_HOUR, now))
        assertFalse(MessageExpiry.fileExpired(now - week, MessageLifetime.SEVEN_DAYS, now))
        assertTrue(MessageExpiry.fileExpired(now - week - 1, MessageLifetime.SEVEN_DAYS, now))
        assertEquals(5L, MessageExpiry.oldestMessageMillis(chat(user("u1", 5), reply("a1", now))))
        assertNull("undated message leaves oldest unknown until normalised", MessageExpiry.oldestMessageMillis(chat(user("u1", 0), reply("a1", now))))
        assertNull(MessageExpiry.oldestMessageMillis(chat()))
    }
}
