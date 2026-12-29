package us.theworkmans.proseplow.core.tools

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import us.theworkmans.proseplow.core.prompt.PromptWhitespace
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.zone.ZoneRules
import java.util.Locale

/**
 * Where a recurring scheduled prompt created by a model delivers its prompt each time it runs.
 *
 * Model tool calls are strictly confined to [OWN] (continuing the calling chat) or [NEW] (opening
 * a fresh chat on each scheduled run); any other value (such as another chat's identifier or title)
 * is rejected so a model can never cross chat boundaries.
 */
enum class ScheduleTargetContext(val wireValue: String) {
    /** Continues the chat from which `schedule_create` was called. */
    OWN("own"),

    /** Creates a separate new chat each time the schedule runs. */
    NEW("new"),
    ;

    companion object {
        /** Parses `"own"` (or blank/null) and `"new"`; returns null for any other value. */
        fun parse(raw: String?): ScheduleTargetContext? {
            val normalized = raw?.trim()?.lowercase(Locale.US).orEmpty()
            return when (normalized) {
                "", "own" -> OWN
                "new" -> NEW
                else -> null
            }
        }
    }
}

/**
 * Pure-Kotlin recurrence definition for a background scheduled prompt, serialisable both inside
 * `files/schedules.enc` (under the master data key) and inside `files/armed-jobs/schedule.json`
 * (where only non-secret recurrence timing fields are stored so locked re-arming and reboot
 * recovery need not decrypt `schedules.enc`).
 *
 * Local wall-clock calculations resolve Daylight Saving Time transitions deterministically via
 * [ZoneRules]:
 * - **Spring-forward gap** (a non-existent local hour such as `02:30` when clocks jump from `02:00`
 *   to `03:00`): fires once at the transition instant (`03:00`), never skipping the day.
 * - **Fall-back overlap** (a repeated local hour such as `01:30` when clocks fall back from `02:00`
 *   to `01:00`): maps `(LocalDate, hour, minute)` uniquely to the first occurrence (`offsetBefore`),
 *   never double-firing on the second pass of that hour.
 */
@Serializable
sealed interface ScheduleCadence {

    /** Short wire type identifier (`"daily"`, `"weekly"`, `"every_n_hours"`, `"cron"`). */
    val wireKind: String

    /** True when all fields satisfy bounds and at least one future occurrence exists. */
    fun isValid(): Boolean

    /** Concise human-readable English description of this cadence. */
    fun describe(): String

    /**
     * Computes the earliest scheduled epoch-millisecond timestamp strictly greater than
     * [afterMillis] in [zone], or null if this cadence is invalid or matches no calendar date.
     *
     * @param anchorWallMillis optional schedule creation epoch milliseconds used to anchor
     *   [EveryNHours] intervals deterministically across re-arms and reboots.
     */
    fun nextFireAfter(
        afterMillis: Long,
        zone: ZoneId,
        anchorWallMillis: Long? = null,
    ): Long?

    /**
     * Computes the next future fire timestamp when re-arming a schedule that just fired for
     * [scheduledFireMillis] at wall-clock [nowMillis].
     *
     * Enforces both a 15-minute minimum spacing from [scheduledFireMillis] and a 60-second minimum
     * gap after [nowMillis] so early alarm jitter or rapid re-entry can never double-fire the same
     * slot, while coalescing overdue missed slots into a single future occurrence.
     */
    fun nextFireAfterReArm(
        nowMillis: Long,
        scheduledFireMillis: Long,
        zone: ZoneId,
        anchorWallMillis: Long? = null,
    ): Long? {
        val searchAfter = maxOf(
            nowMillis + MIN_REARM_NOW_GAP_MILLIS,
            scheduledFireMillis + MIN_SCHEDULE_INTERVAL_MILLIS,
        ) - 1L
        return nextFireAfter(
            afterMillis = searchAfter,
            zone = zone,
            anchorWallMillis = anchorWallMillis,
        )
    }

    /** Fires once every calendar day at local 24-hour [hour]:[minute] (`00:00` to `23:59`). */
    @Serializable
    @SerialName("daily")
    data class Daily(
        val hour: Int,
        val minute: Int,
    ) : ScheduleCadence {
        override val wireKind: String get() = KIND_DAILY

        override fun isValid(): Boolean = hour in 0..23 && minute in 0..59

        override fun describe(): String = "Daily at ${formatHourMinute(hour, minute)}"

        override fun nextFireAfter(
            afterMillis: Long,
            zone: ZoneId,
            anchorWallMillis: Long?,
        ): Long? {
            if (!isValid()) return null
            val rules = zone.rules
            val startDate = Instant.ofEpochMilli(afterMillis).atZone(zone).toLocalDate().minusDays(1)
            for (offset in 0L..3L) {
                val candidate = resolveLocalInstantMillis(startDate.plusDays(offset), hour, minute, rules)
                if (candidate > afterMillis) return candidate
            }
            return null
        }
    }

