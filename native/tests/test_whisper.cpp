#include "proseplow_speech.h"

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <limits>
#include <string>
#include <vector>

#include <fcntl.h>
#include <unistd.h>

namespace {

bool read_exact(std::ifstream & in, void * dst, size_t n) {
    if (n == 0) {
        return true;
    }
    in.read(static_cast<char *>(dst), static_cast<std::streamsize>(n));
    return in.good() && static_cast<size_t>(in.gcount()) == n;
}

bool write_padded_embed(const std::string & gguf_path, const std::string & embed_path, int64_t offset, int64_t & out_len) {
    std::ifstream src(gguf_path, std::ios::binary);
    if (!src) {
        return false;
    }
    src.seekg(0, std::ios::end);
    const std::streamoff sz = src.tellg();
    if (sz <= 0) {
        return false;
    }
    src.seekg(0, std::ios::beg);
    out_len = static_cast<int64_t>(sz);

    std::ofstream dst(embed_path, std::ios::binary | std::ios::trunc);
    if (!dst) {
        return false;
    }
    std::vector<char> pad(static_cast<size_t>(offset), 0x42);
    dst.write(pad.data(), static_cast<std::streamsize>(pad.size()));
    std::vector<char> buf(1u << 20);
    int64_t rem = out_len;
    while (rem > 0) {
        const size_t chunk = static_cast<size_t>(std::min<int64_t>(rem, static_cast<int64_t>(buf.size())));
        src.read(buf.data(), static_cast<std::streamsize>(chunk));
        if (!src) {
            return false;
        }
        dst.write(buf.data(), static_cast<std::streamsize>(chunk));
        rem -= static_cast<int64_t>(chunk);
    }
    std::vector<char> tail(4096, 0x24);
    dst.write(tail.data(), static_cast<std::streamsize>(tail.size()));
    return dst.good();
}

double kl_divergence(const std::vector<float> & ref_logits, const std::vector<float> & got_logits) {
    float max_r = -std::numeric_limits<float>::infinity();
    float max_g = -std::numeric_limits<float>::infinity();
    for (size_t i = 0; i < ref_logits.size(); ++i) {
        if (ref_logits[i] > max_r) max_r = ref_logits[i];
        if (got_logits[i] > max_g) max_g = got_logits[i];
    }
    double sum_r = 0.0;
    double sum_g = 0.0;
    for (size_t i = 0; i < ref_logits.size(); ++i) {
        sum_r += std::exp(static_cast<double>(ref_logits[i] - max_r));
        sum_g += std::exp(static_cast<double>(got_logits[i] - max_g));
    }
    const double log_zr = static_cast<double>(max_r) + std::log(sum_r);
    const double log_zg = static_cast<double>(max_g) + std::log(sum_g);
    double kl = 0.0;
    for (size_t i = 0; i < ref_logits.size(); ++i) {
        const double log_p = static_cast<double>(ref_logits[i]) - log_zr;
        const double log_q = static_cast<double>(got_logits[i]) - log_zg;
        const double p = std::exp(log_p);
        if (p > 0.0) {
            kl += p * (log_p - log_q);
        }
    }
    return std::max(0.0, kl);
}

struct cancel_after_calls {
    int remaining = 0;
};

int cancel_cb(void * data) {
    auto * c = static_cast<cancel_after_calls *>(data);
    if (c->remaining <= 0) {
        return 1;
    }
    --c->remaining;
    return 0;
}

} // namespace

