// Verification of proseplow_quantize CLI argument rules and per-tensor quantisation policies,
// including q6_k_q8_embd (Q6_K layer matrices + Q8_0 token embeddings / output head + F32 norms).
// Builds a tiny synthetic 1-layer GGUF in a scratch directory; requires no external checkpoints.

#include "ggml.h"
#include "gguf.h"
#include "support/test_support.h"

#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <filesystem>
#include <string>
#include <sys/types.h>
#include <sys/wait.h>
#include <unistd.h>
#include <vector>

namespace {

using pp_test::report;

int run_process(const std::string & exe, const std::vector<std::string> & args) {
    std::vector<char *> argv;
    argv.reserve(args.size() + 2);
    argv.push_back(const_cast<char *>(exe.c_str()));
    for (const std::string & a : args) {
        argv.push_back(const_cast<char *>(a.c_str()));
    }
    argv.push_back(nullptr);

    std::fflush(stdout);
    std::fflush(stderr);
    const pid_t pid = fork();
    if (pid < 0) {
        pp_test::die("fork failed");
    }
    if (pid == 0) {
        execv(exe.c_str(), argv.data());
        _exit(127);
    }
    int status = 0;
    if (waitpid(pid, &status, 0) < 0) {
        pp_test::die("waitpid failed");
    }
    return WIFEXITED(status) ? WEXITSTATUS(status) : -1;
}

void fill_tensor(ggml_tensor * t, float seed) {
    const int64_t n = ggml_nelements(t);
    float * data = (float *) t->data;
    for (int64_t i = 0; i < n; ++i) {
        data[i] = 0.25f * std::sin(seed + 0.013f * (float) i);
    }
}

ggml_tensor * make_1d(ggml_context * ctx, const char * name, int64_t ne0, float seed) {
    ggml_tensor * t = ggml_new_tensor_1d(ctx, GGML_TYPE_F32, ne0);
    ggml_set_name(t, name);
    fill_tensor(t, seed);
    return t;
}

ggml_tensor * make_2d(ggml_context * ctx, const char * name, int64_t ne0, int64_t ne1, float seed) {
    ggml_tensor * t = ggml_new_tensor_2d(ctx, GGML_TYPE_F32, ne0, ne1);
    ggml_set_name(t, name);
    fill_tensor(t, seed);
    return t;
}

void write_synthetic_gguf(const std::string & path) {
    constexpr uint32_t n_vocab = 32;
    constexpr uint32_t n_embd = 256; // multiple of QK_K (256) so k-quants need no fallback
    constexpr uint32_t n_ff = 512;

    ggml_init_params params = {
        /*.mem_size   =*/ 16 * 1024 * 1024,
        /*.mem_buffer =*/ nullptr,
        /*.no_alloc   =*/ false,
    };
    ggml_context * ctx = ggml_init(params);
    if (!ctx) {
        pp_test::die("ggml_init failed");
    }

    std::vector<ggml_tensor *> tensors = {
        make_2d(ctx, "token_embd.weight",       n_embd, n_vocab, 0.1f),
        make_1d(ctx, "blk.0.attn_norm.weight",  n_embd,          0.2f),
        make_2d(ctx, "blk.0.attn_q.weight",     n_embd, n_embd,  0.3f),
        make_2d(ctx, "blk.0.attn_k.weight",     n_embd, n_embd,  0.4f),
        make_2d(ctx, "blk.0.attn_v.weight",     n_embd, n_embd,  0.5f),
        make_2d(ctx, "blk.0.attn_output.weight",n_embd, n_embd,  0.6f),
        make_1d(ctx, "blk.0.ffn_norm.weight",   n_embd,          0.7f),
        make_2d(ctx, "blk.0.ffn_gate.weight",   n_embd, n_ff,    0.8f),
        make_2d(ctx, "blk.0.ffn_up.weight",     n_embd, n_ff,    0.9f),
        make_2d(ctx, "blk.0.ffn_down.weight",   n_ff,   n_embd,  1.0f),
        make_1d(ctx, "output_norm.weight",      n_embd,          1.1f),
        make_2d(ctx, "output.weight",           n_embd, n_vocab, 1.2f),
    };

    gguf_context * gguf = gguf_init_empty();
    gguf_set_val_str(gguf, "general.architecture", "llama");
    gguf_set_val_u32(gguf, "llama.vocab_size", n_vocab);
    gguf_set_val_u32(gguf, "llama.context_length", 64);
    gguf_set_val_u32(gguf, "llama.embedding_length", n_embd);
    gguf_set_val_u32(gguf, "llama.block_count", 1);
    gguf_set_val_u32(gguf, "llama.feed_forward_length", n_ff);
    gguf_set_val_u32(gguf, "llama.attention.head_count", 4);
    gguf_set_val_u32(gguf, "llama.attention.head_count_kv", 4);
    gguf_set_val_f32(gguf, "llama.attention.layer_norm_rms_epsilon", 1e-5f);

    for (ggml_tensor * t : tensors) {
        gguf_add_tensor(gguf, t);
    }
    if (!gguf_write_to_file(gguf, path.c_str(), false)) {
        pp_test::die("gguf_write_to_file failed for " + path);
    }
    gguf_free(gguf);
    ggml_free(ctx);
}

ggml_type read_tensor_type(gguf_context * gguf, const char * name) {
    const int64_t id = gguf_find_tensor(gguf, name);
    if (id < 0) {
        return GGML_TYPE_COUNT;
    }
    return gguf_get_tensor_type(gguf, id);
}

} // namespace