    /**
     * Fires on the selected ISO days of the week ([daysIso], `1`=Monday through `7`=Sunday) at
     * local 24-hour [hour]:[minute].
     */
    @Serializable
    @SerialName("weekly")
    data class Weekly(
        val daysIso: Set<Int>,
        val hour: Int,
        val minute: Int,
    ) : ScheduleCadence {
        override val wireKind: String get() = KIND_WEEKLY

        /** Selected [DayOfWeek] values in Monday..Sunday order. */
        val daysOfWeek: Set<DayOfWeek>
            get() = daysIso.filter { it in 1..7 }.sorted().mapTo(LinkedHashSet()) { DayOfWeek.of(it) }

        override fun isValid(): Boolean =
            daysIso.isNotEmpty() && daysIso.all { it in 1..7 } && hour in 0..23 && minute in 0..59

        override fun describe(): String {
            val sortedDays = daysIso.filter { it in 1..7 }.sorted()
            val names = sortedDays.joinToString(", ") { shortDayName(it) }
            return "Weekly on $names at ${formatHourMinute(hour, minute)}"
        }

        override fun nextFireAfter(
            afterMillis: Long,
            zone: ZoneId,
            anchorWallMillis: Long?,
        ): Long? {
            if (!isValid()) return null
            val rules = zone.rules
            val startDate = Instant.ofEpochMilli(afterMillis).atZone(zone).toLocalDate().minusDays(1)
            for (offset in 0L..10L) {
                val date = startDate.plusDays(offset)
                if (date.dayOfWeek.value !in daysIso) continue
                val candidate = resolveLocalInstantMillis(date, hour, minute, rules)
                if (candidate > afterMillis) return candidate
            }
            return null
        }

        companion object {
            /** Constructs a [Weekly] cadence from [DayOfWeek] values in canonical ISO order. */
            fun of(days: Collection<DayOfWeek>, hour: Int, minute: Int): Weekly =
                Weekly(
                    daysIso = days.map { it.value }.sorted().toCollection(LinkedHashSet()),
                    hour = hour,
                    minute = minute,
                )
        }
    }

    /**
     * Fires every [intervalHours] (`1..168`) elapsed hours, aligned to minute-of-hour
     * [anchorMinute] (`0..59`).
     */
    @Serializable
    @SerialName("every_n_hours")
    data class EveryNHours(
        val intervalHours: Int,
        val anchorMinute: Int = 0,
    ) : ScheduleCadence {
        override val wireKind: String get() = KIND_EVERY_N_HOURS

        override fun isValid(): Boolean =
            intervalHours in MIN_INTERVAL_HOURS..MAX_INTERVAL_HOURS && anchorMinute in 0..59

        override fun describe(): String {
            val unit = if (intervalHours == 1) "Every hour" else "Every $intervalHours hours"
            return String.format(Locale.US, "%s (at :%02d)", unit, anchorMinute)
        }

        override fun nextFireAfter(
            afterMillis: Long,
            zone: ZoneId,
            anchorWallMillis: Long?,
        ): Long? {
            if (!isValid()) return null
            val stepMillis = intervalHours.toLong() * 3_600_000L
            val anchorRef = anchorWallMillis ?: afterMillis
            val originZdt = Instant.ofEpochMilli(anchorRef).atZone(zone)
                .withMinute(anchorMinute)
                .withSecond(0)
                .withNano(0)
            val originMillis = originZdt.toInstant().toEpochMilli()
            if (originMillis > afterMillis) {
                return originMillis
            }
            val delta = afterMillis - originMillis
            val steps = (delta / stepMillis) + 1L
            return originMillis + steps * stepMillis
        }
    }

    /**
     * Fires on a validated standard 5-field cron [expression] (`minute hour day-of-month month
     * day-of-week`) with a minimum interval of 15 minutes between occurrences.
     */
    @Serializable
    @SerialName("cron")
    data class Cron(
        val expression: String,
    ) : ScheduleCadence {
        override val wireKind: String get() = KIND_CRON

        override fun isValid(): Boolean = CronSchedule.parse(expression) is CronSchedule.ParseResult.Valid

        override fun describe(): String = "Cron: ${expression.trim()}"

        override fun nextFireAfter(
            afterMillis: Long,
            zone: ZoneId,
            anchorWallMillis: Long?,
        ): Long? {
            val parsed = CronSchedule.parse(expression) as? CronSchedule.ParseResult.Valid ?: return null
            return parsed.schedule.nextFireAfter(afterMillis, zone)
        }
    }

