#include "proseplow_speech.h"
#include "gguf_loader.h"

#include <algorithm>
#include <cctype>
#include <chrono>
#include <cmath>
#include <cstdlib>
#include <cstring>
#include <limits>
#include <memory>
#include <new>
#include <string>
#include <unordered_map>
#include <vector>

namespace {

constexpr double   k_two_pi          = 6.28318530717958647692;
constexpr uint64_t k_default_seed    = 0x4B4F4B4F524F3832ULL;
constexpr size_t   k_ggml_arena_size = 64u * 1024u * 1024u; // 64 MiB bounded scratch arena per graph step
constexpr size_t   k_conv_tile       = 1024u;
constexpr size_t   k_ups_tile        = 512u;
constexpr size_t   k_max_frames      = PP_SPEECH_TTS_MAX_PCM / 600u; // 2,400 aligned frames (60 s at 24 kHz)

struct cancel_throttler {
    pp_speech_cancel_fn fn           = nullptr;
    void *              user_data    = nullptr;
    int64_t             last_poll_us = 0;
    bool                cancelled    = false;

    static int64_t now_us() {
        return std::chrono::duration_cast<std::chrono::microseconds>(
            std::chrono::steady_clock::now().time_since_epoch()).count();
    }

    bool poll_now() {
        if (cancelled) {
            return true;
        }
        if (fn != nullptr && fn(user_data) != 0) {
            cancelled = true;
        }
        last_poll_us = now_us();
        return cancelled;
    }

    static bool ggml_abort_cb(void * data) {
        auto * self = static_cast<cancel_throttler *>(data);
        if (self == nullptr || self->fn == nullptr) {
            return false;
        }
        if (self->cancelled) {
            return true;
        }
        const int64_t t = now_us();
        if (t - self->last_poll_us < 1000) {
            return false;
        }
        return self->poll_now();
    }
};

struct kokoro_prng {
    uint64_t state;

    explicit kokoro_prng(uint64_t seed)
        : state(seed != 0 ? seed : k_default_seed) {}

    uint64_t next_u64() {
        uint64_t z = (state += 0x9E3779B97F4A7C15ULL);
        z = (z ^ (z >> 30)) * 0xBF58476D1CE4E5B9ULL;
        z = (z ^ (z >> 27)) * 0x94D049BB133111EBULL;
        return z ^ (z >> 31);
    }

    double next_uniform_open() {
        return (static_cast<double>(next_u64() >> 11) + 0.5) * (1.0 / 9007199254740992.0);
    }

    void fill_randn(float * dst, size_t n) {
        size_t i = 0;
        while (i < n) {
            const double u1 = next_uniform_open();
            const double u2 = next_uniform_open();
            const double r  = std::sqrt(-2.0 * std::log(u1));
            const double th = k_two_pi * u2;
            dst[i++] = static_cast<float>(r * std::cos(th));
            if (i < n) {
                dst[i++] = static_cast<float>(r * std::sin(th));
            }
        }
    }
};

template <typename T>
struct wiped_vec {
    std::vector<T> v;

    ~wiped_vec() {
        clear_and_wipe();
    }

    void clear_and_wipe() {
        if (v.data() != nullptr && v.capacity() > 0) {
            pp_speech_wipe(v.data(), v.capacity() * sizeof(T));
        }
        std::vector<T>().swap(v);
    }
};

inline void wipe_string(std::string & s) {
    if (!s.empty()) {
        pp_speech_wipe(&s[0], s.size());
    }
    s.clear();
    std::string().swap(s);
}

struct page_release_guard {
    ~page_release_guard() {
        pp_speech::release_free_pages();
    }
};

inline float sigmoid_f32(float x) {
    if (x >= 0.0f) {
        const float z = std::exp(-x);
        return 1.0f / (1.0f + z);
    }
    const float z = std::exp(x);
    return z / (1.0f + z);
}

inline float gelu_new_f32(float x) {
    constexpr float k_c = 0.7978845608028654f; // sqrt(2 / pi)
    return 0.5f * x * (1.0f + std::tanh(k_c * (x + 0.044715f * x * x * x)));
}

inline float leaky_relu_f32(float x, float slope) {
    return x >= 0.0f ? x : slope * x;
}

struct bilstm_weights {
    ggml_tensor * w_ih_f = nullptr;
    ggml_tensor * w_hh_f = nullptr;
    ggml_tensor * b_ih_f = nullptr;
    ggml_tensor * b_hh_f = nullptr;
    ggml_tensor * w_ih_r = nullptr;
    ggml_tensor * w_hh_r = nullptr;
    ggml_tensor * b_ih_r = nullptr;
    ggml_tensor * b_hh_r = nullptr;
};

struct adain1d_weights {
    ggml_tensor * fc_w = nullptr;
    ggml_tensor * fc_b = nullptr;
};

struct adain_resblk1d_weights {
    int             dim_in   = 0;
    int             dim_out  = 0;
    bool            upsample = false;
    ggml_tensor *   conv1_w  = nullptr;
    ggml_tensor *   conv1_b  = nullptr;
    ggml_tensor *   conv2_w  = nullptr;
    ggml_tensor *   conv2_b  = nullptr;
    adain1d_weights norm1;
    adain1d_weights norm2;
    ggml_tensor *   conv1x1_w = nullptr; // non-null when dim_in != dim_out
    ggml_tensor *   pool_w    = nullptr; // non-null when upsample
    ggml_tensor *   pool_b    = nullptr;
};

struct istft_resblock_weights {
    int             channels    = 0;
    int             kernel_size = 0;
    ggml_tensor *   convs1_w[3] = {};
    ggml_tensor *   convs1_b[3] = {};
    ggml_tensor *   convs2_w[3] = {};
    ggml_tensor *   convs2_b[3] = {};
    adain1d_weights adain1[3];
    adain1d_weights adain2[3];
    ggml_tensor *   alpha1[3]   = {};
    ggml_tensor *   alpha2[3]   = {};
};

} // namespace

struct pp_tts {
    pp_speech::gguf_image image;

    uint32_t n_token       = 178;
    uint32_t max_phonemes  = 510;
    uint32_t context_len   = 512;
    uint32_t hidden_dim    = 512;
    uint32_t style_dim     = 128;
    uint32_t max_dur       = 50;
    float    bert_ln_eps   = 1e-12f;
    float    norm_eps      = 1e-5f;

    // Phoneme vocabulary mapping: Unicode codepoint <-> Kokoro token ID (1..177).
    std::unordered_map<uint32_t, int32_t> cp_to_id;
    uint32_t                              id_to_cp[256] = {};

    // Read-only mmap'd US-English lexicon tables.
    const int32_t * lex_offsets = nullptr;
    size_t          lex_count   = 0;
    const uint8_t * lex_blob    = nullptr;
    size_t          lex_blob_sz = 0;

    // Default voice style pack: (510, 256) float32.
    const float * voice_pack = nullptr;

    // CustomAlbert + bert_encoder
    ggml_tensor * bert_word_emb   = nullptr;
    ggml_tensor * bert_pos_emb    = nullptr;
    ggml_tensor * bert_type_emb   = nullptr;
    ggml_tensor * bert_emb_ln_w   = nullptr;
    ggml_tensor * bert_emb_ln_b   = nullptr;
    ggml_tensor * bert_map_in_w   = nullptr;
    ggml_tensor * bert_map_in_b   = nullptr;
    ggml_tensor * bert_q_w        = nullptr;
    ggml_tensor * bert_q_b        = nullptr;
    ggml_tensor * bert_k_w        = nullptr;
    ggml_tensor * bert_k_b        = nullptr;
    ggml_tensor * bert_v_w        = nullptr;
    ggml_tensor * bert_v_b        = nullptr;
    ggml_tensor * bert_dense_w    = nullptr;
    ggml_tensor * bert_dense_b    = nullptr;
    ggml_tensor * bert_attn_ln_w  = nullptr;
    ggml_tensor * bert_attn_ln_b  = nullptr;
    ggml_tensor * bert_ffn_w      = nullptr;
    ggml_tensor * bert_ffn_b      = nullptr;
    ggml_tensor * bert_ffn_out_w  = nullptr;
    ggml_tensor * bert_ffn_out_b  = nullptr;
    ggml_tensor * bert_full_ln_w  = nullptr;
    ggml_tensor * bert_full_ln_b  = nullptr;
    ggml_tensor * bert_enc_w      = nullptr;
    ggml_tensor * bert_enc_b      = nullptr;

    // TextEncoder
    ggml_tensor *  te_emb         = nullptr;
    ggml_tensor *  te_cnn_w[3]    = {};
    ggml_tensor *  te_cnn_b[3]    = {};
    ggml_tensor *  te_cnn_gamma[3] = {};
    ggml_tensor *  te_cnn_beta[3] = {};
    bilstm_weights te_lstm;

    // ProsodyPredictor
    bilstm_weights         pred_dur_lstm[3];
    adain1d_weights        pred_dur_aln[3];
    bilstm_weights         pred_lstm;
    ggml_tensor *          pred_dur_proj_w = nullptr;
    ggml_tensor *          pred_dur_proj_b = nullptr;
    bilstm_weights         pred_shared;
    adain_resblk1d_weights pred_f0[3];
    adain_resblk1d_weights pred_n[3];
    ggml_tensor *          pred_f0_proj_w  = nullptr;
    ggml_tensor *          pred_f0_proj_b  = nullptr;
    ggml_tensor *          pred_n_proj_w   = nullptr;
    ggml_tensor *          pred_n_proj_b   = nullptr;

    // Decoder + ISTFTNet Generator
    ggml_tensor *          dec_f0_conv_w   = nullptr;
    ggml_tensor *          dec_f0_conv_b   = nullptr;
    ggml_tensor *          dec_n_conv_w    = nullptr;
    ggml_tensor *          dec_n_conv_b    = nullptr;
    ggml_tensor *          dec_asr_res_w   = nullptr;
    ggml_tensor *          dec_asr_res_b   = nullptr;
    adain_resblk1d_weights dec_encode;
    adain_resblk1d_weights dec_decode[4];

    ggml_tensor *          gen_src_lin_w   = nullptr;
    ggml_tensor *          gen_src_lin_b   = nullptr;
    ggml_tensor *          gen_ups_w[2]    = {};
    ggml_tensor *          gen_ups_b[2]    = {};
    ggml_tensor *          gen_nconv_w[2]  = {};
    ggml_tensor *          gen_nconv_b[2]  = {};
    istft_resblock_weights gen_nres[2];
    istft_resblock_weights gen_resblocks[6];
    ggml_tensor *          gen_post_w      = nullptr;
    ggml_tensor *          gen_post_b      = nullptr;

    // Precomputed 20-point periodic Hann STFT / iSTFT basis tables.
    float stft_win[20]       = {};
    float stft_win_sq[20]    = {};
    float stft_cos[11][20]   = {};
    float stft_sin[11][20]   = {};
    float istft_cos[20][11]  = {};
    float istft_sin[20][11]  = {};
};

