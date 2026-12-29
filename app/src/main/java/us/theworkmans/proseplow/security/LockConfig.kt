package us.theworkmans.proseplow.security

import kotlinx.serialization.Required
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.io.IOException
import java.util.Base64

/**
 * The lock configuration, stored in plain JSON (`files/security/lock.json`) because it must be
 * readable before the app is unlocked. It holds no secret in the clear: the data key only appears
 * wrapped (by the passphrase key and, optionally, the biometric key), and the salt and iteration
 * count are not secret.
 *
 * The lock is mandatory, and the schema says so: [passphrase] is not optional, so a configuration
 * without a passphrase wrap cannot be read at all, and there is no field that turns the lock off.
 * A configuration only exists once a passphrase has been set up. [isValid] checks every parameter
 * before anything is derived from them.
 */
@Serializable
data class LockConfig(
    @Required val version: Int = CURRENT_VERSION,
    val passphrase: PassphraseWrap,
    val biometric: BiometricWrap? = null,
    /** How long the app may stay in the background before it locks (0: at once). */
    val lockTimeoutSeconds: Int = DEFAULT_TIMEOUT_SECONDS,
    /**
     * Whether an answer that is being written when the app locks by itself is finished behind
     * the lock before the data key goes (see [AppLock]). It is here, and not with the encrypted
     * settings, because it is needed while the app is locked. A file written before this field
     * existed does not have it, which means on.
     */
    val finishAnswerAfterLocking: Boolean = true,
    /** Passphrase attempts that have not (yet) succeeded since the last success. */
    val failedAttempts: Int = 0,
    /**
     * When the current wait started (the last failure, or the first start after a reboot during a
     * wait), by the wall clock. A record only: the wait is timed by [lastFailureElapsedMillis],
     * because the wall clock can be set by anyone holding the phone (see [Backoff]).
     */
    val lastFailureWallMillis: Long = 0,
    /** The same moment on the clock that counts since boot ([Clock.elapsedMillis]). */
    val lastFailureElapsedMillis: Long = 0,
    /** Fingerprint unlock was removed because its key was invalidated; offer to set it up again. */
    val fingerprintInvalidated: Boolean = false,
    /** The highest binding or biometric key generation committed so far; generations are never reused. */
    val highestKeyGeneration: Int,
    /**
     * How long after [fingerprintPeriodStart] the fingerprint may open the app (see
     * [FingerprintPeriod]). It is here, and not with the encrypted settings, because it is needed
     * while the app is locked. A file written before this field existed does not have it, which
     * means the default.
     */
    val fingerprintPeriodSeconds: Int = DEFAULT_FINGERPRINT_PERIOD_SECONDS,
    /**
     * When the period of [fingerprintPeriodSeconds] last started: the last successful unlock or
     * the last lock, whichever was later. Null when none is known or when "Lock & require
     * passphrase" cleared it, which means the period has run out; a file written before this
     * field existed does not have it, so after that update the passphrase is needed once before
     * the fingerprint works again.
     */
    val fingerprintPeriodStart: FingerprintPeriodStart? = null,
    /**
     * A readable copy of how long chats are kept after their first message, in hours
     * ([MESSAGE_LIFETIME_NEVER] is Never), for what the app deletes while it is locked. The
     * setting itself is in the encrypted settings, and every unlock writes this copy from it
     * again. A file written before this field existed either holds legacy `messageLifetimeDays`
     * (migrated on reading by [LockConfigStore.read]) or neither field, which means the default,
     * 7 days (168 hours).
     */
    val messageLifetimeHours: Int = DEFAULT_MESSAGE_LIFETIME_HOURS,
    /**
     * A readable copy of how long pinned chats are kept after their first message, in hours
     * ([PINNED_LIFETIME_UNTIL_UNPINNED] is Until unpinned, the default), for what the app deletes
     * while it is locked. The setting itself is in the encrypted settings, and every unlock
     * writes this copy from it again. A file written before this field existed does not have it,
     * which means [DEFAULT_PINNED_LIFETIME_HOURS] ([PINNED_LIFETIME_UNTIL_UNPINNED]).
     */
    val pinnedLifetimeHours: Int = DEFAULT_PINNED_LIFETIME_HOURS,
    /**
     * The latest trusted time ([TrustedTime]), with where the clock since boot and the boot count
     * stood when it was recorded: at every unlock, every lock and every run of the locked
     * clean-up. Null when none has been recorded, which a file written before this field existed
     * means; the wall clock is then trusted as it is.
     */
    val trustedTime: TimeMark? = null,
    /**
     * Whether the background maintenance job is scheduled: a run every few hours, also after a
     * restart of the phone, that deletes what has expired while the app is not used. It is here,
     * and not with the encrypted settings, because it is needed while the app is locked. A file
     * written before this field existed does not have it, which means on.
     */
    val backgroundMaintenance: Boolean = true,
    /**
     * A readable copy of the switch "Keep the model's memory after locking". The setting itself
     * is in the encrypted settings, and every unlock writes this copy from it again; the session
     * uses the copy only when its settings cannot say ([us.theworkmans.proseplow.data.SettingsStore.open]),
     * so that a settings file that is missing or damaged never turns the switch on again. A file
     * written before this field existed does not have it, which means on, the setting's default.
     * Its type is its validation: a value that is not a boolean makes the configuration unreadable.
     */
    val keepModelMemory: Boolean = true,
    /**
     * The version of the terms that were agreed to (see [AppLock]); 0 when none were, which a
     * file written before this field existed means. It is here, and not with the encrypted
     * settings, because the terms are asked for before the lock screen, and on a first run
     * before any key exists. Always the version of [acceptedTerms], which [isValid] checks.
     */
    val acceptedTermsVersion: Int = 0,
    /**
     * The agreement to the terms of [acceptedTermsVersion]: that version and when it was
     * confirmed. Null when no terms were agreed to, which a file written before this field
     * existed means. It is readable by anyone who can read the app's private storage.
     */
    val acceptedTerms: TermsAgreement? = null,
    /**
     * Base64-encoded X.509 SPKI public key (NIST P-256 `secp256r1`) for sealing background wakeup
     * results into `files/pending-inbox/<id>.enc` while the app is locked without the master
     * [DataKey]. Null on upgraded installs until the first unlock generates `files/inbox-priv.enc`
     * and records its public counterpart here.
     */
    val inboxPublicKey: String? = null,
) {
    /**
     * Every field is in range and every wrap well formed, so nothing read from the file can make
     * the key derivation fail, hang or run with weakened parameters. Anything else is treated as a
     * damaged configuration ("cannot be unlocked"). [LockManager] also refuses to write a
     * configuration that fails this, so it cannot lock the user out by its own hand.
     */
    fun isValid(minIterations: Int = PassphraseWrap.MIN_ITERATIONS): Boolean {
        if (version != CURRENT_VERSION) return false
        if (lockTimeoutSeconds !in TIMEOUT_CHOICES_SECONDS) return false
        if (fingerprintPeriodSeconds !in FINGERPRINT_PERIOD_CHOICES_SECONDS) return false
        if (fingerprintPeriodStart != null && !fingerprintPeriodStart.isValid()) return false
        if (messageLifetimeHours !in MESSAGE_LIFETIME_CHOICES_HOURS) return false
        if (pinnedLifetimeHours !in PINNED_LIFETIME_CHOICES_HOURS) return false
        if (trustedTime != null && !trustedTime.isValid()) return false
        if (failedAttempts < 0 || lastFailureWallMillis < 0 || lastFailureElapsedMillis < 0) return false
        if (acceptedTermsVersion < 0 || (acceptedTerms?.version ?: 0) != acceptedTermsVersion) return false
        if (acceptedTerms != null && !acceptedTerms.isValid()) return false
        if (inboxPublicKey != null && !isValidInboxPublicKey(inboxPublicKey)) return false
        if (!passphrase.isValid(minIterations)) return false
        if (biometric != null && !biometric.isValid()) return false
        // Generations are never reused, so the highest one committed is at least every one in use.
        if (!isKeyGeneration(highestKeyGeneration)) return false
        return passphrase.bindingGeneration <= highestKeyGeneration && (biometric == null || biometric.keyGeneration <= highestKeyGeneration)
    }

    /**
     * The keys this configuration needs; every other key of the app is left over and can go.
     * Only for a configuration that [isValid].
     */
    val referencedKeys: Set<KeyId>
        get() = setOfNotNull(KeyId(KeyKind.BINDING, passphrase.bindingGeneration), biometric?.let { KeyId(KeyKind.BIOMETRIC, it.keyGeneration) })

    companion object {
        const val CURRENT_VERSION = 1
        const val DEFAULT_TIMEOUT_SECONDS = 60
        val TIMEOUT_CHOICES_SECONDS = listOf(0, 60, 5 * 60, 15 * 60)
        const val DEFAULT_FINGERPRINT_PERIOD_SECONDS = 60 * 60

        /** There is deliberately no choice without a limit. */
        val FINGERPRINT_PERIOD_CHOICES_SECONDS = listOf(
            15 * 60,
            60 * 60,
            8 * 60 * 60,
            24 * 60 * 60,
            2 * 24 * 60 * 60,
            3 * 24 * 60 * 60,
        )

        /** How long chats are kept when nothing says otherwise, in hours (7 days). */
        const val DEFAULT_MESSAGE_LIFETIME_HOURS = 7 * 24

        /** What [messageLifetimeHours] holds for "Never". */
        const val MESSAGE_LIFETIME_NEVER = 0

        /**
         * The choices of how long chats are kept after their first message, in hours, in the
         * order the settings offer them. They are the chats' own choices (`MessageLifetime` in
         * the core), which this package does not know; a unit test holds the two to each other.
         */
        val MESSAGE_LIFETIME_CHOICES_HOURS = listOf(
            1,
            12,
            24,
            3 * 24,
            7 * 24,
            30 * 24,
            90 * 24,
            MESSAGE_LIFETIME_NEVER,
        )

        /**
         * Mapping from legacy `messageLifetimeDays` values (written before sub-day intervals
         * existed) to [messageLifetimeHours].
         */
        val LEGACY_MESSAGE_LIFETIME_DAYS_TO_HOURS = mapOf(
            1 to 24,
            7 to 7 * 24,
            30 to 30 * 24,
            90 to 90 * 24,
            MESSAGE_LIFETIME_NEVER to MESSAGE_LIFETIME_NEVER,
        )

        /**
         * True when changing how long chats are kept from [fromHours] to [toHours] deletes chats
         * now that [fromHours] would have kept: [toHours] is a limit, and [fromHours] is Never or
         * a longer one. Such a change asks for confirmation.
         */
        fun messageLifetimeDeletesNow(toHours: Int, fromHours: Int): Boolean =
            toHours != MESSAGE_LIFETIME_NEVER && (fromHours == MESSAGE_LIFETIME_NEVER || toHours < fromHours)

        /** What [pinnedLifetimeHours] holds for "Until unpinned". */
        const val PINNED_LIFETIME_UNTIL_UNPINNED = 0

        /** How long pinned chats are kept when nothing says otherwise: until unpinned. */
        const val DEFAULT_PINNED_LIFETIME_HOURS = PINNED_LIFETIME_UNTIL_UNPINNED

        /**
         * The choices of how long pinned chats are kept after their first message, in hours, in
         * the order the settings offer them (`PinnedChatLifetime` in the core); a unit test holds
         * the two to each other.
         */
        val PINNED_LIFETIME_CHOICES_HOURS = listOf(
            90 * 24,
            PINNED_LIFETIME_UNTIL_UNPINNED,
        )

        /**
         * True when changing how long pinned chats are kept from [fromHours] to [toHours] deletes
         * pinned chats now that [fromHours] would have kept.
         */
        fun pinnedLifetimeDeletesNow(toHours: Int, fromHours: Int): Boolean =
            toHours != PINNED_LIFETIME_UNTIL_UNPINNED && (fromHours == PINNED_LIFETIME_UNTIL_UNPINNED || toHours < fromHours)

        /** `iv (12) || ciphertext (32) || tag (16)` of the data key from a Keystore AES-GCM key. */
        const val KEY_WRAP_SIZE = 12 + DataKey.SIZE + 16

        /** A stored key generation: one that [KeyId] accepts (and whose alias it can read back). */
        internal fun isKeyGeneration(value: Int) = value in 1..KeyId.MAX_GENERATION

        /** The decoded length of Base64 [text], or -1 if it is not Base64. */
        internal fun decodedSize(text: String): Int = try {
            text.unbase64().size
        } catch (_: IllegalArgumentException) {
            -1
        }

        /** True when [base64] decodes to a valid NIST P-256 (`secp256r1`) X.509 SPKI public key. */
        internal fun isValidInboxPublicKey(base64: String): Boolean = try {
            InboxCrypto.isValidPublicKey(base64.unbase64())
        } catch (_: IllegalArgumentException) {
            false
        }
    }
}

