#include "proseplow_speech.h"
#include "gguf_loader.h"

#include <algorithm>
#include <cmath>
#include <cstring>
#include <memory>
#include <new>
#include <string>
#include <vector>

struct pp_vad {
    pp_speech::gguf_image image;
    pp_speech::cpu_runner runner;

    ggml_tensor * stft_basis   = nullptr;
    ggml_tensor * enc_w[4]     = {};
    ggml_tensor * enc_b[4]     = {};
    ggml_tensor * lstm_w_ih    = nullptr;
    ggml_tensor * lstm_w_hh    = nullptr;
    const float * lstm_bias    = nullptr;
    const float * dec_weight   = nullptr;
    float         dec_bias     = 0.0f;

    float                h[128] = {};
    float                c[128] = {};
    float                context[64] = {};
    std::vector<uint8_t> work_buf;

    ~pp_vad() {
        pp_speech_wipe(h, sizeof(h));
        pp_speech_wipe(c, sizeof(c));
        pp_speech_wipe(context, sizeof(context));
        if (!work_buf.empty()) {
            pp_speech_wipe(work_buf.data(), work_buf.size());
        }
    }
};

namespace {

inline float sigmoid_f32(float x) {
    if (x >= 0.0f) {
        const float z = std::exp(-x);
        return 1.0f / (1.0f + z);
    }
    const float z = std::exp(x);
    return z / (1.0f + z);
}

ggml_tensor * conv_bias_relu(
    ggml_context * ctx,
    ggml_tensor *  weight,
    ggml_tensor *  bias,
    ggml_tensor *  input,
    int            stride,
    int            padding) {
    ggml_tensor * y = pp_speech::build_conv_1d(ctx, weight, input, stride, padding);
    ggml_tensor * b3 = ggml_reshape_3d(ctx, bias, 1, bias->ne[0], 1);
    return ggml_relu(ctx, ggml_add(ctx, y, b3));
}

int32_t init_vad_from_loaded_image(std::unique_ptr<pp_vad> & vad, std::string & err) {
    std::string arch;
    if (!vad->image.get_str("general.architecture", arch) || arch != "silero_vad") {
        err = "GGUF architecture is not silero_vad";
        return PP_SPEECH_ERR_LOAD_FAILED;
    }
    uint32_t sr = 0, win = 0, ctx_n = 0, rpad = 0, nfft = 0, hop = 0, hid = 0;
    std::string gate_order;
    if (!vad->image.get_u32("silero_vad.sampling_rate", sr) || sr != PP_SPEECH_SAMPLE_RATE ||
        !vad->image.get_u32("silero_vad.window_samples", win) || win != PP_SPEECH_VAD_WINDOW ||
        !vad->image.get_u32("silero_vad.context_samples", ctx_n) || ctx_n != 64 ||
        !vad->image.get_u32("silero_vad.reflect_pad", rpad) || rpad != 64 ||
        !vad->image.get_u32("silero_vad.n_fft", nfft) || nfft != 256 ||
        !vad->image.get_u32("silero_vad.hop_length", hop) || hop != 128 ||
        !vad->image.get_u32("silero_vad.hidden_size", hid) || hid != 128 ||
        !vad->image.get_str("silero_vad.lstm_gate_order", gate_order) || gate_order != "iofc") {
        err = "Silero VAD GGUF hyperparameters do not match 16 kHz contract";
        return PP_SPEECH_ERR_LOAD_FAILED;
    }

    vad->stft_basis = vad->image.require_tensor("stft.basis", 3, 256, 1, 258, err);
    vad->enc_w[0]   = vad->image.require_tensor("enc.0.weight", 3, 3, 129, 128, err);
    vad->enc_b[0]   = vad->image.require_tensor("enc.0.bias", 1, 128, 1, 1, err);
    vad->enc_w[1]   = vad->image.require_tensor("enc.1.weight", 3, 3, 128, 64, err);
    vad->enc_b[1]   = vad->image.require_tensor("enc.1.bias", 1, 64, 1, 1, err);
    vad->enc_w[2]   = vad->image.require_tensor("enc.2.weight", 3, 3, 64, 64, err);
    vad->enc_b[2]   = vad->image.require_tensor("enc.2.bias", 1, 64, 1, 1, err);
    vad->enc_w[3]   = vad->image.require_tensor("enc.3.weight", 3, 3, 64, 128, err);
    vad->enc_b[3]   = vad->image.require_tensor("enc.3.bias", 1, 128, 1, 1, err);
    vad->lstm_w_ih  = vad->image.require_tensor("lstm.weight_ih", 2, 128, 512, 1, err);
    vad->lstm_w_hh  = vad->image.require_tensor("lstm.weight_hh", 2, 128, 512, 1, err);
    ggml_tensor * lstm_b = vad->image.require_tensor("lstm.bias", 1, 1024, 1, 1, err);
    ggml_tensor * dec_w  = vad->image.require_tensor("dec.weight", 3, 1, 128, 1, err);
    ggml_tensor * dec_b  = vad->image.require_tensor("dec.bias", 1, 1, 1, 1, err);

    if (!vad->stft_basis || !vad->enc_w[0] || !vad->enc_b[0] || !vad->enc_w[1] || !vad->enc_b[1] ||
        !vad->enc_w[2] || !vad->enc_b[2] || !vad->enc_w[3] || !vad->enc_b[3] ||
        !vad->lstm_w_ih || !vad->lstm_w_hh || !lstm_b || !dec_w || !dec_b) {
        return PP_SPEECH_ERR_LOAD_FAILED;
    }
    if (lstm_b->type != GGML_TYPE_F32 || dec_w->type != GGML_TYPE_F32 || dec_b->type != GGML_TYPE_F32 ||
        vad->enc_b[0]->type != GGML_TYPE_F32 || vad->enc_b[1]->type != GGML_TYPE_F32 ||
        vad->enc_b[2]->type != GGML_TYPE_F32 || vad->enc_b[3]->type != GGML_TYPE_F32) {
        err = "Silero VAD bias and head tensors must be float32";
        return PP_SPEECH_ERR_LOAD_FAILED;
    }

    vad->lstm_bias  = static_cast<const float *>(lstm_b->data);
    vad->dec_weight = static_cast<const float *>(dec_w->data);
    vad->dec_bias   = *static_cast<const float *>(dec_b->data);

    if (!vad->runner.init(1, nullptr, nullptr, err)) {
        return PP_SPEECH_ERR_LOAD_FAILED;
    }
    try {
        vad->work_buf.resize(512 * 1024);
    } catch (...) {
        err = "out of memory allocating Silero VAD scratch buffer";
        return PP_SPEECH_ERR_NO_MEMORY;
    }
    pp_vad_reset(vad.get());
    return PP_SPEECH_OK;
}

} // namespace

