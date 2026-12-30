# Development

## Contents

- [Tests](#tests)
- [Adding and removing a model](#adding-and-removing-a-model)
- [Project layout](#project-layout)
- [Contributing](#contributing)
- [Licence and third-party notices](#licence-and-third-party-notices)

## Tests

| Suite | What it covers | Command |
| --- | --- | --- |
| `core` (JVM, 665 tests) | The rules of the terms (the list of states, the typed confirmation, the second without response, the way through the flow, and the random placement of the two buttons over many seeds); the chat model and its stored form, the expiry of messages, the prompt format of each model against the models' own templates, Qwen tool-call parsing and `<tool_response>` rendering, Markdown file tools, the 34-digit `BigDecimal` calculator, monotonic stopwatch, countdown wakeup timer and recurring scheduled prompt tools (`TimerTools` and `ScheduleTools`: `"own"`/`"new"` context confinement, duration bounds, `MAX_UNATTENDED_CHAIN` loop guard, refusal of recurring schedule creation/deletion inside unattended background runs, `daily`/`weekly`/`every_n_hours`/5-field `cron` cadence calculation with 15-minute floor, impossible-date rejection and DST spring-forward/fall-back handling, and chat-scoped listing/cancellation/deletion), Brave Search query sanitisation, `"Always allow"`, response parsing and conversation-derived search history extraction (`BraveSearchHistory`), general Web fetch conservative HTML/text/Markdown/JSON extraction (across 35 real-world and adversarial layouts), `[Anchor][N]` link numbering, chunk pagination, heading outlines, `web_read`/`web_grep`, URL provenance verification, redirect bounds and IPv4/IPv6 SSRF address classification, Wikipedia endpoint parsing, two-step endpoint connection probing, X.509 certificate inspection/pinning, direct `save_article_to_local_storage` vault saving and Wikipedia HTML-to-Markdown conversion, on-device voice-input smart draft spacing (`VoiceDraftAppender`), 16 kHz Silero VAD sentence chunking (`VadChunker`) and assistant prose speech cleaning and sentence segmentation (`ProseSpeechCleaner`), clean-room 24-byte ADB USB host wire protocol, ephemeral in-memory RSA-2048 `NONEwithRSA` SHA-1 `DigestInfo` + 524-byte little-endian `RSAPublicKey` authentication, multi-slice `cmd package install-create`/`install-write`/`install-commit` APK streaming with `install-abandon` rollback, `"PPB"`-validated `sync:` `.proseplow` backup pushing and untrusted 1 MiB peer bounds (`core/usb/`), the model catalogue against the models' files, how large a context may be on a device and through which sizes it grows, and the inference engine over a scripted native layer: context budget, the growth of the context and what happens when it cannot grow, memory reuse and checkpoints (those that follow a reply among them), the model's own tokens put back for its answers, reading a conversation ahead after an answer (what it reads, what it never does, and what it gives way to), saving the memory and reading it back, and what happens to a saved image when the vault cannot tell or a restore is stopped, stop strings, cancellation | `./gradlew :core:test` |
| `app` (JVM, 1,054 tests) | The lock and the encryption with software keys and virtual time: the terms before the set-up and before the lock screen (what is stored and when, a reset, "I do not agree", the failure screens), the wording of the terms against the digest of their version; the envelope, the sealed stream against frozen vectors, NIST P-256 (`secp256r1`) ECDH + HKDF-SHA256 + AES-256-GCM 16 KiB-padded drop-box sealing (`InboxCrypto`) and tamper resistance, per-job Keystore key sealing/deletion, PBKDF2 and Argon2id / BLAKE2b against RFC 7693 and RFC 9106 vectors, the 8,192-word 128-bit 10-word backup `ExportKey` and 2-bit SHA-256 checksum, portable `.proseplow` (`"PPB"` v1) encrypted backup export and atomic restore across every store (first-run set-up and Security settings, `DataKey` + Keystore + P-256 drop-box key rotation, unexpired vs past-due countdown timer re-provisioning, enabled vs paused recurring schedule re-provisioning, outer-header authentication and tamper/DoS rollback), the back-off, key rotation with a stop at every step, the atomic write, the mandatory lock, the trusted time; the encrypted stores, the shared encrypted Markdown vault, the encrypted `host:port` trusted-certificate store, the zeroable encrypted `brave-key.enc` API key store, the encrypted countdown timers and recurring schedules stores (`timers.enc`, `schedules.enc`), staged wakeup job bundles (`armed-jobs/`) and locked drop-box ingestion (`PendingInboxStore`), encrypted permission last-used timestamps, exact-alarm suppression and pre-API-33 notification/microphone suppression in `settings.enc`, and the deletion of expired messages and pending drop-box items with and without the key while preserving active recurring schedule bundles across `ExpiredFiles.sweep`; the store of the model's saved memory (its checks, free space, a cancelled or late save, a stuck disk) and its deletion before any change of the messages it was made from; when the session saves that memory and reads it back, the order at each kind of lock, the ten-second bound with a save and a disk that hang, a save stopped when the keep-alive ends, no keep-alive asked for a closing with nothing to save, the binding to the system prompt and tool definitions the model last read, the switch, and Android below 12; the real inference engine joined with that store over real files; the chat controller, background countdown and recurring schedule wakeup orchestration (`WakeupRunner`: locked wakeup execution without `DataKey`, immediate one-shot timer key deletion vs multi-day locked recurring schedule re-arming without Keystore key deletion, clock/time-zone re-evaluation, 10-minute wall-clock cap, default offline tool confinement and unified `"Allow while locked"` opt-in across Wikipedia, Brave Search and Web fetch for both timers and recurring schedules with live re-staging and API key byte zeroing, FIFO behind active foreground generation, mid-run unlock/lock transitions, `engine.forget()` and `ProcessEnd` hold-and-kill), the two-tab Schedules & Timers view model, on-device voice input and voice readout (`VoiceInputController` live streaming, smart spacing, per-conversation gate, `revokeSelfPermissionOnKill`, immediate buffer zeroing and lifecycle cutoff; `VoiceOutputController` sentence-ahead 24 kHz playback, `ACTION_AUDIO_BECOMING_NOISY` unplug mute, mutual exclusion with voice input, immediate PCM wiping and lifecycle/lock cutoffs), multi-step tool execution, Brave Search outgoing query confirmation (`Always allow` / `Allow all this session` / `Allow once` / `Deny`, fail-closed behind the lock, and conversation-derived `Search history` across loaded and unloaded chats and expiry), Web fetch `Allowed domains` and URL provenance enforcement (`Allow once` / `Always allow {domain}` / `Deny`, SSRF and DNS-rebinding blocking, pinned TLS and fail-closed behind the lock), direct Wikipedia-to-vault article saving, custom HTTP/HTTPS MediaWiki endpoints, live two-step endpoint probing and self-signed TLS leaf-certificate pinning, the remove-only Permissions audit and self-revocation sub-panel (including `Exact alarms`) across API 28–32, API 33–36 and API 37+, unlocked phone-to-phone USB Host ADB APK sharing (`UsbShareViewModelTest`: device discovery, permission prompt, app-only default, `"PPB"` v1 backup header enforcement, structured failure states and immediate transfer abort + RSA key wipe on `AppSession` close/lock), and the view models over a scripted engine, among them when an answer is read ahead and what stops that; rules about the sources (no logging, nothing decrypted in saved state, package dependencies, network confinement to `WikipediaHttpClient`, `BraveSearchHttpClient` and `WebFetchHttpClient`, microphone capture confined to `VoiceInputController`, `AudioTrack` playback confined to `VoiceOutputController`, zero `MediaSession`, and `UsbManager` / `UsbDeviceConnection` confined to `usb/` isolated from all stores and chats); `FEATURES.md` against the app's wording, its own identifiers and its links; the third-party notices against the bundled models, the pinned llama.cpp and NDK, and the licence texts | `./gradlew :app:testDebugUnitTest` |
| `llama` (JVM, 20 tests) | The thread plan for a phone's processor, that the largest chunk the engine evaluates is the batch a session is opened with, and that the build and the catalogues (`ModelCatalog` and `SpeechModels`) agree on the names of the model assets | `./gradlew :llama:testDebugUnitTest` |
| All of the above, lint, the permission check and the notices check | | `./gradlew check` (needs no model) |
| Native host suite (68 tests) | Deterministic conversion and quantisation; PBKDF2 and Argon2id / BLAKE2b against RFC 7693 and RFC 9106 vectors; every tensor of the converted files against the checkpoint; tokenizers against the reference libraries; logits and greedy replies against the PyTorch reference, in 32 and in 16 bits; Silero VAD, Whisper `base.en` and 24 kHz Kokoro-82M TTS over `ggml` against ONNX and PyTorch references; the generation session with every bundled file | `native/tools/host-check.sh` |
| `app`, on a phone | The real Android Keystore behind the lock, the production key derivation, the atomic write on the phone's file system, what a passphrase field gives to accessibility services, the clipboard mark, the sealed stream's frozen vectors and a stream of three 4 MiB chunks through the phone's own AES-GCM, and the screens of the terms (the two buttons alike, the second without response, the way through statement by statement and the typed confirmation) | `./gradlew :app:connectedDebugAndroidTest` |
| `app` smoke test, on a phone | The whole debug app from a clean start, with all four bundled models: terms, passphrase, an answer from each model, "Information", lock and unlock, and the saved memory restored instead of read again. Resets the debug app's data; runs only when asked for | See [The smoke test](#the-smoke-test) |
| `llama`, on a phone | Tokenising and greedy replies equal to the host's and the reference's, memory, cancellation, load time and speed, for each model; what the next message reads after a read-ahead, and "Continue" after a stop (`RereadDiagnosisDeviceTest`) | `./gradlew :llama:connectedDebugAndroidTest -Pproseplow.models=peacebell-v1-291m,boris-2-instruct`; see "On the phone" in [`native/README.md`](../native/README.md#on-the-phone) for Qwen3.5 and for running single tests |

The test counts are those of the current commit. The two suites that need a phone are not
part of `check`. They need a phone that is connected with USB debugging, awake and unlocked.

- The tests of `app` use Keystore keys and files of their own, never the app's. One of them
  needs an enrolled fingerprint and is skipped without one. They run inside the debug build,
  which Gradle installs and **removes again when the tests are done, with the data of a debug
  build that was installed before**. The smoke test (below) is the one exception to "never the
  app's"; it is skipped unless it is asked for.
- The tests of `llama` need the models, either inside the test APK or copied to the phone;
  [`native/README.md`](../native/README.md#on-the-phone) has the commands. Building their APK was part of the clean-machine check;
  running them was not.

### The smoke test

`SmokeOnDeviceTest` (in `app/src/androidTest`) uses the whole app on your phone the way a person
would, with every model, before you start using your own build. **It resets the data of the
debug app** (`us.theworkmans.proseplow.debug`: every chat, setting and key in it) through the
app's own "Reset app data". The release app is a separate app with its own data and keys, and
the test cannot reach it. In one run it:

1. opens the debug app and resets its data; the terms must then come before the set-up;
2. goes through the terms: a press on "I agree" in the first second is ignored, then every
   statement is agreed to, "I agree" is typed and "Agree and continue" pressed;
3. creates a passphrase and declines fingerprint unlock if it is offered;
4. sends one message to each of the four bundled models, each in a chat of its own (Shard-2 the
   beginning of a story, Peacebell and Boris-2 a short question, Qwen3.5 0.8B a long text of about
   3,000 tokens with a question about it), with each model's longest reply set short first;
   every answer must end and must not be empty;
5. opens "Information" and checks that it shows the version of the terms agreed to and the date
   and time of the agreement;
6. leaves the app with Home and comes back within a minute: the model's memory of the Qwen3.5
   chat must have been saved meanwhile (it is saved when the app leaves the screen, and only
   when reading the conversation again would take about 20 seconds or more, hence the long
   message; "Lock now" itself saves nothing);
7. locks with "Lock now" from the chat menu, and unlocks with the passphrase into the Qwen3.5
   chat;
8. sends one more short message there: the reading of its prompt must begin with the earlier
   conversation already in memory (restored, not read again) and take a fraction of the time the
   first message took;
9. locks with "Lock now" again and leaves the app locked.

It needs the four bundled models in the installed debug app, the default build. The test APK carries no
model, so the debug app is installed once and stays installed; only the small test APK is
installed beside it. With the phone connected over USB or wireless debugging (see
[Connecting a phone](building.md#connecting-a-phone)), unlocked and with its screen on:

```sh
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell am instrument -w -e smoke true -e class us.theworkmans.proseplow.SmokeOnDeviceTest \
    us.theworkmans.proseplow.debug.test/androidx.test.runner.AndroidJUnitRunner
```

Without `-e smoke true` the test is skipped, so it never runs as part of
`./gradlew :app:connectedDebugAndroidTest`. Each step prints a line that begins with
`PROSEPLOW smoke`, with its time; a failure names the step and says what was waited for or what
was found instead. No prompt or answer text is printed. While it runs, the test sends a bare
Shift key every 40 seconds so that the screen does not time out; do not use the phone meanwhile.
The run should take a few minutes, most of it Qwen3.5 reading the long message and the four
models loading. When it is done the debug app is
locked with the passphrase `smoke test passphrase`; use "Reset app data" on its lock screen, or
`adb shell pm clear us.theworkmans.proseplow.debug`, to start it afresh. The test APK can be
removed with `adb uninstall us.theworkmans.proseplow.debug.test`.

## Adding and removing a model

A model is a build change, never a download by the app. In outline:

1. Add an entry to `models/manifest.json`: the repository, the revision, the SHA-256 of every
   file the converter reads, the converter and the name of the output.
2. Convert it and record the SHA-256 of the result in the manifest.
3. Add its tests to the native suite. A model of an architecture that llama.cpp does not have
   needs that architecture ported first, with reference data from its PyTorch implementation.
4. Add it to the catalogue in `core` (`ModelCatalog.kt`) with its prompt format, tool capability
   (`supportsTools`; see [`docs/tool-calling.md`](tool-calling.md) for the tokeniser, `# Tools`
   preamble, `<tool_call>` parser and `<tool_response>` contract), sampling
   settings, context (the size it starts with, the size it was trained with, the bytes for
   each token and its reading times on the tested phone, measured with `ReadingDepthDeviceTest`
   in `llama/src/androidTest`), its chunk of a deep read (128 tokens for a model with recurrent
   state, 256 otherwise) and licence, and its name to the
   app's strings. A test compares the context numbers with the manifest's.
5. Add it to the third-party notices (`app/notices/`): its licence, its copyright lines and
   what the conversion changed. A model is bundled only when its licence is established (for
   Shard-2, whose repository declares one only in its model card's metadata, that took a
   decision of its own: [Shard-2's licence](models.md#shard-2s-licence)); a test fails while a bundled
   model has no entry there.

Removing a model is the reverse. The details are in [`models/README.md`](../models/README.md) (the manifest, getting
checkpoints, converting, "Adding a model", "Removing a model") and in [`native/README.md`](../native/README.md)
("Adding an architecture", "Models in the APK"). With 16-bit files the APK format's limit of
4 GiB is the ceiling for what one APK can carry.

## Project layout

| Path | What it holds |
| --- | --- |
| `app/` | The Android application: the Compose screens, the lock, Argon2id + 10-word `ExportKey` backup key derivation, per-job Keystore keys and NIST P-256 drop-box encryption (`security/`), the encrypted stores, portable `.proseplow` backup bundle exporter/restorer (`BackupBundle.kt`), shared Markdown vault, pinned-certificate store, zeroable Brave API key store, timers and recurring schedules stores and pending wakeup drop-box store (`data/`), the Markdown files explorer and plain-text editor (`files/`), the two-tab Schedules & Timers panel (`timers/`) and background wakeup runner (`WakeupRunner.kt`, `background/WakeupAlarm.kt`), unlocked phone-to-phone USB Host ADB APK sharing (`usb/`), the isolated Wikipedia, Brave Search and Web fetch HTTP/HTTPS and TLS certificate-inspection clients (`network/`), chat (`chat/`) and settings (`settings/`) |
| `core/` | Plain Kotlin without any Android dependency: the chat model and conversation transcript formatter (`chat/`), the prompt format of each model, tool definitions/parsers, 34-digit `BigDecimal` calculator, stopwatch, countdown wakeup timer and recurring schedule tools (`TimerTools.kt`, `ScheduleTools.kt`), `.tar` archive support, Brave Search query sanitisation/parsing and conversation-derived search history extraction (`brave/`), general Web fetch conservative HTML/text extraction, `[Anchor][N]` links, URL provenance and SSRF guard (`web/`), MediaWiki endpoint parsing/probing, X.509 certificate inspection/pinning and Wikipedia-to-Markdown conversion (`tools/`, `wikipedia/`), the 24-byte ADB USB host wire protocol, ephemeral RSA-2048 auth, streaming APK installer and `"PPB"`-validated `sync:` backup pusher (`usb/`), the model catalogue, and the inference engine above the native layer |
| `llama/` | The Android library around the native code: the CMake build for arm64, the JNI binding, the packaging of the models, the checks on the finished APK, and the tests that run on a phone |
| `native/` | Everything below the JVM: the patches to llama.cpp, the three architectures this project adds, the converters, the native library and the generation session, and the host tests. See [`native/README.md`](../native/README.md), and [`native/patches/README.md`](../native/patches/README.md) for moving llama.cpp to a newer commit |
| `models/` | `manifest.json` with the pinned revisions and hashes, and `convert_models.py`. See [`models/README.md`](../models/README.md) |
| `docs/` | [`building.md`](building.md), [`models.md`](models.md), [`tool-calling.md`](tool-calling.md), [`security.md`](security.md), [`development.md`](development.md), and `prose-plow-demo.gif`, the recording shown at the top of [`README.md`](../README.md) |
| `fastlane/` | The store metadata in the layout F-Droid reads (`metadata/android/en-US/`: title, descriptions, changelog, icon), and the script that renders the icon from the launcher artwork. See [`fastlane/README.md`](../fastlane/README.md) |
| `third_party/llama.cpp` | Upstream llama.cpp as a git submodule at a pinned commit. It is never edited: builds work on a patched copy |
| `gradle/libs.versions.toml` | Every Gradle plugin and library with its version |
| `gradle/wrapper/` | The Gradle wrapper, with the version and SHA-256 of the distribution |
| `env.sh` | Puts the JDK and `adb` on `PATH` for the current shell |
| `tools/` | `signing-key.sh`, which creates your signing key once; `sign-release.sh`, which signs an APK that was built unsigned; and `keyring.py`, which keeps the key's password in the login keyring of a desktop |
| `local.properties.example` | A template for the optional `local.properties` |
| [`FEATURES.md`](../FEATURES.md) | Everything the app does that a user or a tester can observe, item by item and with its exact wording, so that a version for another platform can be held to the same behaviour |
| [`LICENSE`](../LICENSE) | The WCPULT License, Version 1.0 |
| [`SECURITY.md`](../SECURITY.md) | How to report a vulnerability privately, and what is in scope |

## Contributing

Corrections and improvements are welcome as pull requests, above all for the Windows and macOS
sections, from someone who has actually followed them.

- Run `./gradlew check` before you send a change, and `native/tools/host-check.sh` if it touches
  anything under `native/` or `models/`.
- Tests arrive in the same change as the code they cover.
- [`FEATURES.md`](../FEATURES.md) describes the app item by item and quotes every text it shows. A change of
  behaviour changes its item there, and a string that is added or reworded is quoted there in
  the same commit: a test fails otherwise and says what to do.
- Logic that needs no Android belongs in `core`. `app` depends on `core`, never the reverse.
- The app requests nine permissions: four for finishing an answer or countdown/scheduled wakeup out of sight,
  one that keeps the background maintenance job and armed countdown timer and recurring schedule alarms across restarts,
  `SCHEDULE_EXACT_ALARM` for punctual countdown timer and recurring schedule wakeups (falling back cleanly to inexact
  `setAndAllowWhileIdle` alarms when unavailable or blocked), `INTERNET` confined to
  `WikipediaHttpClient`,
  `BraveSearchHttpClient` and `WebFetchHttpClient` for the optional Wikipedia, Brave Search and Web
  fetch tools and user-initiated TLS certificate inspection, `ACCESS_LOCAL_NETWORK` for reaching a
  user-configured LAN MediaWiki, certificate or web server on Android 17, and `RECORD_AUDIO`
  confined to `VoiceInputController` for in-memory on-device English voice input with automatic
  `revokeSelfPermissionOnKill` on Android 13+ (see
  [What the app does](../README.md#what-the-app-does)). The build checks the
  merged manifest against an allow-list of twelve entries (those nine, the two the fingerprint
  library adds and the one the support library declares for the app's own receivers): a change that
  adds a permission, or a dependency that brings one, fails the build and needs a very good reason.
- Model files, signing keys and `local.properties` are never committed.
- When a change makes the build depend on a new tool or another version, record it in the
  [versions table of `docs/building.md`](building.md#versions).
- Comments and documentation use British spelling. Source files carry no licence header.
- A commit message is one imperative sentence in sentence case, without a prefix tag and without
  a full stop, with a body only where behaviour needs explaining.

Contributions are accepted under the licence of the repository, as section 5 of The
WCPULT License says.

**Reporting problems.** Report bugs as GitHub issues on this repository. Report a vulnerability
privately instead, as [`SECURITY.md`](../SECURITY.md) describes, never as a public issue.

## Licence and third-party notices

Copyright 2026 Wayne Workman.

Prose Plow is licensed under The WCPULT License, Version 1.0; the text is in [`LICENSE`](../LICENSE).

An APK built from this repository also contains other people's work, each under its own
licence. The complete list is `app/notices/notices.json`: one entry for each component, with
its version, licence, copyright lines and NOTICE text, and where each of them was read.
`app/notices/NOTICES.txt` is the text the app shows (Settings, About, "Third-party notices"),
with every licence once; the licence texts are also files in `app/notices/licences/`. In
summary:

| Component | Licence | Notice |
| --- | --- | --- |
| llama.cpp and ggml, built from the pinned commit with this project's patches. Only the libraries `libllama` and `ggml` are built; llama.cpp's helper library, its tools and everything under its `vendor/` directory are not | MIT | Copyright (c) 2023-2026 The ggml authors. Inside them, with notices of their own: tinyBLAS (Copyright 2024 Mozilla Foundation), the YaRN algorithm (Copyright (c) 2023 Jeffrey Quesnelle and Bowen Peng) and a tokenizer adapted from ggllm.cpp, all MIT. Listed as a precaution, because the source credits them without a notice: code after OpenVINO (Apache-2.0), Arm Optimized Routines and the FP16 library (MIT), and tables made from the Unicode Character Database (Unicode-3.0) |
| `libc++_shared.so`, the C++ runtime (libc++, libc++abi, libunwind and compiler-rt builtins), taken from the Android NDK with its debugging symbols stripped | Apache-2.0 with LLVM exceptions | The LLVM project; its licence file, which includes the older NCSA and MIT texts, is in the notices |
| Start-up objects of Android's C library, which the NDK links into every native library that is built here | BSD-2-Clause | The Android Open Source Project |
| Kotlin standard library, kotlinx.coroutines, kotlinx.serialization, kotlinx.collections.immutable | Apache-2.0 | JetBrains s.r.o. and contributors; the notices carry the NOTICE files of the first three. The standard library contains code derived from the ThreeTen backport (BSD-3-Clause) and from Boost (BSL-1.0) |
| AndroidX libraries: Compose (through its BOM), Material 3, activity, core, lifecycle, navigation, biometric, fragment, and the ones these depend on, AppCompat among them. One of them, `androidx.graphics:graphics-path`, brings the native library `libandroidx.graphics.path.so`; `androidx.emoji2` contains a repackaged FlatBuffers runtime | Apache-2.0 | The Android Open Source Project; FlatBuffers: Copyright 2014 Google Inc. |
| `com.mikepenz:multiplatform-markdown-renderer-m3`, and the JetBrains Markdown parser and Compose Multiplatform libraries it uses | Apache-2.0; parts of the renderer MIT | Mike Penz; JetBrains s.r.o.; Copyright (c) 2021 Erik Hellman |
| Other libraries the ones above depend on: Guava's ListenableFuture, JSpecify, JetBrains annotations | Apache-2.0 | Their respective authors |
| The icons of the app's buttons and of its notification: Material Design icons | Apache-2.0 | Google LLC |
| Support classes that the Android build tools (D8/R8) write into the app's code | BSD-3-Clause | The R8 project authors; listed as a precaution |
| Misaki US-English G2P pronunciation lexicon (`us_gold.json` and `us_silver.json` from `datasets/hexgrad/misaki`) | Apache-2.0 | Published by hexgrad: a fixed 8,192-word `[a-z]{4,7}` subset of `us_gold.json` is compiled into the app (`ExportKeyWords`) for 10-word `.proseplow` backup export keys, and `us_gold.json` and `us_silver.json` are packed as G2P lexicon tables inside `kokoro-82m.gguf.so` when bundled |
| The models, when they are bundled | See [The models](models.md#the-models): Apache-2.0 for Qwen3.5-0.8B, peacebell-v1-291M, Boris-2-Instruct and Kokoro-82M (with its embedded Misaki US-English lexicon); MIT for Shard-2, Whisper base.en and Silero VAD | Qwen3.5-0.8B: Copyright 2026 Alibaba Cloud; peacebell-v1-291M, whose model card reserves the name Peacebell for the unmodified weights; Boris-2-Instruct: Copyright 2026 OpenCerebral; Shard-2: originally published by Glint-Research (`Glint-Research/Shard-2` at commit `46b9eb99c475694a1129ad8f3a9825d244a8ec79`) and preserved at `CompactAI/Shard2` (commit `76060c1bf26032b6af504eddc7f3a084c8d4ec3f`) under the MIT License its model card declares, with no licence file and no copyright line in its repository (see [Shard-2's licence](models.md#shard-2s-licence)); Whisper base.en: Copyright (c) 2022 OpenAI (MIT, `openai/whisper-base.en`); Silero VAD: Copyright (c) 2020-present Silero Team (MIT, `onnx-community/silero-vad`); Kokoro-82M and Misaki US-English G2P lexicon: published by hexgrad under Apache-2.0 (`hexgrad/Kokoro-82M` and `datasets/hexgrad/misaki`, with StyleTTS 2 architecture modules MIT, Copyright (c) 2023 Aaron (Yinghao) Li). The files in the app are conversions (`Q8_0` for Qwen3.5-0.8B, `F16` for the rest), and the notices say what each conversion changed. The `boris2`, `shard2` and `kokoro` implementations were written against those models' reference code, which the notices also credit |

The exact versions are in `gradle/libs.versions.toml` and in `app/notices/notices.json`. Used
for building and testing only, and not part of an APK: Gradle and the Android Gradle plugin
(Apache-2.0), JUnit 4 (Eclipse Public License 1.0), the AndroidX Test libraries (Apache-2.0),
the Python packages of `native/requirements.txt` under their own licences, and the Android SDK
and NDK under the Android Software Development Kit License Agreement, which you accept yourself
when you install them.

A few files of this repository are under other licences than The WCPULT License, because they are, or
change, other people's work:

- The patches in `native/patches/` modify llama.cpp and are under its licence, MIT (Copyright (c)
  2023-2026 The ggml authors). `0002-arm-f16-weights-kernel.patch` also changes tinyBLAS
  (`ggml/src/ggml-cpu/llamafile/sgemm.cpp`), MIT, Copyright 2024 Mozilla Foundation.
- `native/tests/refgen/reference_shard2.py` contains a copy of the model code of Shard-2's
  `infer.py`, under the MIT licence that Glint-Research's model card declares; its docstring
  gives the attribution and the permission notice.
- `app/src/main/java/us/theworkmans/proseplow/security/ExportKeyWords.kt` embeds an 8,192-word
  subset of Misaki's `us_gold.json` (`datasets/hexgrad/misaki`), under Apache-2.0; its KDoc
  gives the attribution.
- The Gradle wrapper (`gradlew`, `gradlew.bat` and `gradle/wrapper/`) is Gradle's, under
  Apache-2.0.

### Keeping the notices right

The files under `app/notices/` are kept by hand, and three checks hold them to what is packaged.
The tasks `generateDebugThirdPartyNotices` and `generateReleaseThirdPartyNotices` (part of every
build of the app and of `check`) compare the `jvm-library` entries of `notices.json` with the
libraries Gradle resolved, and only when the two agree write `NOTICES.txt` into the app, as the
raw resource `third_party_notices`. `ThirdPartyNoticesTest` in `app` holds the models of the
list to the ones `models/manifest.json` marks as bundled, llama.cpp, the NDK and the Android
Gradle plugin to the versions the build pins, and the text to the list and the licence files,
word for word. A native library of an unknown name in an APK fails the task that wrote the APK
(`llama/apk-checks.gradle.kts`).

A failure names what differs. It asks for the notices of the new thing to be read before a
number is changed:

- **A library was added or updated.** Read the `<licenses>` of the artifact's POM and any
  LICENSE or NOTICE file inside the artifact and in its repository at that version (and, for the
  Kotlin standard library and the Markdown renderer, their lists of other people's code inside
  them). Then correct or add its entry in `notices.json` and its mention in part 1 of
  `NOTICES.txt`. A licence the app does not have yet needs its text in `app/notices/licences/`
  and in part 2.
- **llama.cpp was moved to another commit.** Search the files that are compiled (the compile
  commands under `llama/.cxx` name them; nothing of `vendor/` or `common/` may be among them) for
  copyright and licence statements and for "adapted from", "borrowed" and "ported from", and
  bring the entries that sit inside llama.cpp up to date with the commit.
- **The NDK or the Android Gradle plugin changed.** Compare the libc++ block of the NDK's
  `toolchains/llvm/prebuilt/<host>/NOTICE` and the licence of R8 in the plugin's `builder`
  artifact with the two texts in `app/notices/licences/`.
- **A model is bundled, or no longer bundled.** A bundled model has an entry with its
  repository, revision and licence, the copyright lines its repository states (or, where it
  states none, an attribution that says so) and a statement of what the conversion changed, and the same in `NOTICES.txt`; any other model has neither.

In `NOTICES.txt` the list of part 1 has one paragraph on one line, which the app wraps to the
screen. The licence texts of part 2 are copied unchanged, line breaks included; the app joins
the lines of each paragraph again when it shows them.