namespace {

bool load_bilstm(
    const pp_speech::gguf_image & img,
    const std::string &           prefix,
    int64_t                       in_dim,
    int64_t                       hid_dim,
    bilstm_weights &              out,
    std::string &                 err) {
    const int64_t g = 4 * hid_dim;
    out.w_ih_f = img.require_tensor(prefix + ".weight_ih_l0", 2, in_dim, g, 1, err);
    out.w_hh_f = img.require_tensor(prefix + ".weight_hh_l0", 2, hid_dim, g, 1, err);
    out.b_ih_f = img.require_tensor(prefix + ".bias_ih_l0", 1, g, 1, 1, err);
    out.b_hh_f = img.require_tensor(prefix + ".bias_hh_l0", 1, g, 1, 1, err);
    out.w_ih_r = img.require_tensor(prefix + ".weight_ih_l0_reverse", 2, in_dim, g, 1, err);
    out.w_hh_r = img.require_tensor(prefix + ".weight_hh_l0_reverse", 2, hid_dim, g, 1, err);
    out.b_ih_r = img.require_tensor(prefix + ".bias_ih_l0_reverse", 1, g, 1, 1, err);
    out.b_hh_r = img.require_tensor(prefix + ".bias_hh_l0_reverse", 1, g, 1, 1, err);
    if (!out.w_ih_f || !out.w_hh_f || !out.b_ih_f || !out.b_hh_f ||
        !out.w_ih_r || !out.w_hh_r || !out.b_ih_r || !out.b_hh_r) {
        return false;
    }
    if (out.b_ih_f->type != GGML_TYPE_F32 || out.b_hh_f->type != GGML_TYPE_F32 ||
        out.b_ih_r->type != GGML_TYPE_F32 || out.b_hh_r->type != GGML_TYPE_F32) {
        err = "BiLSTM bias tensors must be float32: " + prefix;
        return false;
    }
    return true;
}

bool load_adain1d(
    const pp_speech::gguf_image & img,
    const std::string &           prefix,
    int64_t                       style_dim,
    int64_t                       channels,
    adain1d_weights &             out,
    std::string &                 err) {
    out.fc_w = img.require_tensor(prefix + ".fc.weight", 2, style_dim, 2 * channels, 1, err);
    out.fc_b = img.require_tensor(prefix + ".fc.bias", 1, 2 * channels, 1, 1, err);
    if (!out.fc_w || !out.fc_b) {
        return false;
    }
    if (out.fc_b->type != GGML_TYPE_F32) {
        err = "AdaIN bias tensor must be float32: " + prefix;
        return false;
    }
    return true;
}

bool load_adain_resblk1d(
    const pp_speech::gguf_image & img,
    const std::string &           prefix,
    int                           dim_in,
    int                           dim_out,
    int                           style_dim,
    bool                          upsample,
    adain_resblk1d_weights &      out,
    std::string &                 err) {
    out.dim_in   = dim_in;
    out.dim_out  = dim_out;
    out.upsample = upsample;
    out.conv1_w  = img.require_tensor(prefix + ".conv1.weight", 3, 3, dim_in, dim_out, err);
    out.conv1_b  = img.require_tensor(prefix + ".conv1.bias", 1, dim_out, 1, 1, err);
    out.conv2_w  = img.require_tensor(prefix + ".conv2.weight", 3, 3, dim_out, dim_out, err);
    out.conv2_b  = img.require_tensor(prefix + ".conv2.bias", 1, dim_out, 1, 1, err);
    if (!out.conv1_w || !out.conv1_b || !out.conv2_w || !out.conv2_b ||
        !load_adain1d(img, prefix + ".norm1", style_dim, dim_in, out.norm1, err) ||
        !load_adain1d(img, prefix + ".norm2", style_dim, dim_out, out.norm2, err)) {
        return false;
    }
    if (out.conv1_b->type != GGML_TYPE_F32 || out.conv2_b->type != GGML_TYPE_F32) {
        err = "AdainResBlk1d bias must be float32: " + prefix;
        return false;
    }
    if (dim_in != dim_out) {
        out.conv1x1_w = img.require_tensor(prefix + ".conv1x1.weight", 3, 1, dim_in, dim_out, err);
        if (!out.conv1x1_w) {
            return false;
        }
    }
    if (upsample) {
        out.pool_w = img.require_tensor(prefix + ".pool.weight", 3, 3, 1, dim_in, err);
        out.pool_b = img.require_tensor(prefix + ".pool.bias", 1, dim_in, 1, 1, err);
        if (!out.pool_w || !out.pool_b) {
            return false;
        }
        if (out.pool_b->type != GGML_TYPE_F32) {
            err = "AdainResBlk1d pool bias must be float32: " + prefix;
            return false;
        }
    }
    return true;
}

bool load_istft_resblock(
    const pp_speech::gguf_image & img,
    const std::string &           prefix,
    int                           channels,
    int                           kernel_size,
    int                           style_dim,
    istft_resblock_weights &      out,
    std::string &                 err) {
    out.channels    = channels;
    out.kernel_size = kernel_size;
    for (int j = 0; j < 3; ++j) {
        const std::string js = std::to_string(j);
        out.convs1_w[j] = img.require_tensor(prefix + ".convs1." + js + ".weight", 3, kernel_size, channels, channels, err);
        out.convs1_b[j] = img.require_tensor(prefix + ".convs1." + js + ".bias", 1, channels, 1, 1, err);
        out.convs2_w[j] = img.require_tensor(prefix + ".convs2." + js + ".weight", 3, kernel_size, channels, channels, err);
        out.convs2_b[j] = img.require_tensor(prefix + ".convs2." + js + ".bias", 1, channels, 1, 1, err);
        out.alpha1[j]   = img.require_tensor(prefix + ".alpha1." + js, 1, channels, 1, 1, err);
        out.alpha2[j]   = img.require_tensor(prefix + ".alpha2." + js, 1, channels, 1, 1, err);
        if (!out.convs1_w[j] || !out.convs1_b[j] || !out.convs2_w[j] || !out.convs2_b[j] ||
            !out.alpha1[j] || !out.alpha2[j] ||
            !load_adain1d(img, prefix + ".adain1." + js, style_dim, channels, out.adain1[j], err) ||
            !load_adain1d(img, prefix + ".adain2." + js, style_dim, channels, out.adain2[j], err)) {
            return false;
        }
        if (out.convs1_b[j]->type != GGML_TYPE_F32 || out.convs2_b[j]->type != GGML_TYPE_F32 ||
            out.alpha1[j]->type != GGML_TYPE_F32 || out.alpha2[j]->type != GGML_TYPE_F32) {
            err = "AdaINResBlock1 bias and Snake alpha must be float32: " + prefix;
            return false;
        }
    }
    return true;
}

void init_stft_tables(pp_tts & tts) {
    for (int n = 0; n < 20; ++n) {
        const double w = 0.5 * (1.0 - std::cos(k_two_pi * static_cast<double>(n) / 20.0));
        tts.stft_win[n]    = static_cast<float>(w);
        tts.stft_win_sq[n] = static_cast<float>(w * w);
    }
    for (int k = 0; k < 11; ++k) {
        for (int n = 0; n < 20; ++n) {
            const double ang = k_two_pi * static_cast<double>(k * n) / 20.0;
            const double w   = static_cast<double>(tts.stft_win[n]);
            tts.stft_cos[k][n] = static_cast<float>(std::cos(ang) * w);
            tts.stft_sin[k][n] = (k == 0 || k == 10) ? 0.0f : static_cast<float>(-std::sin(ang) * w);
        }
    }
    for (int n = 0; n < 20; ++n) {
        for (int k = 0; k < 11; ++k) {
            const double scale = (k == 0 || k == 10) ? (1.0 / 20.0) : (2.0 / 20.0);
            const double ang   = k_two_pi * static_cast<double>(k * n) / 20.0;
            tts.istft_cos[n][k] = static_cast<float>(std::cos(ang) * scale);
            tts.istft_sin[n][k] = (k == 0 || k == 10) ? 0.0f : static_cast<float>(-std::sin(ang) * scale);
        }
    }
}

int32_t init_tts_from_loaded_image(std::unique_ptr<pp_tts> & tts, std::string & err) {
    std::string arch;
    if (!tts->image.get_str("general.architecture", arch) || arch != "kokoro") {
        err = "GGUF architecture is not kokoro";
        return PP_SPEECH_ERR_LOAD_FAILED;
    }

    uint32_t sr = 0, spf = 0, n_lay = 0, emb_sz = 0, b_hid = 0, b_hd = 0, b_ffn = 0, b_lay = 0, nfft = 0, hop = 0, lex_n = 0;
    if (!tts->image.get_u32("kokoro.sampling_rate", sr) || sr != PP_SPEECH_TTS_SAMPLE_RATE ||
        !tts->image.get_u32("kokoro.samples_per_frame", spf) || spf != 600 ||
        !tts->image.get_u32("kokoro.n_token", tts->n_token) || tts->n_token != 178 ||
        !tts->image.get_u32("kokoro.max_phonemes", tts->max_phonemes) || tts->max_phonemes != PP_SPEECH_TTS_MAX_PHONEMES ||
        !tts->image.get_u32("kokoro.context_length", tts->context_len) || tts->context_len != 512 ||
        !tts->image.get_u32("kokoro.hidden_dim", tts->hidden_dim) || tts->hidden_dim != 512 ||
        !tts->image.get_u32("kokoro.style_dim", tts->style_dim) || tts->style_dim != 128 ||
        !tts->image.get_u32("kokoro.n_layer", n_lay) || n_lay != 3 ||
        !tts->image.get_u32("kokoro.max_dur", tts->max_dur) || tts->max_dur != 50 ||
        !tts->image.get_u32("kokoro.bert_embedding_size", emb_sz) || emb_sz != 128 ||
        !tts->image.get_u32("kokoro.bert_hidden_size", b_hid) || b_hid != 768 ||
        !tts->image.get_u32("kokoro.bert_heads", b_hd) || b_hd != 12 ||
        !tts->image.get_u32("kokoro.bert_intermediate_size", b_ffn) || b_ffn != 2048 ||
        !tts->image.get_u32("kokoro.bert_layers", b_lay) || b_lay != 12 ||
        !tts->image.get_f32("kokoro.bert_ln_eps", tts->bert_ln_eps) ||
        !std::isfinite(tts->bert_ln_eps) || tts->bert_ln_eps <= 0.0f ||
        !tts->image.get_f32("kokoro.norm_eps", tts->norm_eps) ||
        !std::isfinite(tts->norm_eps) || tts->norm_eps <= 0.0f ||
        !tts->image.get_u32("kokoro.istft_n_fft", nfft) || nfft != 20 ||
        !tts->image.get_u32("kokoro.istft_hop", hop) || hop != 5 ||
        !tts->image.get_u32("kokoro.lexicon_entries", lex_n) || lex_n == 0) {
        err = "Kokoro-82M GGUF hyperparameters do not match 24 kHz contract";
        return PP_SPEECH_ERR_LOAD_FAILED;
    }

    const auto cp_it = tts->image.u32_arr_kv.find("kokoro.vocab_codepoints");
    const auto id_it = tts->image.u32_arr_kv.find("kokoro.vocab_ids");
    if (cp_it == tts->image.u32_arr_kv.end() || id_it == tts->image.u32_arr_kv.end() ||
        cp_it->second.size() != id_it->second.size() || cp_it->second.empty()) {
        err = "missing or mismatched Kokoro phoneme vocabulary arrays";
        return PP_SPEECH_ERR_LOAD_FAILED;
    }
    for (size_t i = 0; i < cp_it->second.size(); ++i) {
        const uint32_t cp  = cp_it->second[i];
        const uint32_t tid = id_it->second[i];
        if (tid == 0 || tid >= tts->n_token) {
            err = "out-of-range phoneme ID in Kokoro vocabulary";
            return PP_SPEECH_ERR_LOAD_FAILED;
        }
        tts->cp_to_id[cp]     = static_cast<int32_t>(tid);
        tts->id_to_cp[tid]    = cp;
    }

    ggml_tensor * voice_t = tts->image.require_tensor("voice.af_heart", 2, 256, 510, 1, err);
    if (!voice_t || voice_t->type != GGML_TYPE_F32) {
        if (err.empty()) err = "voice.af_heart must be float32 (256, 510)";
        return PP_SPEECH_ERR_LOAD_FAILED;
    }
    tts->voice_pack = static_cast<const float *>(voice_t->data);

    const auto off_it  = tts->image.tensors.find("kokoro.lexicon.offsets");
    const auto blob_it = tts->image.tensors.find("kokoro.lexicon.blob");
    if (off_it == tts->image.tensors.end() || blob_it == tts->image.tensors.end()) {
        err = "missing Kokoro embedded English lexicon tensors";
        return PP_SPEECH_ERR_LOAD_FAILED;
    }
    ggml_tensor * off_t  = off_it->second;
    ggml_tensor * blob_t = blob_it->second;
    if (off_t->type != GGML_TYPE_I32 || ggml_n_dims(off_t) != 1 || off_t->ne[0] != static_cast<int64_t>(lex_n) ||
        blob_t->type != GGML_TYPE_I8 || ggml_n_dims(blob_t) != 1 || blob_t->ne[0] <= 0) {
        err = "invalid Kokoro lexicon tensor types or dimensions";
        return PP_SPEECH_ERR_LOAD_FAILED;
    }
    tts->lex_offsets = static_cast<const int32_t *>(off_t->data);
    tts->lex_count   = static_cast<size_t>(lex_n);
    tts->lex_blob    = static_cast<const uint8_t *>(blob_t->data);
    tts->lex_blob_sz = static_cast<size_t>(blob_t->ne[0]);
    for (size_t i = 0; i < tts->lex_count; ++i) {
        const int32_t off = tts->lex_offsets[i];
        if (off < 0 || static_cast<size_t>(off) + 4 > tts->lex_blob_sz) {
            err = "corrupt Kokoro lexicon offset entry";
            return PP_SPEECH_ERR_LOAD_FAILED;
        }
        if (i > 0 && off <= tts->lex_offsets[i - 1]) {
            err = "unsorted Kokoro lexicon offsets";
            return PP_SPEECH_ERR_LOAD_FAILED;
        }
    }
    for (size_t i = 0; i < tts->lex_count; ++i) {
        size_t       cur       = static_cast<size_t>(tts->lex_offsets[i]);
        const size_t end_bound = (i + 1 < tts->lex_count)
            ? static_cast<size_t>(tts->lex_offsets[i + 1])
            : tts->lex_blob_sz;
        if (cur + 3 > end_bound) {
            err = "truncated Kokoro lexicon header";
            return PP_SPEECH_ERR_LOAD_FAILED;
        }
        const uint8_t klen = tts->lex_blob[cur++];
        if (klen == 0 || cur + klen + 2 > end_bound) {
            err = "invalid Kokoro lexicon key length";
            return PP_SPEECH_ERR_LOAD_FAILED;
        }
        cur += klen;
        const uint8_t flags = tts->lex_blob[cur++];
        const uint8_t dlen  = tts->lex_blob[cur++];
        if (cur + dlen > end_bound) {
            err = "truncated Kokoro lexicon phoneme span";
            return PP_SPEECH_ERR_LOAD_FAILED;
        }
        for (uint8_t p = 0; p < dlen; ++p) {
            const uint8_t pid = tts->lex_blob[cur + p];
            if (pid == 0 || pid >= tts->n_token) {
                err = "out-of-range phoneme ID in Kokoro lexicon";
                return PP_SPEECH_ERR_LOAD_FAILED;
            }
        }
        cur += dlen;
        const uint8_t opt_bits[4] = {0x04u, 0x08u, 0x10u, 0x20u};
        for (uint8_t bit : opt_bits) {
            if ((flags & bit) == 0) {
                continue;
            }
            if (cur + 1 > end_bound) {
                err = "truncated Kokoro lexicon homograph length";
                return PP_SPEECH_ERR_LOAD_FAILED;
            }
            const uint8_t olen = tts->lex_blob[cur++];
            if (cur + olen > end_bound) {
                err = "truncated Kokoro lexicon homograph span";
                return PP_SPEECH_ERR_LOAD_FAILED;
            }
            for (uint8_t p = 0; p < olen; ++p) {
                const uint8_t pid = tts->lex_blob[cur + p];
                if (pid == 0 || pid >= tts->n_token) {
                    err = "out-of-range homograph phoneme ID in Kokoro lexicon";
                    return PP_SPEECH_ERR_LOAD_FAILED;
                }
            }
            cur += olen;
        }
    }

    auto & img = tts->image;
    const std::string al = "bert.layer";
    tts->bert_word_emb  = img.require_tensor("bert.embeddings.word_embeddings.weight", 2, 128, 178, 1, err);
    tts->bert_pos_emb   = img.require_tensor("bert.embeddings.position_embeddings.weight", 2, 128, 512, 1, err);
    tts->bert_type_emb  = img.require_tensor("bert.embeddings.token_type_embeddings.weight", 2, 128, 2, 1, err);
    tts->bert_emb_ln_w  = img.require_tensor("bert.embeddings.LayerNorm.weight", 1, 128, 1, 1, err);
    tts->bert_emb_ln_b  = img.require_tensor("bert.embeddings.LayerNorm.bias", 1, 128, 1, 1, err);
    tts->bert_map_in_w  = img.require_tensor("bert.encoder.embedding_hidden_mapping_in.weight", 2, 128, 768, 1, err);
    tts->bert_map_in_b  = img.require_tensor("bert.encoder.embedding_hidden_mapping_in.bias", 1, 768, 1, 1, err);
    tts->bert_q_w       = img.require_tensor(al + ".attention.query.weight", 2, 768, 768, 1, err);
    tts->bert_q_b       = img.require_tensor(al + ".attention.query.bias", 1, 768, 1, 1, err);
    tts->bert_k_w       = img.require_tensor(al + ".attention.key.weight", 2, 768, 768, 1, err);
    tts->bert_k_b       = img.require_tensor(al + ".attention.key.bias", 1, 768, 1, 1, err);
    tts->bert_v_w       = img.require_tensor(al + ".attention.value.weight", 2, 768, 768, 1, err);
    tts->bert_v_b       = img.require_tensor(al + ".attention.value.bias", 1, 768, 1, 1, err);
    tts->bert_dense_w   = img.require_tensor(al + ".attention.dense.weight", 2, 768, 768, 1, err);
    tts->bert_dense_b   = img.require_tensor(al + ".attention.dense.bias", 1, 768, 1, 1, err);
    tts->bert_attn_ln_w = img.require_tensor(al + ".attention.LayerNorm.weight", 1, 768, 1, 1, err);
    tts->bert_attn_ln_b = img.require_tensor(al + ".attention.LayerNorm.bias", 1, 768, 1, 1, err);
    tts->bert_ffn_w     = img.require_tensor(al + ".ffn.weight", 2, 768, 2048, 1, err);
    tts->bert_ffn_b     = img.require_tensor(al + ".ffn.bias", 1, 2048, 1, 1, err);
    tts->bert_ffn_out_w = img.require_tensor(al + ".ffn_output.weight", 2, 2048, 768, 1, err);
    tts->bert_ffn_out_b = img.require_tensor(al + ".ffn_output.bias", 1, 768, 1, 1, err);
    tts->bert_full_ln_w = img.require_tensor(al + ".full_layer_layer_norm.weight", 1, 768, 1, 1, err);
    tts->bert_full_ln_b = img.require_tensor(al + ".full_layer_layer_norm.bias", 1, 768, 1, 1, err);
    tts->bert_enc_w     = img.require_tensor("bert_encoder.weight", 2, 768, 512, 1, err);
    tts->bert_enc_b     = img.require_tensor("bert_encoder.bias", 1, 512, 1, 1, err);

    if (!tts->bert_word_emb || !tts->bert_pos_emb || !tts->bert_type_emb ||
        !tts->bert_emb_ln_w || !tts->bert_emb_ln_b || !tts->bert_map_in_w || !tts->bert_map_in_b ||
        !tts->bert_q_w || !tts->bert_q_b || !tts->bert_k_w || !tts->bert_k_b ||
        !tts->bert_v_w || !tts->bert_v_b || !tts->bert_dense_w || !tts->bert_dense_b ||
        !tts->bert_attn_ln_w || !tts->bert_attn_ln_b || !tts->bert_ffn_w || !tts->bert_ffn_b ||
        !tts->bert_ffn_out_w || !tts->bert_ffn_out_b || !tts->bert_full_ln_w || !tts->bert_full_ln_b ||
        !tts->bert_enc_w || !tts->bert_enc_b) {
        return PP_SPEECH_ERR_LOAD_FAILED;
    }

    tts->te_emb = img.require_tensor("text_encoder.embedding.weight", 2, 512, 178, 1, err);
    if (!tts->te_emb) {
        return PP_SPEECH_ERR_LOAD_FAILED;
    }
    for (int i = 0; i < 3; ++i) {
        const std::string p = "text_encoder.cnn." + std::to_string(i);
        tts->te_cnn_w[i]     = img.require_tensor(p + ".0.weight", 3, 5, 512, 512, err);
        tts->te_cnn_b[i]     = img.require_tensor(p + ".0.bias", 1, 512, 1, 1, err);
        tts->te_cnn_gamma[i] = img.require_tensor(p + ".1.gamma", 1, 512, 1, 1, err);
        tts->te_cnn_beta[i]  = img.require_tensor(p + ".1.beta", 1, 512, 1, 1, err);
        if (!tts->te_cnn_w[i] || !tts->te_cnn_b[i] || !tts->te_cnn_gamma[i] || !tts->te_cnn_beta[i] ||
            tts->te_cnn_b[i]->type != GGML_TYPE_F32 ||
            tts->te_cnn_gamma[i]->type != GGML_TYPE_F32 ||
            tts->te_cnn_beta[i]->type != GGML_TYPE_F32) {
            if (err.empty()) err = "TextEncoder bias/norm tensors must be float32";
            return PP_SPEECH_ERR_LOAD_FAILED;
        }
    }
    if (!load_bilstm(img, "text_encoder.lstm", 512, 256, tts->te_lstm, err)) {
        return PP_SPEECH_ERR_LOAD_FAILED;
    }

    for (int i = 0; i < 3; ++i) {
        if (!load_bilstm(img, "predictor.text_encoder.lstms." + std::to_string(2 * i), 640, 256, tts->pred_dur_lstm[i], err) ||
            !load_adain1d(img, "predictor.text_encoder.lstms." + std::to_string(2 * i + 1), 128, 512, tts->pred_dur_aln[i], err)) {
            return PP_SPEECH_ERR_LOAD_FAILED;
        }
    }
    if (!load_bilstm(img, "predictor.lstm", 640, 256, tts->pred_lstm, err) ||
        !load_bilstm(img, "predictor.shared", 640, 256, tts->pred_shared, err)) {
        return PP_SPEECH_ERR_LOAD_FAILED;
    }
    tts->pred_dur_proj_w = img.require_tensor("predictor.duration_proj.linear_layer.weight", 2, 512, 50, 1, err);
    tts->pred_dur_proj_b = img.require_tensor("predictor.duration_proj.linear_layer.bias", 1, 50, 1, 1, err);
    if (!tts->pred_dur_proj_w || !tts->pred_dur_proj_b || tts->pred_dur_proj_b->type != GGML_TYPE_F32) {
        return PP_SPEECH_ERR_LOAD_FAILED;
    }

    if (!load_adain_resblk1d(img, "predictor.F0.0", 512, 512, 128, false, tts->pred_f0[0], err) ||
        !load_adain_resblk1d(img, "predictor.F0.1", 512, 256, 128, true,  tts->pred_f0[1], err) ||
        !load_adain_resblk1d(img, "predictor.F0.2", 256, 256, 128, false, tts->pred_f0[2], err) ||
        !load_adain_resblk1d(img, "predictor.N.0",  512, 512, 128, false, tts->pred_n[0],  err) ||
        !load_adain_resblk1d(img, "predictor.N.1",  512, 256, 128, true,  tts->pred_n[1],  err) ||
        !load_adain_resblk1d(img, "predictor.N.2",  256, 256, 128, false, tts->pred_n[2],  err)) {
        return PP_SPEECH_ERR_LOAD_FAILED;
    }
    tts->pred_f0_proj_w = img.require_tensor("predictor.F0_proj.weight", 3, 1, 256, 1, err);
    tts->pred_f0_proj_b = img.require_tensor("predictor.F0_proj.bias", 1, 1, 1, 1, err);
    tts->pred_n_proj_w  = img.require_tensor("predictor.N_proj.weight", 3, 1, 256, 1, err);
    tts->pred_n_proj_b  = img.require_tensor("predictor.N_proj.bias", 1, 1, 1, 1, err);
    if (!tts->pred_f0_proj_w || !tts->pred_f0_proj_b || !tts->pred_n_proj_w || !tts->pred_n_proj_b ||
        tts->pred_f0_proj_b->type != GGML_TYPE_F32 || tts->pred_n_proj_b->type != GGML_TYPE_F32) {
        return PP_SPEECH_ERR_LOAD_FAILED;
    }

    tts->dec_f0_conv_w = img.require_tensor("decoder.F0_conv.weight", 3, 3, 1, 1, err);
    tts->dec_f0_conv_b = img.require_tensor("decoder.F0_conv.bias", 1, 1, 1, 1, err);
    tts->dec_n_conv_w  = img.require_tensor("decoder.N_conv.weight", 3, 3, 1, 1, err);
    tts->dec_n_conv_b  = img.require_tensor("decoder.N_conv.bias", 1, 1, 1, 1, err);
    tts->dec_asr_res_w = img.require_tensor("decoder.asr_res.0.weight", 3, 1, 512, 64, err);
    tts->dec_asr_res_b = img.require_tensor("decoder.asr_res.0.bias", 1, 64, 1, 1, err);
    if (!tts->dec_f0_conv_w || !tts->dec_f0_conv_b || !tts->dec_n_conv_w || !tts->dec_n_conv_b ||
        !tts->dec_asr_res_w || !tts->dec_asr_res_b ||
        tts->dec_f0_conv_w->type != GGML_TYPE_F32 || tts->dec_f0_conv_b->type != GGML_TYPE_F32 ||
        tts->dec_n_conv_w->type != GGML_TYPE_F32 || tts->dec_n_conv_b->type != GGML_TYPE_F32 ||
        tts->dec_asr_res_b->type != GGML_TYPE_F32) {
        return PP_SPEECH_ERR_LOAD_FAILED;
    }
    if (!load_adain_resblk1d(img, "decoder.encode",   514,  1024, 128, false, tts->dec_encode,    err) ||
        !load_adain_resblk1d(img, "decoder.decode.0", 1090, 1024, 128, false, tts->dec_decode[0], err) ||
        !load_adain_resblk1d(img, "decoder.decode.1", 1090, 1024, 128, false, tts->dec_decode[1], err) ||
        !load_adain_resblk1d(img, "decoder.decode.2", 1090, 1024, 128, false, tts->dec_decode[2], err) ||
        !load_adain_resblk1d(img, "decoder.decode.3", 1090, 512,  128, true,  tts->dec_decode[3], err)) {
        return PP_SPEECH_ERR_LOAD_FAILED;
    }

    tts->gen_src_lin_w = img.require_tensor("decoder.generator.m_source.l_linear.weight", 2, 9, 1, 1, err);
    tts->gen_src_lin_b = img.require_tensor("decoder.generator.m_source.l_linear.bias", 1, 1, 1, 1, err);
    tts->gen_ups_w[0]   = img.require_tensor("decoder.generator.ups.0.weight", 3, 512, 256, 20, err);
    tts->gen_ups_b[0]   = img.require_tensor("decoder.generator.ups.0.bias", 1, 256, 1, 1, err);
    tts->gen_ups_w[1]   = img.require_tensor("decoder.generator.ups.1.weight", 3, 256, 128, 12, err);
    tts->gen_ups_b[1]   = img.require_tensor("decoder.generator.ups.1.bias", 1, 128, 1, 1, err);
    tts->gen_nconv_w[0] = img.require_tensor("decoder.generator.noise_convs.0.weight", 3, 12, 22, 256, err);
    tts->gen_nconv_b[0] = img.require_tensor("decoder.generator.noise_convs.0.bias", 1, 256, 1, 1, err);
    tts->gen_nconv_w[1] = img.require_tensor("decoder.generator.noise_convs.1.weight", 3, 1, 22, 128, err);
    tts->gen_nconv_b[1] = img.require_tensor("decoder.generator.noise_convs.1.bias", 1, 128, 1, 1, err);
    tts->gen_post_w     = img.require_tensor("decoder.generator.conv_post.weight", 3, 7, 128, 22, err);
    tts->gen_post_b     = img.require_tensor("decoder.generator.conv_post.bias", 1, 22, 1, 1, err);

    if (!tts->gen_src_lin_w || !tts->gen_src_lin_b ||
        !tts->gen_ups_w[0] || !tts->gen_ups_b[0] || !tts->gen_ups_w[1] || !tts->gen_ups_b[1] ||
        !tts->gen_nconv_w[0] || !tts->gen_nconv_b[0] || !tts->gen_nconv_w[1] || !tts->gen_nconv_b[1] ||
        !tts->gen_post_w || !tts->gen_post_b ||
        tts->gen_src_lin_w->type != GGML_TYPE_F32 || tts->gen_src_lin_b->type != GGML_TYPE_F32 ||
        tts->gen_ups_b[0]->type != GGML_TYPE_F32 || tts->gen_ups_b[1]->type != GGML_TYPE_F32 ||
        tts->gen_nconv_b[0]->type != GGML_TYPE_F32 || tts->gen_nconv_b[1]->type != GGML_TYPE_F32 ||
        tts->gen_post_b->type != GGML_TYPE_F32) {
        return PP_SPEECH_ERR_LOAD_FAILED;
    }

    if (!load_istft_resblock(img, "decoder.generator.noise_res.0", 256, 7,  128, tts->gen_nres[0],      err) ||
        !load_istft_resblock(img, "decoder.generator.noise_res.1", 128, 11, 128, tts->gen_nres[1],      err) ||
        !load_istft_resblock(img, "decoder.generator.resblocks.0", 256, 3,  128, tts->gen_resblocks[0], err) ||
        !load_istft_resblock(img, "decoder.generator.resblocks.1", 256, 7,  128, tts->gen_resblocks[1], err) ||
        !load_istft_resblock(img, "decoder.generator.resblocks.2", 256, 11, 128, tts->gen_resblocks[2], err) ||
        !load_istft_resblock(img, "decoder.generator.resblocks.3", 128, 3,  128, tts->gen_resblocks[3], err) ||
        !load_istft_resblock(img, "decoder.generator.resblocks.4", 128, 7,  128, tts->gen_resblocks[4], err) ||
        !load_istft_resblock(img, "decoder.generator.resblocks.5", 128, 11, 128, tts->gen_resblocks[5], err)) {
        return PP_SPEECH_ERR_LOAD_FAILED;
    }

    init_stft_tables(*tts);
    return PP_SPEECH_OK;
}

// =================================================================================================
// Clean English G2P (mmap'd Misaki US-English lexicon + morphological rules + OOV LTS fallback)
// =================================================================================================

enum class homograph_hint {
    none = 0,
    verb,
    noun,
    past,
    adj,
};

struct lex_match {
    bool            found           = false;
    bool            from_gold       = false;
    bool            noun_is_acronym = false;
    const uint8_t * def_ids         = nullptr;
    uint8_t         def_len         = 0;
    const uint8_t * verb_ids        = nullptr;
    uint8_t         verb_len        = 0;
    const uint8_t * noun_ids        = nullptr;
    uint8_t         noun_len        = 0;
    const uint8_t * past_ids        = nullptr;
    uint8_t         past_len        = 0;
    const uint8_t * adj_ids         = nullptr;
    uint8_t         adj_len         = 0;
};

lex_match lookup_lex_raw(const pp_tts & tts, const std::string & key) {
    lex_match res;
    if (key.empty() || key.size() > 255 || tts.lex_count == 0) {
        return res;
    }
    size_t lo = 0;
    size_t hi = tts.lex_count;
    while (lo < hi) {
        const size_t mid = lo + (hi - lo) / 2;
        const size_t off = static_cast<size_t>(tts.lex_offsets[mid]);
        if (off >= tts.lex_blob_sz) {
            return res;
        }
        const uint8_t klen = tts.lex_blob[off];
        if (off + 1 + klen > tts.lex_blob_sz) {
            return res;
        }
        const uint8_t * kptr = tts.lex_blob + off + 1;
        const size_t cmp_len = std::min<size_t>(klen, key.size());
        int cmp = std::memcmp(kptr, key.data(), cmp_len);
        if (cmp == 0) {
            if (klen < key.size()) cmp = -1;
            else if (klen > key.size()) cmp = 1;
        }
        if (cmp < 0) {
            lo = mid + 1;
        } else if (cmp > 0) {
            hi = mid;
        } else {
            size_t cur = off + 1 + klen;
            if (cur + 2 > tts.lex_blob_sz) {
                return res;
            }
            const uint8_t flags = tts.lex_blob[cur++];
            const uint8_t dlen  = tts.lex_blob[cur++];
            if (cur + dlen > tts.lex_blob_sz) {
                return res;
            }
            res.found           = true;
            res.from_gold       = (flags & 0x01u) != 0;
            res.noun_is_acronym = (flags & 0x02u) != 0;
            res.def_ids         = tts.lex_blob + cur;
            res.def_len         = dlen;
            cur += dlen;
            auto read_opt = [&](uint8_t bit, const uint8_t *& out_p, uint8_t & out_l) -> bool {
                if ((flags & bit) == 0) {
                    return true;
                }
                if (cur + 1 > tts.lex_blob_sz) {
                    return false;
                }
                const uint8_t olen = tts.lex_blob[cur++];
                if (cur + olen > tts.lex_blob_sz) {
                    return false;
                }
                out_p = tts.lex_blob + cur;
                out_l = olen;
                cur += olen;
                return true;
            };
            if (!read_opt(0x04u, res.verb_ids, res.verb_len) ||
                !read_opt(0x08u, res.noun_ids, res.noun_len) ||
                !read_opt(0x10u, res.past_ids, res.past_len) ||
                !read_opt(0x20u, res.adj_ids,  res.adj_len)) {
                return lex_match{};
            }
            return res;
        }
    }
    return res;
}

void append_phoneme_u32(const pp_tts & tts, std::initializer_list<uint32_t> cps, std::vector<int32_t> & dst) {
    for (uint32_t cp : cps) {
        const auto it = tts.cp_to_id.find(cp);
        if (it != tts.cp_to_id.end()) {
            dst.push_back(it->second);
        }
    }
}

void select_homograph(const lex_match & m, homograph_hint hint, std::vector<int32_t> & out) {
    const uint8_t * ptr = m.def_ids;
    uint8_t len = m.def_len;
    if (hint == homograph_hint::verb && m.verb_ids != nullptr) {
        ptr = m.verb_ids;
        len = m.verb_len;
    } else if (hint == homograph_hint::noun && m.noun_ids != nullptr) {
        ptr = m.noun_ids;
        len = m.noun_len;
    } else if (hint == homograph_hint::past && m.past_ids != nullptr) {
        ptr = m.past_ids;
        len = m.past_len;
    } else if (hint == homograph_hint::adj && m.adj_ids != nullptr) {
        ptr = m.adj_ids;
        len = m.adj_len;
    }
    out.assign(ptr, ptr + len);
}

bool is_vowel_cp(uint32_t cp) {
    switch (cp) {
        case 'A': case 'I': case 'O': case 'Q': case 'W': case 'Y':
        case 'a': case 'e': case 'i': case 'o': case 'u':
        case 0x00E6: // ae
        case 0x0250: // turned a
        case 0x0251: // script a
        case 0x0252: // turned script a
        case 0x0254: // open o
        case 0x0259: // schwa
        case 0x025A: // schwar
        case 0x025B: // epsilon
        case 0x025C: // reversed epsilon
        case 0x026A: // small cap I
        case 0x028A: // upsilon
        case 0x028C: // wedge
        case 0x1D7B: // barred small cap I
            return true;
        default:
            return false;
    }
}

bool is_us_tau_cp(uint32_t cp) {
    switch (cp) {
        case 'A': case 'I': case 'O': case 'W': case 'Y':
        case 'i': case 'u':
        case 0x00E6: case 0x0251: case 0x0259: case 0x025B:
        case 0x026A: case 0x0279: case 0x028A: case 0x028C:
            return true;
        default:
            return false;
    }
}

bool starts_with_vowel_sound(const pp_tts & tts, const std::vector<int32_t> & ph) {
    for (int32_t id : ph) {
        if (id <= 0 || id >= 256) continue;
        const uint32_t cp = tts.id_to_cp[id];
        if (cp == 0x02C8 || cp == 0x02CC) { // stress marks precede the vowel
            continue;
        }
        return is_vowel_cp(cp);
    }
    return false;
}

uint32_t last_cp(const pp_tts & tts, const std::vector<int32_t> & ph) {
    if (ph.empty()) return 0;
    const int32_t id = ph.back();
    return (id > 0 && id < 256) ? tts.id_to_cp[id] : 0;
}

void apply_suffix_s(const pp_tts & tts, std::vector<int32_t> & stem) {
    const uint32_t c = last_cp(tts, stem);
    if (c == 'p' || c == 't' || c == 'k' || c == 'f' || c == 0x03B8) { // voiceless
        append_phoneme_u32(tts, {'s'}, stem);
    } else if (c == 's' || c == 'z' || c == 0x0283 || c == 0x0292 || c == 0x02A7 || c == 0x02A4) { // sibilant
        append_phoneme_u32(tts, {0x1D7B, 'z'}, stem);
    } else {
        append_phoneme_u32(tts, {'z'}, stem);
    }
}

void apply_suffix_ed(const pp_tts & tts, std::vector<int32_t> & stem) {
    const uint32_t c = last_cp(tts, stem);
    if (c == 'p' || c == 'k' || c == 'f' || c == 0x03B8 || c == 0x0283 || c == 's' || c == 0x02A7) {
        append_phoneme_u32(tts, {'t'}, stem);
    } else if (c == 'd') {
        append_phoneme_u32(tts, {0x1D7B, 'd'}, stem);
    } else if (c == 't') {
        if (stem.size() >= 2) {
            const int32_t prev_id = stem[stem.size() - 2];
            const uint32_t prev_c = (prev_id > 0 && prev_id < 256) ? tts.id_to_cp[prev_id] : 0;
            if (is_us_tau_cp(prev_c)) {
                stem.pop_back();
                append_phoneme_u32(tts, {'T', 0x1D7B, 'd'}, stem);
                return;
            }
        }
        append_phoneme_u32(tts, {0x1D7B, 'd'}, stem);
    } else {
        append_phoneme_u32(tts, {'d'}, stem);
    }
}

void apply_suffix_ing(const pp_tts & tts, std::vector<int32_t> & stem) {
    const uint32_t c = last_cp(tts, stem);
    if (c == 't' && stem.size() >= 2) {
        const int32_t prev_id = stem[stem.size() - 2];
        const uint32_t prev_c = (prev_id > 0 && prev_id < 256) ? tts.id_to_cp[prev_id] : 0;
        if (is_us_tau_cp(prev_c)) {
            stem.pop_back();
            append_phoneme_u32(tts, {'T', 0x026A, 0x014B}, stem);
            return;
        }
    }
    append_phoneme_u32(tts, {0x026A, 0x014B}, stem);
}

// Spells an initialism letter-by-letter (e.g. CPU -> s,ip,ij'u), placing primary stress on the last letter.
bool spell_initialism(const pp_tts & tts, const std::string & letters, std::vector<int32_t> & out) {
    out.clear();
    std::vector<std::vector<int32_t>> parts;
    for (char ch : letters) {
        if (!std::isalpha(static_cast<unsigned char>(ch))) {
            continue;
        }
        const char up = static_cast<char>(std::toupper(static_cast<unsigned char>(ch)));
        const lex_match m = lookup_lex_raw(tts, std::string(1, up));
        if (!m.found) {
            return false;
        }
        parts.emplace_back(m.def_ids, m.def_ids + m.def_len);
    }
    if (parts.empty()) {
        return false;
    }
    const auto sec_it = tts.cp_to_id.find(0x02CC);
    const auto pri_it = tts.cp_to_id.find(0x02C8);
    const int32_t sec_id = sec_it != tts.cp_to_id.end() ? sec_it->second : 0;
    const int32_t pri_id = pri_it != tts.cp_to_id.end() ? pri_it->second : 0;
    for (size_t i = 0; i < parts.size(); ++i) {
        const bool is_last = (i + 1 == parts.size());
        for (int32_t id : parts[i]) {
            if (!is_last && id == pri_id && sec_id != 0) {
                out.push_back(sec_id);
            } else {
                out.push_back(id);
            }
        }
    }
    return !out.empty();
}

// Rule-based English grapheme-to-phoneme fallback for completely novel OOV stems.
void fallback_english_lts(const pp_tts & tts, const std::string & lower_word, std::vector<int32_t> & out) {
    out.clear();
    std::string w;
    w.reserve(lower_word.size());
    for (char c : lower_word) {
        if (c >= 'a' && c <= 'z') {
            w.push_back(c);
        }
    }
    if (w.empty()) {
        return;
    }
    const size_t n = w.size();
    const bool magic_e = (n >= 4 && w.back() == 'e' &&
                          w[n - 2] != 'a' && w[n - 2] != 'e' && w[n - 2] != 'i' &&
                          w[n - 2] != 'o' && w[n - 2] != 'u' && w[n - 2] != 'l' &&
                          (w[n - 3] == 'a' || w[n - 3] == 'e' || w[n - 3] == 'i' || w[n - 3] == 'o' || w[n - 3] == 'u'));

    bool stressed = false;
    auto emit_vowel = [&](std::initializer_list<uint32_t> cps, bool allow_stress = true) {
        if (!stressed && allow_stress) {
            append_phoneme_u32(tts, {0x02C8}, out);
            stressed = true;
        }
        append_phoneme_u32(tts, cps, out);
    };

    size_t i = 0;
    if (n >= 2 && ((w[0] == 'k' && w[1] == 'n') || (w[0] == 'g' && w[1] == 'n') || (w[0] == 'w' && w[1] == 'r'))) {
        i = 1;
    }

    while (i < n) {
        const std::string rem = w.substr(i);
        if (rem.compare(0, 4, "tion") == 0) {
            emit_vowel({0x0283, 0x0259, 'n'}, !stressed);
            i += 4;
            continue;
        }
        if (rem.compare(0, 4, "sion") == 0) {
            const bool voiced = (i > 0 && (w[i - 1] == 'a' || w[i - 1] == 'e' || w[i - 1] == 'i' || w[i - 1] == 'o' || w[i - 1] == 'u'));
            emit_vowel({static_cast<uint32_t>(voiced ? 0x0292 : 0x0283), 0x0259, 'n'}, !stressed);
            i += 4;
            continue;
        }
        if (rem.compare(0, 4, "ture") == 0 && i + 4 == n) {
            append_phoneme_u32(tts, {0x02A7, 0x0259, 0x0279}, out);
            i += 4;
            continue;
        }
        if (rem.compare(0, 4, "eigh") == 0) {
            emit_vowel({'A'});
            i += 4;
            continue;
        }
        if (rem.compare(0, 3, "igh") == 0) {
            emit_vowel({'I'});
            i += 3;
            continue;
        }
        if (rem.compare(0, 3, "tch") == 0) {
            append_phoneme_u32(tts, {0x02A7}, out);
            i += 3;
            continue;
        }
        if (rem.compare(0, 3, "dge") == 0) {
            append_phoneme_u32(tts, {0x02A4}, out);
            i += 3;
            continue;
        }

        if (i + 1 < n) {
            const char c0 = w[i];
            const char c1 = w[i + 1];
            if (c0 == 'p' && c1 == 'h') { append_phoneme_u32(tts, {'f'}, out); i += 2; continue; }
            if (c0 == 's' && c1 == 'h') { append_phoneme_u32(tts, {0x0283}, out); i += 2; continue; }
            if (c0 == 'c' && c1 == 'h') { append_phoneme_u32(tts, {0x02A7}, out); i += 2; continue; }
            if (c0 == 't' && c1 == 'h') { append_phoneme_u32(tts, {0x03B8}, out); i += 2; continue; }
            if (c0 == 'w' && c1 == 'h') { append_phoneme_u32(tts, {'w'}, out); i += 2; continue; }
            if (c0 == 'c' && c1 == 'k') { append_phoneme_u32(tts, {'k'}, out); i += 2; continue; }
            if (c0 == 'n' && c1 == 'g') { append_phoneme_u32(tts, {0x014B}, out); i += 2; continue; }
            if (c0 == 'q' && c1 == 'u') { append_phoneme_u32(tts, {'k', 'w'}, out); i += 2; continue; }

            if ((c0 == 'a' && (c1 == 'i' || c1 == 'y'))) { emit_vowel({'A'}); i += 2; continue; }
            if ((c0 == 'e' && (c1 == 'e' || c1 == 'a'))) { emit_vowel({'i'}); i += 2; continue; }
            if ((c0 == 'o' && c1 == 'a') || (c0 == 'o' && c1 == 'w' && i + 2 == n)) { emit_vowel({'O'}); i += 2; continue; }
            if ((c0 == 'o' && (c1 == 'u' || c1 == 'w'))) { emit_vowel({'W'}); i += 2; continue; }
            if ((c0 == 'o' && (c1 == 'i' || c1 == 'y'))) { emit_vowel({'Y'}); i += 2; continue; }
            if (c0 == 'o' && c1 == 'o') { emit_vowel({'u'}); i += 2; continue; }
            if (c0 == 'a' && (c1 == 'u' || c1 == 'w')) { emit_vowel({0x0254}); i += 2; continue; }
            if (c0 == 'a' && c1 == 'r') { emit_vowel({0x0251, 0x0279}); i += 2; continue; }
            if (c0 == 'o' && c1 == 'r') { emit_vowel({0x0254, 0x0279}); i += 2; continue; }
            if ((c0 == 'e' || c0 == 'i' || c0 == 'u') && c1 == 'r') {
                if (i + 2 == n && stressed) {
                    append_phoneme_u32(tts, {0x0259, 0x0279}, out);
                } else {
                    emit_vowel({0x025C, 0x0279});
                }
                i += 2;
                continue;
            }
            if (c0 == c1 && c0 != 'e' && c0 != 'o') {
                // Doubled consonant: advance past the first letter so it emits once.
                ++i;
                continue;
            }
        }

        const char c = w[i];
        const char next_c = (i + 1 < n) ? w[i + 1] : '\0';
        if (c == 'e' && i + 1 == n && n >= 3 && stressed) {
            if (w[n - 2] == 'l' && !(w[n - 3] == 'a' || w[n - 3] == 'e' || w[n - 3] == 'i' || w[n - 3] == 'o' || w[n - 3] == 'u')) {
                // Final "-le" syllable: e.g. "table" -> schwa before l was handled or insert schwa
                if (!out.empty() && last_cp(tts, out) == 'l') {
                    const int32_t l_id = out.back();
                    out.pop_back();
                    append_phoneme_u32(tts, {0x0259}, out);
                    out.push_back(l_id);
                }
            }
            ++i;
            continue;
        }

        const bool use_long = (magic_e && i == n - 3) || (i + 1 == n && (c == 'i' || c == 'o' || c == 'y'));
        switch (c) {
            case 'a':
                if (i + 1 == n && stressed) append_phoneme_u32(tts, {0x0259}, out);
                else emit_vowel({static_cast<uint32_t>(use_long ? 'A' : 0x00E6)});
                break;
            case 'e':
                emit_vowel({static_cast<uint32_t>(use_long ? 'i' : 0x025B)});
                break;
            case 'i':
                emit_vowel({static_cast<uint32_t>(use_long ? 'I' : 0x026A)});
                break;
            case 'o':
                emit_vowel({static_cast<uint32_t>(use_long ? 'O' : 0x0251)});
                break;
            case 'u':
                if (use_long) emit_vowel({'j', 'u'});
                else emit_vowel({0x028C});
                break;
            case 'y':
                if (i == 0) append_phoneme_u32(tts, {'j'}, out);
                else if (i + 1 == n && stressed) append_phoneme_u32(tts, {'i'}, out);
                else emit_vowel({static_cast<uint32_t>(use_long ? 'I' : 0x026A)});
                break;
            case 'b': append_phoneme_u32(tts, {'b'}, out); break;
            case 'c':
                append_phoneme_u32(tts, {static_cast<uint32_t>((next_c == 'e' || next_c == 'i' || next_c == 'y') ? 's' : 'k')}, out);
                break;
            case 'd': append_phoneme_u32(tts, {'d'}, out); break;
            case 'f': append_phoneme_u32(tts, {'f'}, out); break;
            case 'g':
                append_phoneme_u32(tts, {static_cast<uint32_t>((next_c == 'e' || next_c == 'i' || next_c == 'y') ? 0x02A4 : 0x0261)}, out);
                break;
            case 'h': append_phoneme_u32(tts, {'h'}, out); break;
            case 'j': append_phoneme_u32(tts, {0x02A4}, out); break;
            case 'k': append_phoneme_u32(tts, {'k'}, out); break;
            case 'l': append_phoneme_u32(tts, {'l'}, out); break;
            case 'm': append_phoneme_u32(tts, {'m'}, out); break;
            case 'n': append_phoneme_u32(tts, {'n'}, out); break;
            case 'p': append_phoneme_u32(tts, {'p'}, out); break;
            case 'q': append_phoneme_u32(tts, {'k'}, out); break;
            case 'r': append_phoneme_u32(tts, {0x0279}, out); break;
            case 's': append_phoneme_u32(tts, {'s'}, out); break;
            case 't': append_phoneme_u32(tts, {'t'}, out); break;
            case 'v': append_phoneme_u32(tts, {'v'}, out); break;
            case 'w': append_phoneme_u32(tts, {'w'}, out); break;
            case 'x':
                if (i == 0) append_phoneme_u32(tts, {'z'}, out);
                else append_phoneme_u32(tts, {'k', 's'}, out);
                break;
            case 'z': append_phoneme_u32(tts, {'z'}, out); break;
            default: break;
        }
        ++i;
    }
}

std::string to_ascii_lower(const std::string & s) {
    std::string r = s;
    for (char & c : r) {
        if (c >= 'A' && c <= 'Z') {
            c = static_cast<char>(c - 'A' + 'a');
        }
    }
    return r;
}

bool is_all_ascii_upper(const std::string & s) {
    bool has_alpha = false;
    for (char c : s) {
        if (c >= 'a' && c <= 'z') return false;
        if (c >= 'A' && c <= 'Z') has_alpha = true;
    }
    return has_alpha;
}

bool has_ascii_vowel(const std::string & s) {
    for (char c : s) {
        const char l = static_cast<char>(std::tolower(static_cast<unsigned char>(c)));
        if (l == 'a' || l == 'e' || l == 'i' || l == 'o' || l == 'u' || l == 'y') {
            return true;
        }
    }
    return false;
}

bool try_lookup_known(const pp_tts & tts, const std::string & word, homograph_hint hint, std::vector<int32_t> & out) {
    lex_match m = lookup_lex_raw(tts, word);
    if (m.found) {
        select_homograph(m, hint, out);
        return true;
    }
    const std::string low = to_ascii_lower(word);
    if (low != word) {
        m = lookup_lex_raw(tts, low);
        if (m.found) {
            select_homograph(m, hint, out);
            return true;
        }
    }
    return false;
}

bool try_morphological_stem(const pp_tts & tts, const std::string & low, homograph_hint hint, std::vector<int32_t> & out) {
    const size_t n = low.size();
    if (n >= 3 && low.back() == 's') {
        if ((n >= 3 && low.compare(n - 2, 2, "'s") == 0) && try_lookup_known(tts, low.substr(0, n - 2), hint, out)) {
            apply_suffix_s(tts, out);
            return true;
        }
        if (n >= 4 && low.compare(n - 2, 2, "ss") != 0 && try_lookup_known(tts, low.substr(0, n - 1), hint, out)) {
            apply_suffix_s(tts, out);
            return true;
        }
        if (n >= 5 && low.compare(n - 3, 3, "ies") == 0 && try_lookup_known(tts, low.substr(0, n - 3) + "y", hint, out)) {
            apply_suffix_s(tts, out);
            return true;
        }
        if (n >= 5 && low.compare(n - 2, 2, "es") == 0 && try_lookup_known(tts, low.substr(0, n - 2), hint, out)) {
            apply_suffix_s(tts, out);
            return true;
        }
    }
    if (n >= 3 && low.compare(n - 2, 2, "s'") == 0) {
        if (try_lookup_known(tts, low.substr(0, n - 1), hint, out)) {
            return true;
        }
        if (try_lookup_known(tts, low.substr(0, n - 2), hint, out)) {
            apply_suffix_s(tts, out);
            return true;
        }
    }
    if (n >= 4 && low.back() == 'd') {
        if (low.compare(n - 2, 2, "dd") != 0 && try_lookup_known(tts, low.substr(0, n - 1), homograph_hint::verb, out)) {
            apply_suffix_ed(tts, out);
            return true;
        }
        if (n >= 5 && low.compare(n - 2, 2, "ed") == 0 && low.compare(n - 3, 3, "eed") != 0) {
            if (try_lookup_known(tts, low.substr(0, n - 2), homograph_hint::verb, out)) {
                apply_suffix_ed(tts, out);
                return true;
            }
            if (low[n - 3] == 'i' && try_lookup_known(tts, low.substr(0, n - 3) + "y", homograph_hint::verb, out)) {
                apply_suffix_ed(tts, out);
                return true;
            }
            if (n >= 6 && low[n - 3] == low[n - 4] && try_lookup_known(tts, low.substr(0, n - 3), homograph_hint::verb, out)) {
                apply_suffix_ed(tts, out);
                return true;
            }
        }
    }
    if (n >= 5 && low.compare(n - 3, 3, "ing") == 0) {
        if (n >= 6 && try_lookup_known(tts, low.substr(0, n - 3), homograph_hint::verb, out)) {
            apply_suffix_ing(tts, out);
            return true;
        }
        if (try_lookup_known(tts, low.substr(0, n - 3) + "e", homograph_hint::verb, out)) {
            apply_suffix_ing(tts, out);
            return true;
        }
        if (n >= 6 && low[n - 4] == low[n - 5] && try_lookup_known(tts, low.substr(0, n - 4), homograph_hint::verb, out)) {
            apply_suffix_ing(tts, out);
            return true;
        }
        if (n >= 7 && low.compare(n - 5, 5, "cking") == 0 && try_lookup_known(tts, low.substr(0, n - 4), homograph_hint::verb, out)) {
            apply_suffix_ing(tts, out);
            return true;
        }
    }
    if (n >= 5 && low.compare(n - 2, 2, "ly") == 0) {
        if (low[n - 3] == 'i' && try_lookup_known(tts, low.substr(0, n - 3) + "y", homograph_hint::adj, out)) {
            if (!out.empty() && last_cp(tts, out) == 'i') out.pop_back();
            append_phoneme_u32(tts, {0x0259, 'l', 'i'}, out);
            return true;
        }
        if (try_lookup_known(tts, low.substr(0, n - 2), homograph_hint::adj, out)) {
            append_phoneme_u32(tts, {'l', 'i'}, out);
            return true;
        }
    }
    if (n >= 5 && low.compare(n - 2, 2, "er") == 0) {
        if (low[n - 3] == 'i' && try_lookup_known(tts, low.substr(0, n - 3) + "y", homograph_hint::none, out)) {
            append_phoneme_u32(tts, {0x0259, 0x0279}, out);
            return true;
        }
        if (try_lookup_known(tts, low.substr(0, n - 2), homograph_hint::none, out) ||
            try_lookup_known(tts, low.substr(0, n - 1), homograph_hint::none, out) ||
            (n >= 6 && low[n - 3] == low[n - 4] && try_lookup_known(tts, low.substr(0, n - 3), homograph_hint::none, out))) {
            append_phoneme_u32(tts, {0x0259, 0x0279}, out);
            return true;
        }
    }
    if (n >= 6 && low.compare(n - 3, 3, "est") == 0) {
        if (low[n - 4] == 'i' && try_lookup_known(tts, low.substr(0, n - 4) + "y", homograph_hint::adj, out)) {
            append_phoneme_u32(tts, {0x1D7B, 's', 't'}, out);
            return true;
        }
        if (try_lookup_known(tts, low.substr(0, n - 3), homograph_hint::adj, out) ||
            try_lookup_known(tts, low.substr(0, n - 2), homograph_hint::adj, out) ||
            (n >= 7 && low[n - 4] == low[n - 5] && try_lookup_known(tts, low.substr(0, n - 4), homograph_hint::adj, out))) {
            append_phoneme_u32(tts, {0x1D7B, 's', 't'}, out);
            return true;
        }
    }
    if (n >= 7 && low.compare(n - 4, 4, "ness") == 0 && try_lookup_known(tts, low.substr(0, n - 4), homograph_hint::adj, out)) {
        append_phoneme_u32(tts, {'n', 0x0259, 's'}, out);
        return true;
    }
    if (n >= 7 && low.compare(n - 4, 4, "ment") == 0 && try_lookup_known(tts, low.substr(0, n - 4), homograph_hint::verb, out)) {
        append_phoneme_u32(tts, {'m', 0x0259, 'n', 't'}, out);
        return true;
    }
    if (n >= 7 && low.compare(n - 4, 4, "less") == 0 && try_lookup_known(tts, low.substr(0, n - 4), homograph_hint::noun, out)) {
        append_phoneme_u32(tts, {'l', 0x0259, 's'}, out);
        return true;
    }
    if (n >= 6 && low.compare(n - 3, 3, "ful") == 0 && try_lookup_known(tts, low.substr(0, n - 3), homograph_hint::noun, out)) {
        append_phoneme_u32(tts, {'f', 0x0259, 'l'}, out);
        return true;
    }

    static const char * const prefixes[] = {"un", "re", "pre", "non", "mis", "sub", "over", "under", "inter", "multi"};
    for (const char * pre : prefixes) {
        const size_t plen = std::strlen(pre);
        if (n >= plen + 4 && low.compare(0, plen, pre) == 0) {
            std::vector<int32_t> pre_ph;
            std::vector<int32_t> rest_ph;
            const std::string rest = low.substr(plen);
            if (try_lookup_known(tts, pre, homograph_hint::none, pre_ph) &&
                (try_lookup_known(tts, rest, hint, rest_ph) || try_morphological_stem(tts, rest, hint, rest_ph))) {
                const auto pri_it = tts.cp_to_id.find(0x02C8);
                const auto sec_it = tts.cp_to_id.find(0x02CC);
                if (pri_it != tts.cp_to_id.end() && sec_it != tts.cp_to_id.end()) {
                    for (int32_t & id : pre_ph) {
                        if (id == pri_it->second) id = sec_it->second;
                    }
                }
                out = std::move(pre_ph);
                out.insert(out.end(), rest_ph.begin(), rest_ph.end());
                return true;
            }
        }
    }
    return false;
}

std::string int_under_1000_to_words(uint64_t v) {
    static const char * const ones[] = {
        "zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine",
        "ten", "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen",
        "seventeen", "eighteen", "nineteen",
    };
    static const char * const tens[] = {
        "", "", "twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety",
    };
    std::string out;
    if (v >= 100) {
        out += ones[v / 100];
        out += " hundred";
        v %= 100;
        if (v > 0) out += ' ';
    }
    if (v >= 20) {
        out += tens[v / 10];
        if (v % 10 != 0) {
            out += ' ';
            out += ones[v % 10];
        }
    } else if (v > 0 || out.empty()) {
        out += ones[v];
    }
    return out;
}

std::string uint_to_english_words(const std::string & digits) {
    static const char * const digit_names[] = {
        "zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine",
    };
    if (digits.empty()) return "";
    if ((digits.size() > 1 && digits[0] == '0') || digits.size() > 15) {
        std::string spelled;
        for (size_t i = 0; i < digits.size(); ++i) {
            if (i > 0) spelled += ' ';
            spelled += digit_names[digits[i] - '0'];
        }
        return spelled;
    }
    uint64_t val = 0;
    for (char c : digits) {
        val = val * 10u + static_cast<uint64_t>(c - '0');
    }
    if (val == 0) {
        return "zero";
    }
    // Four-digit year heuristic (1100..2099 excluding X000..X009).
    if (digits.size() == 4 && val >= 1100 && val <= 2099 && (val % 1000 >= 10)) {
        const uint64_t hi = val / 100;
        const uint64_t lo = val % 100;
        if (lo == 0) {
            return int_under_1000_to_words(hi) + " hundred";
        }
        if (lo < 10) {
            return int_under_1000_to_words(hi) + " oh " + int_under_1000_to_words(lo);
        }
        return int_under_1000_to_words(hi) + " " + int_under_1000_to_words(lo);
    }
    struct scale_unit { uint64_t div; const char * name; };
    static const scale_unit scales[] = {
        {1000000000000ULL, " trillion"},
        {1000000000ULL,    " billion"},
        {1000000ULL,       " million"},
        {1000ULL,          " thousand"},
        {1ULL,             ""},
    };
    std::string res;
    for (const auto & sc : scales) {
        if (val >= sc.div) {
            const uint64_t chunk = val / sc.div;
            val %= sc.div;
            if (!res.empty()) res += ' ';
            res += int_under_1000_to_words(chunk);
            res += sc.name;
        }
    }
    return res;
}

bool decode_utf8_one(const char * s, size_t len, size_t & pos, uint32_t & cp) {
    if (pos >= len) return false;
    const uint8_t b0 = static_cast<uint8_t>(s[pos++]);
    if (b0 < 0x80u) {
        cp = b0;
        return true;
    }
    if ((b0 & 0xE0u) == 0xC0u && pos < len) {
        const uint8_t b1 = static_cast<uint8_t>(s[pos]);
        if ((b1 & 0xC0u) == 0x80u) {
            pos += 1;
            cp = ((b0 & 0x1Fu) << 6) | (b1 & 0x3Fu);
            return true;
        }
    } else if ((b0 & 0xF0u) == 0xE0u && pos + 1 < len) {
        const uint8_t b1 = static_cast<uint8_t>(s[pos]);
        const uint8_t b2 = static_cast<uint8_t>(s[pos + 1]);
        if ((b1 & 0xC0u) == 0x80u && (b2 & 0xC0u) == 0x80u) {
            pos += 2;
            cp = ((b0 & 0x0Fu) << 12) | ((b1 & 0x3Fu) << 6) | (b2 & 0x3Fu);
            return true;
        }
    } else if ((b0 & 0xF8u) == 0xF0u && pos + 2 < len) {
        const uint8_t b1 = static_cast<uint8_t>(s[pos]);
        const uint8_t b2 = static_cast<uint8_t>(s[pos + 1]);
        const uint8_t b3 = static_cast<uint8_t>(s[pos + 2]);
        if ((b1 & 0xC0u) == 0x80u && (b2 & 0xC0u) == 0x80u && (b3 & 0xC0u) == 0x80u) {
            pos += 3;
            cp = ((b0 & 0x07u) << 18) | ((b1 & 0x3Fu) << 12) | ((b2 & 0x3Fu) << 6) | (b3 & 0x3Fu);
            return true;
        }
    }
    cp = 0xFFFDu;
    return true;
}

struct g2p_item {
    bool                 is_punct = false;
    uint32_t             punct_cp = 0;
    std::string          word;
    std::vector<int32_t> phonemes;
};

void tokenize_english_text(const char * utf8, size_t len, std::vector<g2p_item> & items, bool & clause_all_caps) {
    items.clear();
    // Normalise UTF-8 stream to ASCII letters, digits, apostrophes and Kokoro punctuation.
    wiped_vec<uint32_t> cps_buf;
    auto & cps = cps_buf.v;
    cps.reserve(len);
    size_t pos = 0;
    size_t upper_cnt = 0;
    size_t lower_cnt = 0;
    while (pos < len) {
        uint32_t cp = 0;
        decode_utf8_one(utf8, len, pos, cp);
        if (cp == 0x2018 || cp == 0x2019 || cp == 0x02BC) cp = '\'';
        else if (cp == 0x2013 || cp == 0x2014) cp = 0x2014;
        else if (cp == 0x201C || cp == 0x201D) cp = '"';
        else if (cp >= 0x00C0 && cp <= 0x00C5) cp = 'A';
        else if (cp >= 0x00E0 && cp <= 0x00E5) cp = 'a';
        else if (cp >= 0x00C8 && cp <= 0x00CB) cp = 'E';
        else if (cp >= 0x00E8 && cp <= 0x00EB) cp = 'e';
        else if (cp >= 0x00CC && cp <= 0x00CF) cp = 'I';
        else if (cp >= 0x00EC && cp <= 0x00EF) cp = 'i';
        else if (cp >= 0x00D2 && cp <= 0x00D6) cp = 'O';
        else if (cp >= 0x00F2 && cp <= 0x00F6) cp = 'o';
        else if (cp >= 0x00D9 && cp <= 0x00DC) cp = 'U';
        else if (cp >= 0x00F9 && cp <= 0x00FC) cp = 'u';
        else if (cp == 0x00D1) cp = 'N';
        else if (cp == 0x00F1) cp = 'n';
        else if (cp == 0x00C7) cp = 'C';
        else if (cp == 0x00E7) cp = 'c';

        if (cp >= 'A' && cp <= 'Z') ++upper_cnt;
        else if (cp >= 'a' && cp <= 'z') ++lower_cnt;
        cps.push_back(cp);
    }
    clause_all_caps = (upper_cnt >= 4 && lower_cnt == 0);

    auto push_words = [&](const std::string & phrase) {
        size_t a = 0;
        while (a < phrase.size()) {
            while (a < phrase.size() && phrase[a] == ' ') ++a;
            size_t b = a;
            while (b < phrase.size() && phrase[b] != ' ') ++b;
            if (b > a) {
                g2p_item it;
                it.word = phrase.substr(a, b - a);
                items.push_back(std::move(it));
            }
            a = b;
        }
    };

    size_t i = 0;
    const size_t n = cps.size();
    while (i < n) {
        const uint32_t c = cps[i];
        if (c <= ' ' || c == '\t' || c == '\r' || c == '\n') {
            ++i;
            continue;
        }
        if (c == ';' || c == ':' || c == ',' || c == '.' || c == '!' || c == '?' ||
            c == 0x2014 || c == 0x2026 || c == '"' || c == '(' || c == ')') {
            if (c == '.' && i + 2 < n && cps[i + 1] == '.' && cps[i + 2] == '.') {
                g2p_item it;
                it.is_punct = true;
                it.punct_cp = 0x2026;
                items.push_back(std::move(it));
                i += 3;
                continue;
            }
            g2p_item it;
            it.is_punct = true;
            it.punct_cp = c;
            items.push_back(std::move(it));
            ++i;
            continue;
        }
        if (c == '%') { push_words("percent"); ++i; continue; }
        if (c == '&') { push_words("and"); ++i; continue; }
        if (c == '+') { push_words("plus"); ++i; continue; }
        if (c == '@') { push_words("at"); ++i; continue; }
        if ((c == '$' || c == 0x00A3 || c == 0x20AC) && i + 1 < n && cps[i + 1] >= '0' && cps[i + 1] <= '9') {
            const char * major_s = (c == '$') ? "dollar" : (c == 0x00A3 ? "pound" : "euro");
            const char * major_p = (c == '$') ? "dollars" : (c == 0x00A3 ? "pounds" : "euros");
            const char * minor_s = (c == 0x00A3) ? "penny" : "cent";
            const char * minor_p = (c == 0x00A3) ? "pence" : "cents";
            ++i;
            std::string whole;
            while (i < n && ((cps[i] >= '0' && cps[i] <= '9') || cps[i] == ',')) {
                if (cps[i] != ',') whole.push_back(static_cast<char>(cps[i]));
                ++i;
            }
            std::string frac;
            if (i + 1 < n && cps[i] == '.' && cps[i + 1] >= '0' && cps[i + 1] <= '9') {
                ++i;
                while (i < n && cps[i] >= '0' && cps[i] <= '9') {
                    frac.push_back(static_cast<char>(cps[i]));
                    ++i;
                }
            }
            push_words(uint_to_english_words(whole));
            push_words(whole == "1" ? major_s : major_p);
            if (!frac.empty() && frac.size() <= 2) {
                if (frac.size() == 1) frac.push_back('0');
                const int cents = (frac[0] - '0') * 10 + (frac[1] - '0');
                if (cents > 0) {
                    push_words("and");
                    push_words(int_under_1000_to_words(static_cast<uint64_t>(cents)));
                    push_words(cents == 1 ? minor_s : minor_p);
                }
            }
            continue;
        }
        if (c >= '0' && c <= '9') {
            std::string digits;
            while (i < n && ((cps[i] >= '0' && cps[i] <= '9') || (cps[i] == ',' && i + 1 < n && cps[i + 1] >= '0' && cps[i + 1] <= '9'))) {
                if (cps[i] != ',') digits.push_back(static_cast<char>(cps[i]));
                ++i;
            }
            if (i + 1 < n && cps[i] == '.' && cps[i + 1] >= '0' && cps[i + 1] <= '9') {
                ++i;
                std::string frac;
                while (i < n && cps[i] >= '0' && cps[i] <= '9') {
                    frac.push_back(static_cast<char>(cps[i]));
                    ++i;
                }
                push_words(uint_to_english_words(digits));
                push_words("point");
                for (char fc : frac) {
                    push_words(uint_to_english_words(std::string(1, fc)));
                }
                continue;
            }
            // Ordinal suffix (1st, 2nd, 3rd, 4th..).
            if (i + 1 < n && std::isalpha(static_cast<int>(cps[i])) && std::isalpha(static_cast<int>(cps[i + 1]))) {
                const char s0 = static_cast<char>(std::tolower(static_cast<int>(cps[i])));
                const char s1 = static_cast<char>(std::tolower(static_cast<int>(cps[i + 1])));
                const bool end_ok = (i + 2 >= n || !std::isalpha(static_cast<int>(cps[i + 2])));
                if (end_ok && ((s0 == 's' && s1 == 't') || (s0 == 'n' && s1 == 'd') || (s0 == 'r' && s1 == 'd') || (s0 == 't' && s1 == 'h'))) {
                    i += 2;
                    std::string card = uint_to_english_words(digits);
                    const size_t sp = card.rfind(' ');
                    const std::string head = sp == std::string::npos ? "" : card.substr(0, sp + 1);
                    const std::string last = sp == std::string::npos ? card : card.substr(sp + 1);
                    std::string ord = last;
                    if (last == "one") ord = "first";
                    else if (last == "two") ord = "second";
                    else if (last == "three") ord = "third";
                    else if (last == "five") ord = "fifth";
                    else if (last == "eight") ord = "eighth";
                    else if (last == "nine") ord = "ninth";
                    else if (last == "twelve") ord = "twelfth";
                    else if (last.size() > 1 && last.back() == 'y') ord = last.substr(0, last.size() - 1) + "ieth";
                    else ord = last + "th";
                    push_words(head + ord);
                    continue;
                }
            }
            push_words(uint_to_english_words(digits));
            continue;
        }
        if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')) {
            std::string word;
            while (i < n) {
                const uint32_t wc = cps[i];
                const bool is_let = (wc >= 'A' && wc <= 'Z') || (wc >= 'a' && wc <= 'z');
                const bool is_apo = (wc == '\'' && !word.empty() && i + 1 < n &&
                                     ((cps[i + 1] >= 'A' && cps[i + 1] <= 'Z') || (cps[i + 1] >= 'a' && cps[i + 1] <= 'z')));
                if (!is_let && !is_apo) {
                    if (wc == '\'' && !word.empty() && (word.back() == 's' || word.back() == 'S')) {
                        word.push_back('\'');
                        ++i;
                    }
                    break;
                }
                // Split CamelCase boundaries (e.g. "ProsePlow" -> "Prose", "Plow") when lower precedes Upper+lower.
                if (is_let && wc >= 'A' && wc <= 'Z' && word.size() >= 2 &&
                    word.back() >= 'a' && word.back() <= 'z' &&
                    i + 1 < n && cps[i + 1] >= 'a' && cps[i + 1] <= 'z') {
                    break;
                }
                word.push_back(static_cast<char>(wc));
                ++i;
            }
            if (!word.empty()) {
                g2p_item it;
                it.word = std::move(word);
                items.push_back(std::move(it));
            }
            continue;
        }
        ++i;
    }
}

