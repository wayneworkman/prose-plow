# Prose Plow

Created by [Wayne Workman](https://github.com/wayneworkman)

[![Blog](https://img.shields.io/badge/Blog-wayne.theworkmans.us-blue)](https://wayne.theworkmans.us/)
[![GitHub](https://img.shields.io/badge/GitHub-wayneworkman-181717?logo=github)](https://github.com/wayneworkman)
[![LinkedIn](https://img.shields.io/badge/LinkedIn-Wayne_Workman-0077B5?logo=linkedin)](https://www.linkedin.com/in/wayne-workman-a8b37b353/)
[![SpinnyLights](https://img.shields.io/badge/SpinnyLights-wayneworkman-764ba2)](https://spinnylights.com/wayneworkman)

Prose Plow is an Android app that runs small language models entirely on the phone. The models
are packaged inside the APK and run on the phone's processor through
[llama.cpp](https://github.com/ggml-org/llama.cpp), which this project builds from source with
five small patches. Nothing is downloaded while the app runs; chats and shared Markdown files are
stored encrypted behind a lock that cannot be switched off (a passphrase, or a fingerprint that
the passphrase has set up, and never a PIN), and nothing leaves the phone unless you turn on the
Wikipedia tool for a model (sending only its lookups to the configured MediaWiki endpoint,
`https://en.wikipedia.org` by default), the Brave Search tool for a model (sending single-line
search queries of at most 120 characters to `https://api.search.brave.com` after you approve them or
when "Always allow" is turned on), or the Web fetch tool for a model (fetching web pages only from
allowed domains for exact
trusted links or after you approve the full URL).

<p align="center">
  <img src="docs/prose-plow-demo.gif" width="300"
       alt="The app on a phone in airplane mode: Qwen3.5 0.8B answers why the sky is blue, then Shard-2 continues a sentence in a new chat">
</p>

<p align="center"><sub>Recorded on the test phone in airplane mode. Qwen3.5 0.8B answers a question, then
Shard-2 continues a text in a new chat. The typing is sped up; the answers play at the speed the
phone wrote them.</sub></p>

There are no binary releases and no official signing key. You build the app yourself from this
repository and sign it with a key of your own, and [`docs/building.md`](docs/building.md) says
how: from a bare Ubuntu 24.04 machine to an APK on a phone, with every tool, the version of it
that worked, and every command. Gradle does all of it, model conversion and signing included, in
one command. The instructions for Windows and macOS are untested best effort until someone
offers corrections by pull request.

| | |
| --- | --- |
| Version | 0.4.1 |
| Runs on | Android 9 (API 28) or later, 64-bit ARM (`arm64-v8a`) only |
| Tested on | One phone: a Samsung Galaxy XCover7 Pro with Android 17 |
| Built on | Ubuntu 24.04 LTS, x86_64, with command-line tools only (no part of Android Studio) |
| Licence | The WCPULT License, Version 1.0; see [`LICENSE`](LICENSE) and [Licence and third-party notices](docs/development.md#licence-and-third-party-notices) |

## What the app does

Everything in this list is in the code today; [`FEATURES.md`](FEATURES.md) specifies every screen
and string item by item.

- **Terms before first use.** Before first set-up, after every reset of app data, and whenever a
  new build changes them, the app shows ten statements one at a time with "I agree" and "I do not
  agree" placed at random, then asks for the words "I agree" to be typed ("I do not agree" closes
  the app). Among them, the user confirms being 18 or older and not being in any of 16 US states
  ([`FEATURES.md`, section 29](FEATURES.md#29-the-terms-terms)), agrees that Missouri law governs
  the terms, and accepts that the app is provided as is, with no warranty. The accepted version
  and timestamp are recorded in `lock.json` and shown under Information and About; the app adds
  no location permission, date of birth or content filter.
- **Chats, on-device voice input & readout, and per-model settings.** Multiple chats live in a
  slide-over drawer (named after the
  first message, saved with drafts, searchable across titles, messages and drafts in memory without
  writing an index to disk, pinnable to the top of the drawer where they bypass regular expiry, and
  permanently deletable), with the model switchable in the
  middle of a chat (one model in memory at a time, every reply labelled with the model that wrote
  it). A tap-to-start / tap-to-stop microphone button next to the message box runs on-device
  English voice input completely offline over `ggml` (`Whisper base.en` + `Silero VAD`), streaming
  completed spoken sentences live into the draft (or edited message) with automatic inter-segment
  spacing while keeping 16 kHz PCM strictly in RAM, wiping every audio chunk immediately after
  transcription, gating microphone use per conversation, and never auto-sending. Finished assistant
  replies offer a tap-to-read / tap-to-stop speaker action ("Read message aloud" / "Stop reading")
  that cleans Markdown and tool markup (`ProseSpeechCleaner`), synthesises 24 kHz English speech
  sentence by sentence completely offline over `ggml` (`Kokoro-82M`), plays strictly in memory via
  `AudioTrack` without `MediaSession` or extra permissions, mutes and wipes PCM buffers immediately
  if headphones or Bluetooth disconnect (`ACTION_AUDIO_BECOMING_NOISY`) or if the user leaves the
  screen, turns the screen off or locks the app, and never auto-plays. Replies can be
  stopped, asked for again, or continued; earlier user messages can be edited;
  failed requests can be retried. Each model has its own settings page for temperature (`0` to
  `2`), longest reply (`16` tokens up to half of the model's context limit and never above
  `4,096`), context size, system prompt (Qwen3.5 and Boris-2; Peacebell and Shard-2 have none),
  restoring defaults, and opening its Hugging Face model card in the phone's browser (the app has
  no in-app browser). [`Shard-2`](docs/models.md#shard-2-a-model-that-continues-text) continues
  text directly without chat roles and has a deletion token that retracts words as it writes.
- **Markdown answers and transcripts.** Replies render as selectable Markdown with copy buttons on
  every message and code block, plus "Copy conversation" in the chat menu to copy a plain-text
  transcript (`user:`, compact `tool:` steps, and `assistant:` with verified Wikipedia, Brave Search
  and Web fetch `Sources:`). Images are never loaded (their alternative text is shown), and links
  are shown in full and handed to another app only after confirmation.
- **Optional tools (off by default, supported by Qwen3.5 0.8B):**
  - **Markdown files:** lets the model list, grep, read, create, edit and delete `.md` files in a
    shared encrypted folder (`files/notes/`), alongside an in-app folder explorer, plain-text
    editor, and `.md`/`.tar` (`.tar.gz`) import and `.tar` export; neither file contents nor `.md`
    paths appear in the clear on disk.
  - **Wikipedia:** lets the model search Wikipedia, grep articles, read outlines or sections
    converted to clean Markdown on the phone, and — when Markdown files is also on — save a full
    rendered article straight to the encrypted `.md` workspace (`save_article_to_local_storage`).
    A dedicated **Wikipedia** panel under **Settings -> Tools** configures the global MediaWiki
    endpoint (`https://en.wikipedia.org` by default, or self-hosted `http://`/`https://` verified
    by an automatic two-step live search and article check), offers per-model enable switches
    alongside each model's own page, an off-by-default **"Allow while locked"** toggle for armed
    timers and recurring schedules, encrypted `host:port`-pinned self-signed TLS leaf
    certificates (**Trusted certificates**), and an optional encrypted contact-email history for
    `en.wikipedia.org`'s `User-Agent`, and attaches collapsed app-verified `Sources` links to
    replies.
  - **Calculator:** lets the model evaluate deterministic Python-style arithmetic, powers (`**`,
    `^`), floor division (`//`), modulo (`%`), constants (`pi`, `e`), math functions (`sqrt`,
    `abs`, `round`, `floor`, `ceil`, `min`, `max`, `sin`, `cos`, `tan`, `ln`, `log10`) and
    multi-line variable scripts in pure Kotlin with 34-digit `BigDecimal` (`DECIMAL128`) precision
    and strict crash-safe resource bounds, completely offline.
  - **Brave Search:** lets the model run concise web searches (`<= 120` characters, single-line)
    through the Brave Search API (`https://api.search.brave.com/res/v1/web/search`), configured in a
    dedicated **Brave Search** panel under **Settings -> Tools** (masked API key field stored in its
    own zeroable encrypted file `files/brave-key.enc` with a live "Test API key" check, default
    result count, SafeSearch, freshness, off-by-default **"Always allow"** and **"Allow while
    locked"** toggles, a **"Search
    history"** sub-panel derived directly from current chats with dates, times and models used so
    nothing is stored separately and entries follow chat deletions and expiry automatically, and
    per-model switches). By default every model-initiated query pauses for an explicit confirmation
    dialog showing the exact outgoing search string (**Always allow**, **Allow all this session**
    held in RAM only until lock, **Allow once**, or **Deny**), frames snippets as
    untrusted external content, and attaches verified search result URLs to `Sources`.
  - **Web fetch:** lets the model fetch general web pages (`web_fetch`), convert raw HTML
    conservatively into readable text/Markdown without dropping content on non-standard layouts (or
    read `text/plain`, `text/markdown`, `application/json`, `text/csv` and XML directly, and detect
    JS-only SPA shells), paginate pages above 7,000 characters into ~6,000-character session-cached
    chunks with a heading outline (`web_read`, `web_grep`), and follow in-page `[Anchor][N]` links
    by number (`web_fetch(link=N)`). Configured in **Settings -> Tools -> Web fetch** (15 s connect,
    30 s read, 1 MiB cap, zero cookies or JavaScript, private/LAN SSRF IPv4/IPv6 blocking on by
    default across redirects, an off-by-default **"Allow while locked"** toggle, and an encrypted
    **Allowed domains** sub-panel with `"Allow all
    domains"` off by default): unlisted domains and any URL constructed or modified by the model
    pause for a full-URL confirmation dialog (**Allow once**, **Always allow `<domain>`**, or
    **Deny**) to defend against indirect prompt-injection URL exfiltration, and verified page URLs
    attach to `Sources`.
  - **Timers & Schedules:** lets the model measure monotonic elapsed time across tool steps and
    turns with a named stopwatch (`stopwatch_start`, `stopwatch_read`, `stopwatch_stop`), set, list
    or cancel countdown wakeup timers (`timer_set`, `timer_list`, `timer_cancel`, confined strictly
    to `"own"` or `"new"` conversation context, bounded to `30 s..30 d`, at most 32 active timers,
    and capped at 3 consecutive unattended background wakeups without a human message), and — under
    a separate **Recurring schedules** switch — create, list or delete recurring background prompt
    schedules during a human turn (`schedule_create`, `schedule_list`, `schedule_delete`, supporting
    `daily`, `weekly`, `every_n_hours` and 5-field `cron` cadences with a 15-minute minimum interval
    floor and DST-safe `ZonedDateTime` calculation, confined strictly to `"own"` or `"new"` context
    and refused inside unattended background wakeups, up to 32 active schedules). Both are managed
    in the two-tab **Schedules & Timers** drawer panel (**Timers** and **Schedules** tabs,
    `SCHEDULE_EXACT_ALARM` with graceful inexact `setAndAllowWhileIdle` fallback, and re-arming
    across device restarts and clock/time-zone changes). While locked, master `DataKey` stays
    unreachable: each armed timer or enabled recurring schedule wraps only its wakeup payload (and
    optional recent context turns refreshed on lock, or standalone prompt only) under a scoped
    per-job Android Keystore key (deleted immediately on firing for one-shot timers, or retained
    across firings while a recurring schedule stays enabled and destroyed immediately when paused,
    deleted or reset), queues FIFO behind any active generation under a 10-minute cap with `.md`
    vault and schedule tools off (and Wikipedia, Brave Search and Web fetch off unless **"Allow
    while locked"** is explicitly turned on in each tool's settings), seals its output into a
    16 KiB-padded NIST P-256 ECDH + HKDF-SHA256 + AES-256-GCM drop-box (`files/pending-inbox/`),
    posts the fixed `"Your answer is ready."`
    notification, wipes native buffers, and ends the process (`END-01`) until next unlock ingests
    the reply.
- **Growing context and background completion.** Context starts at 4,096 tokens (2,048 for
  Boris-2) and grows only as a conversation needs it, bounded by training length, live available
  device memory, and an automatic ~2-minute re-read curve (or a user-chosen fixed size); past the
  limit, oldest messages are left out of the prompt while staying in the chat (see
  [`docs/models.md`](docs/models.md#the-context-grows-with-the-conversation)). A foreground
  service with fixed-sentence notifications ("Writing an answer…", "Your answer is ready." — never
  chat or model text; on the tested phone, background prompt reading was about a quarter slower
  while writing speed was unchanged) finishes an answer out of sight and keeps the lock timer on
  time.
- **Mandatory lock, encryption and privacy.** Chats, drafts, shared Markdown files, settings,
  pinned certificates, any saved Brave Search API key and saved model memory are written only
  encrypted (AES-256-GCM) behind a
  mandatory passphrase of at least 10 characters (never only digits, never a PIN or device
  credential, and no recovery — forgotten passphrases require "Reset app data" after typing
  `delete`). Optional Class 3 fingerprint unlock expires after a chosen window (15 min, 1 h
  default, 8 h, 24 h, 2 d or 3 d; never after a reboot, and revocable at once with "Lock &
  require passphrase"). The app locks at start and after a chosen
  background timeout (immediately, 1 min default, 5 min or 15 min), can optionally finish one
  active answer behind the lock (up to 10 minutes; "Lock now" stops and erases the key at once)
  and save the model's conversation memory encrypted across locks on Android 12+ (up to ~1.5 GB,
  mirrored in `lock.json`), expires whole chats after a chosen lifetime from their first message
  on a monotonic trusted clock (1 h, 12 h, 24 h, 3 d, 7 d default, 30 d or 90 d, or never — with
  pinned chats exempt until unpinned by default or capped at 90 days) with
  optional background maintenance, scans encrypted chat bodies during search in zeroed byte/char
  buffers without allocating heap `String`s for non-matching chats, and ends its own process once
  locked and out of sight. Windows block screenshots and recordings by default (`FLAG_SECURE`, with an
  unpersisted 10-minute allowance in Settings on Android 13+ ended by screen-off, reset or process
  end, never on passphrase screens or the app-switcher preview), request an incognito keyboard
  without autofill, mark copied text sensitive, discard obscured overlay taps, and exclude all data
  from automatic OS cloud and device-to-device backup. For device migration and offline
  distribution, the app offers user-initiated portable `.proseplow` single-file encrypted backup
  export and restore via the system document picker (protected with 256 MiB 3-pass Argon2id, an
  optional default-on 128-bit 10-word export key, HKDF-SHA256 and 4 MiB AES-256-GCM sealed-stream
  chunks, rotating the data key and hardware keys atomically on restore from either first-time
  set-up or Security settings) alongside unlocked phone-to-phone **"Share app over USB"**
  installation over a USB-C cable via native `UsbManager` ADB host streaming of the installed
  `base.apk` (using an ephemeral single-session in-memory RSA-2048 key wiped on completion or lock,
  `"App only (no personal data)"` by default, optional `"PPB"`-header-validated `.proseplow` backup
  copying to `Downloads`, and zero extra manifest permissions). Builds enforce a 12-permission
  merged-manifest allow-list — 3 from biometric and support libraries plus 9 requested by the app,
  including `SCHEDULE_EXACT_ALARM` for punctual countdown timer and recurring schedule wakeups with
  inexact fallback, `RECORD_AUDIO` confined to in-memory voice input in `VoiceInputController` with
  automatic `revokeSelfPermissionOnKill` on Android 13+, and `INTERNET` and Android 17 LAN
  `ACCESS_LOCAL_NETWORK` confined to `WikipediaHttpClient`, `BraveSearchHttpClient` at
  `https://api.search.brave.com` and `WebFetchHttpClient` (gated on Allowed domains, URL provenance
  and SSRF blocking) under a system-CA-only `network_security_config.xml` supplemented on Wikipedia
  and Web fetch HTTPS connections alone by `host:port`-pinned leaf certificates. A remove-only
  **Permissions** sub-panel under **Settings -> Security** records encrypted last-used timestamps
  and revokes or blocks granted permissions immediately in the active session and at the OS level on
  lock (`revokeSelfPermissionOnKill` on Android 13+). Full details and limits are in
  [`docs/security.md`](docs/security.md).

## The models

Models are converted to GGUF and packaged at build time, never downloaded by the app. Four language
models (`purpose: bundled`, totalling 1,786,423,072 bytes / 1.79 GB) and three on-device speech
models (`purpose: bundled-speech`, totalling 314,445,760 bytes / 314.4 MB; 2,100,868,832 bytes /
2.10 GB in all) are bundled by default (`peacebell-v1-148m` is an unbundled validation entry in
[`models/manifest.json`](models/manifest.json)), with every upstream revision, input file and
converted output pinned by SHA-256:

| Model (`id`) | Source on Hugging Face | Licence | Precision & size in APK | Role |
| --- | --- | --- | --- | --- |
| **Qwen3.5 0.8B** (`qwen3.5-0.8b`) | `Qwen/Qwen3.5-0.8B` | Apache-2.0 | `Q8_0` (text only, no MTP), 811,841,632 bytes | General multilingual assistant with optional tools; default for new chats |
| **Peacebell v1 291M** (`peacebell-v1-291m`) | `wayneworkman2012/peacebell-v1-291M` | Apache-2.0 (name Peacebell used with owner's permission) | `F16`, 583,680,096 bytes | Answers Second World War questions from memory; not a general assistant |
| **Boris-2-Instruct** (`boris-2-instruct`) | `opencerebral/Boris-2-Instruct` | Apache-2.0 | `F16`, 291,853,184 bytes | Very small chat model: fluent, often wrong on facts |
| **Shard-2** (`shard-2`) | `CompactAI/Shard2` | MIT ([model-card declaration](docs/models.md#shard-2s-licence)) | `F16`, 99,048,160 bytes | Text continuation with a word-retracting deletion token; not a chat model |
| **Whisper base.en** (`whisper-base.en`) | `openai/whisper-base.en` | MIT | `F16`, 145,998,368 bytes | On-device English speech-to-text for chat voice input (`native/speech/`) |
| **Silero VAD** (`silero-vad`) | `onnx-community/silero-vad` | MIT | `F16`, 755,648 bytes | On-device 16 kHz voice activity detection for live sentence chunking (`native/speech/`) |
| **Kokoro-82M** (`kokoro-82m`) | `hexgrad/Kokoro-82M` (+ `datasets/hexgrad/misaki`) | Apache-2.0 | `F16`, 167,691,744 bytes | On-device 24 kHz English text-to-speech readout for assistant replies (`native/speech/`) |

Sampling defaults, context growth and reading-time curves, Shard-2 continuation and licence
details, `Q8_0`/`F16` precision bounds, and speed and memory measurements on the test phone are in
[`docs/models.md`](docs/models.md).

## Documentation

| Document | What it covers |
| --- | --- |
| [`docs/building.md`](docs/building.md) | Reproducible Ubuntu 24.04 build instructions with exact tool versions and commands, JDK/SDK/Python setup, checkpoint downloads, debug and signed release APKs, APK verification, `adb` phone setup, and untested Windows and macOS guides |
| [`docs/models.md`](docs/models.md) | Model comparison and sampling defaults, growing-context budget and reading-time curves, Shard-2 continuation and licence, `Q8_0`/`F16` precision bounds, and on-phone speed and memory measurements |
| [`docs/tool-calling.md`](docs/tool-calling.md) | End-to-end tool-calling specification: ChatML tokeniser contract, `# Tools` system preamble, `<tool_call>` XML and JSON fallback parsing, `<tool_response>` sanitisation and multi-round loop, verified `<sources>` citations, and training custom tiny tool-calling models |
| [`docs/security.md`](docs/security.md) | Stored files and `PPE`/`PPS` formats, key hierarchy, lock and foreground-service lifecycle, message expiry, reset, memory residue, screen/clipboard/overlay protections, and [what this does not protect against](docs/security.md#what-this-does-not-protect-against) |
| [`docs/development.md`](docs/development.md) | JVM, native host (`ctest`), on-device and smoke test suites, adding or removing a model, project layout, contributing rules, and third-party notices maintenance |
| [`FEATURES.md`](FEATURES.md) | Behavioural specification of the app, item by item, quoting every user-visible string |
| [`SECURITY.md`](SECURITY.md) | How to report a vulnerability privately, and what is in scope |
| [`models/README.md`](models/README.md) | Model manifest schema, deterministic GGUF conversion (`models/convert_models.py`), and per-model notes |
| [`native/README.md`](native/README.md) | Patched `llama.cpp` build, ported architectures (`peacebell`, `boris2`, `shard2`), generation session, host and phone tests, and [`native/patches/README.md`](native/patches/README.md) for moving the `llama.cpp` pin |
| [`fastlane/README.md`](fastlane/README.md) | Store metadata in F-Droid layout and deterministic launcher-icon rendering |

## Licence

Copyright 2026 Wayne Workman.

Prose Plow is licensed under The WCPULT License, Version 1.0; the text is in [`LICENSE`](LICENSE).

An APK built from this repository also contains third-party open-source libraries, icons and
models under their own licences. The complete list is [`app/notices/notices.json`](app/notices/notices.json),
and [`app/notices/NOTICES.txt`](app/notices/NOTICES.txt) is the text the app shows under Settings,
About, "Third-party notices"; [`docs/development.md`](docs/development.md#licence-and-third-party-notices)
summarises every component and explains how to keep the notices up to date.
