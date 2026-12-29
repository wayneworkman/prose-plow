package us.theworkmans.proseplow.core.chat

/**
 * How long a chat is kept after its first message: one age limit for every chat, chosen in the
 * security settings.
 *
 * @property hours the limit in hours, or null for [NEVER].
 */
enum class MessageLifetime(val hours: Int?) {
    ONE_HOUR(1),
    TWELVE_HOURS(12),
    TWENTY_FOUR_HOURS(24),
    THREE_DAYS(3 * 24),
    SEVEN_DAYS(7 * 24),
    THIRTY_DAYS(30 * 24),
    NINETY_DAYS(90 * 24),
    NEVER(null),
    ;

    /** The limit in milliseconds, or null for [NEVER]. */
    val limitMillis: Long? get() = hours?.let { it * HOUR_MILLIS }

    /** The number stored for this choice: its hours, and [NEVER_STORED] for [NEVER]. */
    val storedHours: Int get() = hours ?: NEVER_STORED

    /**
     * True when changing from [other] to this deletes chats now that [other] would have kept:
     * this has a limit, and [other] has none or a longer one. Such a change asks for
     * confirmation.
     */
    fun isShorterThan(other: MessageLifetime): Boolean {
        val mine = limitMillis ?: return false
        val theirs = other.limitMillis ?: return true
        return mine < theirs
    }

    companion object {
        /** The choice of a new installation, and of a file that does not name one. */
        val DEFAULT: MessageLifetime = SEVEN_DAYS

        /** What [NEVER] is stored as. */
        const val NEVER_STORED: Int = 0

        const val HOUR_MILLIS: Long = 60 * 60 * 1000L
        const val DAY_MILLIS: Long = 24 * HOUR_MILLIS

        /** The choice stored as [hours], or null when no choice is stored as that number. */
        fun fromStoredHours(hours: Int): MessageLifetime? = entries.firstOrNull { it.storedHours == hours }

        /**
         * The choice stored in a file written before sub-day choices existed (`messageLifetimeDays`:
         * 1, 7, 30, 90 or 0), or null when [days] was not one of those choices.
         */
        fun fromLegacyStoredDays(days: Int): MessageLifetime? = when (days) {
            1 -> TWENTY_FOUR_HOURS
            7 -> SEVEN_DAYS
            30 -> THIRTY_DAYS
            90 -> NINETY_DAYS
            NEVER_STORED -> NEVER
            else -> null
        }
    }
}

/**
 * How long a pinned chat is kept after its first message: exempt from regular chat expiry until
 * unpinned ([UNTIL_UNPINNED], the default), or subject to a hard 90-day ceiling ([NINETY_DAYS]),
 * chosen in the security settings.
 *
 * @property hours the limit in hours, or null for [UNTIL_UNPINNED].
 */
enum class PinnedChatLifetime(val hours: Int?) {
    NINETY_DAYS(90 * 24),
    UNTIL_UNPINNED(null),
    ;

    /** The limit in milliseconds, or null for [UNTIL_UNPINNED]. */
    val limitMillis: Long? get() = hours?.let { it * MessageLifetime.HOUR_MILLIS }

    /** The number stored for this choice: its hours, and [UNTIL_UNPINNED_STORED] for [UNTIL_UNPINNED]. */
    val storedHours: Int get() = hours ?: UNTIL_UNPINNED_STORED

    /** This ceiling expressed as a [MessageLifetime] for [MessageExpiry]. */
    val asMessageLifetime: MessageLifetime
        get() = when (this) {
            NINETY_DAYS -> MessageLifetime.NINETY_DAYS
            UNTIL_UNPINNED -> MessageLifetime.NEVER
        }

    /**
     * True when changing from [other] to this deletes pinned chats now that [other] would have
     * kept: this has a limit, and [other] has none or a longer one. Such a change asks for
     * confirmation.
     */
    fun isShorterThan(other: PinnedChatLifetime): Boolean =
        asMessageLifetime.isShorterThan(other.asMessageLifetime)

    companion object {
        /** The choice of a new installation, and of a file that does not name one. */
        val DEFAULT: PinnedChatLifetime = UNTIL_UNPINNED

        /** What [UNTIL_UNPINNED] is stored as. */
        const val UNTIL_UNPINNED_STORED: Int = 0

        /** The choice stored as [hours], or null when no choice is stored as that number. */
        fun fromStoredHours(hours: Int): PinnedChatLifetime? = entries.firstOrNull { it.storedHours == hours }
    }
}