homograph_hint infer_homograph_hint(const std::vector<g2p_item> & items, size_t idx) {
    if (idx == 0) {
        return homograph_hint::none;
    }
    const g2p_item & prev = items[idx - 1];
    if (prev.is_punct) {
        return homograph_hint::none;
    }
    const std::string p = to_ascii_lower(prev.word);
    if (p == "to" || p == "will" || p == "would" || p == "can" || p == "could" ||
        p == "shall" || p == "should" || p == "may" || p == "might" || p == "must" ||
        p == "do" || p == "does" || p == "did" || p == "please") {
        return homograph_hint::verb;
    }
    if (p == "have" || p == "has" || p == "had" || p == "having" ||
        p == "was" || p == "were" || p == "been" || p == "being" || p == "got") {
        return homograph_hint::past;
    }
    if (p == "the" || p == "a" || p == "an" || p == "this" || p == "that" ||
        p == "these" || p == "those" || p == "my" || p == "your" || p == "our" ||
        p == "their" || p == "its" || p == "his" || p == "her" || p == "each" || p == "every") {
        if (idx + 1 < items.size() && !items[idx + 1].is_punct) {
            return homograph_hint::adj;
        }
        return homograph_hint::noun;
    }
    return homograph_hint::none;
}

void phonemize_single_word(
    const pp_tts &        tts,
    const std::string &   raw_word,
    bool                  clause_all_caps,
    bool                  has_next_word,
    homograph_hint        hint,
    std::vector<int32_t> & out) {
    out.clear();
    const std::string word = clause_all_caps ? to_ascii_lower(raw_word) : raw_word;
    const std::string low  = to_ascii_lower(word);

    // Special function words that do not depend on next-word vowel onset (those are adjusted in pass 2).
    if (low == "a") {
        if (word == "A" && !has_next_word) {
            append_phoneme_u32(tts, {0x02C8, 'A'}, out);
        } else {
            append_phoneme_u32(tts, {0x0250}, out);
        }
        return;
    }
    if (low == "an" && (word != "AN" || clause_all_caps)) {
        append_phoneme_u32(tts, {0x0250, 'n'}, out);
        return;
    }
    if (word == "I") {
        append_phoneme_u32(tts, {0x02CC, 'I'}, out);
        return;
    }
    if (low == "in" && (word != "IN" || clause_all_caps)) {
        if (has_next_word) append_phoneme_u32(tts, {0x026A, 'n'}, out);
        else append_phoneme_u32(tts, {0x02C8, 0x026A, 'n'}, out);
        return;
    }

    // Check all-caps initialism rules in mixed-case prose.
    if (!clause_all_caps && word.size() >= 2 && is_all_ascii_upper(word)) {
        // Pluralised initialism such as "APIs", "CPUs", "URLs" (handled below if ends with 's').
        const lex_match exact_m = lookup_lex_raw(tts, word);
        if (exact_m.found) {
            if (exact_m.noun_is_acronym) {
                if (spell_initialism(tts, word, out)) {
                    return;
                }
            }
            select_homograph(exact_m, hint, out);
            return;
        }
        if (word.size() <= 5 || !has_ascii_vowel(word)) {
            if (spell_initialism(tts, word, out)) {
                return;
            }
        }
    }

    // Pluralised initialisms like "APIs", "URLs", "ID's", "CPUs".
    if (!clause_all_caps && word.size() >= 3 && word.back() == 's') {
        const size_t stem_len = (word.size() >= 4 && word[word.size() - 2] == '\'') ? (word.size() - 2) : (word.size() - 1);
        const std::string stem = word.substr(0, stem_len);
        if (stem.size() >= 2 && stem.size() <= 5 && is_all_ascii_upper(stem)) {
            if (spell_initialism(tts, stem, out)) {
                apply_suffix_s(tts, out);
                return;
            }
        }
    }

    // Exact or lowercase lexicon lookup.
    lex_match m = lookup_lex_raw(tts, word);
    if (m.found && (!m.noun_is_acronym || clause_all_caps)) {
        select_homograph(m, hint, out);
        return;
    }
    if (low != word) {
        m = lookup_lex_raw(tts, low);
        if (m.found) {
            select_homograph(m, hint, out);
            return;
        }
    }

    // Morphological suffix/prefix stripping against the lexicon.
    if (try_morphological_stem(tts, low, hint, out)) {
        return;
    }

    // Common clitic suffixes on OOV names/words (e.g. "Kokoro's", "Qwen'll").
    const size_t apo = low.find('\'');
    if (apo != std::string::npos && apo > 0) {
        const std::string base   = word.substr(0, apo);
        const std::string clitic = low.substr(apo);
        phonemize_single_word(tts, base, clause_all_caps, true, homograph_hint::none, out);
        if (!out.empty()) {
            if (clitic == "'s") apply_suffix_s(tts, out);
            else if (clitic == "'d") apply_suffix_ed(tts, out);
            else if (clitic == "'ll") append_phoneme_u32(tts, {0x0259, 'l'}, out);
            else if (clitic == "'ve") append_phoneme_u32(tts, {'v'}, out);
            else if (clitic == "'re") append_phoneme_u32(tts, {0x0259, 0x0279}, out);
            else if (clitic == "'m") append_phoneme_u32(tts, {'m'}, out);
            return;
        }
    }

    // Clean English grapheme-to-phoneme fallback.
    fallback_english_lts(tts, low, out);
}

