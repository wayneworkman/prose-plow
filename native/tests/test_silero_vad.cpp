#include "proseplow_speech.h"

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
    in.read(static_cast<char *>(dst), static_cast<std::streamsize>(n));
    return in.good() && static_cast<size_t>(in.gcount()) == n;
}

bool write_padded_embed(const std::string & gguf_path, const std::string & embed_path, int64_t offset, int64_t & out_len) {
    std::ifstream src(gguf_path, std::ios::binary);
    if (!src) {
        return false;
    }
    std::vector<char> payload((std::istreambuf_iterator<char>(src)), std::istreambuf_iterator<char>());
    if (payload.empty()) {
        return false;
    }
    out_len = static_cast<int64_t>(payload.size());

    std::ofstream dst(embed_path, std::ios::binary | std::ios::trunc);
    if (!dst) {
        return false;
    }
    std::vector<char> head(static_cast<size_t>(offset), 0x5A);
    std::vector<char> tail(4096, 0x3C);
    dst.write(head.data(), static_cast<std::streamsize>(head.size()));
    dst.write(payload.data(), static_cast<std::streamsize>(payload.size()));
    dst.write(tail.data(), static_cast<std::streamsize>(tail.size()));
    return dst.good();
}

} // namespace

int main(int argc, char ** argv) {
    std::string gguf_path;
    std::string ref_path;
    std::string work_dir;
    std::string precision = "f16";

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
        } else {
            std::fprintf(stderr, "unknown argument: %s\n", arg.c_str());
            return 2;
        }
    }
    if (gguf_path.empty() || ref_path.empty() || work_dir.empty()) {
        std::fprintf(stderr, "usage: test_silero_vad --gguf FILE --ref FILE --work-dir DIR [--precision f32|f16]\n");
        return 2;
    }

    std::ifstream ref(ref_path, std::ios::binary);
    char magic[8] = {};
    uint32_t n_frames = 0;
    uint32_t has_spoken = 0;
    if (!read_exact(ref, magic, 8) || std::memcmp(magic, "PVAD1\0\0\0", 8) != 0 ||
        !read_exact(ref, &n_frames, 4) || !read_exact(ref, &has_spoken, 4) || n_frames < 20) {
        std::printf("FAIL  corrupt Silero VAD reference file\n");
        return 1;
    }
    std::vector<float> waveform(static_cast<size_t>(n_frames) * PP_SPEECH_VAD_WINDOW);
    std::vector<float> ref_probs(n_frames);
    if (!read_exact(ref, waveform.data(), waveform.size() * sizeof(float)) ||
        !read_exact(ref, ref_probs.data(), ref_probs.size() * sizeof(float))) {
        std::printf("FAIL  truncated Silero VAD reference vectors\n");
        return 1;
    }

    int failures = 0;
    char err[256] = {};

    // 1. Embedded 16 KiB-aligned open_fd + truncation refusal.
    const std::string embed_path = work_dir + "/silero-embed-" + precision + ".bin";
    int64_t gguf_len = 0;
    if (!write_padded_embed(gguf_path, embed_path, 16384, gguf_len)) {
        std::printf("FAIL  could not create padded embedded VAD test file\n");
        return 1;
    }
    const int fd = ::open(embed_path.c_str(), O_RDONLY);
    if (fd < 0) {
        std::printf("FAIL  could not open embedded VAD test file\n");
        return 1;
    }

    pp_vad * bad_vad = nullptr;
    const int32_t trunc_rc = pp_vad_open_fd(fd, 16384, gguf_len - 16, &bad_vad, err, sizeof(err));
    if (trunc_rc == PP_SPEECH_OK || bad_vad != nullptr) {
        std::printf("FAIL  truncated GGUF slice was accepted by pp_vad_open_fd\n");
        pp_vad_close(bad_vad);
        ++failures;
    } else {
        std::printf("ok    truncated embedded GGUF slice refused (%s)\n", err);
    }

    pp_vad * vad = nullptr;
    if (pp_vad_open_fd(fd, 16384, gguf_len, &vad, err, sizeof(err)) != PP_SPEECH_OK || vad == nullptr) {
        std::printf("FAIL  pp_vad_open_fd failed on valid 16 KiB-aligned slice: %s\n", err);
        ::close(fd);
        return 1;
    }
    ::close(fd);
    ::unlink(embed_path.c_str());

    // 2. Frame-by-frame probability comparison against the ONNX float32 reference.
    const float tol = (precision == "f32") ? 2e-5f : 2.5e-3f;
    float max_diff = 0.0f;
    float max_silence_prob = 0.0f;
    float max_active_prob = 0.0f;
    std::vector<float> run1(n_frames);

    for (uint32_t i = 0; i < n_frames; ++i) {
        float prob = -1.0f;
        if (pp_vad_process(vad, waveform.data() + static_cast<size_t>(i) * PP_SPEECH_VAD_WINDOW, &prob, err, sizeof(err)) != PP_SPEECH_OK) {
            std::printf("FAIL  pp_vad_process failed at frame %u: %s\n", i, err);
            pp_vad_close(vad);
            return 1;
        }
        run1[i] = prob;
        const float diff = std::fabs(prob - ref_probs[i]);
        if (diff > max_diff) {
            max_diff = diff;
        }
        if (i < 10) {
            if (prob > max_silence_prob) {
                max_silence_prob = prob;
            }
        }
        if (prob > max_active_prob) {
            max_active_prob = prob;
        }
    }

    const bool acc_ok = max_diff <= tol;
    std::printf("%s  %s vs ONNX reference across %u frames: max |dprob| %.3g (limit %.3g)\n",
                acc_ok ? "ok  " : "FAIL", precision.c_str(), n_frames, max_diff, tol);
    if (!acc_ok) {
        ++failures;
    }

    const bool silence_ok = max_silence_prob < 0.05f;
    std::printf("%s  leading silence probability ceiling %.4f (< 0.05)\n",
                silence_ok ? "ok  " : "FAIL", max_silence_prob);
    if (!silence_ok) {
        ++failures;
    }

    if (has_spoken != 0) {
        const bool speech_ok = max_active_prob > 0.85f;
        std::printf("%s  spoken speech probability peak %.4f (> 0.85)\n",
                    speech_ok ? "ok  " : "FAIL", max_active_prob);
        if (!speech_ok) {
            ++failures;
        }
    }

    // 3. Reset must wipe recurrent state, and non-finite PCM frames (NaN/Inf) must be rejected
    //    with PP_SPEECH_ERR_INVALID_ARG without poisoning context or LSTM state.
    pp_vad_reset(vad);
    float reset_drift = 0.0f;
    bool non_finite_ok = true;
    for (uint32_t i = 0; i < n_frames; ++i) {
        if (i == n_frames / 2) {
            std::vector<float> bad_frame(PP_SPEECH_VAD_WINDOW, 0.0f);
            float bad_prob = 0.5f;
            bad_frame[17] = std::numeric_limits<float>::quiet_NaN();
            if (pp_vad_process(vad, bad_frame.data(), &bad_prob, err, sizeof(err)) != PP_SPEECH_ERR_INVALID_ARG) {
                non_finite_ok = false;
            }
            bad_frame[17] = std::numeric_limits<float>::infinity();
            if (pp_vad_process(vad, bad_frame.data(), &bad_prob, err, sizeof(err)) != PP_SPEECH_ERR_INVALID_ARG) {
                non_finite_ok = false;
            }
        }
        float prob = -1.0f;
        if (pp_vad_process(vad, waveform.data() + static_cast<size_t>(i) * PP_SPEECH_VAD_WINDOW, &prob, err, sizeof(err)) != PP_SPEECH_OK) {
            ++failures;
            break;
        }
        reset_drift = std::max(reset_drift, std::fabs(prob - run1[i]));
    }
    std::printf("%s  NaN/Inf PCM frames rejected without mutating recurrent state\n",
                non_finite_ok ? "ok  " : "FAIL");
    if (!non_finite_ok) {
        ++failures;
    }
    const bool reset_ok = reset_drift == 0.0f;
    std::printf("%s  pp_vad_reset reproduces frame sequence bit for bit (drift %.3g)\n",
                reset_ok ? "ok  " : "FAIL", reset_drift);
    if (!reset_ok) {
        ++failures;
    }

    pp_vad_close(vad);
    std::printf("%s\n", failures == 0 ? "PASSED" : "FAILED");
    return failures == 0 ? 0 : 1;
}
