#include "proseplow_speech.h"
#include "gguf_loader.h"

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstring>
#include <limits>
#include <memory>
#include <new>
#include <string>
#include <vector>

namespace {

constexpr double k_pi = 3.14159265358979323846;

// Avoids calling into JNI on every single ggml node while still noticing cancellation within ~1 ms.
struct cancel_throttler {
    pp_speech_cancel_fn fn = nullptr;
    void *              user_data = nullptr;
    int64_t             last_poll_us = 0;
    bool                cancelled = false;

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

struct whisper_enc_layer {
    ggml_tensor * attn_ln_w = nullptr;
    ggml_tensor * attn_ln_b = nullptr;
    ggml_tensor * q_w       = nullptr;
    ggml_tensor * q_b       = nullptr;
    ggml_tensor * k_w       = nullptr;
    ggml_tensor * v_w       = nullptr;
    ggml_tensor * v_b       = nullptr;
    ggml_tensor * out_w     = nullptr;
    ggml_tensor * out_b     = nullptr;
    ggml_tensor * ffn_ln_w  = nullptr;
    ggml_tensor * ffn_ln_b  = nullptr;
    ggml_tensor * fc1_w     = nullptr;
    ggml_tensor * fc1_b     = nullptr;
    ggml_tensor * fc2_w     = nullptr;
    ggml_tensor * fc2_b     = nullptr;
};

struct whisper_dec_layer {
    ggml_tensor * self_ln_w  = nullptr;
    ggml_tensor * self_ln_b  = nullptr;
    ggml_tensor * sq_w       = nullptr;
    ggml_tensor * sq_b       = nullptr;
    ggml_tensor * sk_w       = nullptr;
    ggml_tensor * sv_w       = nullptr;
    ggml_tensor * sv_b       = nullptr;
    ggml_tensor * sout_w     = nullptr;
    ggml_tensor * sout_b     = nullptr;

    ggml_tensor * cross_ln_w = nullptr;
    ggml_tensor * cross_ln_b = nullptr;
    ggml_tensor * cq_w       = nullptr;
    ggml_tensor * cq_b       = nullptr;
    ggml_tensor * ck_w       = nullptr;
    ggml_tensor * cv_w       = nullptr;
    ggml_tensor * cv_b       = nullptr;
    ggml_tensor * cout_w     = nullptr;
    ggml_tensor * cout_b     = nullptr;

    ggml_tensor * ffn_ln_w   = nullptr;
    ggml_tensor * ffn_ln_b   = nullptr;
    ggml_tensor * fc1_w      = nullptr;
    ggml_tensor * fc1_b      = nullptr;
    ggml_tensor * fc2_w      = nullptr;
    ggml_tensor * fc2_b      = nullptr;
};

ggml_tensor * layer_norm(
    ggml_context * ctx,
    ggml_tensor *  x,
    ggml_tensor *  w,
    ggml_tensor *  b,
    float          eps) {
    return ggml_add(ctx, ggml_mul(ctx, ggml_norm(ctx, x, eps), w), b);
}

ggml_tensor * linear_proj(
    ggml_context * ctx,
    ggml_tensor *  w,
    ggml_tensor *  b,
    ggml_tensor *  x) {
    ggml_tensor * y = ggml_mul_mat(ctx, w, x);
    return b != nullptr ? ggml_add(ctx, y, b) : y;
}

// Detects obvious decoder repetition loops on trailing noise (e.g. a 1-4 token phrase repeated >= 6 times).
bool is_repetition_loop(const std::vector<int32_t> & emitted) {
    const size_t n = emitted.size();
    for (size_t period = 1; period <= 4; ++period) {
        const size_t needed = period * 6;
        if (n < needed) {
            continue;
        }
        bool all_same = true;
        for (size_t k = 0; k < needed - period; ++k) {
            if (emitted[n - 1 - k] != emitted[n - 1 - k - period]) {
                all_same = false;
                break;
            }
        }
        if (all_same) {
            return true;
        }
    }
    return false;
}

} // namespace

struct pp_whisper {
    pp_speech::gguf_image image;

    uint32_t d_model              = 0;
    uint32_t enc_layers_n         = 0;
    uint32_t enc_heads            = 0;
    uint32_t enc_ffn              = 0;
    uint32_t dec_layers_n         = 0;
    uint32_t dec_heads            = 0;
    uint32_t dec_ffn              = 0;
    uint32_t max_src_pos          = 0;
    uint32_t max_tgt_pos          = 0;
    uint32_t vocab_size           = 0;
    uint32_t num_mel_bins         = 0;
    uint32_t sampling_rate        = 0;
    uint32_t n_fft                = 0;
    uint32_t hop_length           = 0;
    uint32_t n_samples_window     = 0;
    uint32_t nb_max_frames        = 0;
    float    ln_eps               = 1e-5f;

    uint32_t decoder_start_id     = 0;
    uint32_t eos_id               = 0;
    uint32_t pad_id               = 0;
    uint32_t no_timestamps_id     = 0;
    uint32_t first_special_id     = 0;

    std::vector<int32_t>  begin_suppress;
    std::vector<int32_t>  suppress;
    std::vector<uint32_t> token_offsets;
    std::vector<uint8_t>  token_bytes;

    // Precomputed [400, 402] real + imaginary windowed DFT basis for 400-pt Hann STFT.
    std::vector<float>    dft_basis;
    size_t                arena_bytes = 0;

    ggml_tensor * mel_filters     = nullptr;
    ggml_tensor * enc_conv1_w     = nullptr;
    ggml_tensor * enc_conv1_b     = nullptr;
    ggml_tensor * enc_conv2_w     = nullptr;
    ggml_tensor * enc_conv2_b     = nullptr;
    ggml_tensor * enc_pos_emb     = nullptr;
    ggml_tensor * enc_ln_w        = nullptr;
    ggml_tensor * enc_ln_b        = nullptr;
    std::vector<whisper_enc_layer> enc_layers;