// =================================================================================================
// Neural network execution helpers (ggml + float32 stages, bounded 32 MiB scratch arena)
// =================================================================================================

bool run_albert_and_encoder(
    const pp_tts &       tts,
    pp_speech::cpu_runner & runner,
    std::vector<uint8_t> & arena,
    const int32_t *      framed_ids,
    int                  T,
    float *              out_d_en_tm, // (T, 512) time-major
    bool &               aborted,
    std::string &        err) {
    wiped_vec<float> cur;
    wiped_vec<float> ffn_buf;
    cur.v.resize(static_cast<size_t>(T) * 768u);
    ffn_buf.v.resize(static_cast<size_t>(T) * 2048u);

    // 1. Embeddings -> LayerNorm(128) -> Linear(128 -> 768).
    {
        ggml_init_params p = {arena.size(), arena.data(), false};
        ggml_context * gctx = ggml_init(p);
        if (gctx == nullptr) { err = "failed to init ALBERT embedding context"; return false; }

        ggml_tensor * ids_t = ggml_new_tensor_1d(gctx, GGML_TYPE_I32, T);
        ggml_tensor * pos_t = ggml_new_tensor_1d(gctx, GGML_TYPE_I32, T);
        ggml_tensor * typ_t = ggml_new_tensor_1d(gctx, GGML_TYPE_I32, 1);
        std::memcpy(ids_t->data, framed_ids, static_cast<size_t>(T) * sizeof(int32_t));
        auto * pos_ptr = static_cast<int32_t *>(pos_t->data);
        for (int i = 0; i < T; ++i) pos_ptr[i] = i;
        *static_cast<int32_t *>(typ_t->data) = 0;

        ggml_tensor * w_emb = ggml_get_rows(gctx, tts.bert_word_emb, ids_t); // (128, T)
        ggml_tensor * p_emb = ggml_get_rows(gctx, tts.bert_pos_emb,  pos_t); // (128, T)
        ggml_tensor * t_emb = ggml_get_rows(gctx, tts.bert_type_emb, typ_t); // (128, 1)
        ggml_tensor * x = ggml_add(gctx, ggml_add(gctx, w_emb, p_emb), t_emb);
        x = ggml_add(gctx, ggml_mul(gctx, ggml_norm(gctx, x, tts.bert_ln_eps), tts.bert_emb_ln_w), tts.bert_emb_ln_b);
        x = ggml_add(gctx, ggml_mul_mat(gctx, tts.bert_map_in_w, x), tts.bert_map_in_b); // (768, T)

        ggml_cgraph * gf = ggml_new_graph(gctx);
        ggml_build_forward_expand(gf, x);
        const bool ok = runner.compute(gf, &aborted, err);
        if (ok) {
            std::memcpy(cur.v.data(), x->data, cur.v.size() * sizeof(float));
        }
        ggml_free(gctx);
        if (!ok) return false;
    }

    // 2. Twelve shared ALBERT transformer iterations (exact float32 gelu_new).
    const float attn_scale = 1.0f / 8.0f; // 1 / sqrt(64)
    for (int layer = 0; layer < 12; ++layer) {
        {
            ggml_init_params p = {arena.size(), arena.data(), false};
            ggml_context * gctx = ggml_init(p);
            if (gctx == nullptr) { err = "failed to init ALBERT attention context"; return false; }

            ggml_tensor * x_in = ggml_new_tensor_2d(gctx, GGML_TYPE_F32, 768, T);
            std::memcpy(x_in->data, cur.v.data(), cur.v.size() * sizeof(float));

            ggml_tensor * q = ggml_add(gctx, ggml_mul_mat(gctx, tts.bert_q_w, x_in), tts.bert_q_b);
            ggml_tensor * k = ggml_add(gctx, ggml_mul_mat(gctx, tts.bert_k_w, x_in), tts.bert_k_b);
            ggml_tensor * v = ggml_add(gctx, ggml_mul_mat(gctx, tts.bert_v_w, x_in), tts.bert_v_b);

            ggml_tensor * qh = ggml_permute(gctx, ggml_reshape_3d(gctx, q, 64, 12, T), 0, 2, 1, 3); // (64, T, 12)
            ggml_tensor * kh = ggml_permute(gctx, ggml_reshape_3d(gctx, k, 64, 12, T), 0, 2, 1, 3); // (64, T, 12)
            ggml_tensor * vh = ggml_cont(gctx, ggml_transpose(gctx, ggml_permute(gctx, ggml_reshape_3d(gctx, v, 64, 12, T), 0, 2, 1, 3))); // (T, 64, 12)

            ggml_tensor * kq   = ggml_mul_mat(gctx, kh, qh); // (T, T, 12)
            ggml_tensor * prob = ggml_soft_max_ext(gctx, kq, nullptr, attn_scale, 0.0f);
            ggml_tensor * attn = ggml_mul_mat(gctx, vh, prob); // (64, T, 12)
            ggml_tensor * cat  = ggml_reshape_2d(gctx, ggml_cont(gctx, ggml_permute(gctx, attn, 0, 2, 1, 3)), 768, T);
            ggml_tensor * proj = ggml_add(gctx, ggml_mul_mat(gctx, tts.bert_dense_w, cat), tts.bert_dense_b);
            ggml_tensor * mid  = ggml_add(gctx,
                ggml_mul(gctx, ggml_norm(gctx, ggml_add(gctx, x_in, proj), tts.bert_ln_eps), tts.bert_attn_ln_w),
                tts.bert_attn_ln_b);

            ggml_cgraph * gf = ggml_new_graph(gctx);
            ggml_build_forward_expand(gf, mid);
            const bool ok = runner.compute(gf, &aborted, err);
            if (ok) {
                std::memcpy(cur.v.data(), mid->data, cur.v.size() * sizeof(float));
            }
            ggml_free(gctx);
            if (!ok) return false;
        }
        {
            ggml_init_params p = {arena.size(), arena.data(), false};
            ggml_context * gctx = ggml_init(p);
            if (gctx == nullptr) { err = "failed to init ALBERT FFN input context"; return false; }

            ggml_tensor * mid_in = ggml_new_tensor_2d(gctx, GGML_TYPE_F32, 768, T);
            std::memcpy(mid_in->data, cur.v.data(), cur.v.size() * sizeof(float));
            ggml_tensor * ffn = ggml_add(gctx, ggml_mul_mat(gctx, tts.bert_ffn_w, mid_in), tts.bert_ffn_b); // (2048, T)

            ggml_cgraph * gf = ggml_new_graph(gctx);
            ggml_build_forward_expand(gf, ffn);
            const bool ok = runner.compute(gf, &aborted, err);
            if (ok) {
                const float * src_ffn = static_cast<const float *>(ffn->data);
                for (size_t idx = 0; idx < ffn_buf.v.size(); ++idx) {
                    ffn_buf.v[idx] = gelu_new_f32(src_ffn[idx]);
                }
            }
            ggml_free(gctx);
            if (!ok) return false;
        }
        {
            ggml_init_params p = {arena.size(), arena.data(), false};
            ggml_context * gctx = ggml_init(p);
            if (gctx == nullptr) { err = "failed to init ALBERT FFN output context"; return false; }

            ggml_tensor * mid_in = ggml_new_tensor_2d(gctx, GGML_TYPE_F32, 768, T);
            ggml_tensor * act_in = ggml_new_tensor_2d(gctx, GGML_TYPE_F32, 2048, T);
            std::memcpy(mid_in->data, cur.v.data(), cur.v.size() * sizeof(float));
            std::memcpy(act_in->data, ffn_buf.v.data(), ffn_buf.v.size() * sizeof(float));

            ggml_tensor * fout = ggml_add(gctx, ggml_mul_mat(gctx, tts.bert_ffn_out_w, act_in), tts.bert_ffn_out_b);
            ggml_tensor * out  = ggml_add(gctx,
                ggml_mul(gctx, ggml_norm(gctx, ggml_add(gctx, mid_in, fout), tts.bert_ln_eps), tts.bert_full_ln_w),
                tts.bert_full_ln_b);
            if (layer == 11) {
                out = ggml_add(gctx, ggml_mul_mat(gctx, tts.bert_enc_w, out), tts.bert_enc_b); // (512, T)
            }

            ggml_cgraph * gf = ggml_new_graph(gctx);
            ggml_build_forward_expand(gf, out);
            const bool ok = runner.compute(gf, &aborted, err);
            if (ok) {
                if (layer == 11) {
                    std::memcpy(out_d_en_tm, out->data, static_cast<size_t>(T) * 512u * sizeof(float));
                } else {
                    std::memcpy(cur.v.data(), out->data, cur.v.size() * sizeof(float));
                }
            }
            ggml_free(gctx);
            if (!ok) return false;
        }
    }
    return true;
}

