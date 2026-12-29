#include "proseplow_speech.h"

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fstream>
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

struct vec_metrics {
    double max_abs = 0.0;
    double mae     = 0.0;
    double corr    = 0.0;
    double snr_db  = 0.0;
};

vec_metrics compare_vectors(const float * ref, const float * got, size_t n) {
    vec_metrics m;
    if (n == 0) {
        return m;
    }
    double sum_abs   = 0.0;
    double sum_ref   = 0.0;
    double sum_got   = 0.0;
    double sig_pow   = 0.0;
    double err_pow   = 0.0;
    for (size_t i = 0; i < n; ++i) {
        const double r = static_cast<double>(ref[i]);
        const double g = static_cast<double>(got[i]);
        const double d = std::fabs(r - g);
        if (d > m.max_abs) m.max_abs = d;
        sum_abs += d;
        sum_ref += r;
        sum_got += g;
        sig_pow += r * r;
        err_pow += (r - g) * (r - g);
    }
    m.mae = sum_abs / static_cast<double>(n);
    const double mean_r = sum_ref / static_cast<double>(n);
    const double mean_g = sum_got / static_cast<double>(n);
    double cov = 0.0, vr = 0.0, vg = 0.0;
    for (size_t i = 0; i < n; ++i) {
        const double dr = static_cast<double>(ref[i]) - mean_r;
        const double dg = static_cast<double>(got[i]) - mean_g;
        cov += dr * dg;
        vr  += dr * dr;
        vg  += dg * dg;
    }
    m.corr   = (vr > 0.0 && vg > 0.0) ? (cov / std::sqrt(vr * vg)) : 1.0;
    m.snr_db = (err_pow > 1e-30) ? (10.0 * std::log10(std::max(sig_pow, 1e-30) / err_pow)) : 120.0;
    return m;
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
        std::fprintf(stderr, "usage: test_kokoro_tts --gguf FILE --ref FILE --work-dir DIR [--precision f32|f16] [--threads N]\n");
        return 2;
    }

    const bool is_f32 = (precision == "f32");

    std::ifstream ref_in(ref_path, std::ios::binary);
    char magic[8] = {};
    uint32_t n_cases = 0;
    uint32_t n_token = 0;
    uint64_t seed    = 0;
    if (!read_exact(ref_in, magic, 8) || std::memcmp(magic, "PKOK1\0\0\0", 8) != 0 ||
        !read_exact(ref_in, &n_cases, sizeof(n_cases)) ||
        !read_exact(ref_in, &n_token, sizeof(n_token)) ||
        !read_exact(ref_in, &seed, sizeof(seed)) ||
        n_cases == 0 || n_token != 178) {
        std::fprintf(stderr, "FAIL  invalid Kokoro reference header\n");
        return 1;
    }

    // 1. Embedded 16 KiB-aligned open_fd + truncated GGUF slice refusal.
    const std::string embed_path = work_dir + "/embedded_kokoro.apk.bin";
    int64_t slice_len = 0;
    constexpr int64_t k_offset = 16384;
    if (!write_padded_embed(gguf_path, embed_path, k_offset, slice_len)) {
        std::fprintf(stderr, "FAIL  could not create embedded Kokoro container\n");
        return 1;
    }
    const int fd = ::open(embed_path.c_str(), O_RDONLY | O_CLOEXEC);
    if (fd < 0) {
        std::fprintf(stderr, "FAIL  could not open embedded Kokoro container\n");
        return 1;
    }

    pp_tts * bad_tts = nullptr;
    char err[256] = {};
    if (pp_tts_open_fd(fd, k_offset, slice_len - 64, &bad_tts, err, sizeof(err)) == PP_SPEECH_OK || bad_tts != nullptr) {
        std::fprintf(stderr, "FAIL  truncated Kokoro GGUF slice was not rejected\n");
        ::close(fd);
        return 1;
    }

    pp_tts * tts = nullptr;
    if (pp_tts_open_fd(fd, k_offset, slice_len, &tts, err, sizeof(err)) != PP_SPEECH_OK || tts == nullptr) {
        std::fprintf(stderr, "FAIL  pp_tts_open_fd failed: %s\n", err);
        ::close(fd);
        return 1;
    }
    ::close(fd);
    ::unlink(embed_path.c_str());
    std::printf("ok    embedded 16 KiB-aligned open_fd + truncated GGUF rejection\n");

    int failures = 0;

    // 2. Reference validation on every utterance case.
    for (uint32_t c = 0; c < n_cases; ++c) {
        uint32_t label_len = 0, n_ids = 0, n_dur = 0, n_f0 = 0, n_aud = 0;
        if (!read_exact(ref_in, &label_len, 4) || !read_exact(ref_in, &n_ids, 4) ||
            !read_exact(ref_in, &n_dur, 4) || !read_exact(ref_in, &n_f0, 4) || !read_exact(ref_in, &n_aud, 4)) {
            std::fprintf(stderr, "FAIL  truncated Kokoro case header\n");
            pp_tts_close(tts);
            return 1;
        }
        std::string label(label_len, '\0');
        std::vector<int32_t> ids(n_ids);
        std::vector<int32_t> ref_dur(n_dur);
        std::vector<float>   ref_f0(n_f0);
        std::vector<float>   ref_n(n_f0);
        std::vector<float>   ref_aud(n_aud);
        if (!read_exact(ref_in, &label[0], label_len) ||
            !read_exact(ref_in, ids.data(), n_ids * sizeof(int32_t)) ||
            !read_exact(ref_in, ref_dur.data(), n_dur * sizeof(int32_t)) ||
            !read_exact(ref_in, ref_f0.data(), n_f0 * sizeof(float)) ||
            !read_exact(ref_in, ref_n.data(), n_f0 * sizeof(float)) ||
            !read_exact(ref_in, ref_aud.data(), n_aud * sizeof(float))) {
            std::fprintf(stderr, "FAIL  truncated Kokoro case payload\n");
            pp_tts_close(tts);
            return 1;
        }

        std::vector<int32_t> got_dur(n_dur, 0);
        std::vector<float>   got_f0(n_f0 + 64, 0.0f);
        std::vector<float>   got_n(n_f0 + 64, 0.0f);
        pp_tts_result diag{};
        diag.pred_dur     = got_dur.data();
        diag.pred_dur_cap = got_dur.size();
        diag.f0_pred      = got_f0.data();
        diag.f0_cap       = got_f0.size();
        diag.n_pred       = got_n.data();
        diag.n_cap        = got_n.size();
        diag.prng_seed    = seed;

        pp_tts_pcm pcm{nullptr, 0};
        const int32_t rc = pp_tts_synthesize_ids(
            tts, ids.data(), ids.size(), 1.0f, n_threads,
            nullptr, nullptr, &pcm, &diag, err, sizeof(err));
        if (rc != PP_SPEECH_OK || pcm.samples == nullptr || pcm.n_samples == 0) {
            std::fprintf(stderr, "FAIL  [%s] pp_tts_synthesize_ids failed (%d): %s\n", label.c_str(), rc, err);
            ++failures;
            continue;
        }

        int32_t max_dur_diff = 0;
        size_t  dur_exact    = 0;
        for (size_t i = 0; i < n_dur; ++i) {
            const int32_t d = std::abs(ref_dur[i] - got_dur[i]);
            if (d == 0) ++dur_exact;
            if (d > max_dur_diff) max_dur_diff = d;
        }

        const bool same_len = (pcm.n_samples == ref_aud.size() && diag.n_f0 == ref_f0.size());
        const size_t cmp_f0  = std::min<size_t>(diag.n_f0, ref_f0.size());
        const size_t cmp_aud = std::min<size_t>(pcm.n_samples, ref_aud.size());
        const vec_metrics f0_m  = compare_vectors(ref_f0.data(),  got_f0.data(), cmp_f0);
        const vec_metrics n_m   = compare_vectors(ref_n.data(),   got_n.data(),  cmp_f0);
        const vec_metrics aud_m = compare_vectors(ref_aud.data(), pcm.samples,   cmp_aud);

        const int32_t dur_lim   = is_f32 ? 0 : 1;
        const double  f0_corr_l = is_f32 ? 0.99999 : 0.999;
        const double  n_corr_l  = is_f32 ? 0.99999 : 0.999;
        const double  aud_snr_l = is_f32 ? 50.0    : (same_len ? 27.0 : 0.0);
        const double  aud_cor_l = is_f32 ? 0.99999 : (same_len ? 0.999 : 0.0);

        const bool pass =
            max_dur_diff <= dur_lim &&
            (!is_f32 || same_len) &&
            f0_m.corr >= f0_corr_l &&
            n_m.corr >= n_corr_l &&
            (!same_len || (aud_m.snr_db >= aud_snr_l && aud_m.corr >= aud_cor_l));

        std::printf("%s  [%s %s] dur_exact=%zu/%u (max_diff=%d), F0 corr=%.6f mae=%.4f, N corr=%.6f mae=%.4f, "
                    "audio(%zu) corr=%.6f snr=%.2f dB max_diff=%.5f\n",
                    pass ? "ok  " : "FAIL",
                    label.c_str(), precision.c_str(),
                    dur_exact, n_dur, max_dur_diff,
                    f0_m.corr, f0_m.mae,
                    n_m.corr, n_m.mae,
                    pcm.n_samples, aud_m.corr, aud_m.snr_db, aud_m.max_abs);
        if (!pass) {
            ++failures;
        }
        pp_tts_pcm_free(&pcm);
    }

    // 3. English G2P + prose synthesis (lexicon, homographs, acronyms, numbers, morphology, OOV fallback, long chunking).
    {
        const std::string rich_prose =
            "In 2026, Dr. Alice read the 1st report on CPU and API latency in the US for $19.95. "
            "Now she will read live audio benchmarks while proseplowing unbelievably fast gizmotronics!";
        pp_tts_pcm pcm{nullptr, 0};
        const int32_t rc = pp_tts_synthesize(
            tts, rich_prose.data(), rich_prose.size(), 1.0f, n_threads,
            nullptr, nullptr, &pcm, err, sizeof(err));
        double rms = 0.0;
        float peak = 0.0f;
        bool finite_ok = true;
        for (size_t i = 0; i < pcm.n_samples; ++i) {
            if (!std::isfinite(pcm.samples[i])) {
                finite_ok = false;
                break;
            }
            const float a = std::fabs(pcm.samples[i]);
            if (a > peak) peak = a;
            rms += static_cast<double>(pcm.samples[i]) * static_cast<double>(pcm.samples[i]);
        }
        if (pcm.n_samples > 0) {
            rms = std::sqrt(rms / static_cast<double>(pcm.n_samples));
        }
        const bool g2p_ok = (rc == PP_SPEECH_OK && finite_ok && pcm.n_samples > 3 * PP_SPEECH_TTS_SAMPLE_RATE &&
                             rms > 0.01 && peak > 0.05f && peak < 2.0f);
        std::printf("%s  English G2P + synthesis (%zu samples = %.2f s at 24 kHz, rms=%.4f, peak=%.4f)\n",
                    g2p_ok ? "ok  " : "FAIL",
                    pcm.n_samples, static_cast<double>(pcm.n_samples) / 24000.0, rms, peak);
        if (!g2p_ok) ++failures;
        pp_tts_pcm_free(&pcm);
    }

    // 4. Long-paragraph phoneme chunking bound (every chunk strictly <= 500 phonemes) + empty/bounds rejection.
    {
        std::string long_text;
        for (int k = 0; k < 25; ++k) {
            long_text += "Every assistant reply is cleaned, segmented and synthesized entirely offline on the phone without network access. ";
        }
        std::vector<int32_t> ids(16384, 0);
        std::vector<int32_t> ends(256, 0);
        size_t n_chunks = 0;
        int32_t rc = pp_tts_phonemize(
            tts, long_text.data(), long_text.size(), 500,
            ids.data(), ids.size(), ends.data(), ends.size(), &n_chunks, err, sizeof(err));
        bool bounds_ok = (rc == PP_SPEECH_OK && n_chunks >= 4);
        int32_t prev = 0;
        for (size_t c = 0; c < n_chunks && bounds_ok; ++c) {
            const int32_t len = ends[c] - prev;
            if (len <= 0 || len > 500) {
                bounds_ok = false;
            }
            prev = ends[c];
        }

        // Empty / punctuation-only input returns PP_SPEECH_OK with 0 samples.
        pp_tts_pcm empty_pcm{nullptr, 0};
        const char * punct_only = "   ... --- !!!   ";
        if (pp_tts_synthesize(tts, punct_only, std::strlen(punct_only), 1.0f, n_threads,
                              nullptr, nullptr, &empty_pcm, err, sizeof(err)) != PP_SPEECH_OK ||
            empty_pcm.n_samples != 0 || empty_pcm.samples != nullptr) {
            bounds_ok = false;
        }

        // Oversized (> 510) or out-of-range phoneme IDs must be rejected cleanly with PP_SPEECH_ERR_INVALID_ARG.
        std::vector<int32_t> too_long(511, 16);
        if (pp_tts_synthesize_ids(tts, too_long.data(), too_long.size(), 1.0f, n_threads,
                                  nullptr, nullptr, &empty_pcm, nullptr, err, sizeof(err)) != PP_SPEECH_ERR_INVALID_ARG) {
            bounds_ok = false;
        }
        int32_t bad_id = 999;
        if (pp_tts_synthesize_ids(tts, &bad_id, 1, 1.0f, n_threads,
                                  nullptr, nullptr, &empty_pcm, nullptr, err, sizeof(err)) != PP_SPEECH_ERR_INVALID_ARG) {
            bounds_ok = false;
        }

        // Maximum-window synthesis at n_phonemes = 510 (T = 512) at normal speed (1.0) and slow speed (0.25).
        std::vector<int32_t> max_ids(PP_SPEECH_TTS_MAX_PHONEMES);
        const int32_t sample_cycle[8] = {50, 83, 54, 156, 57, 135, 16, 4}; // valid Kokoro phoneme/space/punct IDs
        for (size_t i = 0; i < max_ids.size(); ++i) {
            max_ids[i] = sample_cycle[i & 7u];
        }
        for (float spd : {1.0f, 0.25f}) {
            pp_tts_pcm max_pcm{nullptr, 0};
            const int32_t mrc = pp_tts_synthesize_ids(
                tts, max_ids.data(), max_ids.size(), spd, n_threads,
                nullptr, nullptr, &max_pcm, nullptr, err, sizeof(err));
            if (mrc != PP_SPEECH_OK || max_pcm.samples == nullptr ||
                max_pcm.n_samples == 0 || max_pcm.n_samples > PP_SPEECH_TTS_MAX_PCM) {
                std::fprintf(stderr, "FAIL  510-phoneme synthesis failed at speed=%.2f (%d): %s\n", spd, mrc, err);
                bounds_ok = false;
            } else {
                for (size_t i = 0; i < max_pcm.n_samples; ++i) {
                    if (!std::isfinite(max_pcm.samples[i])) {
                        bounds_ok = false;
                        break;
                    }
                }
            }
            pp_tts_pcm_free(&max_pcm);
        }

        std::printf("%s  <=500-phoneme chunking (%zu chunks), 510-phoneme max-window synthesis, empty-text handling and bounds validation\n",
                    bounds_ok ? "ok  " : "FAIL", n_chunks);
        if (!bounds_ok) ++failures;
    }

    // 5. Mid-synthesis cancellation + pp_speech_wipe verification.
    {
        const char * sentence = "Cancellation during synthesis stops ggml evaluation promptly and wipes partial buffers.";
        cancel_after_calls cstate{2};
        pp_tts_pcm cancel_pcm{nullptr, 0};
        const int32_t rc = pp_tts_synthesize(
            tts, sentence, std::strlen(sentence), 1.0f, n_threads,
            &cancel_cb, &cstate, &cancel_pcm, err, sizeof(err));
        bool wipe_ok = (rc == PP_SPEECH_ERR_CANCELLED && cancel_pcm.samples == nullptr && cancel_pcm.n_samples == 0);

        float secret[64];
        for (int i = 0; i < 64; ++i) secret[i] = 0.75f + static_cast<float>(i);
        pp_speech_wipe(secret, sizeof(secret));
        for (int i = 0; i < 64; ++i) {
            if (secret[i] != 0.0f) wipe_ok = false;
        }
        std::printf("%s  mid-synthesis cancellation (PP_SPEECH_ERR_CANCELLED) and pp_speech_wipe zeroing\n",
                    wipe_ok ? "ok  " : "FAIL");
        if (!wipe_ok) ++failures;
    }

    pp_tts_close(tts);
    std::printf("%s\n", failures == 0 ? "PASSED" : "FAILED");
    return failures == 0 ? 0 : 1;
}
