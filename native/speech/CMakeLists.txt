add_library(proseplow_speech STATIC
    src/gguf_loader.cpp
    src/silero_vad.cpp
    src/whisper_stt.cpp
    src/kokoro_tts.cpp)

target_include_directories(proseplow_speech
    PUBLIC  "${CMAKE_CURRENT_SOURCE_DIR}/include"
    PRIVATE "${CMAKE_CURRENT_SOURCE_DIR}/src")

# Links ggml through llama so both host static builds and Android dynamic-backend builds share
# one backend registry and one copy of ggml.
target_link_libraries(proseplow_speech PUBLIC llama)
target_compile_options(proseplow_speech PRIVATE -Wall -Wextra -Wpedantic)