// Evaluates a 1-layer bidirectional PyTorch LSTM (gate order i, f, g, o) on time-major input (L, D_in) -> time-major output (L, 2*H).
bool run_bilstm(
    const bilstm_weights & lstm,
    pp_speech::cpu_runner & runner,
    cancel_throttler &     cancel,
    std::vector<uint8_t> & arena,
    const float *          in_tm,
    size_t                 L,
    size_t                 D_in,
    size_t                 H,
    float *                out_tm,
    bool &                 aborted,
    std::string &          err) {
    const size_t G = 4 * H;
    wiped_vec<float> wx_f;
    wiped_vec<float> wx_r;
    wiped_vec<float> whh_f;
    wiped_vec<float> whh_r;
    wx_f.v.resize(L * G);
    wx_r.v.resize(L * G);
    whh_f.v.resize(G * H);
    whh_r.v.resize(G * H);

    // Tile W_ih * X if L is large so arena stays well within 32 MiB, and cast W_hh to F32 once.
    const size_t step_tile = 2048u;
    for (size_t t0 = 0; t0 < L; t0 += step_tile) {
        const size_t blk = std::min<size_t>(step_tile, L - t0);
        ggml_init_params p = {arena.size(), arena.data(), false};
        ggml_context * gctx = ggml_init(p);
        if (gctx == nullptr) { err = "failed to init BiLSTM GEMM context"; return false; }

        ggml_tensor * x_t = ggml_new_tensor_2d(gctx, GGML_TYPE_F32, static_cast<int64_t>(D_in), static_cast<int64_t>(blk));
        std::memcpy(x_t->data, in_tm + t0 * D_in, blk * D_in * sizeof(float));

        ggml_tensor * yf = ggml_mul_mat(gctx, lstm.w_ih_f, x_t);
        ggml_tensor * yr = ggml_mul_mat(gctx, lstm.w_ih_r, x_t);
        ggml_tensor * hf_cast = (t0 == 0 && lstm.w_hh_f->type != GGML_TYPE_F32) ? ggml_cast(gctx, lstm.w_hh_f, GGML_TYPE_F32) : nullptr;
        ggml_tensor * hr_cast = (t0 == 0 && lstm.w_hh_r->type != GGML_TYPE_F32) ? ggml_cast(gctx, lstm.w_hh_r, GGML_TYPE_F32) : nullptr;

        ggml_cgraph * gf = ggml_new_graph(gctx);
        ggml_build_forward_expand(gf, yf);
        ggml_build_forward_expand(gf, yr);
        if (hf_cast) ggml_build_forward_expand(gf, hf_cast);
        if (hr_cast) ggml_build_forward_expand(gf, hr_cast);

        const bool ok = runner.compute(gf, &aborted, err);
        if (ok) {
            std::memcpy(wx_f.v.data() + t0 * G, yf->data, blk * G * sizeof(float));
            std::memcpy(wx_r.v.data() + t0 * G, yr->data, blk * G * sizeof(float));
            if (t0 == 0) {
                std::memcpy(whh_f.v.data(), hf_cast ? hf_cast->data : lstm.w_hh_f->data, G * H * sizeof(float));
                std::memcpy(whh_r.v.data(), hr_cast ? hr_cast->data : lstm.w_hh_r->data, G * H * sizeof(float));
            }
        }
        ggml_free(gctx);
        if (!ok) return false;
    }

    wiped_vec<float> bf;
    wiped_vec<float> br;
    bf.v.resize(G);
    br.v.resize(G);
    const float * bih_f = static_cast<const float *>(lstm.b_ih_f->data);
    const float * bhh_f = static_cast<const float *>(lstm.b_hh_f->data);
    const float * bih_r = static_cast<const float *>(lstm.b_ih_r->data);
    const float * bhh_r = static_cast<const float *>(lstm.b_hh_r->data);
    for (size_t g = 0; g < G; ++g) {
        bf.v[g] = bih_f[g] + bhh_f[g];
        br.v[g] = bih_r[g] + bhh_r[g];
    }

    wiped_vec<float> h;
    wiped_vec<float> c;
    wiped_vec<float> gates;
    h.v.assign(H, 0.0f);
    c.v.assign(H, 0.0f);
    gates.v.resize(G);

    auto step_dir = [&](bool reverse, const float * wx_all, const float * whh, const float * bias) -> bool {
        std::fill(h.v.begin(), h.v.end(), 0.0f);
        std::fill(c.v.begin(), c.v.end(), 0.0f);
        for (size_t step = 0; step < L; ++step) {
            if ((step & 63u) == 0 && cancel.poll_now()) {
                aborted = true;
                err = "speech computation cancelled";
                return false;
            }
            const size_t t = reverse ? (L - 1 - step) : step;
            const float * wx = wx_all + t * G;
            for (size_t g = 0; g < G; ++g) {
                const float * row = whh + g * H;
                float acc = wx[g] + bias[g];
                for (size_t k = 0; k < H; ++k) {
                    acc += row[k] * h.v[k];
                }
                gates.v[g] = acc;
            }
            float * dst_h = out_tm + t * (2 * H) + (reverse ? H : 0);
            for (size_t k = 0; k < H; ++k) {
                const float gi = sigmoid_f32(gates.v[k]);
                const float gf = sigmoid_f32(gates.v[H + k]);
                const float gg = std::tanh(gates.v[2 * H + k]);
                const float go = sigmoid_f32(gates.v[3 * H + k]);
                const float ck = gf * c.v[k] + gi * gg;
                const float hk = go * std::tanh(ck);
                c.v[k] = ck;
                h.v[k] = hk;
                dst_h[k] = hk;
            }
        }
        return true;
    };

    return step_dir(false, wx_f.v.data(), whh_f.v.data(), bf.v.data()) &&
           step_dir(true,  wx_r.v.data(), whh_r.v.data(), br.v.data());
}

// Evaluates fc(style) -> [gamma; beta] of length 2*C using ggml so F16 or F32 weights work identically.
bool eval_style_fc(
    const adain1d_weights & adain,
    pp_speech::cpu_runner & runner,
    std::vector<uint8_t> &  arena,
    const float *           style_128,
    size_t                  C,
    float *                 out_gamma_beta, // 2*C floats
    bool &                  aborted,
    std::string &           err) {
    ggml_init_params p = {arena.size(), arena.data(), false};
    ggml_context * gctx = ggml_init(p);
    if (gctx == nullptr) { err = "failed to init style Linear context"; return false; }

    ggml_tensor * s_in = ggml_new_tensor_2d(gctx, GGML_TYPE_F32, 128, 1);
    std::memcpy(s_in->data, style_128, 128 * sizeof(float));
    ggml_tensor * y = ggml_add(gctx, ggml_mul_mat(gctx, adain.fc_w, s_in), adain.fc_b);

    ggml_cgraph * gf = ggml_new_graph(gctx);
    ggml_build_forward_expand(gf, y);
    const bool ok = runner.compute(gf, &aborted, err);
    if (ok) {
        std::memcpy(out_gamma_beta, y->data, 2 * C * sizeof(float));
    }
    ggml_free(gctx);
    return ok;
}

// Halo-tiled 1D convolution on channel-major input (C_in, L_in) -> channel-major output (C_out, L_out).
// Supports arbitrary stride, padding and dilation while bounding ggml im2col scratch to <= 16 MiB.
bool run_conv1d_cm(
    ggml_tensor *           weight,
    ggml_tensor *           bias, // nullable
    pp_speech::cpu_runner & runner,
    std::vector<uint8_t> &  arena,
    const float *           in_cm,
    size_t                  C_in,
    size_t                  L_in,
    int                     stride,
    int                     padding,
    int                     dilation,
    float *                 out_cm,
    size_t                  C_out,
    size_t                  L_out,
    bool &                  aborted,
    std::string &           err) {
    const int K     = static_cast<int>(weight->ne[0]);
    const int k_ext = dilation * (K - 1) + 1;
    const float * bias_ptr = (bias != nullptr) ? static_cast<const float *>(bias->data) : nullptr;

    wiped_vec<float> tile_in;
    for (size_t out0 = 0; out0 < L_out; out0 += k_conv_tile) {
        const size_t out_n = std::min<size_t>(k_conv_tile, L_out - out0);
        const int64_t in_first = static_cast<int64_t>(out0) * stride - padding;
        const size_t  in_span  = (out_n - 1) * static_cast<size_t>(stride) + static_cast<size_t>(k_ext);
        tile_in.v.assign(C_in * in_span, 0.0f);

        for (size_t c = 0; c < C_in; ++c) {
            const float * src_row = in_cm + c * L_in;
            float *       dst_row = tile_in.v.data() + c * in_span;
            for (size_t t = 0; t < in_span; ++t) {
                const int64_t src_idx = in_first + static_cast<int64_t>(t);
                if (src_idx >= 0 && static_cast<size_t>(src_idx) < L_in) {
                    dst_row[t] = src_row[src_idx];
                }
            }
        }

        ggml_init_params p = {arena.size(), arena.data(), false};
        ggml_context * gctx = ggml_init(p);
        if (gctx == nullptr) { err = "failed to init Conv1d tile context"; return false; }

        ggml_tensor * x_t = ggml_new_tensor_3d(gctx, GGML_TYPE_F32, static_cast<int64_t>(in_span), static_cast<int64_t>(C_in), 1);
        std::memcpy(x_t->data, tile_in.v.data(), tile_in.v.size() * sizeof(float));
        ggml_tensor * y_t = pp_speech::build_conv_1d(gctx, weight, x_t, stride, 0, dilation);

        ggml_cgraph * gf = ggml_new_graph(gctx);
        ggml_build_forward_expand(gf, y_t);
        const bool ok = runner.compute(gf, &aborted, err);
        if (ok) {
            const float * y_data = static_cast<const float *>(y_t->data);
            for (size_t c = 0; c < C_out; ++c) {
                const float   b       = bias_ptr != nullptr ? bias_ptr[c] : 0.0f;
                const float * src_row = y_data + c * out_n;
                float *       dst_row = out_cm + c * L_out + out0;
                for (size_t t = 0; t < out_n; ++t) {
                    dst_row[t] = src_row[t] + b;
                }
            }
        }
        ggml_free(gctx);
        if (!ok) return false;
    }
    return true;
}

