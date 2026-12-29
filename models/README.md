# Models

The app bundles its models: they are converted to GGUF at build time and packaged with it,
never downloaded by it. This directory says which models, from exactly which files, and holds
the script that converts them.

| File | What it is |
| --- | --- |
| `manifest.json` | One entry per model: where it comes from, the revision and SHA-256 of every source file, the converter, the float type and the output file name |
| `convert_models.py` | Verifies the source files against the manifest and converts them |

Model weights are never committed: `*.gguf`, `*.gguf.so`, `*.safetensors`, `*.pt` and `*.pth` are
git-ignored, and both the checkpoints and the converted files live outside the source
directories.

A checkpoint is data from somebody else. Keep each in a directory of its own, never run
anything from it, and note which kind of file the weights are: safetensors is data by
construction, while a PyTorch `.pt` or `.pth` file is a pickle that can run code when it is loaded
carelessly (see "shard-2" and "kokoro-82m" below for the two models here that have them).

## The manifest

```json
{
  "id": "peacebell-v1-291m",
  "status": "ready",
  "purpose": "bundled",
  "name": "peacebell-v1-291M",
  "repository": "<owner>/<name>",
  "revision": "<commit of the model repository>",
  "converter": "peacebell",
  "ftype": "f16",
  "output": "peacebell-v1-291m-f16.gguf",
  "output_sha256": "<sha256 of the converted file>",
  "files": { "config.json": "<sha256>", "model.safetensors": "<sha256>", "sentencepiece.model": "<sha256>" },
  "reference_files": { "modeling_gpt.py": "<sha256>" }
}
```

