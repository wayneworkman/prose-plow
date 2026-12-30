# Security

This section describes what the code does. The classes are in
`app/src/main/java/us/theworkmans/proseplow/security/`, and their unit tests are the more
precise statement of every rule below.

## Contents

- [What is stored, and how](#what-is-stored-and-how)
- [The key hierarchy](#the-key-hierarchy)
- [The lock](#the-lock)
- [Messages expire](#messages-expire)
- [Reset, and no recovery](#reset-and-no-recovery)
- [What stays in memory](#what-stays-in-memory)
- [Other measures](#other-measures)
- [What this does not protect against](#what-this-does-not-protect-against)

## What is stored, and how

Everything is in the app's private storage.

| File | Content | Form |
| --- | --- | --- |
| `files/sessions/<id>.enc` | One unpinned chat: its messages, its draft, its model, title and pin state (`false`). The file's last-modified time is set to the date of its first message | Encrypted (`session:<id>`) |
| `files/pinned-sessions/<id>.enc` | One pinned chat: identical format and `session:<id>` purpose, stored in a separate directory so locked expiry can skip it (or apply the pinned-chat ceiling) without the data key or chat titles | Encrypted (`session:<id>`) |
| `files/session-index.enc` | The list of chats: the title, dates, model, pin state and number of messages of each, and the date of its oldest message | Encrypted |
| `files/notes/<id>.enc` | One shared Markdown file created in the Markdown files panel or by a model's file tools: its virtual `.md` path, UTF-8 text and timestamps | Encrypted |
| `files/note-index.enc` | The index of shared Markdown files and empty folders | Encrypted |
| `files/trusted-certs.enc` | User-trusted TLS leaf certificates pinned strictly to `host:port` | Encrypted (`trusted-certs`) |
| `files/brave-key.enc` | The user's Brave Search API subscription token, kept separate from `settings.enc` so it is never held in memory as a `String` between requests | Encrypted (`brave-key`) |
| `files/timers.enc` | The canonical list of armed countdown wakeup timers (label, prompt, model, target chat or `"new"`, fire timestamp, locked-context mode, unattended chain depth) | Encrypted (`timers`) |
| `files/schedules.enc` | The canonical list of recurring background prompt schedules (label, cadence, prompt, model, target chat or `"new"`, enabled state, next fire timestamp, locked-context mode) | Encrypted (`schedules`) |
| `files/inbox-priv.enc` | The PKCS#8 private key of the NIST P-256 (`secp256r1`) drop-box keypair used to ingest background wakeup outputs on unlock, decrypted into a temporary `ByteArray` only during ingestion and wiped immediately | Encrypted (`inbox-priv`) |
| `files/armed-jobs/<jobId>.enc` | One armed countdown timer's or enabled recurring schedule's locked-run payload (wakeup prompt, model settings, locked tool flags, optional staged Wikipedia endpoint/pinned DER certificates, Brave Search API key bytes/preferences and Web fetch preferences/pinned DER certificates when `"Allow while locked"` is turned on in each tool's settings, and — under "Include recent chat context" — recent context-fitting turns of the target chat): deleted immediately when a one-shot timer fires or is cancelled, and retained across firings for an enabled recurring schedule until paused, deleted or reset | Encrypted under its scoped per-job Keystore AES-256-GCM key (`proseplow.job.<jobId>`), never the data key |
| `files/armed-jobs/schedule.json` | Minimal alarm re-registration index (`jobId`, `kind`, `fireAtWallMillis`, `createdAtWallMillis`, plus non-secret `recurrence` cadence fields on recurring schedules) so non-exported `WakeupBootReceiver` and `WakeupRunner` can compute subsequent fire times and re-register alarms across reboots, locked multi-day runs and clock/time-zone changes without seeing prompts, labels, chat titles or model names | Plain JSON holding opaque UUIDs, timestamps and recurrence cadence only |
| `files/pending-inbox/<id>.enc` | One finished countdown or recurring scheduled wakeup turn written while locked (`"PPI"` v1 envelope, padded to an exact multiple of 16 KiB / 16,384 bytes), ingested chronologically into `sessions/` or `pinned-sessions/` and deleted at next unlock | Sealed with ephemeral NIST P-256 ECDH against `inboxPublicKey` + HKDF-SHA256 + AES-256-GCM |
| `files/settings.enc` | The settings: the system prompt, the tools turned on, the global Wikipedia endpoint and `"Allow while locked"` flag, the optional `en.wikipedia.org` contact email and its history, the Brave Search preferences (result count, SafeSearch, freshness, `"Always allow"`, `"Allow while locked"`), the Web fetch preferences (allowed domains, `"Allow all domains"`, private/local SSRF blocking, `"Allow while locked"`), the temperature, the longest reply and the context size of each model, whether the app has asked for permission to show notifications, whether optional notifications, microphone voice input or exact alarms are blocked in-app, the last-used timestamps of audited permissions, and how long chats and pinned chats are kept | Encrypted (`settings`) |
| `files/kept/*.enc` | Exact copies of files that could not be read completely, kept before they are replaced | Encrypted, as the original was |
| `files/security/lock.json` | The lock configuration: salt, iteration count, the wrapped data key or keys, the X.509/SPKI public key of the NIST P-256 drop-box (`inboxPublicKey`), the lock timeout, whether an answer is finished after locking, the count and time of wrong passphrase attempts, copies of how long chats and pinned chats are kept, the trusted time (see [Messages expire](#messages-expire)), whether background maintenance is on, and a copy of "Keep the model's memory after locking" | Plain JSON, because it must be readable before the app is unlocked. It holds no secret in the clear |

The models are assets of the APK and are not encrypted: they are public files.

Each encrypted file is one blob, except the model's saved memory (below):

    "PPE" | version 0x01 | nonce (12 random bytes) | AES-256-GCM ciphertext | tag (16 bytes)

The key is a 256-bit **data key** made from the system's random generator at first-time set-up.
A new random nonce is drawn for every write. The additional authenticated data is the four-byte
header followed by `proseplow:<purpose>`, where the purpose names what the blob is (for example
`session:<id>`), so a file that is renamed, or moved into the place of another, does not
decrypt. The purpose says what a blob is, not which version of it: an older copy of the same
file decrypts as well (see "What this does not protect against"). Files are replaced atomically
(temporary file, `fsync`, rename, `fsync` of the directory).

The model's saved memory of one conversation, `files/model-memory/<chat id>.enc`, is too large to
be one blob, and is a sealed stream instead: a 28-byte header (`"PPS"`, version 0x01, a random
stream id and the date of the oldest message it was made from) followed by chunks of 4 MiB, each
sealed with AES-256-GCM under its own random nonce and bound to the header, the purpose
`model-memory:<chat id>`, its place in the stream and whether it is the last. At most one exists,
and it is deleted whenever its chat expires or a message it was made from is edited or deleted, and whenever
a model's system prompt or tool switches change, since the memory holds the whole prompt the model
read; and because its first chunk carries a digest of the system prompt and tool text the model
last read for that chat (not of the ones the settings hold when it is saved), a memory whose
deletion did not happen is refused and deleted when the next unlock checks it. It is written to a temporary file of its own name and renamed without the two `fsync`s, because it can always be made again and
a damaged one fails authentication; its deletion is flushed. When it is written and read back is
described under [The lock](#the-lock) and [What stays in memory](#what-stays-in-memory).

## The key hierarchy

The data key exists on disk only wrapped: always by a key derived from the passphrase, and
optionally a second time by a fingerprint key.

    passphrase (Unicode NFC, UTF-8)
      -> PBKDF2-HMAC-SHA256, 600,000 iterations, 16-byte random salt        -> 32 bytes
      -> HMAC-SHA256 with the binding key, over a fixed label and those bytes -> passphrase key
    passphrase key  -- AES-256-GCM --> wraps the data key   (stored in lock.json)
    fingerprint key -- AES-256-GCM --> wraps the data key   (stored in lock.json, optional)
    data key        -- AES-256-GCM --> every stored file

- **The binding key** is an HMAC-SHA256 key that is generated in the Android Keystore, cannot be
  exported and needs no user authentication. Because the passphrase key depends on it, a copy of
  `lock.json` cannot be attacked away from the phone: every guess needs this phone's Keystore.
  A new binding key is made for every new passphrase and the old one is deleted once the new
  configuration has been written and flushed to disk, so an older copy of `lock.json` with an
  older passphrase no longer opens. StrongBox is not requested; the key lives in the trusted
  execution environment where the phone has one.
- **PBKDF2** is implemented in C++ (`pp_pbkdf2_hmac_sha256`, with a pure-Kotlin fallback over
  `javax.crypto.Mac` when native code is not loaded, as in JVM unit tests), so that the passphrase
  is turned into bytes in an array that is zeroed afterwards and working HMAC state is wiped before
  returning; both implementations are checked against the RFC test vectors and the JDK's
  implementation. The iteration count and the salt are read from `lock.json`; an iteration count
  below 600,000 or above 10,000,000, or a salt shorter than 16 or longer than 64 bytes, is refused
  as a damaged configuration.
- **The fingerprint key** is an AES-256-GCM key in the Android Keystore that can only be used
  after a strong (Class 3) biometric authentication, once per use, through the system's
  biometric prompt with a crypto object. The phone's PIN, pattern or password cannot authorise
  it. Android invalidates the key when a biometric is enrolled or all are removed; fingerprint
  unlock is then switched off, the passphrase is needed, and the app offers to set it up again.
- Changing the passphrase, turning fingerprint unlock on or off, and exporting or restoring an
  encrypted `.proseplow` backup in Security settings need the current passphrase (a fingerprint
  unlock does not allow them). How long the fingerprint works (see [The lock](#the-lock)) is
  chosen without the passphrase, like the time before the app locks.
- **Portable `.proseplow` backup key derivation (`Argon2id` + optional 128-bit 10-word export key +
  `HKDF-SHA256`).** Because a user-exported `.proseplow` backup file can be restored on a new phone,
  its encryption cannot depend on the source phone's non-exportable Keystore binding key. Instead,
  exporting a backup (`"PPB"` v1, 33-byte outer header holding magic `"PPB"`, version `0x01`, flags,
  big-endian `memoryKiB`, `iterations`, `parallelism` and a 16-byte random salt) stretches the NFC
  UTF-8 passphrase through clean-room C++ RFC 9106 `Argon2id` (`pp_argon2id`, 256 MiB / `262,144`
  KiB, 3 passes, 1 lane; pure-Kotlin `Argon2id` fallback in JVM tests; working 1 KiB blocks wiped
  before returning; restore headers above 512 MiB / `524,288` KiB or 16 passes are rejected before
  allocation) and mixes the 32-byte Argon2id output with an optional random 128-bit 10-word export
  key (`ExportKey`, on by default, encoded over an 8,192-word ASCII dictionary with a 2-bit SHA-256
  checksum checked before Argon2id runs) and the full 33-byte outer header via `HKDF-SHA256`
  (`info = "proseplow:backup-key:v1:" || header33Bytes`) into a single-use 256-bit `DataKey`
  sealing a `backup:v1` `SealedStream` (`"PPS"` v1, 4 MiB AES-256-GCM chunks). Modifying any byte
  of the 33-byte outer header changes the HKDF-derived key and fails chunk 0's GCM tag immediately.
  Before export, pending locked-wakeup drop-box items (`files/pending-inbox/`) are ingested and
  queued writes flushed; every existing encrypted store (`settings.enc`, `session-index.enc`,
  `sessions/*.enc` and `pinned-sessions/*.enc` with their first-message `lastModified` dates,
  `note-index.enc`, `notes/*.enc`, `trusted-certs.enc`, `brave-key.enc`, `timers.enc` and
  `schedules.enc`, plus non-secret `LockConfig` policy settings) is authenticated under its live
  purpose and wiped from temporary plaintext buffers chunk by chunk, while `model-memory/`, `kept/`,
  `armed-jobs/` and `inbox-priv.enc` are excluded. Restoring (from `"Restore from backup"` on
  first-time set-up or `"Restore backup"` in Security settings) generates a brand-new random
  `DataKey` and a fresh Keystore binding key, authenticates and re-seals every record into a
  private staging directory (`files/restore-staging.tmp/*.enc.tmp`) before touching live files or
  `lock.json`, drops past-due one-shot countdown timers while re-staging unexpired timers and
  enabled recurring schedules under fresh `proseplow.job.<id>` Keystore keys, provisions a fresh
  NIST P-256 `inbox-priv.enc` keypair, and swaps the verified files into place atomically.
- **Per-job scoped Keystore keys and the NIST P-256 drop-box keypair for locked wakeups.**
  The master data key is never kept or opened for a background countdown wakeup timer or recurring
  scheduled prompt while locked. Instead, each armed timer or enabled recurring schedule generates a
  non-user-authenticated 256-bit AES-GCM key in the Android Keystore (`proseplow.job.<jobId>`, AAD
  `proseplow:job:<jobId>:v1`) that wraps only that job's staged bundle
  (`files/armed-jobs/<jobId>.enc`: its wakeup prompt, model sampling parameters, locked tool flags,
  optional staged Wikipedia endpoint and pinned leaf certificates, staged Brave Search API key bytes
  and preferences, and staged Web fetch preferences and pinned leaf certificates when
  `"Allow while locked"` is explicitly turned on in each tool's settings — live-refreshed while
  unlocked whenever settings, trusted certificates or `brave-key.enc` change so turning `"Allow
  while locked"` off or clearing the API key purges staged secrets on disk immediately — and, under
  the default "Include recent
  chat context" choice, refreshed when locking and immediately purged if the target chat is deleted,
  recent context-fitting turns of its target chat, or only the prompt under "Standalone prompt
  only"). The moment a one-shot timer fires (before inference begins) or is cancelled, both
  `proseplow.job.<jobId>` and `files/armed-jobs/<jobId>.enc` are deleted so a fired timer's staged
  payload cannot be decrypted again. By contrast, when an enabled recurring schedule fires while
  locked, `proseplow.job.<jobId>` and `files/armed-jobs/<jobId>.enc` are kept (and exempted from
  `ExpiredFiles.sweep`), while `WakeupRunner` immediately advances the entry's `fireAtWallMillis`
  in `schedule.json` from its non-secret `recurrence` specification and arms the next `AlarmManager`
  wakeup so the schedule continues firing across multiple days while locked; pausing (disabling) or
  deleting the schedule (or resetting app data) deletes `proseplow.job.<jobId>`,
  `files/armed-jobs/<jobId>.enc` and its `schedule.json` entry at once. To persist the model's
  finished wakeup turn while locked
  without the data key, set-up (and the first unlock of an upgraded installation lacking one)
  generates a NIST P-256 (`secp256r1`) keypair, seals the PKCS#8 private key under the data key in
  `files/inbox-priv.enc` (purpose `inbox-priv`), and records the X.509/SPKI public key in
  `lock.json` (`inboxPublicKey`). When a locked wakeup finishes, `InboxCrypto.seal` generates an
  ephemeral P-256 keypair, runs ECDH + HKDF-SHA256 + AES-256-GCM, pads the `"PPI"` v1 envelope to
  an exact positive multiple of 16 KiB (`16,384` bytes) in `files/pending-inbox/<id>.enc`, wipes all
  working byte arrays, clears native engine buffers (`engine.forget()`), posts the fixed
  `"Your answer is ready."` notification, and releases its process hold so `END-01` kills the
  process. At the next unlock, `PendingInboxStore` decrypts `inbox-priv.enc`, ingests every valid
  `pending-inbox/*.enc` file in chronological order into its target chat (in `sessions/` or
  `pinned-sessions/`, or a separate new chat per occurrence when `"new"` or expired), deletes each
  ingested `.enc` file, and overwrites the PKCS#8 private-key bytes and ECDH/HKDF buffers with zeros
  in `finally`.

## The lock

- Nothing exists before the passphrase does: no data key, no Keystore key and no configuration
  are made until first-time set-up has a passphrase that meets the rules (10 to 1,024
  characters, counted after Unicode normalisation, and not only digits).
- The lock cannot be turned off. The stored configuration has no field for that, and a
  configuration without a passphrase wrap cannot be read.
- The app is locked whenever its process starts, and after it has been in the background for the
  chosen time (immediately, 1 minute by default, 5 or 15 minutes). The time is measured on the
  clock that keeps counting while the phone sleeps, and it is checked again before anything is
  shown when the app comes back. "In the background" begins when Android stops the app's
  screen, not when the screen merely loses the focus: the fingerprint prompt and the question
  about notifications take the focus too, and must not lock the app. Android stops a screen a
  fraction of a second after it was left (on the phone that was tested, between 0.2 and 0.5
  seconds after the Home gesture), so someone who leaves and comes straight back within that
  moment finds the app as it was, also with "immediately".
- **The lock keeps its time out of sight.** The timer that locks the app is part of the app's
  process, and on the phone that was tested (Android 17) Android counted that process as cached
  within one or two seconds of leaving the screen and froze it about a minute later; a frozen
  process, or a phone asleep with its screen off, runs no timer. So from the moment the app
  leaves the screen unlocked with a lock time other than "immediately", until that lock has
  happened or the app is back on screen, the app keeps its process alive with the same
  foreground service that finishes an answer, and the processor awake with the same partial wake
  lock (taken for two minutes at a time and renewed every minute while the service is in the
  foreground, so that it is never held more than two minutes beyond the service). The service is
  started in the same call that starts the timer, when Android reports that the screen was left:
  Android allows an app to start a foreground service while it has a visible screen and for a
  few seconds after its last one was hidden (five by default, from Android 12), and on Android 9
  to 11 for as long as the app has not yet been idle in the background for about a minute. When
  the lock happens, the service stays until the session is closed and the key overwritten, as
  after an answer, and then the process ends as described below; an answer that is still being
  written then is finished behind the lock (the next point) on the same grounds as always. When
  an answer ends while the app is out of sight and still unlocked, the service stays until the
  lock. With "immediately" the app locks as it leaves the screen, and the service is started in
  that same call for the closing of the session, which saves the model's memory and so takes
  seconds (see below); that closing saves only if the service really runs, and otherwise closes
  as "Lock now" does. When there is nothing to save (the switch off, Android 9 to 11, no model
  loaded, no conversation held, or its memory already on disk as the model holds it), the
  service is not started at all and the session is closed at once as "Lock now" closes it. While nothing but the lock is waited for, its notification says
  "Unlocked; it locks itself when its time is up."; while an answer is being written it says
  "Writing an answer…"; and while only the closing of a session after the lock is waited for,
  "Locking the app…". Each is one fixed sentence in the same notification, whose kind is named
  "Running in the background" in the phone's settings.
- **When Android does not keep the app running, the lock waits for the return.** If Android
  refuses the service, starts it without putting it in the foreground (as it does when the app's
  background use is restricted: App info, Battery, "Restricted", or "Allow background usage"
  off), or later takes it out of the foreground or stops it, nothing else changes and nothing
  asks for it again until the app next leaves the screen: the lock happens when the frozen
  process is next allowed to run, and at the latest when the app is opened, before anything of
  the session is shown, counted from when it was due. Until then the data key and the decrypted
  chats stay in the memory of the frozen process. Without the permission to post notifications
  (Android 13 and later; the app asks for it at the first answer), the service runs all the same
  and the notification is simply not shown in the notification drawer; Android then still lists
  the app among the active apps in the quick settings.
- When it locks, the screens are torn down at once, a reply that is being written is stopped and
  kept as a stopped message (the lock waits up to ten seconds for the engine to let go), and so
  is a restore of the model's memory that is under way. Then the model's memory of the
  conversation is saved, for a lock by itself and at the end of an answer finished behind the
  lock, but only while the foreground service keeps the phone awake at that moment: a save that
  began when the app left the screen is waited for, or one is begun if what is on disk is not
  already what the model holds, for at most ten seconds in all; then whatever is still saving is
  stopped. "Lock now", a reset, and a lock by itself with nothing keeping the phone awake skip
  this step: they wait for no save, begin none, and stop one that is under way ("Lock now" and a
  reset before anything else, so that a save stuck on a storage that does not answer cannot hold
  them up), and a memory an earlier save completed stays on disk. If the service stops while a
  save is under way, the save is stopped at that moment and the closing goes on as for "Lock
  now". With "immediately", when there is something to save, the closing first waits, for at
  most five seconds, to hear whether the service could be started.
  Then the inference engine is told to forget the conversation and keep what was saved of it
  (again up to ten seconds), the writes that are waiting get up to ten seconds to finish, and
  the data key is overwritten with zeros whether or not any of that did. Closing a session
  therefore takes at most four waits of ten seconds each (three for "Lock now" and a reset),
  plus the moment a passphrase check that is running at the same time needs to return. These
  waits are counted on clocks that stand still while the phone sleeps, which is why the save,
  the wait that a lock by itself adds, happens only while the service keeps the phone awake.
  The other waits (the five seconds of "immediately", and the three every closing has) are not
  covered by the service when it does not run: each is bounded and normally takes a fraction of
  a second, but a phone that sleeps in the middle of one keeps the key in memory until it
  wakes. A write
  that the storage does not complete in that time is not waited for, so that it cannot keep
  the key in memory; only a reset waits for it, because a reset deletes the files. A save of
  the model's memory that was stopped is the same: its own thread may still write a chunk that
  was encrypted before the key went, and then removes what it wrote; the process does not end
  before that thread has returned. An unlock that comes while a lock is still saving waits for
  that lock to finish, within the same bounds.
- **When the model's memory is saved.** Only on Android 12 and later, and while "Keep the
  model's memory after locking" is on (the default). When the app leaves the screen unlocked
  and no answer is being written, the model's memory of the conversation it worked on last is
  saved, provided reading again what is new since the last save would take the model more than
  about ten seconds; when an answer ends while the app is out of sight and still unlocked, the
  same, and the service that kept the app running for the answer stays until that save has
  ended. A memory is saved at all only when reading it again would take at least twenty
  seconds (by the measured curve of the model, or for Shard-2, which has none, by the speed the
  app last saw it read at; nothing is saved for it before that). Saving on leaving the screen is the main path, because Android freezes the app about
  a minute after it leaves the screen and the lock's timer may then run late; on the tested
  phone a 600 MB save begun when the screen was left took about two seconds. At most one saved
  memory exists. After an unlock it is read back for the chat on screen once its model is
  loaded, before the first answer ("Restoring the conversation…" under a reply that waits for
  it), and checked first against the build, the model file, the chat's messages as they are
  now and the model's system prompt; whenever it does not fit, it is deleted and the conversation is read as before.
- **An answer can be finished behind the lock.** When the app locks by itself (the timeout, or
  the check on coming back) while an answer is being written, and "Finish the answer after
  locking" is on (the default), everything above happens for the screen: it is torn down, the
  lock screen is all there is to see or capture. But the unlocked session is left alive, data
  key included, and told to start nothing new, provided the service that keeps the app running
  in the background is really in the foreground at the moment of locking, as Android says then,
  and the app's background use is not restricted. Otherwise (Android refused the service, or
  returned from `startForeground` without granting it, has since taken it out of the
  foreground, or will do so as the app leaves the screen because its background use is
  restricted) the answer is stopped and the key overwritten as with the setting off, since
  nothing would then keep the app awake to end the session on time. When that one answer is
  finished, ten minutes after the moment of locking if it is not, or the moment Android stops
  that service on the way (the answer is then stopped and kept as a stopped message), the
  session is closed in the order described above, the model's memory with the finished answer
  saved on the way while the service still runs (not when the session ends because Android
  stopped it), which takes at most four waits of ten seconds, and the key is overwritten.
  The ten minutes count whatever the model is doing: reading a long conversation again is
  part of the answer, so one that takes longer than that to read is not finished behind the
  lock (see [The context grows with the conversation](models.md#the-context-grows-with-the-conversation)).
  "Lock now" is the stronger action and never leaves anything alive, whatever the setting; a
  reset ends it too. The lock screen shows "An answer is being finished behind the lock." and
  the button "Stop the answer" for as long as this lasts; the button ends it at once (the answer
  is kept as a stopped answer, the session closed, the key overwritten), and, unlike "Lock now",
  saves the model's memory on the way as every end of such an answer does; it asks for no
  passphrase, because stopping only takes away what someone could otherwise wait
  for. The setting is a field of `lock.json`, because it is needed while the app
  is locked; a file without the field means on.
- **Unlocking in that time is a real unlock.** The passphrase is put through the whole key
  derivation and the Keystore, or the fingerprint through its prompt and its key, exactly as
  from a cold lock, with the same count and the same waits; that a key happens to be in memory
  shortens nothing, and a failed attempt changes nothing about the answer under way. Only a
  success, and only if the key it produced is the key of the session behind the lock, puts
  that same session back on the screen, so the answer is neither lost nor begun again.
- **The process ends when it is no longer needed.** Whenever the app is locked, no session is
  being finished or closed, no background maintenance job or countdown/scheduled wakeup run is
  active, nothing is being checked or written, and no screen of the app is
  visible, it kills its own process. The session's last write (or the wakeup run's durable
  `pending-inbox/<id>.enc` write and `engine.forget()`) has returned by then, so
  nothing is lost, and the task stays in the list of recent apps: opening it is a cold start
  into the lock screen. The app never does this while it is visible, while an answer or background
  wakeup is running, or before the files are written.
- **The model makes way for the key derivation.** Turning a passphrase into a key is meant to
  take a second or two of one processor core, and next to a model that keeps the fast cores
  busy it took several times as long. So while a passphrase is being checked (an unlock while
  an answer is finished behind the lock, a check or a change in Settings), the answer under way
  pauses between two tokens, or between two chunks of the conversation it is reading (beyond
  1,024 tokens a chunk is 128 or 256 tokens, which can take a few seconds, more the longer the
  conversation; see [The context grows with the conversation](models.md#the-context-grows-with-the-conversation)),
  and goes on when the check has returned, whatever its result. The pause is not an end: nothing of the
  answer is lost, the ten minutes above go on counting, and stopping the answer, "Lock now"
  and a reset work during it as always.
- **Wrong passphrases are slowed down.** The first four wrong attempts cost nothing. The fifth
  costs 30 seconds, and every further one doubles the wait, up to one hour. An attempt is
  counted on disk before it is checked, so killing the app in the middle of a check does not
  avoid the count. Wrong passphrases entered in Settings count as well. The wait is timed on
  the clock that counts from the phone's start and never on the date and time, so setting the
  phone's clock, in either direction, neither ends a wait nor prolongs it. A restart of the
  phone during a wait starts the full wait again. The right passphrase ends the count, and so
  does a successful fingerprint unlock. There is no wipe after a number of failures.
  Fingerprint attempts are limited by Android itself.
- **The fingerprint has a time limit.** The fingerprint opens the app only while the phone has
  not been restarted since the period last started and less than the chosen period has passed
  since then: 15 minutes, 1 hour (the default), 8 hours, 24 hours, 2 days or 3 days, chosen in
  Settings ("Fingerprint works for"); there is no choice without a limit. The period starts again
  at every successful unlock, by passphrase or fingerprint, and at every lock — the timeout,
  "Lock now", and the end of the time in which an answer is finished behind the lock — except
  "Lock & require passphrase" (offered alongside "Lock now" in the chat menu and in Settings
  while fingerprint unlock is on), which locks at once as "Lock now" does and clears the
  recorded start of the period so that the next unlock requires the passphrase. A lock starts it
  at the moment the lock was due, never later: when the app left the screen plus the timeout,
  even if Android kept the app frozen or the phone asleep so that the lock only happened when
  the app was next opened, and for the finishing time at most ten minutes after that. Otherwise only
  the passphrase opens the app, and the lock screen says so instead of showing the fingerprint
  prompt or its button; after that unlock the fingerprint works again. The time is measured on
  the clock that counts from the phone's start, never on the date and time, which anyone holding
  the phone can set, and a restart is recognised by Android's count of boots
  (`Settings.Global.BOOT_COUNT`). Whatever cannot be decided counts as run out: a count that
  cannot be read, a time below the recorded start, a `lock.json` from before this existed
  (after that update the passphrase is needed once). The check is made again at the moment the
  fingerprint is used, so a prompt that was showing while the time ran out opens nothing.
  Running out deletes nothing: the fingerprint key stays and fingerprint unlock stays on. The
  app only looks at the time when it is opened, so deleting the key would add nothing against
  someone who could get past that check (see below) and would mean setting fingerprint unlock
  up again every time. The start of the period is stored in `lock.json` at a lock only after the
  data key has been overwritten, and before the app ends its process.

## Messages expire

Unpinned chats are deleted whole once the time chosen in Settings ("Delete chats after") has passed
since a chat's first message: 1 hour, 12 hours, 24 hours, 3 days, 7 days (the default), 30 days,
90 days or never. Pinned chats ("Pin chat" in the drawer or menu, counted by a badge at the top of
the drawer) live in `files/pinned-sessions/<id>.enc` under the same `session:<id>` purpose and
ignore "Delete chats after"; a separate setting ("Keep pinned chats") keeps them until unpinned (the
default) or caps them at 90 days since their first message. Unpinning a chat whose first message is
already older than "Delete chats after" asks for confirmation first, because unpinning deletes it at
once. There are no keys per period: deletion goes by the timestamp of each chat's first message.

- **What goes together.** A chat's age is measured strictly from its first (oldest) message,
  giving a hard upper bound on how long any conversation context can live on disk. Once that
  first message is older than the limit, the entire chat is deleted whole — every message (even
  if replies were just added), its unsent draft, its file, its kept copies, its saved model
  memory and its entry in the list; if it was the chat on screen, a new empty chat with the
  same model takes its place. If the settings cannot be read, the limit is the copy kept with
  the lock (`messageLifetimeHours`, migrating legacy `messageLifetimeDays` cleanly) and never
  the default, so a damaged file cannot delete what you chose to keep.
- **When, while unlocked.** At every unlock before any chat is shown, when a stored chat is
  opened, every minute, and at once when the limit is shortened (which asks for confirmation
  first). A chat whose answer is being written is left alone until that answer has ended. If
  the model still holds the conversation of a chat that expired, its memory is marked not to be
  saved and the model is made to forget it.
- **When, while locked.** Every time the app's process starts, before anything can be
  unlocked, including when it is opened and not unlocked. Without the key it judges whole files:
  every save sets a chat file's last-modified time to the date of its first message (and an
  unlock re-stamps surviving chat files written by an earlier version that dated them by their
  newest message), so a file in `files/sessions/` whose date is past `messageLifetimeHours` — or a
  file in `files/pinned-sessions/` whose date is past `pinnedLifetimeHours` when "90 days" is
  chosen — has reached its lifetime and is deleted whole with its saved memory and kept copies
  (under "Until unpinned", `files/pinned-sessions/` and the saved memory and kept copies of pinned
  chats are skipped); draft-only chats, pending wakeup drop-box files (`files/pending-inbox/*.enc`),
  kept copies and the
  leftovers of interrupted writes go by their own dates. This uses readable copies of both limits
  in `lock.json`, which every unlock writes again from the encrypted settings. It runs as part of
  the lock's own work, so it never runs beside an unlock, and it deletes nothing while a session
  is still alive behind the lock. The list of chats names the deleted chats until the next
  unlock, which drops them without a word.
- **When the app is not used.** With "Background maintenance" on (the default) and a finite
  limit chosen for either regular chats or pinned chats, Android's job scheduler wakes the app
  periodically — every 15 minutes when the shorter active limit is 1 hour, every hour for 12
  hours, and every 6 hours for 24 hours and longer (cancelled when "Never" is paired with "Until
  unpinned", or when the switch is off) — also after a restart of the phone, and the
  start of the lock does the deletion above; the job holds the app until that is done and then
  lets it end as it always does. If the app was already running, the job asks the lock for the
  same deletion. It never unlocks anything, never loads a model and shows no notification. The
  job is kept across restarts with `RECEIVE_BOOT_COMPLETED`, which is used only while the job is
  scheduled: turning the switch off or leaving both limits off cancels the job.
- **Which time.** Anyone holding the phone can set its date. Chats are therefore dated, and
  aged, by a trusted time that never goes back: the date and time, or the last trusted time
  plus the time the phone has been running since it was recorded (within the same start of the
  phone, by Android's count of boots), whichever is later. It is stored in `lock.json` at every
  unlock, every lock and every start. Setting the date back keeps nothing alive; setting it
  forward is believed.

## Reset, and no recovery

There is no recovery key, no reset link and no second way in. A forgotten passphrase leaves one
way on: "Reset app data", which is offered on the lock screen, on the error screens and in
Settings. It asks for no passphrase, because it is the way on when the passphrase is forgotten;
it asks you to type the word `delete`. It then deletes every Keystore key of the app first, from
which moment nothing stored can be decrypted, then every file and the cache, and the lock
configuration last, and the app starts again with the terms and first-time set-up. If something could not be
deleted, the app says what.

The app's data is in no automatic backup: `allowBackup` is off and the data extraction rules exclude
everything from OS cloud backup and from automatic device-to-device transfer. Unless you have
exported an encrypted `.proseplow` backup yourself (and kept its passphrase, plus its 10-word
export key when enabled), uninstalling the app, resetting it or losing the phone loses the chats.

## What stays in memory

- While the app is unlocked, the data key, the decrypted chats and settings, and the model's
  working memory of the conversation are in the app's memory. That working memory is the
  model's context: 4,096 tokens at the start (2,048 for Boris-2), and more when a conversation
  has made it grow, up to a quarter of the phone's memory (see
  [The context grows with the conversation](models.md#the-context-grows-with-the-conversation)).
- When the session is closed (at a lock, or when an answer that was finished behind the lock
  is saved), and after the model's memory was saved where the lock saves it (up to ten seconds
  in which the key and the conversation are still in memory), the data key's array is zeroed and the key refuses every further use, and the
  engine clears the model's memory of the conversation: the native session overwrites its own
  buffers and the saved checkpoints in place before it frees them, which takes between 15 and
  about 160 milliseconds on the phone that was tested, depending on the model. That was
  measured with contexts of the starting size; a context that has grown has more to
  overwrite. Clearing also returns the context to its starting size, so the memory a long
  conversation took is given back to the phone.
- The engine overwrites its own arrays of token numbers too: its copy of what the model's
  memory holds, whenever that memory is cleared, and the arrays each answer makes on the way
  (the tokenised prompt, the tokens of every text it tokenised, the parts it handed to the
  native side, and the bytes of every text it handed to the tokenizer) as soon as that answer
  ends, whether it was finished, stopped, failed or cancelled. The native binding overwrites
  its copies of what it was handed. The texts themselves are Java strings, and the bytes of a
  reply's tokens become strings straight away.
- That does not reach everything. llama.cpp makes copies of its own while it works and frees
  them without overwriting them: measured on that phone after the native clear, copies of the
  prompt's text were still readable in the process for two of the four models, and copies of
  the prompt's token numbers for all four, some of them even after the session was closed (the
  token numbers of replies were not). Java strings cannot be overwritten at all.
- Saving and reading back the model's memory hands it to Android's AES-GCM one chunk of 4 MiB
  at a time, from a direct buffer that is overwritten after every chunk, and through no other
  array. (On Android a direct buffer is itself an array of the runtime, but one that is never
  moved, so overwriting it in place leaves no older copy behind.) What the cipher itself keeps
  of the chunk it last worked on is not the app's to wipe. On Android 9, 10 and 11 the platform's cipher copies every chunk it is
  given into memory of its own that cannot be wiped, which would leave the model's memory of a
  conversation (and, in its first chunk, the token numbers) in the process at every save and
  restore; so there the app never saves or restores it, deletes a saved memory it finds, and
  shows the setting disabled. From Android 12 on that copy is not made: as read in Android's
  source (Conscrypt's `OpenSSLAeadCipher` of Android 11 to 16, and its `native_crypto.cc` and
  libcore's `DirectByteBuffer` and `Cipher` of Android 12), the cipher then seals and opens
  direct buffers in place, and copies its input only when input and output overlap, which two
  separate buffers cannot. That was read in the source, not measured on a phone. When llama.cpp reads a saved memory back,
  it gathers the token numbers of the whole conversation in lists that the native session
  overwrites before freeing them (measured on a desktop, not on the phone).
- **So the process is ended.** When the app is locked, has nothing left to finish and is not
  on screen, it ends its own process (see "The lock"), and with the process every one of
  those copies is released, in the app's memory and in the native library's. Until that
  happens (the lock screen is still being looked at, or an answer is being finished) they
  remain.
- Full-text chat search in the drawer writes no index to disk. It matches chat titles and any
  already-loaded conversation in memory, and scans unloaded encrypted chat files one by one: each
  file is decrypted into a `ByteArray` whose UTF-8 JSON message text, tool summaries and draft are
  decoded into a reusable `CharArray` working buffer, and both arrays are overwritten with zeros
  after each file (and after each scanned field) before moving on. Java `String`s are allocated
  only for matching preview snippets, never for non-matching chats; the query text typed into the
  search field and those snippet strings remain subject to Java string lifetimes until cleared and
  collected or until the process ends.
- The Brave Search API key (`files/brave-key.enc`) is never stored as a field on `AppSettings` and
  never kept in memory across requests. At unlock, `BraveApiKeyStore` decrypts the blob once into a
  `ByteArray`, checks that it holds printable single-line ASCII bytes, overwrites that array with
  zeros immediately, and exposes only a `Boolean` presence flag. When saving a key, the characters
  are copied from the masked input field into a `CharArray` (emptying the field at once), sealed
  from a temporary `ByteArray`, and both arrays are overwritten with zeros in `finally`. When a
  user-approved `brave_search` request (or "Test API key") runs, `BraveSearchHttpClient` decrypts
  the key inside `useKey` into a `ByteArray` and temporary `CharArray`, sets `X-Subscription-Token`
  on the single-request `HttpsURLConnection`, and overwrites both arrays with zeros in `finally`
  (leaving only the short-lived `String` required by `URLConnection.setRequestProperty` and the
  masked text field's internal editor buffers until collected or until the process ends). When
  `"Allow while locked"` is turned on in `Settings -> Tools -> Brave Search`, arming or refreshing a
  timer or recurring schedule for a model with Brave Search enabled copies the key bytes into that
  job's `ArmedJobBundle`, seals `files/armed-jobs/<jobId>.enc` under `proseplow.job.<jobId>`, and
  zeroes the in-memory `ByteArray` in `finally` (`wipeSecrets()`); during a locked wakeup run,
  `LockedJobBraveApiKeyProvider` hands `BraveSearchHttpClient` a fresh zeroed-on-exit `ByteArray`
  copy per call and `runLockedWakeup` wipes the bundle's `ByteArray` in `finally`. Turning `"Allow
  while locked"` off or tapping "Clear key" while unlocked immediately re-stages all armed jobs on
  disk without the key bytes.
- On-device English voice input (`VoiceInputController`, `native/speech/`) captures 16 kHz mono
  16-bit PCM strictly in memory and never writes audio to disk. Each completed utterance chunk
  segmented by Silero VAD is copied into a float array, transcribed by `whisper-base.en` in C++,
  and overwritten with zeros (`fill(0)`) immediately after transcription; `native/speech/` wipes
  Silero VAD's LSTM/context state and Whisper's PCM, log-Mel, decoder KV, compute and token/text
  scratch buffers via `pp_speech_wipe` after every call and on close. Leaving the screen, turning
  the screen off, switching or deleting chats, removing Microphone permission or locking the app
  immediately stops capture and zeroes all remaining buffers. Once a transcribed English segment is
  appended into the chat draft, it becomes a Java `String` subject to ordinary draft encryption and
  string lifetimes until the process ends.
- On-device English text-to-voice readout (`VoiceOutputController`, `ProseSpeechCleaner`,
  `native/speech/`) never auto-speaks and never writes audio to disk. When you tap
  "Read message aloud" on a finished assistant reply, visible prose is cleaned into sentence chunks
  and synthesised sentence by sentence at 24 kHz mono 16-bit PCM by `kokoro-82m` in C++, played
  directly through `AudioTrack` without creating a `MediaSession` (so nothing appears on the
  system's lock-screen media controls), and each `ShortArray` PCM chunk is overwritten with zeros
  (`fill(0)`) in `finally` as soon as `AudioTrack.write` finishes or stops, while `native/speech/`
  wipes all phoneme IDs, hidden activations, STFT/harmonic buffers and float/int16 PCM arrays via
  `pp_speech_wipe` after every call and on close. Unplugging headphones or disconnecting Bluetooth
  (`ACTION_AUDIO_BECOMING_NOISY`), tapping "Stop reading" or the microphone button, editing or
  regenerating, switching or deleting chats, leaving the chat screen, backgrounding (`onStop`),
  turning the screen off (`ACTION_SCREEN_OFF`) or locking the app immediately pauses and flushes
  `AudioTrack`, cancels synthesis and zeroes all queued PCM buffers.
- A passphrase is taken out of its text field as a character array, and that array and the keys
  derived from it are wiped after use. The text field itself is not the app's to wipe: it is
  emptied, but the buffers in which it held what was typed stay in memory, with what they
  hold, until the garbage collector reuses them. A passphrase that contains characters which
  had to be normalised also passes through one Java string, which cannot be wiped.
- What cannot be wiped stays until the garbage collector reuses the memory or the process ends:
  the copies of keys inside the Java cryptography classes, the text fields' buffers just
  mentioned, the strings in which the text fields, the Markdown renderer, the JSON codec and
  the engine's prompt formats held chat text, and any copy of an array that Android's garbage
  collector made when it moved the array in memory before it was overwritten.
- While an answer is being finished behind the lock, everything of the first point is still in
  memory, the data key included: for at most ten minutes, and then for as long as the session
  takes to close (at most four waits of ten seconds each, see [The lock](#the-lock)).
- While the app is unlocked and out of sight, waiting to lock itself, everything of the first
  point is in memory as well, for the time chosen. The app keeps itself running for that time so
  that the lock happens on time; where Android does not allow that, the process is frozen with
  all of it in memory until the lock is made up for, at the latest when the app is opened again.
- The loaded model stays in memory for as long as the process lives, across "Lock now" for
  one. Its weights are no secret. After the process has ended, the next unlock loads it again.
- Nothing decrypted is put into the saved instance state, and the main code contains no logging
  call; both are checked by tests that read the sources.

## Other measures

- The window has `FLAG_SECURE` set from its first frame, which keeps it out of screenshots,
  screen recordings and screen sharing, except while the app is unlocked and a screenshot
  allowance runs (see [What the app does](../README.md#what-the-app-does)). The allowance exists in memory only and is timed on
  the clock that counts from the phone's start, so changing the date does not stretch it. When
  it ends while the app is open, the screen is built again, so that a dialog or a menu that
  was opened during it does not stay capturable. The preview in the app switcher is switched
  off separately and always.
- **Where a passphrase is typed, nothing is captured, allowance or not.** The set-up screen, the
  lock screen and the error screens have `FLAG_SECURE` set whatever the allowance says: locking
  the app does not end an allowance, but it has no effect until the app is unlocked again within
  its time. The dialogs of the unlocked app in which a passphrase or 10-word backup export key is
  typed or shown (changing or confirming the passphrase, displaying a newly generated 10-word
  export key, or entering backup restore credentials) have `FLAG_SECURE` set by a setting of their
  own. A passphrase field shows a bullet for every
  character from the moment it is typed, never the last character, and gives accessibility
  services bullets instead of the typed text.
- Every text field asks the keyboard not to learn from it
  (`IME_FLAG_NO_PERSONALIZED_LEARNING`). Keyboards may ignore the request.
- The app's windows are excluded from autofill.
- Text copied out of the app is marked as sensitive, which hides it in the clipboard preview of
  Android 13 and later. That holds for the copy buttons and for Copy and Cut in the menu of a
  text selection alike: every clip passes through one wrapper around the clipboard.
- Selecting text hands it to nothing outside the app. The text library's "smart selection",
  which gives a selection to the system's text classifier, is switched off, and the menu of a
  selection offers Cut, Copy, Paste and Select all only: the entries that other apps register
  for selected text (Translate, Search and the like), the classifier's suggestions and autofill
  are left out.
- A tap is discarded while another app's window covers the place that is tapped
  (`filterTouchesWhenObscured`, on the app's screen and on each of its dialogs and menus), so
  an overlay cannot pass a tap through to a button that the user does not see. The app says so
  in a short message when it happens on its screen.
- The app's one activity has an empty task affinity, which on Android 9 and 10 keeps another
  app from joining this app's task by its name (see "What this does not protect against"). It
  is the only exported component the app declares (`WakeupAlarmReceiver`, `WakeupBootReceiver` and
  `UsbPermissionReceiver`,
  which handle internal `PendingIntent` countdown and recurring schedule alarms,
  `ACTION_BOOT_COMPLETED` / `ACTION_TIME_CHANGED` / `ACTION_TIMEZONE_CHANGED` alarm
  re-registration, and explicit `UsbManager.requestPermission` callbacks during unlocked USB app
  sharing, are all `android:exported="false"`); a library adds one more, the receiver
  through which the system's shell installs a start-up profile, which other apps cannot call
  (it requires the `DUMP` permission). No build type contains the user interface library's
  preview activity.
- The app's two notifications are each one fixed sentence: the ongoing one says "Writing an
  answer…", "Unlocked; it locks itself when its time is up." or "Locking the app…", the other
  "Your answer is ready.". The code that builds them has no access to a chat, and a test that reads
  the sources fails if a notification is ever given a text with something filled in.
- The service that keeps the process alive while an answer is written, or while the lock waits
  out of sight, is not exported, takes
  no commands and does nothing itself; its type is "special use", stated in the manifest,
  because Android has no type for running a model on the device. The wake lock it holds has a
  time limit and is renewed, so it cannot be left held.
- The check of the merged manifest against the permission allow-list is a step of the build and
  not a task beside it: what is packaged is the manifest the check handed on, so no APK or
  bundle can be built or installed from a manifest that did not pass.
- Runtime and special permissions (`POST_NOTIFICATIONS` on Android 13 and later,
  `ACCESS_LOCAL_NETWORK` on Android 17 and later, `RECORD_AUDIO` for on-device voice input, and
  `SCHEDULE_EXACT_ALARM` on Android 12 and later for punctual countdown timer and recurring schedule wakeups) can be
  audited and removed in
  a dedicated remove-only **Permissions** sub-panel under **Settings -> Security**, which records
  encrypted last-used timestamps in `files/settings.enc` on the trusted clock and never offers a
  button to add a permission. In addition, `RECORD_AUDIO` is gated per conversation within an
  unlocked session (`"Use microphone in this chat?"`) and automatically registers
  `Context.revokeSelfPermissionOnKill` on Android 13 and later as soon as it is granted so every
  lock and process exit strips the OS grant automatically. Tapping "Remove" blocks the capability
  inside Prose Plow at once (silencing optional notifications while keeping `notificationsAsked`
  set so the app never re-prompts automatically, refusing LAN connections in `WikipediaHttpClient`
  and `WebFetchHttpClient`, stopping active voice capture and zeroing PCM buffers in
  `VoiceInputController`, or switching countdown timers and recurring schedules immediately to Android's inexact
  `setAndAllowWhileIdle` fallback via `exactAlarmsSuppressed` with an "Open Alarms & reminders"
  link to turn off the system setting as well) and, for runtime permissions on Android 13 and later,
  calls `Context.revokeSelfPermissionOnKill`
  so Android permanently strips the OS grant when the locked app ends its process (with a one-tap
  "Lock now to finish removing" shortcut, and an "Open system App info" fallback on Android 9 to
  12).
- The background maintenance job's service is not exported and can only be bound by the system's
  job scheduler (`BIND_JOB_SERVICE`). It does nothing but hand the run to the lock, has no
  receiver of its own, and shows no notification.
- The initialiser through which a library would ask Google Play Services for a downloadable
  emoji font is removed from the manifest, because that request would be made by another
  process on the app's behalf.
- Unlocked phone-to-phone **"Share app over USB"** (`usb/`, `core/usb/`) declares only the optional
  hardware feature `android.hardware.usb.host` (`android:required="false"`) and adds zero manifest
  permissions, requesting temporary per-cable USB access through `UsbManager.requestPermission` and
  the non-exported `UsbPermissionReceiver`. It generates a single-session 2,048-bit RSA ADB keypair
  strictly in RAM (never stored on disk, and wiped as soon as the transfer ends, cancels or locks so
  this phone retains no standing ADB access to the recipient phone), caps incoming peer ADB packet
  payloads at 1 MiB, isolates `usb/` from every encrypted store and chat package, streams only the
  public installed `base.apk` (`applicationInfo.sourceDir`) by default, and validates the 33-byte
  `"PPB"` v1 outer header before allowing an optional `.proseplow` encrypted backup file to be
  attached or copied to `/sdcard/Download/`.

## What this does not protect against

- **Anyone who knows the passphrase**, and, while fingerprint unlock is on and within the time
  you chose for it (up to three days, ended by a restart of the phone or at once by "Lock &
  require passphrase"), anyone whose fingerprint is enrolled on the phone.
- **The unlocked app.** Whoever holds the phone while the app is unlocked reads everything, and
  the app stays unlocked in the background for the time you chose. It locks on time only while
  Android keeps it running (see [The lock](#the-lock)): with the app's background use restricted,
  or the keep-alive refused or stopped by Android, the lock is made up for only when the frozen
  process can run again or the app is opened, and until then the key and the decrypted chats
  stay in the memory of the frozen process, for hours if the phone is left alone. The
  notification "Unlocked; it locks itself when its time is up." also tells anyone who sees the
  phone's notifications that the app is unlocked.
- **The minutes in which an answer is finished behind the lock, or an armed countdown wakeup timer
  or recurring schedule runs while locked.** With "Finish the answer after
  locking" on, the lock screen shows, but for up to ten minutes, and the forty seconds at most
  that closing the session then takes, the data key and the conversation are in memory as if
  the app were unlocked. Nothing on the screen or in the
  app's interface gives access to them without the passphrase or the fingerprint; an attacker
  who can read the memory of the process in that time (a compromised phone, see below) finds
  them. Turn the setting off, or use "Lock now", if that matters more than the answer. When an
  armed countdown wakeup timer or enabled recurring schedule fires while the app is locked, the
  master data key and other chats are *not* decrypted, and Markdown file tools and schedule tools
  stay off (with Wikipedia, Brave Search and Web fetch also off unless you explicitly enabled
  `"Allow while locked"` in each tool's settings), but for up to ten minutes
  while the model generates that job's reply, that single job's prompt (plus any recent turns
  staged under "Include recent chat context", omitted when "Standalone prompt only" is chosen), any
  staged locked-tool configuration (including a per-job `ByteArray` copy of your Brave Search API
  key when Brave Search is allowed while locked) and
  its streaming output are in the process's memory until the result is sealed into
  `files/pending-inbox/<id>.enc`, `engine.forget()` wipes native buffers, and `END-01` kills the
  process; live root or same-UID code execution while timers or enabled recurring schedules are
  armed could also use `proseplow.job.<jobId>` Keystore keys to decrypt `files/armed-jobs/<jobId>.enc`
  (before their one-shot deletion on firing for timers, or while a recurring schedule remains
  enabled).
- **The seconds a lock by itself spends saving the model's memory.** With "Keep the model's
  memory after locking" on, a lock by itself keeps the data key and the conversation in memory
  for up to ten seconds more while the save finishes, and does so only while the app's
  foreground service keeps the phone awake, so that the phone cannot fall asleep in the middle
  of it with the key in memory; if the service stops on the way, the save stops with it. "Lock now" does not, and the setting can be turned off.
- **A compromised phone.** Root access, malware with system privileges or an exploited system
  can read the app's memory while it is unlocked, record what is typed and capture the screen
  whatever the window says. The app relies on Android's separation of apps.
- **Guessing on the phone itself by someone with root access.** The count of wrong attempts is
  in a plain file and can be reset, and code that runs as the app can use the binding key. The
  600,000 iterations can then be computed elsewhere in advance, so that a guess costs one
  Keystore operation. In that situation the strength of the passphrase alone decides how long
  guessing takes.
  The time limit of fingerprint unlock is a check the app makes, not a property of the key: with
  root access it can be got around by editing `lock.json`, and the fingerprint then opens the
  app as it would without the limit.
- **A Keystore that gives up its keys.** If the phone's key store can be made to export the
  binding key, the passphrase key is only as strong as PBKDF2 with 600,000 iterations and your
  passphrase.
- **Traces in memory after a lock**, as described above, for as long as the process lives: the
  app ends it only once it is out of sight and has nothing to finish, and cannot end it while
  a write to failing storage does not return. And whatever the system moved to compressed
  swap.
- **What the notifications tell.** Anyone who sees the phone's notifications learns that the
  app is writing an answer, or has finished one, or is unlocked and waiting to lock itself, or
  is locking (and so, with "Keep the model's memory after locking" on, that it holds a
  conversation it is saving), and when. They never learn anything else.
- **The keyboard, the clipboard and accessibility services.** A keyboard sees everything typed
  into it. Text you copy leaves the app and can be read by the keyboard and by the app it is
  pasted into. An accessibility service that you have enabled can read what is on the screen,
  chats included.
- **Capture you allowed, and capture or earshot from outside.** During a screenshot allowance the
  screen of the unlocked app can be captured by anything that can capture a screen. A camera pointed
  at the phone is never prevented. When you tap "Read message aloud" on an assistant reply, the
  synthesised speech plays through the phone's active media audio route (its speaker, or connected
  wired or Bluetooth headphones): anyone within earshot of the speaker can hear it, and a connected
  Bluetooth audio device receives the decoded audio stream (disconnecting headphones or Bluetooth
  mutes and wipes playback immediately via `ACTION_AUDIO_BECOMING_NOISY`).
- **An older copy of a file put back.** The encryption proves what a file is (this chat, the
  settings), not that it is the newest version of it. Someone who can write the app's private
  storage, without knowing any key, can replace a chat or the settings with an older copy of
  the same file, and can put back a chat that was deleted; the app accepts both without
  notice. An older `lock.json` is accepted in the same way unless the passphrase was changed
  after it was written. An older saved memory of the model put back is used only as the memory
  of the very messages it was made from, so it changes no answer, and it is still deleted with
  its chat or its oldest message. On a phone that is not rooted only the app itself can write there
  (and, for a debug build, a computer that is authorised for USB debugging).
- **Another app that imitates this one.** The app cannot show you that the screen in front is
  its own. On Android 9 and 10 an installed app can make one of its screens appear when this
  app is opened ("task hijacking") and ask for the passphrase there. The empty task affinity
  takes away the documented way of doing that, which is to join the app's task by its name; it
  is a mitigation and not a complete defence on those versions, and a phone on Android 9
  without the security patches of May 2020 has a second flaw of this kind that no setting of
  an app touches. Android 11 and later prevent task hijacking themselves. On every version, an
  app that you allowed to draw over other apps can show a look-alike screen, or cover
  everything except one button and so change what you believe you are pressing; discarding
  covered taps does not help against what is drawn around a button.
- **What the files reveal without being decrypted**, to someone who can read the app's private
  storage: that the app is installed and which models it carries, how many unpinned chats
  (`files/sessions/`) and how many pinned chats (`files/pinned-sessions/`) there are, their
  encrypted sizes and the dates of their first messages (or when a draft-only chat was last
  written; never any chat title), how
  many shared Markdown files exist in
  `files/notes/`, their encrypted sizes and when they were written (never their virtual `.md` paths
  or folder names), whether `files/trusted-certs.enc`, `files/brave-key.enc`, `files/timers.enc`,
  `files/schedules.enc` or `files/inbox-priv.enc` exists on disk,
  their encrypted sizes and when they were last written (never the pinned hostnames, certificates,
  timer or schedule prompts or Brave API key), how many armed countdown timers and enabled recurring
  schedules exist, their scheduled fire times and (for recurring schedules) their recurrence cadence
  in `files/armed-jobs/schedule.json`, `files/armed-jobs/<jobId>.enc` and Android's
  `AlarmManager` (never their prompts, labels, target chats or models), how many unread locked
  wakeup results wait in `files/pending-inbox/<id>.enc` and when they were written (padded to 16 KiB
  multiples so exact reply lengths are hidden), whether the model's memory of a conversation is
  kept, for which chat, its size (and so roughly how long that conversation is), the date of
  its oldest message and, by when the file last changed, roughly when the app last left the
  screen or locked, and the content of `lock.json` (the X.509/SPKI `inboxPublicKey`, whether
  fingerprint
  unlock is on and for how long, whether an answer is finished after locking, how many wrong
  attempts were made and when, how long chats and pinned chats are kept, whether the model's memory
  is kept
  after locking, whether background maintenance is on, the latest trusted time, when, on
  the clock since the phone's start, the app last locked or was unlocked, and which version of
  the terms was agreed to and the date and time it was). Pinned chats also stay on disk past the
  regular "Delete chats after" window, up to the "Keep pinned chats" setting ("Until unpinned" by
  default, or "90 days").
- **A debug build.** A debug build is debuggable: a computer that is authorised for USB
  debugging can read its private files with `run-as` and attach a debugger to it. It runs
  the same models as a release build, from its own APK and from nowhere else. Use a release
  build for chats that matter.
- **Loss, and offline guessing against an exported `.proseplow` backup file.** Without a
  `.proseplow` backup you exported yourself, a forgotten passphrase, an uninstalled app or a lost
  phone loses the chats. "Reset app data" needs no passphrase, so anyone who holds the phone can
  delete everything, though not read it. Conversely, if you export a `.proseplow` backup file and an
  attacker obtains a copy of that file, it is not bound to any phone's hardware Keystore: with the
  default 10-word export key enabled, opening it requires both your passphrase and all 128 bits of
  the 10-word key, whereas if you switch the 10-word export key off, resistance to offline guessing
  depends on the entropy of your passphrase stretched by 256 MiB, 3-pass Argon2id.
- **What the expiry of messages does not do.** Deleting is not forensic erasure: the flash
  storage may keep the encrypted bytes (see below), and text that was decrypted stays in the
  app's memory until its process ends. Nothing expires while the app does not run: deletion
  happens when it starts (by itself through the background maintenance job, or when you open
  it), when it is unlocked, and while it is open. Android decides when the job runs: 15 minutes
  is Android's shortest periodic job interval, and Android may put runs off, or stop them, for
  an app you have not used for a while; force-stopping the app cancels the job until the app is
  next opened; and nothing runs after a restart of the phone until it has been unlocked once,
  because the app's files cannot be read before that. With the switch off, expired chats are
  only deleted when you open the app. A date set forward on the phone makes chats expire early,
  and the trusted time then stays ahead until the real date catches up. A kept copy of a chat
  that could not be read completely keeps the date of the file it was made from (its first
  message, or a later date only if the file was written by an earlier version and never
  re-stamped before being copied) and goes once that date is past the limit. The list of chats
  cannot be changed without the key, so it keeps the titles of the chats deleted while the app
  was locked, encrypted, until the next unlock. The dates of the chat files show anyone who can
  read the private storage when each chat began (or when a draft-only chat was last written).
- **Old ciphertext on the flash storage.** Deleting a chat deletes its file; the phone's storage
  may keep the encrypted bytes until it reuses the space. They stay as unreadable as they were,
  and after a reset the keys that could open them are gone. Keeping the model's memory makes far
  more of them: every save writes the whole memory again, up to about 1.5 GB, and the one it
  replaces is only deleted. Turning the setting off stops that.
- **An old data key.** Changing the passphrase wraps the same data key again; it does not
  encrypt the chats anew. Only a reset or restoring a `.proseplow` backup replaces the data key.
- **What another app does with a link, and Wikipedia, Brave Search or Web fetch lookups when
  switched on.** A
  link you choose to open is handed to another app, which uses the network: a link in an answer,
  after you have seen its address in full and confirmed it; and a model's card on Hugging Face,
  whose address is the app's own, fixed in the build and shown on the row that opens it, which
  therefore opens at a tap. In both cases the app only passes the address to Android and has no
  in-app browser. When you turn on the Wikipedia tool for a model (off by default), searches and
  article titles that model looks up are sent to the configured MediaWiki endpoint
  (`https://en.wikipedia.org` by default, or the `http://` / `https://` endpoint you set in
  Settings -> Tools -> Wikipedia); network observers see connections to that endpoint (and in
  cleartext if you chose an `http://` endpoint), and that server receives the lookup query or
  article title. When you turn on Brave Search for a model (off by default) and approve an outgoing
  search query ("Allow once", "Allow all this session", or persistent "Always allow", or tap "Test
  API key" in Settings -> Tools
  -> Brave Search), that single-line query (`<= 120` characters) is sent over HTTPS to
  `api.search.brave.com` together with your `X-Subscription-Token` header: network observers see
  TLS connections to `api.search.brave.com`, and Brave receives the approved search query associated
  with your subscription token and handles it under Brave's own server-side policies (and turning on
  "Always allow" waives per-query confirmation so untrusted content could steer a model into sending
  `<= 120`-character single-line search queries without asking). Brave Search history in
  `Settings -> Tools -> Brave Search -> Search history` is derived directly from your current chats
  and never stored separately, so deleting or expiring a chat removes its search entries at the same
  time. When you turn
  on Web fetch for a model (off by default), every web server the model fetches sees your phone's IP
  address and the full requested URL (and network observers see the target host, or the full URL if
  fetched over cleartext `http://`). By default, private and local network SSRF addresses are
  blocked on every hop, and silent indirect prompt-injection URL exfiltration is blocked by
  requiring both a matching entry in **Allowed domains** and exact URL provenance from your own
  messages, verified Brave Search hits or earlier `[Anchor][N]` page links (pausing with the full
  URL for confirmation whenever the domain is unlisted or the model wrote or modified the URL
  itself); turning on **"Allow all domains"** in `Settings -> Tools -> Web fetch -> Allowed domains`
  waives both the domain allow-list and the URL-provenance confirmation guard, allowing untrusted
  content to steer a model into requesting arbitrary public URLs without asking.
- **The sources of the build.** The llama.cpp commit, the Gradle distribution and the model
  files are pinned by hash. Maven and Python packages are pinned by version only, and the
  Android SDK packages by name.

The code has been reviewed for security once, within the project; what that review found is
fixed, or is listed above as something the app does not protect against. No outside party has
audited it.