// AdaIN1d (InstanceNorm1d across time + style affine) in-place on channel-major (C, L).
bool apply_adain1d_cm(
    const adain1d_weights & adain,
    pp_speech::cpu_runner & runner,
    std::vector<uint8_t> &  arena,
    const float *           style_128,
    float                   eps,
    float *                 x_cm,
    size_t                  C,
    size_t                  L,
    bool &                  aborted,
    std::string &           err) {
    wiped_vec<float> gb;
    gb.v.resize(2 * C);
    if (!eval_style_fc(adain, runner, arena, style_128, C, gb.v.data(), aborted, err)) {
        return false;
    }
    const float * gamma = gb.v.data();
    const float * beta  = gb.v.data() + C;
    const double inv_L  = 1.0 / static_cast<double>(L);
    for (size_t c = 0; c < C; ++c) {
        float * row = x_cm + c * L;
        double sum = 0.0;
        for (size_t t = 0; t < L; ++t) sum += static_cast<double>(row[t]);
        const double mean = sum * inv_L;
        double var_sum = 0.0;
        for (size_t t = 0; t < L; ++t) {
            const double d = static_cast<double>(row[t]) - mean;
            var_sum += d * d;
        }
        const float scale = (1.0f + gamma[c]) / static_cast<float>(std::sqrt(var_sum * inv_L + static_cast<double>(eps)));
        const float m_f   = static_cast<float>(mean);
        const float b_f   = beta[c];
        for (size_t t = 0; t < L; ++t) {
            row[t] = (row[t] - m_f) * scale + b_f;
        }
    }
    return true;
}

// Depthwise ConvTranspose1d(C, C, kernel=3, stride=2, pad=1, output_padding=1, groups=C) on (C, L) -> (C, 2*L).
bool run_depthwise_pool_upsample_cm(
    ggml_tensor *           pool_w, // ne = (3, 1, C), F16 or F32
    ggml_tensor *           pool_b, // ne = (C), F32
    pp_speech::cpu_runner & runner,
    std::vector<uint8_t> &  arena,
    const float *           in_cm,
    size_t                  C,
    size_t                  L,
    float *                 out_cm,
    bool &                  aborted,
    std::string &           err) {
    wiped_vec<float> w_f32;
    const float * w_ptr = nullptr;
    if (pool_w->type == GGML_TYPE_F32) {
        w_ptr = static_cast<const float *>(pool_w->data);
    } else {
        w_f32.v.resize(3 * C);
        ggml_init_params p = {arena.size(), arena.data(), false};
        ggml_context * gctx = ggml_init(p);
        if (gctx == nullptr) { err = "failed to init pool weight cast"; return false; }
        ggml_tensor * c_t = ggml_cast(gctx, pool_w, GGML_TYPE_F32);
        ggml_cgraph * gf  = ggml_new_graph(gctx);
        ggml_build_forward_expand(gf, c_t);
        const bool ok = runner.compute(gf, &aborted, err);
        if (ok) std::memcpy(w_f32.v.data(), c_t->data, 3 * C * sizeof(float));
        ggml_free(gctx);
        if (!ok) return false;
        w_ptr = w_f32.v.data();
    }
    const float * b_ptr = static_cast<const float *>(pool_b->data);
    const size_t L2 = 2 * L;
    for (size_t c = 0; c < C; ++c) {
        const float w0 = w_ptr[c * 3 + 0];
        const float w1 = w_ptr[c * 3 + 1];
        const float w2 = w_ptr[c * 3 + 2];
        const float b  = b_ptr[c];
        const float * x = in_cm + c * L;
        float *       y = out_cm + c * L2;
        for (size_t t = 0; t < L; ++t) {
            y[2 * t]     = b + w1 * x[t];
            y[2 * t + 1] = b + w2 * x[t] + (t + 1 < L ? w0 * x[t + 1] : 0.0f);
        }
    }
    return true;
}

bool run_adain_resblk1d_cm(
    const adain_resblk1d_weights & blk,
    pp_speech::cpu_runner &        runner,
    std::vector<uint8_t> &         arena,
    const float *                  style_128,
    float                          eps,
    const float *                  in_cm,
    size_t                         L_in,
    float *                        out_cm,
    bool &                         aborted,
    std::string &                  err) {
    const size_t C_in  = static_cast<size_t>(blk.dim_in);
    const size_t C_out = static_cast<size_t>(blk.dim_out);
    const size_t L_out = blk.upsample ? (2 * L_in) : L_in;

    // Shortcut branch.
    wiped_vec<float> sc;
    if (blk.upsample) {
        wiped_vec<float> up_x;
        up_x.v.resize(C_in * L_out);
        for (size_t c = 0; c < C_in; ++c) {
            const float * src = in_cm + c * L_in;
            float *       dst = up_x.v.data() + c * L_out;
            for (size_t t = 0; t < L_in; ++t) {
                dst[2 * t]     = src[t];
                dst[2 * t + 1] = src[t];
            }
        }
        if (blk.conv1x1_w != nullptr) {
            sc.v.resize(C_out * L_out);
            if (!run_conv1d_cm(blk.conv1x1_w, nullptr, runner, arena, up_x.v.data(), C_in, L_out, 1, 0, 1,
                               sc.v.data(), C_out, L_out, aborted, err)) {
                return false;
            }
        } else {
            sc.v = std::move(up_x.v);
        }
    } else if (blk.conv1x1_w != nullptr) {
        sc.v.resize(C_out * L_out);
        if (!run_conv1d_cm(blk.conv1x1_w, nullptr, runner, arena, in_cm, C_in, L_in, 1, 0, 1,
                           sc.v.data(), C_out, L_out, aborted, err)) {
            return false;
        }
    } else {
        sc.v.assign(in_cm, in_cm + C_in * L_in);
    }

    // Residual branch.
    wiped_vec<float> r0;
    r0.v.assign(in_cm, in_cm + C_in * L_in);
    if (!apply_adain1d_cm(blk.norm1, runner, arena, style_128, eps, r0.v.data(), C_in, L_in, aborted, err)) {
        return false;
    }
    for (float & v : r0.v) v = leaky_relu_f32(v, 0.2f);

    wiped_vec<float> r_pooled;
    const float * conv1_in = r0.v.data();
    if (blk.upsample) {
        r_pooled.v.resize(C_in * L_out);
        if (!run_depthwise_pool_upsample_cm(blk.pool_w, blk.pool_b, runner, arena, r0.v.data(), C_in, L_in,
                                            r_pooled.v.data(), aborted, err)) {
            return false;
        }
        conv1_in = r_pooled.v.data();
    }

    wiped_vec<float> r1;
    r1.v.resize(C_out * L_out);
    if (!run_conv1d_cm(blk.conv1_w, blk.conv1_b, runner, arena, conv1_in, C_in, L_out, 1, 1, 1,
                       r1.v.data(), C_out, L_out, aborted, err)) {
        return false;
    }
    r0.clear_and_wipe();
    r_pooled.clear_and_wipe();

    if (!apply_adain1d_cm(blk.norm2, runner, arena, style_128, eps, r1.v.data(), C_out, L_out, aborted, err)) {
        return false;
    }
    for (float & v : r1.v) v = leaky_relu_f32(v, 0.2f);

    if (!run_conv1d_cm(blk.conv2_w, blk.conv2_b, runner, arena, r1.v.data(), C_out, L_out, 1, 1, 1,
                       out_cm, C_out, L_out, aborted, err)) {
        return false;
    }

    const float inv_sqrt2 = static_cast<float>(1.0 / std::sqrt(2.0));
    const size_t total = C_out * L_out;
    for (size_t idx = 0; idx < total; ++idx) {
        out_cm[idx] = (out_cm[idx] + sc.v[idx]) * inv_sqrt2;
    }
    return true;
}

void apply_snake1d_cm(const float * alpha, float * x_cm, size_t C, size_t L) {
    for (size_t c = 0; c < C; ++c) {
        const float a = alpha[c];
        const float inv_a = 1.0f / a;
        float * row = x_cm + c * L;
        for (size_t t = 0; t < L; ++t) {
            const float v = row[t];
            const float s = std::sin(a * v);
            row[t] = v + inv_a * (s * s);
        }
    }
}

bool run_istft_resblock_cm(
    const istft_resblock_weights & blk,
    pp_speech::cpu_runner &        runner,
    std::vector<uint8_t> &         arena,
    const float *                  style_128,
    float                          eps,
    const float *                  in_cm,
    size_t                         L,
    float *                        out_cm,
    bool &                         aborted,
    std::string &                  err) {
    const size_t C = static_cast<size_t>(blk.channels);
    const int    K = blk.kernel_size;
    static const int dilations[3] = {1, 3, 5};

    std::memcpy(out_cm, in_cm, C * L * sizeof(float));
    wiped_vec<float> xt;
    wiped_vec<float> tmp;
    xt.v.resize(C * L);
    tmp.v.resize(C * L);

    for (int j = 0; j < 3; ++j) {
        std::memcpy(xt.v.data(), out_cm, C * L * sizeof(float));
        if (!apply_adain1d_cm(blk.adain1[j], runner, arena, style_128, eps, xt.v.data(), C, L, aborted, err)) {
            return false;
        }
        apply_snake1d_cm(static_cast<const float *>(blk.alpha1[j]->data), xt.v.data(), C, L);

        const int d   = dilations[j];
        const int pad = (K * d - d) / 2;
        if (!run_conv1d_cm(blk.convs1_w[j], blk.convs1_b[j], runner, arena, xt.v.data(), C, L, 1, pad, d,
                           tmp.v.data(), C, L, aborted, err)) {
            return false;
        }
        if (!apply_adain1d_cm(blk.adain2[j], runner, arena, style_128, eps, tmp.v.data(), C, L, aborted, err)) {
            return false;
        }
        apply_snake1d_cm(static_cast<const float *>(blk.alpha2[j]->data), tmp.v.data(), C, L);

        const int pad2 = (K - 1) / 2;
        if (!run_conv1d_cm(blk.convs2_w[j], blk.convs2_b[j], runner, arena, tmp.v.data(), C, L, 1, pad2, 1,
                           xt.v.data(), C, L, aborted, err)) {
            return false;
        }
        const size_t total = C * L;
        for (size_t idx = 0; idx < total; ++idx) {
            out_cm[idx] += xt.v[idx];
        }
    }
    return true;
}

// Evaluates ConvTranspose1d with weight pre-transposed to ggml ne = (C_in, C_out, K) via tiled GEMM + scatter-add.
bool run_conv_transpose1d_cm(
    ggml_tensor *           weight_k_cout_cin,
    ggml_tensor *           bias,
    pp_speech::cpu_runner & runner,
    std::vector<uint8_t> &  arena,
    const float *           in_cm,
    size_t                  C_in,
    size_t                  L_in,
    int                     stride,
    int                     padding,
    float *                 out_cm,
    size_t                  C_out,
    size_t                  L_out,
    bool &                  aborted,
    std::string &           err) {
    const size_t K = static_cast<size_t>(weight_k_cout_cin->ne[2]);
    const float * b_ptr = static_cast<const float *>(bias->data);
    for (size_t c = 0; c < C_out; ++c) {
        std::fill(out_cm + c * L_out, out_cm + (c + 1) * L_out, b_ptr[c]);
    }

    wiped_vec<float> tile_tm;
    for (size_t t0 = 0; t0 < L_in; t0 += k_ups_tile) {
        const size_t blk = std::min<size_t>(k_ups_tile, L_in - t0);
        tile_tm.v.resize(blk * C_in);
        for (size_t t = 0; t < blk; ++t) {
            float * dst = tile_tm.v.data() + t * C_in;
            const size_t src_t = t0 + t;
            for (size_t c = 0; c < C_in; ++c) {
                dst[c] = in_cm[c * L_in + src_t];
            }
        }

        ggml_init_params p = {arena.size(), arena.data(), false};
        ggml_context * gctx = ggml_init(p);
        if (gctx == nullptr) { err = "failed to init ConvTranspose1d context"; return false; }

        ggml_tensor * w2d = ggml_reshape_2d(gctx, weight_k_cout_cin, static_cast<int64_t>(C_in), static_cast<int64_t>(C_out * K));
        ggml_tensor * x2d = ggml_new_tensor_2d(gctx, GGML_TYPE_F32, static_cast<int64_t>(C_in), static_cast<int64_t>(blk));
        std::memcpy(x2d->data, tile_tm.v.data(), tile_tm.v.size() * sizeof(float));
        ggml_tensor * prod = ggml_mul_mat(gctx, w2d, x2d); // (C_out * K, blk)

        ggml_cgraph * gf = ggml_new_graph(gctx);
        ggml_build_forward_expand(gf, prod);
        const bool ok = runner.compute(gf, &aborted, err);
        if (ok) {
            const float * p_data = static_cast<const float *>(prod->data);
            for (size_t t = 0; t < blk; ++t) {
                const int64_t base_out = static_cast<int64_t>(t0 + t) * stride - padding;
                for (size_t k = 0; k < K; ++k) {
                    const int64_t out_pos = base_out + static_cast<int64_t>(k);
                    if (out_pos >= 0 && static_cast<size_t>(out_pos) < L_out) {
                        const float * src = p_data + (t * K + k) * C_out;
                        const size_t  op  = static_cast<size_t>(out_pos);
                        for (size_t c = 0; c < C_out; ++c) {
                            out_cm[c * L_out + op] += src[c];
                        }
                    }
                }
            }
        }
        ggml_free(gctx);
        if (!ok) return false;
    }
    return true;
}

// Synthesises harmonic-plus-noise source signal and computes its 20-pt reflect-padded STFT (22, 120*F + 1).
void build_harmonic_stft_cm(
    const pp_tts & tts,
    const float *  f0_pred, // length 2*F
    size_t         F,
    uint64_t       seed,
    float *        out_har_cm) { // shape (22, 120*F + 1)
    const size_t L_f0    = 2 * F;
    const size_t L_audio = 600 * F;
    const size_t N_stft  = 120 * F + 1;

    kokoro_prng rng(seed);
    float rand_ini[9] = {};
    rand_ini[0] = 0.0f;
    for (int h = 1; h < 9; ++h) {
        rand_ini[h] = static_cast<float>(rng.next_uniform_open());
    }

    wiped_vec<float> rad;
    rad.v.resize(L_audio * 9u);
    const float inv_sr = 1.0f / 24000.0f;
    for (size_t t = 0; t < L_audio; ++t) {
        const float f0 = f0_pred[t / 300u];
        float * dst = rad.v.data() + t * 9u;
        for (int h = 0; h < 9; ++h) {
            const float v = (f0 * static_cast<float>(h + 1)) * inv_sr;
            dst[h] = v - std::floor(v);
        }
    }
    for (int h = 0; h < 9; ++h) {
        rad.v[h] += rand_ini[h];
    }

    // Downsample L_audio -> L_f0 (scale_factor = 1/300, mode='linear', align_corners=False), cumsum * 2*pi * 300 in float64
    // so multi-second utterances never lose sub-degree harmonic phase precision at >500,000 radians.
    wiped_vec<double> phase_lr;
    phase_lr.v.resize(L_f0 * 9u);
    double running[9] = {};
    for (size_t k = 0; k < L_f0; ++k) {
        const double pos = (static_cast<double>(k) + 0.5) * 300.0 - 0.5;
        const double clamped = std::max(0.0, std::min(static_cast<double>(L_audio - 1), pos));
        const size_t i0 = static_cast<size_t>(clamped);
        const size_t i1 = std::min<size_t>(L_audio - 1, i0 + 1);
        const double w  = clamped - static_cast<double>(i0);
        const float * r0 = rad.v.data() + i0 * 9u;
        const float * r1 = rad.v.data() + i1 * 9u;
        double * dst = phase_lr.v.data() + k * 9u;
        for (int h = 0; h < 9; ++h) {
            const double interp = static_cast<double>(r0[h]) * (1.0 - w) + static_cast<double>(r1[h]) * w;
            running[h] += interp;
            dst[h] = running[h] * k_two_pi * 300.0;
        }
    }
    rad.clear_and_wipe();

    wiped_vec<float> noise;
    noise.v.resize(L_audio * 9u);
    rng.fill_randn(noise.v.data(), L_audio * 9u);

    const float * lin_w = static_cast<const float *>(tts.gen_src_lin_w->data);
    const float   lin_b = *static_cast<const float *>(tts.gen_src_lin_b->data);

    wiped_vec<float> har_pad;
    har_pad.v.resize(L_audio + 20u); // 10 left reflect pad + L_audio + 10 right reflect pad
    float * har_sig = har_pad.v.data() + 10u;

    const double scale_inv = static_cast<double>(L_f0) / static_cast<double>(L_audio); // 1 / 300
    for (size_t t = 0; t < L_audio; ++t) {
        const double pos = (static_cast<double>(t) + 0.5) * scale_inv - 0.5;
        const double clamped = std::max(0.0, std::min(static_cast<double>(L_f0 - 1), pos));
        const size_t i0 = static_cast<size_t>(clamped);
        const size_t i1 = std::min<size_t>(L_f0 - 1, i0 + 1);
        const double w  = clamped - static_cast<double>(i0);
        const double * p0 = phase_lr.v.data() + i0 * 9u;
        const double * p1 = phase_lr.v.data() + i1 * 9u;

        const float f0 = f0_pred[t / 300u];
        const float uv = f0 > 10.0f ? 1.0f : 0.0f;
        const float n_amp = uv * 0.003f + (1.0f - uv) * (0.1f / 3.0f);
        const float * nz = noise.v.data() + t * 9u;

        float merged = lin_b;
        for (int h = 0; h < 9; ++h) {
            const double ph = p0[h] * (1.0 - w) + p1[h] * w;
            const float  sw = static_cast<float>(std::sin(ph)) * 0.1f * uv + n_amp * nz[h];
            merged += lin_w[h] * sw;
        }
        har_sig[t] = std::tanh(merged);
    }
    phase_lr.clear_and_wipe();
    noise.clear_and_wipe();

    for (size_t p = 0; p < 10u; ++p) {
        har_pad.v[9u - p]            = har_sig[p + 1u];
        har_sig[L_audio + p]         = har_sig[L_audio - 2u - p];
    }

    for (size_t f = 0; f < N_stft; ++f) {
        const float * frame = har_pad.v.data() + f * 5u;
        for (size_t k = 0; k < 11u; ++k) {
            float re = 0.0f;
            float im = 0.0f;
            for (int n = 0; n < 20; ++n) {
                re += frame[n] * tts.stft_cos[k][n];
                im += frame[n] * tts.stft_sin[k][n];
            }
            if (k == 0 || k == 10) {
                im = 0.0f;
            }
            out_har_cm[k * N_stft + f]        = std::sqrt(re * re + im * im);
            out_har_cm[(11u + k) * N_stft + f] = std::atan2(im, re);
        }
    }
}

void run_istft_20_cm(
    const pp_tts & tts,
    const float *  post_cm, // (22, N_stft) where N_stft = 120*F + 1
    size_t         F,
    float *        out_audio) { // length 600*F
    const size_t N_stft  = 120 * F + 1;
    const size_t L_audio = 600 * F;
    const size_t L_full  = (N_stft - 1) * 5u + 20u; // L_audio + 20

    wiped_vec<float> ola;
    wiped_vec<float> env;
    ola.v.assign(L_full, 0.0f);
    env.v.assign(L_full, 0.0f);

    float re[11];
    float im[11];
    for (size_t f = 0; f < N_stft; ++f) {
        for (size_t k = 0; k < 11u; ++k) {
            const float mag = std::exp(post_cm[k * N_stft + f]);
            const float ph  = std::sin(post_cm[(11u + k) * N_stft + f]);
            re[k] = mag * std::cos(ph);
            im[k] = mag * std::sin(ph);
        }
        const size_t s0 = f * 5u;
        for (int n = 0; n < 20; ++n) {
            float sample = 0.0f;
            for (int k = 0; k < 11; ++k) {
                sample += re[k] * tts.istft_cos[n][k] + im[k] * tts.istft_sin[n][k];
            }
            ola.v[s0 + static_cast<size_t>(n)] += sample * tts.stft_win[n];
            env.v[s0 + static_cast<size_t>(n)] += tts.stft_win_sq[n];
        }
    }
    pp_speech_wipe(re, sizeof(re));
    pp_speech_wipe(im, sizeof(im));

    for (size_t t = 0; t < L_audio; ++t) {
        const float denom = env.v[t + 10u];
        out_audio[t] = denom > 1e-12f ? (ola.v[t + 10u] / denom) : 0.0f;
    }
}

} // namespace

// =================================================================================================
// Public C API
// =================================================================================================

extern "C" void pp_tts_pcm_free(struct pp_tts_pcm * pcm) {
    if (pcm == nullptr) {
        return;
    }
    if (pcm->samples != nullptr) {
        if (pcm->n_samples > 0) {
            pp_speech_wipe(pcm->samples, pcm->n_samples * sizeof(float));
        }
        std::free(pcm->samples);
        pcm->samples = nullptr;
    }
    pcm->n_samples = 0;
}

extern "C" int32_t pp_tts_open_path(
    const char *     path,
    struct pp_tts ** out_tts,
    char *           error,
    size_t           error_size) {
    pp_speech::put_error(error, error_size, "");
    if (out_tts == nullptr) {
        return PP_SPEECH_ERR_INVALID_ARG;
    }
    *out_tts = nullptr;
    try {
        std::unique_ptr<pp_tts> tts(new (std::nothrow) pp_tts());
        if (!tts) {
            pp_speech::put_error(error, error_size, "out of memory");
            return PP_SPEECH_ERR_NO_MEMORY;
        }
        std::string err;
        int32_t rc = tts->image.open_path(path, err);
        if (rc == PP_SPEECH_OK) {
            rc = init_tts_from_loaded_image(tts, err);
        }
        if (rc != PP_SPEECH_OK) {
            pp_speech::put_error(error, error_size, err);
            return rc;
        }
        *out_tts = tts.release();
        return PP_SPEECH_OK;
    } catch (...) {
        pp_speech::put_error(error, error_size, "unexpected exception opening Kokoro-82M");
        return PP_SPEECH_ERR_LOAD_FAILED;
    }
}

