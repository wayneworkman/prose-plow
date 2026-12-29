// Verification of pp_argon2id and pp_blake2b against RFC 7693 Appendix A, RFC 9106 Section 5.3,
// no-secret / no-associated-data derivations (including variable-length tags > 64 bytes and
// multi-megabyte working sets), and parameter bound rejections. Requires no model files.

#include "proseplow_native.h"
#include "../lib/src/argon2id_internal.h"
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

} // namespace

int main() {
    report r;

    // 1. RFC 7693 Appendix A: BLAKE2b-512("abc") and BLAKE2b-512("").
    {
        const std::vector<uint8_t> expected_abc = from_hex(
                "ba80a53f981c4d0d6a2797b69f12f6e94c212f14685ac4b74b12bb6fdbffa2d1"
                "7d87c5392aab792dc252d5de4533cc9518d38aa8dbf1925ab92386edd4009923");
        std::vector<uint8_t> actual(64, 0);
        const bool ok = pp_blake2b((const uint8_t *) "abc", 3, actual.data(), actual.size());
        r.check(ok && actual == expected_abc, "RFC 7693 Appendix A BLAKE2b-512(\"abc\")");

        const std::vector<uint8_t> expected_empty = from_hex(
                "786a02f742015903c6c6fd852552d272912f4740e15847618a86e217f71f5419"
                "d25e1031afee585313896444934eb04b903a685b1448b755d56f701afe9be2ce");
        std::vector<uint8_t> actual_empty(64, 0);
        const bool ok_empty = pp_blake2b(nullptr, 0, actual_empty.data(), actual_empty.size());
        r.check(ok_empty && actual_empty == expected_empty, "BLAKE2b-512(\"\")");

        // Multi-block BLAKE2b (> 128 bytes) to exercise streaming block boundaries.
        std::vector<uint8_t> two_blocks(300);
        for (size_t i = 0; i < two_blocks.size(); i++) {
            two_blocks[i] = (uint8_t) (i & 0xff);
        }
        std::vector<uint8_t> out_a(32, 0);
        std::vector<uint8_t> out_b(32, 1);
        r.check(pp_blake2b(two_blocks.data(), two_blocks.size(), out_a.data(), out_a.size()) &&
                        pp_blake2b(two_blocks.data(), two_blocks.size(), out_b.data(), out_b.size()) &&
                        out_a == out_b,
                "multi-block BLAKE2b-256 deterministic streaming");
    }

    // 2. RFC 9106 Section 5.3: Official Argon2id v1.3 test vector (m = 32 KiB, t = 3, p = 4).
    {
        const std::vector<uint8_t> password(32, 0x01);
        const std::vector<uint8_t> salt(16, 0x02);
        const std::vector<uint8_t> secret(8, 0x03);
        const std::vector<uint8_t> ad(12, 0x04);
        const std::vector<uint8_t> expected = from_hex(
                "0d640df58d78766c08c037a34a8b53c9d01ef0452d75b65eb52520e96b01e659");
        std::vector<uint8_t> actual(32, 0xa5);
        const bool ok = pp_argon2id_ext(
                password.data(), (int32_t) password.size(),
                salt.data(), (int32_t) salt.size(),
                secret.data(), (int32_t) secret.size(),
                ad.data(), (int32_t) ad.size(),
                32, 3, 4,
                actual.data(), (int32_t) actual.size());
        r.check(ok && actual == expected, "RFC 9106 section 5.3 Argon2id test vector");
    }

    // 3. Standard no-secret / no-AD pp_argon2id (p = 1, m = 64 KiB, t = 3, tag = 32 and tag = 100).
    {
        const char * pw = "correct horse battery staple";
        const uint8_t salt[16] = {
            0x10, 0x11, 0x12, 0x13, 0x14, 0x15, 0x16, 0x17,
            0x18, 0x19, 0x1a, 0x1b, 0x1c, 0x1d, 0x1e, 0x1f,
        };
        const std::vector<uint8_t> expected_tag32 = from_hex(
                "6bbea221d26268de7c455b3f689c21b7b64a4d4d8335940131dd00f4821393f7");
        std::vector<uint8_t> tag32_a(32, 0);
        std::vector<uint8_t> tag32_b(32, 0xff);
        const bool ok_a = pp_argon2id(
                (const uint8_t *) pw, (int32_t) std::strlen(pw),
                salt, 16, 64, 3, 1, tag32_a.data(), 32);
        const bool ok_b = pp_argon2id(
                (const uint8_t *) pw, (int32_t) std::strlen(pw),
                salt, 16, 64, 3, 1, tag32_b.data(), 32);
        r.check(ok_a && ok_b && tag32_a == expected_tag32 && tag32_b == expected_tag32,
                "pp_argon2id 64 KiB p=1 t=3 matches cross-implementation vector");

        // Changing a single bit of password or salt changes the derived tag.
        uint8_t salt_flipped[16];
        std::memcpy(salt_flipped, salt, sizeof(salt));
        salt_flipped[15] ^= 0x01;
        std::vector<uint8_t> tag_diff_salt(32, 0);
        r.check(pp_argon2id((const uint8_t *) pw, (int32_t) std::strlen(pw), salt_flipped, 16, 64, 3, 1, tag_diff_salt.data(), 32) &&
                        tag_diff_salt != tag32_a,
                "pp_argon2id sensitive to salt bit flip");

        // Tag > 64 bytes exercises H'(100, C) multi-block output.
        const std::vector<uint8_t> expected_tag100 = from_hex(
                "99be6dde1e5d836308b1bb25d9f3437b2e63727cc61569acc321a9c47f2c6f4a"
                "2d90ccb602b9fc69587b64a70417a06d8a2b9b5c920e27a771a3b5cb1374a8cc"
                "cd20b4cc46a9f2f7dbf233c687cc4e03fe2ac92e62466f9479845ce48853e9f0"
                "f3187eea");
        std::vector<uint8_t> tag100(100, 0);
        r.check(pp_argon2id((const uint8_t *) pw, (int32_t) std::strlen(pw), salt, 16, 64, 2, 1, tag100.data(), 100) &&
                        tag100 == expected_tag100,
                "pp_argon2id variable-length tag > 64 bytes (100 bytes)");

        // Empty password with valid salt is permitted by RFC 9106.
        std::vector<uint8_t> tag_empty_pw(32, 0);
        r.check(pp_argon2id(nullptr, 0, salt, 16, 32, 2, 1, tag_empty_pw.data(), 32),
                "pp_argon2id empty password accepted");
    }

    // 4. Multi-megabyte run (16 MiB = 16,384 KiB, segment_length = 4,096 > 128 address blocks).
    {
        const uint8_t pw[12]   = {'p', 'r', 'o', 's', 'e', '-', 'p', 'l', 'o', 'w', '-', '1'};
        const uint8_t salt[16] = {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16};
        std::vector<uint8_t> tag(32, 0);
        r.check(pp_argon2id(pw, 12, salt, 16, 16384, 2, 1, tag.data(), 32),
                "pp_argon2id 16 MiB multi-address-block derivation");
    }

    // 5. Invalid arguments are refused without touching the destination buffer.
    {
        uint8_t untouched[32];
        std::memset(untouched, 0x5a, sizeof(untouched));
        const uint8_t pw[8]    = {1, 2, 3, 4, 5, 6, 7, 8};
        const uint8_t salt[16] = {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16};

        const bool bad_pw_neg    = !pp_argon2id(pw, -1, salt, 16, 32, 3, 1, untouched, 32);
        const bool bad_pw_null   = !pp_argon2id(nullptr, 4, salt, 16, 32, 3, 1, untouched, 32);
        const bool bad_salt_short = !pp_argon2id(pw, 8, salt, 7, 32, 3, 1, untouched, 32);
        const bool bad_salt_null = !pp_argon2id(pw, 8, nullptr, 16, 32, 3, 1, untouched, 32);
        const bool bad_tag_short = !pp_argon2id(pw, 8, salt, 16, 32, 3, 1, untouched, 3);
        const bool bad_tag_huge  = !pp_argon2id(pw, 8, salt, 16, 32, 3, 1, untouched, 1025);
        const bool bad_tag_null  = !pp_argon2id(pw, 8, salt, 16, 32, 3, 1, nullptr, 32);
        const bool bad_iter_zero = !pp_argon2id(pw, 8, salt, 16, 32, 0, 1, untouched, 32);
        const bool bad_par_zero  = !pp_argon2id(pw, 8, salt, 16, 32, 3, 0, untouched, 32);
        const bool bad_par_high  = !pp_argon2id(pw, 8, salt, 16, 128, 3, 9, untouched, 32);
        const bool bad_mem_low   = !pp_argon2id(pw, 8, salt, 16, 15, 3, 2, untouched, 32);
        const bool bad_mem_high  = !pp_argon2id(pw, 8, salt, 16, 524289, 3, 1, untouched, 32);

        bool unchanged = true;
        for (uint8_t b : untouched) {
            unchanged = unchanged && (b == 0x5a);
        }
        r.check(bad_pw_neg && bad_pw_null && bad_salt_short && bad_salt_null &&
                        bad_tag_short && bad_tag_huge && bad_tag_null && bad_iter_zero &&
                        bad_par_zero && bad_par_high && bad_mem_low && bad_mem_high && unchanged,
                "invalid arguments refused with destination buffer untouched");
    }

    return r.finish();
}
