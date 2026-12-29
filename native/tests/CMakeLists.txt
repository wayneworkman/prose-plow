# Host tests. The programs are plain executables that take their files as arguments; ctest runs
# them through run.py, which finds the model files from the environment at test time, converts
# what is missing, generates the reference data that is too large to commit, and reports a test
# as skipped (exit code 77) when the weights it needs are not on this machine.

# The interpreter is the first one on PATH, the same one that ran pip for native/requirements.txt.
# CMake's own Python finder is not used: it prefers whatever virtualenv happens to be activated
# in the calling shell over PATH, which can be an unrelated one.
find_program(PROSEPLOW_PYTHON NAMES python3 python REQUIRED)
message(STATUS "Python for the tests: ${PROSEPLOW_PYTHON}")

foreach (_test test_argon2id test_pbkdf2 test_quantize test_peacebell_logits test_peacebell_tokenizer test_plain_tokenizer test_qwen test_boris2_logits test_boris2_chat test_shard2_logits)
    add_executable(${_test} ${_test}.cpp)
    target_include_directories(${_test} PRIVATE "${CMAKE_CURRENT_SOURCE_DIR}")
    target_link_libraries(${_test} PRIVATE proseplow_native llama)
    target_compile_options(${_test} PRIVATE -Wall -Wextra -Wpedantic)
endforeach()

foreach (_speech_test test_silero_vad test_whisper test_kokoro_tts)
    add_executable(${_speech_test} ${_speech_test}.cpp)
    target_include_directories(${_speech_test} PRIVATE "${CMAKE_CURRENT_SOURCE_DIR}")
    target_link_libraries(${_speech_test} PRIVATE proseplow_speech)
    target_compile_options(${_speech_test} PRIVATE -Wall -Wextra -Wpedantic)
endforeach()

add_executable(proseplow_quantize_test_bin ../convert/quantize.cpp)
target_link_libraries(proseplow_quantize_test_bin PRIVATE llama)
target_compile_options(proseplow_quantize_test_bin PRIVATE -Wall -Wextra -Wpedantic)

add_test(NAME native.argon2id COMMAND test_argon2id)
add_test(NAME native.pbkdf2 COMMAND test_pbkdf2)
add_test(NAME native.quantize
    COMMAND test_quantize
            --quantizer "$<TARGET_FILE:proseplow_quantize_test_bin>"
            --work-dir "${CMAKE_BINARY_DIR}/test-work/quantize")

# Registers one ctest entry. Every test that loads weights takes the same lock, so that even
# "ctest -j" never runs two models at once on a shared machine.
function(proseplow_add_test name)
    add_test(NAME ${name}
        COMMAND "${PROSEPLOW_PYTHON}" "${CMAKE_CURRENT_SOURCE_DIR}/run.py"
                --bin-dir "$<TARGET_FILE_DIR:test_peacebell_logits>"
                --work-dir "${CMAKE_BINARY_DIR}/test-work"
                --llama-src "${PROSEPLOW_LLAMA_SRC}"
                ${ARGN})
    set_tests_properties(${name} PROPERTIES
        SKIP_RETURN_CODE 77
        RESOURCE_LOCK proseplow_cpu
        TIMEOUT 1800
        ENVIRONMENT "PYTHONDONTWRITEBYTECODE=1;CUDA_VISIBLE_DEVICES=")
endfunction()

foreach (_model peacebell-v1-291m peacebell-v1-148m)
    proseplow_add_test(${_model}.convert-determinism convert-determinism ${_model})
    proseplow_add_test(${_model}.gguf-f32            gguf-f32            ${_model})
    proseplow_add_test(${_model}.gguf-f16            gguf-f16            ${_model})
    proseplow_add_test(${_model}.tokenizer           tokenizer           ${_model})
    proseplow_add_test(${_model}.logits-f32          logits-f32          ${_model})
    proseplow_add_test(${_model}.logits-f16          logits-f16          ${_model})
endforeach()

# The live comparison against the SentencePiece library covers every user-defined symbol of the
# tokenizer file; the two checkpoints share that file, so one run is enough.
proseplow_add_test(peacebell-v1-291m.tokenizer-live tokenizer-live peacebell-v1-291m)

# The byte-level BPE member of the family is not trained yet: a seeded random checkpoint with
# its documented shape stands in for it.
proseplow_add_test(peacebell-bpe-random random-bpe)

# The real byte-level BPE members exist before they are published, as packages of the training
# pipeline on the machine that makes them. Where PROSEPLOW_PEACEBELL_PACKAGES names such
# directories this runs every peacebell check on each of them; everywhere else it is skipped.
proseplow_add_test(peacebell-bpe-packages bpe-packages)

# Boris-2: the same gates as peacebell (llama.cpp's own tokenizer is exact here, so the tokenizer
# tests also cover the plain-text ChatML encoder of our library), then what its memory needs: a
# chat session that keeps one context across requests through checkpoints of the recurrent
# state, at both precisions, and the model without its n-gram lookup, which separates a fault
# in Canon or the memory from a fault in the n-gram input.
foreach (_test convert-determinism gguf-f32 gguf-f16 tokenizer tokenizer-live logits-f32 logits-f16 chat-f32 chat-f16 no-ngram-lookup)
    proseplow_add_test(boris-2-instruct.${_test} ${_test} boris-2-instruct)
endforeach()

# Shard-2: a model that continues text. Its layers are of two kinds, local ones with a window of
# 256 keys and global ones, so its reference sequences are longer than that window and its logit
# tests also pin what a cut of the memory needs to be right (see test_shard2_logits.cpp). Both
# precisions are judged against the whole logit vector at every position, over the model's
# whole context of 8,192 tokens as well.
foreach (_test convert-determinism gguf-f32 gguf-f16 tokenizer tokenizer-live logits-f32 logits-f16)
    proseplow_add_test(shard-2.${_test} ${_test} shard-2)
endforeach()

# A stock architecture: upstream's converter and upstream's graph. Nothing of ours is validated
# against a reference; the tests pin that the conversion is reproducible and that the file is
# what the app's prompt format assumes.
proseplow_add_test(qwen3.5-0.8b.convert-determinism convert-determinism qwen3.5-0.8b)
proseplow_add_test(qwen3.5-0.8b.load-generate       qwen-load-generate  qwen3.5-0.8b)

# Speech models: deterministic GGUF conversion, embedded 16 KiB-aligned open_fd + truncation
# refusal, and F32/F16 accuracy against the ONNX (Silero VAD) and PyTorch (Whisper base.en)
# references.
proseplow_add_test(silero-vad.convert-determinism      convert-determinism silero-vad)
proseplow_add_test(silero-vad.reference-f32            speech-ref-f32      silero-vad)
proseplow_add_test(silero-vad.reference-f16            speech-ref-f16      silero-vad)
proseplow_add_test(whisper-base.en.convert-determinism convert-determinism whisper-base.en)
proseplow_add_test(whisper-base.en.reference-f32       speech-ref-f32      whisper-base.en)
proseplow_add_test(whisper-base.en.reference-f16       speech-ref-f16      whisper-base.en)
proseplow_add_test(kokoro-82m.convert-determinism      convert-determinism kokoro-82m)
proseplow_add_test(kokoro-82m.reference-f32            speech-ref-f32      kokoro-82m)
proseplow_add_test(kokoro-82m.reference-f16            speech-ref-f16      kokoro-82m)