extern "C" int32_t pp_tts_open_fd(
    int              fd,
    int64_t          offset,
    int64_t          length,
    struct pp_tts ** out_tts,
    char *           error,
    size_t           error_size) {
    pp_speech::put_error(error, error_size, "");
    if (out_tts == nullptr) {
        return PP_SPEECH_ERR_INVALID_ARG;
    }
    *out_tts = nullptr;
    try {
        std::unique_ptr<pp_tts> tts(new (std::nothrow) pp_tts());
        if (!tts) {
            pp_speech::put_error(error, error_size, "out of memory");
            return PP_SPEECH_ERR_NO_MEMORY;
        }
        std::string err;
        int32_t rc = tts->image.open_fd(fd, offset, length, err);
        if (rc == PP_SPEECH_OK) {
            rc = init_tts_from_loaded_image(tts, err);
        }
        if (rc != PP_SPEECH_OK) {
            pp_speech::put_error(error, error_size, err);
            return rc;
        }
        *out_tts = tts.release();
        return PP_SPEECH_OK;
    } catch (...) {
        pp_speech::put_error(error, error_size, "unexpected exception opening Kokoro-82M");
        return PP_SPEECH_ERR_LOAD_FAILED;
    }
}

extern "C" void pp_tts_close(struct pp_tts * tts) {
    if (tts == nullptr) {
        return;
    }
    delete tts;
    pp_speech::release_free_pages();
}

extern "C" int32_t pp_tts_phonemize(
    const struct pp_tts * tts,
    const char *          utf8_text,
    size_t                text_len,
    size_t                max_chunk_phonemes,
    int32_t *             out_ids,
    size_t                id_cap,
    int32_t *             out_chunk_ends,
    size_t                chunk_cap,
    size_t *              out_n_chunks,
    char *                error,
    size_t                error_size) {
    pp_speech::put_error(error, error_size, "");
    if (out_n_chunks != nullptr) {
        *out_n_chunks = 0;
    }
    if (tts == nullptr || out_n_chunks == nullptr ||
        (text_len > 0 && utf8_text == nullptr) ||
        max_chunk_phonemes == 0 || max_chunk_phonemes > PP_SPEECH_TTS_MAX_PHONEMES ||
        (id_cap > 0 && out_ids == nullptr) || (chunk_cap > 0 && out_chunk_ends == nullptr)) {
        pp_speech::put_error(error, error_size, "invalid argument to pp_tts_phonemize");
        return PP_SPEECH_ERR_INVALID_ARG;
    }
    if (text_len == 0) {
        return PP_SPEECH_OK;
    }

    try {
        struct wiped_items_holder {
            std::vector<g2p_item> v;
            ~wiped_items_holder() { clear(); }
            void clear() {
                for (auto & it : v) {
                    wipe_string(it.word);
                    if (it.phonemes.data() != nullptr && it.phonemes.capacity() > 0) {
                        pp_speech_wipe(it.phonemes.data(), it.phonemes.capacity() * sizeof(int32_t));
                    }
                    std::vector<int32_t>().swap(it.phonemes);
                }
                std::vector<g2p_item>().swap(v);
            }
        } items_holder;
        auto & items = items_holder.v;
        bool clause_all_caps = false;
        tokenize_english_text(utf8_text, text_len, items, clause_all_caps);

        const auto sp_it = tts->cp_to_id.find(' ');
        const int32_t space_id = sp_it != tts->cp_to_id.end() ? sp_it->second : 16;

        // Pass 1: phonemise every word and punctuation item.
        bool any_word = false;
        for (size_t i = 0; i < items.size(); ++i) {
            if (items[i].is_punct) {
                const auto pit = tts->cp_to_id.find(items[i].punct_cp);
                if (pit != tts->cp_to_id.end()) {
                    items[i].phonemes.push_back(pit->second);
                }
                continue;
            }
            const bool has_next_word = (i + 1 < items.size() && !items[i + 1].is_punct);
            const homograph_hint hint = infer_homograph_hint(items, i);
            phonemize_single_word(*tts, items[i].word, clause_all_caps, has_next_word, hint, items[i].phonemes);
            if (!items[i].phonemes.empty()) {
                any_word = true;
            }
        }
        if (!any_word) {
            return PP_SPEECH_OK;
        }

        // Pass 2: context-sensitive prevowel adjustments for "the" and "to".
        for (size_t i = 0; i < items.size(); ++i) {
            if (items[i].is_punct) continue;
            const std::string low = to_ascii_lower(items[i].word);
            if (low != "the" && low != "to") continue;
            const bool next_is_word  = (i + 1 < items.size() && !items[i + 1].is_punct);
            const bool next_is_vowel = next_is_word && starts_with_vowel_sound(*tts, items[i + 1].phonemes);
            items[i].phonemes.clear();
            if (low == "the") {
                append_phoneme_u32(*tts, {static_cast<uint32_t>(0x00F0), static_cast<uint32_t>(next_is_vowel ? 'i' : 0x0259)}, items[i].phonemes);
            } else {
                if (!next_is_word) append_phoneme_u32(*tts, {'t', 0x02C8, 'u'}, items[i].phonemes);
                else if (next_is_vowel) append_phoneme_u32(*tts, {'t', 0x028A}, items[i].phonemes);
                else append_phoneme_u32(*tts, {'t', 0x0259}, items[i].phonemes);
            }
        }

        // Assemble token units (attaching trailing punctuation to the preceding word so chunks never start on punctuation).
        struct unit_span {
            std::vector<int32_t> ids;
            bool                 ends_clause = false;
        };
        struct wiped_units_holder {
            std::vector<unit_span> v;
            ~wiped_units_holder() { clear(); }
            void clear() {
                for (auto & u : v) {
                    if (u.ids.data() != nullptr && u.ids.capacity() > 0) {
                        pp_speech_wipe(u.ids.data(), u.ids.capacity() * sizeof(int32_t));
                    }
                    std::vector<int32_t>().swap(u.ids);
                }
                std::vector<unit_span>().swap(v);
            }
        } units_holder;
        auto & units = units_holder.v;
        for (const auto & it : items) {
            if (it.phonemes.empty()) continue;
            if (it.is_punct) {
                const bool open_p = (it.punct_cp == '(');
                if (!units.empty() && !open_p) {
                    units.back().ids.insert(units.back().ids.end(), it.phonemes.begin(), it.phonemes.end());
                    if (it.punct_cp == '.' || it.punct_cp == '!' || it.punct_cp == '?' ||
                        it.punct_cp == ';' || it.punct_cp == ':' || it.punct_cp == ',' || it.punct_cp == 0x2014) {
                        units.back().ends_clause = true;
                    }
                } else {
                    unit_span u;
                    u.ids = it.phonemes;
                    units.push_back(std::move(u));
                }
            } else {
                if (!units.empty() && units.back().ids.size() == 1 &&
                    tts->id_to_cp[units.back().ids[0]] == '(') {
                    units.back().ids.insert(units.back().ids.end(), it.phonemes.begin(), it.phonemes.end());
                } else {
                    unit_span u;
                    u.ids = it.phonemes;
                    units.push_back(std::move(u));
                }
            }
        }
        items_holder.clear();

        // Segment units into chunks <= max_chunk_phonemes, preferring clause boundaries when over half full.
        wiped_vec<int32_t> flat_ids;
        wiped_vec<int32_t> chunk_ends;
        size_t chunk_start = 0;

        auto flush_chunk = [&]() {
            if (flat_ids.v.size() > chunk_start) {
                chunk_ends.v.push_back(static_cast<int32_t>(flat_ids.v.size()));
                chunk_start = flat_ids.v.size();
            }
        };

        for (auto & u : units) {
            // Guard against a single pathologically long token (> max_chunk_phonemes).
            size_t pos = 0;
            while (pos < u.ids.size()) {
                const size_t rem = u.ids.size() - pos;
                const size_t cur_len = flat_ids.v.size() - chunk_start;
                const size_t need_sep = (cur_len > 0 && pos == 0) ? 1u : 0u;
                if (cur_len > 0 && cur_len + need_sep + std::min(rem, max_chunk_phonemes) > max_chunk_phonemes) {
                    flush_chunk();
                }
                const size_t cur_after = flat_ids.v.size() - chunk_start;
                if (cur_after > 0 && pos == 0) {
                    flat_ids.v.push_back(space_id);
                }
                const size_t avail = max_chunk_phonemes - (flat_ids.v.size() - chunk_start);
                const size_t take  = std::min(rem, avail);
                flat_ids.v.insert(flat_ids.v.end(), u.ids.begin() + static_cast<ptrdiff_t>(pos),
                                  u.ids.begin() + static_cast<ptrdiff_t>(pos + take));
                pos += take;
                if (pos < u.ids.size()) {
                    flush_chunk();
                }
            }
            if (u.ends_clause && (flat_ids.v.size() - chunk_start) >= std::min<size_t>(max_chunk_phonemes / 2, 180u)) {
                flush_chunk();
            }
            if (u.ids.data() != nullptr && u.ids.capacity() > 0) {
                pp_speech_wipe(u.ids.data(), u.ids.capacity() * sizeof(int32_t));
            }
            std::vector<int32_t>().swap(u.ids);
        }
        flush_chunk();

        if (flat_ids.v.size() > id_cap || chunk_ends.v.size() > chunk_cap) {
            pp_speech::put_error(error, error_size, "phoneme output exceeds caller buffer capacity");
            return PP_SPEECH_ERR_INVALID_ARG;
        }
        if (!flat_ids.v.empty()) {
            std::memcpy(out_ids, flat_ids.v.data(), flat_ids.v.size() * sizeof(int32_t));
        }
        if (!chunk_ends.v.empty()) {
            std::memcpy(out_chunk_ends, chunk_ends.v.data(), chunk_ends.v.size() * sizeof(int32_t));
        }
        *out_n_chunks = chunk_ends.v.size();
        return PP_SPEECH_OK;
    } catch (...) {
        pp_speech::put_error(error, error_size, "out of memory during English G2P phonemization");
        return PP_SPEECH_ERR_NO_MEMORY;
    }
}

