# Security policy

## Reporting a vulnerability

Please report a vulnerability privately, through GitHub's private vulnerability reporting on this
repository: the "Report a vulnerability" button under the repository's Security tab. Do not open
a public issue for it.

Say what is affected, how to reproduce it, and which commit you looked at. A reply is given on a
best-effort basis; there is no fixed response time and no bug bounty.

## Supported versions

Only `main` is supported. There are no binary releases: everyone builds the app from source, so
a fix reaches users when they build a commit that contains it.

## Scope

In scope:

- The lock, memory hygiene and the handling of keys. This covers the passphrase, fingerprint unlock,
  on-device PBKDF2-HMAC-SHA256 + Keystore HMAC key derivation, and portable backup Argon2id v1.3 +
  optional 128-bit 10-word `ExportKey` + HKDF-SHA256 key derivation (including mandatory
  current-passphrase proof before export or in-settings restore, atomic staging, and full `DataKey`,
  Keystore binding-key, per-job key and NIST P-256 drop-box keypair rotation on restore). It also
  covers the Android Keystore keys — including scoped non-user-authenticated per-job
  `proseplow.job.<jobId>` keys (deleted immediately on firing or cancellation for one-shot countdown
  wakeup timers, and retained across firings only while a recurring schedule remains enabled before
  being deleted immediately when disabled, deleted or reset) — and the NIST P-256 (`secp256r1`)
  asymmetric drop-box keypair (`files/inbox-priv.enc` sealed under the data key with temporary
  PKCS#8 and ECDH/HKDF byte buffers zeroed immediately after unlock ingestion, and `inboxPublicKey`
  in `lock.json`). Finally, it covers when key material is kept in memory or erased: bounded memory
  erasure and immediate `END-01` process termination after locked countdown or recurring scheduled
  wakeup runs (up to 10 minutes wall-clock with `.md` vault and schedule tools disabled while
  locked, and Wikipedia, Brave Search and Web fetch disabled while locked unless explicitly enabled
  via `"Allow while locked"` in each tool's settings); per-request `ByteArray`/`CharArray`
  decryption and immediate zeroing of the
  Brave Search API key (`files/brave-key.enc`, plus `ArmedJobBundle.wipeSecrets()` zeroing of any
  per-job staged key copy and immediate live re-staging purge on disk when `"Allow while locked"` is
  turned off or the key is cleared while unlocked); zeroing of temporary `ByteArray`/`CharArray`
  working
  buffers used during full-text chat search; and in-memory-only capture, synthesis and immediate
  zeroing of 16 kHz microphone PCM chunks, 24 kHz TTS playback PCM chunks and native Silero VAD /
  Whisper / Kokoro-82M scratch buffers (`VoiceInputController`, `VoiceOutputController`,
  `pp_speech_wipe`) during on-device English voice input and text-to-voice readout.
- The encrypted stores and their formats: the chats (`files/sessions/`) and pinned chats
  (`files/pinned-sessions/`), drafts, shared Markdown files, settings (including encrypted Web
  fetch allowed domains, audited permission last-used timestamps, exact-alarm in-app suppression and
  Android 9–12 notification and
  microphone suppression), pinned trusted TLS certificates, the sealed Brave Search API token
  (`files/brave-key.enc`), the encrypted countdown timers store (`files/timers.enc`), the encrypted
  recurring prompt schedules store (`files/schedules.enc`), the per-job
  Keystore-sealed staged wakeup bundles (`files/armed-jobs/<jobId>.enc`), the 16 KiB-padded NIST
  P-256 ECDH + HKDF-SHA256 + AES-256-GCM locked drop-box envelopes (`files/pending-inbox/<id>.enc`),
  the portable `.proseplow` (`"PPB"` v1) encrypted single-file backup bundle format and its bounded
  untrusted restore parser (`BackupHeader`, `BackupBundle`),
  and the saved model memory as they are written to the phone.
- Manifest permissions and runtime revocation: the permissions in the merged manifest (`INTERNET`,
  Android 17's `ACCESS_LOCAL_NETWORK`, `SCHEDULE_EXACT_ALARM` for countdown timers and recurring
  schedules with graceful `setAndAllowWhileIdle` fallback when exact alarms are unavailable or
  blocked, and `RECORD_AUDIO` confined to `VoiceInputController`, with on-device `AudioTrack` TTS
  playback confined to `VoiceOutputController` without `MediaSession` or extra permissions); runtime
  permission self-revocation (`Context.revokeSelfPermissionOnKill` on Android 13+, registered
  automatically whenever `RECORD_AUDIO` is granted and on demand in Permissions so OS grants are
  stripped when the locked app ends its process); the per-conversation in-session microphone gate;
  and the remove-only Permissions sub-panel under Security settings (preventing standing grants for
  `POST_NOTIFICATIONS`, `ACCESS_LOCAL_NETWORK`, `RECORD_AUDIO` and `SCHEDULE_EXACT_ALARM` via
  immediate in-session blocking and encrypted last-used audit timestamps, with zero controls to add
  permissions).
- Confinement of network access to the three dedicated tool clients: `WikipediaHttpClient` (solely
  contacting the configured MediaWiki endpoint when a model's Wikipedia tool is switched on, or
  reading a server certificate when requested in Trusted certificates), `BraveSearchHttpClient`
  (solely contacting `https://api.search.brave.com/res/v1/web/search` over system-CA TLS when Brave
  Search is enabled for a model and the user approves the outgoing search query via `Allow once` /
  `Allow all this session` / `Always allow`, allows locked wakeup searches via `Allow while locked`,
  or taps `Test API key` in Settings), and `WebFetchHttpClient` (invoked
  only when Web fetch is enabled for a model, enforcing the encrypted `Allowed domains` allow-list
  and full-URL confirmation dialog `Allow once` / `Always allow <domain>` / `Deny` while `Allow all
  domains` is off — failing closed to `Deny` behind the lock even when `Allow while locked` is on —
  enforcing URL provenance against indirect prompt-injection exfiltration whenever
  a model constructs or modifies a URL rather than following an exact user-message, Brave Search or
  `[Anchor][N]` page URL, blocking SSRF private, loopback and link-local IPv4/IPv6 addresses by
  default across every manual redirect hop, refusing `https -> http` downgrade redirects, and
  bounding untrusted HTML parsing and responses to 1 MiB).
- Unlocked USB Host ADB APK sharing and external data boundaries: the unlocked-only USB Host ADB
  APK-sharing transport (`usb/UsbAdbTransport.kt`, non-exported `usb/UsbPermissionReceiver.kt`, and
  pure-Kotlin `core/usb/` over `UsbManager` bulk endpoints with zero extra manifest permissions) —
  generating a single-session ephemeral RSA-2048 ADB authentication keypair strictly in RAM and
  wiping it on completion, cancellation or lock, streaming only the public installed `base.apk` by
  default without access to encrypted stores, enforcing the 33-byte `"PPB"` v1 outer header before
  pushing an optional user-selected `.proseplow` backup bundle to `/sdcard/Download/`, and capping
  untrusted peer ADB payloads at 1 MiB — together with anything else that lets another app or
  external device reach the app's data.
- The native code that implements PBKDF2-HMAC-SHA256 and Argon2id / BLAKE2b (`native/lib/`,
  including memory wiping of working blocks) and that reads language-model and speech-model (VAD,
  STT and TTS GGUF) files and saved state files.

Out of scope: what [`docs/security.md`](docs/security.md) lists under
[What this does not protect against](docs/security.md#what-this-does-not-protect-against), such as
someone who knows the passphrase, whoever holds the phone while the app is unlocked, or a
compromised phone.

## What has been reviewed

The code has had only the project's own review. There has been no independent audit.
