// PBKDF2-HMAC-SHA256 (RFC 8018 section 5.2, FIPS 180-4, RFC 2104).
//
// Self-contained, with no heap allocations and every working buffer on the stack wiped before
// returning: the caller's passphrase check runs 600,000 iterations on one thread without creating
// per-iteration objects on the Java heap or crossing JNI inside the loop.

#include "proseplow_native.h"

#include <atomic>
#include <cstring>

namespace {

constexpr uint32_t k_sha256_init[8] = {
    0x6a09e667u, 0xbb67ae85u, 0x3c6ef372u, 0xa54ff53au,
    0x510e527fu, 0x9b05688cu, 0x1f83d9abu, 0x5be0cd19u,
};

constexpr uint32_t k_sha256_round[64] = {
    0x428a2f98u, 0x71374491u, 0xb5c0fbcfu, 0xe9b5dba5u, 0x3956c25bu, 0x59f111f1u, 0x923f82a4u, 0xab1c5ed5u,
    0xd807aa98u, 0x12835b01u, 0x243185beu, 0x550c7dc3u, 0x72be5d74u, 0x80deb1feu, 0x9bdc06a7u, 0xc19bf174u,
    0xe49b69c1u, 0xefbe4786u, 0x0fc19dc6u, 0x240ca1ccu, 0x2de92c6fu, 0x4a7484aau, 0x5cb0a9dcu, 0x76f988dau,
    0x983e5152u, 0xa831c66du, 0xb00327c8u, 0xbf597fc7u, 0xc6e00bf3u, 0xd5a79147u, 0x06ca6351u, 0x14292967u,
    0x27b70a85u, 0x2e1b2138u, 0x4d2c6dfcu, 0x53380d13u, 0x650a7354u, 0x766a0abbu, 0x81c2c92eu, 0x92722c85u,
    0xa2bfe8a1u, 0xa81a664bu, 0xc24b8b70u, 0xc76c51a3u, 0xd192e819u, 0xd6990624u, 0xf40e3585u, 0x106aa070u,
    0x19a4c116u, 0x1e376c08u, 0x2748774cu, 0x34b0bcb5u, 0x391c0cb3u, 0x4ed8aa4au, 0x5b9cca4fu, 0x682e6ff3u,
    0x748f82eeu, 0x78a5636fu, 0x84c87814u, 0x8cc70208u, 0x90befffau, 0xa4506cebu, 0xbef9a3f7u, 0xc67178f2u,
};

inline uint32_t rotr(uint32_t x, unsigned n) {
    return (x >> n) | (x << (32u - n));
}

inline uint32_t load_be32(const uint8_t * p) {
    return ((uint32_t) p[0] << 24) | ((uint32_t) p[1] << 16) | ((uint32_t) p[2] << 8) | (uint32_t) p[3];
}

inline void store_be32(uint8_t * p, uint32_t v) {
    p[0] = (uint8_t) (v >> 24);
    p[1] = (uint8_t) (v >> 16);
    p[2] = (uint8_t) (v >> 8);
    p[3] = (uint8_t) v;
}

void wipe(void * data, size_t size) {
    if (data == nullptr || size == 0) {
        return;
    }
    std::memset(data, 0, size);
#if defined(__GNUC__) || defined(__clang__)
    __asm__ __volatile__("" : : "r"(data) : "memory");
#else
    std::atomic_signal_fence(std::memory_order_seq_cst);
#endif
}

// Compresses one 16-word message schedule block in host word order into state[0..7].
void sha256_compress_words(uint32_t state[8], uint32_t w[64]) {
    for (int i = 16; i < 64; i++) {
        const uint32_t s0 = rotr(w[i - 15], 7) ^ rotr(w[i - 15], 18) ^ (w[i - 15] >> 3);
        const uint32_t s1 = rotr(w[i - 2], 17) ^ rotr(w[i - 2], 19) ^ (w[i - 2] >> 10);
        w[i] = w[i - 16] + s0 + w[i - 7] + s1;
    }

    uint32_t a = state[0];
    uint32_t b = state[1];
    uint32_t c = state[2];
    uint32_t d = state[3];
    uint32_t e = state[4];
    uint32_t f = state[5];
    uint32_t g = state[6];
    uint32_t h = state[7];

    for (int i = 0; i < 64; i++) {
        const uint32_t S1 = rotr(e, 6) ^ rotr(e, 11) ^ rotr(e, 25);
        const uint32_t ch = (e & f) ^ (~e & g);
        const uint32_t temp1 = h + S1 + ch + k_sha256_round[i] + w[i];
        const uint32_t S0 = rotr(a, 2) ^ rotr(a, 13) ^ rotr(a, 22);
        const uint32_t maj = (a & b) ^ (a & c) ^ (b & c);
        const uint32_t temp2 = S0 + maj;

        h = g;
        g = f;
        f = e;
        e = d + temp1;
        d = c;
        c = b;
        b = a;
        a = temp1 + temp2;
    }

    state[0] += a;
    state[1] += b;
    state[2] += c;
    state[3] += d;
    state[4] += e;
    state[5] += f;
    state[6] += g;
    state[7] += h;
}

void sha256_compress_bytes(uint32_t state[8], const uint8_t block[64], uint32_t w[64]) {
    for (int i = 0; i < 16; i++) {
        w[i] = load_be32(block + 4 * i);
    }
    sha256_compress_words(state, w);
}

struct sha256_ctx {
    uint32_t state[8];
    uint8_t  buffer[64];
    uint64_t total_bytes;
    size_t   buffered;
};

void sha256_init(sha256_ctx & ctx) {
    std::memcpy(ctx.state, k_sha256_init, sizeof(k_sha256_init));
    ctx.total_bytes = 0;
    ctx.buffered = 0;
}

void sha256_update(sha256_ctx & ctx, const uint8_t * data, size_t len, uint32_t w[64]) {
    if (len == 0) {
        return;
    }
    ctx.total_bytes += len;
    if (ctx.buffered > 0) {
        const size_t take = len < 64 - ctx.buffered ? len : 64 - ctx.buffered;
        std::memcpy(ctx.buffer + ctx.buffered, data, take);
        ctx.buffered += take;
        data += take;
        len -= take;
        if (ctx.buffered == 64) {
            sha256_compress_bytes(ctx.state, ctx.buffer, w);
            ctx.buffered = 0;
        }
    }
    while (len >= 64) {
        sha256_compress_bytes(ctx.state, data, w);
        data += 64;
        len -= 64;
    }
    if (len > 0) {
        std::memcpy(ctx.buffer, data, len);
        ctx.buffered = len;
    }
}

void sha256_final_words(sha256_ctx & ctx, uint32_t out_words[8], uint32_t w[64]) {
    const uint64_t total_bits = ctx.total_bytes * 8ull;
    ctx.buffer[ctx.buffered++] = 0x80u;
    if (ctx.buffered > 56) {
        std::memset(ctx.buffer + ctx.buffered, 0, 64 - ctx.buffered);
        sha256_compress_bytes(ctx.state, ctx.buffer, w);
        ctx.buffered = 0;
    }
    std::memset(ctx.buffer + ctx.buffered, 0, 56 - ctx.buffered);
    store_be32(ctx.buffer + 56, (uint32_t) (total_bits >> 32));
    store_be32(ctx.buffer + 60, (uint32_t) total_bits);
    sha256_compress_bytes(ctx.state, ctx.buffer, w);
    std::memcpy(out_words, ctx.state, 8 * sizeof(uint32_t));
}

// Completes a SHA-256 digest from a precomputed 64-byte HMAC key block state over an 8-word
// (32-byte) message: total message length is 64 + 32 = 96 bytes = 768 bits.
inline void sha256_hmac_step_32(const uint32_t key_state[8], const uint32_t msg[8], uint32_t out[8], uint32_t w[64]) {
    std::memcpy(out, key_state, 8 * sizeof(uint32_t));
    for (int i = 0; i < 8; i++) {
        w[i] = msg[i];
    }
    w[8]  = 0x80000000u;
    w[9]  = 0;
    w[10] = 0;
    w[11] = 0;
    w[12] = 0;
    w[13] = 0;
    w[14] = 0;
    w[15] = 768u;
    sha256_compress_words(out, w);
}

} // namespace

