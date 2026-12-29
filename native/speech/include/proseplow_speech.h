#ifndef PROSEPLOW_SPEECH_H
#define PROSEPLOW_SPEECH_H

// Offline 16 kHz voice activity detection (Silero VAD), 16 kHz English speech-to-text (Whisper
// base.en) and 24 kHz English text-to-speech (Kokoro-82M) over ggml.
//
// None of these handles writes anything to disk, opens a socket, or logs audio samples, tokens,
// phonemes or text. Every temporary buffer holding audio samples, Mel spectrograms, phoneme IDs,
// hidden activations, key-value caches, logits or decoded text is overwritten with zeros before
// each call returns and before any handle is freed.
//
// Threading: one handle is used by one thread at a time. Call pp_runtime_init (from
// proseplow_session.h) or ensure a ggml CPU backend is registered before opening or running a
// handle.

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

enum {
    PP_SPEECH_OK              = 0,
    PP_SPEECH_ERR_LOAD_FAILED = 1,
    PP_SPEECH_ERR_CANCELLED   = 2,
    PP_SPEECH_ERR_EVAL_FAILED = 5,
    PP_SPEECH_ERR_NO_MEMORY   = 7,
    PP_SPEECH_ERR_INVALID_ARG = 8,
};

// Audio parameters fixed by the speech models.
enum {
    PP_SPEECH_SAMPLE_RATE      = 16000,
    PP_SPEECH_VAD_WINDOW       = 512,               // 32 ms at 16 kHz
    PP_SPEECH_WHISPER_MAX_PCM  = 30 * 16000,        // 480,000 samples (30 s)
    PP_SPEECH_WHISPER_MAX_TEXT = 16384,             // maximum UTF-8 output buffer capacity needed
    PP_SPEECH_TTS_SAMPLE_RATE  = 24000,             // Kokoro-82M 24 kHz mono synthesis
    PP_SPEECH_TTS_MAX_PHONEMES = 510,               // 512 ALBERT context minus 2 BOS/EOS 0-tokens
    PP_SPEECH_TTS_MAX_PCM      = 60 * 24000,        // 1,440,000 samples (60 s cap per chunk)
};

// Returning non-zero stops an in-progress Whisper transcription promptly with PP_SPEECH_ERR_CANCELLED.
typedef int (*pp_speech_cancel_fn)(void * user_data);

// Overwrites memory with zeros using a compiler barrier so dead-store elimination cannot remove it.
void pp_speech_wipe(void * data, size_t size);

//
// Silero VAD (16 kHz mono float32 frames of 512 samples in [-1, 1])
//

struct pp_vad;

int32_t pp_vad_open_path(
    const char *     path,
    struct pp_vad ** out_vad,
    char *           error,
    size_t           error_size);

int32_t pp_vad_open_fd(
    int              fd,
    int64_t          offset,
    int64_t          length,
    struct pp_vad ** out_vad,
    char *           error,
    size_t           error_size);

// Overwrites recurrent LSTM state and the 64-sample STFT context window with zeros.
void pp_vad_reset(struct pp_vad * vad);

// Evaluates one 512-sample (32 ms) 16 kHz frame and writes speech probability in [0, 1] to *out_prob.
int32_t pp_vad_process(
    struct pp_vad * vad,
    const float *   pcm_512,
    float *         out_prob,
    char *          error,
    size_t          error_size);

// Overwrites all internal state and frees the handle. Safe on NULL.
void pp_vad_close(struct pp_vad * vad);

//
// Whisper English STT (16 kHz mono float32 audio up to 30 seconds)
//

struct pp_whisper;

struct pp_whisper_result {
    // Optional diagnostic outputs for validation tests; leave NULL in normal callers.
    int32_t * token_ids;
    size_t    token_cap;
    size_t    n_tokens;
    float *   first_step_logits; // if non-NULL, must point to at least vocab_size floats
    size_t    logits_cap;
};

int32_t pp_whisper_open_path(
    const char *         path,
    struct pp_whisper ** out_whisper,
    char *               error,
    size_t               error_size);