| Field | Meaning |
| --- | --- |
| `id` | Our name for the model: the directory and file names are derived from it. Lower case, no spaces |
| `status` | `ready`: converted by the script. `planned`: a placeholder for a model whose port or wiring does not exist yet; the script skips it and the `note` says what is missing |
| `purpose` | `bundled`: language model packaged into the app and offered in the chat model picker. `bundled-speech`: speech/VAD/TTS model packaged into the app for on-device voice input and voice readout (never shown in the chat picker). `validation`: converted and tested only |
| `trained_context` | The longest conversation the model is offered, in tokens: the context its file says it was trained for. The app shows it before the model is loaded, and a host test holds it to the file (`<model>.context`) |
| `context_bytes_per_token` | What one token of context costs in memory: the bytes of the key-value buffers llama.cpp allocates per token for this file (16-bit keys and values of every attention layer). The same test reads it from llama.cpp's report of a context it created |
| `file_context` | Only where the file's own context is longer than `trained_context` (`shard-2`: the card states 4,096 trained and the positions reach 8,192): the file's figure, which is what a loaded session reports as its largest. The test then holds `trained_context` to "not above the file" |
| `name` | Written into the GGUF as `general.name`. For the `upstream` converter it is the name of the directory that converter is shown, from which it derives `general.name` (`Qwen3.5-0.8B` becomes "Qwen3.5 0.8B"), `general.basename` and `general.size_label` |
| `repository`, `revision` | The model repository on the Hugging Face hub and the exact commit of it |
| `converter` | Which converter turns the checkpoint into a GGUF; the names are the keys of `CONVERTERS` in `convert_models.py`: `peacebell`, `boris2` and `shard2` for the language-model architectures this project ported, `whisper`, `silero_vad` and `kokoro` for the on-device speech models run by `native/speech/`, and `upstream` for a model that upstream llama.cpp supports as it is |
| `converter_args` | Only with `upstream`: arguments passed through to upstream's `convert_hf_to_gguf.py`, for example `["--no-mtp"]` |
| `ftype` | The weight format of the file that ships: `f16` for the ported architectures and unquantised stock models, or `q4_k_m`, `q5_k_m`, `q6_k`, `q6_k_q8_embd` or `q8_0` for a stock model quantised by `proseplow_quantize` |
| `output` | The file name of the result, under `<output directory>/<id>/` |
| `output_sha256` | The SHA-256 the converted file must have. Conversion is deterministic, so anyone who converts the pinned files with the pinned tools gets these bytes; a conversion that produces others fails. Leave it out while adding a model, then record the hash the script prints |
| `files` | Every file the converter reads, with its SHA-256. A conversion is refused unless all of them match. With `upstream` these are also the only files the converter gets to see (see "The models" below) |
| `extra_sources` | Optional map of auxiliary pinned Hugging Face repositories (such as `kokoro-82m`'s `lexicon` from `datasets/hexgrad/misaki`, with `repo_type`, `repository`, `revision` and `files` SHA-256 map) verified before conversion and tracked in the `.gguf.json` cache record |
| `reference_files` | Files that only the validation tests read (the PyTorch reference code that ships with a checkpoint). They are verified before the tests execute them. For `shard-2` the file is never executed: the tests read it as text, to check that their own copy of its architecture is still the same |

## Getting the checkpoints

Nothing in this repository downloads a model. Fetch each `ready` entry yourself, at the pinned
revision, into one directory: `~/proseplow/checkpoints` unless `PROSEPLOW_MODEL_SRC` (or the
Gradle property `proseplow.modelSrc`) names another. [`docs/building.md`](../docs/building.md#get-the-model-checkpoints),
"Get the model checkpoints", has the command for each model. Either layout works:

- `<directory>/<id>/` with the files directly inside, for example with the Hugging Face CLI
  (installed with `native/requirements.txt`), taking repository and revision from the manifest:

  ```sh
  ~/proseplow/venv/bin/hf download <repository> --revision <revision> --local-dir ~/proseplow/checkpoints/<id>
  ```

- or a Hugging Face hub cache, where the same files are at
  `<directory>/models--<owner>--<name>/snapshots/<revision>/` (or
  `<directory>/datasets--<owner>--<name>/snapshots/<revision>/` for a dataset source such as
  `kokoro-82m`'s `extra_sources.lexicon`).

How the files got there does not matter: the hashes decide whether they are the right ones.

## Converting

**Building the app converts by itself.** `./gradlew assembleDebug` and `./gradlew assembleRelease`
run the task `:llama:convertModels` before they package the models: for each selected model it
keeps a converted file whose SHA-256 is the pinned `output_sha256`, converts from the checkpoint
otherwise (running this script for that one model, one model at a time, with the Python of
`~/proseplow/venv` or `PROSEPLOW_VENV`), and stops with the `hf download` command of the model
when its checkpoint is not there either. Its outputs are the converted files and its inputs the
selection and this manifest, so a build in which nothing changed skips it. Only the tasks that
build an APK run it; `./gradlew check`, lint and the unit tests need no model.
[`docs/building.md`](../docs/building.md#build-a-debug-apk), "Build a debug APK", shows what it prints.

By hand, for the host tests or to convert without building, with the environment of
`native/README.md` (`. native/tools/env.sh`, which takes the same places as the Gradle build:
`~/proseplow/venv`, `~/proseplow/checkpoints` and `~/proseplow/build`, each overridable):

```sh
native/tools/prepare-llama-src.sh            # the converters live in the patched llama.cpp copy
python3 models/convert_models.py             # every ready model, as it ships (Q8_0 or F16)
python3 models/convert_models.py --also-f32  # also the F32 files the validation tests use
python3 models/convert_models.py --list      # what the manifest contains
```

`--also-f32` writes `<id>-f32.gguf` for the models whose architecture this project ported: that
file is compared with the stored weights and with the PyTorch reference, and is never shipped.
A model that upstream supports as it is has nothing of ours to validate and gets no F32 file.

The results are `$PROSEPLOW_MODEL_OUT/<id>/<output>` (default `$PROSEPLOW_BUILD/models`, that is
`~/proseplow/build/models`, which is also where the Gradle build reads them), each
with a small `<output>.json` next to it that records the source hashes, the converter sources
and the SHA-256 of the result. A model whose record still matches is not converted again.
`--src`, `--out` and `--llama-src` replace the environment variables; naming ids converts only
those; `--available` skips models whose checkpoint is not on the machine instead of failing.

Conversion is deterministic: the same source files and the same converter give the same bytes
on every run and on every machine. `ctest` checks the first for each model (see
`native/README.md`); the `output_sha256` of the manifest enforces the second. When a change to a
converter or to the llama.cpp pin changes the bytes on purpose, update `output_sha256` in the
same change, so the new hash is reviewed with its cause.

## Adding a model

1. Download it and decide its `id`.
2. Add an entry to `manifest.json` with the repository, the revision you downloaded, and the
   SHA-256 (`sha256sum`) of every file the converter reads. List under `reference_files` what
   only the tests read. The build's message for a missing checkpoint takes its `hf download`
   command from `repository` and `revision`; add the same command to "Get the model checkpoints"
   in [`docs/building.md`](../docs/building.md#get-the-model-checkpoints).
3. Choose the converter. A model of an architecture that already has one (`peacebell`,
   `boris2`, `shard2`) needs nothing else: the converters are driven by `config.json`. A model that
   upstream llama.cpp already loads uses `upstream`: list under `files` everything upstream's
   converter reads for it (the weights and their index, `config.json`, the tokenizer files, the
   chat template and `README.md`, whose front matter becomes `general.*` metadata), and put any
   converter option into `converter_args`. A file that is not listed does not exist for the
   converter, so a conversion that needs one fails instead of depending on it silently.
   A new architecture needs the port first, see "Adding an architecture" in `native/README.md`.
4. Set `ftype` to `f16` and name the `output`.
5. Convert, record the printed SHA-256 as `output_sha256`, then add the model's tests in
   `native/tests/CMakeLists.txt`. For a ported architecture that means reference data generated
   from its PyTorch reference (`native/tests/refgen/`): the model is not ready to bundle until
   its F32 file reproduces the reference and its F16 file is within the 16-bit limits. For a
   stock architecture it means the determinism test and a test like
   `native/tests/test_qwen.cpp`, which pins what the app's prompt format assumes about the file.
6. Tell the app: the model catalogue and the prompt format of the model live in the Kotlin
   `core` module, and the catalogue must agree with what the GGUF says about itself (for the
   ported architectures, `<architecture>.chat.format`).

## Removing a model

Delete its entry from `manifest.json`, its tests from `native/tests/CMakeLists.txt`, its
committed reference data from `native/tests/data/`, and its catalogue entry in the app.
Converted files are not tracked: remove `<output directory>/<id>/` by hand. If it was the last
model of its architecture, the architecture's files in `native/llama-ext/` and its hook lines
can go too, but nothing breaks if they stay.

## The models

| `id` | Architecture | Converter | Shipping file | What an application must know |
| --- | --- | --- | --- | --- |
| `qwen3.5-0.8b` | `qwen35` (upstream) | `upstream` | 811,841,632 bytes (`q8_0`) | See below |
| `peacebell-v1-291m`, `peacebell-v1-148m` | `peacebell` (ported) | `peacebell` | 583,680,096 and 297,831,072 bytes | SentencePiece tokenizer through the front-end of our native library; the chat markers are tokens |
| `boris-2-instruct` | `boris2` (ported) | `boris2` | 291,853,184 bytes | ChatML is plain text and a reply ends on a stop string; the memory can only be rewound through checkpoints. Both are described under "The boris2 architecture" in `native/README.md` |
| `shard-2` | `shard2` (ported) | `shard2` | 99,048,160 bytes | It continues text and has no chat format; one of its tokens deletes the token before it, which is for the application to show; its memory can be cut back freely until a checkpoint is restored. See below, and "The shard2 architecture" in `native/README.md` |
| `whisper-base.en` | `whisper` (`native/speech/`) | `whisper` | 145,998,368 bytes (`f16`) | `bundled-speech`: 80-bin log-Mel filterbank + 6-layer encoder + 6-layer greedy English decoder + lossless GPT-2 byte-level BPE pieces (`51,864` tokens), loaded by `proseplow_speech` |
| `silero-vad` | `silero_vad` (`native/speech/`) | `silero_vad` | 755,648 bytes (`f16`) | `bundled-speech`: 16 kHz STFT + 4-block Conv1d + 1-layer (128-unit) LSTM + 1x1 speech-probability head extracted deterministically from `onnx/model.onnx` without `onnx` or `onnxruntime` |
| `kokoro-82m` | `kokoro` (`native/speech/`) | `kokoro` | 167,691,744 bytes (`f16`) | `bundled-speech`: 24 kHz StyleTTS 2 + ISTFTNet English TTS (`kokoro-v1_0.pth` + `voices/af_heart.pt` loaded strictly with `weights_only=True`) + embedded Misaki US-English pronunciation lexicon (`us_gold.json` + `us_silver.json`), loaded by `proseplow_speech` |

### boris-2-instruct

The four files under `files` are all the converter reads. Its `tokenizer.json` has a second
use: it stands in for the byte-level BPE tokenizer of the peacebell family in the
random-weights test.

In the 16-bit file the matrices and the n-gram table are F16; the norm weights, the Canon
kernels and the n-gram projection are F32; the n-gram lookup keys and rows are integer metadata
arrays (2.8 MB). The F32 file equals the checkpoint byte for byte except for the 31 Canon
kernels, which are stored in the order and with the identity term the C++ convolution expects.

### shard-2

CompactAI/Shard2 (preserving Glint-Research/Shard-2), 49.4 M parameters, `bundled`. Its repository
names a licence (MIT) only in the metadata of the model card and has no licence file and no
copyright notice ([`docs/models.md`](../docs/models.md#shard-2s-licence), "Shard-2's licence"). The converter reads three files:
`config.json`, `tokenizer.json` and the weights, `Shard-2.pt`.

**The weights are a pickle.** `Shard-2.pt` is a PyTorch checkpoint, and a pickle can run code
when it is loaded. The converter and the tests load it with
`torch.load(path, map_location="cpu", weights_only=True)` and in no other way: that unpickler
constructs tensors and plain containers and refuses everything else. Never load it with
`weights_only=False`, and never run the `infer.py` that the repository ships beside it, whose
loader does exactly that. `infer.py` is listed under `reference_files` because the tests read
it as text: their reference model is a copy of its architecture, and the copy is compared with
the pinned script character for character. The pinned checkpoint loads under the restriction
as it is; its pickle refers to three library names (an ordered dict, a float storage and the
tensor rebuild function) and holds the state dict, a step count, a loss and a configuration of
plain values.

In the 16-bit file the 81 matrices are F16 and the 121 norm weights F32. The F32 file equals
the checkpoint byte for byte in every tensor it carries; it carries all but one,
`indexer.gate`, a single number that the model's forward pass never reads.

What the app's side relies on, and the tests check:

- **No chat format** (`shard2.chat.format = completion`): the prompt is the text as it is, and
  nothing is added at either end. Tokenizer `gpt2` with pre-tokenizer `gpt-2`; 4,097 tokens.
- **The deletion token** `<bs>` is id 4096 (`shard2.backspace_token_id`), the one token beyond
  the tokenizer file's 4,096. To the model it is a token like any other and is fed back like
  any other; removing the token before it from what a reader sees is the application's work.
  With the reference's settings (temperature 0.9, the 100 most likely tokens) it was 6.3% of
  4,000 sampled tokens here; the model card reports 5.4% for its own prompts.
- **Four tokens are not text**: `<pad>` (0), `<bos>` (1), `<eos>` (2) and `<bs>`. They are
  control tokens: a message that spells one of them stays plain characters, and none of them
  has a piece when tokens are turned into text.
- **Id 2 ends a text.** By its behaviour it is the only special token the model was trained
  with, the boundary between two texts: `tokenizer.ggml.eos_token_id` and `bos_token_id` are
  both 2 (the tokenizer calls it `<eos>`, `config.json` calls it the beginning marker). In
  those 4,000 sampled tokens it came once. Ids 0 and 1 are rows that training evidently never
  used (the two are the same vector to three decimals); they were never sampled. The
  reference itself stops on nothing: it writes a fixed number of tokens.
- **The context** is 8,192 tokens and the model was trained on 4,096
  (`shard2.trained_sequence_length`). The port follows the reference over all 8,192, but the
  reference itself predicts text slightly worse with more than about 5,000 tokens in front of
  it than with a context that stays inside the trained length, so 4,096 is the size to give it.
- **The memory**: attention only, so a cancelled evaluation is taken back and the end of the
  memory can be removed, at any length; but a checkpoint of this model is the window of its
  local layers (8.4 MB), and after one was restored only cuts that this window covers are
  right. The session library refuses the others. Key-value memory for 4,096 tokens: 168 MB.

### qwen3.5-0.8b

`qwen3.5-0.8b` is bundled (`q8_0`, 811,841,632 bytes). It is converted by upstream's own
`convert_hf_to_gguf.py`, taken from the patched copy so that one tree converts every model, and
then quantised deterministically to `Q8_0` by `proseplow_quantize`. The file is

- **text only**: upstream's converter leaves the vision tower of this multimodal checkpoint out
  unless it is asked for a projector file;
- **without the multi-token-prediction head** (`--no-mtp`), which only speculative decoding would
  use;
- **full `Q8_0`** (quantised from a temporary 16-bit GGUF by `proseplow_quantize` in
  `native/convert/quantize.cpp`, linked against `libllama` alone with strict IEEE-754 scalar
  arithmetic: all 151 2D weight tensors — token embeddings, attention, gated DeltaNet and
  feed-forward matrices — quantised to `Q8_0`, and 133 1D norm and recurrent-layer tensors kept in
  float32).

Upstream's converter is not a function of the weights alone, and
`native/convert/convert_upstream.py` exists to make it one. It derives `general.name`,
`general.basename` and `general.size_label` from the name of the directory it is given, so the
same checkpoint converts to different bytes from a hub cache and from a directory called after
the model; it reads whatever it finds next to the weights; and it may consult the user's
Hugging Face cache. The driver therefore shows it a staging directory called after the entry's
`name` that links exactly the files under `files`, with an empty cache. Seven files are read:
`config.json`, the weights and their index, `tokenizer.json`, `tokenizer_config.json`,
`chat_template.jinja` and `README.md` (its front matter becomes the licence, tag and base-model
metadata). `vocab.json` and `merges.txt` are not read with the pinned package versions.

The pinned `output_sha256` (`653a04885da14810425f939a60a1aa583c3a157909d75b4c8bbdf1e560c574ce`)
is the hash of the `Q8_0` file produced from a staging directory named `Qwen3.5-0.8B` with
`--outtype f16 --no-mtp` followed by `proseplow_quantize --ftype q8_0`.

What the app's prompt format relies on, and `native/tests/test_qwen.cpp` checks:

- Tokenizer `gpt2` with pre-tokenizer `qwen35`; 248,320 tokens; no token is added at either
  end. The file has no beginning-of-text token.
- `<|im_end|>` (248046) ends a turn and is the end-of-sequence token; `<|endoftext|>` (248044)
  is the padding token and ends a generation too; `<|im_start|>` is 248045, `<think>` and
  `</think>` are 248068 and 248069.
- **Inside a message the two kinds of marker behave differently.** The ChatML markers are
  control tokens: tokenised with `parse_special = false` they are plain characters, so a
  message cannot close its own turn. `<think>`, `</think>`, `<tool_call>`, `</tool_call>`,
  `<tool_response>` and `</tool_response>` are user-defined tokens, which llama.cpp, like the
  reference tokenizer, matches in any text: a message that contains `<think>` does produce the
  marker token.
- The model's context length is 262,144 tokens: always set the context size, a context of
  the default size would allocate gigabytes.
- It is a hybrid architecture as well (18 recurrent layers next to 6 attention layers), so the
  rule of Boris-2 holds here too: `llama_memory_seq_rm` into the sequence is refused until
  the recurrent state of the cut position is restored from a checkpoint
  (`LLAMA_STATE_SEQ_FLAGS_PARTIAL_ONLY`), and a rewind through a checkpoint reproduces the
  reply. The difference is the price: a checkpoint of this model is **20,201,932 bytes**,
  against 381,700 for Boris-2, because its recurrent layers keep a 128 x 2,048 state each.

### kokoro-82m

`hexgrad/Kokoro-82M` (Apache-2.0, 82M parameters, `purpose: bundled-speech`, 167,691,744 bytes)
powers on-device 24 kHz mono English text-to-speech readout for assistant replies (`native/speech/`).
`native/convert/convert_kokoro.py` reads three files from `hexgrad/Kokoro-82M` (`config.json`,
`kokoro-v1_0.pth` and the default US-English voice style pack `voices/af_heart.pt` of shape
`(510, 1, 256)`) and two Apache-2.0 US-English lexicon files (`us_gold.json` and
`us_silver.json`) from `extra_sources.lexicon` (`datasets/hexgrad/misaki`, id `misaki-en`).

**Both PyTorch files are loaded strictly with `torch.load(path, map_location="cpu", weights_only=True)`.**
The converter folds the 89 WeightNorm (`weight_g`, `weight_v`) pairs into plain float32 weight
tensors, omits the unused `bert.pooler` tensors, shortens ALBERT layer names to `bert.layer.*` so
every tensor name fits within `GGML_MAX_NAME`, reorders the two transposed convolutions
(`decoder.generator.ups.{0,1}.weight`) to `(K, C_out, C_in)` for direct GEMM evaluation, casts
eligible 2D/3D weights of at least 1,024 elements to IEEE float16 while keeping biases, norms,
harmonic source projections and `voice.af_heart` in float32, and packs the sorted US-English
word-to-Kokoro-phoneme dictionary (with part-of-speech homograph forms and acronym flags) into two
read-only `mmap`'d tensors (`kokoro.lexicon.offsets` and `kokoro.lexicon.blob`) inside the single
self-contained `kokoro-82m-f16.gguf` file.