@Serializable
data class PassphraseWrap(
    @Required val kdf: String = KDF_NAME,
    /** Base64, 16 random bytes. */
    val salt: String,
    val iterations: Int,
    /** Base64 of an [Envelope] (purpose `dek:passphrase`) sealed with the passphrase key. */
    val wrappedKey: String,
    /** The binding key this wrap was made with (see [KeyId]). */
    val bindingGeneration: Int,
) {
    fun isValid(minIterations: Int): Boolean =
        kdf == KDF_NAME &&
            iterations in minIterations..MAX_ITERATIONS &&
            LockConfig.isKeyGeneration(bindingGeneration) &&
            LockConfig.decodedSize(salt).let { it in MIN_SALT_SIZE..MAX_SALT_SIZE } &&
            wrappedKey.decodedOrNull()?.let { it.size == WRAPPED_SIZE && Envelope.looksEncrypted(it) } == true

    companion object {
        const val KDF_NAME = "PBKDF2-HMAC-SHA256+keystore-HMAC-SHA256"
        const val MIN_ITERATIONS = 600_000

        /** About 15-30 s on a phone: more is not a setting this app ever writes. */
        const val MAX_ITERATIONS = 10_000_000
        const val MIN_SALT_SIZE = 16
        const val MAX_SALT_SIZE = 64

        /** The envelope of the 32-byte data key: header, nonce, ciphertext, tag. */
        const val WRAPPED_SIZE = Envelope.HEADER_SIZE + Envelope.NONCE_SIZE + DataKey.SIZE + Envelope.TAG_SIZE

        private fun String.decodedOrNull(): ByteArray? = try {
            unbase64()
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}

/** Base64 of `iv || ciphertext` from the biometric key of [keyGeneration]. */
@Serializable
data class BiometricWrap(val wrappedKey: String, val keyGeneration: Int) {
    fun isValid(): Boolean = LockConfig.isKeyGeneration(keyGeneration) && LockConfig.decodedSize(wrappedKey) == LockConfig.KEY_WRAP_SIZE
}

/**
 * A moment on the clock that counts since boot ([Clock.elapsedMillis]), with the boot it belongs
 * to ([Clock.bootCount]). That clock starts again at every restart of the phone, so a time read
 * from it means nothing without knowing which boot it was read in.
 */
@Serializable
data class FingerprintPeriodStart(val elapsedMillis: Long, val bootCount: Int) {
    /** Neither value can be negative on a phone; a negative one is a damaged configuration. */
    fun isValid(): Boolean = elapsedMillis >= 0 && bootCount >= 0
}

/**
 * An agreement to the terms: their [version] and when "Agree and continue" was pressed on it, by
 * the date and time a person can set ([Clock.wallMillis]), in milliseconds since 1970. A record
 * for the person to look at, never something the lock times anything by.
 */
@Serializable
data class TermsAgreement(val version: Int, val confirmedAtMillis: Long) {
    /** A version of at least 1 (0 is "none"), and a time a device clock can give. */
    fun isValid(): Boolean = version >= 1 && confirmedAtMillis in 0..TrustedTime.MAX_WALL_MILLIS
}

class LockConfigUnreadableException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * Reads and atomically writes [file]. Blocking. [onWriteStep] and [directorySync] are passed on
 * to [writeAtomically]; the unit tests use them to stop a write at a step or to fail its
 * directory sync.
 */
class LockConfigStore(
    private val file: File,
    private val onWriteStep: (WriteStep) -> Unit = {},
    private val directorySync: (File) -> Boolean = ::syncDirectory,
) {
    private val json = Json {
        // Unknown fields (from a newer version) are ignored rather than making the data unrecoverable.
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    /** Null if there is none. @throws LockConfigUnreadableException if it exists but cannot be read. */
    fun read(): LockConfig? {
        if (!file.exists()) return null
        return try {
            val root = json.parseToJsonElement(file.readText()) as? JsonObject
                ?: throw LockConfigUnreadableException("The lock configuration cannot be read")
            val config = json.decodeFromJsonElement(LockConfig.serializer(), root)
            if ("messageLifetimeHours" !in root && "messageLifetimeDays" in root) {
                val legacyDays = (root["messageLifetimeDays"] as? JsonPrimitive)
                    ?.takeUnless { it.isString }
                    ?.content
                    ?.toIntOrNull()
                val migratedHours = legacyDays?.let(LockConfig.LEGACY_MESSAGE_LIFETIME_DAYS_TO_HOURS::get)
                    ?: throw LockConfigUnreadableException("The lock configuration cannot be read")
                config.copy(messageLifetimeHours = migratedHours)
            } else {
                config
            }
        } catch (e: LockConfigUnreadableException) {
            throw e
        } catch (e: SerializationException) {
            throw LockConfigUnreadableException("The lock configuration cannot be read", e)
        } catch (e: IllegalArgumentException) {
            throw LockConfigUnreadableException("The lock configuration cannot be read", e)
        }
    }

    /**
     * Replaces the stored configuration. Returns true once [config] is durable (it is what any
     * restart finds, even after a power loss); false if it is in place but a power loss may
     * still bring its predecessor back. See [writeAtomically].
     * @throws IOException if the stored configuration was not replaced.
     */
    @Throws(IOException::class)
    fun write(config: LockConfig): Boolean =
        writeAtomically(file, json.encodeToString(LockConfig.serializer(), config).toByteArray(), onWriteStep, directorySync)

    /**
     * Makes the configuration that is in place durable, with the directories that name it (the
     * security directory and the files directory); false if that could not be done. An earlier
     * run may have stopped between renaming it into place and syncing the directory.
     */
    fun sync(): Boolean = syncExisting(file, levels = 2, syncDirectory = directorySync)

    @Throws(IOException::class)
    fun delete() {
        deleteOrThrow(tempFileFor(file))
        deleteOrThrow(file)
        file.absoluteFile.parentFile?.let(directorySync)
    }
}

internal fun ByteArray.base64(): String = Base64.getEncoder().encodeToString(this)

internal fun String.unbase64(): ByteArray = Base64.getDecoder().decode(this)

/** Wall-clock and monotonic (since boot) time. */
interface Clock {
    fun wallMillis(): Long

    fun elapsedMillis(): Long

    /**
     * Which start of the phone [elapsedMillis] counts from: a number the system raises at every
     * boot. Null when it cannot be read, in which case a restart cannot be ruled out. Callers in
     * the lock guard against an exception all the same.
     */
    fun bootCount(): Int?
}

/**
 * The time limit of fingerprint unlock. The fingerprint opens the app only while the phone has
 * not been restarted since the period last started, and less than the chosen period has passed
 * since then on the clock that counts since boot. The period starts again at every successful
 * unlock and at every lock except "Lock & require passphrase", which clears the start at once;
 * when it has run out, only the passphrase opens the app, and that unlock starts a new period.
 *
 * Unlike [Backoff], a restart is never measured against the new clock: whatever the time since
 * boot says after a restart, the period has run out, because what matters is that the phone was
 * restarted, not how long it took. Every case that cannot be decided counts as run out, the
 * safe direction: no start recorded, a boot count that cannot be read, a time since boot below
 * the recorded start (which no single boot can produce).
 *
 * The wall clock is not consulted: anyone holding the phone can set it.
 */
object FingerprintPeriod {
    /** Whether the fingerprint may open the app now. Pure; [bootCount] and [nowElapsed] are read by the caller. */
    fun allows(start: FingerprintPeriodStart?, bootCount: Int?, nowElapsed: Long, periodSeconds: Int): Boolean {
        if (start == null || bootCount == null || !start.isValid() || bootCount < 0) return false
        if (start.bootCount != bootCount) return false
        if (nowElapsed < start.elapsedMillis || periodSeconds <= 0) return false
        return nowElapsed - start.elapsedMillis < periodSeconds * 1000L
    }
}

/**
 * The delay after failed passphrase attempts: the first [FREE_ATTEMPTS] failures cost nothing,
 * then 30 s, doubling per failure up to one hour. There is no wipe after N failures.
 *
 * The wait is timed with the time since boot and with nothing else. Within one boot that clock
 * runs exactly as fast as real time, asleep or awake, so the wait ends one delay after the
 * failure. A reboot restarts the clock: when the time since boot is below the stored start of
 * the wait, the phone was restarted during the wait, and [reanchor] starts the full delay again
 * from that moment (the caller stores it). When it is not below it (the phone has since been up
 * for longer than it had been at the failure), the stored start stays, and what is left of the
 * delay on the new clock applies. In both cases the time the clock shows as passed is never
 * more than the real time since the failure (a reboot only adds time the clock did not count),
 * so the wait is never shortened; and from whatever moment the app looks at it, it never lasts
 * longer than one full delay. A restart of the phone is the only thing that can put time back
 * onto it.
 *
 * The wall clock is deliberately not consulted. It cannot make the wait any safer, since the
 * clock since boot already never runs ahead of real time; and it can be set by anyone, or
 * corrected by the network, in either direction. A wait that followed it would be cut short by
 * setting the date ahead, or, worse in an app without any recovery, held for as long as the date
 * was set back: the right passphrase refused for days because a clock was corrected.
 */
object Backoff {
    const val FREE_ATTEMPTS = 4
    private const val FIRST_DELAY_MILLIS = 30_000L
    const val MAX_DELAY_MILLIS = 60 * 60_000L

    fun delayAfter(failures: Int): Long {
        if (failures <= FREE_ATTEMPTS) return 0
        val doublings = (failures - FREE_ATTEMPTS - 1).coerceAtMost(8)
        return (FIRST_DELAY_MILLIS shl doublings).coerceAtMost(MAX_DELAY_MILLIS)
    }

    /**
     * A configuration whose wait starts again now, if the phone was restarted during a wait that
     * is not over yet; null if nothing needs to change.
     */
    fun reanchor(config: LockConfig, clock: Clock): LockConfig? {
        if (delayAfter(config.failedAttempts) == 0L) return null
        val now = clock.elapsedMillis()
        if (now >= config.lastFailureElapsedMillis) return null
        return config.copy(lastFailureWallMillis = clock.wallMillis().coerceAtLeast(0), lastFailureElapsedMillis = now.coerceAtLeast(0))
    }

    /** Milliseconds until the next attempt is allowed (the full delay after an unhandled reboot). */
    fun remaining(config: LockConfig, clock: Clock): Long {
        val delay = delayAfter(config.failedAttempts)
        if (delay == 0L) return 0
        val now = clock.elapsedMillis()
        if (now < config.lastFailureElapsedMillis) return delay // A new boot not yet re-anchored.
        val elapsed = now - config.lastFailureElapsedMillis
        return if (elapsed >= delay) 0L else delay - elapsed
    }
}
