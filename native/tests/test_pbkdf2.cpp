// Verification of pp_pbkdf2_hmac_sha256 against RFC 7914 / RFC 8018 test vectors and boundary
// inputs (long passwords hashed down to a block, empty password or salt, partial final blocks,
// multi-block outputs and invalid arguments). Requires no model files.

#include "proseplow_native.h"
#include "support/test_support.h"

#include <cstdint>
#include <cstring>
#include <string>
#include <vector>

namespace {

using pp_test::report;

std::vector<uint8_t> from_hex(const char * hex) {
    const size_t n = std::strlen(hex);
    if (n % 2 != 0) {
        pp_test::die("odd hex length");
    }
    std::vector<uint8_t> out(n / 2);
    for (size_t i = 0; i < out.size(); i++) {
        auto nibble = [](char c) -> uint8_t {
            if (c >= '0' && c <= '9') return (uint8_t) (c - '0');
            if (c >= 'a' && c <= 'f') return (uint8_t) (c - 'a' + 10);
            if (c >= 'A' && c <= 'F') return (uint8_t) (c - 'A' + 10);
            pp_test::die("invalid hex digit");
        };
        out[i] = (uint8_t) ((nibble(hex[2 * i]) << 4) | nibble(hex[2 * i + 1]));
    }
    return out;
}

struct vector_case {
    const char * name;
    const char * password;
    const char * salt;
    int32_t iterations;
    const char * expected_hex;
};

} // namespace

int main() {
    report r;

    const vector_case cases[] = {
        {
            "RFC 7914 vector 1 (c = 1, dkLen = 64)",
            "passwd",
            "salt",
            1,
            "55ac046e56e3089fec1691c22544b605f94185216dde0465e68b9d57c20dacbc"
            "49ca9cccf179b645991664b39d77ef317c71b845b1e30bd509112041d3a19783",
        },
        {
            "RFC 7914 vector 2 (c = 80000, dkLen = 64)",
            "Password",
            "NaCl",
            80000,
            "4ddcd8f60b98be21830cee5ef22701f9641a4418d04c0414aeff08876b34ab56"
            "a1d425a1225833549adb841b51c9b3176a272bdebba1d078478f62b397f33c8d",
        },
        {
            "standard 32-byte key (c = 4096)",
            "password",
            "salt",
            4096,
            "c5e478d59288c841aa530db6845c4c8d962893a001ce4e11a4963873aa98134a",
        },
        {
            "password longer than SHA-256 block size (72 bytes, dkLen = 40)",
            "passwordPASSWORDpasswordPASSWORDpasswordPASSWORDpasswordPASSWORDpassword",
            "saltSALTsaltSALTsaltSALTsaltSALTsalt",
            4096,
            "34a4269c206b7dd42a166a9423b6409db1a89d8f776b85aaa828afe29b19925dec33c5fe17697532",
        },
        {
            "empty password with non-empty salt",
            "",
            "non-empty-salt",
            10,
            "d431ca930cc82e280024ceb45294599096c0523b62a13cec9bcb8b14fa1031b3",
        },
        {
            "non-empty password with empty salt",
            "non-empty-pw",
            "",
            10,
            "b2dede790da37d46e0aa345c73afe28d9b0e8f5d28b93b2c32e8f477e52b285f",
        },
        {
            "empty password and empty salt",
            "",
            "",
            5,
            "175e955e8313459d689f8d811366083e3bc0563d38799aa49f4cac7e4a6eb262",
        },
        {
            "single-byte derived key",
            "abc",
            "xyz",
            3,
            "3b",
        },
        {
            "three-block unaligned derived key (dkLen = 77)",
            "prose-plow-passphrase",
            "sixteen-byte-slt",
            100,
            "595d3b1e0401c6811f0bd01093d2c011b6a08c2a5934414431c39b14e7301e54"
            "2e25e3ddfb4e18cc3415fb2786cd03bfc60e9f22ed675e3d181913a335574493"
            "a226b044ecc06fea8096df9e58",
        },
    };

    for (const vector_case & tc : cases) {
        const std::vector<uint8_t> expected = from_hex(tc.expected_hex);
        std::vector<uint8_t> actual(expected.size(), 0xa5);
        const int32_t pw_len = (int32_t) std::strlen(tc.password);
        const int32_t salt_len = (int32_t) std::strlen(tc.salt);
        const uint8_t * pw_ptr = pw_len == 0 ? nullptr : (const uint8_t *) tc.password;
        const uint8_t * salt_ptr = salt_len == 0 ? nullptr : (const uint8_t *) tc.salt;
        const bool ok = pp_pbkdf2_hmac_sha256(
                pw_ptr, pw_len, salt_ptr, salt_len, tc.iterations, actual.data(), (int32_t) actual.size());
        r.check(ok && actual == expected, "%s", tc.name);
    }

    // Invalid calls are refused without touching the destination buffer.
    uint8_t untouched[32];
    std::memset(untouched, 0x5a, sizeof(untouched));
    const uint8_t sample[4] = {1, 2, 3, 4};
    const bool bad_iter_zero = !pp_pbkdf2_hmac_sha256(sample, 4, sample, 4, 0, untouched, 32);
    const bool bad_iter_neg  = !pp_pbkdf2_hmac_sha256(sample, 4, sample, 4, -5, untouched, 32);
    const bool bad_key_zero  = !pp_pbkdf2_hmac_sha256(sample, 4, sample, 4, 1, untouched, 0);
    const bool bad_key_neg   = !pp_pbkdf2_hmac_sha256(sample, 4, sample, 4, 1, untouched, -1);
    const bool bad_key_null  = !pp_pbkdf2_hmac_sha256(sample, 4, sample, 4, 1, nullptr, 32);
    const bool bad_pw_null   = !pp_pbkdf2_hmac_sha256(nullptr, 1, sample, 4, 1, untouched, 32);
    const bool bad_pw_neg    = !pp_pbkdf2_hmac_sha256(sample, -1, sample, 4, 1, untouched, 32);
    const bool bad_salt_null = !pp_pbkdf2_hmac_sha256(sample, 4, nullptr, 1, 1, untouched, 32);
    const bool bad_salt_neg  = !pp_pbkdf2_hmac_sha256(sample, 4, sample, -1, 1, untouched, 32);
    bool unchanged = true;
    for (uint8_t b : untouched) {
        unchanged = unchanged && b == 0x5a;
    }
    r.check(bad_iter_zero && bad_iter_neg && bad_key_zero && bad_key_neg && bad_key_null &&
                    bad_pw_null && bad_pw_neg && bad_salt_null && bad_salt_neg && unchanged,
            "invalid arguments refused with destination buffer untouched");

    return r.finish();
}