bool pp_pbkdf2_hmac_sha256(
        const uint8_t * password,
        int32_t password_len,
        const uint8_t * salt,
        int32_t salt_len,
        int32_t iterations,
        uint8_t * key,
        int32_t key_len) {
    if (password_len < 0 || (password == nullptr && password_len > 0) ||
        salt_len < 0 || (salt == nullptr && salt_len > 0) ||
        iterations < 1 || key == nullptr || key_len < 1) {
        return false;
    }

    uint32_t w[64];
    uint8_t  key_block[64];
    uint8_t  pad_block[64];
    uint32_t ipad_state[8];
    uint32_t opad_state[8];
    uint32_t inner[8];
    uint32_t u[8];
    uint32_t t[8];
    uint8_t  block_be[4];
    uint8_t  t_bytes[32];
    sha256_ctx ctx;

    std::memset(key_block, 0, sizeof(key_block));
    if (password_len > 64) {
        uint32_t hashed_key[8];
        sha256_init(ctx);
        sha256_update(ctx, password, (size_t) password_len, w);
        sha256_final_words(ctx, hashed_key, w);
        for (int i = 0; i < 8; i++) {
            store_be32(key_block + 4 * i, hashed_key[i]);
        }
        wipe(hashed_key, sizeof(hashed_key));
    } else if (password_len > 0) {
        std::memcpy(key_block, password, (size_t) password_len);
    }

    for (int i = 0; i < 64; i++) {
        pad_block[i] = key_block[i] ^ 0x36u;
    }
    std::memcpy(ipad_state, k_sha256_init, sizeof(k_sha256_init));
    sha256_compress_bytes(ipad_state, pad_block, w);

    for (int i = 0; i < 64; i++) {
        pad_block[i] = key_block[i] ^ 0x5cu;
    }
    std::memcpy(opad_state, k_sha256_init, sizeof(k_sha256_init));
    sha256_compress_bytes(opad_state, pad_block, w);

    const uint32_t blocks = (uint32_t) (((uint64_t) key_len + 31ull) / 32ull);
    size_t written = 0;
    for (uint32_t block_index = 1; block_index <= blocks; block_index++) {
        // U_1 = HMAC(P, S || INT_32_BE(block_index))
        std::memcpy(ctx.state, ipad_state, sizeof(ipad_state));
        ctx.total_bytes = 64;
        ctx.buffered = 0;
        if (salt_len > 0) {
            sha256_update(ctx, salt, (size_t) salt_len, w);
        }
        store_be32(block_be, block_index);
        sha256_update(ctx, block_be, sizeof(block_be), w);
        sha256_final_words(ctx, inner, w);
        sha256_hmac_step_32(opad_state, inner, u, w);

        std::memcpy(t, u, sizeof(u));
        for (int32_t iter = 1; iter < iterations; iter++) {
            sha256_hmac_step_32(ipad_state, u, inner, w);
            sha256_hmac_step_32(opad_state, inner, u, w);
            for (int j = 0; j < 8; j++) {
                t[j] ^= u[j];
            }
        }

        for (int j = 0; j < 8; j++) {
            store_be32(t_bytes + 4 * j, t[j]);
        }
        const size_t copy_len = (size_t) key_len - written < 32 ? (size_t) key_len - written : 32;
        std::memcpy(key + written, t_bytes, copy_len);
        written += copy_len;
    }

    wipe(w, sizeof(w));
    wipe(key_block, sizeof(key_block));
    wipe(pad_block, sizeof(pad_block));
    wipe(ipad_state, sizeof(ipad_state));
    wipe(opad_state, sizeof(opad_state));
    wipe(inner, sizeof(inner));
    wipe(u, sizeof(u));
    wipe(t, sizeof(t));
    wipe(block_be, sizeof(block_be));
    wipe(t_bytes, sizeof(t_bytes));
    wipe(&ctx, sizeof(ctx));
    return true;
}
