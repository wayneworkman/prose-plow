# Prose Plow: features and behaviour

This file lists everything the Android app does that a user or a tester can observe, so that a
version for another platform (iOS first) can be held to the same behaviour item by item. It
describes the app as it is built from this repository: every statement was taken from the code,
the tests and the resources, and where a behaviour matters only because of what it guards
against, the reason is given with it. One part,
[Planned tools](#27-planned-tools-design-considerations-tool), is about things that are **not**
built and is kept apart from everything else.

## How to use this document

- Every item has an identifier (an area prefix and a number, such as `LOCK-07`) and is one
  statement that can be checked, sometimes with sub-points. The identifiers are stable: an item
  that goes away retires its number, and a new item takes the next free one. They can be used as
  the keys of an issue tracker.
- An item states the behaviour in terms that do not assume Android. Where the Android app leans
  on a mechanism of the platform, an **On Android** line names the mechanism and the property it
  provides, so that the equivalent can be looked for. A **Parity note** marks a property that is
  known to be hard, or impossible, to provide elsewhere; it states what has to be preserved and
  does not propose how.
- Text in double quotes is the exact wording the app shows. A name in braces, such as `{model}`,
  stands for a value that is filled in. All wording lives in
  `app/src/main/res/values/strings.xml`; another platform should say the same things.
- A test of the build holds this file to the app (`FeaturesDocumentTest`, beside the rules about
  the sources): it fails when the text of a string in `strings.xml` is not found here word for
  word, when an identifier is defined twice or used without being defined, and when a link
  within this file leads nowhere. A wording that changes in the app is changed here in the same
  commit.
- Numbers (lengths, times, counts) are the values in the code. Where two implementations must
  agree to the byte, the exact form is in
  [Exact formats and rules](#25-exact-formats-and-rules-fmt).
- "The device clock" below always means the clock that counts from the start of the device and
  keeps counting while it sleeps. "The date and time" means the clock a person can set.
- Each section ends its heading with its prefix and begins with a **Source** line naming the
  files that decide its content, so that an item can be kept current. A path is relative to the
  repository. A path that does not begin with a top-level directory is under
  `app/src/main/java/us/theworkmans/proseplow/` (for tests,
  `app/src/test/java/us/theworkmans/proseplow/`), and `core/.../` stands for
  `core/src/main/kotlin/us/theworkmans/proseplow/` (for tests, the same under `core/src/test/`).

## Contents

1. [The app as a whole (APP)](#1-the-app-as-a-whole-app)
2. [First run and set-up (SETUP)](#2-first-run-and-set-up-setup)
3. [The lock (LOCK)](#3-the-lock-lock)
4. [The passphrase (PASS)](#4-the-passphrase-pass)
5. [Fingerprint unlock (BIO)](#5-fingerprint-unlock-bio)
6. [Finishing an answer behind the lock (LEASE)](#6-finishing-an-answer-behind-the-lock-lease)
7. [The end of the process (END)](#7-the-end-of-the-process-end)
8. [Failure screens and reset (RESET)](#8-failure-screens-and-reset-reset)
9. [Keys and encryption (KEY)](#9-keys-and-encryption-key)
10. [Storage (STORE)](#10-storage-store)
11. [Chats (CHAT)](#11-chats-chat)
12. [Messages and replies (MSG)](#12-messages-and-replies-msg)
13. [Markdown, links and copying (MD)](#13-markdown-links-and-copying-md)
14. [Models (MODEL)](#14-models-model)
15. [Settings of each model (MSET)](#15-settings-of-each-model-mset)
16. [Security settings (SECSET)](#16-security-settings-secset)
17. [Screen capture, clipboard, keyboard and overlays (PRIV)](#17-screen-capture-clipboard-keyboard-and-overlays-priv)
18. [Background work and notifications (BG)](#18-background-work-and-notifications-bg)
19. [The inference engine (ENG)](#19-the-inference-engine-eng)
20. [The native session (NAT)](#20-the-native-session-nat)
21. [What stays in memory (MEM)](#21-what-stays-in-memory-mem)
22. [About, licences and notices (ABOUT)](#22-about-licences-and-notices-about)
23. [Accessibility (A11Y)](#23-accessibility-a11y)
24. [Properties of the build (BUILD)](#24-properties-of-the-build-build)
25. [Exact formats and rules (FMT)](#25-exact-formats-and-rules-fmt)
26. [Security model (THREAT, DEC)](#26-security-model-threat-dec)
27. [Planned tools: design considerations (TOOL)](#27-planned-tools-design-considerations-tool)
28. [What the app does not do (NOT)](#28-what-the-app-does-not-do-not)
29. [The terms (TERMS)](#29-the-terms-terms)

## 1. The app as a whole (APP)

**Source:** `app/src/main/AndroidManifest.xml`, `app/build.gradle.kts`,
`app/src/main/java/us/theworkmans/proseplow/MainActivity.kt`, `AppNavigation.kt`,
`ui/ActivityState.kt`, `ui/theme/Theme.kt`.

- **APP-01** The app is named "Prose Plow". Its application identifier is
  `us.theworkmans.proseplow` and is permanent. The version shown in the app is the version name
  of the build; the numeric version code is `major * 10000 + minor * 100 + patch`, and the build
  fails when name and code disagree.
- **APP-02** The app holds conversations with small language models that run on the device's
  own processor. By default it opens no network connection at all; only when the user turns on the
  Wikipedia tool for a model (MSET-23) does the app send that model's Wikipedia lookups to the
  configured MediaWiki endpoint (`https://en.wikipedia.org` by default, MSET-24), or fetch a server
  TLS certificate when explicitly asked in Trusted certificates (STORE-35, NOT-01, BUILD-01).
- **APP-03** The models are part of the installed app. Which of them an installation offers is
  decided when it is built and is asked again at every unlock: the app offers exactly the bundled
  models of its catalogue whose files it carries, down to none at all (MODEL-02, MODEL-21).
- **APP-04** The app is text only (no images, sound or files go into or come out of a model)
  and uses the processor only (no graphics processor, no neural accelerator).
- **APP-05** The app has two groups of screens and only ever builds one of them.
  - Not unlocked: a starting indicator, the terms (TERMS-04), first-time set-up, the lock
    screen, and two failure screens. Nothing of a chat or a setting exists in the interface
    while one of these shows.
  - Unlocked: the chat screen, which is the home screen and carries the list of chats as a
    drawer; the Markdown files workspace (STORE-34); Settings; Trusted certificates (STORE-35); a
    page for each model; About; the third-party notices; the terms that were agreed to (TERMS-16).
- **APP-06** The app can be opened from the launcher, from the list of recent apps and by
  tapping one of its two notifications (BG-08). All three lead to the lock screen when the app
  is locked. Nothing else opens it: it registers no share target, no link handler, no widget and
  no shortcut.
- **APP-07** Every text the user can see comes from one table of strings; the only exception is
  the technical detail of a failure (PRIV-15), which is an identifier or a few English words
  from the code. The table exists in English only. The names of the models are proper names and
  are not meant to be translated, and neither is the word that confirms a reset (RESET-06).
  Layouts for right-to-left languages are not switched off.
- **APP-08** The appearance follows the system's light or dark setting. There is no setting for
  it in the app. The content is drawn edge to edge, behind the system bars.
  - **On Android:** from Android 12 the colours are taken from the user's wallpaper ("dynamic
    colour"); before that a fixed blue palette is used (primary `#1E5A96` in the light scheme,
    `#A3C9FF` in the dark one). The launcher icon is an adaptive icon with a monochrome layer on
    the background `#1E3A5F`.
- **APP-09** A rotation, or any other change that makes the platform build the screen again,
  loses nothing: the chat on screen, a reply that is being written, the text in the input field,
  a message that is being edited, an open confirmation and the place in Settings all stay. The
  one exception is deliberate: what was typed into a passphrase field, or into the confirmation
  field of a reset, is gone and has to be typed again (PASS-14, RESET-06).
- **APP-10** When the on-screen keyboard opens, the content is resized so that the input field,
  the lock screen's fields and the settings' fields stay visible; nothing is hidden behind the
  keyboard.
- **APP-11** The screen stays on for as long as a reply is being written, on whichever unlocked
  screen is in front, so that a long answer is not cut off by the device going to sleep.
- **APP-12** The back action closes the list of chats when it is open. On the Markdown files
  workspace (STORE-34) it closes the editor when a file is open (prompting first when there are
  unsaved changes), steps up to the parent folder when inside a subfolder, and returns to the
  screen before when at the root of the vault. On Settings, a model's page, About, the notices and
  the terms that were agreed to it returns to the screen before. In the terms flow it does what
  TERMS-08 says. On the chat screen with the drawer closed it leaves the app, as the platform
  defines that.
- **APP-13** A tap that opens another screen is ignored while the screen it was made on is not
  fully in front, so two quick taps never open a screen twice.
- **APP-14** Nothing that was decrypted is ever written to the state the platform saves for an
  app's screens. What is saved is limited to flags, scroll positions and the stack of open
  screens, and it never survives a lock: it is filed under a random key that is replaced at
  every lock, every unlock and every reset, and after the process has ended nothing saved is
  taken back, because the app then starts locked. A reset also deletes the saved state itself.
  - **On Android:** saved instance state is written by the system in the clear. The key is kept
    in a `SavedStateHandle` together with a random token of the process that wrote it.
- **APP-15** Short messages are shown in two ways: as a bar at the bottom of the chat screen
  (for things that concern the chats) and as a brief system pop-up (for things said outside the
  chat screen, such as the results of fingerprint actions).
- **APP-16** A development build is a different app as far as the device is concerned: its own
  identifier (ending in `.debug`), its own data and its own hardware keys, and the name "Prose
  Plow (debug)" wherever the name is shown. In behaviour it is the release build: it runs the
  models its APK carries and no other file (MODEL-23). Development and tests can therefore never
  touch a real installation.
- **APP-17** The app runs on 64-bit ARM devices only.
  - **On Android:** Android 9 (API 28) or later, `arm64-v8a` only; the app is built against
    API 37.

## 2. First run and set-up (SETUP)

**Source:** `lock/LockScreens.kt` (`SetupScreen`), `security/AppLock.kt` (`start`, `setUp`),
`security/LockManager.kt` (`start`, `setUp`), `security/Passphrase.kt`; tests
`security/LockManagerTest.kt`, `security/AppLockTest.kt`, `security/DurabilityTest.kt`.

- **SETUP-01** When nothing is stored, the app starts at the terms flow (TERMS-04) and reaches
  the set-up screen only after it; there is no way past the set-up screen without creating a
  passphrase. It shows, in this order:
  - the title "Create your passphrase";
  - "Prose Plow encrypts everything it stores on this phone, with a key that your passphrase
    unlocks each time you open the app.";
  - in the colour for errors: "A forgotten passphrase cannot be recovered. There is no reset
    link and no recovery key: the only way back in is to reset the app, which deletes all of
    its data.";
  - "Use at least 10 characters, and not only digits.";
  - two passphrase fields, "New passphrase" and "Repeat the passphrase" (PASS-13 says how such a
    field behaves);
  - the button "Create passphrase".
- **SETUP-02** The keyboard's action key moves from the first field to the second and submits
  from the second.
- **SETUP-03** On submitting, the two entries are checked in this order, and the first failure
  is shown under the fields, with both fields marked as wrong:
  1. the two entries differ: "The passphrases do not match.";
  2. fewer than 10 characters: "Use at least 10 characters.";
  3. more than 1,024 characters: "That is longer than any passphrase can be (the limit is 1,024
     characters).";
  4. digits only: "Use more than digits: a PIN is not allowed."

  PASS-01 to PASS-03 say how characters are counted and compared.
- **SETUP-04** Submitting empties both fields whatever the outcome: after a refusal both
  entries are typed again.
- **SETUP-05** While the key is being made, the fields and the button are disabled and a
  spinner shows with "Deriving the key from your passphrase…". A second submission during that
  time is ignored.
- **SETUP-06** Until a passphrase that meets the rules has been submitted, nothing exists: no
  data key, no key in the device's key store, no configuration file, no data file.
- **SETUP-07** On success the data key is made (32 bytes from the system's random generator),
  stored wrapped by the passphrase (KEY-02), and the app is unlocked at once, on a new empty
  chat. Set-up only reports success once the configuration that holds the wrapped key is
  durable on disk (STORE-06), so that nothing can be encrypted with a key whose only wrap a
  power loss could still take away.
- **SETUP-08** If strong biometrics are available at that moment, the app then offers
  fingerprint unlock (BIO-02).
- **SETUP-09** If set-up fails (the key store or the storage reported an error), the screen
  shows "Something went wrong: {detail}", where the detail is the technical name of the failure,
  and set-up can be repeated. Nothing is left behind: the hardware key that was made for the
  attempt is deleted, and a configuration that could not be made durable is removed again.
- **SETUP-10** Set-up is never offered over existing data. If encrypted files exist but the
  lock configuration is gone, the app shows the "cannot be unlocked" screen instead (RESET-02),
  because a new key would make that data unreadable for good. The check is made at start and
  again at the moment the passphrase is submitted.
- **SETUP-11** Hardware keys that an earlier set-up left behind without finishing (or that a
  reset could not delete) are deleted at every start that finds nothing set up; they protect
  nothing.
- **SETUP-12** The terms flow, then the same screen, follow every complete reset (RESET-08,
  TERMS-14).
- **SETUP-13** The set-up screen can never be captured in a screenshot or a recording, whatever
  screenshot allowance may be running (PRIV-03).

## 3. The lock (LOCK)

**Source:** `security/AppLock.kt`, `security/BackgroundLockPolicy.kt`,
`security/UnlockedSession.kt`, `security/LockManager.kt`, `data/ExpiredFiles.kt`, `AppSession.kt`,
`lock/LockScreens.kt`, `MainActivity.kt`; tests `security/AppLockTest.kt`,
`security/BackgroundLockPolicyTest.kt`, `security/MandatoryLockTest.kt`, `AppSessionTest.kt`.

- **LOCK-01** The lock is mandatory. There is no setting that turns it off, the stored
  configuration has no field for that, and a configuration without a passphrase cannot be read
  at all.
- **LOCK-02** The app is always in exactly one of six states: starting; set-up required
  (section 2); locked; unlocked; "cannot be unlocked" (RESET-02); "could not be opened"
  (RESET-03).
- **LOCK-03** The app is locked whenever its process starts. Nothing about being unlocked is
  stored anywhere, so a restart of the app or of the device always leads to the lock screen.
  While the stored configuration is being read, only a spinner shows, described to a screen
  reader as "Starting…".
- **LOCK-04** The lock screen shows, in this order: the title "Prose Plow is locked"; one
  passphrase field labelled "Passphrase"; a place for messages; the button "Unlock"; when
  fingerprint unlock is on and its time has not run out (BIO-18), an outlined button "Use
  fingerprint"; while an answer is being finished behind the lock, the line and the outlined
  button of LEASE-14; and, set apart below them, the action "Reset app data" in the colour for
  errors (RESET-05). When fingerprint unlock is on but its time has run out, the place for
  messages holds the line of BIO-19 instead of the button.
- **LOCK-05** The passphrase is submitted with "Unlock" or with the keyboard's action key.
  Nothing is submitted while the field is empty, while a check is running or while a wait is in
  force (PASS-07). Submitting empties the field.
- **LOCK-06** While the passphrase is being checked, a spinner shows with "Checking the
  passphrase…", and the field, "Unlock" and "Use fingerprint" are disabled.
- **LOCK-07** The outcomes of a check, each shown under the field:
  - wrong: "Wrong passphrase.", with the field marked as wrong;
  - longer than 1,024 characters: "That is longer than any passphrase can be (the limit is 1,024
    characters)."; this is not counted as an attempt;
  - a wait is in force: "Too many wrong attempts. Try again in {time}.", where the time counts
    down as minutes and seconds (with hours when needed), is rounded up to the whole second and
    is refreshed twice a second. "Unlock" is disabled until it reaches zero; the field stays
    usable;
  - an unexpected failure of the key store or the storage: "Something went wrong: {detail}";
  - the hardware key the passphrase depends on is gone: the "cannot be unlocked" screen.
- **LOCK-08** What the lock screen is showing (a check in progress, the last result, a wait)
  survives a rotation. What was typed does not.
- **LOCK-09** A wait that began elsewhere is in force on the lock screen from the moment it
  appears: wrong passphrases entered in Settings before the lock, and a wait that was running
  when the app was last closed.
- **LOCK-10** After a correct passphrase or fingerprint the unlocked session is opened away from
  the interface thread: the settings, the list of chats and the chat that was on screen last are
  read and decrypted (CHAT-02). Only then do the unlocked screens appear. If the stored data
  cannot be looked at, the app shows the "could not be opened" screen instead of an empty app.
  If the session of the unlock before is still closing, its last writes get their bounded time
  (LOCK-17) before the new session reads anything. A lock by itself that is still waiting for
  the model's memory to be saved (LOCK-17, step 4) therefore holds the unlock for at most those
  10 seconds more.
- **LOCK-11** The app locks by itself after it has been in the background for the chosen time:
  immediately, 1 minute (the default), 5 minutes or 15 minutes (SECSET-04).
- **LOCK-12** "In the background" begins when the platform reports that the app's screen is no
  longer shown, not when the screen merely loses the focus. The fingerprint prompt, the question
  about notifications and other system dialogs take the focus and must not lock the app.
  Rebuilding the screen for a rotation is not the background either.
  - **On Android:** the activity's `onStop`, which arrives a fraction of a second after the
    screen was left (0.2 to 0.5 seconds after the Home gesture on the phone that was tested).
    Someone who leaves and comes straight back within that moment finds the app as it was, also
    with "Immediately". `onPause` is not used.
- **LOCK-13** The time is measured on the device clock, so it cannot be slept through and is not
  affected by setting the date. A timer does the locking, and a timer does not run while the
  process is frozen or the device sleeps. So from the moment the app leaves the screen unlocked
  with a time other than "Immediately" until that lock has happened or the app is back on
  screen, the app keeps its process running and the processor awake (BG-16), and the lock
  happens on time. Where the platform does not allow that (it refuses, or the user has
  restricted the app's background use) or stops it on the way, nothing else changes: the
  elapsed time is looked at again whenever the app comes back to the screen, before anything
  of the session is drawn, and the app locks first if the time is up. Until then the key and
  the decrypted chats stay in the memory of the frozen process (MEM-11). The closing of a lock
  by itself has the same need: it saves the model's memory (LOCK-17, step 4), which takes
  seconds, and every wait of LOCK-17 is counted on clocks that stand still while the device
  sleeps. So that closing is unattended only while the process is kept running and awake at
  that moment (BG-16); otherwise it is the immediate closing of "Lock now", which saves
  nothing. Should what keeps it awake end while the unattended closing runs, the save is
  stopped at that moment and the closing goes on as an immediate one (LOCK-17, step 4).
  - **On Android:** measured on the phone that was tested (Android 17): the process is counted
    as cached within 1 to 2 seconds of leaving the screen and frozen about 60 seconds later.
- **LOCK-14** With "Immediately", the app locks at the moment LOCK-12 describes.
- **LOCK-15** An unlock that completes after the app has already left the screen (the key
  derivation takes a second or two) counts its timeout from the moment the app left, not from
  the moment the unlock completed. With "Immediately" such a session is locked again before
  anything of it is shown.
- **LOCK-16** "Lock now" locks at once, without a confirmation. It is offered in the menu of the
  chat screen and in the security settings. Of the ways to lock, it leaves the least behind: a reply
  that is being written is stopped, and nothing is left alive behind the lock whatever the settings
  say (LEASE-08). It never waits for the model's memory to be saved and never begins a save; a save
  that is under way is stopped before anything else of the closing (LOCK-17, steps 3 and 4), so that
  a save stuck on a storage that does not answer cannot make the lock wait. It needs nothing kept
  running for its closing, and asks for nothing (BG-16). A memory that an earlier save completed
  stays on disk and is used at the next unlock as far as it goes (STORE-31).
- **LOCK-17** What a lock does, in this order:
  1. The state changes and every unlocked screen is torn down within the same call, not at the
     next frame, so that nothing of a chat or a setting stays referenced by the interface. The
     state of every screen (input text, open dialogs, which message was being edited) is
     dropped.
  2. Changes that were waiting to be written are sent to the disk without further delay.
  3. Away from the interface thread: for "Lock now" and a reset, a save of the model's memory
     that is under way is stopped first (as in step 4). Then a reply that is being written is
     stopped and kept as a stopped message (MSG-07); a model load that is under way is
     abandoned, and so is a restore of the model's memory (STORE-31), whose saved memory stays.
     The lock waits at most 10 seconds for the engine to let go.
  4. The model's memory (STORE-28). For an unattended closing (a lock by itself, and the end of
     a lease, while something keeps the process running and awake out of sight, BG-16), a save
     that is under way is waited for, or one is begun (with the lock's own rules, ENG-38) when
     the memory on disk is not already the memory in the engine; then whatever is still saving
     is stopped. All of this takes at most 10 seconds. For an immediate closing ("Lock now", a
     reset, and a lock by itself or the end of a lease with nothing keeping the process awake)
     nothing is waited for and nothing begun, and a save that is under way is stopped at once.
     When what keeps the process awake ends during an unattended closing, the closing is told
     so at that moment: a save that is under way is stopped then and there (both ways, as at
     the bound), nothing more is begun, and the rest of the closing goes on as an immediate one.
     It is asked again when an unattended closing begins, so that one which ended while the
     closing waited for an earlier one makes it immediate. A memory that a save completed
     before stays on disk either way. Nothing is saved with SECSET-15 off, or below Android 12
     (STORE-30).
  5. The engine forgets the conversation and keeps what was saved of it (ENG-21); the model
     itself stays loaded. This too is waited for at most 10 seconds; if forgetting fails, the
     model is unloaded instead.
  6. The writer accepts nothing more and is given at most 10 seconds to finish what it was
     handed.
  7. The data key is overwritten with zeros, whatever became of the steps before. From then on
     every use of the session's cipher fails, and a save of step 4 that was stopped can seal
     nothing more.
  8. With fingerprint unlock on, the period of BIO-18 starts again from the moment the lock
     was due, and that is stored. For "Lock now" that is the moment of step 1. For a lock by
     itself it is the moment the app left the screen plus the timeout in force, or the moment
     of step 1 if that is earlier: a lock that runs late, because its timer could not run while
     the process was frozen or the device slept (LOCK-13), counts as having happened when it
     was due, whether it is made up for when the app comes back or by the timer itself running
     late. It is stored after step 7, so it never keeps the key in memory, and before the
     process can end (END-01): the process is not ended while the lock's own work is still
     running. When steps 3 to 7 are put off (LEASE-01), this step is not: it is taken at the
     lock, and again when the lease ends, after its own step 7. The end of a lease counts at
     the latest at the end of its 10 minutes, and at the latest 10 minutes after the lock that
     began it was due, however late it is noticed.

  Steps 3 to 7 therefore take at most four waits of 10 seconds each for an unattended closing,
  and at most three for an immediate one, which skips the wait of step 4. These waits are
  counted on clocks that stand still while the device sleeps, which is why the wait of step 4,
  the one an unattended closing adds, happens only while the process is kept awake (BG-16), and
  ends the moment it is no longer kept awake. With "Immediately" the closing first asks whether
  an unattended closing would keep anything at all (SECSET-15 on and the platform able to keep
  a memory, a model loaded, a conversation held whose text may be saved now, and that memory
  not already on disk as the engine holds it, or a save of it under way); if not, it is
  immediate at once, and no keep-alive is asked for. If so, it waits, for at most 5 seconds,
  to hear whether that keep-alive could be started, and is immediate if it could not. That
  wait, and the three waits of an immediate closing, are not themselves covered by a
  keep-alive: each is bounded, but one that the device sleeps through ends only when it wakes,
  with the key in memory until then. Normally each is a fraction of a second. They begin once a passphrase check that is running at that moment
  has returned (the two never overlap). LEASE-01 is the one case in which steps 3 to 7 are put
  off.
- **LOCK-18** A write that the storage does not complete within its time is not waited for, so
  that it cannot keep the key in memory. Its bytes were encrypted before the key went, so it may
  still reach the disk later. Until it has, an unlock that follows may already be writing the
  same file, and the late write can then replace the newer content; the stores cannot tell the
  two apart. Only a reset waits for such a write (RESET-07). The same holds for a save of the
  model's memory that was stopped at step 4: a chunk sealed before the key went may still be
  written by the save's own thread, which then removes its temporary file; nothing of it is
  ever kept (STORE-26), and the process does not end before that thread has returned (END-01).
- **LOCK-19** A session that fails to close still loses its key.
- **LOCK-20** Closing the app's last screen for good (leaving with the back action) drops the
  state of the screens but does not lock: the session stays until the time of LOCK-11 is up.
- **LOCK-21** The lock screen, like every screen on which the app is not unlocked, can never be
  captured in a screenshot or a recording (PRIV-03).
- **LOCK-22** Every time the lock starts and finds a passphrase set up (the start of the
  process, "Try again", the start after a reset), it stores the trusted time (CHAT-24) and then
  deletes what has expired without the key (STORE-22), before a passphrase can be checked: both
  are the lock's own work, which an unlock waits for, so the deletion can never run beside an
  unlock. While a session is alive, being finished behind the lock (LEASE-01) or still closing
  (LOCK-18), nothing is deleted and only the trusted time is stored: the files are that
  session's, and its own expiry covers them. Every unlock and every lock (step 8 of LOCK-17,
  and the end of a lease) store the trusted time as well, and every unlock writes the readable
  copy of the limit of SECSET-13 in the lock configuration again from the setting itself. The
  background maintenance job (BG-12) runs this same clean-up through the lock; it never runs
  it beside the lock's own work.

## 4. The passphrase (PASS)

**Source:** `security/Passphrase.kt`, `security/LockManager.kt`, `security/LockConfig.kt`
(`Backoff`), `lock/PassphraseDialogs.kt`, `lock/SecuritySettings.kt`, `ui/SecureInput.kt`; tests
`security/EnvelopeTest.kt`, `security/LockManagerTest.kt`, `security/LockHardeningTest.kt`,
`lock/SecurityViewModelTest.kt`.

- **PASS-01** A passphrase has at least 10 and at most 1,024 characters and does not consist of
  digits only. A PIN is therefore refused. There is no other rule: no required kinds of
  character, no strength meter, no list of forbidden words, no expiry and no history.
- **PASS-02** Characters are counted as Unicode code points of the text after normalisation
  (PASS-03). "Digits only" means that every character is a decimal digit, of any script.
- **PASS-03** Every passphrase is brought into Unicode Normalisation Form C before it is
  counted, before two entries are compared and before a key is derived from it. The same
  passphrase therefore passes, fails and unlocks alike whichever keyboard composed it (an
  accented letter typed as one code point or as a letter and a combining accent). The key is
  derived from the UTF-8 bytes of that form. This encoding is permanent (FMT-04).
- **PASS-04** Input entered to unlock or to confirm is refused before any check, and without
  counting an attempt, when it is empty or longer than 1,024 characters. The screens do not
  submit an empty field, and an empty entry that reached the lock anyway is ignored without a
  message; a longer one is answered as LOCK-07 says.
- **PASS-05** Every check that is made counts as an attempt before it is checked: the count and
  its time are written to the disk first, and only then is the key derived. Ending the app in
  the middle of a check therefore does not avoid the count. The right passphrase sets the count
  back to zero.
- **PASS-06** Wrong passphrases are slowed down. The count is of attempts since the last
  success:

  | Wrong attempts in a row | Wait before the next attempt |
  | --- | --- |
  | 1 to 4 | none |
  | 5 | 30 seconds |
  | 6 | 1 minute |
  | 7 | 2 minutes |
  | 8 | 4 minutes |
  | 9 | 8 minutes |
  | 10 | 16 minutes |
  | 11 | 32 minutes |
  | 12 and every one after | 1 hour |

- **PASS-07** While a wait is in force, an attempt is refused without being checked and without
  being counted.
- **PASS-08** The wait is timed on the device clock and on nothing else.
  - Within one start of the device it ends exactly one delay after the failure, asleep or awake.
  - If the device was restarted during a wait, the full delay starts again from the first time
    the app looks at it after the restart, and that new start is stored.
  - The date and time are recorded with a failure but never consulted. Setting them forward does
    not end a wait, and setting them back does not prolong one: from whatever moment the app
    looks, a wait never lasts longer than one full delay.
- **PASS-09** There is one count. Wrong passphrases entered in the security settings (PASS-16,
  BIO-03) count exactly like those on the lock screen, the count survives a restart of the app
  and of the device, and a successful fingerprint unlock ends it as the right passphrase does
  (BIO-09).
- **PASS-10** There is no deletion of data after any number of wrong attempts.
- **PASS-11** Deriving a key from a passphrase is meant to take a second or two of one processor
  core. Whenever one is derived (set-up, an unlock, a confirmation in Settings, a change of
  passphrase) a reply that is being written stands aside for exactly that long and then goes
  on unharmed (ENG-22), so that the wait at a passphrase prompt is the same whether or not a
  model is busy.
- **PASS-12** A correct passphrase entry yields a proof that stays valid for 2 minutes. Changing
  the passphrase and turning fingerprint unlock on or off each need a valid proof. A fingerprint
  unlock never yields one, so a fingerprint alone can neither change the passphrase nor change
  how the app is unlocked.
- **PASS-13** A passphrase field, wherever it appears:
  - shows a bullet for every character from the moment it is typed, never the last character
    typed, and has no way to reveal what was typed;
  - asks for the password keyboard, without auto-correction, and asks the keyboard not to learn
    from it (PRIV-10);
  - is kept from autofill (PRIV-11);
  - gives accessibility services one bullet for each character in place of the text, so a screen
    reader still announces a password field and how much is in it, and nothing else can read the
    passphrase out of the field (A11Y-09);
  - is only ever shown where the screen cannot be captured (PRIV-03, PRIV-04);
  - never has its content saved by the platform (APP-14).
- **PASS-14** A passphrase is taken out of its field as an array of characters, never as a
  string, and the field is emptied in the same step. The array and the keys derived from it are
  overwritten after use (MEM-06 says what cannot be overwritten).
- **PASS-15** "Change passphrase" in the security settings is a sequence of two dialogs.
  1. "Enter your passphrase": the line "Enter your current passphrase.", a field "Passphrase",
     and the buttons "Continue" and "Cancel". While it is checked: "Checking the passphrase…".
  2. "New passphrase": the line "Use at least 10 characters, and not only digits. A forgotten
     passphrase cannot be recovered.", the fields "New passphrase" and "Repeat the passphrase",
     and the buttons "Save" and "Cancel". While it is stored: "Deriving the key from your
     passphrase…".

  The new passphrase is checked as in SETUP-03, with the message under the second field. On
  success the dialog closes and the security section says, once: "The passphrase was changed."
- **PASS-16** Messages of the confirmation dialog (also used by BIO-03 and BIO-06), shown under
  its field: "Wrong passphrase."; the too-long message of PASS-04; and, when the key store or the
  storage failed, "That did not work: the phone's key store or storage reported an error." A
  wait after wrong attempts (PASS-06) is shown below the field exactly as on the lock screen
  (LOCK-07): "Too many wrong attempts. Try again in {time}.", counting down from the same value
  the lock screen counts down, whichever of the two screens the attempts were made on, with
  "Continue" disabled until it reaches zero.
- **PASS-17** If more than 2 minutes pass between confirming the current passphrase and saving
  the new one, nothing is changed, the dialog closes and the section says: "Too much time has
  passed. Enter your passphrase again."
- **PASS-18** What a change does: the same data key is wrapped again under the new passphrase
  and a new hardware binding key (KEY-03); the stored data is not encrypted anew. The old
  binding key is deleted only once the new configuration is durable on disk, so a stop at any
  point, a power loss included, leaves either the old or the new passphrase working, never
  neither. Once the old key is gone, an older copy of the configuration, with the older
  passphrase, no longer opens anything.
- **PASS-19** A change is refused, with nothing altered, if the app locked in the meantime.
- **PASS-20** The dialogs in which a passphrase is typed cannot be dismissed while their check
  is running, and can never be captured (PRIV-04).

## 5. Fingerprint unlock (BIO)

**Source:** `security/AppLock.kt`, `security/LockManager.kt`, `security/AndroidKeyVault.kt`,
`security/LockConfig.kt` (`FingerprintPeriod`), `MainActivity.kt` (the prompt),
`lock/LockScreens.kt`, `lock/SecuritySettings.kt`, `ProsePlowApp.kt` (availability, the count
of the device's starts); tests `security/AppLockTest.kt`, `security/LockHardeningTest.kt`,
`security/LockManagerTest.kt`, `security/FingerprintPeriodTest.kt`.

- **BIO-01** Unlocking by fingerprint is optional and off until the user turns it on. It only
  ever accepts the platform's strongest class of biometrics, and it can never fall back to the
  device's PIN, pattern or password. The interface says "fingerprint" throughout, although any
  biometric of that class qualifies.
  - **On Android:** `BiometricPrompt` with a `CryptoObject`, `BIOMETRIC_STRONG` (Class 3) only,
    and a negative button, which is what rules out the device credential. The key is an
    AES-256-GCM key in the Android Keystore that needs a biometric authentication for every
    single use (`setUserAuthenticationParameters(0, AUTH_BIOMETRIC_STRONG)`; on Android 9 and 10
    the older equivalent) and is invalidated when biometrics are enrolled or all removed.
  - **Parity note:** the properties to preserve are that the key which opens the data by
    biometric lives in hardware, can only be used after a biometric match made for that one use,
    becomes unusable when the set of enrolled biometrics changes, and has no route through the
    device passcode.
- **BIO-02** Directly after the passphrase has been created, if a strong biometric is available,
  a dialog offers it: title "Also unlock with fingerprint?"; text "Your fingerprint can unlock
  the app instead of the passphrase. The passphrase always works too, and is still needed after
  the fingerprints on this phone change."; buttons "Use fingerprint" and "Not now". Dismissing
  the dialog is "Not now". Accepting uses the proof of the passphrase that was just created
  (PASS-12), so the passphrase is not asked for again.
- **BIO-03** Turning it on in the security settings asks for the passphrase first (the dialog of
  PASS-15, step 1, with the line "Enter your passphrase to turn on fingerprint unlock."), then
  shows the system's biometric prompt with the title "Turn on fingerprint unlock", the subtitle
  "Confirm with your fingerprint" and the way out "Cancel".
- **BIO-04** After the prompt: on success the app says "Fingerprint unlock is on."; on a failure
  it says "Fingerprint unlock was not turned on."; when the user cancelled the prompt it says
  nothing.
- **BIO-05** What turning it on does: a new hardware key is made, the prompt authorises one use
  of it, and that use wraps the data key; the wrap is stored in the lock configuration (FMT-05,
  FMT-06). A fingerprint unlock that was already set up keeps working until the new one is
  stored, and its key is deleted only after that; cancelling leaves the earlier one untouched.
- **BIO-06** Turning it off asks for the passphrase (with the line "Enter your passphrase to
  turn off fingerprint unlock."), removes the wrap and deletes the hardware key.
- **BIO-07** On the lock screen the biometric prompt appears by itself once for every lock, as
  soon as the lock screen is in front, unless the time of BIO-18 has run out. Its title is "Unlock Prose Plow" and its way out is "Use
  passphrase". A match unlocks without a further confirmation step. If the prompt could not be
  shown, it is tried again the next time the lock screen comes to the front.
- **BIO-08** "Use fingerprint" on the lock screen shows the prompt again. It is disabled while
  the prompt is showing and while a passphrase is being checked, and it is not there while the
  time of BIO-18 has run out.
- **BIO-09** A fingerprint unlock opens the same data key as the passphrase and ends a streak of
  wrong passphrases exactly as the right passphrase does: the count goes back to zero and no
  wait is left. It also starts the period of BIO-18 again. If that cannot be stored, the app is
  not unlocked and the failure is shown.
- **BIO-10** "Use passphrase", or cancelling the prompt, leaves the lock screen as it was and
  says nothing.
- **BIO-11** When a fingerprint unlock does not succeed, the app says one of these, once:
  - too many attempts, as the platform counts them (temporarily or until the device is unlocked
    again): "Too many fingerprint attempts. Use your passphrase.";
  - no biometric is enrolled any more: fingerprint unlock is removed, and "Fingerprint unlock
    was turned off because no fingerprint is enrolled any more. Use your passphrase.";
  - the hardware is missing or busy, or the platform demands a security update: "Fingerprint
    unlock is not available right now. Use your passphrase; fingerprint unlock stays on.";
  - the stored wrap does not open with its own, authorised key: fingerprint unlock is removed,
    and "Fingerprint unlock did not work and was turned off. Use your passphrase.";
  - any other failure after a match: the "not available right now" message; fingerprint unlock
    stays on.
- **BIO-12** When the platform has invalidated the key (a biometric was enrolled, all were
  removed, or the device's secure lock screen was removed), fingerprint unlock is removed
  quietly: no message, the "Use fingerprint" button is gone, and the passphrase is needed. After
  the next unlock by passphrase, if a strong biometric is available, a dialog offers to set it
  up again: title "Turn fingerprint unlock on again?"; text "Fingerprint unlock was turned off
  because the fingerprints on this phone changed, or its key became unusable. Your passphrase
  still works."; buttons "Turn on" and "Not now". "Not now" ends the offer; it is made again
  only after another invalidation (or if declining could not be stored).
- **BIO-13** Only "no strong biometric enrolled" removes fingerprint unlock on the strength of
  what the platform reports about availability. This is looked at when the app starts locked and
  before every prompt. Every other reason for being unavailable (no or busy hardware, a required
  security update, an unknown state) keeps it, and the passphrase is used meanwhile.
- **BIO-14** The wait of PASS-06 does not apply to fingerprint attempts: those are limited by
  the platform. A fingerprint unlock works while a passphrase wait is in force.
- **BIO-15** The switch in the security settings can be used when a strong biometric is
  available or fingerprint unlock is already on; otherwise it is disabled and says "No strong
  fingerprint (or other Class 3 biometric) is set up on this phone." Availability is asked again
  every time the settings come back to the front, so enrolling a fingerprint in the system's
  settings and returning enables the switch.
- **BIO-16** An enrolment whose prompt is answered after the app has locked wraps nothing. A
  lock, and closing the app's last screen while the prompt shows, cancel a pending enrolment and
  delete the key that was made for it. The lock also gives up waiting for that prompt's result,
  so that it cannot keep the locked process alive (END-01); a result that arrives after that is
  ignored and shows no message.
- **BIO-17** A prompt that is showing during a rotation still reports its result. A prompt that
  disappeared without a result is noticed when the app comes back to the front, and "Use
  fingerprint" is enabled again. An unlock prompt still waiting for its result when nothing of
  the app is on screen any more, or on its way there, is given up, so that it cannot keep the
  locked process alive (END-01); a result that arrives after that is ignored.
- **BIO-18** Fingerprint unlock has a time limit, chosen in the security settings (SECSET-12):
  15 minutes, 1 hour (the default), 8 hours or 24 hours; there is no choice without a limit.
  The fingerprint opens the app only while both hold: the device has not been restarted since
  the period last started, and less than the chosen time has passed since then on the device
  clock. Exactly at the end the period has run out. The period starts again at every successful
  unlock, by passphrase (the first, at set-up, included) or by fingerprint, and at every lock
  (LOCK-17, step 8): the timeout, "Lock now", and the end of a lease (LEASE-01). A lock starts
  it at the moment the lock was due, never later: a lock that could only be made up for hours
  later (the device was asleep, the process frozen) does not count as recent use. A correct
  passphrase entered in the security settings starts it too. Otherwise only the passphrase
  opens the app; a correct one starts a new period, and the fingerprint works again.
  - Every case that cannot be decided counts as run out: no start recorded, a count of the
    device's starts that cannot be read, a device clock below the recorded start. After a
    restart the period has run out whatever the device clock shows; unlike the wait of PASS-06,
    nothing is measured against the new clock.
  - The date and time are never consulted.
  - Running out deletes nothing: the hardware key and the wrap stay, fingerprint unlock stays
    on, and it is not marked as invalidated (BIO-12). The limit is a check the app makes when it
    is opened, which is why deleting the key would add nothing against someone who can get past
    that check, and would mean setting fingerprint unlock up again each time.
  - **On Android:** the device clock is `SystemClock.elapsedRealtime()`, and the count of the
    device's starts is `Settings.Global.BOOT_COUNT` (readable without a permission from Android
    7). A start is stored as both values together (FMT-06).
  - **Parity note:** what has to be preserved is that a restart of the device, and the chosen
    time since the last unlock or lock, each end the period on their own, measured on nothing a
    holder of the device can set; where the platform has no count of starts, something that
    tells one start of the device from the next has to stand in for it.
- **BIO-19** While fingerprint unlock is on and its time has run out, the lock screen shows no
  prompt by itself and no "Use fingerprint", and says under the field, in the colour for
  secondary text: "Enter your passphrase this time: the phone was restarted, or the time set
  for fingerprint unlock is up. After that, your fingerprint works again." The time is looked
  at whenever the lock state is read; should it run out while the lock screen is in front, the
  automatic prompt is still not shown, because the fingerprint is refused before a prompt is
  asked for (BIO-20), and the line appears then.
- **BIO-20** The time is checked again at the moment the fingerprint is used. A prompt that
  was showing while the time ran out opens nothing when a finger is then accepted: nothing is
  decrypted, nothing is said to be wrong, fingerprint unlock stays on and is not offered again,
  and the lock screen shows the line of BIO-19.
- **BIO-21** A lock configuration written before the time limit existed has the default time
  (1 hour) and no start of a period: after that update, the passphrase is needed once before
  the fingerprint works again.

## 6. Finishing an answer behind the lock (LEASE)

**Source:** `security/AppLock.kt` (`endSession`, `startLease`, `openOrReattach`),
`security/UnlockedSession.kt`, `AppSession.kt`, `chat/ChatController.kt` (`finishOnly`,
`resume`), `lock/LockScreens.kt` (`AnswerBehindTheLock`); tests `security/AppLockTest.kt`,
`AppSessionTest.kt`.

- **LEASE-01** When the app locks by itself (LOCK-11 to LOCK-15) while an answer is being
  written, and "Finish the answer after locking" is on (the default, SECSET-05), the screen
  locks exactly as always: every unlocked screen is torn down and the lock screen is all there
  is to see or capture. Behind it the unlocked session is left alive, data key included, until
  that one answer is finished. "Being written" includes an answer that is still waiting for its
  model to load. This happens only while the keep-alive of BG-01 is really running at the moment
  of locking, as the platform says at that moment: if the platform refused it or did not grant
  it (BG-03), if it has not started yet, if the platform no longer has it running, or if the user
  has restricted the app's background use, nothing would keep the process awake to end the
  session on time, and the lock is as LEASE-09 describes.
  - **On Android:** the foreground service must be in the foreground according to the system's
    own record of it (`ActivityManager.getRunningServices`, which returns the app's own
    services), and `ActivityManager.isBackgroundRestricted` must be false. A restricted app's
    service is taken out of the foreground as the app leaves the screen, without being told.
- **LEASE-02** A session left alive in this way starts nothing new: no further reply, and no
  model load that is not for the answer under way, whoever asks. That answer goes on, the
  loading of its model included, and is saved as it goes.
- **LEASE-03** The session ends when the answer has ended, in whichever way, 10 minutes after
  the moment of locking, or the moment the keep-alive of BG-01 ends on the way (the platform
  stopped it, or took it out of the foreground), whichever comes first. At the limit, and when
  the keep-alive is lost, an answer that is still being written is stopped and kept as a
  stopped message. Then the session is closed in the order of
  LOCK-17 (steps 3 to 7), and the key is overwritten. The model's memory of the conversation is
  saved on the way (step 4) only while the keep-alive still runs at that moment; when the lease
  ends because the keep-alive was lost, or it no longer runs, the closing is immediate and
  saves nothing, since nothing would keep the device awake during the save. A keep-alive lost
  during that save stops it at once (LOCK-17, step 4). The key is
  therefore in memory for at most 10 minutes and then the closing, which is bounded by four
  waits of up to 10 seconds each (LOCK-17); when the closing is immediate ("Lock now", or no
  keep-alive), by three.
- **LEASE-04** The limit is counted on the device clock. Because a timer can be late, the
  deadline itself is checked when the app comes to the front and before a session is handed back
  (LEASE-05); a session whose time is up is ended, not resumed.
- **LEASE-05** Unlocking during that time is a complete unlock. The passphrase goes through the
  whole key derivation and the hardware key, or the fingerprint through its prompt and its key,
  with the same count of attempts and the same waits as from a cold lock; that a key happens to
  be in memory shortens nothing. Only a success, and only if the key it produced equals the key
  of the session behind the lock (compared in constant time), puts that same session back on
  screen, so the answer is neither lost nor begun again. The second copy of the key is
  destroyed. A key that does not match ends the session behind the lock and opens a new one.
- **LEASE-06** A wrong passphrase during that time is counted and slowed down as always and
  changes nothing about the answer under way.
- **LEASE-07** The 10 minutes go on counting while the answer stands aside for a passphrase
  check (PASS-11).
- **LEASE-08** "Lock now" never leaves a session alive, and it ends one that is being finished:
  the answer is stopped and the key overwritten at once, whatever the setting. A reset ends it
  too (RESET-07), and so does "Stop the answer" on the lock screen (LEASE-14).
- **LEASE-09** With the setting off, with no answer being written, without a running keep-alive,
  or with the app's background use restricted (LEASE-01), the app's own lock stops whatever is
  running and overwrites the key at once, as LOCK-17 describes.
- **LEASE-10** While a session is alive behind the lock its key cannot be wrapped anew: changing
  the passphrase and setting up fingerprint unlock need a session that is on screen.
- **LEASE-11** When the answer is finished behind the lock, it is saved, the model's memory of
  the conversation with the finished answer is saved (STORE-28) unless SECSET-15 is off, the
  engine forgets the conversation and keeps that memory, the key is overwritten, the notification of BG-06 says that an answer is ready,
  and the process ends (END-01). What keeps the process running in the background (BG-01) is
  held until the key has been overwritten, never released before.
- **LEASE-12** The price is stated to the user (SECSET-05) and is part of the security model
  (THREAT-09): until the session ends, for at most 10 minutes and then the closing of LEASE-03
  (at most four waits of 10 seconds each), the data key and the conversation are in memory as
  if the app were unlocked, although nothing on the screen gives access to them.
  - **Parity note:** the feature needs the process to keep computing for up to 10 minutes while
    the app is out of sight or the screen is off. A platform that suspends background apps
    sooner cannot provide it as it is. What must hold in any case: the screen locks at once; the
    key is not kept longer than the stated limit; a session is left alive only while something
    really keeps the process running to end it on time; unlocking is never shortened; and "Lock
    now" always wins.
- **LEASE-13** The 10 minutes count whatever the model is doing. Reading a conversation again is
  part of the answer (ENG-34), so an answer in a conversation that takes longer than that to read is
  stopped at the limit, possibly before it has written a word, and has to be asked for with the app
  open. The text of MSET-19 says so to the user. A conversation whose saved memory (STORE-28) could
  be read back after the unlock is not read again: only what is new since is read.
- **LEASE-14** For as long as a session is being finished behind the lock, the lock screen
  (LOCK-04) shows the line "An answer is being finished behind the lock." and an outlined
  button "Stop the answer". The button ends it at once, as "Lock now" does (LEASE-08), but is
  closed as every other end of a lease is: the answer written so far is kept as a stopped
  message, the session is closed and its key overwritten (LOCK-17, steps 3 to 7, and step 8),
  and, unlike "Lock now", it saves the model's memory on the way (step 4) while the keep-alive
  runs (LEASE-03). It asks for no passphrase, because stopping
  only ever takes away what an attacker could otherwise wait for. Line and button go when the
  session is no longer being finished, however that came about. The lock screen learns that a
  session is being finished from the lock's own state, never from the session; the button does
  nothing when none is, and never locks an app that was unlocked meanwhile.

## 7. The end of the process (END)

**Source:** `security/AppLock.kt` (`considerEndingProcess`), `ProcessEnd.kt`; tests
`security/AppLockTest.kt`, `ProcessEndTest.kt`, `SourceRulesTest.kt`.

- **END-01** Whenever all of the following hold, the app ends its own process:
  - no screen of the app is shown, and none is on its way to being shown;
  - no session is open, being finished behind the lock, or still closing. A session only counts
    as closed once its last write has returned, the last write of a save of the model's memory
    (STORE-28) included, so nothing is lost and no file is touched afterwards;
  - no passphrase or fingerprint check, set-up or other work of the lock is running;
  - no run of the background maintenance job holds the process (BG-14). A run that has finished
    holds it until the platform has been told so, and is looked at again only after that;
  - the app is locked. The terms flow, the set-up screen and the two failure screens count as
    locked only if a session was open earlier in the same process, which is the case after a
    reset; the terms flow also counts as locked once "I do not agree" was pressed in it
    (TERMS-09).
- **END-02** The conditions are looked at when the app leaves the screen, when a screen of the
  app is destroyed (one that was on its way to being shown may have been all that held the
  process; a rotation is not leaving the screen), and after every piece of the lock's own work,
  the end of a session behind the lock included (LEASE-03).
- **END-03** What follows from END-01:
  - after the app has locked in the background and its session is closed, the process ends;
    what kept it running until then (BG-16) is let go at that moment, never before the key has
    been overwritten. A lock by itself first saves the model's memory (LOCK-17, step 4) while
    that keep-alive runs, so the process lives up to 10 seconds longer, and a save that was
    stopped at that bound keeps it alive until its writing thread has returned;
  - leaving the lock screen without unlocking ends the process;
  - leaving the first-run set-up screen does not (nothing was ever decrypted in that process),
    and neither does leaving the terms flow without answering, so that its place is kept
    (TERMS-13);
  - leaving the app with "I do not agree" does;
  - the app stays in the list of recent apps, and opening it is a fresh start at the lock
    screen;
  - the model is loaded again at the next unlock;
  - a running screenshot allowance ends with the process (PRIV-06).
- **END-04** The process is never ended while a screen of the app is visible, while an answer is
  being finished behind the lock, before the files are written, or while a write to failing
  storage has not returned.
- **END-05** The reason: a lock overwrites the key, but copies of a conversation remain in
  memory that nothing can overwrite (MEM-04, MEM-05). The end of the process is the only thing
  that releases all of them.
- **END-06** Ending the process loses nothing: by END-01 every write has returned before it
  happens. What keeps the process alive in the background (BG-01) is stopped first.
  - **On Android:** the keep-alive service is stopped and the process is killed
    (`Process.killProcess`). It is killed rather than exited, because an exit runs the
    destructors of the native library, which is not written to be torn down while its threads
    are alive. The task stays in the recent apps. A process that runs instrumented tests never
    ends itself.
  - **Parity note:** a platform may not allow an app to end its own process, or may treat that
    as a crash. The property to preserve is that, once the app is locked and out of sight, no
    readable copy of a conversation remains in its memory. Where the process cannot be ended,
    that property needs another answer, and MEM-04 and MEM-05 list what such an answer has to
    reach.

## 8. Failure screens and reset (RESET)

**Source:** `lock/LockScreens.kt`, `lock/ResetDialog.kt`, `security/AppLock.kt` (`reset`,
`retry`), `security/LockManager.kt` (`start`, `reset`), `security/AppFiles.kt` (`DataReset`);
tests `security/AppLockTest.kt`, `security/AppFilesTest.kt`, `security/LockManagerTest.kt`.

- **RESET-01** There is no recovery of a forgotten passphrase: no recovery key, no reset link,
  no second way in. The only way on is to delete everything.
- **RESET-02** The "cannot be unlocked" screen shows the title "The app's data cannot be
  unlocked", one of three reasons, the line "There is no recovery key. To use the app again,
  reset its data. Try again first if you think the problem is temporary.", and the actions "Try
  again" and "Reset app data". The reasons:
  - the lock configuration exists but cannot be read, is of an unknown version or holds a value
    out of range (FMT-06): "The lock configuration is damaged, so the key that encrypts the
    app's data cannot be recovered.";
  - encrypted files exist but there is no lock configuration: "Encrypted data exists, but its
    lock configuration is gone, so it cannot be decrypted.";
  - the hardware key the configuration names is missing or unusable: "A key in the phone's
    secure key store that the app's data depends on is gone or unusable (for example after the
    key store was cleared)."

  While that key is missing nothing is deleted: the configuration may be an old or foreign copy,
  and the keys of the real one must survive it.
- **RESET-03** The "could not be opened" screen is for failures in which nothing is known to be
  lost: the files or the key store could not be looked at when the app started, or the stored
  data could not be read after an unlock. It shows the title "Couldn't open the app's data", the
  line "Nothing has been deleted. Try again; if it keeps failing, resetting the app's data is
  the only other way on.", the line "Technical detail: {detail}", and the actions "Try again"
  and "Reset app data". A start that cannot look at the files is this failure, never a first
  run.
- **RESET-04** "Try again" on either screen reads the stored configuration afresh, as a start of
  the app does.
- **RESET-05** "Reset app data" is offered on the lock screen (the way on for a forgotten
  passphrase), on both failure screens and at the end of the security settings, where the line
  under it says: "Deletes every chat and setting and your passphrase, then starts again with
  first-time set-up."
- **RESET-06** Every reset goes through one confirmation dialog: title "Reset app data?"; text
  "This deletes everything Prose Plow has stored on this phone: every chat, every setting, your
  passphrase and fingerprint unlock. There is no recovery key and no way to get the data back.
  The app then starts again with first-time set-up."; the line "Type delete to confirm."; a
  field labelled "Confirmation"; the buttons "Delete everything" and "Cancel". "Delete
  everything" is enabled only while the field holds the word `delete`, give or take capitals and
  blanks around it. The field takes one line, without auto-capitalisation and without
  auto-correction, and what was typed is not kept across a rotation. No passphrase is asked for,
  because this is also the way on when the passphrase is forgotten.
- **RESET-07** What a reset does, in this order:
  1. A running screenshot allowance ends.
  2. An unlocked session, and one that is being finished behind the lock, ends: the screens are
     torn down and the starting indicator shows.
  3. The session is closed and its key overwritten (LOCK-17), and then the reset waits, for as
     long as it takes, until nothing of any earlier session can touch a file any more, so that
     no late write can put a file back.
  4. Every hardware key of the app is deleted, also keys under a name this version does not
     know. From this moment nothing stored can be decrypted.
  5. Every file in the app's private files and cache directories is deleted, except the lock
     configuration.
  6. The lock configuration is deleted last.

  Each step is tried even if one before it failed.
- **RESET-08** After a reset the saved state of the screens is deleted and the app starts again
  as from a fresh launch. When everything was deleted, that is the terms flow and then
  first-time set-up (TERMS-14): an agreement to the terms is never carried over a reset, from
  whichever screen the reset was made.
- **RESET-09** When something could not be deleted, a dialog titled "The reset is not complete"
  lists what, with "OK" to close it:
  - keys: "Some of the app's keys could not be deleted from the phone's key store. The app tries
    again every time it starts." Set-up goes on regardless;
  - files: "Some of the app's files could not be deleted. Reset again to retry." If encrypted
    files are among those left, the app shows the "cannot be unlocked" screen and never offers
    set-up over them;
  - the configuration: "The lock configuration could not be deleted. Reset again to retry." It
    is left with nothing that opens it, and the app shows the "cannot be unlocked" screen.
- **RESET-10** An unlock that completes after a reset has begun is thrown away unseen.
- **RESET-11** A reset needs no passphrase, so anyone who holds the device can delete
  everything, though not read it (THREAT-17).

## 9. Keys and encryption (KEY)

**Source:** `security/Envelope.kt`, `security/KeyVault.kt`, `security/AndroidKeyVault.kt`,
`security/LockManager.kt`, `security/LockConfig.kt`, `security/Passphrase.kt`; tests
`security/EnvelopeTest.kt`, `security/LockManagerTest.kt`, `security/LockHardeningTest.kt`,
`security/DurabilityTest.kt`, `security/MandatoryLockTest.kt`. The exact forms are in section 25.

- **KEY-01** Everything the app stores about the user is encrypted with one 256-bit data key,
  with AES-256-GCM and a new random nonce for every write (for a sealed stream, every chunk;
  FMT-21). Each stored blob and each stream is bound to a purpose that names what it is (the
  settings, the list of chats, one chat by its id, the index of shared Markdown files, one shared
  Markdown file by its id, the model's saved memory of one chat), so a file that is renamed, or put
  in the place of another, does not decrypt (FMT-01, FMT-02).
- **KEY-02** The data key exists on disk only wrapped: always by a key derived from the
  passphrase and, when fingerprint unlock is on, a second time by a hardware key that needs a
  biometric match. There is no key that opens the data without the user.
- **KEY-03** The passphrase key is derived in two steps: the passphrase is stretched with
  PBKDF2-HMAC-SHA256 (600,000 iterations, a random 16-byte salt), and the result is put through
  an HMAC-SHA256 whose key (the "binding key") lives in the device's hardware key store, cannot
  be exported and needs no user authentication. Because of the second step a copy of the stored
  configuration cannot be attacked away from the device: every guess needs this device's key
  store. A new binding key is made for every new passphrase (FMT-04).
  - **On Android:** an HMAC-SHA256 key in the Android Keystore. StrongBox is not requested; the
    key lives in the trusted execution environment where the device has one.
  - **Parity note:** the property is a keyed function that only this device can compute and
    that cannot be extracted from it. Another platform's hardware key store may not offer an
    HMAC key; whatever stands in for it is a different construction and must be recorded under a
    different name in the configuration's `kdf` field (FMT-06).
- **KEY-04** PBKDF2-HMAC-SHA256 is implemented in the project's own code (`pp_pbkdf2_hmac_sha256`
  in C++ when the native library is loaded, with `Pbkdf2` over the platform's HMAC as fallback and
  in JVM unit tests), so that the passphrase is turned into bytes in an array the app overwrites
  afterwards, working state is zeroed before returning, and the result never depends on how a
  library converts characters. Both implementations are checked against published RFC test vectors
  and against the platform's own implementation. The iteration count is read from the
  configuration; a count below 600,000 or above 10,000,000 is refused as a damaged configuration,
  so nothing in the file can weaken the derivation or make it hang.
- **KEY-05** Hardware keys are never overwritten. A successor is made under the next generation
  number (a new name), the configuration that refers to it is written and made durable, and only
  then is the old key deleted. A stop at any point, a power loss included, leaves the stored
  configuration referring to a key that exists. Keys that nothing refers to are deleted at
  every start, once the configuration found there is itself durable; while the last write could
  not be made durable, both keys stay. Generation numbers are never reused, and running out of
  them (at 999,999,999) fails cleanly with nothing changed.
- **KEY-06** The data key is held as an array of bytes that is overwritten with zeros when the
  session ends. A key that has been destroyed refuses every further use: it never hands out its
  zeros, so nothing can be encrypted with an all-zero key and an all-zero key can never be
  wrapped as if it were the real one (this is checked before a passphrase change and before a
  biometric authorisation is spent).
- **KEY-07** Changing the passphrase does not change the data key (PASS-18). Only a reset
  replaces it.
- **KEY-08** The encryption proves what a blob is, not that it is the newest version of it. An
  older copy of the same file, put back by someone who can write the app's private storage,
  decrypts and is accepted without notice (THREAT-15).
- **KEY-09** The lock configuration is plain JSON, because it has to be read before the app is
  unlocked. It holds no secret in the clear. Every value in it is checked for range and form
  before anything is derived from it, and the app refuses to write a configuration it would
  refuse to read, so it cannot lock the user out by its own hand. Fields it does not know are
  ignored.

## 10. Storage (STORE)

**Source:** `AppSession.kt` (`DataLayout`), `security/AppFiles.kt`, `security/AtomicFiles.kt`,
`data/SealedFile.kt`, `data/SealedStreamFile.kt`, `data/CoalescingWriter.kt`,
`data/SessionStore.kt`, `data/MarkdownFileStore.kt`, `data/TrustedCertificateStore.kt`,
`data/SettingsStore.kt`,
`data/ExpiredFiles.kt`, `data/MemoryStore.kt`, `data/ModelMemoryFiles.kt`,
`files/MarkdownFilesScreen.kt`, `files/MarkdownFilesViewModel.kt`,
`settings/TrustedCertificatesScreen.kt`, `settings/TrustedCertificatesViewModel.kt`,
`core/.../core/tools/MarkdownTools.kt`, `core/.../core/tools/MarkdownTar.kt`,
`core/.../core/wikipedia/TrustedCertificates.kt`,
`chat/ChatController.kt` (`keepsSavedMemory`), `app/src/main/res/xml/data_extraction_rules.xml`;
tests in `app/src/test/java/us/theworkmans/proseplow/data/`, `files/MarkdownFilesViewModelTest.kt`,
`settings/WikipediaAndCertificatesViewModelTest.kt`,
`core/.../core/tools/MarkdownTarTest.kt`,
`core/.../core/wikipedia/WikipediaEndpointAndCertTest.kt`,
`security/AppFilesTest.kt`, `security/DurabilityTest.kt`.

- **STORE-01** Everything is kept in the app's private storage:

  | Path under the private files directory | Content | Form |
  | --- | --- | --- |
  | `sessions/<id>.enc` | One chat: its messages, its unsent draft, its model, its title and the failure of its last request, if any. The file's last-modified time is the date of its newest message (STORE-21) | Encrypted, purpose `session:<id>` |
  | `session-index.enc` | The list of chats (a summary of each) and which chat was on screen last | Encrypted, purpose `session-index` |
  | `notes/<id>.enc` | One shared Markdown file created in the Markdown files workspace or by a model's file tools (STORE-33, STORE-34): its virtual `.md` path, UTF-8 content and timestamps | Encrypted, purpose `note:<id>` |
  | `note-index.enc` | The index of shared Markdown files and empty folders (STORE-33, STORE-34) | Encrypted, purpose `note-index` |
  | `trusted-certs.enc` | User-trusted TLS leaf certificates pinned strictly to `host:port` (STORE-35) | Encrypted, purpose `trusted-certs` |
  | `settings.enc` | The system prompt of each model; the tools turned on for each model, the global Wikipedia MediaWiki endpoint, and the optional Wikipedia contact email and its history (MSET-23, MSET-24); the temperature, the longest reply and the size chosen for the context of each model (MSET-22); whether the question about notifications has been asked; and how long messages are kept (SECSET-13) | Encrypted, purpose `settings` |
  | `kept/*.enc` | Exact copies of files that could not be read completely, made before they were replaced (STORE-09) | Encrypted, as the original was |
  | `model-memory/<chat id>.enc` | The model's saved memory of one conversation, at most one such file (STORE-24), written as STORE-28 describes. The file's last-modified time is the date of the oldest message it was made from | A sealed stream (FMT-21) for the purpose `model-memory:<chat id>`, with the store's header (FMT-22) |
  | `security/lock.json` | The lock configuration (FMT-06), with readable copies of how long messages are kept and of SECSET-15, the trusted time (CHAT-24), and the version of the terms that were accepted with the date and time they were (TERMS-12) | Plain JSON without a secret in the clear |

  The model files are part of the installed app and are not encrypted: they are public files.
- **STORE-02** Every file that is encrypted with the data key has a name ending in `.enc` and
  lies under the private files directory, outside `security/`. That rule is how the lock knows
  that encrypted data exists (any such file, anywhere under that directory; links are not
  followed; `*.enc.tmp` files of unfinished writes do not count), and it covers stores that may
  be added later.
- **STORE-03** A chat's id is a random UUID. It names the chat's file, is part of what the
  encryption authenticates, and says nothing about order, number or content. Ids are accepted as
  file names only if they consist of 1 to 64 letters, digits, hyphens and underscores.
- **STORE-04** Chats, drafts, the list of chats, shared Markdown files, user-trusted TLS
  certificates and the settings are only ever written to the disk encrypted. Nothing of them
  reaches a log, a notification, the state the platform saves for the screens, or a backup.
- **STORE-05** A file is replaced atomically: the new content is written to `<name>.tmp`, that
  file is flushed to the disk, renamed over the old one, and the directory is flushed too. A
  stop at any point leaves either the old or the new content, never a mixture. The one
  exception is a sealed stream (FMT-21), the model's saved memory (STORE-24): it is written to
  `<name>.tmp` and renamed in the same way, but neither the file nor the directory is flushed,
  because flushing hundreds of megabytes takes seconds the app does not have when it leaves the
  screen. A power loss can then leave the old memory, none, or one with holes in it, which does
  not authenticate and is deleted (STORE-25); a memory is never the only copy of anything. Its
  deletion is flushed like every other.
- **STORE-06** A write counts as durable only once the directory has been flushed as well,
  because a rename that was never flushed can be undone by a power loss. Whatever must not
  happen before the new content is certain (deleting a hardware key that only the old content
  refers to) waits for that. Directories a write creates get their own names flushed as well.
- **STORE-07** All writing happens in the background, one file at a time. Every write says
  everything about its file, so a newer write for a file replaces one that has not started yet.
  A write is either urgent (it runs as soon as the writer is free) or lazy (it waits up to 1
  second for a newer one to replace it):
  - lazy: the text of a reply as it streams, a draft as it is typed, a setting as it is typed;
  - urgent: everything the user did (send, stop, edit, delete, switch model), the end or failure
    of a reply, a change of which chats exist or which is on screen, and the record that the
    question about notifications was asked.

  The stored chat therefore follows a streaming reply by at most a second.
- **STORE-08** When the app leaves the screen, and at a lock, everything lazy is written at
  once, because the process may not live to see the lock.
- **STORE-09** A file is never replaced while it holds something the app has not read
  completely. A file that would not decrypt, that decrypted to something only partly readable,
  that was written by a newer version, or that was never read, is first copied, byte for byte,
  into `kept/`. The copy's name ends in a digest of its bytes, so the same content is kept once
  however often the app starts with it. When the copy cannot be made, the write fails and the
  file stays as it was. Kept copies are not shown anywhere in the app; they go when their chat
  is deleted, when they expire by their own dates (STORE-22) and at a reset.
- **STORE-10** A chat file that cannot be read at all is never written to. It stays exactly as
  it is until the user deletes that chat (CHAT-16) or the date of its file is past the limit of
  SECSET-13 (STORE-22, STORE-23).
- **STORE-11** The list of chats is a convenience; the chat files are the truth. At every unlock
  the list is corrected by the files that are really there: an entry without a file is dropped
  (the chat was deleted); a file without an entry is adopted (its listing did not reach the
  disk) and read for its summary, or listed without a title if it cannot be read; a list that
  is missing or unreadable is rebuilt. To make that sound, a chat is always written to its own
  file before it is listed, and it is deleted by deleting its file.
- **STORE-12** Temporary files that interrupted writes left among the chats are removed at
  every unlock.
- **STORE-13** Deleting a chat deletes its file, what an interrupted write may have left beside
  it and every kept copy of it, and flushes the directories, so that a power loss cannot bring
  it back. No earlier version of a deleted chat stays behind.
- **STORE-14** A write that fails (a full disk, for one) does not stop the app. The chat screen
  says once, in its message bar, "Something could not be saved: {detail}" with the technical
  name of the failure; the other writes go on, and the next change of the same file is a new
  attempt.
- **STORE-15** Settings are stored as they change; there is no Save button and nothing to lose
  by leaving a screen. Without a settings file the defaults are in use and nothing is written
  until something changes.
- **STORE-16** A settings file that cannot be read never stops the app. A card titled "The
  settings could not be read completely" is shown on the chat screen and in Settings until "OK"
  is pressed, with one of:
  - the file could not be read at all: "The stored settings could not be read, so the defaults
    are in use. The old settings file has been kept.";
  - part of it could not be read, or a newer version wrote it: "Some of the stored settings
    could not be read and were left out. The old settings file has been kept."
- **STORE-17** A first start writes nothing but the lock configuration: no list of chats and no
  settings file exist until there is something to store.
- **STORE-18** If the stored data cannot be listed or read from the disk when a session is
  opened, the session does not open and the app shows the "could not be opened" screen
  (RESET-03) rather than an app that looks empty.
- **STORE-19** The app's data is in no backup: it is excluded from the platform's cloud backup
  and from device-to-device transfer. Uninstalling the app, resetting it or losing the device
  loses the chats.
  - **On Android:** `allowBackup="false"`, `fullBackupContent="false"`, and data extraction
    rules that exclude every domain from cloud backup and from device transfer.
- **STORE-20** Nothing in the storage layer is specific to chats: an encrypted file is a blob
  sealed with a namespaced purpose, written atomically and subject to the rule of STORE-09
  (TOOL-07). The storage layer can also write and read the second form of an encrypted file,
  the stream of FMT-21, which is as little specific to chats; the store of the model's saved
  memory (STORE-24) uses it.
- **STORE-21** Every time a chat is written, its file's last-modified time is set to the date of
  its newest message (CHAT-24). When that cannot be done, or no message has a date, the file
  keeps the time it was written, which is later: a deletion by the date (STORE-22) then comes
  later, never earlier. A kept copy (STORE-09) keeps the date of the file it was made from.
  Without the key, the dates are therefore all that shows when each chat last changed.
- **STORE-22** What expires without the key (LOCK-22), by the dates of the files alone and under
  the readable copy of the limit of SECSET-13:
  - a chat file whose date plus the limit lies in the past holds nothing that has not expired,
    and is deleted, with what an interrupted write left beside it and every kept copy of that
    chat, whatever the copies' own dates;
  - a kept copy of a chat, or of the list of chats, whose own date plus the limit lies in the
    past is deleted; kept copies of the settings hold no message and stay;
  - what interrupted writes of chats, of kept copies or of the list of chats left behind
    (`*.enc.tmp`) is deleted once its own date plus the limit lies in the past.
  - the model's saved memory (STORE-24) goes first, before anything of the chats: a memory
    whose date plus the limit lies in the past, or whose date cannot be read, is deleted; so is
    a memory whose chat file (`sessions/<same id>.enc`) is not there, one whose name is not that
    of a chat, and every temporary file of a save (`*.tmp` in its directory), whatever its date;
    and a chat deleted here has its memory deleted before the chat itself, whatever the
    memory's own date.

  It runs at every start of the lock, which includes every run of the background maintenance
  job (BG-12) while that is on. With "Never" nothing is deleted by its date. The rules of the
  saved memory that go by names (a temporary file, a memory without its chat, a name that is not
  a chat's) need no limit and no `lock.json`: they run with "Never" too, and when the readable
  copy names no choice; only the rule by date is then off. A file whose date cannot be read is
  left alone, except a saved memory, and so is a file among the chats whose name is not that of
  a chat. The directories are flushed after a deletion (STORE-13). The list of chats cannot be
  changed without the key: it names the deleted chats until the next unlock (STORE-23).
- **STORE-23** At every unlock, before any chat is shown and once the list has been corrected by
  the files (STORE-11), the expiry of CHAT-22 is applied to every stored chat whose entry in the
  list does not rule it out: an entry records the date of the chat's oldest message, and a chat
  whose oldest message is within the limit is not read. A chat left without messages is deleted
  with its kept copies; one that keeps some is written again with what remains and its title
  derived again. A chat that holds only a draft, or cannot be read, goes by its file's date as in
  STORE-22. A chat that could only be read in part is deleted only when its file's date is past
  the limit as well, since the messages that could not be read may be newer. A chat that was
  read and kept has the date of its oldest message recorded in its entry, so that later
  unlocks do not read it again until that date is past the limit. Entries of chats that were
  deleted while the app was locked are dropped without a word (unlike CHAT-12); a chat whose
  file is missing although its entry says it changed within the limit was not known to have
  expired, and stays listed, so that opening it says so (CHAT-12). A message stored without a
  date takes its file's date, and one dated in the future takes the present; both are stored
  so.

- **STORE-24** The model's saved memory: the working memory of the model for one conversation,
  kept so that the conversation need not be read again after a lock (ENG-38, ENG-39). It is a
  sealed stream (FMT-21) in `model-memory/<chat id>.enc`, sealed for the purpose
  `model-memory:<chat id>`, with the store's own header (FMT-22) at the start of its first
  chunk, so that the header is authenticated with it. At most one exists, the memory of the
  conversation the model last worked on: a new one replaces that of any other chat. It is never
  copied into `kept/` (STORE-09): a memory that does not pass its checks is deleted. Its
  directory follows STORE-02, so the lock counts a memory as encrypted data and never makes a
  new key over one, and a reset deletes it (RESET-07). The session writes it (STORE-28) and
  reads it back (STORE-31), on Android 12 and later only (STORE-30) and while SECSET-15 is on.
- **STORE-25** What makes a saved memory usable. Before the engine is told what is kept, and
  again when it is read back: its first chunk authenticates and begins with a header of the
  store's version; the build (the app's version code and the time its package was last installed
  or updated, so that every update of the app costs one reading of the conversation and no state
  of another llama.cpp is ever read), the model and the length of the model's packaged file are
  those of now; the chat's file exists; the chat as it is now begins with the very messages the
  memory was made from (the same first message, the same digest of their ids, dates and text;
  messages added since are allowed, and are read on top); a request of the chat to the
  memory's model would carry now the very text besides the messages that the memory was made
  with (the same digest of the system prompt and of any further system text, STORE-29), so that
  a memory made with a system prompt that has since been changed or cleared is deleted at this
  check even where its deletion at the moment of the change (STORE-27) did not happen; the date of the oldest of them, as the
  stream's header carries it and the chunk proves it, is within the limit of SECSET-13 at the
  trusted time (CHAT-24), and the file's own date is never what decides this; and the file's
  date is not later than that date, which would keep it from the clean-up of STORE-22. A memory
  that fails any of these, more than one memory file, or one whose name is not a chat's, is
  deleted. A failure to read the disk or the chats, or the key going, deletes nothing at that
  check. When a memory is read back, only chunks that have authenticated are handed on, its end
  is reported only once its last chunk has opened with nothing behind it and its length is the
  header's, and a chunk that does not authenticate, or a length that does not agree, deletes it.
  What says nothing against the memory deletes nothing, also in the middle of reading it back:
  the key going (a lock), or a read of the disk or of the chats that failed. The engine is then
  told that the store cannot tell now (ENG-39), and the memory stays for the next unlock.
- **STORE-26** Saving a memory. It is refused, and what was kept stays, for a conversation the
  session does not know or that has no messages, with a message without a usable date (none, or
  one later than the trusted time), whose oldest message has already passed the limit, for a
  model the build does not carry, and once the key has gone. It needs its stream's size free and
  a reserve beside it, the larger of 1 GiB and 5% of the volume: when there is room for that
  beside the memory kept now, the old memory stays until the new one has taken its name; when
  there is room only without it, the old one is deleted first; when there is not room even then,
  the old one is deleted and nothing is saved. The engine's thread seals each piece as a chunk
  where the native export left it, and a thread of the save writes the chunks out through a
  queue of 3, so the engine's thread never waits in a write to the disk; cancelling the save, and
  every reason the engine itself has to stop it (a request, forgetting, unloading or loading,
  its caller), let it go within one chunk, and a disk that does not answer holds only
  ciphertext. Every save writes to a temporary file of its own name
  (`<chat id>.enc.<16 random hexadecimal digits>.tmp`), so that the writing thread of an earlier
  session's save that finally gives up cannot remove a later save's file. The file is
  dated by the oldest message it was made from (the earlier of the date the chat's entry records
  and the messages' own); a memory whose date cannot be set, or does not hold, is not kept.
  Deleting wins over saving: every deletion counts up a number shared by the whole process, and
  the last step of a save checks that number and renames the file under the same lock, so a save
  that ends after a deletion keeps nothing. A save that is given up leaves no temporary file. The
  text of the messages is read only to make the digest of STORE-25, and the bytes it is read
  into are overwritten as soon as the digest has them.
- **STORE-27** A saved memory never outlives a message it was made from. Without the key, by
  STORE-22. At every unlock, before any chat is shown or any memory read back, the same rules by
  name and date run under the user's own limit. And wherever the stored messages of a chat are
  pruned (CHAT-22, STORE-23), edited, asked for again, retried or deleted, the chat's memory is
  deleted first and the chat is written afterwards, in the same write, so that a stop between
  the two leaves no memory rather than a memory of text that is gone; a newer write of the same
  chat that takes the place of that write before it runs carries the deletion over. A change
  that only adds (a new message or reply, an answer that is carried on, a draft, another model)
  keeps the memory. A memory that cannot be deleted then does not stop the change: STORE-25 and
  STORE-22 catch it before it could be used. The system prompt is part of the memory too (the
  memory holds the whole prompt the model read): when the system prompt of a model is changed
  or cleared (MSET-04), the saved memory is deleted at once, whichever chat and model it is of
  (which model it was made with is only known by opening it), and the conversation the model may
  hold is treated as changed (STORE-29). That deletion is the first line; the second is the
  binding of every memory to the system prompt it was made with (STORE-25), which refuses and
  deletes, at the next unlock, a memory whose deletion did not happen (it failed, or a restore
  that had begun before it read the memory back). That binding does not rely on the first line:
  a save writes the system prompt of the last request the model read of the conversation, not
  the one the settings hold at the moment of the save, so even a save that the treatment as
  changed failed to stop binds the memory to the prompt it really holds, and the next unlock
  refuses it. The other settings of a model (temperature,
  the longest reply, the size of the context) are not part of what the model read, and change
  nothing here.
- **STORE-28** When the model's memory is saved. Always of the conversation the model last
  worked on, as the engine's rules allow (ENG-38), and only while SECSET-15 is on and on
  Android 12 or later (STORE-30):
  - when the app leaves the screen for real (not for a rotation) while it is unlocked, no answer
    is being written and no answer is being finished behind the lock: a save of a model that has
    read enough that is new (ENG-38, more than 10 seconds of reading since the last save);
  - when an answer ends, however it ends, while the app is out of sight and still unlocked: the
    same save. Until that save has ended the answer counts as still being written, so the
    keep-alive that ran for it (BG-01) covers the save too;
  - when the session closes for a lock by itself or at the end of a lease, unattended because
    the keep-alive runs at that moment (LOCK-17, step 4; BG-16): a
    save that is under way is joined; then, unless that save left the memory on disk as it is in
    the engine, the lock's own save is begun, which saves whenever the memory is worth keeping
    at all. Both together take at most 10 seconds; then the save is stopped both ways (the
    engine's side at its next piece, and the store lets the engine's thread go within one chunk)
    and nothing of it is kept. A memory that is on disk as it is in the engine, because it was
    saved or read back and no request was made since (nor a read-ahead that changed the
    memory or may have, CHAT-25), is not written again. A read-ahead that leaving the screen
    stops is counted the moment it is stopped, before the save on leaving is asked for, so
    that save, which waits for the read-ahead to let go and holds what it read, is taken for
    the memory as it then is: the lock does not write it a second time, and no keep-alive is
    asked for to save nothing new.

  "Lock now" and a reset never save (LOCK-16), and neither does a lock by itself or the end of a
  lease while nothing keeps the process awake (LOCK-13, BG-16). No save is asked for while an
  answer is being written; one that is running is stopped by the next request (ENG-38). A
  read-ahead (CHAT-25) runs only in sight, so it never runs beside the save that follows an
  answer ending out of sight; leaving the screen stops it, and the save then made holds what
  it had read (ENG-45).
- **STORE-29** What the store is told of a conversation, which it binds a memory to (STORE-25):
  the chat whose conversation key names it (every request names its chat by `chat:` followed by
  the chat's id, the same at every unlock and never the same for two chats), with its messages
  as they are now, and the text besides the messages twice: what a request of it to the
  memory's model would carry now, and what the last request of it that the model read in this
  unlocked session carried. Each is the system prompt (for now: the one the settings hold for
  that model, taken where a request takes it) and the further system text of a request
  (`extraSystemText`), which nothing sets yet and which tools will use (TOOL). The second is
  recorded when the model shows that it read the request (its first text, or an end that was
  not a cancellation), the moment at which a changed chat stops being treated as changed, and is
  forgotten when the chat's memory is read back from a saved one, whose header was just found
  equal to the text of now. A save writes the second into the header (FMT-22), or the first
  when the model has read no request of the chat since the unlock; the check of a memory at an
  unlock or a restore compares the header with the first. Nothing else of a request becomes part of the prompt: the
  prompt format is the model's, which the memory is bound to by its id, and the sampling, the
  longest reply and the size of the context are not text the model reads. There is none for a
  model this build does not offer. There is none for a chat that was deleted, and none for a chat whose stored
  messages were removed or changed (pruned, edited, asked for again, retried), or whose
  conversation the model may hold while the system prompt of its model is changed or cleared
  (STORE-27), until the engine has read a request of it made after that change: so a save at a lock that comes between the
  change and the next answer keeps nothing, rather than a memory of text that is gone. A chat
  that was not opened since the unlock is read from its file; one whose file cannot be read
  cannot be told now, which deletes nothing (STORE-25).
- **STORE-30** Android 12 and later only. On Android 9, 10 and 11 the platform's cipher copies
  every chunk of plaintext it is given into memory of its own that nothing can overwrite, which
  for the model's memory would leave the keys and values of a conversation, and from the first
  chunk the ids of its tokens, in memory that cannot be wiped at every save and every restore.
  There the feature does not exist: nothing is saved or restored, a memory file found at an
  unlock is deleted, and the switch of SECSET-15 is shown disabled. The version is checked in one
  place.
- **STORE-31** When a saved memory is read back. After an unlock, for the chat on screen, once
  its model is loaded, with the context size chosen for that model (MSET-19); and before the
  first request of any other chat whose conversation the model may not hold already. A request
  is built only after that has returned, whatever it returned. An image that cannot be used is
  deleted and the conversation is read again (ENG-39), with the ordinary progress of MSG-06; a
  restore under way says so instead (MSG-06). A restore that a lock stops (LOCK-17, step 3)
  keeps the memory for the next unlock. With SECSET-15 off nothing is read back.
- **STORE-32** SECSET-15 off deletes the saved memory at once and stops a save that is under way;
  while it is off nothing is saved or read back, and a memory file found at an unlock is
  deleted. On again, the next save writes a new memory.
- **STORE-33** Shared encrypted Markdown vault (`data/MarkdownFileStore.kt`,
  `core/.../core/tools/MarkdownTools.kt`). Models whose "Markdown files" tool switch is on
  (MSET-23) share one encrypted folder of `.md` files in `notes/<id>.enc` with an encrypted index
  `note-index.enc`. Every file on disk is named by a random UUID, never by its virtual `.md` path,
  so disk filenames reveal nothing about note titles or folder structure (THREAT-18); the virtual
  path, UTF-8 text and timestamps are stored inside the encrypted `note:<id>` blob as well as in
  `note-index.enc`. At unlock, entries without a file are dropped and orphan `notes/*.enc` files
  are adopted (mirroring STORE-11). Virtual paths are normalised to NFC, restricted to safe
  relative `.md` paths (at most 6 segments, no `..`, control characters or leading dots), and
  bounded to 512 KiB per file, 500 files, and 32 MiB across the vault. When both "Markdown files"
  and "Wikipedia" are turned on for a model, `save_article_to_local_storage` writes full rendered
  Wikipedia articles straight into this vault without passing the article body through model
  generation (MSET-23). Markdown files do not
  expire with SECSET-13; they are deleted by the user (STORE-34), by the `delete_file` tool or by
  a reset (RESET-07).
- **STORE-34** Markdown files workspace (`files/MarkdownFilesScreen.kt`,
  `files/MarkdownFilesViewModel.kt`, `core/.../core/tools/MarkdownTar.kt`). A dedicated unlocked
  panel titled "Markdown files" (subtitle "{n} file · {size}", "{n} files · {size}", or "Empty" at
  the vault root, and the relative folder path inside a subfolder), reachable from the chat
  drawer, the chat screen's "More options" menu, and "Manage Markdown files" under model tool
  settings (MSET-23).
  - **Explorer:** action buttons "New file", "New folder", "Import" and "Export .tar" stand above
    the directory listing. When the current folder has nothing in it, the body says "No Markdown
    files here yet. Create a file, create a folder, or import .md or .tar files." Otherwise
    subfolders appear first (`{folder}/` with "{n} file", "{n} files", or "Empty folder") followed
    by `.md` files with their formatted sizes, each with an overflow button described as
    "Options for {name}" offering "Rename" and "Delete".
  - **Create, rename and delete:** "New file" opens "New Markdown file" with field "File name or
    path" (placeholder "notes.md", `.md` appended automatically when omitted) and "Create" /
    "Cancel", then opens the created file in the editor. "New folder" opens "New folder" with field
    "Folder name" (placeholder "projects") and "Create" / "Cancel". "Rename" opens "Rename file" or
    "Rename folder" pre-filled with the current relative path so an item can be renamed in place or
    moved across folders. "Delete" asks first: "Delete file?" reading `Delete "{path}"? This cannot
    be undone.`, or "Delete folder?" reading `Delete empty folder "{path}"?` when empty,
    `Delete folder "{path}" and the {n} file inside it? This cannot be undone.` for one file, or
    `Delete folder "{path}" and all {n} files inside it? This cannot be undone.` for several files.
  - **Plain-text editor:** tapping a `.md` file opens a full-screen monospace plain-text editor
    (placeholder "Write Markdown text…", no Markdown rendering) with "Save" (disabled until edited;
    saving confirms with "File saved.") and "More options" ("Rename", "Delete"). Backing out with
    unsaved edits opens "Unsaved changes" reading `Save your changes to "{path}" before closing?`
    with "Save", "Discard" and "Cancel".
  - **Import and `.tar` export:** "Import" opens the system document picker (`OpenMultipleDocuments`,
    requiring no storage permission) accepting `.md` files and POSIX `.tar` (and `.tar.gz` / `.tgz`)
    archives unpacked in pure Kotlin (`MarkdownTar`) into the current folder with strict path and
    size bounds; non-`.md` entries, macOS metadata and links are skipped safely. Confirmations read
    "Imported {n} Markdown file.", "Imported {n} Markdown files.",
    "Imported {n} Markdown file ({m} non-Markdown entry skipped).",
    "Imported {n} Markdown files ({m} non-Markdown entries skipped).",
    "Imported folders (no .md files found).", "No .md files were found to import.", or
    "Only .md and .tar files can be imported." "Export .tar" writes a deterministic POSIX `ustar`
    `.tar` archive (`prose-plow-markdown.tar`) via `CreateDocument` and confirms with
    "Exported Markdown files as .tar." Any I/O or validation error outside a dialog reports
    "Could not complete that file action: {detail}".
- **STORE-35** Encrypted trusted TLS certificates and the Trusted certificates panel
  (`data/TrustedCertificateStore.kt`, `core/.../core/wikipedia/TrustedCertificates.kt`,
  `network/WikipediaHttpClient.kt`, `settings/TrustedCertificatesScreen.kt`,
  `settings/TrustedCertificatesViewModel.kt`). User-trusted TLS leaf certificates are stored
  encrypted in `trusted-certs.enc` under the purpose `trusted-certs` (AES-256-GCM with
  purpose-bound AAD, FMT-08) so they cannot be read, modified or injected outside an unlocked
  session, and are wiped on a reset (RESET-07). Each entry pins the server's exact DER leaf
  certificate by constant-time SHA-256 digest strictly to the `(host, port)` it was fetched from;
  for HTTPS requests `WikipediaHttpClient` trusts standard Android system CAs (never OS-wide
  user-installed CAs) plus any pin matching the exact target `host:port`, building a fresh TLS
  context per request so removing a certificate stops trusting it at once without TLS session
  resumption.
  - Opening "Trusted certificates" from Settings (MSET-24) shows a screen titled
    "Trusted certificates". If `trusted-certs.enc` could not be read completely at unlock, a notice
    card titled "Trusted certificates could not be read completely" reads
    "The stored certificates could not be read, so no custom certificates are trusted. The old file
    has been kept." when undecryptable or unparseable, or "Some stored certificates could not be
    read and were left out. The old file has been kept." when partly read (backed up to `kept/`
    before the next write, STORE-09), dismissed with "OK".
  - **Fetching and inspecting:** below the explanation "Fetch and inspect a server's TLS certificate
    before trusting it. Trusted certificates are stored encrypted on this phone and apply only to
    the exact host and port they were fetched from." stands a URL field labelled "HTTPS address"
    (placeholder "https://192.168.1.50:8443", trailing clear button "Clear address", accepting full
    `https://` URLs or `host[:port]` shorthands) and "Fetch certificate" (accompanied by "Cancel",
    a progress bar and "Fetching certificate…" while connecting). `WikipediaHttpClient` performs a
    short TLS handshake that aborts inside `checkServerTrusted` as soon as the peer certificate
    arrives, before any HTTP request line or header is sent. Entering an `http://` URL shows
    "Enter an https:// address (http:// connections do not use TLS certificates)."; malformed input
    shows "Enter a valid https:// host or URL."; on Android 17, tapping "Fetch certificate" for a
    non-Wikimedia host while `ACCESS_LOCAL_NETWORK` has not been granted asks for that permission
    first, and denying it for a LAN/local address shows
    "Local network permission is required on Android 17 to reach addresses on your local network.";
    a connection error shows
    "Could not fetch certificate: {detail}"; and malformed certificate bytes show
    "Invalid server certificate: {detail}".
  - **Inspection card:** when a leaf certificate is captured, a card headed "Fetched certificate"
    shows any status or warnings first — "Already trusted for {hostPort}." when already pinned,
    "Warning: this certificate expired on {date}." when expired,
    "Warning: this certificate is not valid until {date}." when not yet valid, and
    "Warning: this certificate does not list {host} in its subject names." when the SANs/CN do not
    match the target host — followed by selectable details: "Host and port: {hostPort}",
    "Subject: {subject}", "Issuer: {issuer} (self-signed)" when self-issued or "Issuer: {issuer}"
    otherwise, "Subject alternative names: {names}" or "Subject alternative names: None",
    "Valid: {notBefore} to {notAfter}", "Public key: {algorithm} ({bits} bits)" or
    "Public key: {algorithm}", monospace "Serial: {serial}", and monospace
    "SHA-256: {fingerprint}", with "Reject" (discarding the fetched certificate) and
    "Trust certificate" (pinning and saving it urgently, warnings included).
  - **Saved certificates list:** under the heading "Saved certificates", an empty store shows
    "No custom certificates are trusted." Otherwise batch buttons "Remove selected ({n})" and
    "Remove all" stand above the cards. Each card has a checkbox described as
    "Select certificate for {hostPort}", the `host:port`, "Expires {date}" (or "Expired {date}"
    when past its validity window), "Remove" to delete that single certificate at once, and its
    selectable "Subject: {subject}" and monospace "SHA-256: {fingerprint}". Tapping "Remove all"
    opens a confirmation dialog titled "Remove all trusted certificates?" reading
    "Custom HTTPS endpoints that rely on self-signed certificates will no longer connect until
    trusted again." with "Cancel" and "Remove all".

## 11. Chats (CHAT)

**Source:** `chat/ChatController.kt`, `chat/ChatViewModel.kt`, `chat/ChatScreen.kt`,
`chat/SessionDrawer.kt`, `core/src/main/kotlin/us/theworkmans/proseplow/core/chat/ChatSession.kt`,
`core/.../chat/MessageExpiry.kt`, `security/TrustedTime.kt`, `security/TrustedClock.kt`;
tests `chat/ChatControllerTest.kt`, `chat/ChatViewModelTest.kt`, `chat/AiNoticeTest.kt`,
`chat/MessageExpiryChatTest.kt`, `chat/ReadAheadChatTest.kt`, `security/TrustedClockTest.kt`,
`core/src/test/kotlin/us/theworkmans/proseplow/core/chat/ChatSessionTest.kt`,
`core/src/test/kotlin/us/theworkmans/proseplow/core/chat/MessageExpiryTest.kt`,
`security/TrustedTimeTest.kt`.

- **CHAT-01** The app keeps several chats. One is on screen at a time. A chat is a single line
  of messages: editing an earlier message or asking for an answer again cuts the line at that
  point, and nothing is kept as an alternative branch.
- **CHAT-02** After an unlock the chat that was on screen last is shown again. If that was a
  chat with nothing in it, or nothing is stored yet, a new empty chat is shown.
- **CHAT-03** A chat with nothing in it is not stored. A new chat is listed and written with its
  first message or its first draft, and a chat that is left empty is forgotten when the user
  moves to another. A chat that only ever held a draft is deleted when the draft has been
  cleared and the user moves on.
- **CHAT-04** A new chat is started from the top bar (a button described as "New chat"; to its
  left is the button of TERMS-22) or from
  the first entry of the list of chats. It uses the model of the chat that was on screen if this
  build offers that model, otherwise the default model (MODEL-03), otherwise the first model
  the build offers. Asking for a new chat while the chat on screen is already empty does
  nothing.
- **CHAT-05** The list of chats is a drawer that slides over the conversation, opened with the
  menu button of the top bar (described as "Open the list of chats") or with a swipe from the
  edge. Opening it hides the on-screen keyboard. It holds the heading "Chats", the entry "New
  chat", every stored chat, and "Markdown files" and "Settings" at the bottom. With no stored chat
  it says: "No chats yet. A chat appears here with its first message."
- **CHAT-06** Each chat in the list shows its title on one line, cut with an ellipsis when too
  long, or "Untitled chat" when it has none; under it "{model} · {when}" (only the time for a
  chat whose model is not known); a mark when it is the chat on screen; a small spinner,
  described as "An answer is being written", while a reply is being written in it; and a delete
  button described as "Delete {title}".
- **CHAT-07** "{when}" is "just now" for a change less than a minute ago and otherwise the
  platform's short relative time, to the minute. It is worked out when the row is first shown,
  against the trusted time (CHAT-24) by which the change was dated, not against the device's
  date and time, so a date set back never shows a change in the future.
- **CHAT-08** The list is ordered by when each conversation last changed, the latest first
  (then by creation time, the latest first, then by id). Typing a draft or switching the model
  does not count as a change, so the list does not reshuffle for those.
- **CHAT-09** A chat's title follows its first message from the user: the first line of it that
  has any content, with every run of whitespace turned into one space. A title longer than 48
  characters is cut and ends in an ellipsis ("…"): at the last space that is not beyond the
  48th character, if at least 24 characters stand in front of that space, otherwise after 47
  characters, and never between the two halves of one character. The title follows an edit of
  the first message. A later message does not change it. The user cannot rename a chat.
- **CHAT-10** The top bar of the chat screen shows the chat's title (or "New chat" for a chat
  without one) above the name of the chat's model. The two together are the button that opens
  the model picker (MODEL-05).
- **CHAT-11** Choosing a chat in the list shows it and closes the drawer. A chat that was used
  since the unlock appears at once; another is read from the disk first, and the screen changes
  when that is done. Opening a chat loads no model (MODEL-08).
- **CHAT-12** If the file of a chat has gone by the time it is opened, its entry is dropped from
  the list and the message bar says: "That chat is no longer on this phone."
- **CHAT-13** A chat is deleted from its row in the list or with "Delete chat" in the menu of
  the chat screen (enabled only when the chat on screen is stored, or cannot be read). Either
  way a dialog asks first: title "Delete this chat?"; text "“{title}” will be deleted from this
  phone. This cannot be undone.", or for a chat without a title "This chat will be deleted from
  this phone. This cannot be undone."; buttons "Delete" (in the colour for errors) and "Cancel".
  The dialog survives a rotation.
- **CHAT-14** Deleting is for good (STORE-13); there is no undo. A reply that is being written
  in the chat is abandoned. If the chat was on screen, a new empty chat with the same model
  takes its place. A chat that was still being read from the disk when it was deleted does not
  come back.
- **CHAT-15** What is typed and not sent is the chat's draft. It is stored encrypted with its
  chat as it is typed (STORE-07), comes back after a lock and after a restart, and comes from
  nowhere else. Every chat has its own; switching chats shows the draft of the chat that is now
  on screen. Sending clears it.
- **CHAT-16** A stored chat that cannot be read is still listed, so that it can be seen and
  deleted. Opening it shows, in place of the conversation, "This chat cannot be opened" and "Its
  file is damaged, or was written by a newer version of the app. The file has been left exactly
  as it is, in case a later version can read it. You can also delete the chat.", with the
  buttons "New chat" and "Delete chat". There is no input field and no model in the top bar.
  Such a chat expires all the same: it is deleted once the date of its file is past the limit
  of SECSET-13 (STORE-23).
- **CHAT-17** A stored chat of which only a part could be read can be used. A card titled "Part
  of this chat could not be read" says what is missing, followed by "The file as it was has been
  kept.", until "OK" is pressed. It names the first of these that applies:
  - "{n} message could not be read and is not shown." or "{n} messages could not be read and are
    not shown.";
  - "This chat was last saved by a newer version of the app, and some of what that version
    stored may not be shown.";
  - "A stored error message could not be read and is not shown."
- **CHAT-18** A reply keeps being written while the user looks at another chat, at Settings or
  at any other unlocked screen; it belongs to the session, not to a screen.
- **CHAT-19** The menu of the chat screen (a button described as "More options") holds
  "Copy conversation", "Markdown files", "Settings", "Delete chat" and, below a divider, "Lock
  now". "Copy conversation" is disabled while the chat cannot be opened or has no message text yet;
  otherwise it copies a plain-text transcript of the chat (`user:`, `tool:` with compact call and
  one-line summary, and `assistant:` with any verified `Sources:` URLs, separated by blank lines)
  and confirms like MD-09.
- **CHAT-20** Directly under the top bar, in every state of the chat screen (an empty chat, one
  that cannot be read, while an answer is written, while a message is edited, with the keyboard
  open), one line says: "This app uses AI, and AI can make mistakes." It never moves and never
  goes away; what comes and goes on the screen does so below it. It has the top bar's own colour
  behind it, small type and little padding, and it wraps rather than being cut at a large font
  size. It is plain text: it cannot be tapped, and a screen reader says it only when the user
  moves to it. The wording is the same in every build and appears on the chat screen only.
- **CHAT-21** A chat without messages shows an invitation in place of the conversation: "Start a
  conversation", then "{model} answers on this phone. Nothing you write leaves it." (or, while
  Wikipedia is turned on for the chat's model, "{model} answers on this phone. Wikipedia is on
  for this model: lookups it makes are sent to en.wikipedia.org." under the default endpoint, or
  "{model} answers on this phone. Wikipedia is on for this model: lookups it makes are sent to
  {endpoint}." when a custom endpoint is active, MSET-24), then the one-sentence
  description of the model (MODEL-01). When the chat's model cannot answer (it is not in this
  build, the build has no model, or it failed to load) only the first line is shown; the card of
  MODEL-14 to MODEL-16 says why.
- **CHAT-22** Messages expire after the limit chosen in SECSET-13, one limit for every chat. A
  user message and the replies that follow it up to the next user message form a turn, and go
  together; replies before the first user message form a turn of their own. A turn's age is that
  of its newest message. Nothing is removed until some turn is older than the limit; then every
  turn older than the limit less one step is removed, the step being 1 day for the limits of 7
  days and more and 3 hours for 1 day. Messages therefore go up to one step early and never
  late, and a long chat does not lose a turn every few minutes (each removal changes the start
  of the conversation, which the model must then read again). "Older than" is strict: a turn
  exactly at the limit stays. A chat left without messages is deleted whole, with its file and
  its kept copies, without a word; if it was on screen, a new chat with the same model takes its
  place, carrying the draft that was being typed (a draft is not a message and has no date), and
  is stored as any chat with a draft is (CHAT-03). The draft of a chat that was not on screen
  goes with it. A chat that keeps messages takes its title from what is now its
  first user message (CHAT-09), and the failure of a removed turn goes with it.
- **CHAT-23** While the app is unlocked, the expiry of CHAT-22 is applied at the unlock
  (STORE-23), when a stored chat is opened (before it is shown), every hour, and at once when
  the limit is shortened (SECSET-13). A chat whose reply is being written is never changed by
  it: it is pruned as soon as that reply has ended. When the engine may hold the conversation of
  a chat that was pruned or deleted this way, its memory is first marked not to be saved
  (ENG-41), within the same pass and before any request is built, and it is then made to forget
  it (ENG-21), in turn with the replies, so that no expired text stays in the model's memory or
  reaches a saved one. A stored chat that has expired
  whole between two passes and is then opened is reported as gone (CHAT-12).
- **CHAT-24** Messages are dated, and their age is measured, by the trusted time: the latest
  time seen, which never goes back. It is the date and time now, or the last trusted time plus
  the time that has passed since it was recorded on the device clock, whichever is later; that
  credit is only given within the same start of the device, known by its count of starts, and
  not at all when the count cannot be read. The trusted time is stored in the lock
  configuration (FMT-06) at every unlock, every lock and every start of the lock (LOCK-22).
  Setting the date back therefore keeps no message alive and dates no message in the past;
  setting it forward is believed, and messages then expire early.
- **CHAT-25** After an answer the engine is asked to read the conversation ahead (ENG-43), for
  the chat whose answer it was and that conversation only, so that the next message does not
  read the answer again (DEC-56):
  - at once when the answer ended by itself: the model ended its turn, or wrote a stop string;
  - for an answer that can be continued (cut off at its length limit, or stopped; MSG-12) only
    while the user has a new message in that chat: at once when its draft was already not
    blank as the answer ended, and otherwise the moment the draft stops being blank (whitespace
    alone is blank, as for sending). Typing in an edit of an earlier message is not a new
    message;
  - besides the end of an answer, the one thing that starts it is the user at work in that
    chat, which is taken to mean a change of its draft (typing, deleting, pasting), and only
    while a read-ahead is wanted by the two rules above and not yet done. That covers an answer
    that ended while the app was out of sight, where nothing is read ahead, whether the draft
    was blank then or not, and a read-ahead that was stopped on the way (leaving the screen stops
    one), which the engine then takes up where it stopped (ENG-44). Once a read-ahead has read
    up to the next message, or the engine found nothing to do, no key starts another;
  - never because the app was unlocked, a chat was opened or the app came back to the screen;
    never while the app is out of sight or behind the lock (LEASE-01); never while a reply is
    being written; never after an answer that failed or has no text, never for a chat whose
    stored messages changed since the engine last read them (STORE-29), and never for a chat
    whose conversation the engine is not known to hold.

  Nothing on screen says that it runs: no reply is being written, the input stays as it is and
  can be used, and a message can be sent at once (its reply waits for the chunk of CHAT-26). A
  read-ahead that changed the memory, or may have (it was stopped, or emptied the memory after
  a failure), counts for the saves of STORE-28 as a request does: the memory on disk is no
  longer taken for the one in the engine.
- **CHAT-26** Everything goes before a read-ahead: sending a message, "Continue", "Answer again",
  an edit, a retry and a reply in another chat stop it as they begin; so do a prune or deletion
  that makes the engine forget (CHAT-23), loading a model, a change of a system prompt, leaving
  the screen and the lock. The app stops it itself and the engine stops it too, at the end of
  the chunk it is reading (ENG-45): what comes first waits for that chunk, up to 128 tokens for
  Qwen3.5 once the part being read leaves 1,024 tokens or more in memory, about 1.4 to 2.5 s on
  the tested phone, the same wait a long reading of a request has for a stop (ENG-11, ENG-22).
  The reply then keeps what it had read.

## 12. Messages and replies (MSG)

**Source:** `chat/ChatController.kt`, `chat/ChatViewModel.kt`, `chat/ChatScreen.kt`,
`chat/MessageViews.kt`, `core/.../core/chat/ChatSession.kt`, `core/.../core/chat/ChatMessage.kt`,
`core/.../core/chat/PromptHistory.kt`; tests `chat/ChatControllerTest.kt`,
`chat/ChatViewModelTest.kt`, `core/.../core/chat/ChatSessionTest.kt`,
`core/.../core/chat/PromptHistoryTest.kt`.

- **MSG-01** The field to write in is at the bottom of the chat screen. Empty, it says
  "Message". It grows to at most 6 lines, begins sentences with a capital, and stays usable
  while a reply is being written, so the next message can be typed (and is kept as the draft)
  while an answer arrives.
- **MSG-02** The send button (described as "Send") is enabled when the chat can take a message
  (it is readable and its model is in this build) and the field holds more than blanks. A blank
  message is not sent, and a message that could not be sent stays in the field. "Blanks" has one
  meaning for the button, for sending and for an edit (MSG-13): the characters the prompt trims
  (FMT-09), so the button is never offered for a text that would then not be sent.
- **MSG-03** Sending stores the text without the blanks around it, adds it to the conversation,
  adds the empty reply that is about to be written (stamped with the chat's model at that
  moment), clears the draft and any failure left from the turn before, and scrolls to the end.
- **MSG-04** Only one reply is written at a time, in the whole app. Asking for a reply in one
  chat while another chat is still getting one stops that other reply, which is kept as a
  stopped message, and the message bar says: "The answer in the other chat was stopped."
- **MSG-05** While a reply is being written in the chat on screen, the send button is replaced
  by a stop button (in the colour for errors, described as "Stop"), and the conversation cannot
  be changed: editing, answering again, continuing, trying again and switching the model are
  unavailable until it has ended.
- **MSG-06** Under a reply that is being written, a line with a spinner says what it is waiting
  for, as "{model} · {stage}":
  - "Getting ready…" (the engine is still busy, for example ending the reply before);
  - "Loading the model…", with a bar for the progress of the load;
  - "Restoring the conversation…", without a bar, while the model's saved memory of the
    conversation is read back (STORE-31); when it cannot be used, nothing is said about it and
    the line goes on as below;
  - "Reading the conversation…", with a bar for the share of the prompt that is in the model's
    memory (it starts above zero when part of the conversation was still there, ENG-07);
  - "Writing…";
  - "Using Markdown files…" while a local Markdown file tool runs (MSG-24);
  - "Reading Wikipedia…" while a Wikipedia tool (`wiki_search`, `wiki_read`, `wiki_grep` or
    `save_article_to_local_storage`) runs (MSG-24).
- **MSG-07** "Stop" ends the reply at once. What was written is kept exactly as it is, marked as
  stopped and saved before anything else happens; the engine is told to stop in the background.
- **MSG-08** How a reply ends, and what is kept of it:

  | The reply ended because | Kept as | Its text | Note under it |
  | --- | --- | --- | --- |
  | the model ended its turn, or a stop string was reached | complete | whitespace at its end is removed | none; "The model gave an empty answer" if it has no text |
  | it reached the longest reply set for its model, or the end of the model's context | complete | exactly as written, so that it can be continued | "Reached the length limit" |
  | the user stopped it, another chat asked for a reply, the app locked, or the process ended while it was being written | stopped | exactly as written | "Stopped", or "Stopped before anything was written" if it has no text |
  | the request failed after some text had been written | stopped | exactly as written | "Stopped", with the failure shown below (MSG-14) |
  | the request failed before any text | removed | | the failure is shown where the answer would have been |

- **MSG-09** Under every finished reply a line names the model that wrote it, as "{model}" or
  "{model} · {note}". The model is recorded when the reply is started and never changes
  afterwards, so a chat that switches models keeps a true record. A model this version does not
  know is shown by its id.
- **MSG-10** The actions under a message are small icon buttons with these descriptions. Under
  one of the user's own messages: "Copy message" and "Edit message". Under a reply that has
  text: "Copy message" and "Answer again", and before them the text button "Continue" when
  MSG-12 allows it.
- **MSG-11** "Answer again" removes that answer and everything after it and has the chat's
  current model answer the same question anew. It is available for any answer in the
  conversation, not only the last, and the model that answers may be another than the one that
  wrote the answer being replaced.
- **MSG-12** "Continue" has the model carry on writing the last answer from its last character.
  It is offered only when all of these hold: the message is the last one in the chat; it is a
  reply with some text; it was stopped or reached the length limit; it was written by the chat's
  current model; and nothing is being written. The same message grows; no new message is added.
  Another model may answer again but never continue, because a message names one model.
- **MSG-13** "Edit message" puts the text of one of the user's own messages into the input
  field. While editing:
  - a line above the field says "Editing an earlier message" and "Sending replaces that message
    and deletes everything after it. The model then answers again.", with a close button
    described as "Cancel editing";
  - the message being edited is outlined, the field takes the focus and the keyboard opens;
  - the send button is described as "Send the edited message";
  - the chat's unsent draft is left alone and comes back when the edit is sent or cancelled.

  Sending replaces the text of that message (it keeps its place), removes everything after it
  and starts the reply. A blank edit is not sent. Showing another chat ends an edit, and so does
  the disappearance of the message being edited.
- **MSG-14** When a request fails, a card where the answer would have been says what happened,
  with a line "Technical detail: {detail}" when there is one, and one action. The failure is
  stored with the chat and is still there after a lock. Sending a new message clears it.

  | Failure | Title | Text | Action |
  | --- | --- | --- | --- |
  | No model, or another model, was loaded when the reply was asked for | "The model was not ready" | "No model was loaded when the answer was asked for. Try again." | "Try again" |
  | The model could not be loaded | "The model could not be loaded" | "The model may be missing from this build, or the phone may be short of memory. Try again, or choose another model." | "Try again" |
  | The model could not be loaded because a quarter of the device's memory does not hold even its smallest opening context (ENG-36) | "The model could not be loaded" | "The phone has too little free memory for this model right now. Close other apps and try again, or choose a smaller model." No technical detail is shown with it | "Try again" |
  | The conversation could not be put into the model's prompt format | "The message could not be sent" | "The conversation could not be put into the form this model reads." | "Try again" |
  | The latest message alone leaves no room for a reply (ENG-05) | "The message is too long for this model" | "Tokens it needs: {n}. Tokens the model can read at once: {m}. That leaves no room for an answer; shorten the message and send it again." (without the numbers: "It leaves the model no room for an answer. Shorten the message and send it again.") | "Edit message", which starts MSG-13 for that message |
  | The model's memory ran out during the reply | "The model ran out of room" | "Its memory filled up while it was answering. Try again, or carry on in a new chat." | "Try again" |
  | The native layer reported a failure | "The model stopped with an error" | "The answer could not be finished. Try again." | "Try again" |
  | Anything else, including a kind of failure stored by a newer version | "Something went wrong" | "The answer could not be written. Try again." | "Try again" |

- **MSG-15** "Try again" sends the failed turn again: the failure and everything after that
  turn's message are dropped and a new reply is started, by the chat's current model. The same
  action is offered as a plain row when the last turn has neither an answer nor a failure to
  show: the user's message has no reply at all (the process ended before one began), or the
  reply was stopped before it wrote anything or came out empty.
- **MSG-16** When a conversation no longer fits the model's context at the limit that context may
  grow to (ENG-29), the oldest messages are left out of the latest answer (ENG-04) and a note under
  the conversation says how many: "This conversation is longer than the model can read at once. The
  oldest {n} message was left out of the latest answer.", or with more than one "This conversation
  is longer than the model can read at once. The oldest {n} messages were left out of the latest
  answer." The note belongs to the latest reply in that chat: it is cleared when the next reply is
  asked for, and it is not stored, so it is gone after a lock.
- **MSG-17** A chat opens at its end. While a reply grows the list stays at the end; dragging
  towards older messages stops that, and reaching the end again, or a small button described as
  "Go to the latest message" that appears meanwhile, resumes it. Sending a message resumes it
  too. How far a chat is scrolled, and whether it follows, survive a rotation.
- **MSG-18** The user's messages are shown as bubbles at the end side of the screen with their
  text as typed. Replies take the full width without a bubble and are rendered as Markdown (MD-01),
  without the whitespace in front of them. The text of both can be selected.
- **MSG-19** A change of a model's settings (MSET) applies from the next reply, whether that is
  a new message, an answer asked for again or one that is continued. A reply that is being
  written keeps what it was started with.
- **MSG-20** Every request carries the whole conversation, rendered afresh in the format of the
  model that is to answer, whichever models wrote the earlier replies, together with the system
  prompt set for that model, if it has one. FMT-13 lists exactly which messages are sent.
- **MSG-21** A message sent while its model is still loading waits for the load and then gets
  its reply. A message in a chat whose model is not the one loaded loads that model first. If
  the load fails, the reply fails with that reason and can be tried again.
- **MSG-22** However a generation ends (finished, failed, stopped, cancelled with the session),
  its message is never left marked as being written.
- **MSG-23** When the model's context was made larger for a reply, or could not be made as large as
  the conversation needs (ENG-28 to ENG-33), a note under the conversation says so. It stands above
  the note of MSG-16 and has the same life: it belongs to the latest reply in that chat, is cleared
  when the next reply is asked for, and is not stored. It is made of one or two of these sentences,
  a growth before a limit, with the number of tokens written as the user's locale writes it:
  - the context grew and the model kept what it had read: "This conversation needed more room, so
    the model now reads up to {n} tokens at once.";
  - the context grew and the conversation had to be read again from its start: "This conversation
    needed more room, so the model now reads up to {n} tokens at once. For that it read the whole
    conversation again.";
  - it could not grow as far as needed because the device has too little memory available: "The
    phone has too little free memory to give this conversation more room. For now the model reads up
    to {n} tokens at once.";
  - a larger context could not be created although the memory seemed to be there: "A larger context
    could not be set up on this phone. Until the model is loaded again it reads up to {n} tokens at
    once."

  A reply for which the context grew more than once shows the size it ended with, and says that the
  conversation was read again if any of the steps needed that. The sentence about a limit appears
  with the reply that ran into the limit, not with every reply after it (ENG-33).
- **MSG-24** Tool calls, tool results and verified Wikipedia sources (`core/.../core/tools/`,
  `core/.../core/wikipedia/`, `chat/ChatController.kt`, `chat/MessageViews.kt`,
  `chat/ChatScreen.kt`). When a tool-capable model (Qwen3.5 0.8B) has
  one or both tool groups turned on (MSET-23), it may emit `<tool_call>` blocks in Qwen's XML
  tool format (`<tool_call><function=name><parameter=key>value</parameter></function></tool_call>`),
  and when answering from Wikipedia articles already in the conversation it may end its reply with
  `<sources>Title 1 | Title 2</sources>`.
  Raw `<tool_call>` and `<sources>` markup is hidden from the visible assistant bubble (both while
  streaming and once complete, and when copied with MD-09). Up to 8 tool rounds may run in a single
  turn: for each call the controller runs the tool, appends a stored `TOOL` message with a one-line
  summary (defaulting to "Tool output" when none is stored), the tool's text output and any
  verified Wikipedia article titles/URLs returned by MediaWiki, and asks the model to continue
  until it writes a plain answer or reaches the round limit; if the session enters background lease
  mode behind the lock (LEASE-02), no further tool or round is started. Each `TOOL` message appears
  in the chat as a compact card showing the summary and a toggle button labelled "Show details" when
  collapsed or "Hide details" when expanded, toggling the full monospace tool output. When a
  finished reply consumed Wikipedia articles in the same turn (`wiki_read`, `wiki_grep` or
  `save_article_to_local_storage`), or
  cites earlier fetched articles of the chat via `<sources>...</sources>` (unknown or hallucinated
  titles are ignored), the app deterministically builds their canonical `<endpoint>/wiki/...`
  addresses on the active Wikipedia endpoint (`https://en.wikipedia.org/wiki/...` by default,
  MSET-24; stored on the reply so later endpoint changes do not rewrite past messages)
  and shows a collapsed card below the answer reading "Sources ({n})" with "Show sources"
  when collapsed or "Hide sources" when expanded. Expanding lists each article's canonical title and
  "{address} · opens in your browser" (labelled "open it in your browser"), and tapping hands the
  address directly to the phone's default external browser (`Links.open`, never an in-app browser).
  When a chat is switched to a model that does not support tools, stored `TOOL` messages and
  `<tool_call>` / `<sources>` blocks are stripped from the prompt sent to that model while
  remaining intact in the stored chat.

## 13. Markdown, links and copying (MD)

**Source:** `chat/MarkdownContent.kt`, `chat/MessageViews.kt`, `chat/ChatScreen.kt`
(`LinkDialog`), `ui/Links.kt`, `ui/UiSupport.kt`, `ui/SelectionMenu.kt`; tests `ui/LinksTest.kt`,
`ui/SelectionMenuTest.kt`, `SourceRulesTest.kt`.

- **MD-01** A reply is rendered as Markdown. The user's own messages are shown as plain text.
- **MD-02** While a reply streams, its Markdown is parsed again in the background as the text
  grows, and the rendering before stays on screen until the next one is ready, so the message
  never collapses or flickers. A finished reply that is shown for the first time is parsed
  before it appears.
- **MD-03** Nothing is ever fetched for a reply. No image loader exists in the app: an image a
  model writes, as a block or in the middle of a line, is shown as its alternative text, in
  italics, as "[image: {alt}]", or as "[image]" when it has none.
- **MD-04** A block of code is shown in a fixed-width font and is never wrapped; it scrolls
  sideways instead. Above it are the language the model named and a button described as "Copy
  code", which copies the code alone, without the fence around it, and confirms with "Code
  copied" (subject to MD-09).
- **MD-05** A link in a reply is never followed directly. Tapping it opens a dialog that shows
  the address in full, in a fixed-width font that can be selected and scrolled, because the model
  wrote it and what a link says and where it leads can differ; control characters and Unicode
  bidirectional formatting characters in the address are shown as `\uXXXX` escapes so they cannot
  disguise it.
  - For a link that can be handed on: title "Open this link?"; text "The model wrote this
    address, and it may be wrong. Opening it hands it to another app, such as your browser.";
    buttons "Copy link", "Open" and "Cancel".
  - For any other link: title "Link"; text "This kind of link cannot be opened from here. You
    can copy it."; buttons "Copy link" and "Cancel".
- **MD-06** Only web and mail links without control or bidirectional formatting characters can be
  handed on: the part before the first colon must be `http`, `https` or `mailto`, in any mix of
  capitals. "Open" hands the address to whichever other app the device opens such browsable links
  with (`CATEGORY_BROWSABLE` on Android); the app itself opens no connection and has no
  browser of its own. If no app takes it, the message bar says: "No app on this phone could open
  that link."
- **MD-07** The link dialog survives a rotation and is remembered only until the user has
  decided.
- **MD-08** The text of every message, of the About screen and of the notices can be selected.
  The menu of a selection offers Cut, Copy, Paste and Select all and nothing else (PRIV-12).
- **MD-09** A copy button copies the message's text: a user's message as stored, a reply without
  the blanks around it, and the reply of a model that continues text exactly as written
  (MODEL-22). The copy is confirmed with "Copied" by the app only where the platform
  does not show a confirmation of its own. A copy that the system refuses (a text too large to
  hand over, for one) is answered with "That could not be copied." instead of a crash.
  - **On Android:** Android 13 and later show their own clipboard confirmation, so the app's
    confirmation is shown on Android 12 and earlier only.
- **MD-10** Everything copied out of the app, by a button or through the selection menu, is
  marked as sensitive (PRIV-09). Copying out of the app always works.

## 14. Models (MODEL)

**Source:** `core/src/main/kotlin/us/theworkmans/proseplow/core/model/` (`ModelCatalog.kt`,
`ModelSpec.kt`, `SamplingParams.kt`, `ReplyLength.kt`), `chat/ModelText.kt`,
`chat/ChatController.kt`, `chat/ChatScreen.kt`, `chat/ChatViewModel.kt`,
`llama/src/main/kotlin/us/theworkmans/proseplow/llama/` (`ModelFiles.kt`, `NativeEngine.kt`),
`models/manifest.json`; tests `core/.../core/model/ModelCatalogTest.kt`,
`chat/ChatControllerTest.kt`, `ModelCatalogManifestTest.kt`,
`llama/src/test/.../BundledModelNamesTest.kt`.

- **MODEL-01** Four models are bundled (`qwen3.5-0.8b`, `peacebell-v1-291m`, `boris-2-instruct`,
  `shard-2`), in the order the picker shows them (MODEL-02, MODEL-21). Their names are proper names
  and are shown as they are in every language.

  | Id (stored in chats; never reused or changed) | Bundled | Name shown | Description shown | Source repository on Hugging Face | Licence shown |
  | --- | --- | --- | --- | --- | --- |
  | `qwen3.5-0.8b` | yes | "Qwen3.5 0.8B" | "A general assistant that speaks many languages and can use tools. The most capable model here." | `Qwen/Qwen3.5-0.8B` | Apache-2.0 |
  | `peacebell-v1-291m` | yes | "Peacebell v1 291M" | "Answers questions about the Second World War from memory. Not a general assistant." | `wayneworkman2012/peacebell-v1-291M` | Apache-2.0 |
  | `boris-2-instruct` | yes | "Boris-2-Instruct" | "A very small chat model for everyday questions. Fluent, but often wrong on facts." | `opencerebral/Boris-2-Instruct` | Apache-2.0 |
  | `shard-2` | yes | "Shard-2" | "Continues the text you write. It is not a chat model and does not answer questions. It can take back words it has just written. Its facts are often invented." | `Glint-Research/Shard-2` | MIT (MODEL-21, DEC-57) |

- **MODEL-02** The app offers exactly the models of its catalogue that are marked as bundled and
  whose files the installation carries, in the order of the catalogue; both conditions are
  decided in one place. This is asked at every unlock. A model that is not bundled is never
  offered, whatever file of it is present (MODEL-23). Nothing is ever
  discovered, downloaded or imported at run time: adding or removing a model is a change of the
  build.
- **MODEL-03** A new chat starts with Qwen3.5 0.8B when the build offers it (CHAT-04).
- **MODEL-04** What each model is run with. The temperature, the longest reply and how far the
  context may grow can be changed by the user (section 15); everything else is fixed. FMT-14 and
  FMT-15 give the exact rules, and FMT-20 those of the context.

  | | Qwen3.5 0.8B | Peacebell v1 291M | Boris-2-Instruct | Shard-2 |
  | --- | --- | --- | --- | --- |
  | Context at the start, tokens (ENG-28) | 4,096 | 4,096 | 2,048 | 4,096 |
  | The most the context can become, tokens: what the model was trained with | 262,144 | 32,768 | 2,048 | 4,096 (its file would allow 8,192; ENG-29) |
  | Memory for each token of context, bytes | 12,288 | 66,560 | 63,488 | 40,960 |
  | Reading times on the tested phone, assumed until the device the app runs on is measured: seconds to read so many tokens from nothing (ENG-30) | 2,048 in 30.4; 4,096 in 63.5; 6,144 in 99.6; 8,192 in 138.8; 10,240 in 181.9; 12,288 in 227.2; 14,336 in 275.4; 15,872 in 313.5 | 2,048 in 15.5; 4,096 in 35.5; 6,144 in 60.1; 8,192 in 89.2; 10,240 in 125.1; 12,288 in 163.5; 14,336 in 206.4; 15,872 in 241.6 | 512 in 1.3; 1,024 in 2.9; 1,536 in 5.1 | not measured (ENG-30 says what follows) |
  | Chunk of a deep read, tokens (ENG-11) | 128 | 256 | 128 | 256 |
  | Longest reply, tokens: default; allowed range (MSET-11) | 1,024; 16 to at most 4,096 | 1,024; 16 to at most 4,096 | 512; 16 to 1,024 | 200; 16 to 2,048 |
  | Temperature | 0.7 | 0 (always the most likely token) | 0.7 | 0.9 |
  | Top-k; top-p | 20; off | 50; 0.9 (both only matter once the temperature is raised) | 50; 0.9 | 100; off |
  | Penalties | presence 2.0 | none | repetition 1.1 | none |
  | A reply ends at | its end-of-turn token or its end-of-text token | its end-of-turn token | the end-of-turn marker written out as text, or its end-of-text token | token 1 or token 2 |
  | Tokens never produced | none | token 0 | none | none |
  | System prompt | yes | no (trained without one) | yes | no (not a chat model) |
  | Supports tools (MSET-23, MSG-24) | yes | no | no | no |
  | Prompt format (FMT-09 to FMT-12) | ChatML with control tokens, thinking off | ChatML with injected marker ids | ChatML as plain text | none: the text itself (text continuation) |

  The trained context and the bytes for each token are also in `models/manifest.json`
  (`trained_context`, `context_bytes_per_token`), where a test of the native build holds them to the
  model files; a test of the app holds the catalogue to the manifest. The reading times were
  measured on the one phone that was tested, with the test's activity in front and the app's own
  settings (the device run `ReadingDepthDeviceTest`), in each model's chunk of a deep read
  (ENG-11). The phone had been measuring for an hour by then and was warm (battery at 34 degrees
  Celsius); cool, it began about a quarter faster. Boris-2's run leaves room for a short reply, so
  its last point is below its 2,048 tokens and the rest is extrapolated. Shard-2's reading times
  were not measured; its context cannot grow, and ENG-30 and ENG-38 say how the engine copes
  without them. Shard-2's chunk of a deep read is 256.

- **MODEL-05** The model of a chat is chosen by tapping the title of the chat screen (the action
  is described as "Switch model"). A menu lists every offered model with its name and its
  description; the chat's current model is in bold and is marked as selected for accessibility.
  Choosing the current model does nothing.
- **MODEL-06** Every chat has its own model, which is the model of the replies to come. It can be
  switched in the middle of a chat: earlier replies keep the model that wrote them (MSG-09), and
  the whole conversation is shown to the new model in its own format (MSG-20). The choice is
  stored at once. The picker is disabled while a reply is being written in that chat, and says
  so to a screen reader: "Unavailable while an answer is being written".
- **MODEL-07** One model is in memory at a time. Loading another frees the first.
- **MODEL-08** A model is loaded at three moments and at no other: when the app is unlocked (the
  model of the chat on screen, so that the first message does not wait for it); when the user
  picks one, unless a reply is being written somewhere, in which case it is loaded when it is
  first needed; and when a reply needs one. Opening another chat loads nothing, so looking
  through chats that use different models costs nothing. After the load at the unlock, the
  model's saved memory of the chat on screen is read back (STORE-31) before its first answer.
- **MODEL-09** While a model is being loaded for no reply in particular, a strip under the AI
  notice says "Loading {model}…" with a bar for the progress. A reply that is waiting for the
  load says so itself (MSG-06), and the strip is then not shown.
- **MODEL-10** A model picked while another is still loading takes its place; the other load is
  abandoned. Stopping a reply that is waiting for its model abandons that load too.
- **MODEL-11** The loaded model stays in memory across a lock for as long as the process lives;
  its weights are no secret. Since the process ends once the app is locked and out of sight
  (END-01), the unlock after that loads the model again. What it had read of a conversation does
  not stay in memory across a lock; it comes back only from the saved memory (STORE-28), and is
  otherwise read again.
- **MODEL-12** A reply is always written by the model named on it: a request is addressed to the
  model its reply was stamped with, and the engine refuses it if another model has been loaded
  since.
- **MODEL-13** A build may carry any subset of the bundled models, down to none. The app copes
  with each case (MODEL-15, MODEL-16).
- **MODEL-14** When the chat's model failed to load, a card says "{model} could not be loaded" and
  "The model may be missing from this build, or the phone may be short of memory. Try again, or
  choose another model.", with "Technical detail: {detail}" when there is one, and the actions
  "Choose a model" (which opens the picker) and "Try again". When the reason is that the device has
  too little memory for the model (ENG-36), the second sentence is instead "The phone
  has too little free memory for this model right now. Close other apps and try again, or choose a
  smaller model.", and no technical detail is shown. The card is not shown while a reply's own
  failure already says the same (MSG-14).
- **MODEL-15** A chat whose model is not part of this build can be read but not continued until
  another model is chosen. A card says "This chat's model is not in this build" and "{model} is
  not part of this build of the app. Choose another model to carry on with this chat.", with the
  action "Choose a model". A model this version does not know at all is named by its id.
- **MODEL-16** A build without any model keeps its chats readable and asks nothing of the
  engine. A card says "This build has no model" and "No model file is part of this build of the
  app, so messages cannot be answered. Chats that are already here can still be read." The top
  bar shows no model and offers no picker, and nothing can be sent. Settings and About say "This
  build contains no model."
- **MODEL-17** `Qwen3.5 0.8B` ships as a full `Q8_0` GGUF file (151 weight matrices quantised to
  `Q8_0`, including token embeddings, attention, gated DeltaNet and feed-forward layers, and 133
  norm and recurrent-layer tensors kept as 32-bit floats), text only, without the vision tower or
  the multi-token-prediction head of the checkpoint. `Peacebell v1 291M`, `Boris-2-Instruct` and
  `Shard-2` ship as GGUF files of 16-bit floats: a checkpoint stored as 32-bit floats is cast to
  16 bits, and the few tensors the runtime needs as 32-bit floats stay 32-bit (FMT-18).
- **MODEL-18** A model is never copied on the device, at first start or later. It is handed to
  the native code where it lies and mapped into memory from there, so the weights are in memory
  once, as pages the system can drop and read again when memory is short. If mapping fails, the
  file is read into memory instead.
  - **On Android:** an asset of the APK, stored without compression on a 16 KiB boundary, opened
    as a file descriptor with an offset and a length.
- **MODEL-19** The four bundled models together are 1,786,423,072 bytes, and one installable
  package carries the app and all of them.
  - **On Android:** an APK cannot exceed 4 GiB, which is the ceiling for the set of models.
  - **Parity note:** the largest model (`Qwen3.5 0.8B` in `Q8_0`) needed about 0.9 GiB of resident
    memory on the host, and the whole package is about 1.84 GB. Whether another platform grants an
    app that much memory, and a package that size, has to be established.
- **MODEL-20** Only the processor is used. On the phone that was tested its graphics processor
  wrote more slowly than the processor, and the neural accelerator would need a proprietary
  kit, which this project does not use.
- **MODEL-21** **Shard-2** (`shard-2`, from `Glint-Research/Shard-2`) is bundled alongside the
  three chat models (`bundled = true` in `ModelCatalog`, `purpose: bundled` in
  `models/manifest.json`). Its repository declares a licence only in the metadata of its model card
  (`license: mit`), with no licence file and no copyright line; DEC-57 records the owner's decision
  to accept that declaration and include both the model (`model:shard-2`) and its reference
  implementation (`port:shard2`, against which `shard2.cpp` in `libllama.so` was written) under the
  MIT License in the third-party notices. What sets it apart from the chat models:
  - It is not a chat model. It is given only the latest message, exactly as typed, and writes on
    from it: earlier turns are not sent, nothing is trimmed, and there is no system prompt.
  - The interface words three lines for it differently: the empty chat says "Start a text" and
    "{model} writes on from what you write, on this phone. Nothing you write leaves it."; the
    empty input field says "Write the beginning of a text".
  - What the user sends is stored exactly as typed, and the model's text is stored exactly as
    written, first character to last, because "Continue" appends to it. Continuing gives the
    model the user's text followed directly by the partial answer.
  - It has one token (id 4096) that takes back the token before it. The app applies that as it
    happens: the words the model retracts disappear from the reply while it is being written,
    never reaching back beyond the start of what this generation wrote (so never into the user's
    text or into the part a continued message already had). The model itself still sees the
    token and what it abandoned; a deletion counts towards the reply's length (ENG-17).
  - It runs with a context of 4,096 tokens, which is what its model card gives as the context it
    was trained with and where it stays: its file would allow 8,192, and the smaller number
    counts (ENG-29). A token of context costs 40,960 bytes. Replies are 200 tokens by default (16
    to 2,048 can be set), with temperature 0.9 and top-k 100. A reply ends at token 1 or token 2.
  - Its name is shown as "Shard-2" and its description as "Continues the text you write. It is
    not a chat model and does not answer questions. It can take back words it has just written.
    Its facts are often invented."
  - A long conversation is never reported as shortened for it, because no history is sent.
  - Its reading times are not in the catalogue. Its context cannot grow anyway; its page states
    what its context costs in memory without a time (MSET-20); and its memory is saved only
    once the engine has seen how fast the device reads it, and only when reading it again would
    take 20 seconds or more (ENG-38), which at the speed measured on the tested phone (about
    800 prompt tokens a second) its whole context does not.
- **MODEL-22** For a text-continuing model the chat screen still shows the user's text and the
  model's continuation as two separate messages. It shows the continuation without the
  whitespace in front of it (Markdown would otherwise take indented text for a block of code),
  although it is stored with it, and copies it exactly as written, first character to last,
  since that whitespace is part of the text.
- **MODEL-23** Every build of the app, development builds included, uses the model files its
  APK carries and no other: a model file placed in the app's private storage is never looked
  for. Only the device tests of the native binding use such a file, placed in the private
  storage of their own test package, for a model too large for the test APK or left out of it
  (Qwen3.5, say); the code that looks for it is part of those tests and of no build of the app, and
  nothing verifies the file. A test with such a file in place checks that the binding's own
  lookup still finds only the APK's assets.

## 15. Settings of each model (MSET)

**Source:** `settings/SettingsScreen.kt`, `settings/ModelSettingsScreen.kt`,
`settings/SettingsViewModel.kt`, `settings/TemperatureInput.kt`, `settings/ReplyLengthInput.kt`,
`settings/ModelCardLink.kt`, `data/SettingsStore.kt`, `core/.../core/model/ModelCard.kt`,
`core/.../core/model/ReplyLength.kt`, `core/.../core/engine/ContextPolicy.kt`; tests in
`app/src/test/java/us/theworkmans/proseplow/settings/`, `data/SettingsStoreTest.kt`,
`core/.../core/model/ModelCardTest.kt`.

- **MSET-01** Settings are kept for each model, not for each chat: a chat that switches models
  gets the other model's system prompt, temperature, longest reply and context size with it.
  There is no setting that applies to all models.
- **MSET-02** Under the heading "Models", Settings says "Each model has its own settings. Tap a
  model to see and change them." and lists every offered model as one row: its name, and a line
  with the values its next answer would be written with:
  - "Temperature {t} · replies up to {n} tokens · system prompt set";
  - "Temperature {t} · replies up to {n} tokens · no system prompt";
  - for a model that takes no system prompt: "Temperature {t} · replies up to {n} tokens".

  The whole row is one button whose action is described as "open its settings". The numbers are
  written as the user's locale writes them (its decimal mark; its grouping of thousands).
- **MSET-03** A model's page is titled with the model's name and shows, in this order: the
  model's description; the link to its model card (MSET-15); the line "Changes are saved as you
  type and apply from the next answer."; the system prompt, or the reason why there is none;
  the tools section (MSET-23); the temperature; the longest reply; how far the context may grow
  (MSET-19); and the way back to the model's own values.
- **MSET-04** The system prompt, for the models trained with one (Qwen3.5 and Boris-2): a field
  of 2 to 8 lines labelled "System prompt", which says "None" while empty, with the line "Given
  to the model at the start of every conversation, before your first message." It is stored as
  it is typed. An empty field means none, and a prompt of nothing but whitespace is not sent.
- **MSET-05** A model without one shows a line instead: "{model} was trained without a system
  prompt, so there is none to set." For a model that continues text the line is "{model} is not
  a chat model: it continues the text you write and is given nothing else, so there is no system
  prompt to set."
- **MSET-06** The temperature is a number from 0 to 2, both ends included, in a field labelled
  "Temperature" that asks for the decimal keyboard. Empty, the model's own value applies, and
  the field shows that value as its placeholder. Under it: "0 always picks the most likely
  word; higher values make answers more varied. Default for this model: {default}." For a model
  whose own value is 0 the line ends "Default for this model: {default}, so any value above 0
  turns on sampling."
- **MSET-07** What is read as a temperature: digits with at most one decimal mark, which may
  always be a point and may also be the decimal mark of the user's locale. A number may begin or
  end with the mark (".5", "1."). Digits of other scripts are read as the digits they are.
  Blanks around the entry are ignored. Nothing else is a number: no sign, no exponent, no
  grouping, no blanks inside, and nothing longer than 16 characters. The entry is compared with
  the range as the decimal number that was typed, so 2.0000001 is not rounded into range. A
  stored value is shown without needless zeros, with the locale's decimal mark.
- **MSET-08** Both number fields keep whatever is typed. A valid entry is stored at once. While
  the entry is not valid, the field is marked, the value stored before stays in use, and the
  line under the field says so: for the temperature "Enter a number from 0 to 2. Not saved until
  valid."
- **MSET-09** A non-empty number field has a button at its end that empties it in one tap,
  described as "Use the model's default temperature" or "Use the model's default longest reply".
- **MSET-10** A temperature set by the user replaces the temperature and nothing else: the
  model's other sampling values stay. 0 makes the model always take the most likely token; the
  penalties still apply. For a model whose own temperature is 0 (Peacebell), any value above 0
  turns on sampling with that model's top-k and top-p.
- **MSET-11** The longest reply is a whole number of tokens from 16 to half of what the model's
  context may grow to on this device under the size chosen for it (MSET-19, ENG-29), and never more
  than 4,096, in a field labelled "Longest reply" that asks for the number keyboard. With the
  context left to itself the most is 4,096 for a model whose context may reach 8,192 tokens, and
  1,024 for Boris-2; with a context held at 4,096 tokens it is 2,048. Empty, the model's own value
  applies. Under it: "The most tokens one answer may have before it stops with "Reached the length
  limit"; Continue carries on from there. A token is about three quarters of a word. A longer limit
  leaves less room for the earlier conversation. Default for this model: {default}; at most {most}."
  The two quoted names are the very texts of MSG-08 and MSG-12.
- **MSET-12** What is read as a longest reply: digits and nothing else (of any script), at most 9 of
  them, with blanks around them ignored. An entry that is not such a number, or lies outside the
  range of MSET-11, is answered with "Enter a whole number from {least} to {most}. Not saved until
  valid."
- **MSET-13** The limits are the engine's own numbers (ENG-04, FMT-16): it does not begin a reply
  with less than 16 tokens of room, and it keeps at most half of the context's limit free for a
  reply while it leaves older messages out, so a longer limit could not be kept. The 4,096 is a
  decision: that is plenty for one answer of a small model on a phone, however large the context may
  become.
- **MSET-14** A stored longest reply that lies outside the limits (how far a context may grow
  depends on the build, the device and the size chosen for it, all of which can change) is not used:
  the model's own value applies, itself held to the limits. It is not moved to the nearest limit,
  because nobody chose that value. When the page is opened, such a value is not shown either. When
  the limits change while the page is open, because another size is chosen for the context, an entry
  that no longer lies within them stays in the field as typed and is marked as in MSET-12; it is in
  use again as soon as the limits include it.
- **MSET-15** The model card: a row "Model card" with the line "{address} · opens in your
  browser", where the address is `huggingface.co/{owner}/{name}` of the model's source
  repository. A tap (described as "open it in your browser") hands `https://` followed by that
  address to the device's own browser at once, without a confirmation: the address is the app's
  own, fixed in the build and shown on the row that opens it. Nothing is loaded inside the app.
  If no app opens web addresses, the app says "No app on this phone could open that link." The
  address is only ever built from a repository written as one owner and one name (letters,
  digits, `.`, `_` and `-`, each part beginning with a letter or a digit and at most 96
  characters, without `..`); for anything else the row is not shown, so no other host, path,
  query or user name can be smuggled in.
- **MSET-16** "Restore this model's defaults" empties both number fields, whatever is in them, and
  sets the context back to automatic (MSET-19). It is enabled while either field holds an entry or a
  size is chosen for the context. The line under it says "Sets the temperature and the longest reply
  back to this model's own values, and the context to automatic. The system prompt and tools stay as
  they are.", or for a model without a system prompt "Sets the temperature and the longest reply back
  to this model's own values, and the context to automatic." The system prompt and tool switches are
  user choices rather than sampling defaults, and stay.
- **MSET-17** A value that is not set is not stored. A model whose own values improve in a later
  build therefore improves for everyone who never changed them.
- **MSET-18** Not adjustable in the app: top-k, top-p, min-p, the penalties, the random seed, the
  size a context starts with and what ends a reply.
- **MSET-19** How far the model's context may grow is chosen under the heading "Context", for a
  model whose context can grow on this device (ENG-29). The text under the heading says, with the
  size the context starts with as its number: "How much of a conversation this model reads at once,
  in tokens. It starts at {start} and grows only when a conversation needs more, which takes more of
  the phone's memory. After a lock, the whole conversation is read again before the next answer
  whenever the model's saved memory of it cannot be used, so a longer conversation can mean a
  longer wait. An answer that goes on after the
  app locks is stopped after ten minutes at the latest, so a conversation that takes longer than
  that to read is best read with the app open. Beyond the limit chosen here, the oldest messages are
  left out of an answer." The saved memory cannot be used when SECSET-15 is off, below Android 12,
  after an update of the app, when the platform ended the app before it was saved, when it was
  not worth keeping (ENG-38), or when a lock had to give its save up (LOCK-17, step 4). Under it
  one size is chosen from a list:
  - first "Automatic: up to {n} tokens on this phone", which is the default and stores nothing. The
    number is the limit the context has when it is left to itself (ENG-29), worked out with the
    reading times of MODEL-04;
  - then "Up to {n} tokens" for each fixed size: the size the context starts with, twice that, four
    times, and so on, and as the last one the most the device's memory allows the model, which is
    what the model was trained with when the memory holds that, and otherwise need not be a power of
    two.

  With 5,500,000,000 bytes of memory the list for Qwen3.5 is automatic up to 7,168 and the fixed
  sizes 4,096, 8,192, 16,384, 32,768, 65,536 and 111,616; for Peacebell it is automatic up to 9,216
  and the fixed sizes 4,096, 8,192, 16,384 and 20,480.
- **MSET-20** Every size in that list says under its name what it costs, when the catalogue knows
  the model's bytes for each token: "About {memory} of memory when full, and at worst about {time} to
  read it all again.", or for a model without known reading times "About {memory} of memory when
  full." The time is the worst case: what reading the whole context again takes when no saved
  memory can be used (MSET-19); a saved memory of a conversation is read back in seconds.
  The memory is the size times the model's bytes for each token (MODEL-04), in the platform's short
  form for an amount of bytes. The time is what the model's reading times (MODEL-04) give for the
  size, by the arithmetic of FMT-20, rounded up to whole seconds. Below 90 seconds it is said in
  seconds, "{n} seconds" (for one, "{n} second"); from there on, below 5,400 seconds (an hour and a
  half), in minutes rounded to the nearest, "{n} minutes" (the form for one, "{n} minute", exists
  and is never produced, because the least is 2); from 5,400 seconds on in hours rounded to the
  nearest, "{n} hours" (the form for one, "{n} hour", exists and is never produced, because the
  least is 2). Because reading slows as more has been read (ENG-30), the time grows much faster
  than the size. With 5,500,000,000 bytes of memory and the reading times of MODEL-04 the times
  for Qwen3.5 are: automatic (7,168) 120 seconds, "about 2 minutes"; 4,096, "about 64 seconds";
  8,192, 139 seconds, "about 2 minutes"; 16,384, 327 seconds, "about 5 minutes"; 32,768, "about 14
  minutes"; 65,536, "about 41 minutes"; 111,616, 5,988 seconds, "about 2 hours" (the last four
  extrapolated beyond the last measured length, 15,872). For Peacebell: automatic (9,216) 108
  seconds, "about 2 minutes"; 4,096, "about 36 seconds"; 8,192, 90 seconds, "about 2 minutes";
  16,384, "about 4 minutes"; 20,480, "about 6 minutes". Both figures come from the catalogue and from one
  phone, which is why the sentences say "about"; the engine itself decides with what the loaded
  model reports and with the reading times scaled to its own measurement (ENG-30, ENG-31).
  - **On Android:** `Formatter.formatShortFileSize`, which writes the amount in the user's locale
    with its unit, such as 50 MB.
- **MSET-21** A model whose context cannot grow on this device has nothing to choose, and one
  sentence under the heading instead. When the size it has is all the model was trained with
  (Boris-2, with 2,048): "This model reads at most {n} tokens of a conversation at once; that is the
  model's own limit. Beyond it, the oldest messages are left out of an answer." When the device's
  memory is the reason: "On this phone this model reads at most {n} tokens of a conversation at
  once; the phone does not have the memory for more. Beyond it, the oldest messages are left out of
  an answer."
- **MSET-22** A size is stored the moment it is chosen and applies from the next answer (MSG-19).
  Automatic is the absence of a stored size (MSET-17). A fixed size is the user's own decision: it
  is held to the model and to the device's memory, and not to the reading time that bounds the
  automatic size (ENG-29). A size smaller than the context already is makes the next answer leave
  out what does not fit (ENG-30). Only the sizes of the list can be chosen. A stored size that is
  not in the list (the build or the device was another when it was stored) stands for the largest
  size of the list below it, or for the smallest when there is none; what the page shows as chosen
  and what the engine is given are both that size.
- **MSET-23** Under the heading "Tools", a model that does not support tools (Peacebell, Boris-2,
  Shard-2) shows "{model} does not use tools." A model that supports tools
  (Qwen3.5 0.8B) shows two
  switches, both off by default, stored urgently when toggled and invalidating any saved memory for
  that model (STORE-27):
  - "Markdown files", with the line "Lets this model list, search, read, create, edit and delete
    Markdown (.md) files in an encrypted folder inside the app, shared across models that have this
    turned on. Everything stays on this phone." Enables `list_files`, `grep_files`, `read_file`,
    `write_file`, `edit_file` and `delete_file` over the shared encrypted vault (STORE-33). Below
    the switch stands a row titled "Manage Markdown files" (click label "open Markdown files") with
    the line "View, create, edit, rename, delete, import or export .md files", opening the
    Markdown files workspace (STORE-34).
  - "Wikipedia", with the line "Lets this model search English Wikipedia and read articles
    converted to Markdown. Off by default. While on, searches and article titles this model looks
    up are sent over HTTPS to en.wikipedia.org." under the default endpoint, or
    "Lets this model search Wikipedia and read articles converted to Markdown. Off by default.
    While on, searches and article titles this model looks up are sent to {endpoint}." when a
    custom endpoint is active (MSET-24). Enables `wiki_search`, `wiki_read` and
    `wiki_grep` (and, when "Markdown files" is also turned on for the model,
    `save_article_to_local_storage`, which fetches or reads from cache a Wikipedia article's full
    rendered Markdown and saves it directly into the encrypted vault under `wikipedia/<Title>.md`
    by default or an explicit relative `.md` path without making the model reproduce the article
    via inference), converting MediaWiki HTML into clean Markdown on the device (30 s connect timeout,
    120 s read timeout, 16 MiB response cap). When the default `en.wikipedia.org` endpoint is
    active, tapping the switch on while no contact email is set opens a dialog titled
    "Wikipedia contact email",
    reading "Wikipedia is a free resource and asks clients that use its API to include a contact
    email address in request headers so maintainers can reach out if needed. Providing one is
    optional, though strongly encouraged. It is stored encrypted and sent only over HTTPS to
    en.wikipedia.org when Wikipedia tools run.", with an email field labelled "Email address
    (optional)" (placeholder "you@example.com"; invalid entries show "Enter a valid email address
    such as name@example.com."; when earlier addresses exist in the encrypted MRU history, a
    trailing dropdown button labelled "Show previously entered email addresses" offers them), plus
    "Cancel", "Enable without email" and "Save and enable" (when a custom endpoint is active,
    tapping the switch turns Wikipedia on at once without prompting for or sending an email). While
    Wikipedia is on under the default endpoint, a row below the switch titled
    "Contact email for Wikipedia headers" (click label "change contact email") shows
    "{email} · sent in User-Agent to en.wikipedia.org" when set or "None set · tap to add
    (encouraged by Wikipedia)" when unset; tapping opens the same dialog with "Cancel", "Clear
    email" (when an address is set) and "Save". Requests to `en.wikipedia.org` carry
    `ProsePlow/{version} (https://github.com/wayneworkman/prose-plow; mailto:{email})` when set, or
    `ProsePlow/{version} (https://github.com/wayneworkman/prose-plow)` otherwise (custom endpoints
    always receive the form without an email address).
- **MSET-24** Global Wikipedia settings (`settings/WikipediaSettings.kt`,
  `settings/SettingsScreen.kt`, `settings/SettingsViewModel.kt`,
  `core/.../core/wikipedia/WikipediaEndpoint.kt`). Under the heading "Wikipedia" on the main
  Settings screen, the app shows "Used by every model that has Wikipedia turned on. Defaults to
  English Wikipedia (https://en.wikipedia.org); accepts http:// or https:// MediaWiki addresses."
  followed by:
  - A text field labelled "Wikipedia endpoint" (placeholder "https://en.wikipedia.org"; trailing
    clear button described as "Use default Wikipedia endpoint" when non-empty). Accepts `http://`
    or `https://` base addresses (IPv4, bracketed IPv6, `localhost` or domain names, with an
    optional `:port` and optional base path), normalising pasted `/wiki/...`, `/w/api.php` or
    `/w/index.php` links to the MediaWiki base URL. Valid changes save as typed and clear the
    in-memory Wikipedia article cache at once; supporting text reads
    "Active: https://en.wikipedia.org (API at /w/api.php)." when default,
    "Active: {baseUrl} (API at {apiPath})." when custom, or
    "Enter a valid http:// or https:// Wikipedia address. Not saved until valid." while invalid
    (leaving the previous valid endpoint active). Whenever the field is non-empty or a custom
    endpoint is stored, an action button "Reset to default Wikipedia" restores
    `https://en.wikipedia.org` in one tap. Whenever a valid custom endpoint is active, the section
    automatically runs a two-step live connection check against it (using the build-configured probe
    query `BuildConfig.WIKIPEDIA_PROBE_QUERY`, `"Alphabet"` by default, and limit
    `BuildConfig.WIKIPEDIA_PROBE_SEARCH_LIMIT`, `1` by default; re-run automatically when trusted
    certificates change or when "Test" is tapped): Step 1 searches via `action=query`
    (showing "Search check: testing…", then green `Search check: connected (found "{title}").` on
    success, or red `Search check failed: no articles returned for "{query}".` /
    "Search check failed: {detail}" on failure), and only when Step 1 succeeds does Step 2 fetch and
    render that first article via `action=parse` (showing `Article retrieval: testing "{title}"…`,
    then green `Article retrieval: connected (read "{title}").` on success, or red
    "Article retrieval failed: {detail}" on failure). On Android 17, while a custom endpoint is configured and
    `ACCESS_LOCAL_NETWORK` has not yet been granted, the section also shows
    "Android 17 requires local network permission to reach a Wikipedia server on your Wi-Fi or LAN."
    with the button "Allow local network access" (sending a message in a chat whose model has
    Wikipedia turned on for a LAN endpoint also requests that permission first if not yet granted).
  - The "Contact email for Wikipedia headers" row (click label "change contact email"), showing the
    MSET-23 lines when `en.wikipedia.org` is active, or
    "{email} · saved for en.wikipedia.org (not sent to custom endpoints)" when set under a custom
    endpoint and "None set · sent only when using en.wikipedia.org" when unset under a custom
    endpoint.
  - A row titled "Trusted certificates" (click label "open trusted certificates"), reading
    "None trusted · inspect or trust self-signed HTTPS certificates" when empty,
    "{n} trusted certificate · inspect or manage HTTPS certificates" for one, or
    "{n} trusted certificates · inspect or manage HTTPS certificates" for several, opening the
    Trusted certificates panel (STORE-35).

## 16. Security settings (SECSET)

**Source:** `lock/SecuritySettings.kt`, `settings/SettingsScreen.kt`,
`security/ScreenshotAllowance.kt`; tests `lock/SecurityViewModelTest.kt`.

- **SECSET-01** The Settings screen is titled "Settings", has a back button described as "Back",
  and holds four groups under the headings "Models" (MSET-02), "Wikipedia" (MSET-24), "Security"
  and "About" (ABOUT-01). The Security group holds, in this order, the items below.
- **SECSET-02** The button "Change passphrase" (PASS-15).
- **SECSET-03** The switch "Unlock with fingerprint", with the line "Your fingerprint unlocks the
  encryption key through the phone's secure hardware. Turning this on or off needs your
  passphrase." (BIO-03, BIO-06, BIO-15).
- **SECSET-12** Right after it, the choice "Fingerprint works for": "15 minutes", "1 hour" (the
  default), "8 hours" or "24 hours" (BIO-18), with the line "The fingerprint unlocks the app
  for this long after it locks. After that, or after the phone restarts, the passphrase is
  needed." It is shown whether or not fingerprint unlock is on, and is built and handled as
  SECSET-04 is: the choice needs no passphrase and is stored in the lock configuration, because
  it is needed while the app is locked; if it cannot be stored, the choice shows the stored
  value again and the group says "That did not work: the phone's key store or storage reported
  an error." A new choice applies to the period that is running.
- **SECSET-04** The choice "Lock after": "Immediately", "1 minute", "5 minutes" or "15 minutes",
  with the line "Time in the background before the app locks. The time starts when the phone
  reports that the app has left the screen, a fraction of a second after you leave it: if you
  come straight back within that moment, the app is still open, also with Immediately. It is
  always locked after a restart." The choice needs no passphrase and is stored in the lock
  configuration, because it is needed while the app is locked. If it cannot be stored, the
  choice shows the stored value again and the group says "That did not work: the phone's key
  store or storage reported an error."
- **SECSET-13** Right after it, the choice "Delete messages after": "1 day", "7 days" (the
  default), "30 days", "90 days" or "Never", with the line "Messages older than this are
  deleted from this phone whenever the app runs, also while it is locked. A question and its
  answers go together, up to a day early (3 hours with 1 day)." (CHAT-22). No passphrase is
  asked for. The setting itself is stored encrypted with the settings, and a readable copy in
  the lock configuration (FMT-06) for what is deleted while the app is locked (STORE-22); the
  copy is written first, and if it cannot be written nothing changes, the choice shows the
  stored value again and the group says "That did not work: the phone's key store or storage
  reported an error." A choice that deletes messages now (a shorter limit, or any limit after
  "Never") first asks: title "Delete older messages now?"; text "Messages older than {limit}
  will be deleted now, and from then on every message when it reaches that age. A chat left
  without messages is deleted. This cannot be undone."; buttons "Delete" (in the colour for
  errors) and "Cancel", which leaves the setting as it was. Any other choice applies at once.
  The default of 7 days is only ever taken from settings that were read and do not name a
  limit. When the limit cannot be known from the settings (there is no settings file, it cannot
  be read, or the stored value is not one of the choices), the readable copy in the lock
  configuration is the limit for everything the unlocked app does and shows; that copy is not
  changed by it, and the settings get the limit back with their next change. So a settings
  file that cannot be read never deletes what the user chose to keep.
- **SECSET-14** Right after it, the switch "Background maintenance", on by default, with the
  line "Lets the app wake for a moment every few hours, also after the phone restarts, to delete
  what has expired. It never unlocks anything and never loads a model. Off: messages are only
  deleted when you open the app." (BG-12). No passphrase is asked for. It is stored in the lock
  configuration (FMT-06), because it is needed while the app is locked; a file without the
  field means on. Turning it on schedules the job and turning it off cancels it; if the setting
  cannot be stored, the switch shows the stored value again and the group says "That did not
  work: the phone's key store or storage reported an error."
- **SECSET-05** The switch "Finish the answer after locking" (section 6), on by default and
  stored in the lock configuration. The line under it says, when on: "On: if the app locks by
  itself while an answer is being written, the screen locks as always and the answer is
  finished behind it. Until it is finished, for at most 10 minutes, the encryption key stays in
  memory; then it is erased. Lock now always stops the answer and erases the key at once." And
  when off: "Off: when the app locks, an answer that is being written is stopped and the
  encryption key is erased at once. Turn this on to let an answer be finished behind the lock
  screen, for at most 10 minutes."
- **SECSET-15** Right after it, the switch "Keep the model's memory after locking" (STORE-28),
  on by default and stored with the encrypted settings (FMT-08), where a file without the field
  means on. The lock configuration keeps a readable copy of it (FMT-06), written from the setting
  at every unlock and whenever the switch is changed; when the settings cannot say (their file is
  missing or cannot be read, or the value in it is not a boolean) the copy is the setting, so a
  damaged or deleted settings file never turns the switch on again: with the copy saying off,
  the saved memory is deleted at the unlock and nothing is saved. No passphrase is asked for. The line under
  it says, when on: "On: what the model has read of the conversation it worked on last is saved
  when you leave the app and when it locks by itself, encrypted like the chats, so that after
  unlocking the next answer need not read it all again. It takes storage, up to about 1.5 GB,
  and a lock by itself can take up to 10 seconds longer while it is saved. Lock now never waits
  for it." And when off: "Off: nothing of the model's memory is kept, and after a lock the whole
  conversation is read again before the next answer. Turning this off deletes what was saved."
  Turning it off deletes the saved memory at once (STORE-32). Below Android 12 (STORE-30) the
  switch is off and disabled, with the line "Needs Android 12 or later: older versions leave
  copies of the model's memory in the phone's memory that cannot be erased." The number of
  seconds comes from the code, as SECSET-11 says of minutes. Its singular form is never shown,
  and reads: "On: what the model has read of the conversation it worked on last is saved when
  you leave the app and when it locks by itself, encrypted like the chats, so that after
  unlocking the next answer need not read it all again. It takes storage, up to about 1.5 GB,
  and a lock by itself can take up to {n} second longer while it is saved. Lock now never waits
  for it."
- **SECSET-06** The button "Lock now" (LOCK-16).
- **SECSET-07** The switch "Allow screenshots for 10 minutes" (PRIV-02). No passphrase is asked
  for: the app is unlocked, and the allowance opens no key. The line under it says:
  - off: "Screenshots and screen recordings are blocked.";
  - on: "On until {time}. It also ends when the screen turns off or the app is closed. While it
    is on, screenshots and screen recordings can capture your chats; the preview in the app
    switcher stays hidden. The lock screen and anything that asks for your passphrase always
    block screenshots and screen recordings.", with the time as a time of day in the user's own
    format;
  - where it cannot be offered (PRIV-07), with the switch disabled: "Needs Android 13 or later.
    On this version of Android the preview in the app switcher cannot be hidden by itself, so
    screenshots stay blocked."

  The switch follows the allowance itself and turns off on the screen at the moment the
  allowance ends. If the allowance could not be given (PRIV-08), the group says "Screenshots
  could not be allowed: the phone did not let the app watch for the screen turning off."
- **SECSET-08** A line of text in place of three switches that do not exist: "The app's content
  is always hidden in the app switcher, and the keyboard is always asked not to learn from what
  you type." There is no switch for the lock itself either.
- **SECSET-09** A place for messages of this group: the failures above, PASS-17, and "The
  passphrase was changed."
- **SECSET-10** The action "Reset app data", in the colour for errors, with the line "Deletes
  every chat and setting and your passphrase, then starts again with first-time set-up."
  (RESET-05).
- **SECSET-11** The texts of SECSET-05 and SECSET-07 take their number of minutes from the code
  and have a singular form for a limit of one minute. No build shows the singular forms of the
  two texts of SECSET-05, because that limit is 10 minutes: they are the same two sentences with
  "minute" in place of "minutes", and they are the only wording of the app that this document
  does not quote in full.

## 17. Screen capture, clipboard, keyboard and overlays (PRIV)

**Source:** `ScreenSecurity.kt`, `security/ScreenshotAllowance.kt` (`WindowSecurity`),
`MainActivity.kt`, `ui/SecureInput.kt`, `ui/UiSupport.kt`, `ui/SelectionMenu.kt`,
`ui/ObscuredTouches.kt`, `ProsePlowApp.kt`, `app/src/main/AndroidManifest.xml`; tests
`security/ScreenshotAllowanceTest.kt`, `SourceRulesTest.kt`, `ui/ObscuredTouchesTest.kt`,
`ui/SelectionMenuTest.kt`, and the instrumented tests in `app/src/androidTest/`.

- **PRIV-01** By default nothing the app shows can be captured: not in a screenshot, not in a
  screen recording, not through screen sharing. That holds from the first frame of every start,
  before anything is known about the lock.
  - **On Android:** the window flag `FLAG_SECURE`.
  - **Parity note:** a platform may offer no way for an app to refuse a screenshot or a
    recording. The property is that chat text and anything typed cannot be captured unless the
    user has allowed it for a while; where it cannot be had, that has to be said, and the
    stricter parts (PRIV-03, PRIV-04, PRIV-07) should still be provided as far as the platform
    allows.
- **PRIV-02** The user can allow screenshots and recordings of the unlocked app for 10 minutes
  (SECSET-07). The allowance ends at the earliest of: its time being up; the device's screen
  turning off; the user switching it off; a reset; the end of the app's process. Giving it again
  while it runs starts the full time afresh.
- **PRIV-03** An allowance only ever opens the unlocked app. Wherever the app is not unlocked
  (the terms flow, first-time set-up, the lock screen, both failure screens) the screen cannot be captured,
  allowance or not. Locking does not end an allowance: it has no effect while the app is locked
  and applies again after an unlock within its time, as long as the process is the same one
  (END-03).
- **PRIV-04** The dialogs of the unlocked app in which a passphrase is typed can never be
  captured, whatever is allowed: they are secure by a setting of their own and do not follow the
  screen under them.
- **PRIV-05** When an allowance ends while the unlocked app is open, every dialog and menu that
  was opened during it is built again, so that it does not stay capturable until it is closed: a
  dialog opens again under the secured screen, a menu is closed, and nothing the user was doing
  is lost. If the app cannot be seen at that moment (the screen turned off, or the app is in the
  background) this is done when it is shown again.
- **PRIV-06** Nothing about an allowance is ever stored: it exists in memory only, so there is
  nothing in any file that could turn screenshots on, and every start of the app is blocked
  again. Its time is counted on the device clock, so changing the date does not stretch it. A
  timer ends it when it is due; because a timer can be late, the deadline itself is checked
  whenever the app comes to the front and whenever it is decided whether the screen may be
  captured.
- **PRIV-07** The preview that the list of recent apps shows of the app is always hidden. No
  allowance covers it, because that picture is shown without the user doing anything.
  - **On Android:** from Android 13 the preview is switched off by itself
    (`setRecentsScreenshotEnabled(false)`). Before that only the secure window hides it, so on
    Android 12 and earlier the window stays secure and the allowance is not offered.
- **PRIV-08** The screen turning off is watched before anything is allowed. If that cannot be
  set up, nothing is allowed.
  - **On Android:** a receiver for the screen-off broadcast, registered with the application
    (not with a screen, so it works while no screen exists) and not exported.
- **PRIV-09** Every piece of text that is copied out of the app is marked as sensitive, which
  keeps it out of the preview the platform shows after a copy. That holds for the copy buttons
  and for Copy and Cut in the menu of a text selection alike, in dialogs too: every clip passes
  through one wrapper around the clipboard. If the wrapper cannot be put in place, the app stops
  at its first frame rather than let clips out unmarked. The mark only hides the preview: what
  is copied can still be read by the keyboard and by the app it is pasted into.
  - **On Android:** `ClipDescription.EXTRA_IS_SENSITIVE`, which Android 13 and later honour.
- **PRIV-10** Every text field in the app asks the keyboard not to learn from what is typed
  ("incognito" in several keyboards). It is not a setting and nothing turns it off. A keyboard
  may ignore the request.
  - **On Android:** `IME_FLAG_NO_PERSONALIZED_LEARNING`, added to every field's editor
    information, for the fields of dialogs as well.
- **PRIV-11** Nothing in the app is offered to, or saved by, an autofill service: the whole
  screen and every dialog are excluded.
- **PRIV-12** Selecting text hands it to nothing outside the app. The assistance that gives a
  selection to the system's text classifier ("smart selection") is switched off for the whole
  process, and the menu of a selection is held to a list of what is known (Cut, Copy, Paste,
  Select all): the entries other apps register for selected text (Translate, Search and the
  like), the classifier's suggestions and autofill are left out, and an entry of a kind a later
  version of the text library adds is dropped until it has been looked at.
- **PRIV-13** A tap is discarded while another app's window covers the place that is tapped, on
  the app's screen and on each of its dialogs and menus, and also while another app's window
  overlaps any part of the window before the app is unlocked or on any dialog or menu, so that an
  overlay cannot pass a tap through to a button the user does not see or frame a cutout around one.
  The system's own bars and the keyboard do not count
  as covering. An overlay of another app that covers the whole screen (a screen dimmer, a colour
  filter) therefore stops every tap while it is active, and the app says why: "Another app is
  drawing over Prose Plow, so taps are ignored. Close or pause that app to go on." The message
  is not repeated more often than once in 10 seconds, and it is not shown for a tap within 4
  seconds of one of the app's own pop-up messages, because those are overlays too.
  - **On Android:** `filterTouchesWhenObscured` on the root of the content and of every dialog
    and menu window, together with `FLAG_WINDOW_IS_PARTIALLY_OBSCURED` filtering while not
    unlocked and on every dialog and menu (leaving picture-in-picture usable during unlocked
    chat), all wired to the same rate-limited notice.
  - **Parity note:** where the platform lets no other app draw over this one, there is nothing
    to do.
- **PRIV-14** Another app cannot place one of its screens into this app's task and so come up in
  place of the lock screen.
  - **On Android:** the one activity has an empty task affinity, which on Android 9 and 10
    takes away the documented way of "task hijacking"; Android 11 and later prevent it
    themselves. The activity is the only component the app exports. The background service is
    not exported, the app declares no broadcast receiver, and a library adds one receiver that
    other apps cannot call. No build contains the interface library's preview activity.
- **PRIV-15** What the app shows or stores as a technical detail of a failure never contains
  text of a conversation, a prompt or a key: it is the name of the kind of failure, a status
  code, or a place in the code.
- **PRIV-16** The app causes no network traffic through another process either. The library
  initialiser that would ask a system service for a downloadable emoji font is removed, because
  that request would be made by another process on the app's behalf, which the lack of a network
  permission does not prevent.

## 18. Background work and notifications (BG)

**Source:** `background/AnswerWork.kt`, `background/AnswerService.kt`,
`background/AnswerNotifications.kt`, `background/MaintenanceJob.kt`,
`background/MaintenanceSchedule.kt`, `security/AppLock.kt` (`startMaintenance`),
`MainActivity.kt` (`askForNotificationsOnce`), `ProsePlowApp.kt`,
`app/src/main/AndroidManifest.xml`; tests `background/AnswerWorkTest.kt`,
`background/MaintenanceScheduleTest.kt`, `security/AppLockTest.kt`, `AppSessionTest.kt`,
`SourceRulesTest.kt`.

- **BG-01** An answer goes on being written when the app is put in the background or the
  device's screen turns off, and the app's own lock happens on time while the app waits out of
  sight (BG-16). For that, the app keeps its process alive and the processor awake for exactly
  as long as there is something to finish or to wait for.
  - **On Android:** a foreground service of the type "special use" (required from Android 14;
    no named type describes running a model on the device, and the manifest states the use),
    with a partial wake lock that is taken with a limit of 2 minutes and renewed every minute,
    so that it can never be left held. The service is started as an ordinary service while the
    app is in front, or at the moment it leaves the screen (BG-16), and puts itself in the foreground the moment it is created; it is not
    started with `startForegroundService`, because a service started that way that fails to
    reach the foreground can only stop by crashing the app. It counts as running only from the
    moment the system confirms that it is in the foreground (a `startForeground` that returns
    without effect is a refusal) until it says, before leaving the foreground, that it ends.
    Each time it renews its wake lock it asks the system whether it is still in the
    foreground, and ends if it is not.
- **BG-02** The keep-alive begins when an answer begins to be written while the app is in front,
  when the app leaves the screen unlocked with its lock pending, or when it locks by itself at
  the moment it leaves the screen ("Immediately", BG-16); the platform lets it be started from
  nowhere else. It ends by itself at the moment no answer is being written any
  more, no lock is pending and no session is still ending behind the lock: it is held until the
  data key has been overwritten, so that the process cannot be put to sleep on its way there.
  An answer that ends while the app is out of sight and still unlocked therefore leaves it
  running until the lock has happened. If it was refused or lost while an answer is still being
  written, it is asked for again when the app comes back to the front.
- **BG-03** If the platform refuses the keep-alive, does not grant it although it raised no
  error, or the user has restricted the app's background use, the answer is written all the
  same, as far as the system lets the process run, but it is not finished behind the lock: the
  app's own lock stops it (LEASE-01, LEASE-09). A refusal is recorded at once, so nothing goes on
  counting on a keep-alive. A keep-alive that the platform stops while an answer is being
  finished behind the lock ends that session at once (LEASE-03).
- **BG-04** While the keep-alive runs, a notification says why, in one of three fixed sentences
  and nothing else: "Writing an answer…" while an answer is being written (in front, out of
  sight or behind the lock), "Unlocked; it locks itself when its time is up." while only the
  pending lock of BG-16 is waited for, and "Locking the app…" while only a session that is
  closing after the lock is (which, with the model's memory being saved, can take seconds). The
  sentence changes in place when the reason does (an answer ends while the lock is pending; the
  lock happens during an answer; the lock has happened and its session is closing). It is silent, is marked as ongoing and
  carries no badge. In the system's settings for the app's notifications its kind is named
  "Running in the background". It is gone with the keep-alive.
- **BG-05** The keep-alive does nothing itself: the answer is written by the unlocked session.
  It takes no commands, cannot be started by another app, and is never restarted by the system:
  if the process dies, the answer died with it and the next start of the app is locked.
- **BG-06** When the model has finished an answer by itself (it ended its turn, reached a stop
  string or reached its length limit) while the app is not in front, a second notification says
  "Your answer is ready."; its kind is named "Answer ready". It is not shown for an answer that
  was stopped or that failed, it is taken away when the app comes to the front, and it goes away
  when tapped.
  - **On Android:** two notification channels, the first of low importance and the second of
    the default importance.
- **BG-07** Each notification is one fixed sentence. No word of an answer, no title of a chat
  and no name of a model ever goes into one; there is no second line, no action button and no
  picture. The code that builds them has no access to a chat, and a test that reads the sources
  fails if a notification is ever given a text with something filled in.
- **BG-08** Tapping either notification opens the app as its icon does: at the lock screen if it
  is locked.
- **BG-09** The app asks once whether it may show notifications: at the first answer that is
  started while the app is on screen. That it asked is recorded, in the encrypted settings and
  before the question is shown, so it is never asked a second time, whatever the answer was.
  Without the permission everything else works the same, the keep-alive included; the
  notifications are simply not shown.
  - **On Android:** a foreground service runs without the permission; its notification is then
    not shown in the notification drawer, and the platform still lists the app among the active
    apps (Android 13 and later).
  - **On Android:** the question exists from Android 13; on earlier versions nothing is asked
    and the notifications are shown.
- **BG-10** Out of sight the platform gives the app fewer and slower processor cores, and the
  engine adapts its threads by itself (NAT-03). On the phone that was tested, reading the
  conversation into the model was about a quarter slower in the background, and writing the
  answer was as fast as in front.
- **BG-11** The app asks for seven permissions: four for finishing an answer and keeping the
  lock's time out of sight (the foreground service, its type, notifications, and keeping the
  processor awake), one that keeps the background maintenance job scheduled across restarts of the
  device (BG-12, DEC-43), `INTERNET` solely for MediaWiki API GET requests to the configured
  Wikipedia endpoint while a model's Wikipedia tool is switched on and for user-initiated TLS
  certificate inspection in Settings (MSET-23, MSET-24, STORE-35, BUILD-01), and
  `ACCESS_LOCAL_NETWORK` (a runtime permission on Android 17, off until requested when the user
  configures or inspects a local-network MediaWiki endpoint, DEC-60). Libraries add three more: two
  for the use of biometrics, and one private permission of the app's own that guards its internal
  receivers.
  - **Parity note:** computing for minutes while the app is not on screen, or while the screen
    is off, is restricted on some platforms. The properties to preserve: an answer the user
    asked for is not lost by leaving the app if the platform allows it to go on; the user can
    see that the app is working; and a notification never says anything about the content.

- **BG-12** While "Background maintenance" is on (SECSET-14), a job runs about every 6 hours,
  also after the device restarts, in which the app deletes what has expired without the key
  (STORE-22). It is scheduled when a passphrase is first set up and at every start of the lock
  while the switch is on, so that an update or a schedule that was lost puts itself right; a job that is already scheduled as it
  should be is left as it is, so the next run is not put off. Turning the switch off cancels it,
  and with no passphrase set up (after a reset) it is cancelled too: then nothing of the app runs
  at start-up or in the background. The job never unlocks anything, never touches a key, never
  loads a model and shows no notification.
  - **On Android:** the platform's job scheduler (no library): one periodic job of 6 hours,
    persisted across restarts (which needs `RECEIVE_BOOT_COMPLETED`), run by a job service that
    is not exported and that only the system may bind (`BIND_JOB_SERVICE`). The platform
    decides when within each period a run comes, may put runs off or stop them for an app that
    is not used, cancels the job when the app is force-stopped, and runs nothing before the
    device's first unlock after a restart, because the app's files are not readable until then.
    On the phone that was tested (Android 17), a run that was forced while the app was locked
    and not running started the process, was recorded by the platform as finished by the app
    after about half a second, and the process had ended a moment later; under the limit of 7
    days it deleted a file dated 8 days back and left one dated 1 day back.
- **BG-13** A run that starts the app's process: the process starts and the lock starts as it
  always does (LOCK-22), which runs the clean-up under the lock's own serialisation. The run
  waits for that start to end and does nothing more, so the clean-up is not done twice. A run
  in a process that was alive already (the app is open, or a session is alive behind the lock)
  asks the lock for the same clean-up, which waits its turn behind the lock's other work; with a
  session alive it only stores the trusted time (CHAT-24).
- **BG-14** A run holds the process until its work is done: until then the process is not ended
  (END-01). Then the platform is told the job is finished, and the hold is let go only after
  that has reached the platform, never in the same step; then the process is looked at again,
  so it ends exactly as it would have without the job (locked and out of sight, it ends at
  once). Ending the process first would make the platform see a job die unfinished, count it
  as failed and run it again sooner. A run the platform stops early, or one still going when its
  service is taken down, is not reported as finished and lets go of the process at once; a run
  holds it at most once and lets go of it at most once.
  - **On Android:** `jobFinished` only queues the platform's own message on the main thread;
    the hold is let go from a message posted to the same thread after it, so the platform's
    message is handled first. No delay is involved, only the order of the queue.
- **BG-15** Opening the app during a run changes nothing for either: the lock screen comes up
  as at any start, a passphrase is checked once the lock's start (and its clean-up) is done, and
  the process is not ended while the app is on screen.
- **BG-16** The keep-alive of BG-01 also runs while the app is unlocked and out of sight with
  its lock pending (LOCK-11, LOCK-13): from the moment the app leaves the screen with a time
  other than "Immediately" until that lock has happened or the app is back on screen. With
  "Immediately" the app locks at the moment it leaves the screen, and the keep-alive is started
  at that same moment for the closing of the session, which saves the model's memory and can
  take seconds (LOCK-17, step 4), provided that closing would keep anything at all (LOCK-17):
  when it would not (SECSET-15 off, below Android 12, no model loaded, no conversation held, or
  its memory on disk already as the engine holds it), the session is closed as "Lock now"
  closes it, at once, and no keep-alive, notification or wait comes of it. Otherwise that
  closing waits, for at most 5 seconds, to hear whether
  the keep-alive runs, and is unattended (it saves) only if it does, immediate (it saves
  nothing, and the key goes at once) if the platform refuses it or does not answer in time. So
  with "Immediately" the notification shows "Locking the app…" for the seconds the closing
  takes. It is the same keep-alive, with the same wake lock and the same notification (BG-04);
  one that is already running for an answer simply goes on. When the lock happens, the
  keep-alive is held until the session it ended is closed and its key overwritten, or, while an
  answer is still being written, for the session finished behind the lock on the usual grounds
  (LEASE-01), and then the process ends (END-01). If the platform refuses it, or later stops it
  or takes it out of the foreground, nothing else changes and nothing asks for it again until the
  app next leaves the screen: no session is left alive behind the lock on its strength, the lock
  by itself closes as "Lock now" does and saves nothing (LOCK-13), a save that a closing is
  making when it ends is stopped at once (LOCK-17, step 4), and the lock is made up for
  as LOCK-13 describes. "Lock now" needs no keep-alive and asks for none; it and a reset end the
  pending lock as they end the session, and the keep-alive goes with it once the key is gone.
  The setting of SECSET-05 and the permission to show notifications (BG-09) change nothing
  about it.
  - **On Android:** the service is started from within the activity's `onStop`, in the same
    call that starts the lock's timer, or, with "Immediately", that locks. The platform allows a foreground service to be started
    while the app has a visible screen and, from Android 12, for a grace period after its last
    one was hidden (5 seconds by default); on Android 9 to 11 for as long as the app has not
    become idle in the background, about a minute. A start the platform refuses is a refusal
    like any other (BG-03); with the app's background use restricted, the platform returns from
    `startForeground` without putting the service in the foreground, which is recognised as a
    refusal. The wake lock is taken for 2 minutes at a time and renewed every minute while the
    service is in the foreground, so it covers the longest pending lock (15 minutes) and the 10
    minutes of LEASE-03 after it, and is never held more than 2 minutes beyond the service. On
    the phone that was tested (Android 17) the service was in the foreground 3 seconds after
    the app had left the screen, allowed by that grace period; with a lock after 5 minutes the
    process was not frozen at any point and had ended 300 seconds after the app left the
    screen, the lock done.

## 19. The inference engine (ENG)

**Source:** `core/src/main/kotlin/us/theworkmans/proseplow/core/engine/` (`LlamaEngine.kt`,
`InferenceEngine.kt`, `GenerationEvent.kt`, `ContextBudget.kt`, `ContextPolicy.kt`,
`PromptTokeniser.kt`, `ReplyAssembler.kt`, `StopStringMatcher.kt`, `Utf8Assembler.kt`,
`EngineError.kt`, `NativeLlama.kt`, `MemoryVault.kt`), `DeviceMemoryGauge.kt`, `background/MemoryPressure.kt`; tests
in `core/src/test/kotlin/us/theworkmans/proseplow/core/engine/`,
`background/MemoryPressureTest.kt`.

The engine is plain code above a narrow native interface: every decision about a reply is made
here, and the native side only carries out single operations (section 20). The behaviour below
is what a port has to reproduce, whatever it is written in.

- **ENG-01** The engine holds one loaded model and the memory of one conversation. Replies never
  overlap: a second request waits until the first has ended.
- **ENG-02** The engine assumes nothing about who is calling: no screen, no lifecycle, no
  particular thread. A reply is a stream of events that anything can consume.
- **ENG-03** The events of one reply, in order: notices about the size of the context, if it changed
  or could not change as needed (that it was made larger, with the old size, the new size and
  whether the conversation is read again, ENG-28; that it could not be made as large as needed, with
  the size that is now the limit and the reason, ENG-33); at most one notice that the oldest
  messages were left out (ENG-04); progress of reading the prompt, as tokens read of tokens in all,
  the first of which already counts what was still in memory; pieces of text; a replacement of the
  text when the model took something back (ENG-17); and exactly one end, which is either "done" with
  the reason, or a failure. Nothing follows the end.
- **ENG-04** When the conversation and the room reserved for the reply do not fit together into the
  model's context even at the limit that context may grow to (ENG-29), the oldest whole turns are
  left out, and no more of them than needed. Below the limit the context is made larger instead, and
  nothing is left out (ENG-28). A turn is a message of the user with everything up to the next
  message of the user. The system prompt is always kept, and so is the last turn: the latest message
  of the user and anything after it, such as a partial answer that is being continued. The room
  reserved for the reply is the longest reply asked for, but never more than half of that limit and
  never more than 4,096 tokens (FMT-16).
- **ENG-05** When only the last turn is left and it still does not fit with the full reserve, it is
  sent as long as at least 16 tokens remain for a reply (or the longest reply asked for, if that is
  less), and the reply then gets whatever room is left. If not even that remains, no reply is begun
  and the request fails as "too long", with the number of tokens the shortest possible prompt needs
  and the limit of the context (MSG-14).
- **ENG-06** The conversation is rendered again from the start of what is sent for every
  request; the model's memory is never shifted or edited in place.
- **ENG-07** The engine reuses what the model's memory already holds. It keeps a copy of the
  tokens in that memory; the longest common beginning of that copy and the new prompt stays, and
  only the rest is read. So a next turn reads only what is new, answering again goes back to
  just before the reply, an edit goes back to the common beginning, and showing another
  conversation keeps only what the two have in common. At least the last token of the prompt is
  always read afresh, because the model's prediction only exists after reading. A memory read back
  from a saved image (ENG-39) is memory like any other: the first request after it keeps the common
  beginning by these same rules. An answer the model wrote is spelled in the new prompt with the
  tokens it was written in, not encoded again, so that it agrees with the memory (ENG-46).
- **ENG-08** Removing the end of the memory is not possible for every model (NAT-08). When the
  model refuses, the engine goes back to the nearest saved checkpoint at or before the point it
  needs, and reads on from there; with no such checkpoint it clears the memory and reads the
  whole prompt.
- **ENG-09** Checkpoints of the model's memory are saved while a prompt is read, at the
  beginnings of the last messages and of the turn the model is about to write: at most 4 are
  kept, the latest ones, which covers a new turn, answering the last answer again, and editing
  either of the last two messages of the user. Checkpoints beyond a point the conversation was
  cut at are dropped. A place inside a piece of text is only used if the tokeniser really puts
  a boundary between two tokens there, which is checked, not assumed. A native side that cannot
  save a checkpoint is tolerated; it costs time, never correctness.

  A model that cannot remove the end of its memory (Qwen3.5, Boris-2; NAT-08) has two more
  checkpoints, which follow the reply while it is written: one is taken every 32 tokens of the
  reply, and the latest two are kept; the oldest of the two is dropped before the next is taken.
  The reason: a request can differ from the memory near the end of the reply, and without them
  the only checkpoint before that point is the one in front of the reply, which reads the whole
  reply again. Two such requests: "Continue" after a reply was stopped (MSG-12), whose prompt
  ends with the last token in memory, which must be read afresh (ENG-07) while the model cannot
  go back by one token; and a request whose text differs from the tokens in memory near the end
  of the reply where the model's own tokens (ENG-46) cannot be put back: the answer edited near
  its end, its trailing whitespace trimmed inside a token, a stopped reply of which the reader
  was not given the last pieces, and the first request after a memory was restored (ENG-39).
  With them, a request that differs from the memory anywhere in the last 32 tokens of the reply
  reads again at most 64 tokens and the difference (about a second for Qwen3.5), and never goes
  back to the checkpoint in front of the reply: the latest lies at or before that point, or the
  one before it does, and neither lies more than 64 tokens before it. They do not, and cannot,
  spare Qwen3.5 the second reading of an answer before the next message (about 13 seconds for
  1,000 tokens on the tested phone): its prompt format writes the turn being written with an
  empty think block and the same answer, once it is history, without one (FMT-10), so the next
  message differs from the memory four tokens before the answer's first token, before every one
  of them. That reading is done earlier instead, by the read-ahead (ENG-43). Two are needed because a reply can end just after one was
  taken, which leaves the latest behind a difference of a few tokens. They are not among the 4:
  they never take the place of a checkpoint of the prompt, and they are dropped like the others
  when the conversation is cut before them; a checkpoint of a later prompt that falls on the very
  position of one takes it over. A reply that is stopped, cancelled or cut off keeps the two
  taken last. A model that can remove the end of its memory (Peacebell, Shard-2) gets none. So at
  most 6 checkpoints are held, never more even for a moment (4 and 1 while the oldest following
  one is replaced, then 4 and 2): for Qwen3.5 6 x 19.3 MiB, about 116 MiB (4, about 77 MiB,
  before there were following ones), for Boris-2 6 x 0.36 MiB, about 2.2 MiB (1.5 MiB).
- **ENG-10** If the native memory and the engine's copy of it ever disagree in length, the
  memory is cleared and rebuilt.
- **ENG-11** The part of the prompt that is not in memory is read in chunks, with a progress
  report after each chunk and a chance to stop between chunks. The prompt is read in parts that
  end at its checkpoints (ENG-09); a part that leaves fewer than 1,024 tokens in memory is read in
  chunks of 32 tokens, and a part that ends at or beyond 1,024 tokens in the model's chunk of a deep
  read (MODEL-04): 128 tokens for a model with recurrent state (Qwen3.5, Boris-2), the session's
  whole batch of 256 for a model with attention only (Peacebell, Shard-2). The reason: every chunk
  costs time in proportion to the tokens already in memory, on top of its tokens' own cost, so small
  chunks make a long conversation slow to read (on the tested phone, with 7,168 tokens read, a token
  cost Qwen3.5 33.7 ms in chunks of 32 and 19.3 ms in chunks of 128, Peacebell 48.7 ms in chunks of
  32 and 14.5 ms in chunks of 256; with nothing read the chunk makes no difference). A model with
  recurrent state can be stopped only between chunks (NAT-07), so it gets the smaller chunk.
- **ENG-12** The reply is sampled token by token with the model's sampling values, or with the
  request's in their place, and always with the model's banned tokens. The sampler is set up
  once at the start of every reply and told where the reply began for the penalties: where
  sampling begins, or for a continued answer where its content begins in memory (FMT-15). No
  bundled model fixes the random seed, so a new one is drawn for every reply and no reply is
  reproducible.
- **ENG-13** For each sampled token, in this order: if it is the model's deletion token, it
  takes back the token before it (ENG-17); otherwise, if the model file marks it as ending a
  turn or the catalogue lists it as a stop token, the reply ends, and that token is neither
  shown nor put into the memory; otherwise its bytes are added to the reply. Then: a stop string
  in the text ends the reply; reaching the limit ends it, and the last token is then not put
  into the memory; otherwise the token is put into the memory and the next one is sampled. The
  limit is the longest reply asked for, or the room left in the context if that is less.
- **ENG-14** The text of a reply is put together from the bytes of its tokens in three steps
  that must happen in this order (FMT-17):
  1. Bytes become whole characters. A character spread over several tokens is emitted once,
     whole; bytes that cannot become a valid character are replaced by the replacement character
     and decoding carries on; a character that was never completed when the reply ends is
     dropped.
  2. Stop strings are looked for in the text exactly as the model wrote it. An ending of the
     text that could still become the beginning of a stop string is held back until more text
     settles it; the stop string itself is never emitted, in whole or in part. Text that was
     held back and never became a stop string is delivered when the reply ends.
  3. Whitespace at the very start of a new reply of a chat model is dropped. Whitespace at the
     end is delivered as written.
- **ENG-15** A request can add stop strings of its own to the model's, and the end of the reply
  says which one stopped it. The app adds none today; the ability exists for TOOL-05.
- **ENG-16** A request can ask for the last message, a partial answer, to be continued instead
  of a new reply. The prompt then ends inside that message, with no end marker and no new turn,
  and the model carries on from its last character. The events carry only the continuation. Its
  leading whitespace is kept, because there it is a real space between two words. The presence
  and frequency penalties count the whole answer, not only the continuation (FMT-15). Continuing
  an empty answer is the same as a new reply.
- **ENG-17** For a model with a deletion token: the token is put into the model's memory like
  any other and counts towards the reply's limit. What changes is the reader's view: the last
  token of the visible reply is taken back and the three steps of ENG-14 are run again over the
  tokens that remain, so a deletion can take back half of a character (the character goes, and
  can be completed differently), the end of a possible stop string, or the space that was
  dropped from the start. Deletions in a row take back one token each and stop at the start of
  what this generation wrote. The catalogue's word that a token is the deletion token goes
  before what the model file says about it.
- **ENG-18** Abandoning a reply (no longer listening to its events) stops it promptly: within
  one token while it is being written, at the next chunk while the prompt is being read (NAT-07
  says when the native side can stop sooner). The engine stays usable. A request that is
  abandoned before it started touches nothing.
- **ENG-19** The engine never throws a failure at its caller; a reply ends with one of these
  failures instead, which the chat maps to the texts of MSG-14: no model loaded; another model
  loaded than the request names; the model could not be loaded; the request cannot be rendered
  (no message of the user, a continuation of something that is not a reply, a conversation the
  model's own template rejects); the prompt is too long (ENG-05); the memory ran out although
  the budget said it would fit; the native layer failed (with its status code, NAT-12); anything
  unexpected. After a native or unexpected failure the memory is cleared and the engine is ready
  for the next request. An unexpected failure is described by its kind and its place in the
  code, never by its message.
- **ENG-20** Loading reports progress from 0 to 1 and ends either ready or failed; it does not
  throw. Loading the model that is loaded does nothing. Loading another model frees the first
  and ends a reply in flight as cancelled. Abandoning a load leaves the engine without a model.
- **ENG-21** "Forget" drops everything the engine and the native layer remember of any
  conversation and returns when that is done; the model stays loaded. A reply in flight ends as
  cancelled, with its text so far; a reply that was still waiting its turn when forgetting was
  asked for never runs. Forgetting cannot be abandoned half-way, and it does not wait for a
  consumer of events that has stopped listening. If the native memory cannot be cleared, the
  model is freed, which clears it for certain. The app calls this at every lock (LOCK-17).
  A context that had grown is back at the size it was opened with afterwards (ENG-35).
  "Forget" also deletes a saved image of the memory that the engine knows of (ENG-40), since it is
  the forgetting of a conversation that must not come back (CHAT-23). A second form, "forget and
  keep what was saved", does everything else the same and leaves the image for the next restore;
  the app's lock uses it (LOCK-17, step 5), after its save, and "Lock now" too, so that a memory
  an earlier save completed is kept.
- **ENG-22** A reply stands aside while a passphrase key is being derived (PASS-11): it pauses
  between two chunks of the prompt or between two tokens of the reply, never inside a
  computation (so while a long conversation is read, the chunk in progress, up to 128 or 256 tokens
  by ENG-11, is finished first: on the tested phone about 1.4 to 2.5 s for 128 tokens of Qwen3.5,
  and more the longer the conversation) (where its worker threads would keep the processor as busy as computing does),
  and goes on from where it was when the derivation has returned, whatever its result. A paused
  reply has not ended and loses nothing. While paused it asks at least every 25 milliseconds
  whether it should end, so stopping it, locking and forgetting all work during a pause. The
  time spent paused is left out of the speeds of ENG-23.
- **ENG-23** For every reply the engine computes the size of the prompt in tokens, how many of
  them were reused, how many tokens were written, the time for each part, how many messages were
  left out and how many deletions there were. The app shows none of this anywhere.
- **ENG-24** A system prompt that is blank is not sent. A model that was trained without a
  system message is given no system text of any kind, whatever the request holds.
- **ENG-25** A piece of text handed to the tokeniser in one call may be at most 262,144 bytes of
  UTF-8 (NAT-06). Before anything is tokenised, the oldest whole turns (as ENG-04 counts them) are
  left out until every piece of the rendered prompt is within that limit, and this is reported as
  any shortening by ENG-04 is; ENG-04 then shortens further if the context needs it. For the
  formats that tokenise each message on its own a piece is one message, so an older message beyond
  the limit is left out with its turn. For the plain-text ChatML format (Boris-2), where the whole
  conversation is one piece, the conversation sent is the longest run of the latest turns whose
  rendered text is within the limit. Only a last turn whose own text is beyond the limit (a single
  message of more than 262,144 bytes, in any format, the text-continuing one included) still fails
  the request with the native failure of MSG-14.
- **ENG-26** The size of the context is read back from the native side once the model is loaded and
  after every change of that size, not assumed from the catalogue or from what was asked for.
- **ENG-27** Every native call is made from one dedicated thread, one at a time.
- **ENG-28** The context follows the conversation. A model is opened with a context of its starting
  size (MODEL-04; ENG-36 for a device that cannot hold that). Before every reply the engine fits the
  conversation to the limit of the context (ENG-29), not to the size it has. If the prompt and the
  room reserved for the reply (FMT-16) then need more than the context has, the context is made
  larger before anything is read: to the smallest of its steps that holds them. The steps are the
  starting size, twice that, four times, and so on, with the limit itself as the last one; the step
  that is needed is taken at once, without those between. A consumer is told with an event that
  carries the old size, the new size and whether the conversation is read again (ENG-34).
- **ENG-29** The limit of a context is the smallest of the following that apply (FMT-20 has the
  arithmetic):
  - what the model was trained with: the smaller of the catalogue's figure and what the model file
    itself reports (the two differ for Shard-2, MODEL-21);
  - what the device's memory allows: as many tokens as a quarter of the device's memory holds at the
    model's bytes for each token, in whole multiples of 1,024, and never less than the starting
    size;
  - when the request names no size (the model's page says "Automatic"): the largest whole multiple
    of 1,024 tokens that the model reads from nothing within 120 seconds by its reading times
    (ENG-30), and never less than the starting size;
  - when the request names a size (MSET-22): that size, which then takes the place of the reading
    time;
  - a limit the engine has run into since the model was loaded (ENG-33).

  The reasons. The memory of a context is allocated in full when the context is created, whether or
  not a conversation fills it, so the largest context a model could have is not simply created. And
  once the app was locked and left, its process has ended (END-01) and the next answer in a
  conversation reads all of it again; left to itself the app does not let that wait grow beyond
  about two minutes, and a longer one is the user's to choose.

  With 5,500,000,000 bytes of memory and the figures of MODEL-04 the limits are 7,168 tokens for
  Qwen3.5 left to itself (the time decides: 7,168 tokens take 120 seconds, 8,192 take 139) and
  111,616 at most by choice; 9,216 for Peacebell left to itself (the time decides: 108 seconds,
  10,240 take 126) and 20,480 at most by choice (the memory decides); and 2,048 for Boris-2.
- **ENG-30** Reading slows as a conversation gets longer: for every token it reads, the model
  looks at every token already read, so a token costs more the more tokens are in memory, and the
  time to read a conversation grows much faster than its length. The reading times behind the
  automatic limit are therefore a curve: the catalogue's, measured on the tested phone (MODEL-04),
  scaled by a factor the engine has measured on this device. After every prompt of which at least
  256 tokens had to be read, taking the memory from `d0` to `d1` tokens in `t` seconds (without the
  time spent standing aside, ENG-22, and without the fitting and growing before it), the factor is
  `t` divided by what the catalogue's curve gives for reading from `d0` to `d1`, held between 0.25
  and 4; the latest measurement replaces the earlier one, and until there is one the factor is 1.
  Because the comparison is made at the depth the prompt was read at, a short prompt read deep in a
  long conversation does not make the device look slower than it is. A model whose catalogue entry
  has no reading times uses a constant speed instead, the tokens it last read divided by the time,
  and stays at its starting size when left to itself until it has read such a prompt. A context that has
  grown is not cut back by a slower measurement: while the request names no size, the limit is never
  below the size the context has, so a conversation keeps what it was given until its memory is
  cleared (ENG-35). A size the request names holds at once, also below what the context has: the
  conversation is then fitted to it and what does not fit is left out (ENG-04).
  - **Parity note:** the catalogue's reading times are those of one Android phone, with the engine
    reading in the chunks of ENG-11. A port needs curves measured on its own devices for the time
    before the first measurement, and for what the settings show (MSET-20).
- **ENG-31** The device is asked before every step. Its memory is read at the moment a step is
  decided, never remembered from an earlier one: how much the device has, how much of it is counted
  as available now, the amount at which the system itself considers memory low, and whether it does
  so now. The context's memory may then occupy at most the budget: the smaller of a quarter of the
  device's memory, and what the context holds now plus what is available above the floor. The floor
  is the larger of a fifth of the device's memory and twice the system's own low-memory amount. A
  step that costs more than the budget is not asked for; the largest size below it that fits the
  budget is taken instead, if there is one above the present size: a step, or any whole multiple
  of 256 tokens, found by halving with the loaded model's cost of each candidate (ENG-33). What a size costs is asked of the loaded model (ENG-37). The
  budget counts what the tokens of a context take (the model's bytes for each token times the
  size). The native side counts more: what a loaded model reserves whatever the size of its
  context, most of which is never touched. That part is the same before and after a step, so it is
  taken from the model's own figure for the size it has and added to the budget, and the sum goes
  to the native side with the step, which keeps the context's memory within it at every moment of
  the change. A loaded model that cannot say what a context costs is not asked for another size:
  the size it has is its limit (ENG-33).
  - **On Android:** `ActivityManager.getMemoryInfo`: the fields `totalMem`, `availMem`, `threshold`
    and `lowMemory`, read afresh for every decision.
  - **Parity note:** a platform may not say how much memory is available to all apps, or may only
    say how much this app may still take, and it may end an app that takes too much instead of
    refusing the allocation. The properties to preserve: no step is taken that the device is not
    known to have room for at that moment; room is left for everything else on the device; and the
    decision is made with a fresh reading.
- **ENG-32** While the system says that memory is low, nothing is added to a context. That is so
  when the reading of ENG-31 says it, and for 60 seconds, on the device clock, after the system has
  told the app so. The context then stays as it is for that reply, the oldest messages are left out
  beyond it (ENG-04) and the consumer is told (ENG-33). Unlike a step that could not be taken, this
  is not remembered as a limit: the next reply after the pressure has gone makes the context larger
  as usual.
  - **On Android:** `onLowMemory`, and `onTrimMemory` at the levels `TRIM_MEMORY_RUNNING_LOW`,
    `TRIM_MEMORY_RUNNING_CRITICAL`, `TRIM_MEMORY_MODERATE` and `TRIM_MEMORY_COMPLETE`, both received
    by the application object. The levels `TRIM_MEMORY_RUNNING_MODERATE`, `TRIM_MEMORY_UI_HIDDEN`
    and `TRIM_MEMORY_BACKGROUND` do not count: the first says that memory is only beginning to get
    short, and the others speak of the app's own place and not of memory. Since Android 14 a running
    app is no longer told most of these levels, which is why the reading of ENG-31 is the guard and
    these callbacks only add to it.
  - **Parity note:** a platform's memory warning takes the part of these callbacks. The property to
    preserve: for a while after a warning the app takes no more memory.
- **ENG-33** When a step cannot be taken, the size the context has becomes its limit. When the
  budget of ENG-31 does not hold the step that is needed, the context grows as far as the budget
  allows (the largest whole multiple of 256 tokens, or step, that the loaded model costs within
  it), which may be not at all, and the size it then has is the limit for that model until it is
  loaded again. This is what makes the largest sizes reachable: the loaded model counts a size
  beyond any it has created 2% higher on what that size adds (a margin in the cost of NAT-16), while the limit of ENG-29 is
  reckoned at the model's bytes for each token, so a limit at the very edge of the quarter (Qwen3.5's
  111,616 tokens with the memory of ENG-29) can cost the model just more than the budget; the
  context then grows to the largest size below the limit that fits, and that size is the limit. The same holds when the native side refuses a step, and when a larger context could
  not be created although the budget held it: the native side then sets up the previous size again,
  with what the model had read if that could be saved, or failing that a smaller size (ENG-37), and
  whatever exists is the limit. If no context exists at all any more, the model counts as not loaded
  and the reply fails as in ENG-36. A consumer is told with an event that carries the limit and the
  reason, which is either too little memory available or a context that could not be created; the
  event is sent once for a limit, not with every reply that runs into it. The conversation is then
  fitted to the limit (ENG-04).
- **ENG-34** What a step costs. The model's memory of the conversation is carried into the larger
  context, with its checkpoints (ENG-09), when the native side can do that within the budget; only
  what is new is then read (ENG-07). When it cannot, the memory comes back empty and the whole
  conversation is read again; the event of ENG-28 says which. Either way at least one token is read
  before the first token of the reply is sampled, because no prediction survives the change. Reading
  after a step is reading like any other: it reports its progress, stops between chunks when the
  reply is stopped or the app locks, and stands aside for a key derivation (ENG-11, ENG-22). The
  sampler and the threads are as they were.
- **ENG-35** The memory of a grown context is given back by clearing the model's memory, which
  returns the context to the size it was opened with. That happens:
  - at every lock, with "forget" (ENG-21, LOCK-17);
  - when a reply is asked for in a conversation that fits the starting size while the context is
    larger, and at most 1,024 of the tokens in memory could have been used for it; those are then
    read again. That is the case for another conversation, which shares only its beginning with the
    one in memory;
  - whenever the memory is cleared for another reason: the model cannot go back to the point a new
    prompt needs (ENG-08), or a reply failed (ENG-19).

  A restore (ENG-39) makes the context larger again, to what the saved memory needs, before it
  reads the memory back.

  A conversation that only became shorter (its latest message was edited, say) keeps its context and
  what was read of it until the next lock: reading thousands of tokens again would cost the user
  more than the memory is worth until then. A limit found by ENG-33 stays in force across all of
  this.
- **ENG-36** Opening a model is held to the quarter of ENG-31 alone: the tokens of a context of the
  starting size, at the catalogue's bytes for each token, must fit a quarter of the device's memory.
  What is available at that moment, the floor and the system's report of low memory (ENG-32) play
  no part in opening; they bound growth only. The system makes room for the app in front by ending
  others, and a model refused at opening leaves the user with no model at all, while a refused step
  of growth only caps the conversation. If the tokens do not fit, half the
  size is taken, and half again, as long as the half is at least 1,024 tokens. Below that the model
  is not loaded: loading ends as failed for the reason "too little memory available", which the chat
  words on its own (MODEL-14, MSG-14). The engine decides this itself, before the native side is
  asked for anything, and gives the native side no narrower budget for the opening: what a model
  reserves beyond its tokens is the same at every size and not known before it is loaded. Should
  the native side refuse a size all the same, it is asked for half in the same way. A context
  opened smaller is the starting size for everything else in this section.
- **ENG-37** What the engine asks of the native side for all this: the context the model was trained
  with; the bytes a context of a given size takes; and a change of size within a budget, which has
  three outcomes. Done: the context has the size asked for, the memory was kept with its checkpoints
  or is empty, and no prediction is ready. Refused before anything was touched (status 9): the size
  is above the trained context or costs more than the budget. Not created after the old context was
  given up (status 10): the previous size has been set up again, with its memory if that could be
  saved, or failing that ever smaller sizes, and the size read back says what exists, 0 for nothing.
  Opening takes the starting size and a budget, and answers a size beyond the budget with status 9
  without creating anything; the engine states no budget there (ENG-36). Clearing the memory returns
  the context to the size it was opened with.
  To the sampler the engine says explicitly that the penalties have no window (FMT-15), so that they
  cover the whole memory whatever size the context has.

- **ENG-38** Saving the memory. The session asks for it as STORE-28 describes. On request the engine
  writes what the model's memory holds into a vault (an interface; the app's is the store of
  STORE-24, over its second encrypted form, the sealed stream), naming the conversation by an opaque key its caller
  gives and passing it through without looking into it. The image is handed from the native session
  to the vault's own buffer piece by piece, behind the vault's own header; the engine
  adds to that header the model, the size of the context, the number of tokens, how long reading
  them again would take, and the size of the image. Every checkpoint the engine holds (ENG-09) goes
  into the image: the two that follow the last reply first, the latest first, and those of the
  prompt after them in ascending order of their lengths. The order comes back from the
  read-back, and it is how a restore tells them apart: the leading checkpoints, at most two,
  each longer than the one after it, are the following ones, and every other is the prompt's.
  So an image written before there were following checkpoints, whose checkpoints all ascend,
  restores them all as the prompt's; and of an image with no checkpoint of the prompt, only the
  latest following one is known as such. Taking a following checkpoint for a prompt's costs at
  most a longer reading, never a wrong memory. An image carries at most 8 checkpoints, which is
  also what the native session holds (NAT-06); the engine holds at most 6, so all go in. An
  image of Qwen3.5 carries up to 6 checkpoints, 116 MiB of it. A save is made only when all of these hold, and otherwise the caller is told
  which did not:
  - a model is loaded and nothing else holds the engine. When the app has left the screen a reply
    or a load in progress goes first and nothing is saved, except a read-ahead, which stops for
    the save (ENG-45); the save of a lock waits its turn;
  - the memory is not empty and is the conversation named: the latest request carried that key;
  - the memory is not marked "not to be saved" (ENG-41);
  - reading the memory again would take at least 20 seconds by the model's reading curve on this
    device (ENG-30); a model whose times nobody knows is not saved. This leaves out Boris-2 by its
    numbers (its whole context of 2,048 tokens reads in about 7 seconds on the tested phone), not
    by its name, and in practice Shard-2, which has no curve and whose whole context of 4,096
    tokens reads in seconds at the speed measured on that phone;
  - when the app has left the screen: reading again what is new since the last save would take
    more than 10 seconds. The lock's own save does not ask this.

  The memory is only read: whatever the outcome, it, its checkpoints and the prediction are as they
  were. A request that arrives while a save runs stops it at its next piece and then runs; so do
  forgetting, unloading, loading another model and abandoning the save. The image becomes the
  vault's only when its last piece was written and the vault was told to keep it.
- **ENG-39** Restoring the memory. The session asks for it as STORE-31 describes. After a model is loaded
  and before the first request of a conversation, the engine asks the vault what it holds. An
  image of another model is deleted. An image of another conversation is kept and waits: the next
  request deletes it, unless a restore for its own conversation comes first. An image of this
  conversation is read back: whatever the memory held is cleared; the image must still be worth
  keeping by ENG-38 on this device and the memory must not be marked (ENG-41); the context is given
  the size the image was saved at, or the smallest step that holds its tokens, through the same
  growth and memory checks as for a request (ENG-28, ENG-31, ENG-33), with nothing to carry over
  and within the size the user chose, if any; then the image is read through the vault's buffer.
  The tokens the native session reports and its count of the memory must both equal the header's
  count, and every checkpoint must lie within the memory; the engine then takes its copy of the
  tokens and its list of checkpoints from what came back: the ones that followed the last reply,
  and of the prompt's the latest 4 (ENG-09, ENG-38). From then on the
  memory is ordinary memory (ENG-07, ENG-08); since no prediction survives, at least one token is
  read before the first token of the reply. Any failure at any point (the vault's checks, a context
  that cannot be made large enough, an import that fails or that the vault stops by refusing a
  piece, counts that disagree) ends with an empty memory, the image deleted, and the
  conversation read again at the next request. Two endings say nothing against the image and
  keep it, also with an empty memory and the conversation read again: the vault cannot tell now
  (its key was destroyed by a lock, its storage did not answer; STORE-25), before the restore,
  as it begins or in the middle of reading; and the restore was stopped by forgetting, unloading,
  loading or the caller. The image then waits as one of another conversation does: a restore of
  its own conversation reads it, the next request deletes it, "forget" and unloading delete it,
  and "forget and keep what was saved" lets go of it. A restore over a memory that already holds the same
  conversation keeps that memory, and deletes the image unless it is the one the engine wrote from
  it.
- **ENG-40** A saved image is only ever the beginning of the memory the engine holds, or waits for its
  restore. The engine therefore deletes it whenever the memory is cleared or cut back below the
  image's length (answering again, an edit, a changed system prompt, a reply that failed, a context
  that could not carry its memory, ENG-34), when a request names another conversation or none,
  when another model is loaded or the model is unloaded, and at "forget" (ENG-21). Only "forget and
  keep what was saved" leaves it, for the restore after the next unlock. A failed deletion is not
  retried by the engine; the app's own checks of the conversation are to catch the file before it
  could be restored.
- **ENG-41** "Not to be saved". A caller that has removed messages from a conversation (expiry,
  CHAT-23) marks the memory at once, from any thread and also while a reply runs. The app marks
  at every prune of a chat whose conversation the engine may hold (it was given that chat's
  latest request, or is reading its memory back), before any request is built; a prune of
  another chat marks nothing, so that it does not cost the conversation held its save. From then on no
  save is made and no image is restored until the memory has been emptied by a request made after
  the mark, by "forget", or by loading or unloading a model. A request made before the mark may
  still hold the removed messages, so its own clearing of the memory does not lift it.
- **ENG-42** What a screen can show of a restore, without any text of the conversation: that one is in
  progress, and that it ended with the conversation restored (with the number of tokens that need
  not be read again) or to be read again. Forgetting and loading another model return it to
  nothing to show.
- **ENG-43** Reading ahead. On request, after an answer, the engine reads the conversation into
  the model's memory as the next new message will find it, so that that message reads only
  itself. It is given the conversation as a request for the next message would carry it, ending
  with the answer, and adds an empty message of the user in place of the next one. It renders
  and tokenises that as a request does (ENG-06), keeps of the memory what a request would keep
  (the longest common beginning, ENG-07, or the checkpoint before it, ENG-08), reads up to the
  beginning of the placeholder, saving the checkpoints a request would save on the way (ENG-09),
  and keeps a checkpoint where the placeholder begins. It samples nothing and emits no events;
  its caller learns whether it read, was stopped on the way, failed after it had changed the
  memory (which is then emptied, ENG-44), or did nothing and why. The
  checkpoint at its end counts as one that follows a reply, so it takes the place of none of
  the 4 of the prompt, and the next request takes it over as the checkpoint of the boundary it
  stands at, where the message the user then sends begins: editing that message goes back to
  it. For Qwen3.5 it reads the earlier answer in its history form (FMT-10), spelled with the
  tokens the model wrote it in (ENG-46), as the next request will spell it. It does not keep the
  state at the end of the answer for "Continue": once the memory goes back and reads the other
  form, a checkpoint of that end no longer describes the memory, and restoring it would be
  refused or would mix two conversations. "Continue" after a read-ahead therefore reads the
  answer again; that is why an answer that can be continued is read ahead only once a new
  message is begun (CHAT-25).
- **ENG-44** What a read-ahead may do. It does only what the next request would do anyway:
  - when the conversation as rendered begins with everything the memory holds, it does nothing at
    all (Boris-2, whose format writes an answer the same way before and after and whose answer
    is spelled with the tokens it was written in, ENG-46, and a conversation already read
    ahead). The one exception is the memory a read-ahead that was
    stopped part-way left, as long as nothing but a save has had the engine since: it is a true
    beginning of the conversation in its history form, so the next request would keep all of it
    and read on, and the next read-ahead reads on from there to where the next message begins;
  - it never clears the memory: where a request would have to clear it (no checkpoint at or
    before the common beginning), it does nothing. A stop, whatever its reason and even when the
    reason has gone away again by the time the native side returns (the gate opened again),
    leaves the memory as far as it had read and clears nothing. Only a failure of the native
    side once it has begun to change the memory empties it, as for a failed request, and its
    caller is told so; a failure before that changes nothing;
  - it never makes the context larger and never leaves turns out: when the conversation and the
    room for the next reply (ENG-04) do not fit the context as it is, under a size the user
    chose for it if that is smaller, it does nothing;
  - it does nothing for a model that continues text, for a conversation other than the one in
    memory (its key, as for ENG-38), for an empty memory, and when the tokeniser puts no
    boundary where the next message begins.
- **ENG-45** A read-ahead gives way. A request, "forget" (and so the lock), loading or unloading
  a model, a save of the memory of either kind, a restore, the generation gate closing (ENG-22)
  and its caller giving up each stop it at the end of the chunk it is reading: the engine asks
  between chunks (the native side may ask inside one as well, but for Qwen3.5 it stops only
  between chunks), so what comes first waits for up to one chunk of ENG-11, up to 128 tokens for
  Qwen3.5 once the part being read leaves 1,024 tokens or more in memory, about 1.4 to 2.5 s on
  the tested phone. One that is asked for before the read-ahead has begun, or has had the
  engine since the read-ahead was asked for, makes it do nothing. It never waits at the gate.
  Read-aheads do not overlap: one asked for while another holds the engine waits for that one
  to let go and then does what is left of its own (nothing after a read-ahead that read up to
  the same place, the rest after one that was stopped). What a stopped read-ahead had read
  stays: it is a true state of the memory and the beginning of the next prompt. A
  save when the app leaves the screen does not answer "busy" because of a read-ahead (ENG-38): it
  waits the chunk for the read-ahead to let go, and saves what it had read; the save of a lock
  does not wait behind it either. A read-ahead that goes back below a saved image deletes the
  image (ENG-40), as every going back does; a save after it holds the history form, so that
  after a lock and a restore the next message reads only itself.
- **ENG-46** The model's own tokens for its answers. A tokeniser of the kind these models use has
  more than one way to spell most texts, and a model may sample any of them; the text of an
  answer, tokenised again for the next prompt, then differs from the memory somewhere inside the
  answer, and a model that cannot remove the end of its memory goes back to a checkpoint before
  that point (ENG-08) and reads the rest of the answer again. Measured on the tested phone: an
  answer of Qwen3.5 stopped after 400 pieces differed 142 tokens before its end, and "Continue"
  read 408 tokens again. So the engine keeps, for every answer the model wrote in the
  conversation in memory, the tokens it sampled (those of a continued answer's earlier text
  included, as the memory holds them) and the answer's text as it was given out, and spells an
  answer of a later prompt with them wherever they fit:
  - the place is an assistant message as the prompt format renders it (in the turn being
    continued for "Continue", in its history form otherwise, which for Qwen3.5 differ by the
    think block; FMT-10), and its text must be a beginning of what the model wrote: the whole of
    it, the same less its trailing whitespace once the format trims it (FMT-09), or the same
    less pieces a stopped reader never received;
  - the longest run of the model's tokens that spells a beginning of that text and ends between
    two characters is put in, and whatever is left of the text after it is encoded with the rest
    of its piece of the prompt; whitespace dropped from the start of a new reply (ENG-14) is
    passed over when it is whole tokens, and the last token of a reply that was sampled and not
    put into the memory (the length limit, a stop during its reading) counts too, because its
    text is part of the answer;
  - the text of the prompt is the same either way, only its spelling changes, and only into one
    the model produced. Where the prompt encoded throughout would have a longer beginning in
    common with the memory, it is used instead.
  Nothing is kept or used for a request that names no conversation, for an answer the model took
  something back from (ENG-17), or when a continued answer does not begin between two tokens.
  An answer that was edited (its text no longer what was written), another conversation, a
  memory that was cleared or read back from an image, and another model all fall back to
  encoding the text, which reads what it read before. The tokens are kept only for the
  conversation in memory; they are overwritten and let go of when the memory is cleared other
  than by a request that rebuilds it from its own prompt (ENG-08, ENG-10, ENG-21), when a memory
  is restored (ENG-39: an image does not carry them), when a model is loaded or unloaded, when a
  request names another conversation or none, and, one by one, when a request no longer carries
  the answer they spell (answered again, edited, left out). With them, "Continue" after a stopped
  or cut-off answer reads only what the memory lacks, one token when the reader was given every
  piece and the model took the last of them in before it stopped, and otherwise at most the two
  intervals of ENG-09; for Boris-2 the next message after an answer reads only itself, and the
  read-ahead finds nothing to do (ENG-44). For Qwen3.5 the next message still reads the answer
  again in its history form (ENG-09); the read-ahead does that earlier, and spells it the way
  every later prompt will, so the turns after it read no earlier answer again.

## 20. The native session (NAT)

**Source:** `native/README.md` ("The generation session", "Forgetting", "On the phone"),
`native/session/include/proseplow_session.h`, `native/session/src/session.cpp`,
`native/session/src/state_stream.cpp`,
`native/lib/include/proseplow_native.h`,
`llama/src/main/kotlin/us/theworkmans/proseplow/llama/CpuTopology.kt`, `NativeEngine.kt`,
`native/patches/`, `native/llama-ext/`; tests `native/session/tests/`, `native/tests/`,
`llama/src/test/`, `llama/src/androidTest/`.

Nothing under `native/` needs Android: it is plain C and C++ over llama.cpp, built and tested on
an ordinary desktop machine, so the same code can be compiled for another platform.

- **NAT-01** The native session is one loaded model with one context holding one conversation,
  driven call by call. It decides nothing: it never renders a prompt, looks for a stop string,
  shortens or shifts the context, chooses a sampling default or retries.
- **NAT-02** It is built on llama.cpp at a pinned commit with five small patches, of which only
  the core library is built and linked (BUILD-02). The project adds three model architectures
  that llama.cpp does not have (`peacebell`, `boris2`, `shard2`) and, for the Peacebell
  tokeniser, a front-end that reproduces the model's reference tokeniser exactly and keeps the
  chat markers typed in a message as ordinary characters.
- **NAT-03** Threads. One thread runs on each of the fast cores of the processor, pinned to it,
  when the system allows that; otherwise a smaller number of threads runs without pinning. The
  fast cores are those whose capacity, as the kernel ranks it, is at least 60% of the largest,
  or, on a multi-tier processor where fewer than 3 cores reach 60% (such as a single prime core
  above mid and little clusters), at least the larger of 40% of the largest and twice the
  smallest, up to 6 of them; without pinning there is one thread fewer than fast cores, and never
  fewer than 2; when the capacities cannot be read, the count is two fewer than the processors,
  kept between 2 and 4. Which of the two arrangements applies is decided again before every chunk of
  a computation, because the platform moves a background app to other cores in the middle of a
  long prompt (BG-10). This is a choice of the implementation; what must hold everywhere is that
  two computing threads never share one core, which was measured to slow a prompt by more than
  ten times.
- **NAT-04** The compute back end is built once for each generation of processor instructions,
  and the best one for the device's processor is chosen when the engine first starts.
- **NAT-05** Only the processor is used: no layer is given to a graphics processor.
- **NAT-06** Every size that arrives from outside is held to a limit before anything is
  allocated for it, and a value beyond its limit comes back as a failure, not as a crash:

  | Size | Limit |
  | --- | --- |
  | Context | the context the model was trained for (2,048 tokens for Boris-2, 32,768 for Peacebell, 262,144 for Qwen3.5); below that, a budget in bytes that the caller states: the session computes what a context of the size costs and refuses it before anything is allocated when it costs more (NAT-16) |
  | Tokens read in one go | 32,768; the app uses 256 |
  | Text tokenised in one call | 262,144 bytes |
  | Checkpoints held at once | 8; the engine keeps 4, and two that follow a reply (ENG-09) |
  | Banned tokens | the size of the vocabulary |
  | A model inside a larger file | its header and every tensor must end within the length given |

- **NAT-07** Stopping. For a model whose memory is attention only (Peacebell, Shard-2) a
  computation that is under way stops within about a millisecond, and the interrupted chunk is
  taken out of the memory again. A model with recurrent state (Qwen3.5, Boris-2) cannot give an
  interrupted chunk back, so it is only asked between chunks and a stop waits for the chunk in
  progress: at most about half a second on the phone that was tested for a chunk of 32 tokens, and
  for the chunk of 128 tokens of a deep read (ENG-11) about 1.4 s with nothing read and about
  2.5 s with 7,000 read for Qwen3.5, more the longer the conversation. A lock waits for it too.
- **NAT-08** Removing the end of the memory. Peacebell can. Qwen3.5 and Boris-2 cannot: they
  answer "no" with the memory untouched, and a checkpoint is restored instead. Shard-2 can,
  except after a checkpoint has been restored and the cut would need more of its window than is
  still held; the session then answers "no" itself rather than produce wrong predictions.
- **NAT-09** A checkpoint is the part of the model's state that cannot be recomputed by cutting,
  kept in native memory with the length it belongs to: next to nothing for Peacebell, 381,700
  bytes for Boris-2, about 20 MB for Qwen3.5, up to about 8.4 MB for Shard-2; the engine holds
  at most 6 (ENG-09), about 121 MB (116 MiB) for Qwen3.5 and 2.3 MB (2.2 MiB) for Boris-2. After a restore at
  least one token has to be read before sampling, because a checkpoint holds state, not
  predictions.
- **NAT-10** Sampling follows a fixed order and computes the penalties itself, so that each
  penalty covers what it covers where the model's settings come from (FMT-15). The sampler is
  never asked to choose among nothing: when every candidate has been ruled out, or a score is
  not a number, sampling fails with a status instead of naming an arbitrary token. A temperature
  below one millionth selects the most-likely-token path.
- **NAT-11** Boris-2 cannot be given its own end-of-text token as input (its computation would
  stop the process); the session refuses that token with a status and leaves the memory alone.
- **NAT-12** A failure is one of twelve status codes, never renumbered: 1 load failed, 2 load
  cancelled, 3 tokenising failed, 4 context full, 5 evaluation failed, 6 sampling failed, 7 out
  of memory, 8 invalid argument, 9 context refused, 10 context not created (ENG-37), 11 memory
  export or import stopped by the caller, 12 memory image not written or not accepted. The
  first ten are shared with the engine; the last two belong to writing the model's memory out
  and reading it back (NAT-17), and reach the engine's seam with the same numbers. A short
  technical description goes with it and never contains text of a conversation.
- **NAT-13** Forgetting a conversation frees the context, the token batch and the sampler and
  creates them again, the context at the size the model was opened with whatever it had grown
  to, after overwriting what the session can reach of the conversation: every checkpoint, the
  scores of the last prediction, the candidate list, the tokens in the batch, the session's own
  record of the tokens in memory, and the key-value and state buffers of the memory. The model
  stays loaded. The allocator is then asked to give its free pages back. On the phone that was
  tested this took between 15 and about 160 milliseconds, depending on the model, with contexts
  of the starting size; a context that has grown has more to overwrite (on a desktop: Qwen3.5
  27 ms at 4,096 tokens and 104 ms at 65,536, Peacebell 105 ms at 4,096 and 189 ms at 16,384).
  Changing the size of the context (NAT-16) overwrites and frees in the same way. MEM-04 says
  what it does not reach.
- **NAT-14** Nothing in the native code logs or prints text, token ids or pieces. llama.cpp's
  own log is written nowhere: the session takes from it only the name of the compute back end
  that was loaded, the description of a failure and the sizes of the buffers of a context, none
  of which contains text of a conversation.
- **NAT-15** Closing a model frees everything after the same overwriting, and the memory it used
  is given back to the system.
- **NAT-16** The size of the context can change while the model stays loaded. The native layer
  says what the model's largest context is and what a context of a given size costs in memory
  (llama.cpp's own figures for the buffers it allocates, read when a context is created; a size
  larger than any it has created is reckoned from the sizes it has, with what the larger size
  adds counted 2% higher, so that the figure errs on the high side), and
  changes the size when asked, within a budget in bytes. A size above the model's largest, or
  whose cost is above the budget, is refused with nothing touched (code 9). Otherwise the old
  context is overwritten and freed, the allocator is asked to give its free pages back, and
  only then is the new one created, so that the old one's memory is not still held beside it; the memory is carried over when the
  budget also covers the block it is copied through, and comes back empty otherwise;
  checkpoints survive exactly when the memory does, and no prediction is ready afterwards. A
  size that cannot be created falls back to the previous size, then to halves (code 10). Sizes
  are whole multiples of 256 tokens, as llama.cpp rounds them. Not promised: surviving an
  allocation that the system grants and cannot back, where the budget is the protection, or a
  failure inside ggml's own bookkeeping allocation.
- **NAT-17** The memory of a conversation can be written out and read back, so that a
  conversation need not be read again from its first token. The session hands its caller a
  memory image and takes one back. An image holds, in this order: 176 bytes that say what
  follows and how large each part is; the session's record of the tokens in memory, 4 bytes
  each; the state of the sequence exactly as llama.cpp writes it (every cell in use with its
  key and value rows, and the recurrent state of a model that has one); and the checkpoints the
  caller named (NAT-09), each as it sits in memory, with the length of memory it belongs to.
  The checkpoints belong in it because a model whose memory cannot be cut back can only go back
  through one, and nearly every request after a memory was read back goes back a little. Not in
  it: the sampler, which both directions leave as it is, and a prediction: after an image was
  read back, at least one token is evaluated before the next is sampled.

  An image never exists as one block. It leaves the session and enters it in pieces, through a
  buffer that the caller owns and a function of the caller's that is called once for every
  piece; the size of a piece is the caller's choice, from 4,096 bytes up, and the caller can
  keep room at the start of the first piece for a header of its own. The key and value rows are
  copied straight between the model's buffers and that buffer. The native code writes no part
  of a memory to a file, and a test fails if either of llama.cpp's two functions that write a
  state to a file in clear is referred to anywhere in it. The session also says beforehand
  exactly how many bytes it would hand over, and gives the record of the tokens to a caller
  that keeps a copy of its own.

  The binding carries it to the engine's seam (NAT-21). The engine saves and restores through
  it (ENG-38, ENG-39), into the app's sealed stream (STORE-24, STORE-28).
  - **Parity note:** an image is not a stored form to adopt. It is written as the machine holds
    it, its state is that of the pinned llama.cpp for this model, and it is only ever read by
    the build that wrote it, on the same model file; the size of the context is not part of
    that, since an image goes into any context that has room for its tokens. What a port has
    to keep is what NAT-18 promises and NAT-19 requires, not the layout.
- **NAT-18** What writing a memory out and reading it back promise. Writing out only reads:
  whatever becomes of it (complete, stopped by the caller at any piece, failed), the memory,
  every checkpoint, the record of the tokens, the sampler and a prediction that was ready are as
  they were, and a reply goes on as if nothing had happened. Reading back is all or nothing. It
  needs an empty memory and no checkpoint (as after NAT-13) and a context with room for the
  image's tokens, which the caller gives its size first (NAT-16); after any result but success,
  at whatever byte it ended, the memory is empty with its buffers overwritten, the record of
  the tokens is overwritten and empty, no checkpoint is held, and the session works as one
  whose memory was never filled. Both overwrite the caller's buffer before they return; what
  the caller copied elsewhere is the caller's. Neither allocates with the size of the state:
  writing out allocates nothing in the session, and reading back only the image's checkpoints,
  which stay as checkpoints of the session, beside llama.cpp's bookkeeping for the cells it
  restores. Their own results are: the caller's function ended it (code 11), the image could
  not be written or is not accepted (code 12), and an image with more tokens than the context
  holds (code 4), which is known from its first piece (NAT-12).

  A memory that was read back continues exactly as the one that was written out: for the three
  bundled models the predictions are the same bit for bit, in a context of the size it came
  from and in one of another size, and a restored checkpoint rewinds to the same prediction. A
  model with windowed layers (Shard-2) writes only the window of those layers, so the
  predictions after a memory longer than the window was read back are the uninterrupted
  memory's to within rounding (1.3e-4 at most where the test looks), not bit for bit.

  Measured on a desktop with four checkpoints, and not yet on the phone: Qwen3.5 with 7,100
  tokens in memory makes an image of 179.7 MiB that is read back in 46 ms, where reading the
  same tokens again took 24.7 s; Peacebell with 9,100 tokens makes 577.8 MiB, read back in 80
  ms against 26.0 s. An image grows with every token by 12,316 bytes for Qwen3.5, 66,576 for
  Peacebell and 63,516 for Boris-2.
- **NAT-19** What the caller of a read-back must guarantee, because the session cannot check
  it: the bytes are, complete and in order, what one write-out of this same build wrote for
  this same model file, and nobody could have changed them since. llama.cpp reads a state as
  its own writer left it: it holds the number of cells to the context, and the layers and the
  type and size of every row to the model, and it believes the rest (the positions of the
  cells, the token ids in them, the rows themselves). A state changed there can leave the
  memory in a condition over which a later call ends the process, or one that predicts wrongly
  without a sign; the same holds for a checkpoint of an image. So whoever stores an image has
  to authenticate every piece before handing it back, and to compare the build and the model it
  recorded beside the image before reading back begins. Short of that the session refuses what
  it can tell: an image that does not begin as one of this layout, or was written for a model
  of another shape; sizes that do not add up; more tokens than the context holds; a token id
  outside the vocabulary; a checkpoint that belongs to a length beyond the image's tokens, or
  is larger than a checkpoint of the whole restored memory; a state that asks for more bytes
  than the image says it has, or leaves some; a memory that does not hold the image's number of
  tokens afterwards; and anything behind the image. None of these makes up for the guarantee.
- **NAT-20** While it reads a state back, llama.cpp gathers the cells in lists of its own, and
  for the models whose state carries the id of every token (Qwen3.5, Boris-2) two of those
  lists hold the token ids of the whole conversation, in order. The fifth patch (NAT-02)
  overwrites the two lists before they are freed; unpatched, llama.cpp frees them as they are.
  That covers every reading of a state: an image read back (NAT-17), and a memory carried into
  a context of another size (NAT-16). Measured on a desktop: without the patch a scan of the
  process found the reply's token ids in the freed lists after an image was read back, for
  Qwen3.5 still after the memory was cleared and the model closed, and for Boris-2 straight
  after a change of size; with it none, and the test of what is left behind requires that for
  every model. The positions of the cells, which llama.cpp gathers as well, are freed as they
  are.
- **NAT-21** The Android binding moves a memory image without a copy of its own. The
  caller owns the buffer, a direct buffer of at least 4,096 bytes (on Android a non-movable
  array of the runtime, which is never moved and is overwritten in place), and the binding hands the
  native session its memory as it is: the image goes between the model's buffers and that
  memory and through nothing else, and the session overwrites the whole buffer, the caller's
  own first bytes included, before the call returns, whatever the outcome. A piece is always at
  the start of the buffer, whatever its position and limit say. The caller's function for a
  piece runs on the calling thread, once per piece; one that writes says whether to go on, one
  that reads says how many bytes it put there, none at the end, a negative number to stop.
  When such a function throws, the export or import stops as if it had said "stop", the native
  session winds the call down with nothing pending in the Java machine (an import that throws
  in the middle of the state leaves an empty memory, as any stopped import does), and the
  caller then receives the very exception that was thrown rather than code 11. A buffer that
  is not direct, is read-only, is below 4,096 bytes or does not contain the caller's offset, and
  more than eight checkpoints, are refused (code 8) before native code is reached. The binding
  holds no byte of the state at any moment. The list of the tokens in memory is handed out as
  a new array, which the caller overwrites when done; the binding's own copy of it is
  overwritten before it is freed. The engine's seam has the same four operations (the size of
  an image for given checkpoints, writing out, reading back with the checkpoints it brought
  back, the tokens in memory), and the test double of the engine's tests keeps their contract:
  pieces, the caller's first bytes, the overwritten buffer, the refusals, and an import that
  leaves nothing behind when it fails at any piece.

## 21. What stays in memory (MEM)

**Source:** `README.md` ("What stays in memory"), `native/README.md` ("Forgetting"),
`security/Envelope.kt`, `security/Passphrase.kt`, `AppSession.kt`, `core/.../engine/LlamaEngine.kt`,
`core/.../engine/PromptTokeniser.kt`,
`native/session/tests/test_residue.cpp`.

- **MEM-01** While the app is unlocked, the data key, the decrypted chats and settings, and the
  model's working memory of the conversation are in the app's memory. That working memory is the
  model's context, whose size follows the conversation (ENG-28): from the size it starts with up to
  a quarter of the device's memory (ENG-29).
- **MEM-02** When the session is closed (at a lock, or when an answer that was finished behind
  the lock has been saved), after the model's memory was saved where LOCK-17 (step 4) saves it,
  which keeps the key and the conversation in memory up to 10 seconds longer, the data key's
  bytes are overwritten and the key refuses every
  further use; the engine overwrites its own copy of the conversation's tokens; and the native
  session overwrites its buffers and checkpoints before it frees them (NAT-13). The native
  binding overwrites its copies of what it was handed. Every array of token ids a generation
  makes (the tokenised prompt, the tokenizer's results it keeps for the length of the
  generation, the parts and single tokens it hands to the native side) and the bytes of every
  text it hands to the tokenizer are overwritten when that generation ends, however it ends:
  finished, stopped, failed or cancelled. The tokens the model wrote for the answers of the
  conversation, and the bytes of those answers' text, which the engine keeps for later prompts
  (ENG-46), are overwritten when the engine lets go of them, which a lock's clearing of the
  memory makes it do. Not reached: the texts, which are strings (MEM-05), and the bytes of a
  reply's tokens, which become strings at once.
- **MEM-03** The loaded model stays in memory for as long as the process lives. Its weights are
  public.
- **MEM-04** Overwriting does not reach everything in the native library. llama.cpp makes copies
  of its own while it works and frees them without overwriting them: the text of every piece it
  tokenised, and the token ids of the prompt. Measured on the phone that was tested, after the
  clearing a lock makes, copies of the prompt's text were still readable in the process for two
  of the four models and copies of the prompt's token ids for all four, some of them even after
  the model had been closed. The token ids of replies were not found. Where llama.cpp
  reads a state back (a memory carried into a context of another size, NAT-16, or a memory
  image, NAT-17), the lists in which it gathers the token ids of the whole conversation,
  replies included, are overwritten before they are freed (NAT-20); that was measured on a
  desktop and not on the phone.
- **MEM-12** Saving and reading back the model's memory (STORE-28, STORE-31) hands it to the
  platform's cipher a chunk at a time, from a direct buffer that is overwritten after every chunk,
  and through no other array. On Android a direct buffer is itself an array of the runtime, but a
  non-movable one (libcore's `DirectByteBuffer`): it is never moved, so overwriting it in place
  leaves no older copy behind. What the cipher itself keeps of the chunk it last worked on is not
  the app's to overwrite: on Android 9 to 11 that is a copy of every chunk, which is why the
  feature exists only from Android 12 (STORE-30). From Android 12 on, as read in the platform's
  source (Conscrypt's `OpenSSLAeadCipher` of Android 11 to 16 and its main branch, its
  `native_crypto.cc` of Android 12, and libcore's `DirectByteBuffer` and `Cipher` of Android 12),
  the cipher seals and opens direct buffers in place and copies its input only when the input and
  the output overlap or touch, which two separate allocations cannot; Android 11 has no such
  path. Each version from 12 on was read in the source, not measured on a phone.
- **MEM-05** Nor does it reach what the language runtime holds: strings cannot be overwritten at
  all, and chat text passes through strings in the text fields, the Markdown renderer, the
  JSON codec and the engine's prompt formats; the cryptography classes keep copies of keys
  inside short-lived objects; the text fields keep buffers of what was typed; and the runtime's
  garbage collector may move an array before it is overwritten, leaving the old copy behind.
  All of that stays until the memory is reused or the process ends.
- **MEM-06** A passphrase is kept out of strings as far as possible (PASS-14). Two residues
  remain: the buffers of the text field it was typed into, which is emptied but not the app's to
  overwrite; and, only for a passphrase that had to be normalised (PASS-03), one string that the
  normaliser returns. A passphrase whose characters are all below U+0300, which includes every
  ASCII and Latin-1 passphrase, is never handed to the normaliser.
- **MEM-07** Because of MEM-04 and MEM-05 the process is ended once the app is locked, has
  nothing left to finish and is not on screen (END-01); with the process every one of those
  copies is released. Until then (the lock screen is still being looked at, or an answer is
  being finished behind the lock) they remain.
- **MEM-08** While an answer is being finished behind the lock, everything of MEM-01 is still in
  memory, the data key included, for at most 10 minutes and then the closing, which is bounded
  by four waits of up to 10 seconds each (LEASE-03, LEASE-12).
- **MEM-09** Nothing is done about what the system may have moved to compressed swap.
- **MEM-11** While the app is unlocked and out of sight, waiting to lock itself, everything of
  MEM-01 is in memory for the time chosen (LOCK-11). The app keeps itself running so that the
  lock happens on time (BG-16); where the platform does not allow that, the process is frozen
  with all of it in memory until the lock is made up for (LOCK-13).
- **MEM-10** Clearing the model's memory at a lock also returns a grown context to the size it
  started with (ENG-35), so the memory a long conversation took is given back to the device then.
  The phone's times in NAT-13 were measured with contexts of the starting size; a context that has
  grown has more to overwrite, and NAT-13 gives the times measured on a desktop.

## 22. About, licences and notices (ABOUT)

**Source:** `settings/SettingsScreen.kt`, `settings/AboutScreen.kt`,
`settings/ThirdPartyNoticesScreen.kt`, `settings/ThirdPartyNoticesText.kt`,
`settings/ThirdPartyNoticesViewModel.kt`, `terms/TermsScreens.kt` (`TermsRecordScreen`),
`app/notices/`, `fastlane/metadata/android/en-US/`;
tests `settings/ThirdPartyNoticesTextTest.kt`, `ThirdPartyNoticesTest.kt`.

- **ABOUT-01** The "About" group of Settings shows the app's name and version, as "Prose Plow
  {version}", and the button "About and licences".
- **ABOUT-02** The About screen is titled "About" and shows, in this order:
  - "Prose Plow {version}";
  - "Runs language models on this phone. Chats, Markdown files and trusted certificates are stored
    encrypted on the device; nothing leaves the phone unless Wikipedia is turned on for a model,
    which sends only its lookups to the configured Wikipedia endpoint (en.wikipedia.org by
    default).";
  - the heading "Models in this build", and for each model the build offers: its name, its
    description, the row that opens its model card (MSET-15) and "Licence: {licence}". A model
    whose licence is not recorded would show "Licence: not stated yet". A build without models
    says "This build contains no model.";
  - the heading "Open-source software and models", the text "The models are run by llama.cpp.
    The app is built with it and with other open-source software, and carries the models listed
    above. The notices name every one of them, with its copyright lines and the text of its
    licence.", and the button "Third-party notices";
  - the button "Terms", which opens the terms that were agreed to (TERMS-16).

  The text of the screen can be selected and copied.
- **ABOUT-03** The screen "Third-party notices" shows the whole text of the notices: every
  library, model and piece of artwork in the app that is someone else's work, with its copyright
  lines, and the text of every licence once. The text is part of the app and the same for every
  user. It is read in the background when the screen is opened; if it cannot be read, the screen
  says "The notices could not be read." in place of an empty page.
- **ABOUT-04** The notices are written for a page of eighty columns and are laid out for the
  width of the screen without changing them: no word is added, dropped, changed or moved, which
  a test holds every licence text to.
  - The first part, the project's own list of components, has one paragraph on each line, and
    every line is shown as a paragraph.
  - After the heading `PART 2. LICENCE TEXTS` come the licence texts with the line breaks their
    authors gave them; the lines of each paragraph are joined again so that they do not break a
    second time on a narrow screen. A line carries on the one before it when it begins with a
    small letter (and is not an address), or when the line before it reached column 56; a blank
    line, a dividing line, a heading and the start of a list entry begin something new.
  - A line directly above a row of `=` or `-` is a heading; such rows are dividing lines, and
    two in a row are one. Every heading has a dividing line above it.
  - A paragraph keeps its indentation (up to a limit suited to a narrow screen), and lines that
    were centred on the page (twenty or more leading blanks) stay centred and are not joined.
  - Nothing scrolls sideways, all of it can be selected, and only what is on the screen is laid
    out.
- **ABOUT-05** The notices cover every model a build can contain; the About screen lists the
  models of this copy.
- **ABOUT-06** The app itself is licensed under The WCPULT License, Version 1.0 (see `LICENSE`).
- **ABOUT-07** How the app describes itself where it is listed: the name "Prose Plow"; the line
  "Small language models that run on the phone, offline, with encrypted chats"; and a longer
  description in `fastlane/metadata/android/en-US/full_description.txt`, which names the models
  with their licences, the size of the package, and the limits of the lock.

## 23. Accessibility (A11Y)

**Source:** the screens under `chat/`, `files/`, `lock/`, `settings/` and `ui/` (their `semantics`
blocks), `ui/SecureInput.kt`; tests `SourceRulesTest.kt`,
`app/src/androidTest/.../ui/PassphraseFieldAccessibilityTest.kt`.

- **A11Y-01** Every button that shows only an icon has a spoken description; the descriptions
  are quoted with the buttons throughout this document ("Open the list of chats", "New chat",
  "More options", "Send", "Send the edited message", "Stop", "Copy message", "Edit message",
  "Answer again", "Copy code", "Cancel editing", "Go to the latest message", "Delete {title}",
  "Back", "Information", "Show details", "Hide details", "Show sources", "Hide sources",
  "Options for {name}", "Show previously entered email addresses",
  "Use default Wikipedia endpoint", "Clear address", and the two that empty a number
  field). Icons that only repeat the words beside them have none.
- **A11Y-02** Things that appear and matter are announced politely when they appear, without
  taking the focus: every notice and failure card; the messages under the fields of the set-up
  and lock screens; the messages of the security settings; the line that says a number entry, an
  email address or a Wikipedia/HTTPS address is not valid; the two-step Wikipedia connection check
  and certificate-fetching status lines; the line that says a message is being edited; the screen
  of a chat that cannot be
  opened; the line that says a model is being loaded; "Statement {n} of {total}" when a
  statement of the terms appears (TERMS-19); and a failure under the terms' confirmation field.
- **A11Y-03** A reply is not read out word by word while it streams. The line under it is
  announced when it moves from one stage to the next ("Loading the model…", "Reading the
  conversation…", "Writing…", "Using Markdown files…", "Reading Wikipedia…"), never for every
  step of a progress bar, and the newest reply is announced once, when it is complete.
- **A11Y-04** The line "This app uses AI, and AI can make mistakes." is never announced by
  itself, only when the user moves to it (CHAT-20).
- **A11Y-05** The titles of Settings, Trusted certificates and a model's page, the headings of the
  groups in Settings, Trusted certificates ("Fetched certificate", "Saved certificates") and About,
  the headings "Tools" and "Context" on a model's page, every heading of the
  notices, and the titles of the terms' screens (TERMS-19) are marked as headings, so a screen
  reader can move from one to the next.
- **A11Y-06** A row that is one action is read as one thing with what a tap does: a model's row
  in Settings ("open its settings"), the model card row and each verified Wikipedia source row
  ("open it in your browser"), the "Manage Markdown files" row ("open Markdown files"), the
  "Contact email for Wikipedia headers" row ("change contact email"), the
  "Trusted certificates" row ("open trusted certificates"), and the
  title of the chat screen ("Switch model"). While the model picker is unavailable the title
  says why ("Unavailable while an answer is being written"), and in the picker the current model
  is reported as selected.
- **A11Y-07** A spinner that stands alone has a description ("Starting…", "An answer is being
  written"); a spinner beside words that say the same has none.
- **A11Y-08** Touch targets keep the platform's full size even where the icon is small. Text
  follows the user's font size; long lines wrap rather than being cut where their content
  matters (the AI notice, the buttons of a card), and titles that are cut end in an ellipsis.
- **A11Y-09** A passphrase field tells accessibility services one bullet for each character it
  holds and never the characters themselves, so a service the user has enabled cannot read a
  passphrase out of the field, while a screen reader still announces a password field and how
  much is in it. A test on a device looks at the field the way such a service does.
- **A11Y-10** An accessibility service that the user has enabled can otherwise read what is on
  the screen, chats included (THREAT-12).
- **A11Y-11** The sizes of MSET-19 are one group of radio buttons. Each row, its name together with
  its cost, is one radio button that reports whether it is selected, and the whole row is the touch
  target.

## 24. Properties of the build (BUILD)

**Source:** `app/build.gradle.kts`, `llama/build.gradle.kts`, `llama/apk-checks.gradle.kts`,
`llama/src/main/cpp/CMakeLists.txt`, `native/CMakeLists.txt`, `models/manifest.json`,
`models/convert_models.py`, `tools/signing-key.sh`, `tools/keyring.py`,
`app/src/test/java/us/theworkmans/proseplow/SourceRulesTest.kt`, `ThirdPartyNoticesTest.kt`,
`README.md` ("Build from source on Ubuntu 24.04"), `native/README.md`.

These are properties a build of the app is held to by the build itself or by tests. A port needs
its own means for each of them.

- **BUILD-01** The build fails when the merged list of permissions contains anything outside a
  fixed list: the seven the app asks for (BG-11), the two the biometric library adds, and one
  private permission a support library declares for the app's own internal receivers (ten entries).
  The
  manifest also binds `network_security_config.xml`, which trusts system CA certificates only
  (never OS-wide user-installed CAs), while `WikipediaHttpClient` confines API requests to the
  configured MediaWiki endpoint (`https://en.wikipedia.org` by default, MSET-24) and supplements
  system CAs only with leaf certificates explicitly pinned for `host:port` inside the app's
  encrypted store (STORE-35). The check is a step of the build and not a task beside it: what is
  packaged is the very list the check handed on, so nothing can be built or installed from a list
  that did not pass. The reason: a dependency can add a permission unnoticed. What a component
  requires of others (the job service's `BIND_JOB_SERVICE`) is not a permission of the app and is
  not on the list.
- **BUILD-02** No native library that carries a network client is linked. Of llama.cpp only the
  core library is built; its helper library contains an HTTP client and a downloader, and the
  build fails if that target so much as exists.
- **BUILD-03** A model gets into a package only as the pinned file: the packaging step compares
  its SHA-256 with `models/manifest.json`, and every package that is written is checked again on
  the bytes as they are inside it. Any model file that the manifest does not mark as bundled,
  anywhere in the package, fails the build.
- **BUILD-04** Every finished package is also checked for what the native code depends on: each
  model stored uncompressed on a 16 KiB boundary, every native library aligned for 16 KB pages,
  and no native library of an unknown name.
- **BUILD-05** The third-party notices reach the app only through a step that first compares the
  list of libraries with what the build really packages, in both directions and version by
  version. A test holds the models in the notices to the bundled ones, llama.cpp and the tool
  chain to the pinned versions, and the text to the list and the licence files word for word. A
  bundled model without an entry fails.
- **BUILD-06** Tests that read the sources hold the whole app to these rules:
  - no logging call anywhere in the app's code, so chat text, prompts and key material can
    never reach a log;
  - nothing decrypted in the state the platform saves for the screens: the chat, settings and
    storage code may save flags and scroll positions only;
  - the lock and encryption code knows neither the screens nor the application, and its core has
    no dependency on the platform; the stores know neither the screens nor the platform; the
    plain core module does not depend on the app;
  - what decides whether the screen can be captured is carried out in exactly one place, and no
    dialog opts out of it except the passphrase dialog, which is always secure;
  - a passphrase field is only ever used where the screen cannot be captured, never shows a
    typed character, and replaces what it tells accessibility services;
  - every clip leaves through the clipboard that marks it as sensitive;
  - touches under another app's overlay are discarded on the screen and in every dialog and
    menu;
  - the selection menu keeps its four entries and smart selection stays off;
  - the two notifications are fixed sentences, and the code that builds them cannot reach a
    chat;
  - the process is ended in one place and never in a test run;
  - every key derivation has the model stand aside, and never longer than the derivation;
  - the lock's own bookkeeping is only reached one caller at a time;
  - `WikipediaHttpClient` in `network/` is the single class in the app or core that opens a
    network connection, and `network/` depends on nothing of the chats, stores, settings or lock.
- **BUILD-07** The native libraries are reproducible: built three times from nothing, in two
  different places, they were identical byte for byte, and none contains a path of the build
  machine. Versions of every tool and library are pinned, nothing is fetched while building
  beyond the declared dependencies, and the package carries no hidden list of its dependencies.
- **BUILD-08** Everything is built from source. There are no prebuilt binaries and no
  proprietary kits in the app.
- **BUILD-09** Model conversion is deterministic and pinned: the manifest names the exact
  revision of each source repository and the SHA-256 of every file that is read, and the
  converted file must have the pinned SHA-256. A checkpoint that is a Python pickle (Shard-2) is
  only ever loaded in the mode that constructs weights and refuses everything else, and the code
  published with it is never run. Building a package converts by itself: for each selected model
  a converted file with the pinned SHA-256 is kept, a missing or different one is converted from
  the checkpoint (one model at a time), and a model whose checkpoint is not there either stops the
  build with the command that downloads it at the pinned revision. Nothing in the build downloads a
  model. Only the steps that build an installable package convert and package models; the tests
  and the checks of the sources need none.
- **BUILD-10** A release build contains no development aid, and neither does a development build:
  the code that looks for a model file placed in private storage exists only in the device tests
  (MODEL-23).
- **BUILD-11** The tests that run on a device use hardware keys under a name space of their own
  and run inside the development build only, so they can never see, replace or delete the keys
  or the data of a real installation.
- **BUILD-12** There is no official package and no official signing key. A release package is
  signed by the build itself with the key of whoever builds it, made once by a script of the
  repository; the build stops, saying how to make one, when there is none. The signature is APK
  Signature Scheme v3 alone (the JAR scheme is off), and the alignment the packaging gave the
  models is kept. The key's password comes from an environment variable or the login keyring,
  reaches the signing tool on its standard input and is never printed. A builder who signs
  elsewhere can ask for an unsigned release package instead, and sign it later with a script of
  the repository that signs in the same way. An installed app accepts
  updates only when they carry the same key, so the key and its password have to be kept.

## 25. Exact formats and rules (FMT)

**Source:** `security/Envelope.kt`, `security/SealedStream.kt`, `security/LockConfig.kt`,
`security/LockManager.kt`, `security/KeyVault.kt`, `security/Passphrase.kt`,
`security/AppFiles.kt`, `AppSession.kt`, `data/SealedFile.kt`, `data/SealedStreamFile.kt`,
`data/SessionStore.kt`, `data/SettingsStore.kt`,
`core/.../core/chat/SessionCodec.kt`, `core/.../core/chat/PromptHistory.kt`,
`core/.../core/prompt/`, `core/.../core/model/ModelCatalog.kt`, `core/.../core/engine/`,
`core/src/test/resources/golden/`, `models/manifest.json`; tests
`security/EnvelopeTest.kt`, `security/SealedStreamTest.kt`, `data/SealedStreamFileTest.kt`,
`security/MandatoryLockTest.kt`,
`core/.../core/chat/SessionCodecTest.kt`, `core/.../core/prompt/GoldenPromptTest.kt`,
`native/session/tests/test_penalties.cpp`.

This section is exact where the others describe. Each item carries one of three marks:

- **Must match**: the behaviour of a model, or the meaning of what the user set, differs if an
  implementation deviates. A port has to reproduce it exactly.
- **Adopt**: a stored form that is frozen on Android. Nothing moves data between devices
  (STORE-19), and the wrapped data key cannot be opened away from the device it was made on
  (KEY-03), so no installation ever reads another's files today. A port should adopt the same
  forms all the same, so that there is one specification and one set of test vectors and a later
  way of moving data needs no migration; departing from one is a decision to take deliberately.
- **Free**: a choice of this implementation that a port may make differently, as long as the
  behaviour described elsewhere holds.

### Encryption

- **FMT-01** *(Adopt)* An encrypted file holds one of two forms, and nothing else is ever
  written into one: a blob, which is one encrypted message, or a sealed stream (FMT-21), which
  is for content too large to be held in memory at once: the model's saved memory (STORE-24).
  Every encrypted blob has this layout:

  | Bytes | Content |
  | --- | --- |
  | 3 | The magic `50 50 45` (the ASCII letters `PPE`) |
  | 1 | The format version, `01` |
  | 12 | The nonce, from the system's random generator, new for every write |
  | the length of the plaintext | The AES-256-GCM ciphertext |
  | 16 | The GCM authentication tag (128 bits) |

  The additional authenticated data is the first four bytes followed by the UTF-8 bytes of
  `proseplow:` and the purpose (FMT-02). A blob shorter than 32 bytes, without the magic, with
  another version, or that does not authenticate is "not decryptable"; none of these is ever
  repaired or guessed at. The magic, the version byte and the prefix `proseplow:` are
  permanent. A stream begins with a magic of its own, so it is never opened as a blob.
- **FMT-02** *(Adopt)* Purposes. A purpose names what a blob or a stream is and is authenticated
  with it. It is a name space, or a name space, a colon and an id; a name space is a lower-case
  letter followed by lower-case letters, digits and hyphens, and contains no colon. In use:
  `settings`; `session-index`; `session:` followed by the chat's id; `note-index`; `note:`
  followed by the shared Markdown file's id; and for the model's saved memory, a stream (FMT-21,
  STORE-24): `model-memory:` followed by the chat's id. The name space `dek` is reserved for the
  lock (`dek:passphrase`, FMT-04) and refused to every store. A purpose is permanent once data has
  been sealed with it.
- **FMT-03** *(Adopt)* Names of files. A chat is `sessions/<id>.enc` and a shared Markdown file is
  `notes/<id>.enc`, where the id is the text form of a random (version 4) UUID; an id is valid as
  a file name if it matches `[A-Za-z0-9_-]{1,64}`. A kept copy (STORE-09) is
  `kept/<name>.<digest>.enc`, where the name is `settings`, `session-index`, `note-index`,
  `session-` followed by the id, or `note-` followed by the id, and the digest is the first 8
  bytes of the SHA-256 of the copied bytes as 16 lower-case hexadecimal digits. The temporary
  file of a blob's write is the file's name with `.tmp` appended. A stream (FMT-21) is named as a
  blob is: its file's name ends in `.enc`, and the temporary file of each write of it is
  `<name>.<16 random hexadecimal digits>.tmp`.
- **FMT-04** *(Adopt; the last step is device-specific, see KEY-03)* The passphrase key and its
  wrap:
  1. The passphrase is normalised to Unicode Normalisation Form C and encoded as UTF-8 (text
     that cannot be encoded is replaced as the encoder replaces it).
  2. `stretched` = PBKDF2-HMAC-SHA256 of those bytes with the stored salt (16 random bytes) and
     the stored iteration count (600,000), 32 bytes long.
  3. The passphrase key = HMAC-SHA256, keyed with the binding key of the stored generation, over
     the ASCII bytes of `proseplow passphrase key v1` followed by `stretched`. It is 32 bytes.
  4. The data key (32 random bytes) is sealed as a blob of FMT-01 with the passphrase key and
     the purpose `dek:passphrase`: 64 bytes, stored as standard Base64 with padding.

  A passphrase is right exactly when that blob opens.
- **FMT-05** *(Adopt in form; the key is device-specific)* The fingerprint wrap is not a blob of
  FMT-01. It is the output of the hardware AES-256-GCM key (128-bit tag) over the data key, with
  the additional authenticated data `proseplow:dek:biometric:v1`, stored as Base64 of the
  12-byte nonce followed by the 32 bytes of ciphertext and the 16-byte tag: 60 bytes.
- **FMT-06** *(Adopt)* The lock configuration, `security/lock.json`, is one JSON object. Every
  field is written, defaults included. Fields a reader does not know are ignored.

  | Field | Type | Meaning | Must hold, or the configuration counts as damaged |
  | --- | --- | --- | --- |
  | `version` | number | The version of this format | present, and 1 |
  | `passphrase` | object | The passphrase wrap | present |
  | `passphrase.kdf` | string | The name of the derivation of FMT-04 | present, and `PBKDF2-HMAC-SHA256+keystore-HMAC-SHA256` |
  | `passphrase.salt` | string | Base64 of the salt | decodes to 16 to 64 bytes |
  | `passphrase.iterations` | number | The PBKDF2 iteration count | 600,000 to 10,000,000 |
  | `passphrase.wrappedKey` | string | Base64 of the blob of FMT-04 | decodes to 64 bytes that begin with the magic |
  | `passphrase.bindingGeneration` | number | The generation of the binding key | 1 to 999,999,999 |
  | `biometric` | object or null | The fingerprint wrap; null when fingerprint unlock is off | when not null, both fields below |
  | `biometric.wrappedKey` | string | Base64 of the wrap of FMT-05 | decodes to 60 bytes |
  | `biometric.keyGeneration` | number | The generation of the fingerprint key | 1 to 999,999,999 |
  | `lockTimeoutSeconds` | number, default 60 | LOCK-11 | one of 0, 60, 300, 900 |
  | `finishAnswerAfterLocking` | boolean, default true | SECSET-05; a file without the field means on | |
  | `failedAttempts` | number, default 0 | Wrong passphrases since the last success | not negative |
  | `lastFailureWallMillis` | number, default 0 | When the current wait started, by the date and time; a record only | not negative |
  | `lastFailureElapsedMillis` | number, default 0 | The same moment on the device clock; the one the wait is timed by | not negative |
  | `fingerprintInvalidated` | boolean, default false | Fingerprint unlock was removed because its key became unusable; offer it again (BIO-12) | |
  | `highestKeyGeneration` | number | The highest generation committed so far; generations are never reused | present, 1 to 999,999,999, and not below either generation in use |
  | `fingerprintPeriodSeconds` | number, default 3600 | How long the fingerprint opens the app after the period starts (BIO-18, SECSET-12); a file without the field means the default | one of 900, 3600, 28800, 86400 |
  | `fingerprintPeriodStart` | object or null, default null | When the period of BIO-18 last started; null means it has run out (BIO-21) | when not null, both fields below |
  | `fingerprintPeriodStart.elapsedMillis` | number | That moment on the device clock | not negative |
  | `fingerprintPeriodStart.bootCount` | number | The device's count of starts at that moment | not negative |
  | `messageLifetimeDays` | number, default 7 | The readable copy of SECSET-13, in days, 0 for "Never"; a file without the field means 7 | one of 1, 7, 30, 90, 0 |
  | `trustedTime` | object or null, default null | The trusted time of CHAT-24 as last recorded; null when none was, which a file without the field means | when not null, the fields below |
  | `trustedTime.wallMillis` | number | The trusted time, in milliseconds since 1970 | 0 to 253,402,300,799,999 (the end of the year 9999) |
  | `trustedTime.elapsedMillis` | number | That moment on the device clock | not negative |
  | `trustedTime.bootCount` | number or null | The device's count of starts at that moment; null when it could not be read | when not null, not negative |
  | `backgroundMaintenance` | boolean, default true | SECSET-14; a file without the field means on | |
  | `keepModelMemory` | boolean, default true | The readable copy of SECSET-15, written from the setting at every unlock and when the switch is changed, and used when the settings cannot say (SECSET-15); a file without the field means on | |
  | `acceptedTermsVersion` | number, default 0 | The version of the terms that were agreed to (TERMS-12); a file without the field means 0 | not negative, and equal to `acceptedTerms.version`, or 0 when `acceptedTerms` is null |
  | `acceptedTerms` | object or null, default null | The agreement to the terms of `acceptedTermsVersion` (TERMS-12); null when none was given, which a file without the field means. Like the rest of this file it can be read by anyone who can read the app's private storage | when not null, both fields below |
  | `acceptedTerms.version` | number | The version agreed to | 1 or more |
  | `acceptedTerms.confirmedAtMillis` | number | When "Agree and continue" was pressed, by the date and time, in milliseconds since 1970 | 0 to 253,402,300,799,999 (the end of the year 9999) |

  The hardware keys are named `proseplow.passphrase.binding.` and `proseplow.dek.biometric.`
  followed by the generation in decimal without leading zeros. Every key of the app begins with
  `proseplow.`, which is how a reset finds keys of a form it does not know. These names, like
  the label and the two purposes of FMT-04 and FMT-05, are permanent.
- **FMT-07** *(Adopt)* A chat file holds, encrypted, the UTF-8 text of one JSON object:
  `{"schemaVersion": 1, "session": {...}}`. Writing is complete: every field is written,
  defaults included.

  | Field of `session` | Type | Meaning |
  | --- | --- | --- |
  | `id` | string | The chat's id; must equal the id in the file's name |
  | `title` | string | CHAT-09; empty for a chat without messages |
  | `createdAtMillis`, `updatedAtMillis` | number | Milliseconds since 1970, by the trusted time (CHAT-24) |
  | `modelId` | string | The model of the replies to come |
  | `draft` | string | CHAT-15 |
  | `messages` | array | The conversation, oldest first |
  | `error` | object or null | The failure of the last request (MSG-14) |

  | Field of a message | Type | Meaning |
  | --- | --- | --- |
  | `id` | string | A random UUID, stable for the life of the message, also across an edit |
  | `role` | string | `USER`, `ASSISTANT` or `TOOL` |
  | `text` | string | What was typed, what the model wrote, or the tool's output |
  | `status` | string | `STREAMING`, `COMPLETE` or `STOPPED` |
  | `finishReason` | string or null | `END_OF_TURN`, `STOP_STRING`, `LENGTH` or `CANCELLED`; null for a message of the user, a tool message, while streaming and after a failure |
  | `modelId` | string or null | For a reply, the model that wrote it |
  | `createdAtMillis` | number | When the message was added, by the trusted time (CHAT-24); what it expires by (CHAT-22). 0, or missing, means not known (STORE-23) |
  | `toolName` | string or null | For a `TOOL` message, the function name; null otherwise |
  | `toolSummary` | string or null | For a `TOOL` message, the one-line summary shown in the chat; null otherwise |
  | `toolFailed` | boolean | For a `TOOL` message, whether the call failed; false otherwise |
  | `sources` | array | Verified Wikipedia articles (`{"title": "<title>", "url": "<url>"}`) read, saved or cited in this message (MSG-24); empty otherwise |
  | `candidateSources` | array | For a `wiki_search` `TOOL` message, candidate Wikipedia articles (`{"title": "<title>", "url": "<url>"}`) available if cited later via `<sources>`; empty otherwise |

  | Field of `error` | Type | Meaning |
  | --- | --- | --- |
  | `kind` | string | `MODEL_NOT_LOADED`, `MODEL_LOAD_FAILED`, `INVALID_REQUEST`, `PROMPT_TOO_LONG`, `CONTEXT_FULL`, `NATIVE` or `UNEXPECTED` |
  | `detail` | string | The technical detail |
  | `userMessageId` | string or null | The message whose reply failed |
  | `promptTokens`, `contextSize` | number or null | For `PROMPT_TOO_LONG`: the two numbers of MSG-14 |

  Reading is as forgiving as it can be without inventing a conversation:
  - fields a reader does not know are ignored, in the chat and in every message;
  - only the schema version (a number of at least 1), the `session` object and a non-empty `id`
    are indispensable; any other field of the chat that is missing or of the wrong type takes
    its default (empty text, 0, the creation time for a missing update time, no messages);
  - messages are read one by one: one that cannot be read (a role the reader does not know, a
    missing id) is left out and counted, and the others are kept;
  - a status the reader does not know becomes `COMPLETE`, a finish reason it does not know
    becomes null, a failure of an unknown kind becomes `UNEXPECTED`, and a failure that cannot
    be read at all is dropped and noted;
  - a higher schema version is read by the same rules and noted;
  - anything left out or noted makes the chat "partly read" (CHAT-17), which also means a copy
    is kept before it is written over (STORE-09);
  - a reply that is `STREAMING` in the file becomes `STOPPED` when it is loaded, with its text.
- **FMT-08** *(Adopt)* The other encrypted JSON files.
  - The list of chats: `{"schemaVersion": 1, "index": {"activeId": ..., "sessions": [...]}}`,
    where `activeId` is the id of the chat that was on screen last (null when that was an empty
    chat) and each entry of `sessions` has `id`, `title`, `createdAtMillis`, `updatedAtMillis`,
    `modelId`, `messageCount` and `oldestMessageAtMillis` (the date of the chat's oldest message,
    or null; STORE-23). Unknown fields are ignored; a list that cannot be read is
    rebuilt from the chat files (STORE-11).
  - Shared Markdown files and their index (STORE-33, STORE-34): each `notes/<id>.enc` holds
    `{"schemaVersion": 1, "id": "<id>", "path": "<normalised .md path>", "updatedAtMillis": <ms>,
    "content": "<UTF-8 text>"}`, and `note-index.enc` holds `{"schemaVersion": 1, "files": [...],
    "directories": [...]}` where each entry of `files` has `id`, `path`, `sizeBytes` and
    `updatedAtMillis`, and `directories` lists explicit empty folder paths; when both `files` and
    `directories` are empty, `note-index.enc` is deleted. Unknown fields are ignored, damaged index
    entries are backed up into `kept/` and skipped, and orphan `notes/*.enc` files are adopted at
    unlock.
  - Trusted TLS certificates (STORE-35): `trusted-certs.enc` holds
    `{"schemaVersion": 1, "certificates": [{"host": "<host>", "port": <port>, "trustedAtMillis":
    <ms>, "sha256": "<AA:BB:...>", "derBase64": "<base64>"}, ...]}`. On reading, each entry's DER
    bytes are parsed as X.509 and verified against `sha256`; damaged entries are skipped and
    counted, marking the file partly read and backing up the original into `kept/` before the next
    write.
  - The settings: `{"schemaVersion": 1, "settings": {...}}`, where `settings` has `systemPrompts`
    (an object from model id to text), `models` (an object from model id to an object with the
    optional numbers `temperature`, `maxNewTokens` and `contextTokens`, the last being the size
    chosen for the context, MSET-22), `tools` (an object from model id to an object with the
    optional booleans `markdownFiles` and `wikipedia`, MSET-23), the optional string
    `wikipediaEndpoint` (written only when not the default `https://en.wikipedia.org`, MSET-24),
    the optional string
    `wikipediaEmail` and optional array `wikipediaEmailHistory` (up to 10 validated email strings
    in most-recently-used order, MSET-23), the boolean `notificationsAsked`,
    the number `messageLifetimeDays` (SECSET-13, as in FMT-06) and the boolean `keepModelMemory`
    (SECSET-15). A value that is not set is not written, a model with nothing set has no entry,
    `wikipediaEndpoint` is written only when non-default,
    `wikipediaEmail` and `wikipediaEmailHistory` are written only when non-empty,
    `notificationsAsked` is written only once it is true, `messageLifetimeDays` only when it is
    not 7, and `keepModelMemory` only when it is false; a `keepModelMemory` that is not a boolean
    is counted and read as the readable copy of FMT-06 says (false without one). On reading, unknown fields are ignored; a system prompt that is not text, a
    temperature that is not a number from 0 to 2, a longest reply that is not a whole number of at
    least 16 written as one, a context size that is not a whole number of at least 1,024 written as
    one, a flag that is not a boolean, an invalid Wikipedia endpoint URL, an invalid Wikipedia email
    address and a limit for messages
    that is not one of the choices are left out and counted; anything counted, or a higher
    schema version, makes the settings "partly read" (STORE-16); text that is not such an object is
    "unreadable".
- **FMT-21** *(Adopt)* The sealed stream, the second form of an encrypted file (FMT-01), for
  content too large to be held in memory at once. A blob is one message, which can only be
  encrypted and decrypted whole; a stream is a header followed by chunks, each a message of its
  own under the same data key, so that it is written and read one chunk at a time. It is the
  form of the model's saved memory (STORE-24).

  | Bytes | Content |
  | --- | --- |
  | 3 | The magic `50 50 53` (the ASCII letters `PPS`) |
  | 1 | The format version, `01` |
  | 16 | The stream id, from the system's random generator, new for every writing |
  | 8 | A date in milliseconds since 1970, as a signed number: for the memory of a conversation, the date of the oldest message it was made from |
  | the rest | Chunk 0, chunk 1 and so on, to the last chunk |

  The first 28 bytes are the header. Each chunk is:

  | Bytes | Content |
  | --- | --- |
  | 12 | The nonce, from the system's random generator, new for every chunk |
  | the length of the chunk's plaintext | The AES-256-GCM ciphertext |
  | 16 | The GCM authentication tag (128 bits) |

  - Every chunk but the last holds exactly 4,194,304 bytes (4 MiB) of plaintext. The last holds
    from 1 byte up to that, and none only when it is the only chunk, which is the stream of an
    empty content. A content therefore has exactly one form as a stream, a stream has at least
    one chunk, and a stream takes 28 bytes for its header and 28 for every chunk beyond its
    content.
  - The chunk size belongs to version 1 and is not stored. A reader has to know where a chunk
    ends before it can check the chunk's tag, so a stored size would have to be believed, and
    memory of that size set aside, before anything had been authenticated. Another chunk size is
    another version.
  - The additional authenticated data of chunk `i`, counted from 0, is in this order: the 28
    bytes of the header; the UTF-8 bytes of `proseplow:` and the purpose (FMT-02); `i` as 8
    bytes; and one byte that is `01` for the last chunk and `00` for every other. All numbers
    have their most significant byte first.
  - Where a stream ends is taken from where its data ends: the chunk that nothing follows is
    opened as the last, every other as not the last, and the chunk's tag proves or refutes it.
  - Nothing of a chunk is given out before its tag has been checked, and a stream counts as read
    only once its last chunk has opened. "Not decryptable", and never repaired or guessed at,
    are: data shorter than a header, without the magic or with another version; a chunk that
    does not authenticate where it stands, which is what a changed byte anywhere (the date
    included), a stream cut off at any point (also exactly between two chunks), a chunk left
    out, repeated, moved or added, a chunk of another stream, another purpose and another key
    all come to; and a chunk of a size that no chunk can have where it stands, even when it
    authenticates.
  - Which writing of a content a whole stream is, is not authenticated: an older complete stream
    in the place of a newer one opens, as an older blob does (KEY-08).
  - No chunk opens as a blob and no blob as a chunk, whatever their purposes are: the additional
    authenticated data of each form begins with its own magic, and the two differ in their third
    byte.
  - Every chunk is one use of the data key with a random nonce, as every blob is. Random nonces
    are within the limit of NIST SP 800-38D for 2^32 uses of one key, which in chunks alone is
    2^54 bytes of streams.

  The magic, the version byte, the prefix `proseplow:`, the order of the additional
  authenticated data and the chunk size of version 1 are permanent. `security/SealedStreamTest.kt`
  and `data/SealedStreamFileTest.kt` hold the test vectors: a stream of one chunk byte for byte,
  and a stream of three chunks by its digest.
- **FMT-22** *(Adopt; the build's two numbers are Android's, see below)* The header of the model's
  saved memory (STORE-24). It is the first bytes of the plaintext of the stream's first chunk,
  so it is authenticated with that chunk, and the memory image the native session wrote follows
  it at once, in the same chunk and on. All numbers have their most significant byte first and
  are signed; a text is its length in UTF-8 bytes (2 bytes, at most 256) followed by those bytes.

  | Bytes | Content |
  | --- | --- |
  | 2 | The format version, `00 01` |
  | 2 | The length of the header in bytes, these four included |
  | 8 | The app's version code |
  | 8 | When the app's package was last installed or updated, in milliseconds since 1970 |
  | 2 + n | The model's id |
  | 8 | The length of the model's packaged file in bytes |
  | 2 + n | The chat's id |
  | 2 + n | The id of the chat's first message when the memory was made |
  | 4 | How many of the chat's messages, from its first, the memory was made from |
  | 32 | The digest of those messages, below |
  | 32 | The digest of the text the last request the model read carried besides them, below |
  | 2 + n | The conversation's key, as the engine was given it |
  | 4 | The size of the context when the memory was saved, in tokens |
  | 4 | The number of tokens in the memory |
  | 8 | How long reading those tokens again takes, in seconds, as the bits of an IEEE 754 double |
  | 8 | The length of the memory image in bytes, the header not counted |

  The digest is SHA-256 over the ASCII bytes of `proseplow model memory messages v1` followed,
  for every message in order, by the length of its id in UTF-8 bytes (4 bytes), those bytes, its
  date in milliseconds since 1970 (8 bytes), the length of its text in UTF-8 bytes (4 bytes) and
  those bytes. The digest of the request's text is SHA-256 over the ASCII bytes of
  `proseplow model memory request text v1` followed, for the system prompt and then the further
  system text of the last request of the conversation that the model read in this unlocked
  session, or, when it has read none since the unlock (its memory was read back from a saved one
  and nothing was asked since), of a request of now (STORE-29), by one byte, `00` for none or `01` for some, and for
  some by its length in UTF-8 bytes (4 bytes) and those bytes; none and an empty text therefore
  differ. A header is at most 1,410 bytes long. One of another version, longer than that,
  longer than the chunk, with a text that is not UTF-8, or that does not end exactly where its
  length says is refused, and the memory deleted. The date of the oldest message is not in this
  header: it is the stream's own (FMT-21). The version and the digests' labels are permanent. The
  build is named by Android's version code and the package's last update time; a port names its
  build by what its platform has, and the memory is only ever read back by the build that wrote
  it (NAT-19), so no two platforms need to agree on those 16 bytes.

### Prompts

- **FMT-09** *(Must match)* Rules that hold for every prompt format.
  - A prompt is a sequence of pieces. Each piece is tokenised by its own call, and the results
    are joined in order, so the border between two pieces is also a border between two tokens.
    No beginning-of-sequence, end-of-sequence or other token is ever added by the tokeniser; the
    formats place every such token themselves.
  - A piece is one of three kinds: ordinary text, tokenised so that text which merely spells a
    control token comes out as the tokens of its characters; marker text written by the format
    itself, tokenised so that the control tokens spelled in it become their single tokens; or
    one token given by its number. The content of a message always travels as ordinary text, so
    nothing a user types or a model quotes can close a turn or open one (with the one exception
    stated in FMT-12). An empty piece of text is tokenised to nothing.
  - The one exception to "each piece by its own call": the text of an assistant message that
    the model wrote may be spelled with the tokens it was written in (ENG-46). Its piece is then
    the text in front of the answer, tokenised by its own call, those tokens, and the rest of the
    piece, tokenised by its own call. The text is the same; every format marks where each
    assistant message's text stands in its pieces for this.
  - Text reaches the tokeniser as standard UTF-8 bytes.
  - "Trimmed" means exactly what Python's `str.strip()` removes, which is these 29 characters
    and no others: U+0009 to U+000D, U+001C to U+001F, U+0020, U+0085, U+00A0, U+1680, U+2000 to
    U+200A, U+2028, U+2029, U+202F, U+205F and U+3000. Other languages' notions of whitespace
    differ from it.
  - The system text of a request is the model's system prompt; nothing else produces system
    text today (TOOL-03).
  - The authoritative examples are the files under `core/src/test/resources/golden/`: for each
    format a set of conversations with the exact text (or, for Peacebell, the exact sequence of
    injected ids and separately encoded texts) that the model's own published template or
    reference code produces. The three chat fixtures are generated from the models' own files at
    the pinned revisions by `generate_golden.py` in that directory. A port must pass the same
    cases byte for byte.
- **FMT-10** *(Must match)* Qwen3.5: ChatML whose markers are control tokens, as the model's own
  chat template renders a text-only conversation without tools and with thinking off. Fixture:
  `qwen35-chatml.json`. Written with `\n` for a line feed:
  - a system message: `<|im_start|>system\n` then the trimmed system text then `<|im_end|>\n`;
  - a message of the user: `<|im_start|>user\n` then the trimmed text then `<|im_end|>\n`;
  - an earlier reply: `<|im_start|>assistant\n` then the answer then `<|im_end|>\n`. The answer
    is the trimmed text; if it contains `</think>`, everything up to the last `</think>` is
    reasoning and is dropped, and the line feeds that follow that tag are removed (only line
    feeds; spaces stay);
  - a reply that comes after the last query of the user is laid out differently:
    `<|im_start|>assistant\n<think>\n` then its reasoning (trimmed; empty for this app) then
    `\n</think>\n\n` then the answer, and `<|im_end|>\n` unless it is the message being
    continued;
  - the opening of a new reply: `<|im_start|>assistant\n<think>\n\n</think>\n\n`, which is how
    the template switches thinking off. So the reply the model writes stands in its memory
    after an empty think block, and the same reply, once a new message of the user follows it,
    is rendered as an earlier reply without one: the next prompt differs from the memory four
    tokens before the answer, and the whole answer is read again before the next reply. No
    layout faithful to the template avoids that (with thinking on, the reasoning is dropped from
    history the same way); the engine reads the history form ahead instead (ENG-43);
  - a message being continued keeps its end exactly and loses only the whitespace at its start;
    continuing an empty answer is the opening of a new reply, token for token.

  "The last query" is the last message of the user whose trimmed text is not wrapped in
  `<tool_response>` and `</tool_response>`; a conversation without one is refused, as the
  template refuses it. Pieces: `<|im_start|>`, `<|im_end|>\n`, `<|im_start|>assistant\n<think>`,
  `</think>` and the whole opening of a new reply are marker text; everything between two
  markers is one single piece of ordinary text, never two (`\n\n` is one token, two `\n` are
  not). `<think>` and `</think>` are ordinary added tokens of this vocabulary and are matched in
  any text; what ordinary text keeps out is `<|im_start|>`, `<|im_end|>` and `<|endoftext|>`.
- **FMT-11** *(Must match)* Peacebell: ChatML whose two markers are injected as token numbers,
  as the model's own tokeniser class encodes a conversation. Fixture: `peacebell-chatml.json`.
  - a message: token 3, then the encoding of the role and a line feed (`user\n`,
    `assistant\n`), then the encoding of the content, then token 4;
  - the opening of a new reply: token 3, then the encoding of `assistant\n`;
  - a message being continued has no token 4 after it and no new turn.

  The role line and the content are two separate encodings and must stay two, because the
  tokeniser begins every call with a word-start piece. Nothing follows token 4: there is no line
  feed between messages. The format does not trim content (the rules of FMT-13 trim it before).
  An empty content is still its own, empty, encoding. The model was trained without a system
  message and is never given one (ENG-24).
- **FMT-12** *(Must match)* The two remaining formats.
  - Plain-text ChatML (Boris-2-Instruct), as the template in the model's tokeniser
    configuration renders it. Fixture: `plain-chatml.json`. Every message, the system message
    included, is `<|im_start|>` then the role then `\n` then the trimmed content then
    `<|im_end|>\n`; the opening of a new reply is `<|im_start|>assistant\n`; a message being
    continued is rendered without `<|im_end|>` and loses only the whitespace at its start. The
    whole conversation is one piece of ordinary text, tokenised in one call: the markers are
    plain characters that the tokeniser spells with several ordinary tokens. Two consequences:
    this format cannot tell a marker typed by the user from its own, which is a property of how
    the model was trained; and a reply ends on the marker's text, not on a token (FMT-14).
  - Text continuation (Shard-2). Fixture: `completion.json`, written by hand from the model's
    reference script. The prompt is the text of the latest message of the user, exactly as
    written, in one piece of ordinary text: nothing before it, nothing after it, nothing
    trimmed. Earlier turns and any system text are not part of it. A message being continued is
    that text followed directly by the partial answer.
- **FMT-13** *(Must match)* Which messages of a chat are sent, in order:
  - every message of the user, also one whose reply failed (two messages of the user in a row
    are possible and every format accepts them);
  - a reply only if it has text: a reply that failed, was stopped or ended without any text
    (or with nothing but whitespace) is left out, and so is the empty reply that is about to be
    written; a stopped reply that has text is part of the conversation;
  - a reply that is being continued is sent last, as the message to continue.

  For a chat model every text is trimmed (FMT-09), except that a reply being continued is
  trimmed at its start only. For a model that continues text nothing is trimmed anywhere.

### Tokens and sampling

- **FMT-14** *(Must match)* What ends a reply, and what is never produced:

  | Model | Ends a reply | Never produced | Takes back the token before it |
  | --- | --- | --- | --- |
  | Qwen3.5 0.8B | token 248046 (end of turn) or 248044 (end of text) | | |
  | Peacebell v1 291M | token 4 (end of turn) | token 0 | |
  | Boris-2-Instruct | the end-of-turn marker as text (a stop string), or token 0 (end of text) | | |
  | Shard-2 | token 1 or token 2 | | token 4096 |

  The end-of-turn marker is the ten characters of `<|im_end|>`. In addition, any token the model
  file itself marks as ending generation ends a reply. A token that ends a reply is neither
  shown nor put into the model's memory. A stop string is searched for in the text as the model
  wrote it (FMT-17).
- **FMT-15** *(Must match)* Sampling. The values of each model, from the model's published files
  (with `0.7` on Qwen3.5 0.8B for non-thinking text and reliable first-token tool invocation):

  | | Qwen3.5 0.8B | Peacebell v1 291M | Boris-2-Instruct | Shard-2 |
  | --- | --- | --- | --- | --- |
  | Temperature | 0.7 | 0 | 0.7 | 0.9 |
  | Top-k | 20 | 50 | 50 | 100 |
  | Top-p | 1.0 (off) | 0.9 | 0.9 | 1.0 (off) |
  | Min-p | 0 (off) | 0 (off) | 0 (off) | 0 (off) |
  | Repetition penalty | 1.0 (off) | 1.0 (off) | 1.1 | 1.0 (off) |
  | Presence penalty | 2.0 | 0 (off) | 0 (off) | 0 (off) |
  | Frequency penalty | 0 (off) | 0 (off) | 0 (off) | 0 (off) |
  | Seed | new for every reply | new for every reply | new for every reply | new for every reply |

  A token is chosen in exactly this order:
  1. The penalties, on the raw scores. The repetition penalty covers every token in the model's
     memory, the prompt as much as the reply, each token once however often it occurs: a score
     below zero is multiplied by the penalty, any other divided by it. The frequency and
     presence penalties cover the tokens of the reply and no token of the prompt: the score less
     the frequency penalty times the number of times the token occurs in the reply, less the
     presence penalty if that number is not zero. "The reply" is what the memory holds from the
     length it had when the first token of this reply was sampled; for a continued answer
     ("Continue", ENG-16) it is the whole answer, from the first token of its content in the
     prompt (after the role line and, for Qwen3.5, after the empty thinking block; for a model
     that continues text, after the user's text), so what was written before the continuation
     counts too. When the tokenizer puts no token boundary where the answer's content begins, or
     the answer is empty, the reply is counted from where sampling begins. No window limits them: the whole memory counts. A token is
     covered from the moment it is in the memory and no longer once it has been removed from it.
  2. The banned tokens are given a score of minus infinity.
  3. With a temperature above 0: the temperature is applied; then top-k (unless it is 0); then
     top-p (unless it is 1 or more); then min-p (unless it is 0 or less); then the random choice
     with the seed.
  4. With a temperature of 0 (or below one millionth): the most likely token is taken, and
     top-k, top-p, min-p and the seed have no effect. The penalties and the banned tokens still
     apply.

  The order is the one the models' reference implementations use: the truncations see the
  distribution after the temperature. llama.cpp's own default order applies the temperature
  last, which gives a different result, and its built-in penalties give all three the same
  tokens to look at; neither is used. A temperature set by the user replaces the temperature in
  this table and nothing else.
- **FMT-16** *(Must match)* Budget. With `context` the limit of the model's context in tokens
  (FMT-20) and `asked` the longest reply (the user's value for the model, or the model's own):
  - `reserve` = the smallest of `asked`, half of `context` (rounded down) and 4,096;
  - `minimum` = the smaller of `asked` and 16;
  - the conversation may begin at its first message or at any later message of the user. The longest
    such conversation whose prompt, in tokens, plus `reserve` is not more than `context` is sent,
    and the messages before its beginning are the ones reported as left out;
  - if not even the conversation that begins at the latest message of the user fits with `reserve`,
    that one is sent provided its prompt plus `minimum` is not more than `context`; otherwise the
    request is too long (ENG-05);
  - the context is then made to hold the prompt plus `reserve`, or `context` if that is less
    (FMT-20), and the reply may have at most the smaller of `asked` and the size the context then
    has less the prompt's tokens. A deletion counts as a token of the reply; the token that ends a
    reply does not.

  The lengths are counted in tokens of the rendered prompt, system text included, never in
  characters. A model that continues text has no earlier turns to leave out. The longest reply a
  user can set is therefore from 16 tokens to the smaller of half of `context` and 4,096 (MSET-11).
- **FMT-17** *(Must match)* The text of a reply, from the bytes of its tokens (ENG-14): bytes are
  decoded as UTF-8 across token borders, with one replacement character (U+FFFD) for each
  longest invalid prefix and the bytes of an unfinished character dropped at the end; stop
  strings are matched in the text before anything is trimmed, the one that completes first
  winning and, of two that complete at the same character, the one that began earlier; then
  whitespace (FMT-09) at the start of a new reply of a chat model is dropped. When a reply is
  finished by the model or by a stop string, the whitespace at its end is removed before it is
  stored; in every other case, and always for a model that continues text, it is stored exactly
  (MSG-08).

### Model files

- **FMT-18** *(Must match)* The model files are GGUF files (`Q8_0` for Qwen3.5 0.8B, 16-bit floats
  for the rest), converted from pinned revisions of their source repositories by the converters in
  this repository (`proseplow_quantize` quantises Qwen3.5 0.8B with strict IEEE-754 scalar
  arithmetic so that every build host produces identical bytes). The conversion is deterministic,
  and `models/manifest.json` is the authority for every hash, including the SHA-256 of each source
  file that is read:

  | Model | Bundled | Format | Source repository and revision | Bytes | SHA-256 of the converted file |
  | --- | --- | --- | --- | --- | --- |
  | Qwen3.5 0.8B | yes | `Q8_0` | `Qwen/Qwen3.5-0.8B` at `2fc06364715b967f1860aea9cf38778875588b17` | 811,841,632 | `653a04885da14810425f939a60a1aa583c3a157909d75b4c8bbdf1e560c574ce` |
  | Peacebell v1 291M | yes | `F16` | `wayneworkman2012/peacebell-v1-291M` at `a44de191d94e8bf944b31a482fc0f04fa4433eb1` | 583,680,096 | `df565d191ad1506227f0fb645822ad0224538dcd3a540eb5497ab00ab8dc1868` |
  | Boris-2-Instruct | yes | `F16` | `opencerebral/Boris-2-Instruct` at `9f60d918ffeeaca15e3caf9d349d8ca34ea5cc7d` | 291,853,184 | `758d2df848b418064c3e0f7b640c99ff3cad2d8734341d8c4253abc74e6860c6` |
  | Shard-2 | yes | `F16` | `Glint-Research/Shard-2` at `46b9eb99c475694a1129ad8f3a9825d244a8ec79` | 99,048,160 | `c4b8e0fa3a9ef78a24708d5876fe56f6e4cafb44fd89049933bba562b140b67f` |

  Peacebell, Boris-2 and Shard-2 are architectures that llama.cpp does not have; they need the
  architecture files and patches of `native/`, and Peacebell also the tokeniser front-end
  (NAT-02). Against the 32-bit reference models the 16-bit files must stay within a mean KL
  divergence of 1e-5 (5e-5 for Boris-2) and agree on the most likely token at 99.5% of positions
  or more; the tests of `native/tests/` hold them to that and to the reference's greedy replies
  token for token, and verify Qwen3.5 0.8B's deterministic `Q8_0` conversion, session
  behaviour, context sizing and sampling penalties.
- **FMT-19** *(Free)* How a model file is carried and opened (packaged inside the app, mapped
  from an offset, the fallback to reading it), the threads (NAT-03), the choice among processor
  variants (NAT-04), the size of a chunk of prompt (32 tokens, and from 1,024 tokens in memory on
  the model's chunk of a deep read, ENG-11; both change the reading times of FMT-20), the number of checkpoints (4, and two that follow a reply, one taken every 32 tokens),
  the delays of the writer (1 second for lazy writes, 10 seconds at a lock), the names of files
  inside the private storage as far as FMT-03 does not fix them, and every matter of layout and
  colour.
- **FMT-20** *(Must match)* The size of a context. All sizes are in tokens. `total` is the device's
  memory in bytes, `available` the memory counted as available now and `low` the amount at which the
  system considers memory low (ENG-31); `start` is the size the context was opened with, `trained`
  the smaller of the catalogue's and the model file's trained context, `bytes` the model's bytes for
  each token and `seconds(n)` the time its reading times (MODEL-04), scaled as ENG-30 says, give
  for reading `n` tokens from nothing:
  - the reading times are measured points (`n`, `s`) with both strictly increasing, and the point
    (0, 0) in front. Between two points `seconds` is interpolated on a straight line. Beyond the
    last point (`N`, `S`): with `c1` and `c2` the average seconds per token of the last two
    segments and `m1` and `m2` their middles, `g` = the larger of 0 and (`c2` - `c1`) / (`m2` -
    `m1`) (0 when there is only one segment), and `seconds(n)` = `S` + `c2` (`n` - `N`) + `g` / 2
    ((`n` - `m2`)² - (`N` - `m2`)²);
  - scaled by a factor `f`, every `s` is multiplied by `f`;
  - `cap` = a quarter of `total`; `floor` = the larger of a fifth of `total` and twice `low`;
  - `byMemory` = `trained` if `cap` holds that many tokens at `bytes` each, and otherwise the number
    of tokens `cap` holds, rounded down to a multiple of 1,024; in either case not less than the
    smaller of `start` and `trained`. With `bytes` not known, `byMemory` = `trained`;
  - `byTime` = the largest `n` with `seconds(n)` not more than 120, rounded down to a multiple of
    1,024, and not less than `start`; with no reading times known, `start`;
  - the limit with no size chosen = the smallest of `trained`, `byMemory`, `byTime` and a limit
    found by ENG-33, and then not less than the size the context has now; the limit with a size
    chosen = that size, held between 1 and `byMemory`, and not more than a limit found by ENG-33;
  - the steps = `start`, twice `start`, four times `start` and so on while below the limit, then the
    limit; only the limit when it is not above `start`;
  - the sizes offered for choosing (MSET-19) = the steps from `start` to `byMemory`; a stored size
    stands for the largest of them not above it, or the smallest (MSET-22);
  - the budget of a step, with `held` the bytes of the tokens of the context as it is (its size
    times `bytes`) = the smaller of `cap` and `held` + `available` - `floor`, and not less than 0.
    The bytes of a step that are held against it are those of its tokens (ENG-31);
  - the budget of an opening = `cap`, whatever `available`, `floor` and `low` are (ENG-36);
  - when a reply needs more than the context has, `needed` = the prompt's tokens plus `reserve`
    (FMT-16), or the limit if that is less. The target is the smallest step not below `needed`. The
    size taken is the largest whole multiple of 256 tokens above the present size and not above
    the target whose bytes are not more than the budget: the target itself when it fits, and
    otherwise a size below it that need not be a step, found by halving (ENG-33); if there is
    none, or while the system reports low memory (ENG-32), none is taken.

  The quarter, the fifth, the factor of two, the 120 seconds and the 1,024 are the values of one
  policy that the engine and the settings share. For `byMemory` the engine takes `bytes` from what
  the loaded model reports for two sizes, and the settings take it from the catalogue; for a step
  the bytes of a size are what the loaded model reports for that size, less what it reports beyond
  the tokens of the size it has (ENG-31). What `total`, `available` and `low` are is the platform's
  to say.

## 26. Security model (THREAT, DEC)

**Source:** `README.md` ("Security", the whole section), the classes under `security/`,
`MainActivity.kt`, `ScreenSecurity.kt`, the tests named in sections 3 to 10 and 17, and
`SourceRulesTest.kt`. The reasons below are the ones the code, its tests and the README give.

Many features of this app exist for the lock and the encryption. This section states the
threats they are designed for, those they do not address, and each decision with its reason
as a property a port has to preserve. A port that provides the screens of sections 2 to 8
without these properties has not reached parity.

### The threats the app is designed for

- **THREAT-01** Someone who holds the device, or a copy of its storage, without the passphrase
  and without an enrolled finger. Every chat, draft, title, shared Markdown file, user-trusted TLS
  certificate, setting and system prompt is on
  disk only encrypted (STORE-04). Every guess at the passphrase needs the device's own key
  store (KEY-03), so a copy of the storage cannot be used to guess away from the device, and
  guesses on the device through the app are slowed down (PASS-06).
- **THREAT-02** Someone who looks at the device while the app is locked, at the list of recent
  apps, or at the notifications. The lock screen shows nothing of a conversation, the preview
  is always hidden (PRIV-07), and the notifications are fixed sentences (BG-07).
- **THREAT-03** Other software that captures the screen (screenshots, recordings, screen
  sharing). The window is marked secure unless the user has allowed capture, for at most 10
  minutes, and a screen on which a passphrase is typed is marked secure whatever was allowed
  (PRIV-01 to PRIV-06).
- **THREAT-04** Other apps. The app has one entry point, takes no taps through overlays,
  gives no text to autofill, to the keyboard's learning, to the text classifier or to entries
  other apps put into the selection menu, hides what is copied from the clipboard preview, takes
  part in no backup and opens no network connection unless Wikipedia is switched on for a model or
  the user explicitly fetches a TLS certificate in Trusted certificates (PRIV-09 to PRIV-16,
  STORE-19, STORE-35, MSET-23, MSET-24).
- **THREAT-05** What a model writes. Images are never loaded, a link is only handed on after
  the user has seen its full address and confirmed it, and text that spells a chat marker does
  not close or open a turn (MD-03, MD-05, FMT-09).
- **THREAT-06** What stays in memory after a lock. The key is erased from memory, the model's
  memory of the conversation is cleared, and once the app is out of sight its process is
  ended, which releases every copy that could not be overwritten (LOCK-17, END-01).
- **THREAT-07** A build that gains an unapproved manifest permission, a native library with a
  network client or a model that is
  not the pinned one. The build checks for each of these and fails (BUILD-01 to BUILD-03).

### What the app does not protect against

- **THREAT-08** Anyone who knows the passphrase and, while fingerprint unlock is on, anyone
  whose fingerprint is enrolled on the device.
- **THREAT-09** The unlocked app. Whoever holds the device while the app is unlocked reads
  everything, and the app stays unlocked in the background for the time the user chose. With
  "Finish the answer after locking" on, the lock screen shows, but for up to 10 minutes, and then
  the closing of LEASE-03, the data key and the conversation are in memory as if the app were
  unlocked; nothing on the screen
  gives access to them, but whoever can read the process's memory in that time finds them. The
  lock happens on time only while the platform keeps the app running out of sight (BG-16):
  with the app's background use restricted, or the keep-alive refused or stopped, it is made up
  for only when the frozen process may run again or the app is opened, and until then the key
  and the decrypted chats are in the memory of the frozen process (MEM-11), for hours if the
  device is left alone.
- **THREAT-10** A compromised device. Root access, malware with system privileges or an
  exploited system can read the app's memory while it is unlocked, record what is typed and
  capture the screen whatever the app asks for. The app relies on the platform's separation of
  apps.
- **THREAT-11** Guessing on the device itself by someone with root access. The count of wrong
  attempts is in a plain file and can be reset, and code that runs as the app can use the binding
  key; the 600,000 iterations can then be computed elsewhere in advance, so that a guess costs one
  operation of the key store. If the key store can be made to give up the binding key, the
  passphrase key is only as strong as PBKDF2 with 600,000 iterations. In both cases the strength of
  the passphrase alone decides how long guessing takes.
- **THREAT-12** The keyboard, the clipboard and accessibility services. A keyboard sees
  everything typed into it and may ignore the request not to learn. Text the user copies leaves
  the app and can be read by the keyboard and by the app it is pasted into. An accessibility
  service the user has enabled can read what is on the screen, chats included (but not a
  passphrase, PASS-13).
- **THREAT-13** Capture the user allowed, and capture from outside: during a screenshot
  allowance anything that can capture a screen can capture the unlocked app, and a camera
  pointed at the device is never prevented.
- **THREAT-14** Traces in memory after a lock, for as long as the process lives (MEM-04,
  MEM-05): the app ends the process only once it is out of sight and has nothing to finish, and
  cannot end it while a write to failing storage does not return. And whatever the system moved
  to compressed swap.
- **THREAT-15** An older copy of a file put back. The encryption proves what a file is, not that
  it is the newest version. Someone who can write the app's private storage, without knowing any
  key, can replace a chat or the settings with an older copy of the same file and can put back a
  chat that was deleted; the app accepts both without notice. An older lock configuration is
  accepted in the same way unless the passphrase was changed after it was written. An older saved
  memory of the model put back is read back only as the memory of the very messages and tokens
  it was made from (STORE-25), so it changes no answer; its name and its date still delete it
  with its chat or its oldest message.
- **THREAT-16** Another app that imitates this one. The app cannot show the user that the screen
  in front is its own; an app that may draw over others can show a look-alike screen, or frame a
  button without overlapping its window. Discarding covered and partially covered taps (PRIV-13)
  blocks single-window overlays and cutout overlays on Android 10 and later, and the measure of
  PRIV-14 is a mitigation on the Android versions that need it, not a complete defence against a
  look-alike screen.
- **THREAT-17** Loss, and deletion by others. A forgotten passphrase, an uninstalled app or a
  lost device loses the chats, and "Reset app data" needs no passphrase, so anyone who holds the
  device can delete everything, though not read it.
- **THREAT-18** What the files reveal without being decrypted, to someone who can read the
  app's private storage: that the app is installed and which models it carries; how many chats
  there are, their sizes and when they were changed; how many shared Markdown files exist in
  `notes/`, their encrypted sizes and when their files were written (never their virtual `.md`
  paths or folder names); whether `trusted-certs.enc` exists, its encrypted size and when it was
  last written (never the pinned hostnames or certificate bytes); whether the model's memory of a
  conversation is kept (STORE-24), of which chat, how large it is (which says roughly how long
  that conversation is), the date of the oldest message it was made from, and, by when the
  file last changed on the medium, roughly when the app last left the screen or locked after
  that conversation; and the content of
  the lock configuration (whether fingerprint unlock is on, whether an answer is finished after
  locking, how many wrong attempts were made and when, and which version of the terms was agreed
  to and the date and time of that agreement, TERMS-12).
- **THREAT-19** What the notifications tell: that the app is writing an answer, or has finished
  one, or is unlocked and waiting to lock itself, or is locking (BG-04), and when. Nothing else.
- **THREAT-25** What the expiry of messages (CHAT-22) does not do. Deleting is not erasing:
  the medium may keep the encrypted bytes of an expired message (THREAT-20), and text that
  was decrypted stays in the memory of the process until it ends (MEM-04, MEM-05). Nothing
  expires while the app does not run: deletion happens when it starts, is unlocked, or runs
  while unlocked. A date set forward on the device makes messages expire early, and the trusted
  time then stays ahead until the real date catches up (CHAT-24). A kept copy of a chat that
  could not be read completely (STORE-09) cannot be rewritten: its older messages stay until
  the copy's own date, that of its newest message, is past the limit, which can be up to one
  more limit period after they expired. The list of chats cannot be changed without the key: it
  keeps the titles of the chats deleted while the app was locked, encrypted, until the next
  unlock (STORE-22). The files' dates (STORE-21) tell anyone who can read the private storage
  when each chat last changed.
- **THREAT-20** Old data on the storage medium. Deleting a chat deletes its file, but the medium
  may keep the encrypted bytes until it reuses the space; they stay as unreadable as they were,
  and after a reset the keys that could open them are gone. Changing the passphrase does not
  replace the data key (KEY-07). The saved memory of the model (STORE-28) makes far more of them:
  every save writes the whole memory again, up to about 1.5 GB, and the copy it replaces is only
  deleted. SECSET-15 off stops that.
- **THREAT-21** What another app does with a link it was handed (MD-06, MSET-15): it uses the
  network. The app only passes the address on.
- **THREAT-22** A development build: it can be debugged, and its private files can be read by a
  computer the user authorised for debugging. It runs only the model files of its APK, as a
  release build does (MODEL-23).
- **THREAT-23** The inputs of a build that are pinned by version or name only (library packages,
  tool-chain packages), as opposed to those pinned by hash (the llama.cpp commit, the build
  tool's distribution, the model files).
- **THREAT-24** Anything an outside review would have found: the code has been reviewed for
  security once, within the project, and no outside party has audited it.
- **THREAT-26** A hardware key that was deleted, on a device whose key store does not promise
  that it is gone. The app deletes hardware keys: the binding key of an earlier passphrase, the
  fingerprint key when fingerprint unlock is turned off or replaced, and every key at a reset.
  Whether a deleted key can come back is the key store's affair. On the phone that was tested
  (Android 17) the key store offers apps no separate secure element (no StrongBox), and a key
  that an app generates there does not carry the property by which the platform guarantees
  that a deleted key is permanently unusable (rollback resistance: it was absent from the
  attestation of a key generated for the test, and the platform's interface for apps has no way
  to ask for it). Someone who copied the device's whole storage, the key store's own files
  included, before a deletion and can write that copy back to the same device may therefore
  get such a key back; that takes more than access to the app's private storage (compare
  THREAT-15), and it was not tried.

### Decisions and their reasons

Each item names a decision, what the sources say about why, and the property a port must keep.
Where the code, the tests or the README give a reason, it is given as the reason. Where they
only state a rule, the item says so and states its effect instead of inventing a motive.

- **DEC-01** *The lock cannot be switched off* (LOCK-01). Stated as a rule, and built so that it
  cannot be otherwise: the data key only ever exists wrapped by the passphrase key and,
  optionally, the fingerprint key, so there is no key that opens the data without the user
  (KEY-02). Preserve: no setting, stored field or code path makes the data readable without a
  passphrase or an authorised biometric.
- **DEC-02** *A passphrase of the app's own, never a PIN, and never the device's PIN, pattern or
  password* (PASS-01, BIO-01). Reason for the passphrase: in the cases the lock cannot rule out
  (THREAT-11), the strength of the passphrase alone decides how long guessing takes. The exclusion
  of the device credential is stated as a rule, in three places: the rules refuse digits alone, the
  biometric prompt cannot fall back to the device credential, and no key of the app can be
  authorised by it. Its effect is that whoever can unlock the device cannot, by that alone, open the
  app. Preserve: all three.
- **DEC-03** *The passphrase key depends on a key that cannot leave the device* (KEY-03).
  Reason: a copy of the lock configuration cannot then be attacked away from the device; every
  guess needs this device's key store. A new binding key for every new passphrase means that an
  older copy of the configuration, with an older passphrase, no longer opens once its key is
  deleted. Preserve: guessing needs the device, and replacing the passphrase invalidates older
  configurations.
- **DEC-04** *A slow derivation with enforced bounds, implemented in the app* (KEY-04). Reason:
  nothing read from the file can then make the derivation fail, hang or run with weakened
  parameters; and the app's own implementation turns the passphrase into bytes in an array it
  overwrites afterwards, with a result that never depends on how a library converts characters.
  Preserve: the bounds are enforced on reading, and passphrase bytes are overwritten after use.
- **DEC-05** *Passphrases are normalised* (PASS-03). Reason: the same text can be typed as
  different sequences of code points depending on the keyboard; without normalisation a
  passphrase set with one keyboard would not unlock with another, and there is no recovery.
  Preserve: the normal form and the encoding, for ever.
- **DEC-06** *An attempt is counted on disk before it is checked* (PASS-05). Reason: ending the
  app in the middle of a check must not avoid the count. Preserve: the order.
- **DEC-07** *Waits are timed on the device clock and never on the date and time* (PASS-08). Reason:
  the device clock never runs ahead of real time, so following the date would make no wait any
  harder to cut short, while the date can be set by anyone holding the device, or corrected by the
  network, in either direction. A wait that followed it could be cut short by setting the date ahead
  or, worse in an app without any recovery, held for as long as the date was set back: the right
  passphrase refused for days because a clock was corrected. Preserve: nothing a holder of the
  device can set shortens a wait or stretches it beyond one full delay.
- **DEC-08** *Nothing is deleted after wrong attempts* (PASS-10). Stated as a rule. Its effect,
  together with THREAT-17: a person who cannot unlock can delete the data only by the reset,
  deliberately.
- **DEC-09** *The fingerprint key is held in hardware, needs the strongest class of biometric
  for every single use, cannot be authorised by the device credential, and is invalidated when
  the enrolled biometrics change* (BIO-01, BIO-12). Stated as the properties of the key. Their
  effect: the wrap cannot be opened by software alone, by a weaker biometric, by the device
  credential, or by a finger enrolled after the user turned the feature on; after such a change
  the passphrase is needed. Preserve: all four.
- **DEC-10** *Changing how the app unlocks needs the passphrase, entered within the last 2
  minutes; a fingerprint unlock gives no such proof* (PASS-12). Stated as a rule. Its effect:
  neither an enrolled finger nor a moment with the unlocked app is enough to replace the
  passphrase or to add or remove a way in. Preserve: the three actions that need the passphrase,
  and the limit.
- **DEC-11** *A fingerprint unlock ends a streak of wrong passphrases* (BIO-09). Reason: someone
  who only ever unlocks by fingerprint would otherwise carry failures from months ago, and one
  more wrong passphrase would start at the long waits.
- **DEC-12** *Only "no strong biometric enrolled" removes fingerprint unlock on the platform's
  word* (BIO-13). Reason: any other unavailability may pass, and the passphrase serves until the
  fingerprint works again. A wrap is removed otherwise only when its own, authorised key cannot
  open it, because it is then of no further use.
- **DEC-13** *No recovery, and a reset that asks for a typed word but for no passphrase*
  (RESET-01, RESET-06). No recovery is stated as a rule: there is no recovery key, no reset link
  and no second way in. The reset asks for no passphrase because it is the way on when the
  passphrase is forgotten. Preserve: no second way in exists, in the app or outside it.
- **DEC-14** *A reset deletes the keys first and waits for every late write; set-up is never
  offered over existing data* (RESET-07, SETUP-10). Reasons: from the moment the keys are gone
  nothing stored can be decrypted, whatever else still gets deleted; a write that landed after
  the deletion would put a file back; and a new key made over old data would make that data
  unreadable for good. Preserve: the order, the wait, and the refusal.
- **DEC-15** *Keys are replaced crash-safely, and a write is durable before anything depends on
  it* (KEY-05, STORE-05, STORE-06, SETUP-07). Reason: a stop at any point, a power loss
  included, must leave the stored configuration referring to a key that exists, and no data may
  be encrypted with a key whose only wrap a power loss could still take away. Preserve: new key
  first, durable configuration second, deletion of the old key last.
- **DEC-16** *Every blob is authenticated together with what it is* (KEY-01). Reason: a blob
  moved to another file or handed to another store must not open. The limit is stated, not
  hidden: which version of a file it is, is not authenticated (THREAT-15).
- **DEC-17** *At a lock the screens go within the same call, and the key goes after bounded
  waits whatever is stuck* (LOCK-17, LOCK-18). Reasons: nothing of the chats or settings may
  stay referenced by the interface; and a write or a native call that hangs must not keep the
  key alive. Preserve: every wait before the key is destroyed is bounded, and a destroyed key
  can be used for nothing.
- **DEC-18** *Decrypted data lives only inside a session, and what becomes of a session at a
  lock is decided in one place* (LOCK-10, LOCK-17). Reason: the lock can then end everything
  that holds decrypted data without knowing what a session contains. Nothing that outlives a
  session (the engine, the keep-alive, the notifications, the window policy) holds the key or
  anything decrypted. Preserve: both.
- **DEC-19** *"In the background" begins when the screen is no longer shown, not when it loses
  the focus* (LOCK-12). Reason: the fingerprint prompt and the question about notifications take
  the focus too and must not lock the app.
- **DEC-20** *An answer may be finished behind the lock, by default, for at most 10 minutes*
  (section 6). Reason: an answer the user asked for is finished instead of lost when the app
  locks by itself. The price, which is told to the user where the feature is switched
  (SECSET-05): until then the key is still in memory. Preserve: the screen is locked regardless;
  the limit is enforced even if a timer is late; unlocking is the full check, because a key that
  happens to be in memory must shorten nothing; only a key that equals the session's key
  reattaches it; "Lock now" and a reset end it; and it can be turned off.
- **DEC-21** *The model stands aside while a key is derived* (PASS-11, ENG-22). Reason: the
  derivation is meant to take a second or two of one core, a person is waiting for it, and next
  to a model that keeps the fast cores busy it took several times as long. Preserve: the pause
  lasts exactly as long as the derivation, ends whatever the derivation's result, and changes
  nothing else.
- **DEC-22** *The app ends its own process once it is locked, idle and out of sight* (section
  7). Reason: a lock overwrites the key, but copies of a conversation stay in memory that
  nothing can overwrite (strings, buffers a native library has freed); the end of the process is
  the only thing that releases them all. Preserve: no readable copy of a conversation remains
  once the app is locked and out of sight.
- **DEC-23** *Nothing can be captured by default, and an allowance is temporary and exists in
  memory only* (PRIV-01, PRIV-02, PRIV-06). Reason: nothing the app shows should end up in a
  screenshot or a recording unless the user has allowed it for a while; and because nothing of
  an allowance is stored, there is nothing in any file that could turn screenshots on, and a
  fresh start is always secure from its first frame. That it ends when the screen turns off is
  stated as a rule. Preserve: every start is blocked from its first frame, and an allowance
  cannot outlive its limit, the screen turning off or the process.
- **DEC-24** *A screen on which a passphrase is typed is never captured, and the preview in the
  list of recent apps is always hidden* (PRIV-03, PRIV-04, PRIV-07). The first is stated as a
  rule. Reason for the second: that picture of the app is shown without the user doing anything,
  so no allowance of the user's covers it.
- **DEC-25** *A passphrase field shows no character, tells accessibility services none, and
  hands its content over as an array that is overwritten* (PASS-13, PASS-14). Reasons: showing
  the last typed character for a moment is enough for a camera, a screen recording or someone
  watching to read a passphrase one character at a time; any accessibility service the user has
  enabled could otherwise read the passphrase while it is in the field; and a string cannot be
  overwritten.
- **DEC-26** *Every clip is marked as sensitive, through one wrapper, and the app does not start
  without it* (PRIV-09). Reason: everything that can be copied out of the app is text that is
  otherwise only stored encrypted, so there is no clip that should not be marked; with one
  wrapper no clip can leave without passing it; and to carry on without it would be to let
  clips out unmarked without anybody noticing. Copying itself must keep working.
- **DEC-27** *The keyboard is asked not to learn, autofill is excluded, smart selection is off
  and the selection menu is an allow-list* (PRIV-10 to PRIV-12). The purposes are given one by
  one: nothing in the app (passphrases, prompts) is to be offered to or saved by an autofill
  service; selecting text in a chat must not hand that text to the system's text classifier,
  which on some devices is supplied by the manufacturer or by another app; and chat text should
  not leave the app by a tap on a menu entry that another app put there. The menu is held to a
  list of what is known, not cleared of what is unwanted, so that an entry of a new kind is
  dropped until it has been looked at.
- **DEC-28** *Taps under another app's overlay are discarded* (PRIV-13). Reason: an app that may
  draw over others can put a harmless-looking picture over this one and let the taps through,
  so that the user presses a button of this app ("Allow screenshots", "Lock after", a
  confirmation) without seeing it.
- **DEC-29** *One entry point, in a task of its own, and nothing else that another app can
  call* (PRIV-14). Reason: on the platform versions that allow it, another app could otherwise
  have one of its screens placed in this app's task, where it comes up in place of the lock
  screen and can ask for the passphrase.
- **DEC-30** *Notifications carry one fixed sentence each* (BG-07). Reason: a notification is
  shown outside the app, on the device's own lock screen and to whatever is allowed to read
  notifications. Preserve: no content, no title of a chat, no name of a model, and code that
  cannot reach them.
- **DEC-31** *A link from an answer asks first and shows its full address, only web and mail
  links are handed on, and images are never loaded* (MD-03, MD-05, MD-06). Reason: a model can
  write an image or a link to any address, and what a link says and where it leads can differ.
  Nothing is ever fetched for an answer.
- **DEC-32** *The model card opens at a tap, without a question* (MSET-15). Reason: the address
  is the app's own, fixed in the catalogue, built in one place and shown on the row that opens
  it; and that one place yields no address at all, rather than one that leads somewhere else,
  for a repository written in any unexpected way.
- **DEC-33** *Strict manifest permission allow-list enforced by the build; no native library with a
  network client; no request through another process; models never downloaded* (BUILD-01, BUILD-02,
  PRIV-16, MODEL-02). Reason: a dependency could otherwise add a permission unnoticed; llama.cpp's
  helper library carries an HTTP client and a downloader; and a request made by another process on
  the app's behalf (such as a downloadable-fonts provider) is not prevented by manifest
  permissions. Preserve: the allow-list as a property of the package that is checked at build time,
  and all network I/O isolated inside `network/WikipediaHttpClient.kt` (DEC-59, DEC-60).
- **DEC-34** *No backup and no transfer to another device* (STORE-19). Stated as a rule. A fact
  beside it: the files would be of no use elsewhere, because the key they depend on cannot leave
  the device (KEY-03).
- **DEC-35** *No logging, no conversation text in a technical detail, nothing decrypted in the
  state the platform saves* (BUILD-06, PRIV-15, APP-14). Reason: saved state is written by the
  system, in the clear; the others are stated as rules of the same kind. Preserve: chat text,
  prompts and key material reach no storage outside the encryption.
- **DEC-36** *Data that could not be read completely is never written over without a copy, and a
  chat that cannot be read is left exactly as it is* (STORE-09, STORE-10). Reason: a chat that
  will not open is lost to its owner, and a later version may be able to read what this one
  cannot; breaking the rule would lose data silently.
- **DEC-37** *The content of a message always reaches the model as ordinary text* (FMT-09).
  Reason: text that merely looks like a control token, typed by the user or quoted by the model,
  must never close a turn or open one.
- **DEC-38** *Every size from outside is limited before memory is allocated for it, and the
  sampler is never asked to choose among nothing* (NAT-06, NAT-10). Reason: the native library
  allocates at once for whatever size it is handed, and a device ends the process long before
  such a call returns; and with every candidate ruled out its samplers name an arbitrary token
  or end the process.
- **DEC-39** *A model gets into a package only as the pinned file, and no build of the app looks
  for any other* (BUILD-03, BUILD-10, MODEL-23). Reason: a model file from anywhere else would be packaged, or
  run, with nothing vouching for it.
- **DEC-40** *A destroyed key hands out nothing* (KEY-06). Reason: a destroyed key is all zeros,
  and zeros must never be taken for a key: data sealed with them would be readable by anyone,
  and wrapped under a new passphrase they would replace the only copy of the real key.
- **DEC-41** *A development build is a different app* (APP-16, BUILD-11). Reason: installing,
  clearing data, uninstalling and running the tests on a device must never be able to touch a
  real installation and the chats in it.
- **DEC-42** *The fingerprint works only for a chosen time after the last unlock or the moment
  the last lock was due, and never after a restart; running out deletes nothing* (BIO-18). The owner's decision. Reasons:
  a device left alone for long, or restarted, should need the passphrase, while ordinary use
  keeps the fingerprint working; the date and time can be set by anyone holding the device, so
  only the device clock and the count of starts are used; and the check is made only when the
  app is opened, so deleting the key when the time is up would add nothing against someone who
  can get past the check, and would force setting fingerprint unlock up again each time.
  Preserve: a restart always ends the period; whatever cannot be decided counts as run out; a
  lock that ran late starts the period when it was due; the check is made again at the moment
  of use; and running out never removes fingerprint unlock.
- **DEC-43** *A scheduled background job, and the permission it needs to survive a restart*
  (BG-12, SECSET-14). The owner's decision of 2026-11-23, which added `RECEIVE_BOOT_COMPLETED` as
  the eighth entry of the build's allow-list (BUILD-01). Reasons: messages are to expire whether
  or not the app is opened, and a job that ends with a restart would stop deleting after the
  first one. Preserve: the job is used only while its switch is on and cancelled when it is
  off; it has no receiver of its own (the platform's scheduler handles the restart); it runs the
  lock's own clean-up through the lock and never beside it; it never touches a key, loads a
  model or shows anything; and it never keeps the process alive longer than its work.
- **DEC-44** *While the app is unlocked and out of sight with a timed lock pending, it keeps
  itself running until that lock has happened* (LOCK-13, BG-16). The owner's decision of
  2026-11-23, after it was measured that the platform freezes the process about a minute after
  it leaves the screen, so that a lock of 5 or 15 minutes never happened while the app was away
  and the key stayed in memory until it was opened again. Reasons: the lock is to happen when
  the user chose; the keep-alive that finishes an answer exists already and needs no new
  permission. Preserve: the same keep-alive and notification as an answer, no second one; a
  refusal or loss changes nothing else and leaves no session alive on false grounds; the lock is
  still made up for at the return; and after the lock everything goes on as before, the end of
  the process included. "Immediately" needed none until the lock began to save the model's
  memory; it now has it for the closing of the session (DEC-55).
- **DEC-45** *Messages expire by their age, judged by dates and not by keys* (CHAT-22 to
  CHAT-24, STORE-21 to STORE-23, SECSET-13). The owner's decision of 2026-11-23: one limit for
  every chat, 7 days unless the user chooses otherwise, with "Never" among the choices.
  Reasons: what is no longer on the device cannot be read by whoever gets into it later; and
  expiry is to happen whenever the app runs, also while it is locked, when only whole files can
  be judged, by their dates. Giving the messages of every day a hardware key of their own, to
  be destroyed when the day expires, was considered and set aside: on the phone that was tested
  the key store does not promise that a deleted key is gone (THREAT-26), so it would have
  bought only finer deletion while locked, at the price of a new layout for the chats.
  Preserve: a message goes up to one step early and never late; a date set back keeps nothing
  alive (CHAT-24); the default is only ever taken from settings that were read (SECSET-13);
  the readable copy of the limit decides only what is deleted while locked and is corrected at
  every unlock; and nothing is deleted from under a session that is alive (LOCK-22).
- **DEC-46** *Opening a model is held to a quarter of the device's memory alone* (ENG-36). The
  owner's decision of 2026-11-23. Reasons: the system makes room for the app in front by ending
  others, so memory that is taken at that moment is not memory the opening lacks; and a model
  refused at opening leaves the user with no model at all, while a refused step of growth only
  caps the conversation. Preserve: what is available at the moment, the floor and the system's
  report of low memory bound every step of growth, and none of them the opening.
- **DEC-47** *An answer that is being finished behind the lock can be stopped without the
  passphrase* (LEASE-14). Reason: stopping only ever takes away what someone holding the device
  could otherwise wait for; it opens nothing and shows nothing. Preserve: it ends the session at
  once, as "Lock now" does (LEASE-08), but closes it as every other end of a lease closes it,
  saving the model's memory while the keep-alive runs (LEASE-03, LEASE-14); and it does nothing
  when no session is being finished.
- **DEC-48** *A development build runs only the models its package carries* (MODEL-23,
  BUILD-10, APP-16). Stated as a rule: in behaviour a development build is the release build.
  Its effect: a model file placed in the app's storage is run by no build of the app, so
  nothing runs that the build did not vouch for (DEC-39), and what is tested is what is
  released. Preserve: only the device tests of the native binding use a placed file, in the
  storage of their own test package.
- **DEC-49** *The model's memory is saved when the app leaves the screen and when an answer ends
  out of sight, and a lock by itself only finishes that* (STORE-28). The owner's decision of
  2026-11-23. Reasons: the timed lock runs on a timer in a process that the platform freezes
  about a minute after it leaves the screen, so a save made only at the lock would often run
  late or never; a save begun on leaving the screen was measured to finish in about 2 seconds
  for 600 MB out of sight. Preserve: the lock still saves when nothing was saved before it, and
  only within its bound, and only while something keeps the device awake (DEC-55).
- **DEC-50** *"Lock now" never saves the model's memory* (LOCK-16). The owner's decision of
  2026-11-23. Reason: the strongest lock stays as fast as it was and leaves nothing alive a
  moment longer; the price is that after "Lock now" a conversation is read again from where the
  last save left it, or from nothing. Preserve: it starts no save, waits for none, stops one in
  progress, and keeps a memory an earlier save completed.
- **DEC-51** *A lock waits at most 10 seconds for the save* (LOCK-17, step 4). The owner's
  decision of 2026-11-23: a fourth bounded wait beside the three that were there. Reason: at
  the speeds measured out of sight, 10 seconds cover the largest memory with room to spare;
  longer would keep the key alive longer for little. Preserve: the key is destroyed whatever
  became of the save, and nothing more of the save can be sealed afterwards.
- **DEC-52** *Keeping the model's memory is on by default, with a switch* (SECSET-15). The
  owner's decision of 2026-11-23. Reason: reading a long conversation again after every lock
  costs minutes; the price (storage, a longer lock by itself, more old ciphertext on the
  medium) is stated where it is switched. Preserve: off deletes at once, and nothing is saved
  or read back while off.
- **DEC-53** *One saved memory, of the conversation the model last worked on* (STORE-24). The
  owner's decision of 2026-11-23. Reasons: a memory can take up to about 1.5 GB, and one for
  every chat would need a cap and more of the engine; switching chats is rarer than locking.
  Whether a memory is worth saving at all is the engine's rule (20 seconds of reading, ENG-38).
- **DEC-54** *Only on Android 12 and later* (STORE-30). The owner's decision of 2026-11-23.
  Reason: on Android 9 to 11 the platform's cipher would leave a copy of every chunk of the
  model's memory in memory that cannot be wiped. Preserve: the check is made in one place, and
  where it fails nothing is saved or read back and any memory file is deleted.
- **DEC-55** *A lock by itself saves the model's memory only while something keeps the device
  awake* (LOCK-13, LOCK-17, BG-16). The owner's decision of 2026-11-23, after it was found
  that a lock by itself with "Immediately", or one whose keep-alive was lost, did
  seconds of saving with nothing keeping the device awake, so that the device could sleep in the
  middle of it with the key and the conversation in memory. A session is closed unattended (the
  closing that saves and may wait) only when the keep-alive really runs at that moment, by the
  same test a lease uses; otherwise immediately, saving nothing, the key overwritten at once. So
  that "Immediately" still saves, the keep-alive (the same service, wake lock and notification)
  is started when the app locks as it leaves the screen, the moment the platform still allows
  it, and held until that session's key is gone; with it the notification says "Locking the
  app…" for the seconds the lock takes. The keep-alive is asked for only when the closing would
  keep anything at all; when it would not, the closing is immediate at once. Preserve: no
  saving without the keep-alive, and a save that is under way stops the moment the keep-alive
  ends; no keep-alive is asked for a closing that would keep nothing; a refusal, or no answer
  within 5 seconds, makes the closing immediate; "Lock now" never saves and needs no
  keep-alive. What the keep-alive does not cover: the wait of up to 5 seconds to hear of it,
  and the three bounded waits every closing has (LOCK-17), which a device that sleeps through
  them prolongs.
- **DEC-56** *After an answer the conversation is read ahead in its history form* (ENG-43 to
  ENG-45, CHAT-25, CHAT-26). The owner's decision of 2026-11-23, after it was measured on the
  phone that Qwen3.5 reads every answer a second time before the next reply (about 13 seconds
  for 1,000 tokens): its own template opens the turn being written with an empty think block
  and renders the same answer without it once it is history (FMT-10), so the memory and the
  next request part four tokens before the answer, and no layout faithful to the template
  avoids that. The reading cannot be avoided, only moved: it is done while the person reads
  the answer. At once after an answer that ended by itself; after one that can be continued
  only when the user starts typing a new message, because a read-ahead replaces the end of the
  answer in memory and "Continue" would then read it again, while without one "Continue" stays
  quick (ENG-09). Never merely because the app was unlocked, opened or came back, never out of
  sight and never behind the lock: it costs processor time and battery, and is wasted when no
  new message follows. Rejected: keeping the think block in earlier answers, which changes what
  the model is asked against its template; and keeping the end-of-reply state beside the
  read-ahead for "Continue", which is unsound (ENG-43). Preserve: the read-ahead does only what
  the next request would do, never clears the memory, never grows the context, never leaves
  turns out, and gives way to everything within a chunk.
- **DEC-57** *Shard-2 is bundled under the licence its model card declares* (MODEL-01,
  MODEL-21). Two decisions of the owner. On 2026-11-22: no model ships without an established
  licence, and Shard-2 was taken out of the bundle (kept in the catalogue, the manifest and the
  tests, but neither packaged nor offered), because its repository, `Glint-Research/Shard-2`,
  names a licence only in the metadata of its model card (`license: mit`) and has no licence
  file and no copyright line. On 2026-11-23 the owner accepted that declaration as the model's
  licence, and Shard-2 was bundled again as a fourth model. The basis, checked against the
  repository that day: one branch, whose head is commit
  `46b9eb99c475694a1129ad8f3a9825d244a8ec79` (2026-11-03), the revision the manifest pins; the
  card's metadata at that commit says `license: mit`; no file of the repository is a licence and
  none carries a copyright line. Preserve: the third-party notices give the MIT permission text,
  attribute the model to the publisher of its repository as the card declares, and name the
  repository and that commit as where the declaration is made; they invent no copyright line
  with a year or a person's name. A later revision of the model is a new decision, made on what
  that revision's repository says. The rule itself stands for every other model: a licence must
  be established before a model is bundled.
- **DEC-58** *The agreement to the terms records the date and time it was given* (TERMS-12,
  TERMS-22, TERMS-23). The owner's decision of 2026-11-23, which replaces the sentence of the
  terms' specification that nothing but the version is recorded ("no date, no time"): the
  version is recorded together with one date and time, the moment "Agree and continue" was
  pressed, and the chat screen gains "Information", which shows the statements and that moment.
  No time is recorded for each statement, and no copy of the answers. The time is taken from the
  date and time a person can set, because it is a record for the person and nothing is timed by
  it; it is stored in the lock configuration, beside the version, because that is the only place
  the flow can write before a key exists, and so it can be read by anyone who can read the app's
  private storage (THREAT-18). Preserve: one time, for the version on record, replaced by the next
  agreement; a configuration in which the version and the agreement disagree counts as damaged.
- **DEC-59** *Qwen3.5 0.8B in full Q8_0 alongside bundled Peacebell, Boris-2 and Shard-2, plus
  shared encrypted Markdown files and optional English Wikipedia tools* (MODEL-01, MODEL-17,
  MODEL-21, MSG-24, MSET-23, STORE-33, STORE-34, FMT-18, NOT-01, NOT-08, NOT-09). The owner's
  decisions for `v0.2.0` (2026-12-01): `Qwen/Qwen3.5-0.8B` quantised deterministically across all
  weight matrices to `Q8_0` (`811,841,632` bytes) ships alongside `Peacebell v1 291M`,
  `Boris-2-Instruct` and `Shard-2` (all four bundled, `1,786,423,072` bytes total), halving
  Qwen3.5's footprint versus 16-bit floats while avoiding the memory pressure and context pruning
  that `Qwen3.5 2B` caused on a 5.5 GB phone. Tool-capable models (`supportsTools = true`:
  `Qwen3.5 0.8B`, at `temperature = 0.7`) receive two per-model switches, both off by default:
  shared encrypted `.md` files inside the app's sealed storage (with a dedicated Markdown files
  panel for viewing, editing, folder management and `.md`/`.tar` import and `.tar` export) and
  English Wikipedia search, reading and grepping converted to Markdown on the device over HTTPS
  confined to `en.wikipedia.org`. Preserve: deterministic host quantisation without `llama-common`;
  all four models bundled; tools off by default per model; no network contact unless Wikipedia is
  turned on for the active model.
- **DEC-60** *Configurable MediaWiki endpoint, encrypted `host:port` self-signed TLS leaf-certificate
  pinning, direct Wikipedia-to-vault saving, and Android 17 `ACCESS_LOCAL_NETWORK`* (APP-02,
  STORE-33, STORE-35, MSG-06, MSG-24, MSET-23, MSET-24, BG-11, BUILD-01, FMT-08, NOT-01, NOT-08).
  The owner's decisions for `v0.3.0` (2026-12-20): a global
  Wikipedia section in Settings lets the user replace the default `https://en.wikipedia.org`
  MediaWiki endpoint with any `http://` or `https://` MediaWiki base URL (omitting the Wikimedia
  contact email on custom endpoints, raising limits to 30 s connect, 120 s read and 16 MiB for
  slower self-hosted instances, and running an automatic two-step search + first-article-retrieval
  health check driven by build-only `WIKIPEDIA_PROBE_QUERY` / `WIKIPEDIA_PROBE_SEARCH_LIMIT`); a
  dedicated Trusted certificates panel fetches a server's public
  leaf certificate via a handshake-aborting TLS check that transmits no HTTP request, displays its
  details and warnings, and stores user-trusted pins encrypted in `trusted-certs.enc` bound strictly
  to `host:port`; `save_article_to_local_storage` (advertised and accepted only when both
  `markdownFiles` and `wikipedia` are enabled) saves full rendered Wikipedia articles directly into
  the encrypted Markdown vault without re-generating them via inference; and
  `android.permission.ACCESS_LOCAL_NETWORK` joins the manifest allow-list (ten
  merged entries total) so apps targeting Android 17 (`targetSdk = 37`) can reach LAN MediaWiki
  mirrors once granted at run time.

## 27. Planned tools: design considerations (TOOL)

**Update:** Shared encrypted Markdown files (`STORE-33`, `MSG-24`, `MSET-23`), Wikipedia
search/read/grep and direct `save_article_to_local_storage` vault saving (`MSG-24`, `MSET-23`,
`MSET-24`, `BUILD-01`) are now built for tool-capable
models. The remaining tools below (Brave web search, inline calculator, alarms, and background
autonomous tasks) are **not** built; the design notes below record what the architecture provides
and what remains open for those remaining tools.

**Source of what is provided today:** `core/.../core/prompt/PromptFormat.kt`,
`core/.../core/prompt/Qwen35ChatMlFormat.kt`, `core/.../core/engine/InferenceEngine.kt`,
`core/.../core/engine/LlamaEngine.kt`, `core/.../core/engine/GenerationEvent.kt`,
`core/.../core/chat/ChatMessage.kt`, `core/.../core/chat/SessionCodec.kt`,
`core/.../core/chat/PromptHistory.kt`, `data/SealedFile.kt`, `data/SettingsStore.kt`,
`security/AppFiles.kt`, `security/AppLock.kt`, `security/UnlockedSession.kt`,
`background/AnswerWork.kt`, `app/build.gradle.kts`; tests
`core/.../core/engine/LlamaEngineGenerationTest.kt`, `core/.../core/chat/SessionCodecTest.kt`,
the fixtures under `core/src/test/resources/golden/`.

### The intention

- **TOOL-01** The tools the owner intends, none of which exists:
  - a search of Wikipedia, and reading a Wikipedia article, with the article converted to
    Markdown by the app;
  - a web search through Brave, with the user's access token stored in the encrypted settings;
  - "memory" files in Markdown that the model can update, and free-form Markdown files that it
    can create and read later, all stored encrypted, with a search over those files in the
    manner of grep;
  - a calculator, in the form the models were trained on rather than a new one;
  - setting and deleting alarms on the device;
  - running in the background and posting a notification when something is done or needs
    attention.
- **TOOL-02** Two rules stand over all of them. Inference and the delivery of models never use
  the network, tools or not: models are packaged in the app and never downloaded by it. And the
  network, when a tool needs it, is something the user turns on for that tool; until then the
  app is as section 28 describes it.

### What is provided for, what is intended, what is open

- **TOOL-03** *Describing tools to a model.* The intention: the instructions are plain text in
  the system message.
  - Provided today: a request has a second field of system text beside the model's system
    prompt (`GenerationRequest.extraSystemText`, `PromptInput.extraSystemText`). There is a
    single rule for where it goes (`PromptInput.systemText()`): the system prompt, a blank line,
    then the extra text; either alone when the other is absent. Every chat format renders its
    system message from that, and each of the three chat fixtures has the case "system prompt
    followed by extra system text". The engine passes the field through, and a test holds it to
    that.
  - Only intended: nothing produces such text; the chat layer never sets the field.
  - Limits found in the code: the engine gives a model that was trained without a system message
    no system text of any kind (ENG-24), so instructions sent this way do not reach Peacebell,
    and the text-continuation format ignores system text altogether. The system text is never
    left out when a conversation is shortened (ENG-04) and counts against the model's context
    (MODEL-04), which for Boris-2 is 2,048 tokens and cannot grow.
  - Open: which models get tools at all, and how long the instructions may be.
- **TOOL-04** *A call written by the model.* The intention: the model writes a call as one line
  in the syntax of a Python call; some models have another, native form, and Qwen's resembles
  XML.
  - Provided today: a request can carry stop strings of its own, and the end of the reply says
    which one stopped it (ENG-15), so a reply can be ended at a marker a caller chooses. The
    comment on the reasons for which a reply ends anticipates one for "a reply that ends in a
    tool call", and a stored reason that a reader does not know is read as absent (FMT-07).
  - Only intended: nothing recognises, parses or carries out a call. The Qwen format reproduces
    the model's template for a conversation without tools; the template's own way of describing
    tools and of writing calls is not implemented.
  - Open: the exact syntax for each model, and what happens to a call that cannot be parsed.
- **TOOL-05** *A tool's result in the prompt.* The intention: each prompt format has one place
  where a result is rendered.
  - Provided today: the roles a format knows are a closed list of two (`PromptRole`), and every
    format decides its layout in one branch over the role, with a comment at that branch saying
    that a tool result will be rendered there; adding a role makes the compiler point at exactly
    those places, and at the one place where stored messages are mapped to prompt messages
    (`promptHistory`). For Qwen the template's rule that a message of the user wrapped in
    `<tool_response>` tags is not a query is already implemented and has two cases in its
    fixture (FMT-10). The text-continuation format has no place for a result and says so.
  - Only intended: no role for results exists, in the prompt or in a stored chat.
  - Open: the layout of a result for Peacebell and for the plain-text format (their comments say
    "a message with a role of its own" and nothing more).
- **TOOL-06** *The calculator, as an inline tool.* The intention: the models were trained on
  lines of the form `expression = output`, ending in `#### result`. Generation pauses, the app
  appends the value to the partial text of the answer, and generation continues.
  - Provided today: the two engine abilities this needs. A reply can be stopped at a string the
    request names, and a partial answer can be continued from its last character with only the
    continuation reported (ENG-15, ENG-16). The test "an inline tool - stop, append the result,
    continue" runs the whole pattern through the engine over a scripted native layer: the reply
    stops at ` = `, the caller appends the stop string and the value, the continuation is asked
    for, and the question and the model's own words are reused from memory instead of being
    read again. Each chat fixture has the case "continue after an inline calculation".
  - Only intended: there is no calculator, the chat layer names no stop strings and has no step
    that appends to an answer in flight, and the form of the lines exists only in that test.
  - Limits found in the code, for whoever builds it: when a stop string ends a reply, the text
    reported is exactly what stood before it, so the caller puts the stop string back itself;
    the chat layer, as it is, removes whitespace at the end of a reply that a stop string ended
    (MSG-08), which an inline tool must not suffer; and on the models that
    cannot remove the end of their memory (NAT-08) a continuation costs a return to the last
    checkpoint whenever the appended text does not simply extend what the memory holds.
  - Open: how the paused answer, the value and the continuation appear in the chat while they
    happen.
- **TOOL-07** *Stored chats that tolerate what they do not know.* The intention: tool calls and
  tool results can be added to the stored form without a migration.
  - Provided today: the reading rules of FMT-07, each of which a test holds: unknown fields are
    ignored everywhere; a message with a role the reader does not know is left out and counted
    while the chat still loads; an unknown status or finish reason falls back; a newer schema
    version is read and noted. New fields of a message are added with a default.
  - What that tolerance amounts to, exactly: a version that does not know a role does not show
    those messages, says so (CHAT-17), and keeps a copy of the file before it writes over it
    (STORE-09); the file it then writes no longer contains them. Nothing is lost for good, but
    the two versions do not show the same chat.
  - Open: the stored form of a call and of a result.
- **TOOL-08** *Encrypted files for tools.* The intention: memory files and free-form files are
  stored encrypted like everything else, and can be searched.
  - Provided today: storage is not specific to chats. An encrypted file is a blob sealed with a
    namespaced purpose (`SealedFile`, `SealedDirectory`, `Purposes`), written atomically,
    subject to the rule that unread content is never written over, and written through the
    one background writer. A new store needs a name space of its own and three rules it must
    follow, which is all the lock relies on: its files end in `.enc` and lie under the private
    files directory outside `security/`; every blob is sealed with a purpose; and a reset
    deletes everything. The lock then knows that the store's data exists, and a reset removes
    it, without either being changed (STORE-02, RESET-07).
  - Only intended: the files themselves, the model's ways to read, create and update them, and
    the search.
  - To keep in mind: the name of a file on disk can be read without any key (THREAT-18). Chats
    are named by random ids for that reason, and an id must fit FMT-03. What a tool file is
    called by the model or the user is therefore content, and where that name is kept is open.
    A search can only run where the files can be decrypted, which is inside an unlocked session.
- **TOOL-09** *A secret in the settings.* The intention: the access token of the search service
  is stored in the encrypted settings.
  - Provided today: the settings are one sealed file, and a setting added later is a new field
    with a default that old files simply lack (FMT-08). The settings type documents this very
    case: a secret needs nothing more than that, and must only be left out of the text form of
    the settings, as the system prompts are, so that it cannot reach a log.
  - Open: where the field sits in Settings, how it is shown once entered, and whether changing
    it needs the passphrase.
- **TOOL-10** *An engine that needs no screen.* The intention: a tool run, or a background task,
  uses the engine without a screen being there.
  - Provided today: the engine's interface assumes no interface, lifecycle or thread (ENG-02),
    the module it lives in has no dependency on the platform at all, and the chats with the
    reply that may be running belong to the unlocked session, not to a screen (CHAT-18).
- **TOOL-11** *Working while the app is locked.* Whether a background task may keep the data key
  in memory while the app is locked was an open question when the lock was designed. Two things
  in the code answer for it.
  - The decision is taken in one place. What becomes of the unlocked session when the app leaves
    the unlocked state is decided in a single function (`AppLock.endSession`), and the lock knows
    a session only through a small interface (`UnlockedSession`): it asks whether the session
    has unfinished work, tells it to start nothing new, waits for the work with a limit, and
    either closes it or hands the same session back after a full unlock.
  - "Finish the answer after locking" (section 6) is the first answer, and the pattern a
    background tool run would follow: the screen locks at once; the session lives on behind it
    with its key for a bounded time; unlocking is never shortened; "Lock now" and a reset always
    end it; the keep-alive is held until the key is gone; and then the process ends.
  - Its limits, as built: it only applies when the app locks by itself, and only if the user
    left the setting on, and while the keep-alive runs; it lasts at most 10 minutes and the
    closing after them (LEASE-03); a session behind the lock starts nothing
    new, neither a reply nor a model load, so a run that needs a further generation after a tool
    has answered (TOOL-06 is such a run) stops at that step; the keep-alive can only be started
    while the app is in front or at the moment it leaves the screen (BG-02), so work that begins
    in the background has nothing to keep its process alive; and the process ends as soon as the
    work does, so nothing that needs the key can wait in the background for a later moment. The
    one thing that starts the app later by itself is the background maintenance job (BG-12),
    which runs while the app is locked, never has a key, and holds the process only for its own
    work (BG-14): a place for further chores that need no key, not a way for work that needs
    one to wait.
  - Open: whether any of these limits is to be widened for tools, and what the user is told
    when it is. Each widening keeps the data key in memory for longer while the app looks
    locked (THREAT-09).
- **TOOL-12** *Saying that something is done or needs attention.*
  - Provided today: the two notifications of section 18, the single place that decides when "an
    answer is ready" is said and to whom (`AnswerWork`), and the rule, held by a test, that a
    notification is one fixed sentence that carries nothing of a chat (BG-07).
  - Only intended: a notification for a finished tool run, and any notion of "needs attention".
  - To keep: whatever is added says nothing about its content, for the reason of DEC-30.
  - Open: its wording, and when it is shown.
- **TOOL-13** *The network.* Network code lives in a package of its own (`network/`) behind core
  interfaces (`WikipediaTransport`, `CertificateFetcher`), talks only to the configured MediaWiki
  endpoint (or a user-submitted HTTPS host when inspecting a certificate), and is off until the
  user turns a tool on; the build's list of permissions is enforced by `VerifyManifestPermissions`
  (BUILD-01).
  - Provided today: `network/WikipediaHttpClient.kt` is the single class in the app or core that
    opens a network connection (enforced by `SourceRulesTest`, BUILD-06); no browser or `WebView`
    exists in the app; no native library with a network client is linked (BUILD-02); and the chat,
    settings and About screens state when Wikipedia lookups leave the phone and to which endpoint
    (CHAT-21, MSET-23, MSET-24, ABOUT-02).
  - Only intended (for future Brave web search): a separate opt-in search transport and encrypted
    API token field in `AppSettings`.
  - To keep: a web tool does not change how a link written by a model is treated (MD-05), and
    it does not make inference or the delivery of models use the network (TOOL-02).
- **TOOL-14** *Alarms.* Nothing provides for them today. Setting and deleting an alarm is an
  action outside the app, on the user's device, which nothing in the app does at present;
  whatever permission it needs would be an addition to the list of BUILD-01. Open: everything
  else, including whether the model may set one without the user confirming it.
- **TOOL-15** *Showing a tool at work.* Open: how a call, its result and a failure of a tool
  appear in a chat. What exists and would apply to a result shown as Markdown: nothing is
  fetched for it, images appear as their alternative text, and a link asks first (section 13).
- **TOOL-16** *Tools and a short context.* A conversation is shortened by whole turns, and a
  turn begins at a message of the user (ENG-04). Open: whether a tool's result belongs to the
  turn that asked for it or can begin one, which decides whether a result can be separated from
  its call when the oldest turns are left out.

## 28. What the app does not do (NOT)

**Source:** the absence of each thing in `app/src/main/AndroidManifest.xml`, in the sources and
in `strings.xml`; `SourceRulesTest.kt` for the absences a test enforces.

Parity includes the absences. A port that adds one of these has changed what the app is.

- **NOT-01** No background or unrequested network use. Inference and model delivery are strictly
  offline; no models, fonts, updates or remote configuration are ever downloaded. Only when the
  user explicitly switches on Wikipedia for a model (MSET-23) does the app send that model's
  MediaWiki API lookups to the configured Wikipedia endpoint (`https://en.wikipedia.org` by default,
  MSET-24), or fetch a server's leaf certificate when explicitly submitted in Trusted certificates
  (STORE-35).
- **NOT-02** No account, no sign-in, no synchronisation between devices, no server of any kind.
- **NOT-03** No analytics, no crash reporting, no advertising, no tracking, and no logging of
  anything by the app's own code.
- **NOT-04** No backup, export or import of chats, and no way to hand a chat to another app
  other than copying text out of it. The app is not a share target and handles no links. (Markdown
  workspace files in STORE-34 can be imported from `.md` or `.tar` files and exported as `.tar`
  through the system document picker.)
- **NOT-05** No recovery of a forgotten passphrase, no hint, no way to show what was typed, no
  PIN, no unlocking with the device's credential, no setting that turns the lock off, no
  deletion after wrong attempts, and no staying unlocked across a start.
- **NOT-06** No browser inside the app, no loading of images, no previews of links, and no link
  from a model that opens without a question.
- **NOT-07** No chat attachments, pictures, voice input or spoken output: text only.
- **NOT-08** No tools outside the app's own sandbox and the configured Wikipedia endpoint: a model
  cannot set an alarm, run shell commands, touch files outside the shared encrypted Markdown vault
  (STORE-33), or contact any host other than the configured MediaWiki endpoint when Wikipedia is
  turned on (MSET-24, section 27).
- **NOT-09** No model that the user downloads, imports or deletes; no runtime quantisation
  (Qwen3.5 0.8B is quantised at build time to `Q8_0` and the ported models ship
  as 16-bit floats, FMT-18); no use
  of a graphics processor or neural accelerator; never two models in memory; never two replies
  at once.
- **NOT-10** No settings for a single chat and no setting for all models; no control over top-k,
  top-p, the penalties, the seed, the size a context starts with or what ends a reply; no "thinking"
  mode for Qwen3.5; no reproducible reply.
- **NOT-11** No renaming of a chat, no search across chats, no folders, pins or archive, no
  alternative versions of an answer to go back to, no selecting several chats, and no undo of a
  deletion.
- **NOT-12** No display of speeds or token counts, and no diagnostics screen, although the
  engine computes the figures (ENG-23).
- **NOT-13** No setting for the theme, the font size or the language; the app follows the
  system and is in English.
- **NOT-14** No widget, no shortcut, no quick action, and no notification that carries content
  or offers an action.
- **NOT-15** No lasting permission to take screenshots, and no setting for the preview in the
  list of recent apps or for the keyboard's learning.
- **NOT-16** No queue of messages and no automatic restart of an answer that was interrupted: an
  answer that was stopped, by anything, stays stopped until the user continues it or asks again.
- **NOT-17** Nothing is written on the user's behalf: no reply is started without a tap, and an
  answer is never begun while the app is locked.
- **NOT-18** No promise that the system never ends the app for lack of memory. The engine takes
  memory only after asking how much there is (ENG-31), but what a system reports can change a moment
  later, and a system may end an app without refusing anything first. What is kept then is the chat
  on the disk (STORE-07): every message as it was sent, and the answer under way as far as it had
  been written, at most a second behind.

## 29. The terms (TERMS)

**Source:** `core/.../terms/Terms.kt` (the constants, the list of states, the match of the
confirmation, the second without response), `core/.../terms/TermsProgress.kt` (where a person
stands in the flow), `core/.../terms/ButtonPlacement.kt` (TERMS-20), `terms/TermsText.kt`,
`terms/TermsScreens.kt`, `security/AppLock.kt` (`start`, `acceptTerms`, `declineTerms`,
`setUp`, `reset`), `security/LockManager.kt` (`setUp`, `acceptTerms`), `security/LockConfig.kt`
(`TermsAgreement`), `MainActivity.kt`, `chat/ChatScreen.kt`, `settings/AboutScreen.kt`; tests
`core/.../terms/TermsTest.kt`, `core/.../terms/TermsProgressTest.kt`,
`core/.../terms/ButtonPlacerTest.kt`, `terms/TermsTextTest.kt`, `security/AppLockTest.kt`,
`SourceRulesTest.kt`, `app/src/androidTest/.../terms/TermsFlowOnDeviceTest.kt`.

A gate that every user passes before the app can be used. Before set-up, and again whenever the
terms change, the app shows ten statements one at a time. The upper half of the screen holds the
statement; the lower half holds the two buttons "I agree" and "I do not agree", at new random
places for every statement. "I agree" moves to the next statement, and "I do not agree" leaves
the app. A last screen lists all ten statements and requires the words I agree to be typed.
Until that is done, no other screen can be reached. The app records the version of the terms
that were accepted and the date and time they were.

The app asks and does not verify. It adds no location permission, no date-of-birth entry, no
network use and no content filter.

Two constants decide the terms, and are read from one place everywhere:

| Name | Value in version 2 | Meaning |
| --- | --- | --- |
| `TERMS_VERSION` | 2 | The version of the terms this build asks for |
| `BLOCKED_STATES` | California, Colorado, Connecticut, Georgia, Hawaii, Idaho, Iowa, Maine, Nebraska, New Hampshire, New York, Oregon, Rhode Island, Tennessee, Utah, Washington | The states named in statement 2, in alphabetical order |

`BLOCKED_STATES` holds every state with an enacted chatbot law as of 23 November 2026, including
laws not yet in force. Adding a state is a change of TERMS-15.

- **TERMS-01** The statements, in this order:
  1. "I am 18 or older."
  2. "I am not in any of these US states, and I will not use this app there: {states}."
  3. "This app runs AI models on my phone. Their output can be wrong, misleading or offensive,
     and nobody reviews it."
  4. "This app is not a doctor, lawyer, therapist or other professional. I will not rely on it
     for medical, legal, financial or safety decisions."
  5. "This app is not for emergencies or crisis support. In the US, I can call or text 988."
  6. "By default, my messages are deleted after 7 days. I can change this in Settings."
  7. "My passphrase cannot be recovered. If I forget it, everything in the app is lost for
     good."
  8. "This app is provided as is, with no warranty. To the extent the law allows, its authors
     are not liable for any harm or loss from my use of it."
  9. "I am responsible for how I use this app and what I do with its output."
  10. "Missouri law governs these terms, and any dispute will be brought in courts located in
      Missouri."

  Where they are listed together (TERMS-10, TERMS-16) each is shown as "{n}. {statement}", the
  number counting from 1.
- **TERMS-02** `{states}` is made from `BLOCKED_STATES`, in alphabetical order: one name stands
  alone; two are joined by " and "; three or more are separated by ", " with " and " before the
  last ("California, Colorado, …, Utah and Washington"). If the list is empty, statement 2 is
  left out and the count of statements is one lower.
- **TERMS-03** The number of days in statement 6 is the default of SECSET-13. A test holds the
  two together.
- **TERMS-04** The flow is shown in two cases, and in no other:
  - when nothing is stored, before the set-up screen (SETUP-01);
  - when a lock configuration exists and the version it records (TERMS-12) is lower than
    `TERMS_VERSION`, before the lock screen.

  The failure screens (RESET) are not preceded by it.
- **TERMS-05** While the flow is showing, no other screen can be reached by any route: the
  launcher, the list of recent apps, a notification, a link or another app. There is no way to
  skip it and no way to agree to everything at once. No model is loaded and no chat is opened
  until it is finished: the lock neither sets up nor unlocks anything while it asks for the
  terms.
- **TERMS-06** Each statement has its own screen. Under a top bar, the screen is divided into
  an upper half and a lower half.
  - The top bar shows the title "Before you start" and, except on the first statement, the
    back button ("Back").
  - The upper half shows, in this order: "Statement {n} of {total}"; "Read the statement, then
    choose a button. The two buttons change places on every screen."; and the statement's
    text. If they do not fit, the upper half scrolls.
  - The lower half holds two buttons and nothing else: "I agree" and "I do not agree". They
    have the same size, shape and colours, and neither is emphasised. TERMS-20 says where they
    are placed.
- **TERMS-07** Pressing "I agree" shows the next statement, and after the last statement the
  confirmation screen (TERMS-10). There is no checkbox and no "Next" button.
- **TERMS-08** "Back" returns to the statement before. Agreement to that statement is not
  kept: it is shown as if for the first time, with its buttons placed anew, and "I agree" must
  be pressed on it again to move on. The system's back action does what "Back" does, and on the
  first statement it leaves the app. From the confirmation screen "Back" returns to the last
  statement, and what was typed into the field is gone.
- **TERMS-09** Every screen of the flow, each statement and the confirmation screen, has the
  button "I do not agree". Pressing it leaves the app at once, without a dialog or a question.
  Nothing is recorded, and the progress of TERMS-13 is thrown away: the next start shows the
  first statement and an empty field.

  **On Android:** the task is finished and removed from the list of recent apps. Once nothing
  of the app is on screen, the process ends (END-01), in the one place it is ever ended.
- **TERMS-10** After the last statement comes the confirmation screen. It can only be reached
  by pressing "I agree" on every statement in order. Its buttons do not move. It shows, in
  this order:
  - the title "Confirm";
  - every statement of TERMS-01, numbered, as plain text;
  - "These terms apply to this build of the app. The source code is licensed separately under
    The WCPULT License, Version 1.0.";
  - "I have read and understood every statement above, and I agree to all of them.";
  - a text field labelled "Type the words I agree";
  - the button "Agree and continue";
  - the buttons "Back" and "I do not agree" (TERMS-09).
- **TERMS-11** The field starts empty and is never filled in for the user. "Agree and continue"
  is enabled only while the field matches: leading and trailing blanks are dropped, a run of
  blanks counts as one, letter case is ignored, and the result must be exactly `i agree`. The
  keyboard's action key does what the button does, and nothing when the button is disabled.

  **On Android:** the field is an ordinary text field that is excluded from autofill.
- **TERMS-12** Agreement is recorded in the lock configuration (FMT-06) as the version agreed
  to, `acceptedTermsVersion`, and beside it, for that version, the date and time "Agree and
  continue" was pressed (`acceptedTerms`, TERMS-23). A file without the fields means 0 and no
  time. Nothing else is recorded: no time for each statement and no copy of the answers.
  - On a first run the agreement is held in memory until set-up succeeds and is written with
    the first configuration (SETUP-07). SETUP-06 still holds: until then nothing exists. If the
    process ends before set-up succeeds, the flow is shown again.
  - When a configuration already exists, the agreement is written and made durable (STORE-06)
    before the lock screen is shown. If that fails, the confirmation screen stays and shows
    "Something went wrong: {detail}", and "Agree and continue" can be pressed again.
  - A later agreement, to a higher version, replaces the earlier one with its time.
- **TERMS-13** Progress through the flow is kept in memory only. Turning the device, or leaving
  the app and returning while the process lives, keeps the place and the typed text. A new
  process starts at the first statement with an empty field, and so does the next start after
  "I do not agree" (TERMS-09). Once the flow is left for any other screen, the next flow begins
  at the first statement.
- **TERMS-14** After a complete reset (RESET-08) nothing is stored, so the flow is shown again
  before set-up. This holds for every reset: from the lock screen, from the failure screens and
  from the security settings. An agreement that was held in memory for a set-up that had not
  happened yet is dropped by a reset too.
- **TERMS-15** `TERMS_VERSION` is raised whenever any of these change: the wording of a
  statement, the wording of the two lines above the field in TERMS-10, `BLOCKED_STATES`, or the
  default of SECSET-13. A test holds a digest of all of them against the version, so changing
  one without raising the version fails the build.
- **TERMS-16** The About screen (ABOUT-02) has the button "Terms". It opens a screen titled
  "Terms" that shows "You agreed to these statements (version {n}).", "You agreed to all of them
  on {date and time}." (TERMS-23), every statement of TERMS-01, numbered, and the line about the
  build and the source code from TERMS-10. The text can be selected and copied. Nothing on it
  can be changed, and it has neither "I agree" nor "I do not agree". It has a back button
  ("Back"). The button of TERMS-22 opens the same screen.
- **TERMS-17** The statements are shown in English whatever the language of the device, and
  are not translated. Neither are the two lines above the field in TERMS-10.
- **TERMS-18** The flow is shown while the app is not unlocked, so its screens cannot be
  captured (PRIV-03).
- **TERMS-19** Accessibility:
  - the titles "Before you start", "Confirm" and "Terms" are marked as headings (A11Y-05);
  - when a statement appears, a screen reader's focus moves to its text, and "Statement {n} of
    {total}" is announced politely (A11Y-02);
  - each of the two buttons is read by its own words. A screen reader meets them in the order
    of their places on the screen, which changes with every statement;
  - the buttons keep the platform's full touch target, and the text follows the user's font
    size and wraps (A11Y-08).
- **TERMS-20** The two buttons of a statement screen are placed at random each time a statement
  appears, and again whenever the size of the lower half changes (the device is turned, the
  window is resized, or the font size changes).
  - Both buttons have the size of the one with the longer label, and are never wider than the
    lower half less its margins; a label that does not fit wraps.
  - Each lies wholly inside the lower half, at least 16 dp from its edges and clear of the
    system bars.
  - The two never overlap, and at least 24 dp of empty space separates them, across or
    vertically.
  - Within those rules every pair of places is equally likely, so either button can be to the
    left or right of the other, or above or below it. The places on one screen do not depend
    on the places on any other.
  - If the lower half cannot hold both buttons under these rules, they are placed one above
    the other, 24 dp apart, in the middle, in random order, and the lower half scrolls.
  - The buttons appear in their places without animation.

  The placement is one function of the area, the button size and a source of random numbers, so
  that a test can drive it with a fixed seed. The function draws the pair of places exactly
  from those that fit, without drawing again: two places conflict only when they are close both
  across and vertically, so the pairs that fit can be counted and drawn from directly, and the
  time it takes is bounded however narrowly the area holds the two.
- **TERMS-21** For the first second after a statement appears, and after the buttons are
  placed anew (TERMS-20), neither button responds, and both are shown as disabled. This keeps
  the second tap of a double tap from landing on a button that has just moved under the finger.
  The second is counted on the device clock.
- **TERMS-22** The chat screen's top bar has, immediately to the left of "New chat" (CHAT-04), a
  button described as "Information". It opens the screen of TERMS-16: the statements of the
  accepted version, numbered, and once, the date and time all of them were agreed to.
- **TERMS-23** The date and time recorded with the agreement (TERMS-12) is the moment "Agree and
  continue" was pressed, by the date and time a person can set (not the device clock), stored in
  milliseconds since 1970 and shown in the device's time zone and in its format for dates and
  times. It is in the lock configuration, which must be readable before the app is unlocked, so
  anyone who can read the app's private storage can read it (THREAT-18). It is a record for the
  user: nothing is timed or decided by it.