extern "C" int32_t pp_tts_synthesize_ids(
    struct pp_tts *        tts,
    const int32_t *        phoneme_ids,
    size_t                 n_phonemes,
    float                  speed,
    int32_t                n_threads,
    pp_speech_cancel_fn    is_cancelled,
    void *                 cancel_data,
    struct pp_tts_pcm *    out_pcm,
    struct pp_tts_result * diag,
    char *                 error,
    size_t                 error_size) {
    pp_speech::put_error(error, error_size, "");
    if (out_pcm != nullptr) {
        out_pcm->samples   = nullptr;
        out_pcm->n_samples = 0;
    }
    if (diag != nullptr) {
        diag->n_dur = 0;
        diag->n_f0  = 0;
        diag->n_n   = 0;
    }
    if (tts == nullptr || out_pcm == nullptr || phoneme_ids == nullptr ||
        n_phonemes == 0 || n_phonemes > PP_SPEECH_TTS_MAX_PHONEMES ||
        !std::isfinite(speed) || speed < 0.25f || speed > 4.0f) {
        pp_speech::put_error(error, error_size, "invalid argument to pp_tts_synthesize_ids");
        return PP_SPEECH_ERR_INVALID_ARG;
    }
    for (size_t i = 0; i < n_phonemes; ++i) {
        if (phoneme_ids[i] <= 0 || static_cast<uint32_t>(phoneme_ids[i]) >= tts->n_token) {
            pp_speech::put_error(error, error_size, "phoneme token ID out of Kokoro vocabulary bounds");
            return PP_SPEECH_ERR_INVALID_ARG;
        }
    }

    cancel_throttler cancel{is_cancelled, cancel_data, 0, false};
    if (cancel.poll_now()) {
        pp_speech::put_error(error, error_size, "speech computation cancelled");
        return PP_SPEECH_ERR_CANCELLED;
    }

    pp_speech::cpu_runner runner;
    std::string err;
    if (!runner.init(n_threads, &cancel_throttler::ggml_abort_cb, &cancel, err)) {
        pp_speech::put_error(error, error_size, err);
        return PP_SPEECH_ERR_EVAL_FAILED;
    }

    page_release_guard release_pages;

    try {
        wiped_vec<uint8_t> arena;
        arena.v.resize(k_ggml_arena_size);

        const size_t T = n_phonemes + 2u;
        wiped_vec<int32_t> framed;
        framed.v.resize(T);
        framed.v[0] = 0;
        std::memcpy(framed.v.data() + 1, phoneme_ids, n_phonemes * sizeof(int32_t));
        framed.v[T - 1] = 0;

        const size_t voice_idx = std::min<size_t>(n_phonemes - 1u, 509u);
        const float * ref_s     = tts->voice_pack + voice_idx * 256u;
        const float * s_decoder = ref_s;
        const float * s_prosody = ref_s + 128u;

        bool aborted = false;
        auto fail_status = [&]() -> int32_t {
            if (aborted || cancel.cancelled) {
                pp_speech::put_error(error, error_size, "speech computation cancelled");
                return PP_SPEECH_ERR_CANCELLED;
            }
            pp_speech::put_error(error, error_size, err.empty() ? "Kokoro evaluation failed" : err);
            return PP_SPEECH_ERR_EVAL_FAILED;
        };

        // 1. CustomAlbert + bert_encoder -> d_en_tm (T, 512).
        wiped_vec<float> d_en_tm;
        d_en_tm.v.resize(T * 512u);
        if (!run_albert_and_encoder(*tts, runner, arena.v, framed.v.data(), static_cast<int>(T),
                                    d_en_tm.v.data(), aborted, err)) {
            return fail_status();
        }
        if (cancel.poll_now()) { aborted = true; return fail_status(); }

        // 2. ProsodyPredictor DurationEncoder: 3 x (BiLSTM(640->512) + AdaLayerNorm(512) + concat style(128)) -> d_tm (T, 640).
        wiped_vec<float> d_tm;
        wiped_vec<float> lstm_out_tm;
        wiped_vec<float> gb;
        d_tm.v.resize(T * 640u);
        lstm_out_tm.v.resize(T * 512u);
        gb.v.resize(1024u);

        for (size_t t = 0; t < T; ++t) {
            std::memcpy(d_tm.v.data() + t * 640u, d_en_tm.v.data() + t * 512u, 512u * sizeof(float));
            std::memcpy(d_tm.v.data() + t * 640u + 512u, s_prosody, 128u * sizeof(float));
        }
        d_en_tm.clear_and_wipe();

        for (int i = 0; i < 3; ++i) {
            if (!run_bilstm(tts->pred_dur_lstm[i], runner, cancel, arena.v, d_tm.v.data(), T, 640u, 256u,
                            lstm_out_tm.v.data(), aborted, err)) {
                return fail_status();
            }
            if (!eval_style_fc(tts->pred_dur_aln[i], runner, arena.v, s_prosody, 512u, gb.v.data(), aborted, err)) {
                return fail_status();
            }
            const float * gamma = gb.v.data();
            const float * beta  = gb.v.data() + 512u;
            for (size_t t = 0; t < T; ++t) {
                const float * x = lstm_out_tm.v.data() + t * 512u;
                float * dst     = d_tm.v.data() + t * 640u;
                double sum = 0.0;
                for (size_t c = 0; c < 512u; ++c) sum += static_cast<double>(x[c]);
                const double mean = sum / 512.0;
                double vsum = 0.0;
                for (size_t c = 0; c < 512u; ++c) {
                    const double d = static_cast<double>(x[c]) - mean;
                    vsum += d * d;
                }
                const float inv_std = 1.0f / static_cast<float>(std::sqrt(vsum / 512.0 + static_cast<double>(tts->norm_eps)));
                const float m_f = static_cast<float>(mean);
                for (size_t c = 0; c < 512u; ++c) {
                    dst[c] = (1.0f + gamma[c]) * ((x[c] - m_f) * inv_std) + beta[c];
                }
                std::memcpy(dst + 512u, s_prosody, 128u * sizeof(float));
            }
        }

        // 3. Duration LSTM + duration_proj -> pred_dur[0..T-1].
        if (!run_bilstm(tts->pred_lstm, runner, cancel, arena.v, d_tm.v.data(), T, 640u, 256u,
                        lstm_out_tm.v.data(), aborted, err)) {
            return fail_status();
        }

        wiped_vec<int32_t> pred_dur;
        pred_dur.v.resize(T);
        size_t F = 0;
        {
            ggml_init_params p = {arena.v.size(), arena.v.data(), false};
            ggml_context * gctx = ggml_init(p);
            if (gctx == nullptr) { err = "failed to init duration projection context"; return fail_status(); }

            ggml_tensor * x_in = ggml_new_tensor_2d(gctx, GGML_TYPE_F32, 512, static_cast<int64_t>(T));
            std::memcpy(x_in->data, lstm_out_tm.v.data(), T * 512u * sizeof(float));
            ggml_tensor * logits = ggml_add(gctx, ggml_mul_mat(gctx, tts->pred_dur_proj_w, x_in), tts->pred_dur_proj_b);

            ggml_cgraph * gf = ggml_new_graph(gctx);
            ggml_build_forward_expand(gf, logits);
            const bool ok = runner.compute(gf, &aborted, err);
            if (ok) {
                const float * lptr = static_cast<const float *>(logits->data);
                for (size_t t = 0; t < T; ++t) {
                    float acc = 0.0f;
                    for (size_t k = 0; k < 50u; ++k) {
                        acc += sigmoid_f32(lptr[t * 50u + k]);
                    }
                    const float scaled = acc / speed;
                    const int32_t d_i  = std::max<int32_t>(1, static_cast<int32_t>(std::nearbyint(scaled)));
                    pred_dur.v[t] = d_i;
                    F += static_cast<size_t>(d_i);
                }
            }
            ggml_free(gctx);
            if (!ok) return fail_status();
        }
        lstm_out_tm.clear_and_wipe();

        if (F > k_max_frames && T <= k_max_frames) {
            const size_t extra_total  = F - T;
            const size_t extra_budget = k_max_frames - T;
            size_t new_F = 0;
            for (size_t t = 0; t < T; ++t) {
                const size_t ext = static_cast<size_t>(pred_dur.v[t] - 1);
                const size_t scaled_ext = (ext * extra_budget) / extra_total;
                pred_dur.v[t] = static_cast<int32_t>(1u + scaled_ext);
                new_F += 1u + scaled_ext;
            }
            F = new_F;
        }
        if (F == 0 || F > k_max_frames) {
            pp_speech::put_error(error, error_size, "predicted Kokoro utterance duration exceeds safety cap");
            return PP_SPEECH_ERR_EVAL_FAILED;
        }
        if (diag != nullptr) {
            diag->n_dur = T;
            if (diag->pred_dur != nullptr && diag->pred_dur_cap >= T) {
                std::memcpy(diag->pred_dur, pred_dur.v.data(), T * sizeof(int32_t));
            }
        }

        // 4. TextEncoder: Embedding(178, 512) -> 3 x (Conv1d(k=5, p=2) + LayerNorm + LeakyReLU(0.2)) -> BiLSTM -> t_en_tm (T, 512).
        wiped_vec<float> te_cm_a;
        wiped_vec<float> te_cm_b;
        te_cm_a.v.resize(512u * T);
        te_cm_b.v.resize(512u * T);
        {
            ggml_init_params p = {arena.v.size(), arena.v.data(), false};
            ggml_context * gctx = ggml_init(p);
            if (gctx == nullptr) { err = "failed to init TextEncoder embedding context"; return fail_status(); }

            ggml_tensor * ids_t = ggml_new_tensor_1d(gctx, GGML_TYPE_I32, static_cast<int64_t>(T));
            std::memcpy(ids_t->data, framed.v.data(), T * sizeof(int32_t));
            ggml_tensor * emb = ggml_get_rows(gctx, tts->te_emb, ids_t); // (512, T) time-major

            ggml_cgraph * gf = ggml_new_graph(gctx);
            ggml_build_forward_expand(gf, emb);
            const bool ok = runner.compute(gf, &aborted, err);
            if (ok) {
                const float * e_tm = static_cast<const float *>(emb->data);
                for (size_t t = 0; t < T; ++t) {
                    for (size_t c = 0; c < 512u; ++c) {
                        te_cm_a.v[c * T + t] = e_tm[t * 512u + c];
                    }
                }
            }
            ggml_free(gctx);
            if (!ok) return fail_status();
        }
        for (int i = 0; i < 3; ++i) {
            if (!run_conv1d_cm(tts->te_cnn_w[i], tts->te_cnn_b[i], runner, arena.v,
                               te_cm_a.v.data(), 512u, T, 1, 2, 1, te_cm_b.v.data(), 512u, T, aborted, err)) {
                return fail_status();
            }
            const float * gamma = static_cast<const float *>(tts->te_cnn_gamma[i]->data);
            const float * beta  = static_cast<const float *>(tts->te_cnn_beta[i]->data);
            for (size_t t = 0; t < T; ++t) {
                double sum = 0.0;
                for (size_t c = 0; c < 512u; ++c) sum += static_cast<double>(te_cm_b.v[c * T + t]);
                const double mean = sum / 512.0;
                double vsum = 0.0;
                for (size_t c = 0; c < 512u; ++c) {
                    const double d = static_cast<double>(te_cm_b.v[c * T + t]) - mean;
                    vsum += d * d;
                }
                const float inv_std = 1.0f / static_cast<float>(std::sqrt(vsum / 512.0 + static_cast<double>(tts->norm_eps)));
                const float m_f = static_cast<float>(mean);
                for (size_t c = 0; c < 512u; ++c) {
                    const float yn = gamma[c] * ((te_cm_b.v[c * T + t] - m_f) * inv_std) + beta[c];
                    te_cm_a.v[c * T + t] = leaky_relu_f32(yn, 0.2f);
                }
            }
        }
        // Transpose te_cm_a (512, T) -> te_cm_b as time-major (T, 512), then BiLSTM -> t_en_tm (T, 512).
        for (size_t t = 0; t < T; ++t) {
            for (size_t c = 0; c < 512u; ++c) {
                te_cm_b.v[t * 512u + c] = te_cm_a.v[c * T + t];
            }
        }
        wiped_vec<float> t_en_tm;
        t_en_tm.v.resize(T * 512u);
        if (!run_bilstm(tts->te_lstm, runner, cancel, arena.v, te_cm_b.v.data(), T, 512u, 256u,
                        t_en_tm.v.data(), aborted, err)) {
            return fail_status();
        }
        te_cm_a.clear_and_wipe();
        te_cm_b.clear_and_wipe();

        // 5. Alignment expansion: en_tm (F, 640) for F0Ntrain, and asr_cm (512, F) for Decoder.
        wiped_vec<float> en_tm;
        wiped_vec<float> asr_cm;
        en_tm.v.resize(F * 640u);
        asr_cm.v.resize(512u * F);
        {
            size_t f_cur = 0;
            for (size_t t = 0; t < T; ++t) {
                const size_t rep = static_cast<size_t>(pred_dur.v[t]);
                const float * src_d = d_tm.v.data() + t * 640u;
                const float * src_t = t_en_tm.v.data() + t * 512u;
                for (size_t r = 0; r < rep; ++r) {
                    std::memcpy(en_tm.v.data() + (f_cur + r) * 640u, src_d, 640u * sizeof(float));
                    for (size_t c = 0; c < 512u; ++c) {
                        asr_cm.v[c * F + (f_cur + r)] = src_t[c];
                    }
                }
                f_cur += rep;
            }
        }
        d_tm.clear_and_wipe();
        t_en_tm.clear_and_wipe();

        // 6. ProsodyPredictor F0Ntrain: shared BiLSTM(640->512, len F) -> F0_pred (2*F), N_pred (2*F).
        wiped_vec<float> shared_tm;
        wiped_vec<float> shared_cm;
        shared_tm.v.resize(F * 512u);
        if (!run_bilstm(tts->pred_shared, runner, cancel, arena.v, en_tm.v.data(), F, 640u, 256u,
                        shared_tm.v.data(), aborted, err)) {
            return fail_status();
        }
        en_tm.clear_and_wipe();

        shared_cm.v.resize(512u * F);
        for (size_t f = 0; f < F; ++f) {
            for (size_t c = 0; c < 512u; ++c) {
                shared_cm.v[c * F + f] = shared_tm.v[f * 512u + c];
            }
        }
        shared_tm.clear_and_wipe();

        wiped_vec<float> f0_pred;
        wiped_vec<float> n_pred;
        f0_pred.v.resize(2u * F);
        n_pred.v.resize(2u * F);

        auto eval_f0n_branch = [&](const adain_resblk1d_weights (&blks)[3], ggml_tensor * proj_w, ggml_tensor * proj_b,
                                   float * out_curve) -> bool {
            wiped_vec<float> b0;
            wiped_vec<float> b1;
            b0.v.resize(512u * F);
            if (!run_adain_resblk1d_cm(blks[0], runner, arena.v, s_prosody, tts->norm_eps,
                                       shared_cm.v.data(), F, b0.v.data(), aborted, err)) {
                return false;
            }
            b1.v.resize(256u * 2u * F);
            if (!run_adain_resblk1d_cm(blks[1], runner, arena.v, s_prosody, tts->norm_eps,
                                       b0.v.data(), F, b1.v.data(), aborted, err)) {
                return false;
            }
            b0.v.resize(256u * 2u * F);
            if (!run_adain_resblk1d_cm(blks[2], runner, arena.v, s_prosody, tts->norm_eps,
                                       b1.v.data(), 2u * F, b0.v.data(), aborted, err)) {
                return false;
            }
            return run_conv1d_cm(proj_w, proj_b, runner, arena.v, b0.v.data(), 256u, 2u * F, 1, 0, 1,
                                 out_curve, 1u, 2u * F, aborted, err);
        };

        if (!eval_f0n_branch(tts->pred_f0, tts->pred_f0_proj_w, tts->pred_f0_proj_b, f0_pred.v.data()) ||
            !eval_f0n_branch(tts->pred_n,  tts->pred_n_proj_w,  tts->pred_n_proj_b,  n_pred.v.data())) {
            return fail_status();
        }
        shared_cm.clear_and_wipe();
        if (cancel.poll_now()) { aborted = true; return fail_status(); }

        if (diag != nullptr) {
            diag->n_f0 = 2u * F;
            diag->n_n  = 2u * F;
            if (diag->f0_pred != nullptr && diag->f0_cap >= 2u * F) {
                std::memcpy(diag->f0_pred, f0_pred.v.data(), 2u * F * sizeof(float));
            }
            if (diag->n_pred != nullptr && diag->n_cap >= 2u * F) {
                std::memcpy(diag->n_pred, n_pred.v.data(), 2u * F * sizeof(float));
            }
        }

        // 7. Decoder: F0_conv, N_conv, asr_res, encode (514->1024), decode.0..2 (1090->1024), decode.3 (1090->512, upsample->2*F).
        wiped_vec<float> f0_ds;
        wiped_vec<float> n_ds;
        wiped_vec<float> asr_res_cm;
        f0_ds.v.resize(F);
        n_ds.v.resize(F);
        asr_res_cm.v.resize(64u * F);

        auto conv_1ch_s2 = [](ggml_tensor * w_t, ggml_tensor * b_t, const float * src, size_t F_len, float * dst) {
            const float * w = static_cast<const float *>(w_t->data);
            const float   b = *static_cast<const float *>(b_t->data);
            for (size_t t = 0; t < F_len; ++t) {
                const float left = (t > 0) ? src[2u * t - 1u] : 0.0f;
                dst[t] = b + w[0] * left + w[1] * src[2u * t] + w[2] * src[2u * t + 1u];
            }
        };
        conv_1ch_s2(tts->dec_f0_conv_w, tts->dec_f0_conv_b, f0_pred.v.data(), F, f0_ds.v.data());
        conv_1ch_s2(tts->dec_n_conv_w,  tts->dec_n_conv_b,  n_pred.v.data(),  F, n_ds.v.data());

        if (!run_conv1d_cm(tts->dec_asr_res_w, tts->dec_asr_res_b, runner, arena.v,
                           asr_cm.v.data(), 512u, F, 1, 0, 1, asr_res_cm.v.data(), 64u, F, aborted, err)) {
            return fail_status();
        }

        wiped_vec<float> dec_in_cm;
        wiped_vec<float> dec_x_cm;
        dec_in_cm.v.resize(514u * F);
        std::memcpy(dec_in_cm.v.data(),              asr_cm.v.data(), 512u * F * sizeof(float));
        std::memcpy(dec_in_cm.v.data() + 512u * F,   f0_ds.v.data(),  F * sizeof(float));
        std::memcpy(dec_in_cm.v.data() + 513u * F,   n_ds.v.data(),   F * sizeof(float));
        asr_cm.clear_and_wipe();

        dec_x_cm.v.resize(1024u * F);
        if (!run_adain_resblk1d_cm(tts->dec_encode, runner, arena.v, s_decoder, tts->norm_eps,
                                   dec_in_cm.v.data(), F, dec_x_cm.v.data(), aborted, err)) {
            return fail_status();
        }

        dec_in_cm.v.resize(1090u * F);
        for (int i = 0; i < 3; ++i) {
            std::memcpy(dec_in_cm.v.data(),              dec_x_cm.v.data(),   1024u * F * sizeof(float));
            std::memcpy(dec_in_cm.v.data() + 1024u * F,  asr_res_cm.v.data(), 64u * F * sizeof(float));
            std::memcpy(dec_in_cm.v.data() + 1088u * F,  f0_ds.v.data(),      F * sizeof(float));
            std::memcpy(dec_in_cm.v.data() + 1089u * F,  n_ds.v.data(),       F * sizeof(float));
            if (!run_adain_resblk1d_cm(tts->dec_decode[i], runner, arena.v, s_decoder, tts->norm_eps,
                                       dec_in_cm.v.data(), F, dec_x_cm.v.data(), aborted, err)) {
                return fail_status();
            }
            if (cancel.poll_now()) { aborted = true; return fail_status(); }
        }
        std::memcpy(dec_in_cm.v.data(),              dec_x_cm.v.data(),   1024u * F * sizeof(float));
        std::memcpy(dec_in_cm.v.data() + 1024u * F,  asr_res_cm.v.data(), 64u * F * sizeof(float));
        std::memcpy(dec_in_cm.v.data() + 1088u * F,  f0_ds.v.data(),      F * sizeof(float));
        std::memcpy(dec_in_cm.v.data() + 1089u * F,  n_ds.v.data(),       F * sizeof(float));
        asr_res_cm.clear_and_wipe();
        f0_ds.clear_and_wipe();
        n_ds.clear_and_wipe();

        wiped_vec<float> gen_x_cm;
        gen_x_cm.v.resize(512u * 2u * F);
        if (!run_adain_resblk1d_cm(tts->dec_decode[3], runner, arena.v, s_decoder, tts->norm_eps,
                                   dec_in_cm.v.data(), F, gen_x_cm.v.data(), aborted, err)) {
            return fail_status();
        }
        dec_in_cm.clear_and_wipe();
        dec_x_cm.clear_and_wipe();
        n_pred.clear_and_wipe();

        // 8. ISTFTNet Generator: harmonic-plus-noise source STFT + 2 upsample stages + conv_post + 20-pt iSTFT.
        const size_t N_stft = 120u * F + 1u;
        wiped_vec<float> har_cm;
        har_cm.v.resize(22u * N_stft);
        const uint64_t seed = (diag != nullptr && diag->prng_seed != 0) ? diag->prng_seed : k_default_seed;
        build_harmonic_stft_cm(*tts, f0_pred.v.data(), F, seed, har_cm.v.data());
        f0_pred.clear_and_wipe();
        if (cancel.poll_now()) { aborted = true; return fail_status(); }

        // Stage i = 0: x (512, 2*F) -> ups[0] (256, 20*F) + noise_res[0](noise_convs[0](har)) -> avg(resblocks[0..2]).
        const size_t L_stage0 = 20u * F;
        for (float & v : gen_x_cm.v) v = leaky_relu_f32(v, 0.1f);

        wiped_vec<float> x_src;
        wiped_vec<float> x_src_res;
        x_src.v.resize(256u * L_stage0);
        x_src_res.v.resize(256u * L_stage0);
        if (!run_conv1d_cm(tts->gen_nconv_w[0], tts->gen_nconv_b[0], runner, arena.v,
                           har_cm.v.data(), 22u, N_stft, 6, 3, 1, x_src.v.data(), 256u, L_stage0, aborted, err) ||
            !run_istft_resblock_cm(tts->gen_nres[0], runner, arena.v, s_decoder, tts->norm_eps,
                                   x_src.v.data(), L_stage0, x_src_res.v.data(), aborted, err)) {
            return fail_status();
        }
        x_src.clear_and_wipe();

        wiped_vec<float> up0_cm;
        up0_cm.v.resize(256u * L_stage0);
        if (!run_conv_transpose1d_cm(tts->gen_ups_w[0], tts->gen_ups_b[0], runner, arena.v,
                                     gen_x_cm.v.data(), 512u, 2u * F, 10, 5, up0_cm.v.data(), 256u, L_stage0, aborted, err)) {
            return fail_status();
        }
        gen_x_cm.clear_and_wipe();
        for (size_t idx = 0; idx < up0_cm.v.size(); ++idx) {
            up0_cm.v[idx] += x_src_res.v[idx];
        }
        x_src_res.clear_and_wipe();

        wiped_vec<float> rb_acc;
        wiped_vec<float> rb_tmp;
        rb_acc.v.assign(256u * L_stage0, 0.0f);
        rb_tmp.v.resize(256u * L_stage0);
        for (int j = 0; j < 3; ++j) {
            if (!run_istft_resblock_cm(tts->gen_resblocks[j], runner, arena.v, s_decoder, tts->norm_eps,
                                       up0_cm.v.data(), L_stage0, rb_tmp.v.data(), aborted, err)) {
                return fail_status();
            }
            for (size_t idx = 0; idx < rb_acc.v.size(); ++idx) {
                rb_acc.v[idx] += rb_tmp.v[idx];
            }
            if (cancel.poll_now()) { aborted = true; return fail_status(); }
        }
        up0_cm.clear_and_wipe();
        rb_tmp.clear_and_wipe();
        const float inv_3 = 1.0f / 3.0f;
        for (float & v : rb_acc.v) {
            v = leaky_relu_f32(v * inv_3, 0.1f);
        }

        // Stage i = 1: rb_acc (256, 20*F) -> ups[1] (128, 120*F) -> ReflectionPad1d((1, 0)) (128, 120*F + 1) + noise_res[1].
        const size_t L_up1    = 120u * F;
        const size_t L_stage1 = N_stft; // 120*F + 1
        x_src.v.resize(128u * L_stage1);
        x_src_res.v.resize(128u * L_stage1);
        if (!run_conv1d_cm(tts->gen_nconv_w[1], tts->gen_nconv_b[1], runner, arena.v,
                           har_cm.v.data(), 22u, N_stft, 1, 0, 1, x_src.v.data(), 128u, L_stage1, aborted, err) ||
            !run_istft_resblock_cm(tts->gen_nres[1], runner, arena.v, s_decoder, tts->norm_eps,
                                   x_src.v.data(), L_stage1, x_src_res.v.data(), aborted, err)) {
            return fail_status();
        }
        x_src.clear_and_wipe();
        har_cm.clear_and_wipe();

        wiped_vec<float> up1_raw;
        up1_raw.v.resize(128u * L_up1);
        if (!run_conv_transpose1d_cm(tts->gen_ups_w[1], tts->gen_ups_b[1], runner, arena.v,
                                     rb_acc.v.data(), 256u, L_stage0, 6, 3, up1_raw.v.data(), 128u, L_up1, aborted, err)) {
            return fail_status();
        }
        rb_acc.clear_and_wipe();

        wiped_vec<float> up1_cm;
        up1_cm.v.resize(128u * L_stage1);
        for (size_t c = 0; c < 128u; ++c) {
            const float * src = up1_raw.v.data() + c * L_up1;
            const float * ns  = x_src_res.v.data() + c * L_stage1;
            float *       dst = up1_cm.v.data() + c * L_stage1;
            dst[0] = src[1] + ns[0]; // ReflectionPad1d((1, 0))
            for (size_t t = 0; t < L_up1; ++t) {
                dst[t + 1u] = src[t] + ns[t + 1u];
            }
        }
        up1_raw.clear_and_wipe();
        x_src_res.clear_and_wipe();

        rb_acc.v.assign(128u * L_stage1, 0.0f);
        rb_tmp.v.resize(128u * L_stage1);
        for (int j = 0; j < 3; ++j) {
            if (!run_istft_resblock_cm(tts->gen_resblocks[3 + j], runner, arena.v, s_decoder, tts->norm_eps,
                                       up1_cm.v.data(), L_stage1, rb_tmp.v.data(), aborted, err)) {
                return fail_status();
            }
            for (size_t idx = 0; idx < rb_acc.v.size(); ++idx) {
                rb_acc.v[idx] += rb_tmp.v[idx];
            }
            if (cancel.poll_now()) { aborted = true; return fail_status(); }
        }
        up1_cm.clear_and_wipe();
        rb_tmp.clear_and_wipe();
        for (float & v : rb_acc.v) {
            v = leaky_relu_f32(v * inv_3, 0.01f);
        }

        wiped_vec<float> post_cm;
        post_cm.v.resize(22u * L_stage1);
        if (!run_conv1d_cm(tts->gen_post_w, tts->gen_post_b, runner, arena.v,
                           rb_acc.v.data(), 128u, L_stage1, 1, 3, 1, post_cm.v.data(), 22u, L_stage1, aborted, err)) {
            return fail_status();
        }
        rb_acc.clear_and_wipe();
        if (cancel.poll_now()) { aborted = true; return fail_status(); }

        const size_t n_audio = 600u * F;
        auto * pcm_buf = static_cast<float *>(std::malloc(n_audio * sizeof(float)));
        if (pcm_buf == nullptr) {
            pp_speech::put_error(error, error_size, "out of memory allocating synthesized PCM");
            return PP_SPEECH_ERR_NO_MEMORY;
        }
        run_istft_20_cm(*tts, post_cm.v.data(), F, pcm_buf);
        post_cm.clear_and_wipe();

        for (size_t i = 0; i < n_audio; ++i) {
            if (!std::isfinite(pcm_buf[i])) {
                pp_speech_wipe(pcm_buf, n_audio * sizeof(float));
                std::free(pcm_buf);
                pp_speech::put_error(error, error_size, "non-finite sample produced by Kokoro synthesis");
                return PP_SPEECH_ERR_EVAL_FAILED;
            }
        }
        if (cancel.poll_now()) {
            pp_speech_wipe(pcm_buf, n_audio * sizeof(float));
            std::free(pcm_buf);
            aborted = true;
            return fail_status();
        }

        out_pcm->samples   = pcm_buf;
        out_pcm->n_samples = n_audio;
        return PP_SPEECH_OK;
    } catch (...) {
        pp_tts_pcm_free(out_pcm);
        pp_speech::put_error(error, error_size, "out of memory during Kokoro-82M synthesis");
        return PP_SPEECH_ERR_NO_MEMORY;
    }
}

extern "C" int32_t pp_tts_synthesize(
    struct pp_tts *     tts,
    const char *        utf8_text,
    size_t              text_len,
    float               speed,
    int32_t             n_threads,
    pp_speech_cancel_fn is_cancelled,
    void *              cancel_data,
    struct pp_tts_pcm * out_pcm,
    char *              error,
    size_t              error_size) {
    pp_speech::put_error(error, error_size, "");
    if (out_pcm != nullptr) {
        out_pcm->samples   = nullptr;
        out_pcm->n_samples = 0;
    }
    if (tts == nullptr || out_pcm == nullptr || (text_len > 0 && utf8_text == nullptr) ||
        !std::isfinite(speed) || speed < 0.25f || speed > 4.0f) {
        pp_speech::put_error(error, error_size, "invalid argument to pp_tts_synthesize");
        return PP_SPEECH_ERR_INVALID_ARG;
    }
    if (text_len == 0) {
        return PP_SPEECH_OK;
    }

    try {
        const size_t id_cap    = std::max<size_t>(4096u, text_len * 8u);
        const size_t chunk_cap = std::max<size_t>(64u, id_cap / 32u);
        wiped_vec<int32_t> ids;
        wiped_vec<int32_t> ends;
        ids.v.resize(id_cap);
        ends.v.resize(chunk_cap);
        size_t n_chunks = 0;

        int32_t rc = pp_tts_phonemize(
            tts, utf8_text, text_len, 500u,
            ids.v.data(), ids.v.size(),
            ends.v.data(), ends.v.size(),
            &n_chunks, error, error_size);
        if (rc != PP_SPEECH_OK || n_chunks == 0) {
            return rc;
        }

        if (n_chunks == 1) {
            return pp_tts_synthesize_ids(
                tts, ids.v.data(), static_cast<size_t>(ends.v[0]),
                speed, n_threads, is_cancelled, cancel_data,
                out_pcm, nullptr, error, error_size);
        }

        struct parts_guard {
            std::vector<pp_tts_pcm> v;
            explicit parts_guard(size_t n) : v(n, pp_tts_pcm{nullptr, 0}) {}
            ~parts_guard() { clear(); }
            void clear() {
                for (auto & part : v) {
                    pp_tts_pcm_free(&part);
                }
            }
        } parts_holder(n_chunks);
        auto & parts = parts_holder.v;

        size_t total_samples = 0;
        const size_t inter_pause = PP_SPEECH_TTS_SAMPLE_RATE / 10u; // 100 ms silence between split clauses
        int32_t start = 0;
        for (size_t c = 0; c < n_chunks; ++c) {
            const int32_t end = ends.v[c];
            const size_t  len = static_cast<size_t>(end - start);
            rc = pp_tts_synthesize_ids(
                tts, ids.v.data() + start, len,
                speed, n_threads, is_cancelled, cancel_data,
                &parts[c], nullptr, error, error_size);
            if (rc != PP_SPEECH_OK) {
                return rc;
            }
            if (parts[c].n_samples > PP_SPEECH_TTS_MAX_PCM * 4u - total_samples) {
                pp_speech::put_error(error, error_size, "combined synthesized audio exceeds safety bound");
                return PP_SPEECH_ERR_EVAL_FAILED;
            }
            total_samples += parts[c].n_samples;
            if (c + 1 < n_chunks) {
                total_samples += inter_pause;
            }
            start = end;
        }

        if (total_samples == 0) {
            return PP_SPEECH_OK;
        }
        auto * merged = static_cast<float *>(std::calloc(total_samples, sizeof(float)));
        if (merged == nullptr) {
            pp_speech::put_error(error, error_size, "out of memory merging synthesized chunks");
            return PP_SPEECH_ERR_NO_MEMORY;
        }
        size_t cursor = 0;
        for (size_t c = 0; c < n_chunks; ++c) {
            if (parts[c].n_samples > 0) {
                std::memcpy(merged + cursor, parts[c].samples, parts[c].n_samples * sizeof(float));
                cursor += parts[c].n_samples;
            }
            pp_tts_pcm_free(&parts[c]);
            if (c + 1 < n_chunks) {
                cursor += inter_pause;
            }
        }
        out_pcm->samples   = merged;
        out_pcm->n_samples = total_samples;
        return PP_SPEECH_OK;
    } catch (...) {
        pp_tts_pcm_free(out_pcm);
        pp_speech::put_error(error, error_size, "out of memory during Kokoro prose synthesis");
        return PP_SPEECH_ERR_NO_MEMORY;
    }
}