/**
 * The rules by which chats expire, on a chat that has been decrypted. Pure: the caller supplies
 * the trusted time ([TrustedTime]) and whatever it knows of the chat's file.
 *
 * The unit of expiry is the whole chat, measured strictly from the date of its first (oldest)
 * message. Once the oldest message is older than the limit, the entire chat (every message and
 * any unsent draft) expires together, bounding how long any conversation context can remain on
 * disk.
 */
object MessageExpiry {

    /**
     * [session] with every message date made usable for [isExpired], or the very same object when
     * nothing needed it:
     * - a date of 0 (a message stored without one) becomes [fileMillis], the date of the chat's
     *   file, so that such a message expires once its file is past the limit and not before;
     * - a date after [nowMillis] (stamped by a clock that was ahead, or a file date that is)
     *   becomes [nowMillis], so that it starts to age now instead of living until that date.
     *
     * A caller that stores the result keeps these dates from then on.
     */
    fun normalised(session: ChatSession, nowMillis: Long, fileMillis: Long): ChatSession {
        if (session.messages.none { it.createdAtMillis <= 0 || it.createdAtMillis > nowMillis }) return session
        val fileDate = fileMillis.coerceIn(0, nowMillis.coerceAtLeast(0))
        return session.copy(
            messages = session.messages.map { message ->
                when {
                    message.createdAtMillis <= 0 -> message.copy(createdAtMillis = fileDate)
                    message.createdAtMillis > nowMillis -> message.copy(createdAtMillis = nowMillis)
                    else -> message
                }
            },
        )
    }

    /**
     * True when [session] as a whole has expired under [lifetime] at [nowMillis]: [lifetime] has
     * a limit, no reply is being generated, [session] has at least one message, and its first
     * (oldest) message is strictly older than the limit.
     *
     * "Older than" is strict: a chat whose first message is exactly at the limit stays. A chat
     * whose reply is being generated never expires while it streams (it is checked as soon as
     * the reply has ended), and a chat without messages is not judged here: it has no first
     * message to date it by, and goes by its file's date instead. Dates are taken as they are;
     * see [normalised].
     */
    fun isExpired(session: ChatSession, lifetime: MessageLifetime, nowMillis: Long): Boolean {
        val limit = lifetime.limitMillis ?: return false
        if (session.isGenerating || session.messages.isEmpty()) return false
        val firstMessageMillis = session.messages.minOf { it.createdAtMillis }
        return olderThan(firstMessageMillis, limit, nowMillis)
    }

    /**
     * True when a file dated [fileMillis] is past [lifetime] at [nowMillis]. A chat's file is
     * dated by its first (oldest) message ([oldestMessageMillis]), so this is the rule by which
     * a whole chat expires without being decrypted. Never true for [MessageLifetime.NEVER].
     */
    fun fileExpired(fileMillis: Long, lifetime: MessageLifetime, nowMillis: Long): Boolean {
        val limit = lifetime.limitMillis ?: return false
        return olderThan(fileMillis, limit, nowMillis)
    }

    /**
     * True when a chat whose oldest message is dated [oldestMessageMillis] (null: not known, or
     * a chat without messages) may have expired or carries a future date that must be normalised
     * under [lifetime] at [nowMillis], so that it has to be checked. False only when its oldest
     * message is known to lie in `1..nowMillis` and within the limit.
     */
    fun mayHaveExpired(oldestMessageMillis: Long?, lifetime: MessageLifetime, nowMillis: Long): Boolean {
        val limit = lifetime.limitMillis ?: return false
        if (oldestMessageMillis == null || oldestMessageMillis <= 0 || oldestMessageMillis > nowMillis) return true
        return olderThan(oldestMessageMillis, limit, nowMillis)
    }

    /** Exact `nowMillis - thenMillis > limitMillis` without signed 64-bit overflow for non-negative [limitMillis]. */
    private fun olderThan(thenMillis: Long, limitMillis: Long, nowMillis: Long): Boolean {
        if (thenMillis >= nowMillis) return false
        if (nowMillis < Long.MIN_VALUE + limitMillis) return false
        return thenMillis < nowMillis - limitMillis
    }

    /**
     * The date of the first (oldest) message of [session], when every message in [session] has a
     * positive date, or null when [session] has no messages or holds an undated message.
     */
    fun oldestMessageMillis(session: ChatSession): Long? =
        session.messages.minOfOrNull { it.createdAtMillis }?.takeIf { it > 0 }
}