int main(int argc, char ** argv) {
    std::string quantizer;
    std::string work_dir;
    for (int i = 1; i + 1 < argc; i += 2) {
        if (std::strcmp(argv[i], "--quantizer") == 0) {
            quantizer = argv[i + 1];
        } else if (std::strcmp(argv[i], "--work-dir") == 0) {
            work_dir = argv[i + 1];
        }
    }
    if (quantizer.empty() || work_dir.empty()) {
        std::fprintf(stderr, "usage: %s --quantizer EXE --work-dir DIR\n", argv[0]);
        return 2;
    }

    namespace fs = std::filesystem;
    fs::remove_all(work_dir);
    fs::create_directories(work_dir);

    const std::string input = (fs::path(work_dir) / "input.gguf").string();
    write_synthetic_gguf(input);

    report r;

    // CLI validation checks.
    const std::string dummy_out = (fs::path(work_dir) / "dummy.gguf").string();
    r.check(run_process(quantizer, {input, dummy_out}) == 2,
            "missing --ftype exits with usage status 2");
    r.check(run_process(quantizer, {"--ftype", "q2_k", input, dummy_out}) == 2,
            "unsupported --ftype exits with usage status 2");
    r.check(run_process(quantizer, {"--ftype", "q8_0", "--threads", "0", input, dummy_out}) == 2,
            "non-positive --threads exits with usage status 2");
    r.check(run_process(quantizer, {"--ftype", "q8_0", input, input}) == 2,
            "identical input and output paths are refused with status 2");

    // q6_k_q8_embd: Q8_0 for token_embd.weight and output.weight, Q6_K for all 2D layer matrices, F32 for 1D norms.
    {
        const std::string out = (fs::path(work_dir) / "out-q6_k_q8_embd.gguf").string();
        const int rc = run_process(quantizer, {"--ftype", "q6_k_q8_embd", "--threads", "2", "--max-buffer-mib", "64", input, out});
        r.check(rc == 0, "proseplow_quantize --ftype q6_k_q8_embd succeeds (rc = %d)", rc);

        gguf_context * gguf = gguf_init_from_file(out.c_str(), {true, nullptr});
        r.check(gguf != nullptr, "q6_k_q8_embd output opens as valid GGUF");
        if (gguf) {
            r.check(read_tensor_type(gguf, "token_embd.weight") == GGML_TYPE_Q8_0 &&
                    read_tensor_type(gguf, "output.weight") == GGML_TYPE_Q8_0,
                    "q6_k_q8_embd keeps token_embd.weight and output.weight in Q8_0");
            r.check(read_tensor_type(gguf, "blk.0.attn_q.weight") == GGML_TYPE_Q6_K &&
                    read_tensor_type(gguf, "blk.0.attn_k.weight") == GGML_TYPE_Q6_K &&
                    read_tensor_type(gguf, "blk.0.attn_v.weight") == GGML_TYPE_Q6_K &&
                    read_tensor_type(gguf, "blk.0.attn_output.weight") == GGML_TYPE_Q6_K &&
                    read_tensor_type(gguf, "blk.0.ffn_gate.weight") == GGML_TYPE_Q6_K &&
                    read_tensor_type(gguf, "blk.0.ffn_up.weight") == GGML_TYPE_Q6_K &&
                    read_tensor_type(gguf, "blk.0.ffn_down.weight") == GGML_TYPE_Q6_K,
                    "q6_k_q8_embd quantises all attention and FFN 2D weights to Q6_K");
            r.check(read_tensor_type(gguf, "blk.0.attn_norm.weight") == GGML_TYPE_F32 &&
                    read_tensor_type(gguf, "blk.0.ffn_norm.weight") == GGML_TYPE_F32 &&
                    read_tensor_type(gguf, "output_norm.weight") == GGML_TYPE_F32,
                    "q6_k_q8_embd keeps 1D norm weights in F32");
            gguf_free(gguf);
        }
    }

    // Contrast against plain q6_k, q8_0 and q4_k_m.
    {
        const std::string out_q6 = (fs::path(work_dir) / "out-q6_k.gguf").string();
        const std::string out_q8 = (fs::path(work_dir) / "out-q8_0.gguf").string();
        const std::string out_q4 = (fs::path(work_dir) / "out-q4_k_m.gguf").string();
        r.check(run_process(quantizer, {"--ftype", "q6_k", "--threads", "2", input, out_q6}) == 0 &&
                run_process(quantizer, {"--ftype", "q8_0", "--threads", "2", input, out_q8}) == 0 &&
                run_process(quantizer, {"--ftype", "q4_k_m", "--threads", "2", input, out_q4}) == 0,
                "plain q6_k, q8_0 and q4_k_m quantisations succeed");

        gguf_context * g6 = gguf_init_from_file(out_q6.c_str(), {true, nullptr});
        gguf_context * g8 = gguf_init_from_file(out_q8.c_str(), {true, nullptr});
        gguf_context * g4 = gguf_init_from_file(out_q4.c_str(), {true, nullptr});
        if (g6 && g8 && g4) {
            r.check(read_tensor_type(g6, "token_embd.weight") == GGML_TYPE_Q6_K &&
                    read_tensor_type(g6, "blk.0.attn_q.weight") == GGML_TYPE_Q6_K,
                    "plain q6_k quantises token_embd.weight to Q6_K alongside layer weights");
            r.check(read_tensor_type(g8, "token_embd.weight") == GGML_TYPE_Q8_0 &&
                    read_tensor_type(g8, "blk.0.attn_q.weight") == GGML_TYPE_Q8_0,
                    "q8_0 quantises both token_embd.weight and layer weights to Q8_0");
            r.check(read_tensor_type(g4, "blk.0.attn_q.weight") == GGML_TYPE_Q4_K,
                    "q4_k_m quantises attention query weights to Q4_K");
        } else {
            r.check(false, "comparison GGUF outputs open cleanly");
        }
        if (g6) gguf_free(g6);
        if (g8) gguf_free(g8);
        if (g4) gguf_free(g4);
    }

    fs::remove_all(work_dir);
    return r.finish();
}
