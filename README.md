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
Wikipedia tool for a model, which sends only its lookups to the configured MediaWiki endpoint
(`https://en.wikipedia.org` by default).

<p align="center">
  <img src="docs/prose-plow-demo.gif" width="300"
       alt="The app on a phone in airplane mode: Qwen3.5 0.8B answers why the sky is blue, then Shard-2 continues a sentence in a new chat">
</p>

<p align="center"><sub>Recorded on the test phone in airplane mode. Qwen3.5 0.8B answers a question, then
Shard-2 continues a text in a new chat. The typing is sped up; the answers play at the speed the
phone wrote them.</sub></p>

There are no binary releases and no official signing key. You build the app yourself from this
repository and sign it with a key of your own, and this file says how: from a bare Ubuntu 24.04
machine to an APK on a phone, with every tool, the version of it that worked, and every command.
Gradle does all of it, model conversion and signing included, in one command. The instructions for Windows and macOS are untested best
effort until someone offers corrections by pull request.

| | |
| --- | --- |
| Version | 0.3.0 |
| Runs on | Android 9 (API 28) or later, 64-bit ARM (`arm64-v8a`) only |
| Tested on | One phone: a Samsung Galaxy XCover7 Pro with Android 17 |
| Built on | Ubuntu 24.04 LTS, x86_64, with command-line tools only (no part of Android Studio) |
| Licence | The WCPULT License, Version 1.0; see [LICENSE](LICENSE) and [Licence and third-party notices](#licence-and-third-party-notices) |

## Contents

- [What the app does](#what-the-app-does)
- [The models](#the-models)
- [Security](#security)
- [Build from source on Ubuntu 24.04](#build-from-source-on-ubuntu-2404)
- [Connecting a phone](#connecting-a-phone)
- [Windows (untested)](#windows-untested)
- [macOS (untested)](#macos-untested)
- [Tests](#tests)
- [Adding and removing a model](#adding-and-removing-a-model)
- [Project layout](#project-layout)
- [Contributing](#contributing)
- [Licence and third-party notices](#licence-and-third-party-notices)

## What the app does

Everything in this list is in the code today.

Before anything else:

- **Terms to agree to.** Before the first set-up, after every reset of the app's data, and
  again whenever a new build changes them, the app shows its terms one statement at a time,
  each with the buttons "I agree" and "I do not agree" at new random places, then asks for the
  words "I agree" to be typed. "I do not agree" closes the app. The app records which version
  of the terms was agreed to and the date and time "Agree and continue" was pressed, in
  `lock.json`; the information button on the chat screen, and "Terms" under About, show the
  statements and that date and time. Among the ten statements, the user confirms being 18 or
  older and not being in any of 16 US states (the list is in
  [`FEATURES.md`, section 29](FEATURES.md#29-the-terms-terms)), agrees that Missouri law governs
  the terms, and accepts that the app is provided as is, with no warranty. The app asks and does
  not check: it adds no location permission, no date of birth and no content filter.

Chats:

- **Several chats.** They are listed in a drawer that slides over the conversation. A chat is
  named after its first message, is stored from its first message or draft on, and can be
  deleted for good.
- **A model for each chat, switchable in the middle of it.** The top bar shows the chat's model;
  tapping it opens the list of the models this build carries. Every answer is labelled with the
  model that wrote it. One model is in memory at a time, and it is loaded when it is needed.
- **Stop, answer again, continue, edit.** A reply can be stopped while it is being written. An
  answer can be asked for again, which replaces it and everything after it. A reply that was
  stopped or reached its length limit can be continued by the model that wrote it. One of your
  own earlier messages can be edited, which removes everything after it and has the model answer
  the new text. A request that failed can be tried again.
- **A page of settings for each model.** Settings lists the models, each with its current
  values on one line; tapping a model opens its own page, which can also put the model's own
  values back.
- **A link to each model's card.** A model's page, and the About screen, show the address of
  the model's page on Hugging Face (`huggingface.co/<owner>/<name>`) and open it in the phone's
  own browser at a tap. The app has no browser of its own and loads nothing itself.
- **A system prompt for each model**, on its page, for the models that were trained with one
  (Qwen3.5 and Boris-2; Peacebell was trained without one and has none).
- **Optional tools for each model**, on its page, for models that support tool calling
  (Qwen3.5 0.8B; both switches are off by default):
  - **Markdown files**: lets the model list, grep, read, create, edit and delete `.md` files in
    an encrypted folder inside the app (`files/notes/`), shared across models that have this
    turned on. A dedicated **Markdown files** panel (opened from the drawer, the chat menu or
    the model's settings) provides a basic folder and `.md` explorer, create/rename/delete actions,
    a plain-text editor, `.md` and `.tar` (`.tar.gz`) import, and `.tar` export. Neither file
    contents nor `.md` paths appear in the clear on disk, and everything stays on the phone.
  - **Wikipedia**: lets the model search Wikipedia, grep articles and read article
    outlines or sections converted to clean Markdown on the phone (and, when **Markdown files** is
    also turned on for the model, save a full rendered Wikipedia article straight into the encrypted
    `.md` workspace via `save_article_to_local_storage` without having to reproduce the article text
    token by token). A global **Wikipedia** section
    in Settings sets the MediaWiki endpoint used by every model that has Wikipedia turned on,
    defaulting to `https://en.wikipedia.org` and also accepting self-hosted `http://` or `https://`
    MediaWiki addresses — automatically running a two-step live connection check (search plus
    article retrieval of the first search result) with green pass or red failure status lines below
    custom endpoints — alongside a dedicated **Trusted certificates** panel to fetch, inspect,
    trust and remove self-signed TLS leaf certificates pinned strictly to `host:port` and stored
    encrypted on the phone. Enabling Wikipedia under `en.wikipedia.org` prompts for an optional
    contact email (with an encrypted dropdown of previously entered addresses; never sent to custom
    endpoints) for Wikimedia's `User-Agent` policy, and replies that use Wikipedia include a
    collapsed `Sources` list whose app-verified links open in the phone's default browser. While
    on, searches and article titles the model looks up are sent only to the configured Wikipedia
    endpoint.
- **A model that continues text (`Shard-2`).** Unlike the three chat models, `Shard-2` writes on
  directly from what you write without chat roles or a system prompt, and has a special deletion
  token that retracts words as it writes (see [Shard-2: a model that continues
  text](#shard-2-a-model-that-continues-text)).
- **A temperature for each model**, from 0 to 2. Left empty, a model uses its own reference
  value; 0 always picks the most likely word. It applies from the next answer and switches
  with the model.
- **A longest reply for each model**, in tokens (a token is about three quarters of a word).
  An answer that reaches it stops with "Reached the length limit" and can be continued. Left
  empty, a model uses its own value from the table below; it can be set from 16 tokens to
  half of what the model's context may grow to on this phone, because the room for a reply is
  taken from the room for the earlier conversation, and never to more than 4,096.
- **Answers as Markdown**, with selectable text, a copy button on every message and on every
  block of code, and "Copy conversation" in the chat's menu to copy the whole conversation as a
  formatted plain-text transcript (`user:`, compact `tool:` steps, and `assistant:` with any
  verified Wikipedia `Sources:` links). Images are never loaded: the app shows their alternative
  text. A link is shown in full and is handed to another app only after you have confirmed it.
- **A context that grows with the conversation.** A model starts with a context of 4,096
  tokens (Boris-2 with its 2,048) and is given more only when a conversation needs it, up to
  a limit: what the model was trained with, what a quarter of the phone's memory holds, and,
  unless you choose a size yourself on the model's page, what the model can read again in
  about two minutes (reading slows as a conversation gets longer, so that is 7,168 tokens for
  Qwen3.5 on the tested phone). Before every step the app asks Android how much memory is
  available, and
  it takes no step that would leave too little. The chat says when the context has grown and
  when it could not. Locking the app gives the memory back, and so does the next answer in
  another conversation that needs no more than the starting size. Each size on the model's page
  says the memory it takes and, at worst, how long reading it all again takes: what an answer
  after a lock costs when the model's saved memory of the conversation cannot be used.
  [The context grows with the conversation](#the-context-grows-with-the-conversation) has
  the numbers.
- **Long conversations.** At the limit of the context, the oldest messages are left out of
  the latest answer and the app says how many. They stay in the chat.
- **At the edge of the phone's memory Android can still end the app.** The app checks before
  it takes memory, but it cannot promise what Android does a moment later. If the app is
  ended, the chats are on disk, encrypted: only what was not yet written of the answer under
  way is lost.
- **Drafts.** What you have typed and not sent is kept with its chat.
- **An answer is finished when you leave.** While an answer is being written the app runs a
  foreground service, with a silent notification that says "Writing an answer…" and nothing
  else, so the answer goes on when the app is in the background or the screen is off. The same
  service keeps the app's lock on time while it waits out of sight (see "Locks by itself"). When one
  is finished while you are not looking, a second notification says "Your answer is ready.";
  neither ever contains a word of an answer, the name of a chat or of a model. The app asks
  once, at the first answer, whether it may show notifications (Android 13 and later); without
  the permission everything else works the same. Out of sight the phone gives the app fewer
  and slower processor cores: on the one phone that was tested, reading the conversation into
  the model was about a quarter slower, and writing the answer was as fast as in front.

The lock and the encryption:

- **Encrypted storage.** Chats, drafts, the list of chats, shared Markdown files and their index,
  the settings and the model's saved memory of a conversation are only ever written to the phone
  encrypted (AES-256-GCM).
- **A mandatory lock.** The first start asks for a passphrase of at least 10 characters that is
  not only digits, so a PIN is refused. There is no way to use the app without one and no
  setting that turns the lock off.
- **Passphrase or fingerprint, never a PIN.** Fingerprint unlock is optional, uses strong
  (Class 3) biometrics only, and cannot fall back to the phone's PIN, pattern or password.
- **The fingerprint works for a time you choose.** After the app last locked or was unlocked,
  the fingerprint opens it for 15 minutes, 1 hour (the default), 8 or 24 hours, and never after
  the phone has restarted. After that only the passphrase opens it, and from then on the
  fingerprint works again. Ordinary use keeps it working, since every lock and every unlock
  starts the time again; a lock starts it at the moment the lock was due.
- **Messages expire.** Messages older than the age you choose are deleted: 1 day, 7 days (the
  default), 30 or 90 days, or never. A question and its answers go together, up to a day early.
  Deletion happens whenever the app runs, also when it is opened and not unlocked, and is timed
  by a clock that setting the phone's date back cannot hold up (see
  [Messages expire](#messages-expire)).
- **Background maintenance**, unless you turn it off in Settings. The app wakes for a moment
  every few hours, also after the phone restarts, to delete what has expired. It never unlocks
  anything, never loads a model and shows nothing. Turned off, nothing of the app runs in the
  background, and messages are only deleted when you open the app.
- **Locks by itself, on time.** The app is locked at every start and after it has been in the
  background for the chosen time: immediately, 1 minute (the default), 5 or 15 minutes. The time
  starts when Android reports that the app has left the screen, which is a fraction of a second
  after you leave it; coming straight back within that moment finds the app still open, also
  with "immediately". Android freezes an app soon after it leaves the screen, which would stop
  the lock's timer, so while the app waits out of sight to lock itself it keeps itself running
  with the same foreground service and silent notification it uses to finish an answer; the
  notification then says "Unlocked; it locks itself when its time is up.". If Android does not
  allow that (for example when the app's background use is restricted), the lock waits until
  the app may run again, at the latest until it is opened, as it always did. "Lock now", in the
  chat's menu and in Settings, does not wait for anything.
- **Finishes the answer after locking**, unless you turn that off. If the app locks by itself
  while an answer is being written, the screen is locked as always, and behind it that one
  answer is finished and saved before the encryption key is erased. The price: until then the
  key is still in memory, for at most ten minutes and then the closing of the session, which
  takes at most four waits of ten seconds each (see [The lock](#the-lock)). Unlocking in that time takes the full
  passphrase or fingerprint check as always and brings you back to the answer under way. "Lock
  now" never waits: it stops the answer and erases the key at once. The answer is not finished
  behind the lock, but stopped at the lock as with the setting off, when Android has the app's
  background use restricted (App info, Battery) or does not grant it the foreground service;
  and if Android stops that service while the answer is being finished, the answer is stopped
  and the key erased at that moment. While an answer is being finished, the lock screen says so
  and offers "Stop the answer", which needs no passphrase: it stops the answer, keeps what was
  written as a stopped answer, saves the model's memory (as at the end of any answer finished
  behind the lock, unlike "Lock now") and erases the key.
- **Keeps the model's memory across a lock**, unless you turn that off, on Android 12 and
  later. What the model has read of the conversation it worked on last is saved, encrypted like
  the chats, when you leave the app and when it locks by itself, so that after unlocking the
  next answer reads only what is new instead of the whole conversation again. The price: up to
  about 1.5 GB of storage, a lock by itself that can take up to ten seconds longer while the
  save finishes (the key stays in memory for that time), and far more old encrypted data on the
  phone's storage (see [What this does not protect against](#what-this-does-not-protect-against)).
  A lock by itself saves only while the app's foreground service keeps the phone awake, and
  stops saving the moment that service stops; with "immediately" that service is started as
  the app leaves the screen when there is something to save, and its notification says
  "Locking the app…" for the seconds the lock takes (with nothing to save the app locks at
  once without it). "Lock now" never waits for it and saves nothing; what an earlier save kept
  is used. Changing or clearing a model's system prompt, or switching its tools on or off, deletes
  the saved memory, since the memory holds the prompt and tool definitions too, and a memory is
  only ever read back with the system prompt and tools it was made with. Turning it off deletes the
  saved memory at once. A copy of this switch is kept in `lock.json` and used whenever the
  encrypted settings cannot be read, so a damaged or deleted settings file never turns it on
  again. On Android 9 to 11 it does not exist (see
  [What stays in memory](#what-stays-in-memory)).
- **Ends its own process when it is locked.** Once the app is locked, has nothing left to
  finish and is not on screen, it ends its process, because that is the only thing that
  removes every copy of a conversation from memory. Opening it again starts it afresh, at the
  lock screen; the model is then loaded again at the next unlock.
- **No recovery.** A forgotten passphrase cannot be recovered. "Reset app data" deletes
  everything after you have typed the word `delete`, and the app starts again with the terms
  and first-time set-up.
- **Incognito keyboard.** Every text field asks the keyboard not to learn from what is typed,
  and the app is excluded from autofill.
- **Screenshots are blocked**, and so are screen recordings. "Allow screenshots for 10 minutes"
  in Settings lifts that for a while: the allowance ends after ten minutes, when the phone's
  screen turns off, when you switch it off again, when the app's data is reset or when the app's
  process ends, whichever comes first. Nothing about it is stored, so every start of the app is
  blocked again. The preview in the app switcher stays hidden in any case. On Android 12 and
  older that preview can only be hidden by blocking screenshots altogether, so there the
  allowance is not available and the setting says so.
- **Confined optional network permissions.** The app asks for seven permissions: four for finishing
  an answer and keeping the lock's time out of sight (the foreground service and its type,
  notifications, and keeping the processor awake), `RECEIVE_BOOT_COMPLETED`, which keeps the
  background maintenance job scheduled after the phone restarts, `INTERNET`, used solely by
  `WikipediaHttpClient` for MediaWiki API GET requests to the configured Wikipedia endpoint
  (`https://en.wikipedia.org` by default) while a model's Wikipedia tool is switched on (off by
  default) and for user-initiated TLS certificate inspection in Settings (`network_security_config.xml`
  trusts system CAs only, supplemented by leaf certificates pinned inside the app's encrypted
  store), and `ACCESS_LOCAL_NETWORK`, requested at run time on Android 17 only when reaching a
  user-configured local-network MediaWiki server or certificate. The build fails if the
  merged manifest contains any permission that is not on its allow-list (those seven, and the three
  that the fingerprint and support libraries add).
- **No backups.** The app's data is excluded from Android's cloud backup and from
  device-to-device transfer.

The About screen lists the models in the build with their sources and licences, and opens the
third-party notices: every library, model and icon in the app that is someone else's work, with
its copyright lines, and the text of every licence.

## The models

A model is part of the build: which of them an APK carries is decided when it is built, and the
app offers exactly those. Four are bundled (`peacebell-v1-148m` is listed in
`models/manifest.json` as an unbundled validation entry for the native test suite).

| `id` | Name in the app | Source repository on Hugging Face | Licence | Parameters | File in the APK |
| --- | --- | --- | --- | --- | --- |
| `qwen3.5-0.8b` | Qwen3.5 0.8B | `Qwen/Qwen3.5-0.8B` | Apache-2.0 | 0.8 billion (`Q8_0`, text only, without the multi-token-prediction head) | 811,841,632 bytes |
| `peacebell-v1-291m` | Peacebell v1 291M | `wayneworkman2012/peacebell-v1-291M` | Apache-2.0; the name Peacebell is reserved by the model card and is used here with its owner's permission | 291 million (`F16`) | 583,680,096 bytes |
| `boris-2-instruct` | Boris-2-Instruct | `opencerebral/Boris-2-Instruct` | Apache-2.0 | 144 million (`F16`) | 291,853,184 bytes |
| `shard-2` | Shard-2 | `Glint-Research/Shard-2` | MIT (declared in its model card's metadata; see [Shard-2's licence](#shard-2s-licence)) | 49.4 million (`F16`) | 99,048,160 bytes |

All four together are 1,786,423,072 bytes (1.79 GB). The exact revision of each repository and
the SHA-256 of every file that is read from it are pinned in `models/manifest.json`, together
with the SHA-256 the converted file must have.

| | Qwen3.5 0.8B | Peacebell v1 291M | Boris-2-Instruct | Shard-2 |
| --- | --- | --- | --- | --- |
| What it is | A general assistant in many languages that can use tools; the default for a new chat | Answers questions about the Second World War from memory; not a general assistant | A very small chat model: fluent, often wrong on facts | Continues text and can take back words it has just written; not a chat model |
| Architecture in llama.cpp | `qwen35`, as upstream has it | `peacebell`, ported by this project | `boris2`, ported by this project | `shard2`, ported by this project |
| Context, tokens: at the start, and the most the model was trained with | 4,096; 262,144 | 4,096; 32,768 | 2,048; 2,048 | 4,096; 4,096 |
| Longest reply, tokens: the default, and the most it can be set to | 1,024; 4,096 | 1,024; 4,096 | 512; 1,024 | 200; 2,048 |
| Sampling | temperature 0.7, top-k 20, presence penalty 2.0 | greedy | temperature 0.7, top-k 50, top-p 0.9, repetition penalty 1.1 | temperature 0.9, top-k 100 |
| System prompt | yes | no | yes | no |
| Tools (Markdown files, Wikipedia) | yes (off by default) | no | no | no |

The sampling values are each model's own reference settings, taken from its published files.
The repetition penalty counts every token of the conversation; the presence penalty counts the
tokens of the answer alone, and of the whole answer when one is continued, not only of the
part written after "Continue".
The temperature, the longest reply and how far the context may grow can be changed for each
model in Settings; the other values are fixed. The most a reply can be set to is half of what
the context may grow to on the phone under that setting, and never more than 4,096 tokens,
which is plenty for one answer of a small model: half is as much room as the engine keeps free
for a reply while it leaves older messages out, so a longer limit could not be kept. With the
context held at 4,096 tokens the most is therefore 2,048.
The Qwen3.5 file leaves out the vision tower and the multi-token-prediction head of the
checkpoint: the app is text only.

### The context grows with the conversation

A model's context is how much of a conversation it reads at once. Its memory is allocated in
full when the context is created, whether or not a conversation fills it, so the app does not
create the largest context a model could have: it starts small and grows when a conversation
needs more.

| | Qwen3.5 0.8B | Peacebell v1 291M | Boris-2-Instruct | Shard-2 |
| --- | --- | --- | --- | --- |
| Context at the start, tokens | 4,096 | 4,096 | 2,048 | 4,096 |
| The most the model was trained with, tokens | 262,144 | 32,768 | 2,048 | 4,096 |
| Memory for each token of context, bytes | 12,288 | 66,560 | 63,488 | 40,960 |
| Memory of the context at the start | 50 MB | 273 MB | 130 MB | 168 MB |

- **Steps.** When a conversation, and the room kept free for its reply, no longer fit, the
  context is made larger: to twice the starting size, four times, and so on, with the limit
  itself as the last step. The smallest step that fits is taken in one go.
- **The limit** is the smallest of three. What the model was trained with. What a quarter of
  the phone's memory holds at the model's bytes for each token, in whole 1,024 tokens. And,
  only while the model's page says "Automatic", what the model reads again in about two
  minutes: the largest whole multiple of 1,024 tokens that it reads from nothing within 120
  seconds, and never less than the starting size.
- **Reading slows as a conversation gets longer.** For every token it reads, a model looks at
  every token it has already read (that is what attention does), so a token costs more the
  longer the conversation already is, and reading a whole conversation takes much longer than
  its length divided by the speed of a short prompt. Every chunk of tokens the model reads in
  one go also costs time in proportion to what is already in memory, so long stretches are read
  in larger chunks: up to 1,024 tokens in memory the app reads 32 tokens at a time, and beyond
  that 128 (Qwen3.5, Boris-2) or 256 (Peacebell, Shard-2). With 7,168 tokens read that brought a
  token of Qwen3.5 from 33.7 to 19.3 ms and one of Peacebell from 48.7 to 14.5 ms. The larger
  chunk has a price: a model with recurrent state can be stopped only between chunks, and every
  model makes way for a passphrase check only between chunks, so a stop, a lock, or an unlock
  while a long conversation is being read can wait for one chunk longer, about 1.4 to 2.5
  seconds for Qwen3.5 on the tested phone and more the longer the conversation. The app takes the
  reading time from a curve measured on the tested phone with these chunks, kept in the model
  catalogue: Qwen3.5 read 2,048 tokens from nothing in 30 seconds, 4,096 in 64, 8,192 in 139
  and 15,872 in 314; Peacebell 2,048 in 16, 4,096 in 36, 8,192 in 89 and 15,872 in 242;
  Boris-2 its first 1,536 in 5. Shard-2 was not measured: its context cannot grow anyway, its
  page states what its context costs in memory without a time, and the app takes its speed from
  the first prompt of 256 tokens or more it reads, as a constant rate. The phone had been measuring for an hour by then and was warm
  (battery at 34 degrees Celsius); cool, it began about a quarter faster. Between two measured
  lengths the time is interpolated; beyond the longest one it is extrapolated, with the cost
  of a token growing on at the rate the last measurements show, so the times of the largest
  sizes are estimates. On another phone
  the curve is scaled: once the running app has read a prompt of 256 tokens or more, it
  compares the time that took with what the curve gives for the same stretch, at the depth it
  was read at, and from then on uses the curve times that factor (held between a quarter and
  four times). A context that has grown is not cut back by a slower measurement: it keeps its
  size until the conversation is left. On the tested phone this makes 7,168 tokens for
  Qwen3.5 (7,168 tokens take 120 seconds, 8,192 take 139) and 9,216 for Peacebell (108
  seconds; its memory would allow 20,480), where the time decides for both.
- **A size of your own.** Besides "Automatic", a model's page offers the fixed sizes from the
  starting size up to what the phone's memory allows, each with the memory it takes when it
  is full and the time the model needs to read it all again. A fixed size is not held to the
  two minutes; that time is yours to spend. A model that cannot grow on the phone has no
  choice there, and one sentence that says how much it reads.
- **Asked before every step.** The app reads Android's own account of the memory
  (`ActivityManager.MemoryInfo`) at that moment, never an earlier one. A step is taken only
  if, with the context at its new size, the memory still counted as available is at least a
  fifth of the phone's memory and at least twice the amount at which Android itself calls
  memory low. While Android reports low memory, or has told the app so within the last minute
  (`onLowMemory`, and `onTrimMemory` at the levels that speak of memory running low), nothing
  is added. On Android 14 and later a running app is no longer told most of those levels,
  which is why the reading at the moment is the guard and the callbacks only add to it.
- **When a step cannot be taken**, the context grows as far as it can, and the size it then
  has is the limit for that model until it is loaded again. "As far as it can" is not only the
  step before: it is the largest size, in whole 256 tokens, that the model itself says fits
  the memory. That matters at the largest sizes. The model counts a size it has not created
  yet about 2% higher than its line through the sizes it has, as a margin, while the limit
  above is reckoned at the model's bytes for each token. A limit at the very edge of the
  memory (Qwen3.5's 111,616 tokens on the tested phone) can therefore cost the model just
  more than the memory allows; the context then grows to the largest size below it that
  fits, instead of staying at 65,536. The chat says so once, and from
  there the oldest messages are left out, as at any limit. If a larger context cannot be
  created although the memory seemed to be there, the previous one is set up again with what
  the model had read, and the same applies.
- **What growing costs.** The model keeps what it has read when its context grows, where that
  can be carried over, and reads only what is new. Where it cannot, the conversation is read
  again from the start, and the chat says so.
- **What an answer costs the next message.** Qwen3.5's own prompt format writes the answer it
  is writing after an empty think block, and the same answer, once a new message follows it,
  without one. So the model's memory and the next message part just before the answer, and the
  whole answer has to be read again (about 13 seconds for 1,000 tokens on the tested phone).
  No layout true to the model's template avoids that, and the checkpoints the engine keeps
  while an answer is written cannot help, because they all lie after that point; they are for
  "Continue" after an answer was stopped, and for an answer edited near its end. The reading is
  done earlier instead: while you read the answer,
  the app has the model read the conversation ahead as the next message will find it, so that
  the message reads only itself. That happens at once after an answer that ended by itself;
  after one cut off at its length limit, or stopped, only once you start typing a new message
  in that chat, because a read-ahead makes "Continue" read the answer again, and without one
  "Continue" stays quick. It never happens because the app was unlocked or opened, and never
  while the app is out of sight or locked; when an answer ended out of sight, or the reading was
  stopped, typing in that chat starts it (again). Anything you do with the model (sending,
  "Continue", "Answer again", an edit, another chat, leaving the app, the lock) stops it, and
  waits at most for the piece it is reading to end: up to 128 tokens of Qwen3.5 in a long
  conversation, about 1.4 to 2.5 seconds on the tested phone, the same wait a long reading
  already has when it is stopped. Nothing on screen shows it. Boris-2 writes an answer the same
  way before and after, so for it there is nothing to read ahead.
- **Why an answer is not read again for being spelled differently.** The text of an answer can
  be cut into tokens in more than one way, and a model sometimes writes it in a way the
  tokenizer would not choose. Encoded again for the next request, such an answer would differ
  from the model's memory at that point, and a model that cannot cut its memory back would read
  the answer again from before it: on the tested phone, "Continue" after a Qwen3.5 answer
  stopped at 400 pieces read 408 tokens again because of one such difference 142 tokens before
  the end. The engine therefore keeps the tokens the model wrote for each answer of the
  conversation in memory and puts them back wherever the next request carries that answer
  unchanged, as the answer being continued or as history; "Continue" then reads only what the
  memory lacks. An answer you edited, another chat, a cleared memory and a memory read back
  after a lock are encoded as before, and read what they read before. The tokens are
  overwritten when the engine lets go of them, at the latest at the lock.
- **What a long conversation costs after a lock.** When the app is locked and left, its
  process ends (see [The lock](#the-lock)). The model's memory of the conversation it worked on
  last is saved before that (see [The lock](#the-lock)), and after the unlock it is read back
  instead (on the tested phone a 600 MB save took about two seconds out of sight; the reading
  back has not been timed on the phone as a whole), so the next answer reads only what is new.
  The whole conversation is read again only when that memory cannot be used: with the setting
  off, below Android 12, after an update of the app, when Android ended the app before it was
  saved, when the model reads that conversation again in under twenty seconds anyway (Boris-2
  always does), when "Lock now" came before any save of what is new, or when a lock had to give
  its save up after ten seconds. Then, by the curve measured on the tested phone, 7,168 tokens take Qwen3.5 about two
  minutes, 10,240 about three, 16,384 about five and a half, 32,768 about fourteen, and the
  111,616 that the phone's memory allows it about an hour and forty minutes (everything
  beyond 15,872 tokens extrapolated). Peacebell reads 9,216 tokens in under two minutes,
  16,384 in about four, and the 20,480 that the phone's memory allows it in about six.
  Behind the lock nothing changes for that: an answer that is still being read or
  written ten minutes after the app locked is stopped. A conversation that takes longer than
  that to read has to be read with the app open. The times a model's page shows for each size
  are these worst cases.
- **Giving it back.** Clearing the model's memory returns the context to its starting size.
  That happens at every lock, and when an answer is asked for in another conversation that
  fits the starting size: the little the two conversations have in common (1,024 tokens at
  most) is then read again. A conversation that only became shorter, because its latest
  message was edited, keeps its context and what was read of it until the next lock.
- **Opening a model** asks only for the quarter. The starting size must fit a quarter of the
  phone's memory; if it does not, half of it is tried, and half again, down to 1,024 tokens;
  below that the model is not loaded, and the app says that the phone has too little free
  memory for it. What is available at that moment, the fifth kept free and Android's report
  of low memory play no part in opening: Android makes room for the app in front by closing
  others, and a model refused at opening leaves no model at all, while a step refused later
  only keeps the conversation shorter. They decide every step of growth, as above.
- **What is counted.** The memory in all of this is what the tokens of a context take: the
  model's bytes for each token times the size, which is in use from the moment a context is
  created. A loaded model also reserves working memory that does not depend on the size of
  its context and is mostly never touched, above all room for the scores of a whole batch of
  tokens (see the table under "The generation session" in
  [native/README.md](native/README.md)). That part is the same before and after a step and
  was there before a context could grow, so it is not counted against the quarter or the
  room; what of it is in use is already missing from the memory Android reports as
  available.

This is no promise that the app never runs out of memory. Every check is made with what
Android reports at that moment; another app can take the memory a moment later, and Android
then ends apps without asking. If it ends this one, the chats are on disk: a message is written
to disk, encrypted, when it is sent, and an answer while it is being written, so at most the
last words of the answer under way are lost.

### Shard-2: a model that continues text

Shard-2 is the one model here that is not a chat model. It is given only the latest message,
exactly as written, and writes on from it: earlier turns are not sent, nothing is trimmed, and
there is no system prompt. "Continue" gives it the text and its partial answer and lets it
write on. It has one token beyond its tokenizer that takes back the token before it: the app
applies that as it happens, so words the model retracts disappear from the reply while the
model itself still sees what it abandoned. Its context stays at the 4,096 tokens its card
says it was trained with. How long it takes to read a conversation on a phone was not
measured, so its context does not grow by itself (it starts at its largest anyway), and its
memory is not kept across a lock until the app has seen how fast the phone reads it. At the
speed measured on the tested phone, about 800 prompt tokens a second, its whole context is read
again in seconds, below the 20 seconds of reading that make a memory worth keeping, so in
practice its memory is not kept. Its checkpoint is published as a Python pickle; the converter loads
it in PyTorch's weights-only mode and runs none of the code published with it.

### Shard-2's licence

The repository `Glint-Research/Shard-2` states its licence in one place only: the metadata of
its model card says `license: mit` (at commit `46b9eb99c475694a1129ad8f3a9825d244a8ec79`, the
revision `models/manifest.json` pins). It has no licence file and no copyright line. This project
accepts that declaration as the model's licence (`FEATURES.md`, DEC-57) and attributes both the
bundled model (`model:shard-2`) and the reference implementation against which `shard2` was
written (`port:shard2`) to the repository's publisher, Glint-Research, under the MIT License in
`app/notices/` without inventing a copyright line.

### Precision: full Q8_0 for Qwen3.5 0.8B, 16-bit floats for the ported models

`Qwen3.5 0.8B` ships as a full `Q8_0` GGUF file (811,841,632 bytes: all 151 weight matrices —
token embeddings, attention, gated DeltaNet and feed-forward layers — quantised to `Q8_0`, and 133
norm and recurrent-layer tensors kept as 32-bit floats), converted from the
pinned checkpoint by upstream's converter and `proseplow_quantize` (linked against `libllama`
alone with strict IEEE-754 scalar arithmetic so that every build machine produces the exact same
bytes). `Peacebell v1 291M`, `Boris-2-Instruct` and `Shard-2` ship as 16-bit float (`F16`) GGUF
files: a
checkpoint stored as 32-bit floats is cast to 16 bits, and the tests bound what that changes
(against the 32-bit PyTorch reference the 16-bit file must stay within a mean KL divergence of
1e-5, 5e-5 for Boris-2, and agree on the most likely token at 99.5% of positions or more).

### Speed on the one phone that was tested

These are measurements on a single device, a Samsung Galaxy XCover7 Pro (SM-G766U1: Snapdragon
7s Gen 3, four Cortex-A720 and four Cortex-A520 cores, 5.5 GB of memory, Android 17). They are
not a promise for any other phone.

| | Qwen3.5 0.8B | Peacebell v1 291M | Boris-2-Instruct | Shard-2 |
| --- | --- | --- | --- | --- |
| Reading the conversation (prompt), tokens per second | 89 | 183 | 379 | 791 to 834 |
| Writing the reply, tokens per second | 9.3 | 24 | 52 | 123 to 129 |
| Loading the model | 0.45 s | 0.14 s | 0.12 s | 0.07 s |
| Memory of the process with the model loaded | 1,621 MiB | 888 MiB | 475 MiB | 304 MiB |

The figures come from the tests in `llama/src/androidTest`, not from timing the app's screens:
the 16-bit files, mapped into memory, on the CPU with four threads pinned to the four fast
cores and the test in front. With three unpinned threads, which is what the engine falls back
to when it may not pin, the prompt speeds were 67, 140, 289 and 640 tokens per second; the writing
speed, measured that way for Qwen3.5, did not change. Speeds varied by a few per cent between
runs. `native/README.md` ("On the phone") has the full table and how to repeat it.
The prompt speeds are those of a short prompt read from nothing. A long conversation is read
more slowly, every token more slowly than the one before; the times the app works with are in
[The context grows with the conversation](#the-context-grows-with-the-conversation).

Only the CPU is used. The GPU of this phone wrote more slowly than its CPU, and the NPU would
need a proprietary SDK, which this project does not use.

## Security

This section describes what the code does. The classes are in
`app/src/main/java/us/theworkmans/proseplow/security/`, and their unit tests are the more
precise statement of every rule below.

### What is stored, and how

Everything is in the app's private storage.

| File | Content | Form |
| --- | --- | --- |
| `files/sessions/<id>.enc` | One chat: its messages, its draft, its model and title. The file's last-modified time is set to the date of its newest message | Encrypted |
| `files/session-index.enc` | The list of chats: the title, dates, model and number of messages of each, and the date of its oldest message | Encrypted |
| `files/notes/<id>.enc` | One shared Markdown file created in the Markdown files panel or by a model's file tools: its virtual `.md` path, UTF-8 text and timestamps | Encrypted |
| `files/note-index.enc` | The index of shared Markdown files and empty folders | Encrypted |
| `files/trusted-certs.enc` | User-trusted TLS leaf certificates pinned strictly to `host:port` | Encrypted |
| `files/settings.enc` | The settings: the system prompt, the tools turned on, the global Wikipedia endpoint, the optional `en.wikipedia.org` contact email and its history, the temperature, the longest reply and the context size of each model, whether the app has asked for permission to show notifications, and how long messages are kept | Encrypted |
| `files/kept/*.enc` | Exact copies of files that could not be read completely, kept before they are replaced | Encrypted, as the original was |
| `files/security/lock.json` | The lock configuration: salt, iteration count, the wrapped data key or keys, the lock timeout, whether an answer is finished after locking, the count and time of wrong passphrase attempts, a copy of how long messages are kept, the trusted time (see [Messages expire](#messages-expire)), whether background maintenance is on, and a copy of "Keep the model's memory after locking" | Plain JSON, because it must be readable before the app is unlocked. It holds no secret in the clear |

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
and it is deleted whenever a message it was made from is pruned, edited or deleted, and whenever
a model's system prompt or tool switches change, since the memory holds the whole prompt the model
read; and because its first chunk carries a digest of the system prompt and tool text the model
last read for that chat (not of the ones the settings hold when it is saved), a memory whose
deletion did not happen is refused and deleted when the next unlock checks it. It is written to a temporary file of its own name and renamed without the two `fsync`s, because it can always be made again and
a damaged one fails authentication; its deletion is flushed. When it is written and read back is
described under [The lock](#the-lock) and [What stays in memory](#what-stays-in-memory).

### The key hierarchy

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
- Changing the passphrase, and turning fingerprint unlock on or off, need the current
  passphrase, entered within the last two minutes. A fingerprint unlock does not allow them.
  How long the fingerprint works (see [The lock](#the-lock)) is chosen without the passphrase,
  like the time before the app locks.

### The lock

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
  lock (see [The context grows with the conversation](#the-context-grows-with-the-conversation)).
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
  being finished or closed, nothing is being checked or written, and no screen of the app is
  visible, it kills its own process. The session's last write has returned by then, so
  nothing is lost, and the task stays in the list of recent apps: opening it is a cold start
  into the lock screen. The app never does this while it is visible, while an answer is being
  finished, or before the files are written.
- **The model makes way for the key derivation.** Turning a passphrase into a key is meant to
  take a second or two of one processor core, and next to a model that keeps the fast cores
  busy it took several times as long. So while a passphrase is being checked (an unlock while
  an answer is finished behind the lock, a check or a change in Settings), the answer under way
  pauses between two tokens, or between two chunks of the conversation it is reading (beyond
  1,024 tokens a chunk is 128 or 256 tokens, which can take a few seconds, more the longer the
  conversation; see [The context grows with the conversation](#the-context-grows-with-the-conversation)),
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
  since then: 15 minutes, 1 hour (the default), 8 hours or 24 hours, chosen in Settings
  ("Fingerprint works for"); there is no choice without a limit. The period starts again at
  every successful unlock, by passphrase or fingerprint, and at every lock: the timeout, "Lock
  now", and the end of the time in which an answer is finished behind the lock. A lock starts it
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

### Messages expire

Messages are deleted when they reach the age chosen in Settings ("Delete messages after"): 1
day, 7 days (the default), 30 days, 90 days or never. There are no keys per day: deletion goes
by the dates of the messages.

- **What goes together.** A question and the answers that follow it up to the next question
  form a turn, aged by its newest message, and go together. Nothing is removed until some turn
  has passed the limit; then every turn within a day of it goes as well (within three hours for
  the one-day limit), so that a long conversation does not lose a turn every few minutes and
  the model does not have to read it again each time. Messages go up to that much early, never
  late. A chat left without messages is deleted whole, with its kept copies (if it is the chat
  on screen, the draft being typed moves to the new chat that takes its place); a chat that
  keeps some takes its title from what is now its first question. If the settings cannot be
  read, the limit is the copy kept with the lock and never the default, so a damaged file
  cannot delete what you chose to keep.
- **When, while unlocked.** At every unlock before any chat is shown, when a stored chat is
  opened, every hour, and at once when the limit is shortened (which asks for confirmation
  first). A chat whose answer is being written is left alone until that answer has ended. If
  the model still holds the conversation of a chat that was pruned, it is made to forget it.
- **When, while locked.** Every time the app's process starts, before anything can be
  unlocked, including when it is opened and not unlocked. Without the key it can only judge
  whole files: every save sets a chat file's last-modified time to the date of its newest
  message, so a file whose date is past the limit holds nothing that has not expired, and it is
  deleted with its kept copies; kept copies and the leftovers of interrupted writes go by their
  own dates. This uses a readable copy of the limit in `lock.json`, which every unlock writes
  again from the encrypted setting. It runs as part of the lock's own work, so it never runs
  beside an unlock, and it deletes nothing while a session is still alive behind the lock. The
  list of chats names the deleted chats until the next unlock, which drops them without a word.
- **When the app is not used.** With "Background maintenance" on (the default), Android's job
  scheduler starts the app about every six hours, also after a restart of the phone, and the
  start of the lock does the deletion above; the job holds the app until that is done and then
  lets it end as it always does. If the app was already running, the job asks the lock for the
  same deletion. It never unlocks anything, never loads a model and shows no notification. The
  job is kept across restarts with `RECEIVE_BOOT_COMPLETED`, which is used only while the switch
  is on: turning it off cancels the job.
- **Which time.** Anyone holding the phone can set its date. Messages are therefore dated, and
  aged, by a trusted time that never goes back: the date and time, or the last trusted time
  plus the time the phone has been running since it was recorded (within the same start of the
  phone, by Android's count of boots), whichever is later. It is stored in `lock.json` at every
  unlock, every lock and every start. Setting the date back keeps nothing alive; setting it
  forward is believed.

### Reset, and no recovery

There is no recovery key, no reset link and no second way in. A forgotten passphrase leaves one
way on: "Reset app data", which is offered on the lock screen, on the error screens and in
Settings. It asks for no passphrase, because it is the way on when the passphrase is forgotten;
it asks you to type the word `delete`. It then deletes every Keystore key of the app first, from
which moment nothing stored can be decrypted, then every file and the cache, and the lock
configuration last, and the app starts again with the terms and first-time set-up. If something could not be
deleted, the app says what.

The app's data is in no backup: `allowBackup` is off and the data extraction rules exclude
everything from cloud backup and from device-to-device transfer. Uninstalling the app, resetting
it or losing the phone loses the chats.

### What stays in memory

- While the app is unlocked, the data key, the decrypted chats and settings, and the model's
  working memory of the conversation are in the app's memory. That working memory is the
  model's context: 4,096 tokens at the start (2,048 for Boris-2), and more when a conversation
  has made it grow, up to a quarter of the phone's memory (see
  [The context grows with the conversation](#the-context-grows-with-the-conversation)).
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

### Other measures

- The window has `FLAG_SECURE` set from its first frame, which keeps it out of screenshots,
  screen recordings and screen sharing, except while the app is unlocked and a screenshot
  allowance runs (see "What the app does"). The allowance exists in memory only and is timed on
  the clock that counts from the phone's start, so changing the date does not stretch it. When
  it ends while the app is open, the screen is built again, so that a dialog or a menu that
  was opened during it does not stay capturable. The preview in the app switcher is switched
  off separately and always.
- **Where a passphrase is typed, nothing is captured, allowance or not.** The set-up screen, the
  lock screen and the error screens have `FLAG_SECURE` set whatever the allowance says: locking
  the app does not end an allowance, but it has no effect until the app is unlocked again within
  its time. The dialogs of the unlocked app in which a passphrase is typed (changing it, confirming
  it) have `FLAG_SECURE` set by a setting of their own. A passphrase field shows a bullet for every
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
  is the only exported component the app declares; a library adds one more, the receiver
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
- The background maintenance job's service is not exported and can only be bound by the system's
  job scheduler (`BIND_JOB_SERVICE`). It does nothing but hand the run to the lock, has no
  receiver of its own, and shows no notification.
- The initialiser through which a library would ask Google Play Services for a downloadable
  emoji font is removed from the manifest, because that request would be made by another
  process on the app's behalf.

### What this does not protect against

- **Anyone who knows the passphrase**, and, while fingerprint unlock is on and within the time
  you chose for it, anyone whose fingerprint is enrolled on the phone.
- **The unlocked app.** Whoever holds the phone while the app is unlocked reads everything, and
  the app stays unlocked in the background for the time you chose. It locks on time only while
  Android keeps it running (see [The lock](#the-lock)): with the app's background use restricted,
  or the keep-alive refused or stopped by Android, the lock is made up for only when the frozen
  process can run again or the app is opened, and until then the key and the decrypted chats
  stay in the memory of the frozen process, for hours if the phone is left alone. The
  notification "Unlocked; it locks itself when its time is up." also tells anyone who sees the
  phone's notifications that the app is unlocked.
- **The minutes in which an answer is finished behind the lock.** With "Finish the answer after
  locking" on, the lock screen shows, but for up to ten minutes, and the forty seconds at most
  that closing the session then takes, the data key and the conversation are in memory as if
  the app were unlocked. Nothing on the screen or in the
  app's interface gives access to them without the passphrase or the fingerprint; an attacker
  who can read the memory of the process in that time (a compromised phone, see below) finds
  them. Turn the setting off, or use "Lock now", if that matters more than the answer.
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
- **Capture you allowed, and capture from outside.** During a screenshot allowance the screen
  of the unlocked app can be captured by anything that can capture a screen. A camera pointed
  at the phone is never prevented.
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
  storage: that the app is installed and which models it carries, how many chats there are, their
  sizes and the dates of their newest messages, how many shared Markdown files exist in
  `files/notes/`, their encrypted sizes and when they were written (never their virtual `.md` paths
  or folder names), whether the model's memory of a conversation is
  kept, for which chat, its size (and so roughly how long that conversation is), the date of
  its oldest message and, by when the file last changed, roughly when the app last left the
  screen or locked, and the content of `lock.json` (whether fingerprint
  unlock is on and for how long, whether an answer is finished after locking, how many wrong
  attempts were made and when, how long messages are kept, whether the model's memory is kept
  after locking, whether background maintenance is on, the latest trusted time, when, on
  the clock since the phone's start, the app last locked or was unlocked, and which version of
  the terms was agreed to and the date and time it was).
- **A debug build.** A debug build is debuggable: a computer that is authorised for USB
  debugging can read its private files with `run-as` and attach a debugger to it. It runs
  the same models as a release build, from its own APK and from nowhere else. Use a release
  build for chats that matter.
- **Loss.** A forgotten passphrase, an uninstalled app or a lost phone loses the chats. "Reset
  app data" needs no passphrase, so anyone who holds the phone can delete everything, though
  not read it.
- **What the expiry of messages does not do.** Deleting is not forensic erasure: the flash
  storage may keep the encrypted bytes (see below), and text that was decrypted stays in the
  app's memory until its process ends. Nothing expires while the app does not run: deletion
  happens when it starts (by itself through the background maintenance job, or when you open
  it), when it is unlocked, and while it is open. Android decides when the job runs: it may put
  runs off, or stop them, for an app you have not used for a while; force-stopping the app
  cancels the job until the app is next opened; and nothing runs after a restart of the phone
  until it has been unlocked once, because the app's files cannot be read before that. With the
  switch off, messages are only deleted when you open the app. A date set forward on the
  phone makes messages expire early, and the trusted time then stays ahead until the real date
  catches up. A kept copy of a chat that could not be read completely cannot be rewritten: its
  older messages stay until the copy's own date (that of its newest message) is past the limit,
  up to one more limit period after they expired. The list of chats cannot be changed without
  the key, so it keeps the titles of the chats deleted while the app was locked, encrypted,
  until the next unlock. The dates of the chat files show anyone who can read the private
  storage when each chat last changed.
- **Old ciphertext on the flash storage.** Deleting a chat deletes its file; the phone's storage
  may keep the encrypted bytes until it reuses the space. They stay as unreadable as they were,
  and after a reset the keys that could open them are gone. Keeping the model's memory makes far
  more of them: every save writes the whole memory again, up to about 1.5 GB, and the one it
  replaces is only deleted. Turning the setting off stops that.
- **An old data key.** Changing the passphrase wraps the same data key again; it does not
  encrypt the chats anew. Only a reset replaces the data key.
- **What another app does with a link, and Wikipedia lookups when switched on.** A link you choose
  to open is handed to another app, which uses the network: a link in an answer, after you have
  seen its address in full and confirmed it; and a model's card on Hugging Face, whose address is
  the app's own, fixed in the build and shown on the row that opens it, which therefore opens at a
  tap. In both cases the app only passes the address to Android and has no in-app browser. When you
  turn on the Wikipedia tool for a model (off by default), searches and article titles that model
  looks up are sent to the configured MediaWiki endpoint (`https://en.wikipedia.org` by default, or
  the `http://` / `https://` endpoint you set in Settings); network observers see connections to
  that endpoint (and in cleartext if you chose an `http://` endpoint), and that server receives the
  lookup query or article title.
- **The sources of the build.** The llama.cpp commit, the Gradle distribution and the model
  files are pinned by hash. Maven and Python packages are pinned by version only, and the
  Android SDK packages by name.

The code has been reviewed for security once, within the project; what that review found is
fixed, or is listed above as something the app does not protect against. No outside party has
audited it.

## Build from source on Ubuntu 24.04

### What was verified, and how

The check described here was made on 22 November 2026 while the app bundled Qwen3.5 0.8B (in F16),
Peacebell v1 291M and Boris-2-Instruct: where this section and "Disk space and time" below say "all
three models", and in their historical times, sizes and disk figures, they refer to that earlier
three-model bundle. With the current four bundled models (`Qwen3.5 0.8B` in `Q8_0`,
`Peacebell v1 291M`, `Boris-2-Instruct` and `Shard-2`), the model files total 1.79 GB and a debug
APK is about 1.84 GB (see "Choosing the models" below).

These instructions were followed literally, on 22 November 2026, on Ubuntu 24.04.5 (x86_64) in a
clean clone, with a freshly downloaded JDK, a freshly installed Android SDK in an empty
directory, a new Python virtualenv and an empty Gradle user home, so that every download in them
was really made. The Gradle steps, the conversions and the native suite were last run in that
clone on 22 November 2026, at two commits of that day between which nothing under `native/`,
`models/`, `llama/` or `third_party/` differed.

- Run as written: the JDK and command-line tools downloads with their checksums, the
  installation of the five SDK packages, the clone, the virtualenv, the download of the Boris-2
  checkpoint, the conversion of all three models (their hashes matched the manifest), the native
  host suite, `./gradlew check`, debug and release APKs without models and with all three, the
  checks on the APKs, and signing a release APK with a newly made key.
- Not run in that check: `sudo apt install` (the packages were already on the machine; their
  versions are the ones listed), the download commands of the Qwen3.5 and Peacebell checkpoints
  (the same files were taken from a local copy and passed the same hash checks), and everything
  that needs a phone.
- Everything that involves a phone (`adb`, installing, the instrumented tests) was done by the
  project's developers on the one phone named above, not in the clean-machine check.

Since that check, the build converts the models and signs the release APK by itself: the
separate conversion and signing commands that the check ran became steps of `./gradlew
assembleDebug` and `./gradlew assembleRelease` on 23 November 2026. That build was run on the
development machine, not in a clean clone: with all four models converted from their
checkpoints into an empty directory, built a second time with nothing changed, signed with a
newly made key, and with the failures for a missing checkpoint, Python environment and key. The
tool versions are the same.

### Versions

Every tool the build uses, with the version that worked.

| Tool | Version that worked | Where it comes from | What fixes the version |
| --- | --- | --- | --- |
| Ubuntu | 24.04.5 LTS, x86_64 | | |
| git | 2.43.0 | `apt` | Ubuntu 24.04 |
| GCC (`gcc`, `g++`), for the host build and tests | 13.3.0 | `apt`, package `build-essential` | Ubuntu 24.04 |
| Python, with the `venv` module | 3.12.3 | `apt`, packages `python3` and `python3-venv` | Ubuntu 24.04 |
| bash, tar, coreutils, curl, unzip | 5.2.21, 1.35, 9.4, 8.5.0, 6.0 | part of the system, or `apt` | Ubuntu 24.04 |
| JDK | Eclipse Temurin 21.0.13+9 | A tarball from Adoptium's releases, unpacked in user space | The download URL and SHA-256 in this file |
| Android SDK command-line tools (`sdkmanager`) | 22.0, archive build 15859902 | A zip from `dl.google.com` | The download URL and SHA-256 in this file |
| SDK package `platform-tools` (`adb`) | 37.0.1 with the phone; 37.0.3 in the clean-machine check, where `adb` was not run | `sdkmanager` | Nothing: the package has no version in its name, and `sdkmanager` installs the current one |
| SDK package `platforms;android-37.0` | Revision 2 (Android 17) | `sdkmanager` | The package name; `compileSdk = 37` |
| SDK package `build-tools;37.0.0` | 37.0.0 | `sdkmanager` | The package name; `buildToolsVersion` |
| SDK package `ndk;29.0.14206865` | NDK r29 (clang 21.0.0) | `sdkmanager` | The package name; `ndkVersion` in `app/` and `llama/` |
| SDK package `cmake;3.31.6`, for the Android build | CMake 3.31.6 with Ninja 1.12.1 | `sdkmanager` | The package name; `externalNativeBuild.cmake.version` |
| Gradle | 9.7.0 | Downloaded by the wrapper, `./gradlew` | `gradle/wrapper/gradle-wrapper.properties`, with the SHA-256 of the distribution |
| Android Gradle plugin | 9.3.3 | Google's Maven repository | `gradle/libs.versions.toml` |
| Kotlin, with the Compose and serialization plugins | 2.4.21 | Maven Central | `gradle/libs.versions.toml` |
| Compose BOM, and the other libraries | 2026.09.00; see the file | Google's Maven repository and Maven Central | `gradle/libs.versions.toml` |
| llama.cpp | Commit `8d60873dfb8619f2b5ed31adfbab07cccb40db5c` | The git submodule `third_party/llama.cpp` | The submodule and `native/patches/UPSTREAM_COMMIT`, which must agree |
| CMake and Ninja, for the host build | 4.4.5 and 1.13.2 | `pip`, into the virtualenv | `native/requirements.txt` |
| PyTorch (CPU only) | 2.15.0+cpu | `pip`, into the virtualenv | `native/requirements.txt` |
| numpy, transformers, tokenizers, sentencepiece, protobuf, safetensors | 2.5.5, 5.24.0, 0.23.3, 0.2.3, 7.36.2, 0.8.0 | `pip`, into the virtualenv | `native/requirements.txt` |
| huggingface_hub (the `hf` command) | 2.4.0 | `pip`, into the virtualenv | `native/requirements.txt` |

`native/requirements.txt` pins every Python package, including the ones that the packages above
depend on. `gradle.properties` sets `android.builder.sdkDownload=false`: the Android Gradle
plugin never downloads an SDK package by itself, and a build with a missing or different package
fails instead.

### Disk space and time

Measured in the clean-machine check on a 16-thread desktop with an SSD and a fast connection,
with compilation limited to 6 parallel jobs. Plan for about 30 GB of free disk for one debug APK
with all three models, and about 50 GB for everything in this file. The Gradle times are first
runs unless they say otherwise.

| Step | Time | Disk |
| --- | --- | --- |
| JDK: download and unpack | 6 s | 208 MB download, 346 MB unpacked |
| Command-line tools: download and unpack | 3 s | 182 MB download, 175 MB unpacked |
| The five SDK packages | 72 s | 957 MB download, 2.8 GB installed (the NDK is 2.4 GB of it) |
| Clone with the submodule | 22 s | 614 MB, of which 407 MB are llama.cpp's git data |
| Virtualenv with the pinned packages | 59 s | 1.3 GB, and 0.3 GB of pip cache |
| The three checkpoints | 11 s for Boris-2 | 3.4 GB (0.55, 1.1 and 1.7 GB) |
| Converting the three models | 17 s; now a step of the first build | 2.3 GB |
| Native host suite, `native/tools/host-check.sh` | 8 min 27 s: build 33 s, validation files 13 s, tests 7 min 40 s | 2.0 GB more in the scratch directory, and up to 2.2 GB of temporary files while it runs |
| First Gradle command (`./gradlew :core:test`), which downloads Gradle and the plugins | 1 min 9 s | 0.7 GB in the Gradle user home |
| `./gradlew check` | 1 min 4 s with its downloads; 38 s later, from empty build directories | 1.1 GB in the Gradle user home afterwards |
| `:app:assembleDebug` without models, which includes the native build | 1 min 20 s the first time, 59 s later | 0.7 GB under `app/build` and `llama/build`, 160 MB in `llama/.cxx` |
| `:app:assembleDebug` with all three models | 1 min 5 s after a build without models, 2 min 28 s from empty build directories | 12 GB under `app/build` and `llama/build` |
| `:app:assembleRelease` with all three models | 1 min 33 s after the debug build | 14 GB more under `app/build` and `llama/build`; the Gradle user home had grown to 3.4 GB |
| Signing and verifying the release APK | 19 s and 4 s; now a step of `assembleRelease` | 2.4 GB for the signed APK |

The Android Gradle plugin keeps four copies of every bundled model on its way into an APK, which
is where the 12 GB go. `rm -rf app/build llama/build` gives them back.

Memory: 16 GB of RAM is comfortable. 8 GB works only with the native build limited to 2 to 4
parallel jobs and little else running. The limit is the environment variable `PROSEPLOW_JOBS`,
which by default is unset, so that the native build runs one job per processor:

```sh
export PROSEPLOW_JOBS=4    # before the first ./gradlew that builds an APK
```

The Gradle build fixes the limit when CMake first configures the native build, so to change it
later, delete `llama/.cxx` as well. `native/tools/host-check.sh` reads the same variable.

### Toolchain setup

Everything is installed in user space under `~/Android`, which is where `env.sh` looks for it.
To use another place, install there and export `PROSEPLOW_JAVA_HOME` and
`PROSEPLOW_ANDROID_HOME` before you source `env.sh`. Where neither those nor the directories
under `~/Android` exist, `env.sh` keeps the `JAVA_HOME` and `ANDROID_HOME` your environment
already has, and warns when it finds neither. Nothing below edits your shell profile.

#### 1. System packages

What the host must be, whatever the distribution:

- **x86_64 Linux.** The Linux NDK and build-tools are published for x86_64 only, so an ARM
  machine cannot build the app.
- **Python 3.12 or newer, and glibc 2.28 or newer.** The pinned numpy needs Python 3.12, and
  the pinned torch publishes wheels for glibc 2.28 and later only. Ubuntu 24.04 has both. On an
  older system, use a newer Python from the distribution, from the deadsnakes archive (Ubuntu),
  or from `uv python install 3.12`, and create the virtualenv below with that Python.

The only step that needs `sudo`:

```sh
sudo apt update
sudo apt install git curl unzip build-essential python3 python3-venv
```

On other distributions (untested, best effort, like the Windows and macOS notes below; please
correct them by pull request): on Fedora, `sudo dnf install git curl unzip gcc gcc-c++ make
python3 diffutils`; on Arch, `sudo pacman -S --needed git curl unzip base-devel python`. The
login keyring that `tools/signing-key.sh` can use is optional: it needs `python3-gobject` and
`libsecret` (Fedora) or `python-gobject` and `libsecret` (Arch); without them the signing
password is printed once instead (see "Create your signing key").

#### 2. The JDK

```sh
mkdir -p ~/Android/downloads
cd ~/Android/downloads

curl -fLO 'https://github.com/adoptium/temurin21-binaries/releases/download/jdk-21.0.13%2B9/OpenJDK21U-jdk_x64_linux_hotspot_21.0.13_9.tar.gz'
echo 'd7f5d5cf865a2902b70ff549b97586a7d3f234e016f041ab447ea740c7d66d1c  OpenJDK21U-jdk_x64_linux_hotspot_21.0.13_9.tar.gz' | sha256sum -c

tar -xzf OpenJDK21U-jdk_x64_linux_hotspot_21.0.13_9.tar.gz -C ~/Android    # creates ~/Android/jdk-21.0.13+9
ln -sfn ~/Android/jdk-21.0.13+9 ~/Android/jdk
~/Android/jdk/bin/java -version
```

`sha256sum -c` must answer `OK`, and the last command must print
`OpenJDK Runtime Environment Temurin-21.0.13+9`. The checksum is the one Adoptium publishes next
to the tarball.

#### 3. The Android command-line tools

The zip contains a directory `cmdline-tools`, which has to end up as
`~/Android/Sdk/cmdline-tools/latest`.

```sh
cd ~/Android/downloads

curl -fLO 'https://dl.google.com/android/repository/commandlinetools-linux-15859902_latest.zip'
echo '4e4c464f145a7512b57d088ac6c278c03c9eea610886b35a5e0804e74eedf583  commandlinetools-linux-15859902_latest.zip' | sha256sum -c

mkdir -p ~/Android/Sdk/cmdline-tools
unzip -q commandlinetools-linux-15859902_latest.zip -d ~/Android/downloads
mv ~/Android/downloads/cmdline-tools ~/Android/Sdk/cmdline-tools/latest

JAVA_HOME="$HOME/Android/jdk" ~/Android/Sdk/cmdline-tools/latest/bin/sdkmanager --sdk_root="$HOME/Android/Sdk" --version
```

The checksum is the one on Google's download page for the command-line tools. The last command
prints `22.0`, after a warning that `sdkmanager` is deprecated in favour of a newer "Android
CLI". The warning is expected and appears on every call; these instructions use `sdkmanager`
because that is what was tested.

#### 4. The licence and the SDK packages

```sh
JAVA_HOME="$HOME/Android/jdk" ~/Android/Sdk/cmdline-tools/latest/bin/sdkmanager --sdk_root="$HOME/Android/Sdk" \
    "platform-tools" "platforms;android-37.0" "build-tools;37.0.0" "ndk;29.0.14206865" "cmake;3.31.6"
```

Before it installs anything, `sdkmanager` shows one licence, the Android Software Development
Kit License Agreement, which covers all five packages, and asks `Accept? (y/N)`. **Reading it
and accepting it is your own step.** Nothing in this repository accepts a licence for you, and
the build cannot be made without these packages. No other licence is needed; there is no reason
to run `sdkmanager --licenses`, which offers every licence Google has, previews included.

Four of the five packages carry their version in their name and are installed exactly as
listed. `platform-tools` does not, and you get the current one; only `adb` comes from it, and
the build does not depend on its version. Check what was installed:

```sh
cd ~/Android/Sdk
grep Pkg.Revision platform-tools/source.properties platforms/android-37.0/source.properties \
    build-tools/37.0.0/source.properties ndk/29.0.14206865/source.properties cmake/3.31.6/source.properties
```

### Get the source

```sh
git clone --recurse-submodules https://github.com/wayneworkman/prose-plow.git prose-plow
cd prose-plow
git submodule status
```

The last command must print a line that begins with a blank, not with `-` or `+`, and names the
pinned commit: `8d60873dfb8619f2b5ed31adfbab07cccb40db5c third_party/llama.cpp`, followed by a
description in brackets. After a clone without `--recurse-submodules`, run
`git submodule update --init third_party/llama.cpp`. The submodule is fetched shallow (one
commit, `shallow = true` in `.gitmodules`); a mirror that refuses to fetch a commit directly
makes that fail, and then `git submodule update --init --no-recommend-shallow
third_party/llama.cpp` fetches its whole history instead. Every command from here on is run in
this directory.

### Where things go

The build uses three places outside the repository. Nothing has to be set if you take the
defaults, which every command below uses; nothing is ever written next to the sources, except
by Gradle into directories that are git-ignored: the `build` directories of the root and of each
module, `.gradle/`, `.kotlin/` and `llama/.cxx/` (the native build tree).

| What | Default | To put it elsewhere |
| --- | --- | --- |
| The Python environment that converts the models | `~/proseplow/venv` | `PROSEPLOW_VENV`, or `-Pproseplow.venv=<dir>` |
| The downloaded checkpoints, one directory per model | `~/proseplow/checkpoints` | `PROSEPLOW_MODEL_SRC`, or `-Pproseplow.modelSrc=<dir>` |
| The converted models | `~/proseplow/build/models` | `PROSEPLOW_MODEL_OUT`, or `-Pproseplow.modelDir=<dir>`; or `PROSEPLOW_BUILD`, whose `models` directory is then used |

A `-P` property given to Gradle wins over the environment variable of the same row. If you
change a place, change it in the commands below as well. Then, in every new shell:

```sh
source env.sh    # JAVA_HOME, ANDROID_HOME; java and adb on PATH
```

Gradle finds the Android SDK through `ANDROID_HOME`. A `local.properties` file (see
`local.properties.example`) does the same for a shell in which `env.sh` was not sourced; it is
not needed otherwise. Nothing in the build uses a GPU.

### The Python environment

The models are converted by Python code (PyTorch and the conversion libraries, at the versions
`native/requirements.txt` pins), which also provides the `hf` command that downloads the
checkpoints. Create the environment once:

```sh
python3 -m venv ~/proseplow/venv
~/proseplow/venv/bin/pip install -r native/requirements.txt
```

The build uses it by its path and does not need it activated. It is needed only while a model
is being converted: once the converted files are there, a build does not touch it.

### Get the model checkpoints

Nothing in this repository downloads a model, and neither does the build. Fetch the four bundled
checkpoints yourself, each at the revision that `models/manifest.json` pins:

```sh
~/proseplow/venv/bin/hf download Qwen/Qwen3.5-0.8B --revision 2fc06364715b967f1860aea9cf38778875588b17 \
    --local-dir ~/proseplow/checkpoints/qwen3.5-0.8b
~/proseplow/venv/bin/hf download wayneworkman2012/peacebell-v1-291M --revision a44de191d94e8bf944b31a482fc0f04fa4433eb1 \
    --local-dir ~/proseplow/checkpoints/peacebell-v1-291m
~/proseplow/venv/bin/hf download opencerebral/Boris-2-Instruct --revision 9f60d918ffeeaca15e3caf9d349d8ca34ea5cc7d \
    --local-dir ~/proseplow/checkpoints/boris-2-instruct
~/proseplow/venv/bin/hf download Glint-Research/Shard-2 --revision 46b9eb99c475694a1129ad8f3a9825d244a8ec79 \
    --local-dir ~/proseplow/checkpoints/shard-2
```

No account and no token were needed for the command that was run in the clean-machine check
(Boris-2); `hf` then warns that the requests are unauthenticated, which is harmless. The files
are used under each model's own licence (see the table above). How the files get there does not
matter: a checkpoint in a Hugging Face hub cache is found as well, and the hashes decide whether
the files are the right ones.

Shard-2's weights, `Shard-2.pt`, are a Python pickle. Nothing here runs the `infer.py` that is
published beside them, and the converter and the tests load the weights only in PyTorch's
weights-only mode (`models/README.md`, "shard-2"); do not run that script either.

The manifest also lists one smaller validation model (`peacebell-v1-148m`), which is converted
and tested when present on the host, and is not bundled into the APK. The native tests that need
it report themselves as skipped without it. To run those too:

```sh
~/proseplow/venv/bin/hf download wayneworkman2012/peacebell-v1-148M --revision 9155a36017601957565a569c73a2b53c9c6a67ec \
    --local-dir ~/proseplow/checkpoints/peacebell-v1-148m
```

### Build a debug APK

```sh
./gradlew assembleDebug
```

That one command does everything: it converts each model whose converted file is not there yet,
writes the patched copy of llama.cpp, compiles it for arm64 with the NDK (seven variants of the
CPU backend, of which the app loads the best one for the phone's processor), compiles the app,
and packages the four bundled models into the APK. The result is
`app/build/outputs/apk/debug/app-debug.apk`, about 1.84 GB with all four models. The line
`C/C++: fatal: not a git repository (or any of the parent directories): .git`, printed twice
while CMake configures the native build, is expected: the patched copy of llama.cpp that it
builds is not a git checkout.

Converting is the task `:llama:convertModels`. For each model it does one of three things:

- the converted file is there and its SHA-256 is the one `models/manifest.json` pins: nothing.
  The build prints `:llama:convertModels: qwen3.5-0.8b, peacebell-v1-291m, boris-2-instruct, shard-2:
  already converted, as pinned`;
- otherwise its checkpoint is there: it runs `models/convert_models.py` for that model, one model
  at a time. The script first compares every file of the checkpoint with the SHA-256 the manifest
  pins and refuses a checkpoint that is not byte for byte the pinned one, then converts, and fails
  if the result is not byte for byte the pinned conversion. The build prints, for each model:

      :llama:convertModels: converting boris-2-instruct from ~/proseplow/checkpoints/boris-2-instruct (one model at a time)
      boris-2-instruct: wrote boris-2-instruct-f16.gguf, 291853184 bytes, sha256 758d2df848b418064c3e0f7b640c99ff3cad2d8734341d8c4253abc74e6860c6
      :llama:convertModels: boris-2-instruct converted in 4 s

- otherwise the build stops before converting anything, and says what to download, for example
  (with the full paths of your machine where this shows `~`):

      Not converted yet, and no checkpoint to convert from: peacebell-v1-291m.
      The checkpoints are looked for in ~/proseplow/checkpoints (-Pproseplow.modelSrc=<dir> or PROSEPLOW_MODEL_SRC to look elsewhere).
      Download it at the pinned revision (README.md, "Get the model checkpoints"):

          "~/proseplow/venv/bin/hf" download wayneworkman2012/peacebell-v1-291M --revision a44de191d94e8bf944b31a482fc0f04fa4433eb1 \
              --local-dir "~/proseplow/checkpoints/peacebell-v1-291m"

      Or leave it out of the APK: -Pproseplow.models=<ids> names the models to bundle, -Pproseplow.models=none bundles none.

  When the Python environment is missing too, the same message says so first. An environment
  without the packages of `native/requirements.txt` stops the build at the first conversion
  with a message that names the missing packages and says to run
  `pip install -r native/requirements.txt` in it.

The files it writes are `~/proseplow/build/models/<id>/<output>` (`qwen3.5-0.8b-q8_0.gguf`
for Qwen3.5 0.8B, `<id>-f16.gguf` for the 16-bit models), each with a small
`<output>.json` beside it that records what it was made from. Then the packaging step copies
each model into the APK and compares its SHA-256 with the manifest once more, and the finished APK
is checked again (see "Check the APK" below): a model file that is not the pinned conversion fails
the build. A second `./gradlew assembleDebug` with nothing changed converts nothing, copies
nothing and ends in about 20 seconds on an idle machine; on a loaded one it can take minutes,
because Gradle still hashes the inputs of every task to find them unchanged. What it should
report as `UP-TO-DATE` (run with `--console=plain` to see every task) are
`:llama:prepareLlamaSource`, `:llama:buildCMakeDebug[arm64-v8a]`, `:llama:convertModels`,
`:llama:packageDebugModels`, `:app:addDebugModelAssets` and `:app:packageDebug`; a task that
runs again instead means one of its inputs changed.

How long it took on the development machine (16 threads, 6 compile jobs, an SSD): the four
conversions 22 seconds in all (Qwen3.5 12 s, Peacebell 4 s, Boris-2 4 s, Shard-2 2 s), and the
whole build that converted them 5 min 14 s, in a tree that had been built before. "Disk space and
time" above has the figures of a first build; a first Gradle command also downloads Gradle and
every plugin and library (about a minute).

### Install it

With a phone connected (see [Connecting a phone](#connecting-a-phone)):

```sh
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

A debug build installs as a separate app, `us.theworkmans.proseplow.debug`, with the name "Prose
Plow (debug)". It has its own data and its own keys and can stay beside a release build. It is
signed with a key that the Android Gradle plugin makes on your machine the first time
(`~/.android/debug.keystore`), so a debug build from another machine does not install over yours.
Read "A debug build" under [What this does not protect against](#what-this-does-not-protect-against)
before you keep chats that matter in it.

### Build a release APK

There is no official APK and no official key. Everyone who installs Prose Plow built it, and a
release APK is signed with the key of whoever built it: yours.

#### Create your signing key

Once:

```sh
tools/signing-key.sh
```

It creates a 4096-bit RSA key in `~/.config/proseplow/proseplow-release.p12` (readable by you
only; `PROSEPLOW_KEYSTORE` names another file, and a relative path in it is taken from the
repository's root, in this script, in `tools/sign-release.sh` and in the release build alike),
and prints its owner and its SHA-256 fingerprint. Its password is decided like this:

- If `PROSEPLOW_KEYSTORE_PASSWORD` is set, that is the password. It is neither stored nor shown.
- Otherwise, on a desktop with a login keyring (GNOME Keyring, reached through the system
  Python's `gi` bindings): a random password, which goes into the keyring and is not shown. The
  build finds it there; `tools/keyring.py get` prints it when you need it for your backup.
  A keyring that does not answer within a minute (one locked and waiting to be unlocked, over
  SSH for instance) stops the script with a message, and the release build and
  `tools/sign-release.sh` go on without it, asking for `PROSEPLOW_KEYSTORE_PASSWORD`.
- Otherwise (a machine without a keyring, a remote shell): a random password, printed once,
  with the instruction to store it. It is stored nowhere on the machine.

Run again, the script does not replace the key; it shows which one you have.

**Back up the key file and its password now, together, somewhere other than this machine.** An
installed app accepts an update only when it is signed with the same key. Without the key, the
only way to a newer build is to uninstall the app, and that deletes every chat in it. Nobody else
has a copy of your key, and nobody can make another one that Android would accept in its place.

#### Build it

```sh
./gradlew assembleRelease
```

It converts and packages the models exactly as the debug build does, then signs the APK with
your key (the task `:app:signReleaseApk`) and checks the result. The password is taken from
`PROSEPLOW_KEYSTORE_PASSWORD` if it is set, otherwise from the login keyring; it reaches the
signing tool on its standard input and is never printed. To give it by hand, without leaving it
in your shell's history:

```sh
read -rs PROSEPLOW_KEYSTORE_PASSWORD && export PROSEPLOW_KEYSTORE_PASSWORD
```

The build ends by printing what it verified:

    :app:signReleaseApk: signed ~/prose-plow/app/build/outputs/apk/release/app-release.apk
        Verifies
        Verified using v1 scheme (JAR signing): false
        Verified using v2 scheme (APK Signature Scheme v2): false
        Verified using v3 scheme (APK Signature Scheme v3): true
        Verified using v3.1 scheme (APK Signature Scheme v3.1): false
        Verified using v3.2 scheme (APK Signature Scheme v3.2): false
        Verified using v4 scheme (APK Signature Scheme v4): false
        V3.0 Signer: certificate DN: CN=Prose Plow
        V3.0 Signer: certificate SHA-256 digest: <the fingerprint of your key>

The fingerprint is the one `tools/signing-key.sh` showed, without the colons. A wrong password
stops the build with `keystore password was incorrect`; a missing one with what to do.

The result is `app/build/outputs/apk/release/app-release.apk`. It carries an APK Signature
Scheme v3 signature only, which is what Android 9 and later check; the older v1 scheme is
switched off because it keeps some tools from handling an APK of more than 2 GiB. The alignment
of the APK is kept as the build made it, because the models inside are mapped in place and must
stay on their 16 KiB boundaries. On the development machine the release build took about
5 minutes after the debug build (most of it the release variant's own compilation, lint and
packaging), of which signing and verifying took about 30 seconds.

Without a key, or without its password, the build stops with what to do:

    No signing key at ~/.config/proseplow/proseplow-release.p12. A release APK is signed with your own key; create it once with

        tools/signing-key.sh

    and back it up together with its password (README.md, "Create your signing key"). A key kept elsewhere is named with -Pproseplow.keystore=<file> or PROSEPLOW_KEYSTORE (a relative path is taken from the repository's root).

**An unsigned release APK**, for a builder whose signing happens elsewhere (a build server that
signs with its own key, or a machine without the key):

```sh
./gradlew assembleRelease -Pproseplow.sign=false
```

writes `app/build/outputs/apk/release/app-release-unsigned.apk`, with the models in it and every
check of the APK made, and asks for no key. It also removes a signed `app-release.apk` that an
earlier release build left in that directory: copy that one elsewhere first if you want to keep
it. `tools/sign-release.sh` signs such an APK later with
your key, in the same way as the build (v3 only, alignment kept), and verifies it:

```sh
tools/sign-release.sh app/build/outputs/apk/release/app-release-unsigned.apk prose-plow-0.3.0.apk
```

`PROSEPLOW_SIGN=false` does the same as the property. A key made in another way works as well: a PKCS12 keystore, named with `PROSEPLOW_KEYSTORE`, whose
key has the alias `proseplow` (or the one `PROSEPLOW_KEY_ALIAS` or `-Pproseplow.keyAlias` names)
and the same password as the keystore.

Install it like the debug build:

```sh
adb install -r app/build/outputs/apk/release/app-release.apk
```

The release build installs as `us.theworkmans.proseplow`.

### Choosing the models

Both builds bundle every model the manifest marks as ready and bundled. A Gradle property, or
the environment variable of the same row, chooses otherwise:

| Gradle property | Environment variable | Meaning |
| --- | --- | --- |
| `-Pproseplow.models=...` | `PROSEPLOW_MODELS` | `all` (the default), `none`, or ids separated by commas |
| `-Pproseplow.wikipediaProbeQuery=...` | `PROSEPLOW_WIKIPEDIA_PROBE_QUERY` | Search term used by the Settings connection check on custom Wikipedia endpoints (`Alphabet` by default; build-time only) |
| `-Pproseplow.wikipediaProbeSearchLimit=...` | `PROSEPLOW_WIKIPEDIA_PROBE_SEARCH_LIMIT` | Search limit (`1..15`, `1` by default) for the Settings connection check before retrieving the first returned article |

```sh
# No model: quick to build and install, and the app says that it has none
./gradlew assembleDebug -Pproseplow.models=none

# A selection: only these are converted and packaged
./gradlew assembleDebug -Pproseplow.models=boris-2-instruct,peacebell-v1-291m
```

| Models | Debug APK | Release APK |
| --- | --- | --- |
| none | about 50 MB | about 42 MB, before signing |
| all four | about 1.84 GB | about 1.83 GB, signed |

The four bundled model files themselves total 1,786,423,072 bytes (`qwen3.5-0.8b` in `Q8_0`,
`peacebell-v1-291m`, `boris-2-instruct` and `shard-2` in `F16`), stored uncompressed on 16
KiB boundaries.
A debug APK varies by up to a megabyte from one build to another, because the build
updates it in place; the release APK is written afresh each time and changes only when the source
does.

The limit of the APK format is 4 GiB. **Changing the selection needs nothing by hand.** The
packaging tasks take the selection and the manifest as inputs, so the APK is written afresh
whenever the set of models in it may have changed. Left to itself, the Android Gradle plugin
updates a debug APK in place and never makes that file smaller: a model that leaves the
selection would leave a gap of its own size, and one that comes back would be appended after it.

### Run the Kotlin tests and the checks

```sh
./gradlew check
```

This runs the unit tests of all three Gradle modules on the JVM, Android lint, the check of
the merged manifests against the permission allow-list, and the check of the third-party
notices against the libraries the build packages. It must end with `BUILD SUCCESSFUL`. It
builds no APK, needs no model, no checkpoint and no Python environment, and converts nothing:
the models enter only the tasks that build an APK. To leave no Gradle process behind when you
are done, run `./gradlew --stop`; otherwise the idle daemon exits after ten minutes.

### Run the native tests on the host

Optional for building the APK, and the way to know that the native code on your machine
computes what the reference models compute:

```sh
native/tools/host-check.sh
```

It uses the same three places as the Gradle build (and the scratch directory
`~/proseplow/build`), builds llama.cpp and this project's native libraries for the host with
GCC, converts the 32-bit validation files, and runs the test suite, which compares the converted
files and the running models with the PyTorch reference. It ends with `100% tests passed out of
58`; the tests of a model whose checkpoint is not there are listed below that line as skipped,
and so is one test that needs optional Python packages. The line `fatal: not a git repository`
during the CMake configuration is expected (the patched copy of llama.cpp is not a git checkout).
`native/README.md` describes every test.

### Check the APK

The build checks its own result and fails if a check does not hold; the reports are text files:

```sh
cat app/build/reports/manifest-permissions/debug.txt     # every permission of the merged manifest
cat app/build/reports/native-packaging/packageDebug.txt  # models stored on 16 KiB boundaries, libraries aligned
```

The first must list exactly ten: the seven the app asks for,
`android.permission.FOREGROUND_SERVICE`, `android.permission.FOREGROUND_SERVICE_SPECIAL_USE`,
`android.permission.POST_NOTIFICATIONS`, `android.permission.WAKE_LOCK`,
`android.permission.RECEIVE_BOOT_COMPLETED`, `android.permission.INTERNET` and
`android.permission.ACCESS_LOCAL_NETWORK` (confined in code to `WikipediaHttpClient`, with
`ACCESS_LOCAL_NETWORK` requested at run time on Android 17 only for local-network MediaWiki
servers); the two that the
biometric library needs, `android.permission.USE_BIOMETRIC` and
`android.permission.USE_FINGERPRINT`; and
`us.theworkmans.proseplow.debug.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION`, which protects the
app's own internal broadcasts.
`android.permission.BIND_JOB_SERVICE` appears in the manifest only as what the job service
requires of whoever binds it (the system's job scheduler); it is not a permission of the app,
and the check does not list it. To look at the APK itself with the SDK's tools:

```sh
BT="$ANDROID_HOME/build-tools/37.0.0"
APK=app/build/outputs/apk/debug/app-debug.apk

"$BT/aapt2" dump permissions "$APK"                # the same ten permissions, read from the APK
"$BT/apksigner" verify --verbose --print-certs "$APK"
"$BT/zipalign" -c -P 16 -v 4 "$APK" | tail -n 5    # ends with "Verification successful"
unzip -l "$APK" | grep -E 'assets/models/|lib/arm64-v8a/'

# The model inside the APK is the pinned file: compare with output_sha256 in models/manifest.json
unzip -p "$APK" assets/models/qwen3.5-0.8b.gguf.so | sha256sum
```

Check that the native libraries were stripped of their debug information. The build must not
have printed `Unable to strip the following libraries`, and the `unzip -l` listing must show
sizes close to these, in a debug and in a release APK alike. They were measured on
24 November 2026; later changes to the native code move `libllama.so` and
`libproseplow_jni.so` by some kilobytes:

| Library | Bytes |
| --- | --- |
| `libllama.so` | 4,162,520 |
| `libggml-base.so` | 771,272 |
| `libproseplow_jni.so` | 159,352 |
| `libc++_shared.so` | 1,374,336 |

All thirteen libraries of that build together were 13,643,632 bytes: the twelve that
`native/README.md` lists under "What is built" (13,633,536 bytes) and
`libandroidx.graphics.path.so` (10,096 bytes), which Compose brings. If `libllama.so` is about 40 MB instead,
the NDK named in `app/build.gradle.kts` is not installed. The native libraries are reproducible:
in the check, the libraries built from a clean clone in another directory with a freshly
installed NDK were byte for byte the ones the developers' own tree had built.

For a release build the reports are `app/build/reports/manifest-permissions/release.txt`,
`app/build/reports/native-packaging/packageRelease.txt` (the APK before signing) and
`app/build/reports/native-packaging/signReleaseApk.txt` (the signed APK), and the commands above
apply to `app/build/outputs/apk/release/app-release.apk`; there `apksigner verify` prints
`Verifies` and the certificate of your own key.

## Connecting a phone

The USB route in this section is the one the project's developers used with one phone, a Samsung
Galaxy XCover7 Pro with Android 17. It was not repeated in the clean-machine check, which did
not touch a phone. Where something below was not done by the developers either, it says so.
`adb` is on `PATH` after `source env.sh`.

1. **Developer options.** Open Settings, About phone, and tap "Build number" seven times. On a
   Samsung phone it is under About phone, Software information.
2. **Samsung only: Auto Blocker.** While Auto Blocker is on (Settings, Security and privacy),
   the USB debugging switch is greyed out. Turning Auto Blocker off is not enough: its option
   "Turn on automatically" switches it back on 30 minutes after it was turned off, and USB
   debugging goes off with it, so `adb` loses the phone in the middle of your work without a
   message. **Turn off "Turn on automatically" first**, then Auto Blocker. This cost the project
   hours.
3. **USB debugging.** In Settings, Developer options, turn on "USB debugging".
4. **Connect.** Plug the phone in and accept "Allow USB debugging?" on its screen.

   ```sh
   adb devices
   ```

   must list the phone as `device`, not as `unauthorized`. On the Ubuntu 24.04 desktop that was
   used, no udev rule had to be added for that.
5. **Install.**

   ```sh
   adb install -r app/build/outputs/apk/debug/app-debug.apk
   ```

   The phone needs free storage for the APK, about 1.84 GB with all four bundled models. Over USB a 715 MB APK
   took 20 seconds and a 2.8 GiB test APK 87 seconds. `-r` replaces an installed build of the
   same kind and keeps its data.

**Wireless debugging** is an alternative that needs no cable (Android 11 or later, phone and
computer on the same network): in Developer options open "Wireless debugging", choose "Pair
device with pairing code", and run

```sh
adb pair <address of the phone>:<pairing port>     # asks for the six-digit code
adb connect <address of the phone>:<port>          # the port on the Wireless debugging screen, not the pairing port
```

This is Android's standard procedure, written down for completeness: the developers worked over
USB, and the measurements above are from USB.

**Two builds, two apps.** A debug build is `us.theworkmans.proseplow.debug`, labelled "Prose Plow
(debug)"; a release build is `us.theworkmans.proseplow`. They do not share data or keys and can
be installed side by side. A debug build is signed with a key that the Android Gradle plugin
makes on your machine (`~/.android/debug.keystore`), so a debug build from another machine does
not install over yours.

To remove a build, with all of its data:

```sh
adb uninstall us.theworkmans.proseplow.debug
```

Without `adb`, an APK can also be copied to the phone and opened there, after allowing the file
manager to install apps. Nobody in the project has installed it that way.

## Windows (untested)

> **Untested.** Nobody has built Prose Plow on Windows. What follows is what is known and what
> is not. Corrections by pull request are welcome.

**The route that should work: WSL 2 with Ubuntu 24.04.** Inside it, follow the Ubuntu
instructions above unchanged, with the clone and the three locations on the Linux file system
(under your WSL home, not under `/mnt/c`). It is the same operating system as the tested one, so
the build is expected to behave the same; it has not been tried. You need the disk space listed
above inside the WSL disk image.

Reaching the phone from WSL is the part that differs. Two ways, neither tried:

- **`usbipd-win`** passes the phone's USB device to WSL, after which `adb` inside WSL sees it.
  From an administrator PowerShell: `usbipd list`, then `usbipd bind --busid <id>` once and
  `usbipd attach --wsl --busid <id>` after every reconnection.
- **The Windows `adb`.** Install the `platform-tools` package for Windows, connect the phone to
  Windows as described under [Connecting a phone](#connecting-a-phone), and install the APK that
  was built in WSL from PowerShell, either through its `\\wsl$\...` path or after copying it to
  a Windows directory.

**Building on Windows itself, without WSL.** Known:

- The JDK, the command-line tools (`commandlinetools-win-15859902_latest.zip`, SHA-256
  `90ae805d20434428bffcb699c290860f19bb5f66a67e6b330067e3de801fb04a` on Google's download page)
  and all five SDK packages exist for Windows, and the repository has `gradlew.bat`.
- The Gradle build looks for the converters' Python at `bin/python` inside the virtualenv; a
  Windows virtualenv has it at `Scripts\python.exe`, so converting from Gradle is expected to fail
  there until that is handled. Converting in WSL and naming the result with
  `-Pproseplow.modelDir` is a way round it.
- The Gradle build runs `bash native/tools/prepare-llama-src.sh`, which needs bash 4.4 or newer,
  git and tar on `PATH`. Git for Windows brings a bash; whether the script works in it is
  unknown.
- The patches are applied exactly or not at all. A checkout that converts line endings
  (`core.autocrlf`) would probably break that; clone with `git clone -c core.autocrlf=false`.
- `env.sh` and `native/tools/env.sh` are bash scripts. The converter for Qwen3.5 creates symbolic
  links, which Windows only allows with Developer Mode or administrator rights.
- The host build and the host tests are written for GCC on Linux and use POSIX headers. They are
  not expected to compile with Microsoft's compiler.

Unknown: everything else, including whether the conversions give the pinned hashes on Windows.

## macOS (untested)

> **Untested.** Nobody has built Prose Plow on macOS. What follows is what is known and what is
> not. Corrections by pull request are welcome.

The same tools exist for macOS, and the steps should be the Ubuntu ones with these differences.
None of it has been tried.

- **JDK.** Temurin 21.0.13+9 is published for macOS in the same place:
  `OpenJDK21U-jdk_aarch64_mac_hotspot_21.0.13_9.tar.gz` (Apple silicon, SHA-256
  `bf036b35b071bfb2f54f2c0af8ee8d88afa95ee6eb3dce02c0f94cfc2524d04a`) and
  `OpenJDK21U-jdk_x64_mac_hotspot_21.0.13_9.tar.gz` (Intel, SHA-256
  `9aa1d1c17ae5467a022679e7e0af5c00797d94ac462ed1a46f4db07a8a34a6dd`). The Java home is the
  directory `Contents/Home` inside the unpacked one: point `PROSEPLOW_JAVA_HOME` at it.
- **Command-line tools.** `commandlinetools-mac_arm64-15859902_latest.zip` (SHA-256
  `835b62a26162b229b441d1f6d4680383815a270809eb33522c0d480fa5002c4e`) and
  `commandlinetools-mac_x86_64-15859902_latest.zip` (SHA-256
  `c5a6378ab5cf7e0d5701921405115befff13e9ff7417fb588389338f8bd050f3`), as listed on Google's
  download page. The five SDK packages exist for macOS under the same names.
- **Checksums.** macOS has no `sha256sum`; use `shasum -a 256 -c`.
- **bash.** The scripts need bash 4.4 or newer and macOS ships 3.2. Install a current bash and
  make sure it is the `bash` on `PATH`, because Gradle calls `bash` by that name.
- **Compiler.** The host build expects a C++17 compiler, git and tar; Apple's command-line
  developer tools provide them. Whether the host build and all host tests pass with Apple's
  clang is unknown; nothing in this project has been run on an ARM host.
- **Python packages.** `native/requirements.txt` pins `torch==2.15.0+cpu`. PyTorch's wheels for
  macOS are not published under a `+cpu` version, so this line is expected to need changing to
  `torch==2.15.0`. Whether the conversions then give the pinned hashes is unknown: the build
  refuses a model file with another hash, so you will know.
- **The phone.** `adb` from the macOS `platform-tools` package should reach a phone over USB as
  it does on Linux; not tried.

## Tests

| Suite | What it covers | Command |
| --- | --- | --- |
| `core` (JVM, 574 tests) | The rules of the terms (the list of states, the typed confirmation, the second without response, the way through the flow, and the random placement of the two buttons over many seeds); the chat model and its stored form, the expiry of messages, the prompt format of each model against the models' own templates, Qwen tool-call parsing and `<tool_response>` rendering, Markdown file tools, Wikipedia endpoint parsing, two-step endpoint connection probing, X.509 certificate inspection/pinning, direct `save_article_to_local_storage` vault saving and Wikipedia HTML-to-Markdown conversion, the model catalogue against the models' files, how large a context may be on a device and through which sizes it grows, and the inference engine over a scripted native layer: context budget, the growth of the context and what happens when it cannot grow, memory reuse and checkpoints (those that follow a reply among them), the model's own tokens put back for its answers, reading a conversation ahead after an answer (what it reads, what it never does, and what it gives way to), saving the memory and reading it back, and what happens to a saved image when the vault cannot tell or a restore is stopped, stop strings, cancellation | `./gradlew :core:test` |
| `app` (JVM, 931 tests) | The lock and the encryption with software keys and virtual time: the terms before the set-up and before the lock screen (what is stored and when, a reset, "I do not agree", the failure screens), the wording of the terms against the digest of their version; the envelope, the sealed stream against frozen vectors, PBKDF2 against RFC vectors, the back-off, key rotation with a stop at every step, the atomic write, the mandatory lock, the trusted time; the encrypted stores, the shared encrypted Markdown vault, the encrypted `host:port` trusted-certificate store, and the deletion of expired messages with and without the key; the store of the model's saved memory (its checks, free space, a cancelled or late save, a stuck disk) and its deletion before any change of the messages it was made from; when the session saves that memory and reads it back, the order at each kind of lock, the ten-second bound with a save and a disk that hang, a save stopped when the keep-alive ends, no keep-alive asked for a closing with nothing to save, the binding to the system prompt and tool definitions the model last read, the switch, and Android below 12; the real inference engine joined with that store over real files; the chat controller, multi-step tool execution, direct Wikipedia-to-vault article saving, custom HTTP/HTTPS MediaWiki endpoints, live two-step endpoint probing and self-signed TLS leaf-certificate pinning, and the view models over a scripted engine, among them when an answer is read ahead and what stops that; rules about the sources (no logging, nothing decrypted in saved state, package dependencies, network confinement to `WikipediaHttpClient`); `FEATURES.md` against the app's wording, its own identifiers and its links; the third-party notices against the bundled models, the pinned llama.cpp and NDK, and the licence texts | `./gradlew :app:testDebugUnitTest` |
| `llama` (JVM, 18 tests) | The thread plan for a phone's processor, that the largest chunk the engine evaluates is the batch a session is opened with, and that the build and the catalogue agree on the names of the model assets | `./gradlew :llama:testDebugUnitTest` |
| All of the above, lint, the permission check and the notices check | | `./gradlew check` (needs no model) |
| Native host suite (58 tests) | Deterministic conversion and quantisation; PBKDF2 against RFC vectors; every tensor of the converted files against the checkpoint; tokenizers against the reference libraries; logits and greedy replies against the PyTorch reference, in 32 and in 16 bits; the generation session with every bundled file | `native/tools/host-check.sh` |
| `app`, on a phone | The real Android Keystore behind the lock, the production key derivation, the atomic write on the phone's file system, what a passphrase field gives to accessibility services, the clipboard mark, the sealed stream's frozen vectors and a stream of three 4 MiB chunks through the phone's own AES-GCM, and the screens of the terms (the two buttons alike, the second without response, the way through statement by statement and the typed confirmation) | `./gradlew :app:connectedDebugAndroidTest` |
| `app` smoke test, on a phone | The whole debug app from a clean start, with all four bundled models: terms, passphrase, an answer from each model, "Information", lock and unlock, and the saved memory restored instead of read again. Resets the debug app's data; runs only when asked for | See [The smoke test](#the-smoke-test) |
| `llama`, on a phone | Tokenising and greedy replies equal to the host's and the reference's, memory, cancellation, load time and speed, for each model; what the next message reads after a read-ahead, and "Continue" after a stop (`RereadDiagnosisDeviceTest`) | `./gradlew :llama:connectedDebugAndroidTest -Pproseplow.models=peacebell-v1-291m,boris-2-instruct`; see "On the phone" in `native/README.md` for Qwen3.5 and for running single tests |

The test counts are those of the current commit. The two suites that need a phone are not
part of `check`. They need a phone that is connected with USB debugging, awake and unlocked.

- The tests of `app` use Keystore keys and files of their own, never the app's. One of them
  needs an enrolled fingerprint and is skipped without one. They run inside the debug build,
  which Gradle installs and **removes again when the tests are done, with the data of a debug
  build that was installed before**. The smoke test (below) is the one exception to "never the
  app's"; it is skipped unless it is asked for.
- The tests of `llama` need the models, either inside the test APK or copied to the phone;
  `native/README.md` has the commands. Building their APK was part of the clean-machine check;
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
[Connecting a phone](#connecting-a-phone)), unlocked and with its screen on:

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
4. Add it to the catalogue in `core` (`ModelCatalog.kt`) with its prompt format, sampling
   settings, context (the size it starts with, the size it was trained with, the bytes for
   each token and its reading times on the tested phone, measured with `ReadingDepthDeviceTest`
   in `llama/src/androidTest`), its chunk of a deep read (128 tokens for a model with recurrent
   state, 256 otherwise) and licence, and its name to the
   app's strings. A test compares the context numbers with the manifest's.
5. Add it to the third-party notices (`app/notices/`): its licence, its copyright lines and
   what the conversion changed. A model is bundled only when its licence is established (for
   Shard-2, whose repository declares one only in its model card's metadata, that took a
   decision of its own: [Shard-2's licence](#shard-2s-licence)); a test fails while a bundled
   model has no entry there.

Removing a model is the reverse. The details are in `models/README.md` (the manifest, getting
checkpoints, converting, "Adding a model", "Removing a model") and in `native/README.md`
("Adding an architecture", "Models in the APK"). With 16-bit files the APK format's limit of
4 GiB is the ceiling for what one APK can carry.

## Project layout

| Path | What it holds |
| --- | --- |
| `app/` | The Android application: the Compose screens, the lock and the encryption (`security/`), the encrypted stores, shared Markdown vault and pinned-certificate store (`data/`), the Markdown files explorer and plain-text editor (`files/`), the isolated Wikipedia HTTP/HTTPS and TLS certificate-inspection client (`network/`), chat (`chat/`) and settings (`settings/`) |
| `core/` | Plain Kotlin without any Android dependency: the chat model and conversation transcript formatter (`chat/`), the prompt format of each model, tool definitions/parsers, `.tar` archive support, MediaWiki endpoint parsing/probing, X.509 certificate inspection/pinning and Wikipedia-to-Markdown conversion (`tools/`, `wikipedia/`), the model catalogue, and the inference engine above the native layer |
| `llama/` | The Android library around the native code: the CMake build for arm64, the JNI binding, the packaging of the models, the checks on the finished APK, and the tests that run on a phone |
| `native/` | Everything below the JVM: the patches to llama.cpp, the three architectures this project adds, the converters, the native library and the generation session, and the host tests. See `native/README.md`, and `native/patches/README.md` for moving llama.cpp to a newer commit |
| `models/` | `manifest.json` with the pinned revisions and hashes, and `convert_models.py`. See `models/README.md` |
| `docs/` | `prose-plow-demo.gif`, the recording shown at the top of this file |
| `fastlane/` | The store metadata in the layout F-Droid reads (`metadata/android/en-US/`: title, descriptions, changelog, icon), and the script that renders the icon from the launcher artwork. See `fastlane/README.md` |
| `third_party/llama.cpp` | Upstream llama.cpp as a git submodule at a pinned commit. It is never edited: builds work on a patched copy |
| `gradle/libs.versions.toml` | Every Gradle plugin and library with its version |
| `gradle/wrapper/` | The Gradle wrapper, with the version and SHA-256 of the distribution |
| `env.sh` | Puts the JDK and `adb` on `PATH` for the current shell |
| `tools/` | `signing-key.sh`, which creates your signing key once; `sign-release.sh`, which signs an APK that was built unsigned; and `keyring.py`, which keeps the key's password in the login keyring of a desktop |
| `local.properties.example` | A template for the optional `local.properties` |
| `FEATURES.md` | Everything the app does that a user or a tester can observe, item by item and with its exact wording, so that a version for another platform can be held to the same behaviour |
| `LICENSE` | The WCPULT License, Version 1.0 |
| `SECURITY.md` | How to report a vulnerability privately, and what is in scope |

## Contributing

Corrections and improvements are welcome as pull requests, above all for the Windows and macOS
sections, from someone who has actually followed them.

- Run `./gradlew check` before you send a change, and `native/tools/host-check.sh` if it touches
  anything under `native/` or `models/`.
- Tests arrive in the same change as the code they cover.
- `FEATURES.md` describes the app item by item and quotes every text it shows. A change of
  behaviour changes its item there, and a string that is added or reworded is quoted there in
  the same commit: a test fails otherwise and says what to do.
- Logic that needs no Android belongs in `core`. `app` depends on `core`, never the reverse.
- The app requests seven permissions: four for finishing an answer out of sight, one that keeps
  the background maintenance job across restarts, `INTERNET` confined to `WikipediaHttpClient`
  for the optional Wikipedia tool and user-initiated TLS certificate inspection, and
  `ACCESS_LOCAL_NETWORK` for reaching a user-configured LAN MediaWiki server on Android 17 (see
  [What the app does](#what-the-app-does)). The build checks the
  merged manifest against an allow-list of ten entries (those seven, the two the fingerprint library
  adds and the one the support library declares for the app's own receivers): a change that adds
  a permission, or a dependency that brings one, fails the build and needs a very good reason.
- Model files, signing keys and `local.properties` are never committed.
- When a change makes the build depend on a new tool or another version, record it in the
  versions table of this file.
- Comments and documentation use British spelling. Source files carry no licence header.
- A commit message is one imperative sentence in sentence case, without a prefix tag and without
  a full stop, with a body only where behaviour needs explaining.

Contributions are accepted under the licence of the repository, as section 5 of The
WCPULT License says.

**Reporting problems.** Report bugs as GitHub issues on this repository. Report a vulnerability
privately instead, as [`SECURITY.md`](SECURITY.md) describes, never as a public issue.

## Licence and third-party notices

Copyright 2026 Wayne Workman.

Prose Plow is licensed under The WCPULT License, Version 1.0; the text is in `LICENSE`.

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
| The models, when they are bundled | See [The models](#the-models): Apache-2.0 for Qwen3.5-0.8B, peacebell-v1-291M and Boris-2-Instruct; MIT for Shard-2 | Qwen3.5-0.8B: Copyright 2026 Alibaba Cloud; peacebell-v1-291M, whose model card reserves the name Peacebell for the unmodified weights; Boris-2-Instruct: Copyright 2026 OpenCerebral; Shard-2: published by Glint-Research under the MIT License its model card declares at commit `46b9eb99c475694a1129ad8f3a9825d244a8ec79`, with no licence file and no copyright line in its repository (see [Shard-2's licence](#shard-2s-licence)). The files in the app are conversions (`Q8_0` for Qwen3.5-0.8B, `F16` for the rest), and the notices say what each conversion changed. The `boris2` and `shard2` architectures were written against those models' reference implementations, which the notices also credit |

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
