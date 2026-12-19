// Host-only GGUF quantiser for convert_upstream.py.
//
//   proseplow_quantize --ftype {q4_k_m,q5_k_m,q6_k,q6_k_q8_embd,q8_0} [--threads N] [--max-buffer-mib M] [--verbose] INPUT.gguf OUTPUT.gguf
//
// Upstream llama.cpp's llama-quantize tool links llama.cpp's common helper library, which carries
// an HTTP client and a model downloader and is forbidden in every build of this project. The
// quantiser itself (llama_model_quantize) lives in libllama; this small driver calls it directly
// and links libllama alone.

#include "llama.h"

#include <cerrno>
#include <climits>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>

namespace {

void log_errors_only(enum ggml_log_level level, const char * text, void *) {
    if (level == GGML_LOG_LEVEL_ERROR) {
        std::fputs(text, stderr);
    }
}

bool parse_positive_int(const char * text, int max_value, int & out) {
    if (text == nullptr || *text == '\0') {
        return false;
    }
    errno = 0;
    char * end = nullptr;
    const long value = std::strtol(text, &end, 10);
    if (errno != 0 || end == text || *end != '\0' || value < 1 || value > max_value) {
        return false;
    }
    out = static_cast<int>(value);
    return true;
}

struct quant_mode {
    llama_ftype ftype = LLAMA_FTYPE_ALL_F32;
    ggml_type token_embedding_type = GGML_TYPE_COUNT;
    ggml_type output_tensor_type = GGML_TYPE_COUNT;
};

bool parse_ftype(const char * name, quant_mode & out) {
    if (std::strcmp(name, "q4_k_m") == 0) {
        out.ftype = LLAMA_FTYPE_MOSTLY_Q4_K_M;
        return true;
    }
    if (std::strcmp(name, "q5_k_m") == 0) {
        out.ftype = LLAMA_FTYPE_MOSTLY_Q5_K_M;
        return true;
    }
    if (std::strcmp(name, "q6_k") == 0) {
        out.ftype = LLAMA_FTYPE_MOSTLY_Q6_K;
        return true;
    }
    if (std::strcmp(name, "q6_k_q8_embd") == 0) {
        out.ftype = LLAMA_FTYPE_MOSTLY_Q6_K;
        out.token_embedding_type = GGML_TYPE_Q8_0;
        out.output_tensor_type = GGML_TYPE_Q8_0;
        return true;
    }
    if (std::strcmp(name, "q8_0") == 0) {
        out.ftype = LLAMA_FTYPE_MOSTLY_Q8_0;
        return true;
    }
    return false;
}

int usage(const char * prog) {
    std::fprintf(stderr,
        "usage: %s --ftype {q4_k_m,q5_k_m,q6_k,q6_k_q8_embd,q8_0} [--threads N] [--max-buffer-mib M] [--verbose] INPUT.gguf OUTPUT.gguf\n",
        prog);
    return 2;
}

} // namespace

int main(int argc, char ** argv) {
    const char * ftype_arg = nullptr;
    const char * input = nullptr;
    const char * output = nullptr;
    int threads = 4;
    int max_buffer_mib = 1024;
    bool verbose = false;

    for (int i = 1; i < argc; ++i) {
        if (std::strcmp(argv[i], "--ftype") == 0) {
            if (++i >= argc) {
                return usage(argv[0]);
            }
            ftype_arg = argv[i];
        } else if (std::strcmp(argv[i], "--threads") == 0) {
            if (++i >= argc || !parse_positive_int(argv[i], 256, threads)) {
                return usage(argv[0]);
            }
        } else if (std::strcmp(argv[i], "--max-buffer-mib") == 0) {
            if (++i >= argc || !parse_positive_int(argv[i], 65536, max_buffer_mib)) {
                return usage(argv[0]);
            }
        } else if (std::strcmp(argv[i], "--verbose") == 0) {
            verbose = true;
        } else if (argv[i][0] == '-') {
            return usage(argv[0]);
        } else if (input == nullptr) {
            input = argv[i];
        } else if (output == nullptr) {
            output = argv[i];
        } else {
            return usage(argv[0]);
        }
    }

    quant_mode mode;
    if (ftype_arg == nullptr || input == nullptr || output == nullptr || !parse_ftype(ftype_arg, mode)) {
        return usage(argv[0]);
    }
    if (std::strcmp(input, output) == 0) {
        std::fprintf(stderr, "proseplow_quantize: input and output paths must differ\n");
        return 2;
    }

    if (!verbose) {
        llama_log_set(log_errors_only, nullptr);
    }
    llama_backend_init();

    llama_model_quantize_params params = llama_model_quantize_default_params();
    params.nthread = threads;
    params.ftype = mode.ftype;
    params.token_embedding_type = mode.token_embedding_type;
    params.output_tensor_type = mode.output_tensor_type;
    params.max_buf_size = static_cast<size_t>(max_buffer_mib) << 20;

    const uint32_t rc = llama_model_quantize(input, output, &params);
    llama_backend_free();
    if (rc != 0) {
        std::fprintf(stderr, "proseplow_quantize: llama_model_quantize failed (%u)\n", rc);
        return 1;
    }
    return 0;
}