int main(int argc, char ** argv) {
    std::string gguf_path;
    std::string ref_path;
    std::string work_dir;
    std::string precision = "f16";
    int32_t n_threads = 4;

    for (int i = 1; i < argc; ++i) {
        const std::string arg = argv[i];
        if (arg == "--gguf" && i + 1 < argc) {
            gguf_path = argv[++i];
        } else if (arg == "--ref" && i + 1 < argc) {
            ref_path = argv[++i];
        } else if (arg == "--work-dir" && i + 1 < argc) {
            work_dir = argv[++i];
        } else if (arg == "--precision" && i + 1 < argc) {
            precision = argv[++i];
        } else if (arg == "--threads" && i + 1 < argc) {
            n_threads = std::max(1, std::atoi(argv[++i]));
        } else {
            std::fprintf(stderr, "unknown argument: %s\n", arg.c_str());
            return 2;
        }
    }
    if (gguf_path.empty() || ref_path.empty() || work_dir.empty()) {
        std::fprintf(stderr, "usage: test_whisper --gguf FILE --ref FILE --work-dir DIR [--precision f32|f16] [--threads N]\n");
        return 2;
    }

    std::ifstream ref(ref_path, std::ios::binary);
    char magic[8] = {};
    uint32_t n_cases = 0;
    uint32_t vocab_size = 0;
    if (!read_exact(ref, magic, 8) || std::memcmp(magic, "PWSP1\0\0\0", 8) != 0 ||
        !read_exact(ref, &n_cases, 4) || !read_exact(ref, &vocab_size, 4) || n_cases == 0) {
        std::printf("FAIL  corrupt Whisper reference file\n");
        return 1;
    }

    int failures = 0;
    char err[256] = {};

    // 1. Embedded 16 KiB-aligned open_fd + truncation refusal.
    const std::string embed_path = work_dir + "/whisper-embed-" + precision + ".bin";
    int64_t gguf_len = 0;
    if (!write_padded_embed(gguf_path, embed_path, 16384, gguf_len)) {
        std::printf("FAIL  could not write padded Whisper GGUF file\n");
        return 1;
    }
    const int fd = ::open(embed_path.c_str(), O_RDONLY);
    if (fd < 0) {
        std::printf("FAIL  could not open padded Whisper GGUF file\n");
        return 1;
    }

    pp_whisper * bad_w = nullptr;
    if (pp_whisper_open_fd(fd, 16384, gguf_len - 64, &bad_w, err, sizeof(err)) == PP_SPEECH_OK || bad_w != nullptr) {
        std::printf("FAIL  truncated embedded Whisper GGUF was accepted\n");
        pp_whisper_close(bad_w);
        ++failures;
    } else {
        std::printf("ok    truncated embedded Whisper GGUF refused (%s)\n", err);
    }

    pp_whisper * whisper = nullptr;
    if (pp_whisper_open_fd(fd, 16384, gguf_len, &whisper, err, sizeof(err)) != PP_SPEECH_OK || whisper == nullptr) {
        std::printf("FAIL  pp_whisper_open_fd failed: %s\n", err);
        ::close(fd);
        return 1;
    }
    ::close(fd);
    ::unlink(embed_path.c_str());

    if (static_cast<uint32_t>(pp_whisper_vocab_size(whisper)) != vocab_size) {
        std::printf("FAIL  vocab_size mismatch (%d vs %u)\n", pp_whisper_vocab_size(whisper), vocab_size);
        pp_whisper_close(whisper);
        return 1;
    }

    // 2. Silence non-hallucination & bounds checks + pp_speech_wipe verification.
    {
        std::vector<float> silence(16000, 0.0f);
        char text[256] = "dirty";
        size_t text_len = 99;
        const int32_t rc = pp_whisper_transcribe(
            whisper, silence.data(), static_cast<int32_t>(silence.size()), n_threads,
            nullptr, nullptr, text, sizeof(text), &text_len, nullptr, err, sizeof(err));
        const bool ok_sil = (rc == PP_SPEECH_OK && text_len == 0 && text[0] == '\0');
        std::printf("%s  pure silence produces empty transcript without hallucination\n", ok_sil ? "ok  " : "FAIL");
        if (!ok_sil) {
            ++failures;
        }

        const int32_t over_rc = pp_whisper_transcribe(
            whisper, silence.data(), PP_SPEECH_WHISPER_MAX_PCM + 1, n_threads,
            nullptr, nullptr, text, sizeof(text), &text_len, nullptr, err, sizeof(err));
        if (over_rc != PP_SPEECH_ERR_INVALID_ARG) {
            std::printf("FAIL  oversized PCM buffer was not rejected\n");
            ++failures;
        }

        std::vector<uint8_t> canary(4096, 0xA7);
        pp_speech_wipe(canary.data(), canary.size());
        bool wiped = true;
        for (uint8_t b : canary) {
            if (b != 0) {
                wiped = false;
                break;
            }
        }
        std::printf("%s  pp_speech_wipe zeroes sensitive buffers\n", wiped ? "ok  " : "FAIL");
        if (!wiped) {
            ++failures;
        }
    }

    // 3. Reference comparisons against Hugging Face PyTorch WhisperForConditionalGeneration.
    const float max_logit_limit = (precision == "f32") ? 1.5e-2f : 0.25f;
    const double max_kl_limit   = (precision == "f32") ? 1e-6    : 2e-3;
    std::vector<float> first_case_pcm;

    for (uint32_t c = 0; c < n_cases; ++c) {
        uint32_t label_len = 0, is_spoken = 0, n_pcm = 0, n_tok = 0, text_len_ref = 0;
        if (!read_exact(ref, &label_len, 4) || !read_exact(ref, &is_spoken, 4) ||
            !read_exact(ref, &n_pcm, 4) || !read_exact(ref, &n_tok, 4) || !read_exact(ref, &text_len_ref, 4)) {
            std::printf("FAIL  truncated case header in Whisper reference\n");
            pp_whisper_close(whisper);
            return 1;
        }
        std::string label(label_len, '\0');
        std::vector<float> pcm(n_pcm);
        std::vector<float> ref_logits(vocab_size);
        std::vector<int32_t> ref_tokens(n_tok);
        std::string ref_text(text_len_ref, '\0');

        if (!read_exact(ref, &label[0], label_len) ||
            !read_exact(ref, pcm.data(), pcm.size() * sizeof(float)) ||
            !read_exact(ref, ref_logits.data(), ref_logits.size() * sizeof(float)) ||
            !read_exact(ref, ref_tokens.data(), ref_tokens.size() * sizeof(int32_t)) ||
            !read_exact(ref, &ref_text[0], text_len_ref)) {
            std::printf("FAIL  truncated case payload in Whisper reference\n");
            pp_whisper_close(whisper);
            return 1;
        }
        if (first_case_pcm.empty()) {
            first_case_pcm = pcm;
        }

        std::vector<float> got_logits(vocab_size, 0.0f);
        std::vector<int32_t> got_tokens(256, 0);
        pp_whisper_result diag{};
        diag.token_ids = got_tokens.data();
        diag.token_cap = got_tokens.size();
        diag.first_step_logits = got_logits.data();
        diag.logits_cap = got_logits.size();

        char out_text[PP_SPEECH_WHISPER_MAX_TEXT] = {};
        size_t out_len = 0;
        const int32_t rc = pp_whisper_transcribe(
            whisper, pcm.data(), static_cast<int32_t>(pcm.size()), n_threads,
            nullptr, nullptr, out_text, sizeof(out_text), &out_len, &diag, err, sizeof(err));
        if (rc != PP_SPEECH_OK) {
            std::printf("FAIL  case %s transcription failed: %s\n", label.c_str(), err);
            ++failures;
            continue;
        }

        float max_dlogit = 0.0f;
        for (size_t i = 0; i < vocab_size; ++i) {
            max_dlogit = std::max(max_dlogit, std::fabs(got_logits[i] - ref_logits[i]));
        }
        const double kl = kl_divergence(ref_logits, got_logits);
        got_tokens.resize(std::min(diag.n_tokens, got_tokens.size()));
        const std::string got_str(out_text, out_len);

        const bool logit_ok = (max_dlogit <= max_logit_limit) && (kl <= max_kl_limit);
        std::printf("%s  [%s/%s] first-step 51,864 logits: max |dlogit| %.4g (limit %.4g), KL %.3g (limit %.3g)\n",
                    logit_ok ? "ok  " : "FAIL", precision.c_str(), label.c_str(),
                    max_dlogit, max_logit_limit, kl, max_kl_limit);
        if (!logit_ok) {
            ++failures;
        }

        if (precision == "f32" || is_spoken != 0) {
            const bool same_text = (got_str == ref_text) && (got_tokens == ref_tokens);
            std::printf("%s  [%s/%s] greedy transcript matches PyTorch (%zu tokens: \"%s\")\n",
                        same_text ? "ok  " : "FAIL", precision.c_str(), label.c_str(),
                        got_tokens.size(), got_str.c_str());
            if (!same_text) {
                std::printf("      expected: \"%s\"\n", ref_text.c_str());
                ++failures;
            }
        }
    }

    // 4. Mid-encoder cancellation check.
    if (!first_case_pcm.empty()) {
        cancel_after_calls gate{2}; // cancels after 2 encoder layers
        char out_text[256] = "dirty";
        size_t out_len = 77;
        const int32_t rc = pp_whisper_transcribe(
            whisper, first_case_pcm.data(), static_cast<int32_t>(first_case_pcm.size()), n_threads,
            &cancel_cb, &gate, out_text, sizeof(out_text), &out_len, nullptr, err, sizeof(err));
        const bool cancel_ok = (rc == PP_SPEECH_ERR_CANCELLED && out_len == 0 && out_text[0] == '\0');
        std::printf("%s  cancellation mid-transcription stops cleanly with PP_SPEECH_ERR_CANCELLED\n",
                    cancel_ok ? "ok  " : "FAIL");
        if (!cancel_ok) {
            ++failures;
        }
    }

    pp_whisper_close(whisper);
    std::printf("%s\n", failures == 0 ? "PASSED" : "FAILED");
    return failures == 0 ? 0 : 1;
}