    companion object {
        const val KIND_DAILY: String = "daily"
        const val KIND_WEEKLY: String = "weekly"
        const val KIND_EVERY_N_HOURS: String = "every_n_hours"
        const val KIND_CRON: String = "cron"

        /** Shortest allowed recurring interval: 15 minutes (`900,000` milliseconds). */
        const val MIN_SCHEDULE_INTERVAL_MILLIS: Long = 15L * 60_000L

        /** Minimum gap after wall-clock `now` when re-arming a firing schedule (`60` seconds). */
        const val MIN_REARM_NOW_GAP_MILLIS: Long = 60_000L

        /** Shortest `every_n_hours` interval: 1 hour. */
        const val MIN_INTERVAL_HOURS: Int = 1

        /** Longest `every_n_hours` interval: 168 hours (7 days). */
        const val MAX_INTERVAL_HOURS: Int = 168

        private val UTC_PREVIEW_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm z", Locale.US)

        /** Formats 24-hour [hour] and [minute] as `"HH:MM"`. */
        fun formatHourMinute(hour: Int, minute: Int): String =
            String.format(Locale.US, "%02d:%02d", hour, minute)

        /** Formats [epochMillis] in [zone] as `"yyyy-MM-dd HH:mm <zone>"`. */
        fun formatWallTime(epochMillis: Long, zone: ZoneId): String =
            UTC_PREVIEW_FORMATTER.withZone(zone).format(Instant.ofEpochMilli(epochMillis))

        /** Parses `"HH:MM"` (24-hour `00:00` to `23:59`) into `(hour, minute)`, or null if invalid. */
        fun parseHourMinute(raw: String?): Pair<Int, Int>? {
            val trimmed = raw?.trim().orEmpty()
            val parts = trimmed.split(':')
            if (parts.size != 2) return null
            val hStr = parts[0].trim()
            val mStr = parts[1].trim()
            if (hStr.length !in 1..2 || mStr.length != 2) return null
            if (!hStr.all { it in '0'..'9' } || !mStr.all { it in '0'..'9' }) return null
            val h = hStr.toIntOrNull() ?: return null
            val m = mStr.toIntOrNull() ?: return null
            if (h !in 0..23 || m !in 0..59) return null
            return h to m
        }

        /**
         * Parses a comma- or whitespace-separated list of weekday tokens (`1..7` where `1`=Monday
         * and `7`=Sunday, `0` for Sunday, or English names `mon`..`sun` / `monday`..`sunday`) into
         * canonical ISO `1..7` numbers, or null if empty or invalid.
         */
        fun parseDaysOfWeek(raw: String?): Set<Int>? {
            val trimmed = raw?.trim().orEmpty()
            if (trimmed.isEmpty()) return null
            val tokens = trimmed.split(Regex("[,\\s]+")).filter { it.isNotEmpty() }
            if (tokens.isEmpty()) return null
            val out = ArrayList<Int>(tokens.size)
            for (token in tokens) {
                val iso = parseSingleDayIso(token) ?: return null
                out += iso
            }
            return out.sorted().toCollection(LinkedHashSet())
        }

        private fun parseSingleDayIso(token: String): Int? = when (token.lowercase(Locale.US)) {
            "1", "mon", "monday" -> 1
            "2", "tue", "tues", "tuesday" -> 2
            "3", "wed", "wednesday" -> 3
            "4", "thu", "thur", "thurs", "thursday" -> 4
            "5", "fri", "friday" -> 5
            "6", "sat", "saturday" -> 6
            "0", "7", "sun", "sunday" -> 7
            else -> null
        }

        internal fun shortDayName(isoDay: Int): String = when (isoDay) {
            1 -> "Mon"
            2 -> "Tue"
            3 -> "Wed"
            4 -> "Thu"
            5 -> "Fri"
            6 -> "Sat"
            7 -> "Sun"
            else -> "?"
        }

        /**
         * Resolves local `(date, hour, minute)` in [rules] to a unique, monotonically
         * non-decreasing epoch-millisecond timestamp:
         * - During a DST spring-forward gap, returns the transition instant (`03:00`).
         * - During a DST fall-back overlap, returns the first occurrence (`offsetBefore`).
         */
        internal fun resolveLocalInstantMillis(
            date: LocalDate,
            hour: Int,
            minute: Int,
            rules: ZoneRules,
        ): Long {
            val ldt = LocalDateTime.of(date, LocalTime.of(hour, minute))
            val transition = rules.getTransition(ldt)
            return when {
                transition == null -> ldt.toInstant(rules.getOffset(ldt)).toEpochMilli()
                transition.isGap -> transition.instant.toEpochMilli()
                else -> ldt.toInstant(transition.offsetBefore).toEpochMilli()
            }
        }
    }
}

/**
 * Pure-Kotlin standard 5-field cron parser and bounded next-occurrence calculator
 * (`minute hour day-of-month month day-of-week`).
 *
 * Supported field syntax:
 * - `*` (all values in range)
 * - `* / step` (stepped wildcard across full range, written without spaces)
 * - `a` (single value)
 * - `a/step` (every `step` values from `a` through field maximum)
 * - `a-b` (inclusive range `a..b` with `a <= b`)
 * - `a-b/step` (stepped inclusive range)
 * - comma-separated lists of any of the above (`1,15`, `1-5/2,6`)
 * - 3-letter English month names (`JAN`..`DEC`) and weekday names (`SUN`..`SAT`), plus `0` or `7`
 *   for Sunday.
 *
 * Safety bounds:
 * - Rejects expressions that can fire less than [MIN_INTERVAL_MINUTES] (`15`) minutes apart.
 * - Bounds calendar search to [MAX_SEARCH_DAYS] (`2,928` days / 8 years, covering century non-leap
 *   boundaries) and verifies at parse time that at least one calendar date matches, rejecting
 *   impossible dates such as `0 0 31 2 *` or `0 0 31 4 *` immediately without infinite loops.
 */