int32_t pp_whisper_open_fd(
    int                  fd,
    int64_t              offset,
    int64_t              length,
    struct pp_whisper ** out_whisper,
    char *               error,
    size_t               error_size);

int32_t pp_whisper_vocab_size(const struct pp_whisper * whisper);

// Transcribes n_samples (0..PP_SPEECH_WHISPER_MAX_PCM) of 16 kHz mono float32 PCM in [-1, 1]
// into NUL-terminated UTF-8 text in out_utf8 (capacity out_cap >= 1), writing the byte length
// (excluding the trailing NUL) to *out_len. Silent or near-zero-energy inputs produce empty text
// without running the decoder. All intermediate buffers are overwritten with zeros before return.
int32_t pp_whisper_transcribe(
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
    size_t                     error_size);

// Overwrites scratch buffers and frees the handle. Safe on NULL.
void pp_whisper_close(struct pp_whisper * whisper);

//
// Kokoro-82M English TTS (24 kHz mono float32 audio synthesis with embedded US-English lexicon)
//

struct pp_tts;

struct pp_tts_pcm {
    float * samples;
    size_t  n_samples;
};

struct pp_tts_result {
    // Optional diagnostic outputs for validation tests; leave NULL in normal callers.
    int32_t * pred_dur;       // length T = n_phonemes + 2
    size_t    pred_dur_cap;
    size_t    n_dur;
    float *   f0_pred;        // length 2 * F
    size_t    f0_cap;
    size_t    n_f0;
    float *   n_pred;         // length 2 * F
    size_t    n_cap;
    size_t    n_n;
    uint64_t  prng_seed;      // 0 selects the default deterministic seed
};

// Overwrites pcm->samples with zeros via pp_speech_wipe, frees it and zeroes *pcm. Safe on NULL.
void pp_tts_pcm_free(struct pp_tts_pcm * pcm);

int32_t pp_tts_open_path(
    const char *     path,
    struct pp_tts ** out_tts,
    char *           error,
    size_t           error_size);

int32_t pp_tts_open_fd(
    int              fd,
    int64_t          offset,
    int64_t          length,
    struct pp_tts ** out_tts,
    char *           error,
    size_t           error_size);

// Converts UTF-8 English text into Kokoro phoneme token IDs (1..177), segmented at clause or word
// boundaries into chunks of at most max_chunk_phonemes (1..PP_SPEECH_TTS_MAX_PHONEMES). Writes the
// flat phoneme IDs into out_ids (capacity id_cap) and the cumulative end index of each chunk into
// out_chunk_ends (capacity chunk_cap), storing the chunk count in *out_n_chunks.
int32_t pp_tts_phonemize(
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
    size_t                error_size);

// Synthesises one chunk of 1..PP_SPEECH_TTS_MAX_PHONEMES Kokoro phoneme IDs (unframed; BOS/EOS 0
// tokens are added internally) into 24 kHz mono float32 PCM in *out_pcm. Free *out_pcm with
// pp_tts_pcm_free. On cancellation or error, *out_pcm is wiped and empty.
int32_t pp_tts_synthesize_ids(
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
    size_t                 error_size);

// Phonemises UTF-8 English prose into <=500-phoneme chunks and synthesises 24 kHz mono float32 PCM
// into *out_pcm. Empty or punctuation-only text succeeds with n_samples == 0. Free *out_pcm with
// pp_tts_pcm_free. All intermediate buffers are wiped before return.
int32_t pp_tts_synthesize(
    struct pp_tts *     tts,
    const char *        utf8_text,
    size_t              text_len,
    float               speed,
    int32_t             n_threads,
    pp_speech_cancel_fn is_cancelled,
    void *              cancel_data,
    struct pp_tts_pcm * out_pcm,
    char *              error,
    size_t              error_size);

// Overwrites scratch buffers and frees the handle. Safe on NULL.
void pp_tts_close(struct pp_tts * tts);

#ifdef __cplusplus
}
#endif

#endif