extern "C" int32_t pp_vad_open_path(
    const char *     path,
    struct pp_vad ** out_vad,
    char *           error,
    size_t           error_size) {
    pp_speech::put_error(error, error_size, "");
    if (out_vad == nullptr) {
        return PP_SPEECH_ERR_INVALID_ARG;
    }
    *out_vad = nullptr;
    try {
        std::unique_ptr<pp_vad> vad(new (std::nothrow) pp_vad());
        if (!vad) {
            pp_speech::put_error(error, error_size, "out of memory");
            return PP_SPEECH_ERR_NO_MEMORY;
        }
        std::string err;
        int32_t rc = vad->image.open_path(path, err);
        if (rc == PP_SPEECH_OK) {
            rc = init_vad_from_loaded_image(vad, err);
        }
        if (rc != PP_SPEECH_OK) {
            pp_speech::put_error(error, error_size, err);
            return rc;
        }
        *out_vad = vad.release();
        return PP_SPEECH_OK;
    } catch (...) {
        pp_speech::put_error(error, error_size, "unexpected exception opening Silero VAD");
        return PP_SPEECH_ERR_LOAD_FAILED;
    }
}

extern "C" int32_t pp_vad_open_fd(
    int              fd,
    int64_t          offset,
    int64_t          length,
    struct pp_vad ** out_vad,
    char *           error,
    size_t           error_size) {
    pp_speech::put_error(error, error_size, "");
    if (out_vad == nullptr) {
        return PP_SPEECH_ERR_INVALID_ARG;
    }
    *out_vad = nullptr;
    try {
        std::unique_ptr<pp_vad> vad(new (std::nothrow) pp_vad());
        if (!vad) {
            pp_speech::put_error(error, error_size, "out of memory");
            return PP_SPEECH_ERR_NO_MEMORY;
        }
        std::string err;
        int32_t rc = vad->image.open_fd(fd, offset, length, err);
        if (rc == PP_SPEECH_OK) {
            rc = init_vad_from_loaded_image(vad, err);
        }
        if (rc != PP_SPEECH_OK) {
            pp_speech::put_error(error, error_size, err);
            return rc;
        }
        *out_vad = vad.release();
        return PP_SPEECH_OK;
    } catch (...) {
        pp_speech::put_error(error, error_size, "unexpected exception opening Silero VAD");
        return PP_SPEECH_ERR_LOAD_FAILED;
    }
}

extern "C" void pp_vad_reset(struct pp_vad * vad) {
    if (vad == nullptr) {
        return;
    }
    pp_speech_wipe(vad->h, sizeof(vad->h));
    pp_speech_wipe(vad->c, sizeof(vad->c));
    pp_speech_wipe(vad->context, sizeof(vad->context));
    if (!vad->work_buf.empty()) {
        pp_speech_wipe(vad->work_buf.data(), vad->work_buf.size());
    }
}