    ggml_tensor * dec_tok_emb     = nullptr;
    ggml_tensor * dec_pos_emb     = nullptr;
    ggml_tensor * dec_ln_w        = nullptr;
    ggml_tensor * dec_ln_b        = nullptr;
    std::vector<whisper_dec_layer> dec_layers;
};

namespace {

int32_t init_whisper_from_loaded_image(std::unique_ptr<pp_whisper> & w, std::string & err) {
    std::string arch;
    if (!w->image.get_str("general.architecture", arch) || arch != "whisper") {
        err = "GGUF architecture is not whisper";
        return PP_SPEECH_ERR_LOAD_FAILED;
    }

    if (!w->image.get_u32("whisper.d_model", w->d_model) ||
        !w->image.get_u32("whisper.encoder_layers", w->enc_layers_n) ||
        !w->image.get_u32("whisper.encoder_attention_heads", w->enc_heads) ||
        !w->image.get_u32("whisper.encoder_ffn_dim", w->enc_ffn) ||
        !w->image.get_u32("whisper.decoder_layers", w->dec_layers_n) ||
        !w->image.get_u32("whisper.decoder_attention_heads", w->dec_heads) ||
        !w->image.get_u32("whisper.decoder_ffn_dim", w->dec_ffn) ||
        !w->image.get_u32("whisper.max_source_positions", w->max_src_pos) ||
        !w->image.get_u32("whisper.max_target_positions", w->max_tgt_pos) ||
        !w->image.get_u32("whisper.vocab_size", w->vocab_size) ||
        !w->image.get_u32("whisper.num_mel_bins", w->num_mel_bins) ||
        !w->image.get_u32("whisper.sampling_rate", w->sampling_rate) ||
        !w->image.get_u32("whisper.n_fft", w->n_fft) ||
        !w->image.get_u32("whisper.hop_length", w->hop_length) ||
        !w->image.get_u32("whisper.n_samples", w->n_samples_window) ||
        !w->image.get_u32("whisper.nb_max_frames", w->nb_max_frames) ||
        !w->image.get_f32("whisper.layernorm_eps", w->ln_eps) ||
        !w->image.get_u32("whisper.decoder_start_token_id", w->decoder_start_id) ||
        !w->image.get_u32("whisper.eos_token_id", w->eos_id) ||
        !w->image.get_u32("whisper.pad_token_id", w->pad_id) ||
        !w->image.get_u32("whisper.no_timestamps_token_id", w->no_timestamps_id) ||
        !w->image.get_u32("whisper.first_special_token_id", w->first_special_id)) {
        err = "missing Whisper hyperparameter metadata in GGUF";
        return PP_SPEECH_ERR_LOAD_FAILED;
    }

    if (w->d_model == 0 || w->d_model > 2048 ||
        w->enc_ffn == 0 || w->enc_ffn > 8192 ||
        w->dec_ffn == 0 || w->dec_ffn > 8192 ||
        w->enc_heads == 0 || w->enc_heads > 64 ||
        w->dec_heads == 0 || w->dec_heads > 64 ||
        (w->d_model % w->enc_heads) != 0 || (w->d_model % w->dec_heads) != 0 ||
        w->enc_layers_n == 0 || w->enc_layers_n > 32 || w->dec_layers_n == 0 || w->dec_layers_n > 32 ||
        w->sampling_rate != PP_SPEECH_SAMPLE_RATE || w->n_fft != 400 || w->hop_length != 160 ||
        w->n_samples_window != PP_SPEECH_WHISPER_MAX_PCM || w->nb_max_frames != 3000 ||
        w->max_src_pos != 1500 || w->max_tgt_pos < 16 || w->max_tgt_pos > 1024 ||
        w->num_mel_bins != 80 || w->vocab_size < 1024 || w->vocab_size > 131072 ||
        w->decoder_start_id >= w->vocab_size || w->eos_id >= w->vocab_size ||
        w->no_timestamps_id >= w->vocab_size || w->first_special_id > w->vocab_size) {
        err = "unsupported Whisper model dimensions in GGUF";
        return PP_SPEECH_ERR_LOAD_FAILED;
    }

    // Dynamically size the reusable ggml compute arena from the model's validated dimensions across
    // all 5 stages (STFT/Mel, Conv1d stem, encoder layer, cross-KV precompute, and decoder step).
    {
        const uint64_t u_dm        = w->d_model;
        const uint64_t u_effn      = w->enc_ffn;
        const uint64_t u_dffn      = w->dec_ffn;
        const uint64_t u_eheads    = w->enc_heads;
        const uint64_t u_dheads    = w->dec_heads;
        const uint64_t u_dlayers   = w->dec_layers_n;
        const uint64_t u_nsrc      = w->max_src_pos;
        const uint64_t u_max_steps = std::min<uint64_t>(224, w->max_tgt_pos);
        const uint64_t u_vocab     = w->vocab_size;

        const uint64_t stage1_floats = 400ull * 402ull + 400ull * 3000ull + 402ull * 3000ull +
                                       4ull * 201ull * 3000ull + 80ull * 3000ull;
        const uint64_t stage2_floats = 80ull * 3000ull + 240ull * 3000ull + 5ull * u_dm * 3000ull +
                                       3ull * u_dm * u_nsrc + 8ull * u_dm * u_nsrc;
        const uint64_t stage3_floats = 24ull * u_dm * u_nsrc + u_eheads * u_nsrc * u_nsrc +
                                       4ull * u_effn * u_nsrc;
        const uint64_t stage4_floats = (4ull + 6ull * u_dlayers) * u_dm * u_nsrc;
        const uint64_t stage5_floats = u_dlayers * (24ull * u_dm + 5ull * u_dm * u_max_steps +
                                       u_dheads * u_max_steps + 2ull * u_dm * u_nsrc +
                                       u_dheads * u_nsrc + 4ull * u_dffn) + 4ull * u_dm + u_vocab;

        uint64_t peak_floats = std::max({stage1_floats, stage2_floats, stage3_floats, stage4_floats, stage5_floats});
        const uint64_t overhead_bytes = static_cast<uint64_t>(ggml_graph_overhead()) * 2ull +
                                        static_cast<uint64_t>(ggml_tensor_overhead()) * 2048ull +
                                        (16ull * 1024ull * 1024ull);
        const uint64_t needed_bytes = peak_floats * sizeof(float) + overhead_bytes;
        constexpr uint64_t k_max_arena_bytes = 512ull * 1024ull * 1024ull;
        if (needed_bytes > k_max_arena_bytes || needed_bytes > static_cast<uint64_t>(std::numeric_limits<size_t>::max())) {
            err = "Whisper model compute arena exceeds 512 MiB safety ceiling";
            return PP_SPEECH_ERR_LOAD_FAILED;
        }
        w->arena_bytes = static_cast<size_t>(needed_bytes);
    }

    const auto bs_it = w->image.i32_arr_kv.find("whisper.begin_suppress_tokens");
    const auto sp_it = w->image.i32_arr_kv.find("whisper.suppress_tokens");
    const auto to_it = w->image.u32_arr_kv.find("whisper.token_offsets");
    const auto tb_it = w->image.u8_arr_kv.find("whisper.token_bytes");
    if (bs_it == w->image.i32_arr_kv.end() || sp_it == w->image.i32_arr_kv.end() ||
        to_it == w->image.u32_arr_kv.end() || tb_it == w->image.u8_arr_kv.end()) {
        err = "missing Whisper vocabulary or token-suppression arrays in GGUF";
        return PP_SPEECH_ERR_LOAD_FAILED;
    }
    w->begin_suppress = bs_it->second;
    w->suppress       = sp_it->second;
    w->token_offsets  = to_it->second;
    w->token_bytes    = tb_it->second;

    if (w->token_offsets.size() != static_cast<size_t>(w->vocab_size) + 1 || w->token_offsets.front() != 0 ||
        w->token_offsets.back() != w->token_bytes.size()) {
        err = "corrupt Whisper token offset table";
        return PP_SPEECH_ERR_LOAD_FAILED;
    }
    for (size_t i = 0; i < w->vocab_size; ++i) {
        if (w->token_offsets[i] > w->token_offsets[i + 1]) {
            err = "non-monotonic Whisper token offsets";
            return PP_SPEECH_ERR_LOAD_FAILED;
        }
    }

    const int64_t dm = static_cast<int64_t>(w->d_model);
    const int64_t effn = static_cast<int64_t>(w->enc_ffn);
    const int64_t dffn = static_cast<int64_t>(w->dec_ffn);
    const int64_t n_freq = static_cast<int64_t>(w->n_fft / 2 + 1);

    w->mel_filters = w->image.require_tensor("mel_filters", 2, n_freq, static_cast<int64_t>(w->num_mel_bins), 1, err);
    w->enc_conv1_w = w->image.require_tensor("model.encoder.conv1.weight", 3, 3, static_cast<int64_t>(w->num_mel_bins), dm, err);
    w->enc_conv1_b = w->image.require_tensor("model.encoder.conv1.bias", 1, dm, 1, 1, err);
    w->enc_conv2_w = w->image.require_tensor("model.encoder.conv2.weight", 3, 3, dm, dm, err);
    w->enc_conv2_b = w->image.require_tensor("model.encoder.conv2.bias", 1, dm, 1, 1, err);
    w->enc_pos_emb = w->image.require_tensor("model.encoder.embed_positions.weight", 2, dm, static_cast<int64_t>(w->max_src_pos), 1, err);
    w->enc_ln_w    = w->image.require_tensor("model.encoder.layer_norm.weight", 1, dm, 1, 1, err);
    w->enc_ln_b    = w->image.require_tensor("model.encoder.layer_norm.bias", 1, dm, 1, 1, err);
    if (!w->mel_filters || !w->enc_conv1_w || !w->enc_conv1_b || !w->enc_conv2_w || !w->enc_conv2_b ||
        !w->enc_pos_emb || !w->enc_ln_w || !w->enc_ln_b) {
        return PP_SPEECH_ERR_LOAD_FAILED;
    }

    w->enc_layers.resize(w->enc_layers_n);
    for (uint32_t i = 0; i < w->enc_layers_n; ++i) {
        const std::string p = "model.encoder.layers." + std::to_string(i);
        auto & ly = w->enc_layers[i];
        ly.attn_ln_w = w->image.require_tensor(p + ".self_attn_layer_norm.weight", 1, dm, 1, 1, err);
        ly.attn_ln_b = w->image.require_tensor(p + ".self_attn_layer_norm.bias", 1, dm, 1, 1, err);
        ly.q_w       = w->image.require_tensor(p + ".self_attn.q_proj.weight", 2, dm, dm, 1, err);
        ly.q_b       = w->image.require_tensor(p + ".self_attn.q_proj.bias", 1, dm, 1, 1, err);
        ly.k_w       = w->image.require_tensor(p + ".self_attn.k_proj.weight", 2, dm, dm, 1, err);
        ly.v_w       = w->image.require_tensor(p + ".self_attn.v_proj.weight", 2, dm, dm, 1, err);
        ly.v_b       = w->image.require_tensor(p + ".self_attn.v_proj.bias", 1, dm, 1, 1, err);
        ly.out_w     = w->image.require_tensor(p + ".self_attn.out_proj.weight", 2, dm, dm, 1, err);
        ly.out_b     = w->image.require_tensor(p + ".self_attn.out_proj.bias", 1, dm, 1, 1, err);
        ly.ffn_ln_w  = w->image.require_tensor(p + ".final_layer_norm.weight", 1, dm, 1, 1, err);
        ly.ffn_ln_b  = w->image.require_tensor(p + ".final_layer_norm.bias", 1, dm, 1, 1, err);
        ly.fc1_w     = w->image.require_tensor(p + ".fc1.weight", 2, dm, effn, 1, err);
        ly.fc1_b     = w->image.require_tensor(p + ".fc1.bias", 1, effn, 1, 1, err);
        ly.fc2_w     = w->image.require_tensor(p + ".fc2.weight", 2, effn, dm, 1, err);
        ly.fc2_b     = w->image.require_tensor(p + ".fc2.bias", 1, dm, 1, 1, err);
        if (!ly.attn_ln_w || !ly.attn_ln_b || !ly.q_w || !ly.q_b || !ly.k_w || !ly.v_w || !ly.v_b ||
            !ly.out_w || !ly.out_b || !ly.ffn_ln_w || !ly.ffn_ln_b || !ly.fc1_w || !ly.fc1_b || !ly.fc2_w || !ly.fc2_b) {
            return PP_SPEECH_ERR_LOAD_FAILED;
        }
    }

    w->dec_tok_emb = w->image.require_tensor("model.decoder.embed_tokens.weight", 2, dm, static_cast<int64_t>(w->vocab_size), 1, err);
    w->dec_pos_emb = w->image.require_tensor("model.decoder.embed_positions.weight", 2, dm, static_cast<int64_t>(w->max_tgt_pos), 1, err);
    w->dec_ln_w    = w->image.require_tensor("model.decoder.layer_norm.weight", 1, dm, 1, 1, err);
    w->dec_ln_b    = w->image.require_tensor("model.decoder.layer_norm.bias", 1, dm, 1, 1, err);
    if (!w->dec_tok_emb || !w->dec_pos_emb || !w->dec_ln_w || !w->dec_ln_b) {
        return PP_SPEECH_ERR_LOAD_FAILED;
    }

    w->dec_layers.resize(w->dec_layers_n);
    for (uint32_t i = 0; i < w->dec_layers_n; ++i) {
        const std::string p = "model.decoder.layers." + std::to_string(i);
        auto & ly = w->dec_layers[i];
        ly.self_ln_w  = w->image.require_tensor(p + ".self_attn_layer_norm.weight", 1, dm, 1, 1, err);
        ly.self_ln_b  = w->image.require_tensor(p + ".self_attn_layer_norm.bias", 1, dm, 1, 1, err);
        ly.sq_w       = w->image.require_tensor(p + ".self_attn.q_proj.weight", 2, dm, dm, 1, err);
        ly.sq_b       = w->image.require_tensor(p + ".self_attn.q_proj.bias", 1, dm, 1, 1, err);
        ly.sk_w       = w->image.require_tensor(p + ".self_attn.k_proj.weight", 2, dm, dm, 1, err);
        ly.sv_w       = w->image.require_tensor(p + ".self_attn.v_proj.weight", 2, dm, dm, 1, err);
        ly.sv_b       = w->image.require_tensor(p + ".self_attn.v_proj.bias", 1, dm, 1, 1, err);
        ly.sout_w     = w->image.require_tensor(p + ".self_attn.out_proj.weight", 2, dm, dm, 1, err);
        ly.sout_b     = w->image.require_tensor(p + ".self_attn.out_proj.bias", 1, dm, 1, 1, err);

        ly.cross_ln_w = w->image.require_tensor(p + ".encoder_attn_layer_norm.weight", 1, dm, 1, 1, err);
        ly.cross_ln_b = w->image.require_tensor(p + ".encoder_attn_layer_norm.bias", 1, dm, 1, 1, err);
        ly.cq_w       = w->image.require_tensor(p + ".encoder_attn.q_proj.weight", 2, dm, dm, 1, err);
        ly.cq_b       = w->image.require_tensor(p + ".encoder_attn.q_proj.bias", 1, dm, 1, 1, err);
        ly.ck_w       = w->image.require_tensor(p + ".encoder_attn.k_proj.weight", 2, dm, dm, 1, err);
        ly.cv_w       = w->image.require_tensor(p + ".encoder_attn.v_proj.weight", 2, dm, dm, 1, err);
        ly.cv_b       = w->image.require_tensor(p + ".encoder_attn.v_proj.bias", 1, dm, 1, 1, err);
        ly.cout_w     = w->image.require_tensor(p + ".encoder_attn.out_proj.weight", 2, dm, dm, 1, err);
        ly.cout_b     = w->image.require_tensor(p + ".encoder_attn.out_proj.bias", 1, dm, 1, 1, err);

        ly.ffn_ln_w   = w->image.require_tensor(p + ".final_layer_norm.weight", 1, dm, 1, 1, err);
        ly.ffn_ln_b   = w->image.require_tensor(p + ".final_layer_norm.bias", 1, dm, 1, 1, err);
        ly.fc1_w      = w->image.require_tensor(p + ".fc1.weight", 2, dm, dffn, 1, err);
        ly.fc1_b      = w->image.require_tensor(p + ".fc1.bias", 1, dffn, 1, 1, err);
        ly.fc2_w      = w->image.require_tensor(p + ".fc2.weight", 2, dffn, dm, 1, err);
        ly.fc2_b      = w->image.require_tensor(p + ".fc2.bias", 1, dm, 1, 1, err);

        if (!ly.self_ln_w || !ly.self_ln_b || !ly.sq_w || !ly.sq_b || !ly.sk_w || !ly.sv_w || !ly.sv_b ||
            !ly.sout_w || !ly.sout_b || !ly.cross_ln_w || !ly.cross_ln_b || !ly.cq_w || !ly.cq_b ||
            !ly.ck_w || !ly.cv_w || !ly.cv_b || !ly.cout_w || !ly.cout_b ||
            !ly.ffn_ln_w || !ly.ffn_ln_b || !ly.fc1_w || !ly.fc1_b || !ly.fc2_w || !ly.fc2_b) {
            return PP_SPEECH_ERR_LOAD_FAILED;
        }
    }

    // Precompute [400, 402] windowed DFT matrix (rows 0..200 real, rows 201..401 imag).
    w->dft_basis.resize(402 * 400);
    for (int n = 0; n < 400; ++n) {
        const double hann = 0.5 * (1.0 - std::cos(2.0 * k_pi * static_cast<double>(n) / 400.0));
        for (int k = 0; k < 201; ++k) {
            const double angle = 2.0 * k_pi * static_cast<double>(k) * static_cast<double>(n) / 400.0;
            w->dft_basis[static_cast<size_t>(k) * 400 + static_cast<size_t>(n)] =
                static_cast<float>(hann * std::cos(angle));
            w->dft_basis[static_cast<size_t>(201 + k) * 400 + static_cast<size_t>(n)] =
                static_cast<float>(-hann * std::sin(angle));
        }
    }

    return PP_SPEECH_OK;
}

struct scratch_guard {
    std::vector<float>   sig;
    std::vector<float>   frames;
    std::vector<float>   mel;
    std::vector<float>   enc_state;
    std::vector<float>   cross_k;
    std::vector<float>   cross_vt;
    std::vector<float>   self_k;
    std::vector<float>   self_vt;
    std::vector<float>   logits;
    std::vector<int32_t> tokens;
    std::vector<int32_t> emitted;
    std::string          decoded;
    std::vector<uint8_t> work_buf;

