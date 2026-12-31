#pragma once
#include <stddef.h>
#include <stdint.h>

// 외부 라이브러리 의존성 없는 표준 SHA-256 / HMAC-SHA256 구현 (FIPS 180-4 / RFC 2104)

void sha256_compute(const uint8_t* data, size_t len, uint8_t out_hash[32]);

void hmac_sha256_compute(
    const uint8_t* key, size_t key_len,
    const uint8_t* msg, size_t msg_len,
    uint8_t out_mac[32]);

// 타이밍 공격 방지를 위한 상수 시간 비교 (일치하면 true)
bool hmac_constant_time_eq(const uint8_t* a, const uint8_t* b, size_t len);