extern "C" int32_t pp_vad_process(
    struct pp_vad * vad,
    const float *   pcm_512,
    float *         out_prob,
    char *          error,
    size_t          error_size) {
    pp_speech::put_error(error, error_size, "");
    if (vad == nullptr || pcm_512 == nullptr || out_prob == nullptr) {
        pp_speech::put_error(error, error_size, "invalid argument to pp_vad_process");
        return PP_SPEECH_ERR_INVALID_ARG;
    }
    *out_prob = 0.0f;
    for (int i = 0; i < PP_SPEECH_VAD_WINDOW; ++i) {
        if (!std::isfinite(pcm_512[i])) {
            pp_speech::put_error(error, error_size, "non-finite PCM sample in pp_vad_process");
            return PP_SPEECH_ERR_INVALID_ARG;
        }
    }

    float padded[640];
    float gates[512];
    int32_t status = PP_SPEECH_OK;
    ggml_context * gctx = nullptr;

    try {
        std::memcpy(padded, vad->context, 64 * sizeof(float));
        std::memcpy(padded + 64, pcm_512, 512 * sizeof(float));
        for (int k = 0; k < 64; ++k) {
            padded[576 + k] = padded[574 - k];
        }
        std::memcpy(vad->context, pcm_512 + (512 - 64), 64 * sizeof(float));

        ggml_init_params params = {vad->work_buf.size(), vad->work_buf.data(), false};
        gctx = ggml_init(params);
        if (gctx == nullptr) {
            pp_speech::put_error(error, error_size, "failed to initialise VAD compute context");
            status = PP_SPEECH_ERR_EVAL_FAILED;
        } else {
            ggml_tensor * inp = ggml_new_tensor_3d(gctx, GGML_TYPE_F32, 640, 1, 1);
            ggml_tensor * h_in = ggml_new_tensor_1d(gctx, GGML_TYPE_F32, 128);
            std::memcpy(inp->data, padded, sizeof(padded));
            std::memcpy(h_in->data, vad->h, sizeof(vad->h));

            ggml_tensor * stft = pp_speech::build_conv_1d(gctx, vad->stft_basis, inp, 128, 0);
            ggml_tensor * real = ggml_view_2d(gctx, stft, 4, 129, stft->nb[1], 0);
            ggml_tensor * imag = ggml_view_2d(gctx, stft, 4, 129, stft->nb[1], 129 * stft->nb[1]);
            ggml_tensor * mag  = ggml_reshape_3d(gctx, ggml_sqrt(gctx, ggml_add(gctx, ggml_sqr(gctx, real), ggml_sqr(gctx, imag))), 4, 129, 1);

            ggml_tensor * y0 = conv_bias_relu(gctx, vad->enc_w[0], vad->enc_b[0], mag, 1, 1);
            ggml_tensor * y1 = conv_bias_relu(gctx, vad->enc_w[1], vad->enc_b[1], y0,  2, 1);
            ggml_tensor * y2 = conv_bias_relu(gctx, vad->enc_w[2], vad->enc_b[2], y1,  2, 1);
            ggml_tensor * y3 = ggml_reshape_1d(gctx, conv_bias_relu(gctx, vad->enc_w[3], vad->enc_b[3], y2, 1, 1), 128);

            ggml_tensor * g_out = ggml_add(
                gctx,
                ggml_mul_mat(gctx, vad->lstm_w_ih, y3),
                ggml_mul_mat(gctx, vad->lstm_w_hh, h_in));

            ggml_cgraph * gf = ggml_new_graph(gctx);
            ggml_build_forward_expand(gf, g_out);

            std::string err;
            if (!vad->runner.compute(gf, nullptr, err)) {
                pp_speech::put_error(error, error_size, err);
                status = PP_SPEECH_ERR_EVAL_FAILED;
            } else {
                std::memcpy(gates, g_out->data, sizeof(gates));
                const float * wb = vad->lstm_bias;
                const float * rb = vad->lstm_bias + 512;
                float logit = vad->dec_bias;
                for (int j = 0; j < 128; ++j) {
                    const float gi = sigmoid_f32(gates[j]       + wb[j]       + rb[j]);
                    const float go = sigmoid_f32(gates[128 + j] + wb[128 + j] + rb[128 + j]);
                    const float gf_val = sigmoid_f32(gates[256 + j] + wb[256 + j] + rb[256 + j]);
                    const float gc = std::tanh(gates[384 + j]   + wb[384 + j] + rb[384 + j]);
                    const float c_next = gf_val * vad->c[j] + gi * gc;
                    const float h_next = go * std::tanh(c_next);
                    vad->c[j] = c_next;
                    vad->h[j] = h_next;
                    if (h_next > 0.0f) {
                        logit += h_next * vad->dec_weight[j];
                    }
                }
                *out_prob = sigmoid_f32(logit);
            }
        }
    } catch (...) {
        pp_speech::put_error(error, error_size, "unexpected exception evaluating Silero VAD");
        status = PP_SPEECH_ERR_EVAL_FAILED;
    }

    if (gctx != nullptr) {
        ggml_free(gctx);
    }
    pp_speech_wipe(padded, sizeof(padded));
    pp_speech_wipe(gates, sizeof(gates));
    pp_speech_wipe(vad->work_buf.data(), vad->work_buf.size());
    return status;
}

extern "C" void pp_vad_close(struct pp_vad * vad) {
    delete vad;
}
