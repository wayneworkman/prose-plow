# The models

A model is part of the build: which of them an APK carries is decided when it is built, and the
app offers exactly those. Four language models (`purpose: bundled`, totalling 1,786,423,072 bytes /
1.79 GB) and three on-device speech models (`purpose: bundled-speech`, totalling 314,445,760
bytes / 314.4 MB; 2,100,868,832 bytes / 2.10 GB in all) are bundled by default
(`peacebell-v1-148m` is listed in `models/manifest.json` as an unbundled validation entry for the
native test suite).

| `id` | Name in the app | Source repository on Hugging Face | Licence | Parameters | File in the APK |
| --- | --- | --- | --- | --- | --- |
| `qwen3.5-0.8b` | Qwen3.5 0.8B | `Qwen/Qwen3.5-0.8B` | Apache-2.0 | 0.8 billion (`Q8_0`, text only, without the multi-token-prediction head) | 811,841,632 bytes |
| `peacebell-v1-291m` | Peacebell v1 291M | `wayneworkman2012/peacebell-v1-291M` | Apache-2.0; the name Peacebell is reserved by the model card and is used here with its owner's permission | 291 million (`F16`) | 583,680,096 bytes |
| `boris-2-instruct` | Boris-2-Instruct | `opencerebral/Boris-2-Instruct` | Apache-2.0 | 144 million (`F16`) | 291,853,184 bytes |
| `shard-2` | Shard-2 | `CompactAI/Shard2` | MIT (declared in its model card's metadata; see [Shard-2's licence](#shard-2s-licence)) | 49.4 million (`F16`) | 99,048,160 bytes |
| `whisper-base.en` | Whisper base.en | `openai/whisper-base.en` | MIT | 72.6 million (`F16`, on-device English speech-to-text) | 145,998,368 bytes |
| `silero-vad` | Silero VAD | `onnx-community/silero-vad` | MIT | 0.31 million (`F16`, 16 kHz voice activity detection) | 755,648 bytes |
| `kokoro-82m` | Kokoro-82M | `hexgrad/Kokoro-82M` (+ `datasets/hexgrad/misaki` US-English lexicon) | Apache-2.0 | 82 million (`F16`, 24 kHz English text-to-speech with embedded `af_heart` voice and G2P lexicon) | 167,691,744 bytes |

The four language models appear in the chat model picker (`ModelCatalog`); the three
`bundled-speech` models power the microphone voice-input button next to the message box
(`whisper-base.en` + `silero-vad`) and the speaker readout action under finished assistant replies
(`kokoro-82m`, all in `native/speech/` over `ggml`) and are listed separately under
"Speech models in this build" on About. The exact revision of each repository and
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
| Optional tools (Markdown files, Wikipedia, Calculator, Brave Search, Web fetch, Timers & Schedules) | yes (off by default) | no | no | no |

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

## The context grows with the conversation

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
  process ends (see [The lock](security.md#the-lock)). The model's memory of the conversation it worked on
  last is saved before that (see [The lock](security.md#the-lock)), and after the unlock it is read back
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
  [`native/README.md`](../native/README.md#the-generation-session)). That part is the same before and after a step and
  was there before a context could grow, so it is not counted against the quarter or the
  room; what of it is in use is already missing from the memory Android reports as
  available.

This is no promise that the app never runs out of memory. Every check is made with what
Android reports at that moment; another app can take the memory a moment later, and Android
then ends apps without asking. If it ends this one, the chats are on disk: a message is written
to disk, encrypted, when it is sent, and an answer while it is being written, so at most the
last words of the answer under way are lost.

## Shard-2: a model that continues text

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

## Shard-2's licence

The repository `CompactAI/Shard2` (preserving the original `Glint-Research/Shard-2` release at
commit `46b9eb99c475694a1129ad8f3a9825d244a8ec79` with byte-for-byte identical weights,
configuration, tokeniser and reference script) states its licence in one place only: the metadata of
its model card says `license: mit` (at commit `76060c1bf26032b6af504eddc7f3a084c8d4ec3f`, the
revision `models/manifest.json` pins). It has no licence file and no copyright line. This project
accepts that declaration as the model's licence ([`FEATURES.md`](../FEATURES.md), DEC-57) and attributes both the
bundled model (`model:shard-2`) and the reference implementation against which `shard2` was
written (`port:shard2`) to the model's original publisher, Glint-Research (preserved at
`CompactAI/Shard2`), under the MIT License in
`app/notices/` without inventing a copyright line.

## Precision: full Q8_0 for Qwen3.5 0.8B, 16-bit floats for the ported models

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

## Speed on the one phone that was tested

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
runs. [`native/README.md`](../native/README.md#on-the-phone) ("On the phone") has the full table and how to repeat it.
The prompt speeds are those of a short prompt read from nothing. A long conversation is read
more slowly, every token more slowly than the one before; the times the app works with are in
[The context grows with the conversation](#the-context-grows-with-the-conversation).

Only the CPU is used. The GPU of this phone wrote more slowly than its CPU, and the NPU would
need a proprietary SDK, which this project does not use.