class CronSchedule private constructor(
    val normalizedExpression: String,
    private val matchingMinutes: IntArray,
    private val matchingHours: IntArray,
    private val hoursMask: BooleanArray,
    private val daysOfMonthMask: BooleanArray,
    private val monthsMask: BooleanArray,
    private val daysOfWeekIsoMask: BooleanArray,
    private val domWildcard: Boolean,
    private val dowWildcard: Boolean,
) {
    /** Outcome of [parse]. */
    sealed interface ParseResult {
        data class Valid(val normalized: String, val schedule: CronSchedule) : ParseResult
        data class Invalid(val reason: String) : ParseResult
    }

    /** True when [date] satisfies this cron expression's month, day-of-month and day-of-week fields. */
    fun matchesDate(date: LocalDate): Boolean {
        if (!monthsMask[date.monthValue]) return false
        val domMatch = daysOfMonthMask[date.dayOfMonth]
        val dowMatch = daysOfWeekIsoMask[date.dayOfWeek.value]
        return when {
            domWildcard && dowWildcard -> true
            domWildcard -> dowMatch
            dowWildcard -> domMatch
            // Standard Vixie cron union rule when both day-of-month and day-of-week are restricted.
            else -> domMatch || dowMatch
        }
    }

    /**
     * Finds the earliest epoch-millisecond timestamp strictly greater than [afterMillis] in [zone],
     * searching at most [MAX_SEARCH_DAYS] calendar days.
     */
    fun nextFireAfter(afterMillis: Long, zone: ZoneId): Long? {
        val rules = zone.rules
        val startDate = Instant.ofEpochMilli(afterMillis).atZone(zone).toLocalDate().minusDays(1)
        for (dayOffset in 0L..MAX_SEARCH_DAYS.toLong()) {
            val date = startDate.plusDays(dayOffset)
            if (!matchesDate(date)) continue
            for (hour in matchingHours) {
                for (minute in matchingMinutes) {
                    val candidate = ScheduleCadence.resolveLocalInstantMillis(date, hour, minute, rules)
                    if (candidate > afterMillis) {
                        return candidate
                    }
                }
            }
        }
        return null
    }

    private fun violatesFifteenMinuteFloor(): Boolean {
        if (matchingMinutes.size >= 2) {
            for (i in 0 until matchingMinutes.lastIndex) {
                if (matchingMinutes[i + 1] - matchingMinutes[i] < MIN_INTERVAL_MINUTES) {
                    return true
                }
            }
        }
        val wrapGap = (60 - matchingMinutes.last()) + matchingMinutes.first()
        if (wrapGap >= MIN_INTERVAL_MINUTES) return false
        // Check if two consecutive hours within the same matching day can fire.
        for (h in 0..22) {
            if (hoursMask[h] && hoursMask[h + 1]) return true
        }
        // Check if 23:xx on one matching day can be followed by 00:xx on the very next matching day.
        if (hoursMask[23] && hoursMask[0]) {
            val probeStart = LocalDate.of(2024, 1, 1)
            var prevMatched = matchesDate(probeStart.minusDays(1))
            for (d in 0L until MAX_SEARCH_DAYS.toLong()) {
                val currMatched = matchesDate(probeStart.plusDays(d))
                if (prevMatched && currMatched) return true
                prevMatched = currMatched
            }
        }
        return false
    }

    private fun hasAnyMatchingCalendarDate(): Boolean {
        val probeStart = LocalDate.of(2024, 1, 1)
        for (d in 0L until MAX_SEARCH_DAYS.toLong()) {
            if (matchesDate(probeStart.plusDays(d))) return true
        }
        return false
    }

    companion object {
        const val MIN_INTERVAL_MINUTES: Int = 15
        const val MAX_EXPRESSION_LENGTH: Int = 128
        const val MAX_SEARCH_DAYS: Int = 366 * 8

        private val MONTH_NAMES = mapOf(
            "jan" to 1, "feb" to 2, "mar" to 3, "apr" to 4,
            "may" to 5, "jun" to 6, "jul" to 7, "aug" to 8,
            "sep" to 9, "oct" to 10, "nov" to 11, "dec" to 12,
        )

        private val DOW_NAMES = mapOf(
            "sun" to 0, "mon" to 1, "tue" to 2, "wed" to 3,
            "thu" to 4, "fri" to 5, "sat" to 6,
        )

        /** Parses and validates a 5-field cron expression. */
        fun parse(raw: String?): ParseResult {
            val trimmed = raw?.trim().orEmpty()
            if (trimmed.isEmpty()) {
                return ParseResult.Invalid("Cron expression must not be empty.")
            }
            if (trimmed.length > MAX_EXPRESSION_LENGTH || trimmed.any { it == '\n' || it == '\r' || it.code > 127 }) {
                return ParseResult.Invalid("Cron expression must be single-line ASCII of at most $MAX_EXPRESSION_LENGTH characters.")
            }
            val fields = trimmed.split(Regex("\\s+"))
            if (fields.size != 5) {
                return ParseResult.Invalid("Cron expression must have exactly 5 fields ('minute hour day-of-month month day-of-week').")
            }

            val minutesField = parseField(fields[0], "minute", 0, 59, emptyMap())
                .getOrElse { return ParseResult.Invalid(it) }
            val hoursField = parseField(fields[1], "hour", 0, 23, emptyMap())
                .getOrElse { return ParseResult.Invalid(it) }
            val domField = parseField(fields[2], "day-of-month", 1, 31, emptyMap())
                .getOrElse { return ParseResult.Invalid(it) }
            val monthField = parseField(fields[3], "month", 1, 12, MONTH_NAMES)
                .getOrElse { return ParseResult.Invalid(it) }
            val dowRawField = parseField(fields[4], "day-of-week", 0, 7, DOW_NAMES)
                .getOrElse { return ParseResult.Invalid(it) }

            val dowIsoMask = BooleanArray(8)
            for (v in 0..7) {
                if (dowRawField.mask[v]) {
                    val iso = if (v == 0 || v == 7) 7 else v
                    dowIsoMask[iso] = true
                }
            }

            val normalized = fields.joinToString(" ")
            val schedule = CronSchedule(
                normalizedExpression = normalized,
                matchingMinutes = minutesField.sortedValues(),
                matchingHours = hoursField.sortedValues(),
                hoursMask = hoursField.mask,
                daysOfMonthMask = domField.mask,
                monthsMask = monthField.mask,
                daysOfWeekIsoMask = dowIsoMask,
                domWildcard = domField.isWildcard,
                dowWildcard = dowRawField.isWildcard,
            )
            if (!schedule.hasAnyMatchingCalendarDate()) {
                return ParseResult.Invalid("Cron expression '$normalized' never matches any calendar date.")
            }
            if (schedule.violatesFifteenMinuteFloor()) {
                return ParseResult.Invalid("Cron schedules must be at least $MIN_INTERVAL_MINUTES minutes apart.")
            }
            return ParseResult.Valid(normalized = normalized, schedule = schedule)
        }

        private class FieldParse(
            val mask: BooleanArray,
            val min: Int,
            val max: Int,
            val isWildcard: Boolean,
        ) {
            fun sortedValues(): IntArray {
                val list = ArrayList<Int>()
                for (v in min..max) {
                    if (mask[v]) list += v
                }
                return list.toIntArray()
            }
        }

        private sealed interface FieldOutcome {
            data class Ok(val parsed: FieldParse) : FieldOutcome
            data class Err(val message: String) : FieldOutcome

            inline fun getOrElse(onErr: (String) -> Nothing): FieldParse = when (this) {
                is Ok -> parsed
                is Err -> onErr(message)
            }
        }

        private fun parseField(
            rawField: String,
            fieldName: String,
            min: Int,
            max: Int,
            names: Map<String, Int>,
        ): FieldOutcome {
            if (rawField.isEmpty() || rawField.startsWith(',') || rawField.endsWith(',')) {
                return FieldOutcome.Err("Invalid $fieldName field '$rawField' in cron expression.")
            }
            val mask = BooleanArray(max + 1)
            val isUnrestrictedWildcard = rawField == "*" || rawField == "*/1"
            val parts = rawField.split(',')
            for (part in parts) {
                if (part.isEmpty()) {
                    return FieldOutcome.Err("Empty list entry in $fieldName field '$rawField'.")
                }
                val slashIdx = part.indexOf('/')
                val rangePart: String
                val step: Int
                if (slashIdx >= 0) {
                    if (part.indexOf('/', slashIdx + 1) >= 0) {
                        return FieldOutcome.Err("Invalid step syntax '$part' in $fieldName field.")
                    }
                    rangePart = part.substring(0, slashIdx)
                    val stepStr = part.substring(slashIdx + 1)
                    val parsedStep = parsePositiveInt(stepStr)
                        ?: return FieldOutcome.Err("Step in '$part' ($fieldName) must be a positive integer.")
                    if (parsedStep <= 0) {
                        return FieldOutcome.Err("Step in '$part' ($fieldName) must be at least 1.")
                    }
                    step = parsedStep
                } else {
                    rangePart = part
                    step = 1
                }

                val start: Int
                val end: Int
                if (rangePart == "*") {
                    start = min
                    end = max
                } else {
                    val dashIdx = rangePart.indexOf('-')
                    if (dashIdx >= 0) {
                        if (rangePart.indexOf('-', dashIdx + 1) >= 0) {
                            return FieldOutcome.Err("Invalid range '$part' in $fieldName field.")
                        }
                        val a = parseValueToken(rangePart.substring(0, dashIdx), min, max, names)
                            ?: return FieldOutcome.Err("Value out of range ($min..$max) in '$part' ($fieldName).")
                        val b = parseValueToken(rangePart.substring(dashIdx + 1), min, max, names)
                            ?: return FieldOutcome.Err("Value out of range ($min..$max) in '$part' ($fieldName).")
                        if (a > b) {
                            return FieldOutcome.Err("Range start exceeds range end in '$part' ($fieldName).")
                        }
                        start = a
                        end = b
                    } else {
                        val single = parseValueToken(rangePart, min, max, names)
                            ?: return FieldOutcome.Err("Value out of range ($min..$max) in '$part' ($fieldName).")
                        start = single
                        end = if (slashIdx >= 0) max else single
                    }
                }

                var v = start
                while (v <= end) {
                    mask[v] = true
                    v += step
                }
            }
            if ((min..max).none { mask[it] }) {
                return FieldOutcome.Err("No matching values in $fieldName field '$rawField'.")
            }
            return FieldOutcome.Ok(FieldParse(mask = mask, min = min, max = max, isWildcard = isUnrestrictedWildcard))
        }

        private fun parseValueToken(token: String, min: Int, max: Int, names: Map<String, Int>): Int? {
            if (token.isEmpty()) return null
            val lower = token.lowercase(Locale.US)
            names[lower]?.let { named ->
                return named.takeIf { it in min..max }
            }
            if (token.length > 4 || !token.all { it in '0'..'9' }) return null
            val parsed = token.toIntOrNull() ?: return null
            return parsed.takeIf { it in min..max }
        }

        private fun parsePositiveInt(token: String): Int? {
            if (token.isEmpty() || token.length > 4 || !token.all { it in '0'..'9' }) return null
            return token.toIntOrNull()?.takeIf { it > 0 }
        }
    }
}

