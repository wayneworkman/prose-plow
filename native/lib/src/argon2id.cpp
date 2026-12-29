// Argon2id v1.3 (RFC 9106, y = 2, v = 0x13) and BLAKE2b (RFC 7693).
//
// Self-contained implementation with no third-party dependency, no exceptions escaping extern "C",
// and unconditional wiping of the 1,024-byte memory blocks and every stack working buffer before
// returning. Used to derive the portable encryption key of .proseplow backup bundles.

#include "proseplow_native.h"
#include "argon2id_internal.h"

#include <atomic>
#include <cstring>
#include <new>

namespace {

constexpr int32_t  k_min_salt_len    = 8;
constexpr int32_t  k_min_tag_len     = 4;
constexpr int32_t  k_max_tag_len     = 1024;
constexpr int32_t  k_min_parallelism = 1;
constexpr int32_t  k_max_parallelism = 8;
constexpr int32_t  k_max_memory_kib  = 524288; // 512 MiB cap
constexpr uint32_t k_argon2_version  = 0x13u;
constexpr uint32_t k_argon2id_type   = 2u;
constexpr uint32_t k_sync_points     = 4u;
constexpr size_t   k_block_bytes     = 1024u;
constexpr size_t   k_block_words     = 128u;

constexpr uint64_t k_blake2b_iv[8] = {
    0x6a09e667f3bcc908ULL, 0xbb67ae8584caa73bULL,
    0x3c6ef372fe94f82bULL, 0xa54ff53a5f1d36f1ULL,
    0x510e527fade682d1ULL, 0x9b05688c2b3e6c1fULL,
    0x1f83d9abfb41bd6bULL, 0x5be0cd19137e2179ULL,
};

constexpr uint8_t k_blake2b_sigma[12][16] = {
    { 0,  1,  2,  3,  4,  5,  6,  7,  8,  9, 10, 11, 12, 13, 14, 15},
    {14, 10,  4,  8,  9, 15, 13,  6,  1, 12,  0,  2, 11,  7,  5,  3},
    {11,  8, 12,  0,  5,  2, 15, 13, 10, 14,  3,  6,  7,  1,  9,  4},
    { 7,  9,  3,  1, 13, 12, 11, 14,  2,  6,  5, 10,  4,  0, 15,  8},
    { 9,  0,  5,  7,  2,  4, 10, 15, 14,  1, 11, 12,  6,  8,  3, 13},
    { 2, 12,  6, 10,  0, 11,  8,  3,  4, 13,  7,  5, 15, 14,  1,  9},
    {12,  5,  1, 15, 14, 13,  4, 10,  0,  7,  6,  3,  9,  2,  8, 11},
    {13, 11,  7, 14, 12,  1,  3,  9,  5,  0, 15,  4,  8,  6,  2, 10},
    { 6, 15, 14,  9, 11,  3,  0,  8, 12,  2, 13,  7,  1,  4, 10,  5},
    {10,  2,  8,  4,  7,  6,  1,  5, 15, 11,  9, 14,  3, 12, 13,  0},
    { 0,  1,  2,  3,  4,  5,  6,  7,  8,  9, 10, 11, 12, 13, 14, 15},
    {14, 10,  4,  8,  9, 15, 13,  6,  1, 12,  0,  2, 11,  7,  5,  3},
};

inline uint64_t rotr64(uint64_t x, unsigned n) {
    return (x >> n) | (x << (64u - n));
}

inline uint64_t load_le64(const uint8_t * p) {
    return ((uint64_t) p[0]) |
           ((uint64_t) p[1] << 8) |
           ((uint64_t) p[2] << 16) |
           ((uint64_t) p[3] << 24) |
           ((uint64_t) p[4] << 32) |
           ((uint64_t) p[5] << 40) |
           ((uint64_t) p[6] << 48) |
           ((uint64_t) p[7] << 56);
}

inline void store_le64(uint8_t * p, uint64_t v) {
    p[0] = (uint8_t) v;
    p[1] = (uint8_t) (v >> 8);
    p[2] = (uint8_t) (v >> 16);
    p[3] = (uint8_t) (v >> 24);
    p[4] = (uint8_t) (v >> 32);
    p[5] = (uint8_t) (v >> 40);
    p[6] = (uint8_t) (v >> 48);
    p[7] = (uint8_t) (v >> 56);
}

inline void store_le32(uint8_t * p, uint32_t v) {
    p[0] = (uint8_t) v;
    p[1] = (uint8_t) (v >> 8);
    p[2] = (uint8_t) (v >> 16);
    p[3] = (uint8_t) (v >> 24);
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

struct blake2b_ctx {
    uint64_t h[8];
    uint64_t t_low;
    uint64_t t_high;
    uint8_t  buf[128];
    size_t   buf_len;
    size_t   out_len;
};

inline void blake2b_g(uint64_t v[16], int a, int b, int c, int d, uint64_t x, uint64_t y) {
    v[a] = v[a] + v[b] + x;
    v[d] = rotr64(v[d] ^ v[a], 32);
    v[c] = v[c] + v[d];
    v[b] = rotr64(v[b] ^ v[c], 24);
    v[a] = v[a] + v[b] + y;
    v[d] = rotr64(v[d] ^ v[a], 16);
    v[c] = v[c] + v[d];
    v[b] = rotr64(v[b] ^ v[c], 63);
}

void blake2b_compress(blake2b_ctx & ctx, const uint8_t block[128], bool last_block) {
    uint64_t m[16];
    uint64_t v[16];
    for (int i = 0; i < 16; i++) {
        m[i] = load_le64(block + 8 * i);
    }
    for (int i = 0; i < 8; i++) {
        v[i]     = ctx.h[i];
        v[i + 8] = k_blake2b_iv[i];
    }
    v[12] ^= ctx.t_low;
    v[13] ^= ctx.t_high;
    if (last_block) {
        v[14] = ~v[14];
    }

    for (int round = 0; round < 12; round++) {
        const uint8_t * s = k_blake2b_sigma[round];
        blake2b_g(v, 0, 4,  8, 12, m[s[ 0]], m[s[ 1]]);
        blake2b_g(v, 1, 5,  9, 13, m[s[ 2]], m[s[ 3]]);
        blake2b_g(v, 2, 6, 10, 14, m[s[ 4]], m[s[ 5]]);
        blake2b_g(v, 3, 7, 11, 15, m[s[ 6]], m[s[ 7]]);
        blake2b_g(v, 0, 5, 10, 15, m[s[ 8]], m[s[ 9]]);
        blake2b_g(v, 1, 6, 11, 12, m[s[10]], m[s[11]]);
        blake2b_g(v, 2, 7,  8, 13, m[s[12]], m[s[13]]);
        blake2b_g(v, 3, 4,  9, 14, m[s[14]], m[s[15]]);
    }

    for (int i = 0; i < 8; i++) {
        ctx.h[i] ^= v[i] ^ v[i + 8];
    }
    wipe(m, sizeof(m));
    wipe(v, sizeof(v));
}

void blake2b_init(blake2b_ctx & ctx, size_t out_len) {
    std::memcpy(ctx.h, k_blake2b_iv, sizeof(k_blake2b_iv));
    // Unkeyed BLAKE2b parameter word 0: fanout = 1, depth = 1, digest_length = out_len.
    ctx.h[0] ^= 0x01010000ULL ^ (uint64_t) out_len;
    ctx.t_low   = 0;
    ctx.t_high  = 0;
    ctx.buf_len = 0;
    ctx.out_len = out_len;
}

inline void blake2b_add_count(blake2b_ctx & ctx, uint64_t inc) {
    ctx.t_low += inc;
    if (ctx.t_low < inc) {
        ctx.t_high++;
    }
}

void blake2b_update(blake2b_ctx & ctx, const uint8_t * data, size_t len) {
    if (len == 0) {
        return;
    }
    if (ctx.buf_len == 128) {
        blake2b_add_count(ctx, 128);
        blake2b_compress(ctx, ctx.buf, false);
        ctx.buf_len = 0;
    }
    if (ctx.buf_len > 0) {
        const size_t space = 128 - ctx.buf_len;
        if (len > space) {
            std::memcpy(ctx.buf + ctx.buf_len, data, space);
            blake2b_add_count(ctx, 128);
            blake2b_compress(ctx, ctx.buf, false);
            ctx.buf_len = 0;
            data += space;
            len  -= space;
        } else {
            std::memcpy(ctx.buf + ctx.buf_len, data, len);
            ctx.buf_len += len;
            return;
        }
    }
    while (len > 128) {
        blake2b_add_count(ctx, 128);
        blake2b_compress(ctx, data, false);
        data += 128;
        len  -= 128;
    }
    std::memcpy(ctx.buf, data, len);
    ctx.buf_len = len;
}

void blake2b_update_le32(blake2b_ctx & ctx, uint32_t value) {
    uint8_t le[4];
    store_le32(le, value);
    blake2b_update(ctx, le, sizeof(le));
    wipe(le, sizeof(le));
}

void blake2b_final(blake2b_ctx & ctx, uint8_t * out) {
    blake2b_add_count(ctx, (uint64_t) ctx.buf_len);
    if (ctx.buf_len < 128) {
        std::memset(ctx.buf + ctx.buf_len, 0, 128 - ctx.buf_len);
    }
    blake2b_compress(ctx, ctx.buf, true);
    uint8_t full[64];
    for (int i = 0; i < 8; i++) {
        store_le64(full + 8 * i, ctx.h[i]);
    }
    std::memcpy(out, full, ctx.out_len);
    wipe(full, sizeof(full));
    wipe(&ctx, sizeof(ctx));
}

// Variable-length hash H'(tag_len, input) from RFC 9106 section 3.2.
void blake2b_long(uint8_t * out, uint32_t out_len, const uint8_t * in, size_t in_len) {
    blake2b_ctx ctx;
    if (out_len <= 64u) {
        blake2b_init(ctx, (size_t) out_len);
        blake2b_update_le32(ctx, out_len);
        blake2b_update(ctx, in, in_len);
        blake2b_final(ctx, out);
        return;
    }
    const uint32_t r = ((out_len + 31u) / 32u) - 2u;
    uint8_t v_prev[64];
    uint8_t v_next[64];

    blake2b_init(ctx, 64);
    blake2b_update_le32(ctx, out_len);
    blake2b_update(ctx, in, in_len);
    blake2b_final(ctx, v_prev);
    std::memcpy(out, v_prev, 32);

    for (uint32_t i = 2u; i <= r; i++) {
        blake2b_init(ctx, 64);
        blake2b_update(ctx, v_prev, 64);
        blake2b_final(ctx, v_next);
        std::memcpy(out + 32u * (i - 1u), v_next, 32);
        std::memcpy(v_prev, v_next, 64);
    }

    const uint32_t rem = out_len - 32u * r;
    blake2b_init(ctx, (size_t) rem);
    blake2b_update(ctx, v_prev, 64);
    blake2b_final(ctx, out + 32u * r);

    wipe(v_prev, sizeof(v_prev));
    wipe(v_next, sizeof(v_next));
}

struct argon2_block {
    uint64_t v[k_block_words];
};

inline uint64_t f_blamka(uint64_t x, uint64_t y) {
    const uint64_t m = (x & 0xffffffffULL) * (y & 0xffffffffULL);
    return x + y + (m << 1);
}

inline void gb(uint64_t & a, uint64_t & b, uint64_t & c, uint64_t & d) {
    a = f_blamka(a, b);
    d = rotr64(d ^ a, 32);
    c = f_blamka(c, d);
    b = rotr64(b ^ c, 24);
    a = f_blamka(a, b);
    d = rotr64(d ^ a, 16);
    c = f_blamka(c, d);
    b = rotr64(b ^ c, 63);
}

inline void permute_p(
        uint64_t & v0,  uint64_t & v1,  uint64_t & v2,  uint64_t & v3,
        uint64_t & v4,  uint64_t & v5,  uint64_t & v6,  uint64_t & v7,
        uint64_t & v8,  uint64_t & v9,  uint64_t & v10, uint64_t & v11,
        uint64_t & v12, uint64_t & v13, uint64_t & v14, uint64_t & v15) {
    gb(v0, v4,  v8, v12);
    gb(v1, v5,  v9, v13);
    gb(v2, v6, v10, v14);
    gb(v3, v7, v11, v15);
    gb(v0, v5, v10, v15);
    gb(v1, v6, v11, v12);
    gb(v2, v7,  v8, v13);
    gb(v3, v4,  v9, v14);
}

// Argon2 compression G(x, y): writes G(x, y) into dst (or XORs into dst when xor_mode is true).
void compress_g(argon2_block & dst, const argon2_block & x, const argon2_block & y, bool xor_mode, argon2_block & r, argon2_block & q) {
    for (size_t i = 0; i < k_block_words; i++) {
        r.v[i] = x.v[i] ^ y.v[i];
        q.v[i] = r.v[i];
    }

    // Apply P row-wise to the 8 rows of 16 words.
    for (size_t row = 0; row < 8; row++) {
        uint64_t * w = q.v + 16 * row;
        permute_p(
                w[0],  w[1],  w[2],  w[3],
                w[4],  w[5],  w[6],  w[7],
                w[8],  w[9],  w[10], w[11],
                w[12], w[13], w[14], w[15]);
    }

    // Apply P column-wise to the 8 columns of 16-byte registers (pairs of 64-bit words).
    for (size_t col = 0; col < 8; col++) {
        const size_t c = 2 * col;
        permute_p(
                q.v[c +   0], q.v[c +   1], q.v[c +  16], q.v[c +  17],
                q.v[c +  32], q.v[c +  33], q.v[c +  48], q.v[c +  49],
                q.v[c +  64], q.v[c +  65], q.v[c +  80], q.v[c +  81],
                q.v[c +  96], q.v[c +  97], q.v[c + 112], q.v[c + 113]);
    }

    if (xor_mode) {
        for (size_t i = 0; i < k_block_words; i++) {
            dst.v[i] ^= q.v[i] ^ r.v[i];
        }
    } else {
        for (size_t i = 0; i < k_block_words; i++) {
            dst.v[i] = q.v[i] ^ r.v[i];
        }
    }
}

void generate_addresses(
        argon2_block & addr_block,
        argon2_block & input_block,
        const argon2_block & zero_block,
        argon2_block & tmp_block,
        argon2_block & r,
        argon2_block & q) {
    input_block.v[6]++;
    compress_g(tmp_block, zero_block, input_block, false, r, q);
    compress_g(addr_block, zero_block, tmp_block, false, r, q);
}

void load_block(argon2_block & dst, const uint8_t bytes[k_block_bytes]) {
    for (size_t i = 0; i < k_block_words; i++) {
        dst.v[i] = load_le64(bytes + 8 * i);
    }
}

void store_block(uint8_t bytes[k_block_bytes], const argon2_block & src) {
    for (size_t i = 0; i < k_block_words; i++) {
        store_le64(bytes + 8 * i, src.v[i]);
    }
}

} // namespace

extern "C" bool pp_blake2b(
        const uint8_t * input,
        size_t input_len,
        uint8_t * out,
        size_t out_len) {
    if (out == nullptr || out_len < 1 || out_len > 64 || (input == nullptr && input_len > 0)) {
        return false;
    }
    blake2b_ctx ctx;
    blake2b_init(ctx, out_len);
    if (input_len > 0) {
        blake2b_update(ctx, input, input_len);
    }
    blake2b_final(ctx, out);
    return true;
}

extern "C" bool pp_argon2id_ext(
        const uint8_t * password,
        int32_t password_len,
        const uint8_t * salt,
        int32_t salt_len,
        const uint8_t * secret,
        int32_t secret_len,
        const uint8_t * ad,
        int32_t ad_len,
        int32_t memory_kib,
        int32_t iterations,
        int32_t parallelism,
        uint8_t * tag,
        int32_t tag_len) {
    if (password_len < 0 || (password == nullptr && password_len > 0) ||
        salt == nullptr || salt_len < k_min_salt_len ||
        secret_len < 0 || (secret == nullptr && secret_len > 0) ||
        ad_len < 0 || (ad == nullptr && ad_len > 0) ||
        tag == nullptr || tag_len < k_min_tag_len || tag_len > k_max_tag_len ||
        parallelism < k_min_parallelism || parallelism > k_max_parallelism ||
        iterations < 1 ||
        memory_kib < 8 * parallelism || memory_kib > k_max_memory_kib) {
        return false;
    }

    const uint32_t p = (uint32_t) parallelism;
    const uint32_t t = (uint32_t) iterations;
    const uint32_t m = (uint32_t) memory_kib;
    const uint32_t segment_length = m / (p * k_sync_points);
    const uint32_t lane_length    = segment_length * k_sync_points;
    const uint32_t memory_blocks  = lane_length * p;
    if (segment_length < 2u || memory_blocks < 8u * p) {
        return false;
    }

    argon2_block * memory = new (std::nothrow) argon2_block[memory_blocks];
    if (memory == nullptr) {
        return false;
    }

    blake2b_ctx ctx;
    uint8_t h0_plus[72];
    uint8_t block_bytes[k_block_bytes];
    argon2_block zero_block;
    argon2_block input_block;
    argon2_block addr_block;
    argon2_block tmp_block;
    argon2_block work_r;
    argon2_block work_q;
    std::memset(&zero_block, 0, sizeof(zero_block));
    std::memset(&input_block, 0, sizeof(input_block));
    std::memset(&addr_block, 0, sizeof(addr_block));
    std::memset(&tmp_block, 0, sizeof(tmp_block));

    // H_0 = BLAKE2b-64(p, T, m, t, v, y, |P|, P, |S|, S, |K|, K, |X|, X)
    blake2b_init(ctx, 64);
    blake2b_update_le32(ctx, p);
    blake2b_update_le32(ctx, (uint32_t) tag_len);
    blake2b_update_le32(ctx, m);
    blake2b_update_le32(ctx, t);
    blake2b_update_le32(ctx, k_argon2_version);
    blake2b_update_le32(ctx, k_argon2id_type);
    blake2b_update_le32(ctx, (uint32_t) password_len);
    if (password_len > 0) {
        blake2b_update(ctx, password, (size_t) password_len);
    }
    blake2b_update_le32(ctx, (uint32_t) salt_len);
    blake2b_update(ctx, salt, (size_t) salt_len);
    blake2b_update_le32(ctx, (uint32_t) secret_len);
    if (secret_len > 0) {
        blake2b_update(ctx, secret, (size_t) secret_len);
    }
    blake2b_update_le32(ctx, (uint32_t) ad_len);
    if (ad_len > 0) {
        blake2b_update(ctx, ad, (size_t) ad_len);
    }
    blake2b_final(ctx, h0_plus);

    // Fill B[lane][0] and B[lane][1] for every lane.
    for (uint32_t lane = 0; lane < p; lane++) {
        store_le32(h0_plus + 64, 0u);
        store_le32(h0_plus + 68, lane);
        blake2b_long(block_bytes, (uint32_t) k_block_bytes, h0_plus, sizeof(h0_plus));
        load_block(memory[lane * lane_length + 0u], block_bytes);

        store_le32(h0_plus + 64, 1u);
        store_le32(h0_plus + 68, lane);
        blake2b_long(block_bytes, (uint32_t) k_block_bytes, h0_plus, sizeof(h0_plus));
        load_block(memory[lane * lane_length + 1u], block_bytes);
    }

    // Iterate over passes, slices (sync points) and lanes in synchronisation barrier order.
    for (uint32_t pass = 0; pass < t; pass++) {
        const bool xor_mode = pass > 0u;
        for (uint32_t slice = 0; slice < k_sync_points; slice++) {
            const bool data_independent = (pass == 0u) && (slice < 2u);
            for (uint32_t lane = 0; lane < p; lane++) {
                const uint32_t start_index = (pass == 0u && slice == 0u) ? 2u : 0u;
                if (data_independent) {
                    std::memset(&input_block, 0, sizeof(input_block));
                    input_block.v[0] = pass;
                    input_block.v[1] = lane;
                    input_block.v[2] = slice;
                    input_block.v[3] = memory_blocks;
                    input_block.v[4] = t;
                    input_block.v[5] = k_argon2id_type;
                    input_block.v[6] = 0;
                    if (start_index > 0u && start_index < segment_length) {
                        generate_addresses(addr_block, input_block, zero_block, tmp_block, work_r, work_q);
                    }
                }

                uint32_t cur_offset  = lane * lane_length + slice * segment_length + start_index;
                uint32_t prev_offset = (slice == 0u && start_index == 0u)
                        ? (lane * lane_length + lane_length - 1u)
                        : (cur_offset - 1u);

                for (uint32_t index = start_index; index < segment_length; index++) {
                    if (data_independent && (index % k_block_words == 0u)) {
                        generate_addresses(addr_block, input_block, zero_block, tmp_block, work_r, work_q);
                    }
                    const uint64_t pseudo_rand = data_independent
                            ? addr_block.v[index % k_block_words]
                            : memory[prev_offset].v[0];
                    const uint32_t j1 = (uint32_t) (pseudo_rand & 0xffffffffULL);
                    const uint32_t j2 = (uint32_t) (pseudo_rand >> 32);
                    const uint32_t ref_lane = (pass == 0u && slice == 0u) ? lane : (j2 % p);
                    const bool same_lane = ref_lane == lane;

                    uint32_t ref_area_size;
                    if (pass == 0u) {
                        if (slice == 0u) {
                            ref_area_size = index - 1u;
                        } else if (same_lane) {
                            ref_area_size = slice * segment_length + index - 1u;
                        } else {
                            ref_area_size = slice * segment_length - (index == 0u ? 1u : 0u);
                        }
                    } else if (same_lane) {
                        ref_area_size = lane_length - segment_length + index - 1u;
                    } else {
                        ref_area_size = lane_length - segment_length - (index == 0u ? 1u : 0u);
                    }

                    const uint64_t x = ((uint64_t) j1 * (uint64_t) j1) >> 32;
                    const uint64_t y = ((uint64_t) ref_area_size * x) >> 32;
                    const uint32_t rel_pos = ref_area_size - 1u - (uint32_t) y;
                    const uint32_t start_pos = (pass == 0u)
                            ? 0u
                            : ((slice == k_sync_points - 1u) ? 0u : (slice + 1u) * segment_length);
                    const uint32_t ref_column = (start_pos + rel_pos) % lane_length;
                    const uint32_t ref_offset = ref_lane * lane_length + ref_column;

                    compress_g(memory[cur_offset], memory[prev_offset], memory[ref_offset], xor_mode, work_r, work_q);

                    prev_offset = cur_offset;
                    cur_offset++;
                }
            }
        }
    }

    // Final block C = XOR of the last column across all lanes; Tag = H'(tag_len, C).
    std::memcpy(&tmp_block, &memory[lane_length - 1u], sizeof(argon2_block));
    for (uint32_t lane = 1u; lane < p; lane++) {
        const argon2_block & last = memory[lane * lane_length + lane_length - 1u];
        for (size_t w = 0; w < k_block_words; w++) {
            tmp_block.v[w] ^= last.v[w];
        }
    }
    store_block(block_bytes, tmp_block);
    blake2b_long(tag, (uint32_t) tag_len, block_bytes, sizeof(block_bytes));

    wipe(memory, (size_t) memory_blocks * sizeof(argon2_block));
    delete[] memory;
    wipe(&ctx, sizeof(ctx));
    wipe(h0_plus, sizeof(h0_plus));
    wipe(block_bytes, sizeof(block_bytes));
    wipe(&input_block, sizeof(input_block));
    wipe(&addr_block, sizeof(addr_block));
    wipe(&tmp_block, sizeof(tmp_block));
    wipe(&work_r, sizeof(work_r));
    wipe(&work_q, sizeof(work_q));
    return true;
}

extern "C" bool pp_argon2id(
        const uint8_t * password,
        int32_t password_len,
        const uint8_t * salt,
        int32_t salt_len,
        int32_t memory_kib,
        int32_t iterations,
        int32_t parallelism,
        uint8_t * tag,
        int32_t tag_len) {
    return pp_argon2id_ext(
            password, password_len,
            salt, salt_len,
            nullptr, 0,
            nullptr, 0,
            memory_kib, iterations, parallelism,
            tag, tag_len);
}