    ~scratch_guard() {
        auto wipe_vec = [](auto & v) {
            if (v.data() != nullptr && v.capacity() > 0) {
                pp_speech_wipe(v.data(), v.capacity() * sizeof(v[0]));
            }
        };
        wipe_vec(sig);
        wipe_vec(frames);
        wipe_vec(mel);
        wipe_vec(enc_state);
        wipe_vec(cross_k);
        wipe_vec(cross_vt);
        wipe_vec(self_k);
        wipe_vec(self_vt);
        wipe_vec(logits);
        wipe_vec(tokens);
        wipe_vec(emitted);
        if (!decoded.empty()) {
            pp_speech_wipe(&decoded[0], decoded.size());
        }
        wipe_vec(work_buf);
        pp_speech::release_free_pages();
    }
};

} // namespace

extern "C" int32_t pp_whisper_open_path(
    const char *         path,
    struct pp_whisper ** out_whisper,
    char *               error,
    size_t               error_size) {
    pp_speech::put_error(error, error_size, "");
    if (out_whisper == nullptr) {
        return PP_SPEECH_ERR_INVALID_ARG;
    }
    *out_whisper = nullptr;
    try {
        std::unique_ptr<pp_whisper> w(new (std::nothrow) pp_whisper());
        if (!w) {
            pp_speech::put_error(error, error_size, "out of memory");
            return PP_SPEECH_ERR_NO_MEMORY;
        }
        std::string err;
        int32_t rc = w->image.open_path(path, err);
        if (rc == PP_SPEECH_OK) {
            rc = init_whisper_from_loaded_image(w, err);
        }
        if (rc != PP_SPEECH_OK) {
            pp_speech::put_error(error, error_size, err);
            return rc;
        }
        *out_whisper = w.release();
        return PP_SPEECH_OK;
    } catch (...) {
        pp_speech::put_error(error, error_size, "unexpected exception opening Whisper model");
        return PP_SPEECH_ERR_LOAD_FAILED;
    }
}

extern "C" int32_t pp_whisper_open_fd(
    int                  fd,
    int64_t              offset,
    int64_t              length,
    struct pp_whisper ** out_whisper,
    char *               error,
    size_t               error_size) {
    pp_speech::put_error(error, error_size, "");
    if (out_whisper == nullptr) {
        return PP_SPEECH_ERR_INVALID_ARG;
    }
    *out_whisper = nullptr;
    try {
        std::unique_ptr<pp_whisper> w(new (std::nothrow) pp_whisper());
        if (!w) {
            pp_speech::put_error(error, error_size, "out of memory");
            return PP_SPEECH_ERR_NO_MEMORY;
        }
        std::string err;
        int32_t rc = w->image.open_fd(fd, offset, length, err);
        if (rc == PP_SPEECH_OK) {
            rc = init_whisper_from_loaded_image(w, err);
        }
        if (rc != PP_SPEECH_OK) {
            pp_speech::put_error(error, error_size, err);
            return rc;
        }
        *out_whisper = w.release();
        return PP_SPEECH_OK;
    } catch (...) {
        pp_speech::put_error(error, error_size, "unexpected exception opening Whisper model");
        return PP_SPEECH_ERR_LOAD_FAILED;
    }
}

extern "C" int32_t pp_whisper_vocab_size(const struct pp_whisper * whisper) {
    return whisper != nullptr ? static_cast<int32_t>(whisper->vocab_size) : 0;
}

extern "C" int32_t pp_whisper_transcribe(
    struct pp_whisper *        whisper,
    const float *              pcm_samples,
    int32_t                    n_samples,
    int32_t                    n_threads,
    pp_speech_cancel_fn        is_cancelled,
    void *                     cancel_data,
    char *                     out_utf8,
    size_t                     out_cap,
    size_t *                   out_len,
    struct pp_whisper_result * diag,
    char *                     error,
    size_t                     error_size) {
    pp_speech::put_error(error, error_size, "");
    if (out_utf8 != nullptr && out_cap > 0) {
        out_utf8[0] = '\0';
    }
    if (out_len != nullptr) {
        *out_len = 0;
    }
    if (diag != nullptr) {
        diag->n_tokens = 0;
    }
    if (whisper == nullptr || out_utf8 == nullptr || out_cap == 0 || out_len == nullptr ||
        n_samples < 0 || n_samples > PP_SPEECH_WHISPER_MAX_PCM || (n_samples > 0 && pcm_samples == nullptr)) {
        pp_speech::put_error(error, error_size, "invalid argument to pp_whisper_transcribe");
        return PP_SPEECH_ERR_INVALID_ARG;
    }
    if (n_samples == 0) {
        return PP_SPEECH_OK;
    }

    cancel_throttler cancel{is_cancelled, cancel_data, 0, false};
    if (cancel.poll_now()) {
        pp_speech::put_error(error, error_size, "speech computation cancelled");
        return PP_SPEECH_ERR_CANCELLED;
    }

    // Silence gate: reject digital silence / sub-noise-floor chunks so Whisper never hallucinates on empty audio.
    double sum_sq = 0.0;
    float peak = 0.0f;
    for (int32_t i = 0; i < n_samples; ++i) {
        const float s = pcm_samples[i];
        if (!std::isfinite(s)) {
            pp_speech::put_error(error, error_size, "non-finite PCM sample in pp_whisper_transcribe");
            return PP_SPEECH_ERR_INVALID_ARG;
        }
        const float a = std::fabs(s);
        if (a > peak) {
            peak = a;
        }
        sum_sq += static_cast<double>(s) * static_cast<double>(s);
    }
    const float rms = static_cast<float>(std::sqrt(sum_sq / static_cast<double>(n_samples)));
    if (rms < 1e-4f || peak < 5e-4f) {
        return PP_SPEECH_OK;
    }

    scratch_guard scratch;
    pp_speech::cpu_runner runner;
    std::string err;
    if (!runner.init(n_threads, &cancel_throttler::ggml_abort_cb, &cancel, err)) {
        pp_speech::put_error(error, error_size, err);
        return PP_SPEECH_ERR_EVAL_FAILED;
    }

    try {
        const int64_t dm     = static_cast<int64_t>(whisper->d_model);
        const int64_t n_src  = static_cast<int64_t>(whisper->max_src_pos); // 1500
        const int64_t e_hd   = dm / static_cast<int64_t>(whisper->enc_heads);
        const int64_t d_hd   = dm / static_cast<int64_t>(whisper->dec_heads);
        const float   e_scale = 1.0f / std::sqrt(static_cast<float>(e_hd));
        const float   d_scale = 1.0f / std::sqrt(static_cast<float>(d_hd));
        const size_t  max_steps = std::min<size_t>(224, whisper->max_tgt_pos);

        // One reusable compute arena sized dynamically from the loaded model's dimensions at open
        // time, wiped unconditionally across its full capacity on exit.
        scratch.work_buf.resize(whisper->arena_bytes);

        // 1. Audio frontend: reflect-pad 30 s window by n_fft/2 = 200 on each end -> 3,000 frames of 400 samples.
        scratch.sig.assign(480400, 0.0f);
        std::memcpy(scratch.sig.data() + 200, pcm_samples, static_cast<size_t>(n_samples) * sizeof(float));
        for (int k = 0; k < 200; ++k) {
            scratch.sig[static_cast<size_t>(199 - k)] = scratch.sig[static_cast<size_t>(201 + k)];
            scratch.sig[static_cast<size_t>(480200 + k)] = scratch.sig[static_cast<size_t>(480198 - k)];
        }
        scratch.frames.resize(3000 * 400);
        for (size_t t = 0; t < 3000; ++t) {
            std::memcpy(
                scratch.frames.data() + t * 400,
                scratch.sig.data() + t * 160,
                400 * sizeof(float));
        }
        pp_speech_wipe(scratch.sig.data(), scratch.sig.size() * sizeof(float));
        std::vector<float>().swap(scratch.sig);

        scratch.mel.resize(80 * 3000);
        {
            ggml_init_params p = {scratch.work_buf.size(), scratch.work_buf.data(), false};
            ggml_context * gctx = ggml_init(p);
            if (gctx == nullptr) {
                pp_speech::put_error(error, error_size, "failed to allocate STFT graph context");
                return PP_SPEECH_ERR_NO_MEMORY;
            }
            ggml_tensor * basis = ggml_new_tensor_2d(gctx, GGML_TYPE_F32, 400, 402);
            ggml_tensor * frm   = ggml_new_tensor_2d(gctx, GGML_TYPE_F32, 400, 3000);
            std::memcpy(basis->data, whisper->dft_basis.data(), 402 * 400 * sizeof(float));
            std::memcpy(frm->data, scratch.frames.data(), 3000 * 400 * sizeof(float));

            ggml_tensor * stft  = ggml_mul_mat(gctx, basis, frm); // [402, 3000]
            ggml_tensor * re    = ggml_view_2d(gctx, stft, 201, 3000, stft->nb[1], 0);
            ggml_tensor * im    = ggml_view_2d(gctx, stft, 201, 3000, stft->nb[1], 201 * sizeof(float));
            ggml_tensor * power = ggml_add(gctx, ggml_sqr(gctx, re), ggml_sqr(gctx, im)); // [201, 3000]
            ggml_tensor * mels  = ggml_mul_mat(gctx, whisper->mel_filters, power);         // [80, 3000]

            ggml_cgraph * gf = ggml_new_graph(gctx);
            ggml_build_forward_expand(gf, mels);
            bool aborted = false;
            const bool ok = runner.compute(gf, &aborted, err);
            if (ok) {
                const float * raw_mel = static_cast<const float *>(mels->data);
                float max_log = -std::numeric_limits<float>::infinity();
                // Transpose [80 (ne0), 3000 (ne1)] -> [3000 (ne0), 80 (ne1)] while taking log10.
                for (size_t t = 0; t < 3000; ++t) {
                    for (size_t m = 0; m < 80; ++m) {
                        const float v = std::log10(std::max(raw_mel[t * 80 + m], 1e-10f));
                        scratch.mel[m * 3000 + t] = v;
                        if (v > max_log) {
                            max_log = v;
                        }
                    }
                }
                const float floor_val = max_log - 8.0f;
                for (float & v : scratch.mel) {
                    v = (std::max(v, floor_val) + 4.0f) * 0.25f;
                }
            }
            ggml_free(gctx);
            pp_speech_wipe(scratch.frames.data(), scratch.frames.size() * sizeof(float));
            std::vector<float>().swap(scratch.frames);
            if (!ok) {
                pp_speech::put_error(error, error_size, err);
                return aborted ? PP_SPEECH_ERR_CANCELLED : PP_SPEECH_ERR_EVAL_FAILED;
            }
        }

        // 2. Encoder Conv1d + GELU stem -> [d_model, 1500].
        scratch.enc_state.resize(static_cast<size_t>(dm * n_src));
        {
            ggml_init_params p = {scratch.work_buf.size(), scratch.work_buf.data(), false};
            ggml_context * gctx = ggml_init(p);
            if (gctx == nullptr) {
                pp_speech::put_error(error, error_size, "failed to allocate encoder stem context");
                return PP_SPEECH_ERR_NO_MEMORY;
            }
            ggml_tensor * mel_in = ggml_new_tensor_3d(gctx, GGML_TYPE_F32, 3000, 80, 1);
            std::memcpy(mel_in->data, scratch.mel.data(), scratch.mel.size() * sizeof(float));

            ggml_tensor * c1 = pp_speech::build_conv_1d(gctx, whisper->enc_conv1_w, mel_in, 1, 1);
            c1 = ggml_gelu_erf(gctx, ggml_add(gctx, c1, ggml_reshape_3d(gctx, whisper->enc_conv1_b, 1, dm, 1)));

            ggml_tensor * c2 = pp_speech::build_conv_1d(gctx, whisper->enc_conv2_w, c1, 2, 1);
            c2 = ggml_gelu_erf(gctx, ggml_add(gctx, c2, ggml_reshape_3d(gctx, whisper->enc_conv2_b, 1, dm, 1)));

            ggml_tensor * x = ggml_cont(gctx, ggml_transpose(gctx, ggml_reshape_2d(gctx, c2, n_src, dm)));
            ggml_tensor * pos = whisper->enc_pos_emb->type == GGML_TYPE_F32
                ? whisper->enc_pos_emb
                : ggml_cast(gctx, whisper->enc_pos_emb, GGML_TYPE_F32);
            x = ggml_add(gctx, x, pos);

            ggml_cgraph * gf = ggml_new_graph(gctx);
            ggml_build_forward_expand(gf, x);
            bool aborted = false;
            const bool ok = runner.compute(gf, &aborted, err);
            if (ok) {
                std::memcpy(scratch.enc_state.data(), x->data, scratch.enc_state.size() * sizeof(float));
            }
            ggml_free(gctx);
            pp_speech_wipe(scratch.mel.data(), scratch.mel.size() * sizeof(float));
            std::vector<float>().swap(scratch.mel);
            if (!ok) {
                pp_speech::put_error(error, error_size, err);
                return aborted ? PP_SPEECH_ERR_CANCELLED : PP_SPEECH_ERR_EVAL_FAILED;
            }
        }

        // 3. Encoder transformer layers (layer-by-layer so work_buf stays bounded and responsive to cancellation).
        for (uint32_t l = 0; l < whisper->enc_layers_n; ++l) {
            if (cancel.poll_now()) {
                pp_speech::put_error(error, error_size, "speech computation cancelled");
                return PP_SPEECH_ERR_CANCELLED;
            }
            const auto & ly = whisper->enc_layers[l];
            ggml_init_params p = {scratch.work_buf.size(), scratch.work_buf.data(), false};
            ggml_context * gctx = ggml_init(p);
            if (gctx == nullptr) {
                pp_speech::put_error(error, error_size, "failed to allocate encoder layer context");
                return PP_SPEECH_ERR_NO_MEMORY;
            }
            ggml_tensor * x = ggml_new_tensor_2d(gctx, GGML_TYPE_F32, dm, n_src);
            std::memcpy(x->data, scratch.enc_state.data(), scratch.enc_state.size() * sizeof(float));

            ggml_tensor * cur = layer_norm(gctx, x, ly.attn_ln_w, ly.attn_ln_b, whisper->ln_eps);
            ggml_tensor * Q   = linear_proj(gctx, ly.q_w, ly.q_b, cur);
            ggml_tensor * K   = linear_proj(gctx, ly.k_w, nullptr, cur);
            ggml_tensor * V   = linear_proj(gctx, ly.v_w, ly.v_b, cur);

            const int64_t nh = static_cast<int64_t>(whisper->enc_heads);
            ggml_tensor * Q3  = ggml_permute(gctx, ggml_reshape_3d(gctx, Q, e_hd, nh, n_src), 0, 2, 1, 3);
            ggml_tensor * K3  = ggml_permute(gctx, ggml_reshape_3d(gctx, K, e_hd, nh, n_src), 0, 2, 1, 3);
            ggml_tensor * Vt  = ggml_cont(gctx, ggml_permute(gctx, ggml_reshape_3d(gctx, V, e_hd, nh, n_src), 1, 2, 0, 3));

            ggml_tensor * KQ  = ggml_mul_mat(gctx, K3, Q3); // [1500, 1500, nh]
            KQ = ggml_soft_max_ext_inplace(gctx, KQ, nullptr, e_scale, 0.0f);
            ggml_tensor * KQV = ggml_mul_mat(gctx, Vt, KQ); // [e_hd, 1500, nh]
            ggml_tensor * merged = ggml_reshape_2d(gctx, ggml_cont(gctx, ggml_permute(gctx, KQV, 0, 2, 1, 3)), dm, n_src);

            x = ggml_add(gctx, x, linear_proj(gctx, ly.out_w, ly.out_b, merged));

            cur = layer_norm(gctx, x, ly.ffn_ln_w, ly.ffn_ln_b, whisper->ln_eps);
            ggml_tensor * ffn = ggml_gelu_erf(gctx, linear_proj(gctx, ly.fc1_w, ly.fc1_b, cur));
            ffn = linear_proj(gctx, ly.fc2_w, ly.fc2_b, ffn);
            ggml_tensor * out = ggml_add(gctx, x, ffn);

            ggml_cgraph * gf = ggml_new_graph(gctx);
            ggml_build_forward_expand(gf, out);
            bool aborted = false;
            const bool ok = runner.compute(gf, &aborted, err);
            if (ok) {
                std::memcpy(scratch.enc_state.data(), out->data, scratch.enc_state.size() * sizeof(float));
            }
            ggml_free(gctx);
            if (!ok) {
                pp_speech::put_error(error, error_size, err);
                return aborted ? PP_SPEECH_ERR_CANCELLED : PP_SPEECH_ERR_EVAL_FAILED;
            }
        }

        // 4. Final encoder LayerNorm + precomputation of decoder cross-attention K and V_trans for all decoder layers.
        const size_t cross_layer_floats = static_cast<size_t>(dm * n_src);
        scratch.cross_k.resize(whisper->dec_layers_n * cross_layer_floats);
        scratch.cross_vt.resize(whisper->dec_layers_n * cross_layer_floats);
        {
            ggml_init_params p = {scratch.work_buf.size(), scratch.work_buf.data(), false};
            ggml_context * gctx = ggml_init(p);
            if (gctx == nullptr) {
                pp_speech::put_error(error, error_size, "failed to allocate cross-KV context");
                return PP_SPEECH_ERR_NO_MEMORY;
            }
            ggml_tensor * x = ggml_new_tensor_2d(gctx, GGML_TYPE_F32, dm, n_src);
            std::memcpy(x->data, scratch.enc_state.data(), scratch.enc_state.size() * sizeof(float));
            ggml_tensor * enc_out = layer_norm(gctx, x, whisper->enc_ln_w, whisper->enc_ln_b, whisper->ln_eps);

            const int64_t nh = static_cast<int64_t>(whisper->dec_heads);
            std::vector<ggml_tensor *> ck_nodes(whisper->dec_layers_n);
            std::vector<ggml_tensor *> cv_nodes(whisper->dec_layers_n);
            ggml_cgraph * gf = ggml_new_graph(gctx);
            for (uint32_t l = 0; l < whisper->dec_layers_n; ++l) {
                const auto & ly = whisper->dec_layers[l];
                ggml_tensor * K = linear_proj(gctx, ly.ck_w, nullptr, enc_out);
                ggml_tensor * V = linear_proj(gctx, ly.cv_w, ly.cv_b, enc_out);
                ck_nodes[l] = ggml_cont(gctx, ggml_permute(gctx, ggml_reshape_3d(gctx, K, d_hd, nh, n_src), 0, 2, 1, 3)); // [d_hd, 1500, nh]
                cv_nodes[l] = ggml_cont(gctx, ggml_permute(gctx, ggml_reshape_3d(gctx, V, d_hd, nh, n_src), 1, 2, 0, 3)); // [1500, d_hd, nh]
                ggml_build_forward_expand(gf, ck_nodes[l]);
                ggml_build_forward_expand(gf, cv_nodes[l]);
            }

            bool aborted = false;
            const bool ok = runner.compute(gf, &aborted, err);
            if (ok) {
                for (uint32_t l = 0; l < whisper->dec_layers_n; ++l) {
                    std::memcpy(scratch.cross_k.data() + l * cross_layer_floats, ck_nodes[l]->data, cross_layer_floats * sizeof(float));
                    std::memcpy(scratch.cross_vt.data() + l * cross_layer_floats, cv_nodes[l]->data, cross_layer_floats * sizeof(float));
                }
            }
            ggml_free(gctx);
            pp_speech_wipe(scratch.enc_state.data(), scratch.enc_state.size() * sizeof(float));
            std::vector<float>().swap(scratch.enc_state);
            if (!ok) {
                pp_speech::put_error(error, error_size, err);
                return aborted ? PP_SPEECH_ERR_CANCELLED : PP_SPEECH_ERR_EVAL_FAILED;
            }
        }

        // 5. Greedy autoregressive English decoder:
        //    pos = 0: <|startoftranscript|> (50257)
        //    pos = 1: <|notimestamps|>      (50362) -> first predicted token
        //    pos = 2..max_steps-1: greedy tokens until <|endoftext|> (50256).
        const int64_t nh = static_cast<int64_t>(whisper->dec_heads);
        // Self-attention KV cache stored as [layer, head, pos, d_hd] for K and [layer, head, d_hd, max_steps] for V_trans.
        const size_t self_head_stride = static_cast<size_t>(d_hd) * max_steps;
        const size_t self_layer_stride = static_cast<size_t>(nh) * self_head_stride;
        scratch.self_k.assign(whisper->dec_layers_n * self_layer_stride, 0.0f);
        scratch.self_vt.assign(whisper->dec_layers_n * self_layer_stride, 0.0f);
        scratch.logits.resize(whisper->vocab_size);

        scratch.tokens.reserve(max_steps);
        scratch.tokens.push_back(static_cast<int32_t>(whisper->decoder_start_id));
        scratch.tokens.push_back(static_cast<int32_t>(whisper->no_timestamps_id));
        scratch.emitted.reserve(max_steps);

        for (size_t pos = 0; pos < max_steps; ++pos) {
            if (cancel.poll_now()) {
                pp_speech::put_error(error, error_size, "speech computation cancelled");
                return PP_SPEECH_ERR_CANCELLED;
            }

            const int32_t cur_tok = scratch.tokens[pos];
            const int64_t kv_len = static_cast<int64_t>(pos + 1);

            ggml_init_params p = {scratch.work_buf.size(), scratch.work_buf.data(), false};
            ggml_context * gctx = ggml_init(p);
            if (gctx == nullptr) {
                pp_speech::put_error(error, error_size, "failed to allocate decoder step context");
                return PP_SPEECH_ERR_NO_MEMORY;
            }

            ggml_tensor * tok_idx = ggml_new_tensor_1d(gctx, GGML_TYPE_I32, 1);
            ggml_tensor * pos_idx = ggml_new_tensor_1d(gctx, GGML_TYPE_I32, 1);
            *static_cast<int32_t *>(tok_idx->data) = cur_tok;
            *static_cast<int32_t *>(pos_idx->data) = static_cast<int32_t>(pos);

            ggml_tensor * x = ggml_add(
                gctx,
                ggml_get_rows(gctx, whisper->dec_tok_emb, tok_idx),
                ggml_get_rows(gctx, whisper->dec_pos_emb, pos_idx)); // [dm, 1]

            std::vector<ggml_tensor *> new_k_nodes(whisper->dec_layers_n);
            std::vector<ggml_tensor *> new_v_nodes(whisper->dec_layers_n);

            for (uint32_t l = 0; l < whisper->dec_layers_n; ++l) {
                const auto & ly = whisper->dec_layers[l];

                // Causal self-attention over cached keys 0..pos.
                ggml_tensor * cur = layer_norm(gctx, x, ly.self_ln_w, ly.self_ln_b, whisper->ln_eps);
                ggml_tensor * Q   = linear_proj(gctx, ly.sq_w, ly.sq_b, cur); // [dm, 1]
                ggml_tensor * K_new = linear_proj(gctx, ly.sk_w, nullptr, cur);
                ggml_tensor * V_new = linear_proj(gctx, ly.sv_w, ly.sv_b, cur);
                new_k_nodes[l] = K_new;
                new_v_nodes[l] = V_new;

                ggml_tensor * Q3 = ggml_reshape_3d(gctx, Q, d_hd, 1, nh); // [d_hd, 1, nh]

                ggml_tensor * K_prev = nullptr;
                ggml_tensor * Vt_prev = nullptr;
                if (pos > 0) {
                    K_prev  = ggml_new_tensor_3d(gctx, GGML_TYPE_F32, d_hd, static_cast<int64_t>(pos), nh);
                    Vt_prev = ggml_new_tensor_3d(gctx, GGML_TYPE_F32, static_cast<int64_t>(pos), d_hd, nh);
                    for (int64_t h = 0; h < nh; ++h) {
                        const float * src_k = scratch.self_k.data() + l * self_layer_stride + static_cast<size_t>(h) * self_head_stride;
                        float * dst_k = static_cast<float *>(K_prev->data) + static_cast<size_t>(h * pos * d_hd);
                        std::memcpy(dst_k, src_k, static_cast<size_t>(pos * d_hd) * sizeof(float));

                        const float * src_vt = scratch.self_vt.data() + l * self_layer_stride + static_cast<size_t>(h) * self_head_stride;
                        float * dst_vt = static_cast<float *>(Vt_prev->data) + static_cast<size_t>(h * d_hd * pos);
                        for (int64_t d = 0; d < d_hd; ++d) {
                            std::memcpy(
                                dst_vt + static_cast<size_t>(d * pos),
                                src_vt + static_cast<size_t>(d) * max_steps,
                                pos * sizeof(float));
                        }
                    }
                }

                ggml_tensor * K_cur3  = ggml_reshape_3d(gctx, K_new, d_hd, 1, nh);
                ggml_tensor * Vt_cur3 = ggml_reshape_3d(gctx, V_new, 1, d_hd, nh);
                ggml_tensor * K_all   = pos > 0 ? ggml_concat(gctx, K_prev, K_cur3, 1) : K_cur3;     // [d_hd, kv_len, nh]
                ggml_tensor * Vt_all  = pos > 0 ? ggml_concat(gctx, Vt_prev, Vt_cur3, 0) : Vt_cur3;  // [kv_len, d_hd, nh]

                ggml_tensor * KQ = ggml_mul_mat(gctx, K_all, Q3); // [kv_len, 1, nh]
                KQ = ggml_soft_max_ext_inplace(gctx, KQ, nullptr, d_scale, 0.0f);
                ggml_tensor * KQV = ggml_mul_mat(gctx, Vt_all, KQ); // [d_hd, 1, nh]
                ggml_tensor * self_merged = ggml_reshape_2d(gctx, KQV, dm, 1);
                x = ggml_add(gctx, x, linear_proj(gctx, ly.sout_w, ly.sout_b, self_merged));

                // Cross-attention over precomputed encoder K and V_trans.
                cur = layer_norm(gctx, x, ly.cross_ln_w, ly.cross_ln_b, whisper->ln_eps);
                ggml_tensor * cQ = ggml_reshape_3d(gctx, linear_proj(gctx, ly.cq_w, ly.cq_b, cur), d_hd, 1, nh);

                ggml_tensor * cK  = ggml_new_tensor_3d(gctx, GGML_TYPE_F32, d_hd, n_src, nh);
                ggml_tensor * cVt = ggml_new_tensor_3d(gctx, GGML_TYPE_F32, n_src, d_hd, nh);
                std::memcpy(cK->data, scratch.cross_k.data() + l * cross_layer_floats, cross_layer_floats * sizeof(float));
                std::memcpy(cVt->data, scratch.cross_vt.data() + l * cross_layer_floats, cross_layer_floats * sizeof(float));

                ggml_tensor * cKQ = ggml_mul_mat(gctx, cK, cQ); // [1500, 1, nh]
                cKQ = ggml_soft_max_ext_inplace(gctx, cKQ, nullptr, d_scale, 0.0f);
                ggml_tensor * cKQV = ggml_mul_mat(gctx, cVt, cKQ); // [d_hd, 1, nh]
                ggml_tensor * cross_merged = ggml_reshape_2d(gctx, cKQV, dm, 1);
                x = ggml_add(gctx, x, linear_proj(gctx, ly.cout_w, ly.cout_b, cross_merged));

                // Feed-forward block.
                cur = layer_norm(gctx, x, ly.ffn_ln_w, ly.ffn_ln_b, whisper->ln_eps);
                ggml_tensor * ffn = ggml_gelu_erf(gctx, linear_proj(gctx, ly.fc1_w, ly.fc1_b, cur));
                ffn = linear_proj(gctx, ly.fc2_w, ly.fc2_b, ffn);
                x = ggml_add(gctx, x, ffn);
                (void) kv_len;
            }

            ggml_tensor * logits_node = nullptr;
            if (pos >= 1) {
                ggml_tensor * dec_out = layer_norm(gctx, x, whisper->dec_ln_w, whisper->dec_ln_b, whisper->ln_eps);
                logits_node = ggml_mul_mat(gctx, whisper->dec_tok_emb, dec_out); // [vocab_size, 1]
            }

            ggml_cgraph * gf = ggml_new_graph(gctx);
            for (uint32_t l = 0; l < whisper->dec_layers_n; ++l) {
                ggml_build_forward_expand(gf, new_k_nodes[l]);
                ggml_build_forward_expand(gf, new_v_nodes[l]);
            }
            if (logits_node != nullptr) {
                ggml_build_forward_expand(gf, logits_node);
            } else {
                ggml_build_forward_expand(gf, x);
            }

            bool aborted = false;
            const bool ok = runner.compute(gf, &aborted, err);
            if (ok) {
                for (uint32_t l = 0; l < whisper->dec_layers_n; ++l) {
                    const float * kv_k = static_cast<const float *>(new_k_nodes[l]->data);
                    const float * kv_v = static_cast<const float *>(new_v_nodes[l]->data);
                    for (int64_t h = 0; h < nh; ++h) {
                        float * dst_k = scratch.self_k.data() + l * self_layer_stride +
                                        static_cast<size_t>(h) * self_head_stride + pos * static_cast<size_t>(d_hd);
                        std::memcpy(dst_k, kv_k + h * d_hd, static_cast<size_t>(d_hd) * sizeof(float));

                        float * dst_vt = scratch.self_vt.data() + l * self_layer_stride +
                                         static_cast<size_t>(h) * self_head_stride;
                        for (int64_t d = 0; d < d_hd; ++d) {
                            dst_vt[static_cast<size_t>(d) * max_steps + pos] = kv_v[h * d_hd + d];
                        }
                    }
                }
                if (logits_node != nullptr) {
                    std::memcpy(scratch.logits.data(), logits_node->data, whisper->vocab_size * sizeof(float));
                }
            }
            ggml_free(gctx);
            if (!ok) {
                pp_speech::put_error(error, error_size, err);
                return aborted ? PP_SPEECH_ERR_CANCELLED : PP_SPEECH_ERR_EVAL_FAILED;
            }

            if (pos == 0) {
                continue;
            }

            if (pos == 1 && diag != nullptr && diag->first_step_logits != nullptr && diag->logits_cap >= whisper->vocab_size) {
                std::memcpy(diag->first_step_logits, scratch.logits.data(), whisper->vocab_size * sizeof(float));
            }

            // Apply Whisper's token suppression rules for English <|notimestamps|> greedy decoding.
            const float neg_inf = -std::numeric_limits<float>::infinity();
            for (const int32_t sid : whisper->suppress) {
                if (sid >= 0 && static_cast<uint32_t>(sid) < whisper->vocab_size) {
                    scratch.logits[static_cast<size_t>(sid)] = neg_inf;
                }
            }
            if (pos == 1) {
                for (const int32_t sid : whisper->begin_suppress) {
                    if (sid >= 0 && static_cast<uint32_t>(sid) < whisper->vocab_size) {
                        scratch.logits[static_cast<size_t>(sid)] = neg_inf;
                    }
                }
            }
            // Suppress timestamp tokens (> no_timestamps_id) in no-timestamps mode, keeping eos_id active.
            for (uint32_t tid = whisper->no_timestamps_id; tid < whisper->vocab_size; ++tid) {
                if (tid != whisper->eos_id) {
                    scratch.logits[tid] = neg_inf;
                }
            }

            int32_t best_id = static_cast<int32_t>(whisper->eos_id);
            float best_val = neg_inf;
            for (uint32_t tid = 0; tid < whisper->vocab_size; ++tid) {
                const float val = scratch.logits[tid];
                if (val > best_val) {
                    best_val = val;
                    best_id = static_cast<int32_t>(tid);
                }
            }

            if (static_cast<uint32_t>(best_id) == whisper->eos_id || !std::isfinite(best_val)) {
                break;
            }

            scratch.emitted.push_back(best_id);
            if (is_repetition_loop(scratch.emitted)) {
                // Trim the trailing repeated tail back to a single occurrence, wiping trimmed elements first.
                for (size_t period = 1; period <= 4; ++period) {
                    if (scratch.emitted.size() >= period * 6) {
                        bool match = true;
                        for (size_t k = 0; k < period * 5; ++k) {
                            if (scratch.emitted[scratch.emitted.size() - 1 - k] !=
                                scratch.emitted[scratch.emitted.size() - 1 - k - period]) {
                                match = false;
                                break;
                            }
                        }
                        if (match) {
                            const size_t trim_count = period * 5;
                            const size_t new_size = scratch.emitted.size() - trim_count;
                            pp_speech_wipe(scratch.emitted.data() + new_size, trim_count * sizeof(int32_t));
                            scratch.emitted.resize(new_size);
                            break;
                        }
                    }
                }
                break;
            }
            if (pos + 1 < max_steps) {
                scratch.tokens.push_back(best_id);
            }
        }

        if (diag != nullptr && diag->token_ids != nullptr && diag->token_cap > 0) {
            const size_t n_copy = std::min(scratch.emitted.size(), diag->token_cap);
            if (n_copy > 0) {
                std::memcpy(diag->token_ids, scratch.emitted.data(), n_copy * sizeof(int32_t));
            }
            diag->n_tokens = scratch.emitted.size();
        } else if (diag != nullptr) {
            diag->n_tokens = scratch.emitted.size();
        }

        // Decode non-special byte-level BPE tokens to UTF-8 and trim leading/trailing ASCII spaces.
        for (const int32_t tid : scratch.emitted) {
            if (tid >= 0 && static_cast<uint32_t>(tid) < whisper->first_special_id) {
                const uint32_t b0 = whisper->token_offsets[static_cast<size_t>(tid)];
                const uint32_t b1 = whisper->token_offsets[static_cast<size_t>(tid) + 1];
                if (b1 > b0) {
                    scratch.decoded.append(
                        reinterpret_cast<const char *>(whisper->token_bytes.data() + b0),
                        static_cast<size_t>(b1 - b0));
                }
            }
        }

        size_t start = 0;
        size_t end = scratch.decoded.size();
        while (start < end && (scratch.decoded[start] == ' ' || scratch.decoded[start] == '\t' ||
                               scratch.decoded[start] == '\n' || scratch.decoded[start] == '\r')) {
            ++start;
        }
        while (end > start && (scratch.decoded[end - 1] == ' ' || scratch.decoded[end - 1] == '\t' ||
                               scratch.decoded[end - 1] == '\n' || scratch.decoded[end - 1] == '\r')) {
            --end;
        }

        const size_t final_len = end - start;
        if (final_len + 1 > out_cap) {
            pp_speech::put_error(error, error_size, "output buffer too small for Whisper transcript");
            return PP_SPEECH_ERR_INVALID_ARG;
        }
        if (final_len > 0) {
            std::memcpy(out_utf8, scratch.decoded.data() + start, final_len);
        }
        out_utf8[final_len] = '\0';
        *out_len = final_len;
        return PP_SPEECH_OK;
    } catch (const std::bad_alloc &) {
        pp_speech::put_error(error, error_size, "out of memory during Whisper transcription");
        return PP_SPEECH_ERR_NO_MEMORY;
    } catch (...) {
        pp_speech::put_error(error, error_size, "unexpected exception during Whisper transcription");
        return PP_SPEECH_ERR_EVAL_FAILED;
    }
}

extern "C" void pp_whisper_close(struct pp_whisper * whisper) {
    delete whisper;
    pp_speech::release_free_pages();
}