/**
 * Read-only view of one saved recurring schedule exposed to `schedule_list`.
 *
 * @property id unique schedule identifier (`[A-Za-z0-9_-]{1,64}`).
 * @property label optional single-line user or model label (empty when unset).
 * @property prompt prompt text delivered each time the schedule runs.
 * @property cadence structured recurrence definition.
 * @property enabled true when armed to run automatically, false when paused by the user.
 * @property targetContext whether this schedule continues its calling chat or opens a new chat each run.
 * @property ownerChatId chat from which the schedule was created, or null when created from the UI.
 * @property targetChatId destination chat identifier, or null when creating a fresh chat each run.
 * @property nextFireAtWallMillis next scheduled wall-clock epoch milliseconds when [enabled].
 */
data class RecurringScheduleSummary(
    val id: String,
    val label: String,
    val prompt: String,
    val cadence: ScheduleCadence,
    val enabled: Boolean,
    val targetContext: ScheduleTargetContext,
    val ownerChatId: String?,
    val targetChatId: String?,
    val nextFireAtWallMillis: Long,
) {
    /** True when a model running inside [chatId] is permitted to see or delete this schedule. */
    fun isVisibleToChat(chatId: String): Boolean =
        chatId.isNotEmpty() && (ownerChatId == chatId || targetChatId == chatId)
}

