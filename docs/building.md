# Building from source

## Contents

- [Build from source on Ubuntu 24.04](#build-from-source-on-ubuntu-2404)
- [Connecting a phone](#connecting-a-phone)
- [Windows (untested)](#windows-untested)
- [macOS (untested)](#macos-untested)

## Build from source on Ubuntu 24.04

### What was verified, and how

The check described here was made on 22 November 2026 while the app bundled Qwen3.5 0.8B (in F16),
Peacebell v1 291M and Boris-2-Instruct: where this section and "Disk space and time" below say "all
three models", and in their historical times, sizes and disk figures, they refer to that earlier
three-model bundle. With the current seven bundled models (four language models — `Qwen3.5 0.8B` in
`Q8_0`, `Peacebell v1 291M`, `Boris-2-Instruct` and `Shard-2` — plus three speech models,
`Whisper base.en`, `Silero VAD` and `Kokoro-82M`), the model files total 2.10 GB and a debug
APK is about 2.16 GB (see "Choosing the models" below).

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
  project's developers on the one phone tested (a Samsung Galaxy XCover7 Pro with Android 17), not in the clean-machine check.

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

Nothing in this repository downloads a model, and neither does the build. Fetch the seven bundled
checkpoints (four language models and three speech models, plus `kokoro-82m`'s companion US-English
lexicon dataset) yourself, each at the revision that `models/manifest.json` pins:

```sh
~/proseplow/venv/bin/hf download Qwen/Qwen3.5-0.8B --revision 2fc06364715b967f1860aea9cf38778875588b17 \
    --local-dir ~/proseplow/checkpoints/qwen3.5-0.8b
~/proseplow/venv/bin/hf download wayneworkman2012/peacebell-v1-291M --revision a44de191d94e8bf944b31a482fc0f04fa4433eb1 \
    --local-dir ~/proseplow/checkpoints/peacebell-v1-291m
~/proseplow/venv/bin/hf download opencerebral/Boris-2-Instruct --revision 9f60d918ffeeaca15e3caf9d349d8ca34ea5cc7d \
    --local-dir ~/proseplow/checkpoints/boris-2-instruct
~/proseplow/venv/bin/hf download CompactAI/Shard2 --revision 76060c1bf26032b6af504eddc7f3a084c8d4ec3f \
    --local-dir ~/proseplow/checkpoints/shard-2
~/proseplow/venv/bin/hf download openai/whisper-base.en --revision 911407f4214e0e1d82085af863093ec0b66f9cd6 \
    --local-dir ~/proseplow/checkpoints/whisper-base.en
~/proseplow/venv/bin/hf download onnx-community/silero-vad --revision e71cae966052b992a7eca6b17738916ce0eca4ec \
    --local-dir ~/proseplow/checkpoints/silero-vad
~/proseplow/venv/bin/hf download hexgrad/Kokoro-82M --revision f3ff3571791e39611d31c381e3a41a3af07b4987 \
    --local-dir ~/proseplow/checkpoints/kokoro-82m
~/proseplow/venv/bin/hf download --repo-type dataset hexgrad/misaki --revision 7a6093fd11124188077f2dc16397cc465466d59a \
    --local-dir ~/proseplow/checkpoints/misaki-en
```

No account and no token were needed for the command that was run in the clean-machine check
(Boris-2); `hf` then warns that the requests are unauthenticated, which is harmless. The files
are used under each model's own licence (see [The models](models.md#the-models)). How the files get there does not
matter: a checkpoint in a Hugging Face hub cache is found as well, and the hashes decide whether
the files are the right ones.

Shard-2's weights (`Shard-2.pt`) and Kokoro-82M's weights and voice pack (`kokoro-v1_0.pth`,
`voices/af_heart.pt`) are Python pickles. Nothing here runs the `infer.py` that is
published beside Shard-2, and the converters and the tests load `.pt` and `.pth` files only in
PyTorch's weights-only mode ([`models/README.md`](../models/README.md#shard-2), "shard-2" and
"kokoro-82m"); do not run `infer.py` either.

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
and packages the seven bundled models into the APK. The result is
`app/build/outputs/apk/debug/app-debug.apk`, about 2.16 GB with all seven models. The line
`C/C++: fatal: not a git repository (or any of the parent directories): .git`, printed twice
while CMake configures the native build, is expected: the patched copy of llama.cpp that it
builds is not a git checkout.

Converting is the task `:llama:convertModels`. For each model it does one of three things:

- the converted file is there and its SHA-256 is the one `models/manifest.json` pins: nothing.
  The build prints `:llama:convertModels: qwen3.5-0.8b, peacebell-v1-291m, boris-2-instruct, shard-2, whisper-base.en, silero-vad, kokoro-82m:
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
      Download it at the pinned revision (docs/building.md, "Get the model checkpoints"):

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
Read "A debug build" under [What this does not protect against](security.md#what-this-does-not-protect-against)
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

    and back it up together with its password (docs/building.md, "Create your signing key"). A key kept elsewhere is named with -Pproseplow.keystore=<file> or PROSEPLOW_KEYSTORE (a relative path is taken from the repository's root).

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
tools/sign-release.sh app/build/outputs/apk/release/app-release-unsigned.apk prose-plow-0.4.0.apk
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
| all seven (four language + three speech) | about 2.16 GB | about 2.15 GB, signed |

The seven bundled model files themselves total 2,100,868,832 bytes (`qwen3.5-0.8b` in `Q8_0`,
`peacebell-v1-291m`, `boris-2-instruct` and `shard-2` in `F16` totalling 1,786,423,072 bytes, plus
`whisper-base.en`, `silero-vad` and `kokoro-82m` in `F16` totalling 314,445,760 bytes), stored
uncompressed on 16 KiB boundaries.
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
68`; the tests of a model whose checkpoint is not there are listed below that line as skipped,
and so is one test that needs optional Python packages. The line `fatal: not a git repository`
during the CMake configuration is expected (the patched copy of llama.cpp is not a git checkout).
[`native/README.md`](../native/README.md) describes every test.

### Check the APK

The build checks its own result and fails if a check does not hold; the reports are text files:

```sh
cat app/build/reports/manifest-permissions/debug.txt     # every permission of the merged manifest
cat app/build/reports/native-packaging/packageDebug.txt  # models stored on 16 KiB boundaries, libraries aligned
```

The first must list exactly twelve: the nine the app asks for,
`android.permission.FOREGROUND_SERVICE`, `android.permission.FOREGROUND_SERVICE_SPECIAL_USE`,
`android.permission.POST_NOTIFICATIONS`, `android.permission.WAKE_LOCK`,
`android.permission.RECEIVE_BOOT_COMPLETED`, `android.permission.SCHEDULE_EXACT_ALARM`,
`android.permission.INTERNET`,
`android.permission.ACCESS_LOCAL_NETWORK` and `android.permission.RECORD_AUDIO` (`SCHEDULE_EXACT_ALARM`
waking countdown timers and recurring schedules on time with graceful `setAndAllowWhileIdle` fallback when denied or
removed, network
permissions confined in code to `WikipediaHttpClient`, `BraveSearchHttpClient` and
`WebFetchHttpClient`, and `RECORD_AUDIO` confined strictly to in-memory voice input in
`VoiceInputController` with automatic `revokeSelfPermissionOnKill` on Android 13+); the two that the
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

"$BT/aapt2" dump permissions "$APK"                # the same twelve permissions, read from the APK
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
[`native/README.md`](../native/README.md#what-is-built) lists under "What is built" (13,633,536 bytes) and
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

   The phone needs free storage for the APK, about 2.16 GB with all seven bundled models. Over USB a 715 MB APK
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

