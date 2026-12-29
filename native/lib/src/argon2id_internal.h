// Internal entry points of argon2id.cpp exposed to the native host test suite so RFC 7693
// BLAKE2b and RFC 9106 section 5.3 (which includes optional secret K and associated data X) can
// be verified directly without widening proseplow_native.h.

#ifndef PROSEPLOW_ARGON2ID_INTERNAL_H
#define PROSEPLOW_ARGON2ID_INTERNAL_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

bool pp_blake2b(
        const uint8_t * input,
        size_t input_len,
        uint8_t * out,
        size_t out_len);

bool pp_argon2id_ext(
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
        int32_t tag_len);

#ifdef __cplusplus
}
#endif

#endif // PROSEPLOW_ARGON2ID_INTERNAL_H