/**
 * Validated request from `schedule_create` handed to [ScheduleBackend.createSchedule].
 */
data class ScheduleCreateRequest(
    val chatId: String,
    val modelId: String,
    val cadence: ScheduleCadence,
    val prompt: String,
    val targetContext: ScheduleTargetContext,
    val label: String,
)

/** Outcome of [ScheduleBackend.createSchedule]. */
sealed interface ScheduleCreateOutcome {
    /** The recurring schedule was persisted and its next OS alarm registered. */
    data class Created(val schedule: RecurringScheduleSummary) : ScheduleCreateOutcome

    /** The schedule could not be created (for example, the active schedule cap was reached). */
    data class Rejected(val reason: String) : ScheduleCreateOutcome
}

/**
 * Storage and alarm-scheduling seam backing `schedule_create`, `schedule_list` and `schedule_delete`.
 *
 * Kept platform-free in `:core` so cadence validation, cron bounds, DST handling, chat isolation
 * and unattended-wakeup guards run in pure JVM unit tests.
 */
interface ScheduleBackend {
    /** Creates and arms a new recurring schedule for [request]. */
    suspend fun createSchedule(request: ScheduleCreateRequest): ScheduleCreateOutcome

    /** Lists recurring schedules belonging to [chatId]. */
    suspend fun listSchedulesForChat(chatId: String): List<RecurringScheduleSummary>

    /** Deletes [scheduleId] if and only if it belongs to [chatId]; returns true when deleted. */
    suspend fun deleteScheduleForChat(chatId: String, scheduleId: String): Boolean

    /** Backend used when recurring schedule storage is unavailable. */
    object Unavailable : ScheduleBackend {
        override suspend fun createSchedule(request: ScheduleCreateRequest): ScheduleCreateOutcome =
            ScheduleCreateOutcome.Rejected("Recurring schedules are not available in this context.")

        override suspend fun listSchedulesForChat(chatId: String): List<RecurringScheduleSummary> = emptyList()

        override suspend fun deleteScheduleForChat(chatId: String, scheduleId: String): Boolean = false
    }
}

/**
 * Pure-Kotlin tool group providing `schedule_create`, `schedule_list` and `schedule_delete` under
 * the per-model `"Recurring schedules"` switch (`ModelTools.schedules`).
 *
 * Security invariants:
 * - `schedule_create` and `schedule_delete` are strictly refused inside unattended background
 *   wakeup runs ([unattendedDepth] `> 0`) so a background prompt can never autonomously spawn or
 *   delete recurring schedules without a human turn.
 * - Model calls may target only `context = "own"` (default) or `"new"`, rejecting any foreign chat
 *   identifier or title.
 * - `schedule_list` and `schedule_delete` are strictly scoped to schedules associated with the
 *   calling chat.
 */
