#pragma once
#include <stdint.h>

// ============================================================================
// CarNokey 32바이트 사전 공유 비밀키(PSK) 예시 파일
//
// 사용 방법:
//   1) 이 파일을 secrets.h 로 복사하세요.
//      PowerShell: Copy-Item .\include\secrets.example.h .\include\secrets.h
//   2) PowerShell에서 32바이트 난수 키를 생성해 아래 배열을 교체하세요.
//   3) 동일한 HEX 문자열을 Android 앱의 Secrets.kt 에도 넣어야 합니다.
//   4) secrets.h 는 .gitignore 에 포함되어 Git에 커밋되지 않습니다.
// ============================================================================

static const uint8_t CARNOKEY_PSK[32] = {
    0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07,
    0x08, 0x09, 0x0A, 0x0B, 0x0C, 0x0D, 0x0E, 0x0F,
    0x10, 0x11, 0x12, 0x13, 0x14, 0x15, 0x16, 0x17,
    0x18, 0x19, 0x1A, 0x1B, 0x1C, 0x1D, 0x1E, 0x1F
};