class ScheduleTools(
    private val backend: ScheduleBackend,
    private val currentChatId: () -> String?,
    private val currentModelId: () -> String,
    private val unattendedDepth: () -> Int = { 0 },
    private val zoneProvider: () -> ZoneId = ZoneId::systemDefault,
) {

    val definitions: List<ToolDefinition> = listOf(
        ToolDefinition(
            name = SCHEDULE_CREATE,
            description = "Create a recurring background schedule that wakes the model on a repeating cadence with prompt.",
            parameters = listOf(
                ToolParameter(
                    name = "cadence",
                    type = "string",
                    description = "Recurrence type: 'daily', 'weekly', 'every_n_hours', or 'cron'.",
                    required = true,
                ),
                ToolParameter(
                    name = "prompt",
                    type = "string",
                    description = "Message delivered to the model each time the schedule runs.",
                    required = true,
                ),
                ToolParameter(
                    name = "time",
                    type = "string",
                    description = "Local 24-hour wall-clock time 'HH:MM' (00:00 to 23:59); required for 'daily' and 'weekly', optional anchor time for 'every_n_hours'.",
                ),
                ToolParameter(
                    name = "day_of_week",
                    type = "string",
                    description = "Day or comma-separated days of the week for 'weekly' (1=Monday to 7=Sunday, or mon..sun).",
                ),
                ToolParameter(
                    name = "interval_hours",
                    type = "integer",
                    description = "Whole hours between runs for 'every_n_hours', from 1 to 168.",
                ),
                ToolParameter(
                    name = "cron",
                    type = "string",
                    description = "Standard 5-field cron expression ('minute hour day-of-month month day-of-week', at least 15 minutes between runs) when cadence is 'cron'.",
                ),
                ToolParameter(
                    name = "context",
                    type = "string",
                    description = "Target chat when the schedule runs: 'own' to continue this chat (default) or 'new' to open a new chat each run.",
                ),
                ToolParameter(
                    name = "label",
                    type = "string",
                    description = "Optional short single-line label for the schedule (at most 80 characters).",
                ),
            ),
        ),
        ToolDefinition(
            name = SCHEDULE_LIST,
            description = "List recurring prompt schedules belonging to this chat.",
            parameters = emptyList(),
        ),
        ToolDefinition(
            name = SCHEDULE_DELETE,
            description = "Delete a recurring prompt schedule belonging to this chat by schedule_id.",
            parameters = listOf(
                ToolParameter(
                    name = "schedule_id",
                    type = "string",
                    description = "Identifier of the recurring schedule in this chat to delete.",
                    required = true,
                ),
            ),
        ),
    )

    /** True when [toolName] is one of the three recurring-schedule tool functions. */
    fun handles(toolName: String): Boolean = isScheduleToolName(toolName)

    /** Executes a recurring-schedule [call]. Never throws on invalid model input. */
    suspend fun execute(call: ToolCall): ToolResult {
        val chatId = currentChatId()?.trim().orEmpty()
        if (chatId.isEmpty()) {
            return ToolResult(
                output = "Error: no active conversation context is available for '${call.name}'.",
                summary = "${call.name} (no active chat)",
                isError = true,
            )
        }
        return when (call.name) {
            SCHEDULE_CREATE -> executeScheduleCreate(chatId, call.arguments)
            SCHEDULE_LIST -> executeScheduleList(chatId)
            SCHEDULE_DELETE -> executeScheduleDelete(chatId, call.arguments)
            else -> ToolResult(
                output = "Error: unknown schedule tool '${call.name}'.",
                summary = "${call.name} (unknown)",
                isError = true,
            )
        }
    }

    private suspend fun executeScheduleCreate(chatId: String, args: Map<String, String>): ToolResult {
        if (unattendedDepth() > 0) {
            return ToolResult(
                output = "Error: '$SCHEDULE_CREATE' cannot be called during an unattended background wakeup run. Recurring schedules may only be created during a user turn.",
                summary = "Schedule creation refused in background run",
                isError = true,
            )
        }
        val prompt = PromptWhitespace.strip(args["prompt"].orEmpty())
        if (prompt.isEmpty()) {
            return ToolResult(
                output = "Error: missing required parameter 'prompt'. Provide the non-empty message to deliver on each scheduled run.",
                summary = "Missing schedule prompt",
                isError = true,
            )
        }
        if (prompt.length > MAX_PROMPT_CHARS) {
            return ToolResult(
                output = "Error: 'prompt' exceeds the maximum length of $MAX_PROMPT_CHARS characters.",
                summary = "Schedule prompt too long",
                isError = true,
            )
        }
        val targetContext = ScheduleTargetContext.parse(args["context"]) ?: return ToolResult(
            output = "Error: invalid 'context' value. Model schedules may target only 'own' (this chat) or 'new' (a new chat each run).",
            summary = "Invalid schedule context",
            isError = true,
        )
        val rawLabel = args["label"]?.trim().orEmpty()
        if (rawLabel.length > MAX_SCHEDULE_LABEL_CHARS || rawLabel.any { it == '\n' || it == '\r' }) {
            return ToolResult(
                output = "Error: 'label' must be a single line of at most $MAX_SCHEDULE_LABEL_CHARS characters.",
                summary = "Invalid schedule label",
                isError = true,
            )
        }
        val cadence = when (val parsed = parseCadenceFromToolArgs(args)) {
            is ParsedCadence.Ok -> parsed.cadence
            is ParsedCadence.Err -> return ToolResult(
                output = "Error: ${parsed.reason}",
                summary = "Invalid schedule cadence",
                isError = true,
            )
        }

        val outcome = backend.createSchedule(
            ScheduleCreateRequest(
                chatId = chatId,
                modelId = currentModelId(),
                cadence = cadence,
                prompt = prompt,
                targetContext = targetContext,
                label = rawLabel,
            ),
        )
        return when (outcome) {
            is ScheduleCreateOutcome.Created -> {
                val created = outcome.schedule
                val labelNote = if (created.label.isNotEmpty()) " (${created.label})" else ""
                val nextFormatted = ScheduleCadence.formatWallTime(created.nextFireAtWallMillis, zoneProvider())
                ToolResult(
                    output = "Created recurring schedule '${created.id}'$labelNote: ${created.cadence.describe()}, next run at $nextFormatted (context='${created.targetContext.wireValue}').",
                    summary = "Created schedule$labelNote (${created.cadence.describe()})",
                )
            }
            is ScheduleCreateOutcome.Rejected -> ToolResult(
                output = "Error: ${outcome.reason}",
                summary = "Schedule rejected",
                isError = true,
            )
        }
    }

    private suspend fun executeScheduleList(chatId: String): ToolResult {
        val visible = backend.listSchedulesForChat(chatId).filter { it.isVisibleToChat(chatId) }
        if (visible.isEmpty()) {
            return ToolResult(
                output = "No recurring schedules in this chat.",
                summary = "Listed schedules (0 in chat)",
            )
        }
        val zone = zoneProvider()
        val body = buildString {
            append("Recurring schedules in this chat (").append(visible.size).append("):")
            for (schedule in visible) {
                append("\n- id=").append(schedule.id)
                if (schedule.label.isNotEmpty()) append(" label=\"").append(schedule.label).append('"')
                append(" status=").append(if (schedule.enabled) "enabled" else "paused")
                append(" cadence=\"").append(schedule.cadence.describe()).append('"')
                if (schedule.enabled) {
                    append(" next=\"").append(ScheduleCadence.formatWallTime(schedule.nextFireAtWallMillis, zone)).append('"')
                }
                append(" context=").append(schedule.targetContext.wireValue)
                append(" prompt=\"").append(previewPrompt(schedule.prompt)).append('"')
            }
        }
        val noun = if (visible.size == 1) "1 schedule" else "${visible.size} schedules"
        return ToolResult(
            output = body,
            summary = "Listed schedules ($noun)",
        )
    }

    private suspend fun executeScheduleDelete(chatId: String, args: Map<String, String>): ToolResult {
        if (unattendedDepth() > 0) {
            return ToolResult(
                output = "Error: '$SCHEDULE_DELETE' cannot be called during an unattended background wakeup run. Recurring schedules may only be deleted during a user turn.",
                summary = "Schedule deletion refused in background run",
                isError = true,
            )
        }
        val scheduleId = args["schedule_id"]?.trim().orEmpty()
        if (scheduleId.isEmpty() || !SCHEDULE_ID_REGEX.matches(scheduleId)) {
            return ToolResult(
                output = "Error: missing or invalid 'schedule_id'. Call $SCHEDULE_LIST to see recurring schedule identifiers in this chat.",
                summary = "Invalid schedule id",
                isError = true,
            )
        }
        val deleted = backend.deleteScheduleForChat(chatId, scheduleId)
        return if (deleted) {
            ToolResult(
                output = "Deleted recurring schedule '$scheduleId'.",
                summary = "Deleted schedule '$scheduleId'",
            )
        } else {
            ToolResult(
                output = "Error: no recurring schedule with id '$scheduleId' in this chat.",
                summary = "Schedule '$scheduleId' not found",
                isError = true,
            )
        }
    }

    private sealed interface ParsedCadence {
        data class Ok(val cadence: ScheduleCadence) : ParsedCadence
        data class Err(val reason: String) : ParsedCadence
    }

    private fun parseCadenceFromToolArgs(args: Map<String, String>): ParsedCadence {
        return when (args["cadence"]?.trim()?.lowercase(Locale.US)) {
            ScheduleCadence.KIND_DAILY -> {
                val (hour, minute) = ScheduleCadence.parseHourMinute(args["time"])
                    ?: return ParsedCadence.Err("'time' in 24-hour 'HH:MM' format (00:00 to 23:59) is required when cadence is 'daily'.")
                ParsedCadence.Ok(ScheduleCadence.Daily(hour = hour, minute = minute))
            }
            ScheduleCadence.KIND_WEEKLY -> {
                val days = ScheduleCadence.parseDaysOfWeek(args["day_of_week"])
                    ?: return ParsedCadence.Err("'day_of_week' (1..7 for Monday..Sunday, or mon..sun) is required when cadence is 'weekly'.")
                val (hour, minute) = ScheduleCadence.parseHourMinute(args["time"])
                    ?: return ParsedCadence.Err("'time' in 24-hour 'HH:MM' format (00:00 to 23:59) is required when cadence is 'weekly'.")
                ParsedCadence.Ok(ScheduleCadence.Weekly(daysIso = days, hour = hour, minute = minute))
            }
            ScheduleCadence.KIND_EVERY_N_HOURS -> {
                val rawHours = args["interval_hours"]?.trim()
                val interval = rawHours?.toIntOrNull()
                if (interval == null || interval !in ScheduleCadence.MIN_INTERVAL_HOURS..ScheduleCadence.MAX_INTERVAL_HOURS) {
                    return ParsedCadence.Err("'interval_hours' must be an integer from ${ScheduleCadence.MIN_INTERVAL_HOURS} to ${ScheduleCadence.MAX_INTERVAL_HOURS} when cadence is 'every_n_hours'.")
                }
                val rawTime = args["time"]?.trim().orEmpty()
                val anchorMinute = if (rawTime.isEmpty()) {
                    0
                } else {
                    val (_, minute) = ScheduleCadence.parseHourMinute(rawTime)
                        ?: return ParsedCadence.Err("Optional 'time' for 'every_n_hours' must be in 24-hour 'HH:MM' format.")
                    minute
                }
                ParsedCadence.Ok(ScheduleCadence.EveryNHours(intervalHours = interval, anchorMinute = anchorMinute))
            }
            ScheduleCadence.KIND_CRON -> {
                when (val parsed = CronSchedule.parse(args["cron"])) {
                    is CronSchedule.ParseResult.Valid ->
                        ParsedCadence.Ok(ScheduleCadence.Cron(parsed.normalized))
                    is CronSchedule.ParseResult.Invalid ->
                        ParsedCadence.Err(parsed.reason)
                }
            }
            null, "" -> ParsedCadence.Err("missing required parameter 'cadence' ('daily', 'weekly', 'every_n_hours', or 'cron').")
            else -> ParsedCadence.Err("invalid 'cadence' value. Choose 'daily', 'weekly', 'every_n_hours', or 'cron'.")
        }
    }

    private fun previewPrompt(prompt: String): String {
        val singleLine = prompt.replace('\r', ' ').replace('\n', ' ').trim()
        return if (singleLine.length <= 80) singleLine else singleLine.take(77) + "..."
    }

    companion object {
        const val SCHEDULE_CREATE: String = "schedule_create"
        const val SCHEDULE_LIST: String = "schedule_list"
        const val SCHEDULE_DELETE: String = "schedule_delete"

        /** Maximum concurrently active (enabled) recurring schedules across the app. */
        const val MAX_ACTIVE_SCHEDULES: Int = 32

        /** Maximum length of a scheduled prompt in characters. */
        const val MAX_PROMPT_CHARS: Int = 16_384

        /** Maximum length of an optional single-line schedule label. */
        const val MAX_SCHEDULE_LABEL_CHARS: Int = 80

        private val SCHEDULE_ID_REGEX = Regex("[A-Za-z0-9_-]{1,64}")

        private val ALL_NAMES = setOf(
            SCHEDULE_CREATE,
            SCHEDULE_LIST,
            SCHEDULE_DELETE,
        )

        /** True when [name] is one of the recurring-schedule tool functions. */
        fun isScheduleToolName(name: String): Boolean = name in ALL_NAMES
    }
}
