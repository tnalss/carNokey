#pragma once
#include <stdint.h>

// ============================================================================
// 비밀키 로드 (secrets.h 미생성 시 예시 키로 폴백 + 컴파일 경고)
// ============================================================================
#if __has_include("secrets.h")
#include "secrets.h"
#else
#warning "secrets.h 파일이 없습니다! 테스트용 secrets.example.h 키를 사용합니다. 실차 사용 전 반드시 교체하세요."
#include "secrets.example.h"
#endif

// ============================================================================
// BLE GATT 서비스 및 캐릭터리스틱 UUID (문서·안드로이드 앱과 100% 일치 필수)
// ============================================================================
#define CARNOKEY_DEVICE_NAME   "CarNokey-Seltos"
#define UUID_CARNOKEY_SERVICE  "7a9c0001-4e3b-4c9a-9f12-8b7d6e5a4c00"
#define UUID_CHAR_CHALLENGE    "7a9c0002-4e3b-4c9a-9f12-8b7d6e5a4c00"
#define UUID_CHAR_COMMAND      "7a9c0003-4e3b-4c9a-9f12-8b7d6e5a4c00"
#define UUID_CHAR_STATUS       "7a9c0004-4e3b-4c9a-9f12-8b7d6e5a4c00"
#define UUID_CHAR_CONFIG       "7a9c0005-4e3b-4c9a-9f12-8b7d6e5a4c00"

// 패킷 고정 길이 (Bytes)
static constexpr uint8_t NONCE_LEN            = 16;
static constexpr uint8_t HMAC_TRUNC_LEN       = 16;
static constexpr uint8_t CHALLENGE_PACKET_LEN = 20; // nonce(16) + next_counter(4)
static constexpr uint8_t COMMAND_PACKET_LEN   = 21; // cmd(1) + counter(4) + hmac_trunc(16)
static constexpr uint8_t STATUS_PACKET_LEN    = 8;  // state(1)+pwr(1)+batt_mv(2)+rssi(1)+lastCmd(1)+lastRes(1)+flags(1)
static constexpr uint8_t CONFIG_READ_LEN      = 4;  // auto(1)+unlockRssi(1)+lockRssi(1)+valetMinRem(1)
static constexpr uint8_t CONFIG_WRITE_LEN     = 24; // auto(1)+unlockRssi(1)+lockRssi(1)+valetMin(1)+counter(4)+hmac(16)

static constexpr uint8_t VALET_KEEP           = 0xFF; // Config 쓰기 시 기존 발렛 타이머 유지
static constexpr uint8_t VALET_MAX_MIN        = 60;
static constexpr int8_t  RSSI_UNLOCK_MIN      = -85;
static constexpr int8_t  RSSI_UNLOCK_MAX      = -45;
static constexpr int8_t  RSSI_LOCK_MIN        = -100;
static constexpr int8_t  RSSI_LOCK_MAX        = -55;
static constexpr int8_t  RSSI_HYST_MIN_GAP    = 8;

// ============================================================================
// 명령 코드 (cmd)
// ============================================================================
enum CarCommand : uint8_t {
    CMD_UNLOCK        = 0x01,
    CMD_LOCK          = 0x02,
    CMD_REMOTE_START  = 0x03,
    CMD_TRUNK         = 0x04,
    CMD_KEY_POWER_ON  = 0x05,
    CMD_KEY_POWER_OFF = 0x06,
    CMD_PING          = 0x07,
    CMD_SET_CONFIG    = 0x08
};

// ============================================================================
// 상태 코드 (state)
// ============================================================================
enum CarState : uint8_t {
    STATE_LOCKED_IDLE     = 0,
    STATE_UNLOCKED_READY  = 1,
    STATE_DRIVING         = 2,
    STATE_REMOTE_STARTING = 3
};

// ============================================================================
// 명령 실행 결과 코드 (last_result)
// ============================================================================
enum CommandResult : uint8_t {
    RES_OK          = 0x00,
    RES_AUTH_FAIL   = 0x01,
    RES_REPLAY      = 0x02,
    RES_BUSY        = 0x03,
    RES_LOW_BAT     = 0x04,
    RES_UNKNOWN_CMD = 0xFF
};

// Status flags 비트 마스크
static constexpr uint8_t FLAG_VIBRATION    = 0x01; // bit0: 최근 진동 감지됨
static constexpr uint8_t FLAG_LOW_BAT_WARN = 0x02; // bit1: 건전지 경고 전압 이하

// ============================================================================
// 2020 기아 셀토스(KFOB_3G V1.2) 버튼 매크로 타이밍 (ms)
// ============================================================================
static constexpr uint32_t MS_PWR_STABILIZE      = 900;  // 키 전원 ON(0V 콜드 부팅) 후 RF MCU 안정화 대기
static constexpr uint32_t MS_BTN_SHORT          = 250;  // LOCK / UNLOCK 짧은 누름
static constexpr uint32_t MS_LOCK_BEFORE_OFF    = 300;  // LOCK 후 전원 OFF 전 대기
static constexpr uint32_t MS_REMOTE_PWR_WAIT    = 900;  // 원격시동 전 전원 ON 안정화 대기
static constexpr uint32_t MS_REMOTE_GAP         = 1000; // LOCK → IGN 대기 (순정 제한: 4초 이내)
static constexpr uint32_t MS_REMOTE_IGN_HOLD    = 3500; // SW5(IGN) 길게 누름 (순정 최소: 2초)
static constexpr uint32_t MS_REMOTE_AFTER_WAIT  = 500;  // 원격시동 완료 후 전원 OFF 전 대기
static constexpr uint32_t MS_TRUNK_HOLD         = 1500; // SW3(TRUNK) 길게 누름

// ============================================================================
// 오토 폰키 RSSI / 유예 / 배터리 전압 임계값
// ============================================================================
static constexpr bool     AUTO_KEY_ENABLED_ON_BOOT = true;
static constexpr int8_t   RSSI_UNLOCK_DBM          = -65;   // 이동평균 >= -65dBm 2초 유지 시 열림
static constexpr int8_t   RSSI_LOCK_DBM            = -85;   // 이동평균 <= -85dBm 10초 유지 시 잠금
static constexpr uint32_t MS_AUTO_UNLOCK_HOLD      = 2000;
static constexpr uint32_t MS_AUTO_LOCK_HOLD        = 10000;
static constexpr uint32_t MS_DISCONNECT_LOCK_GRACE = 25000; // BLE 끊김 후 잠금 유예
static constexpr uint32_t MS_AUTO_COOLDOWN         = 8000;  // 핑퐁 방지 쿨다운
static constexpr uint32_t MS_BOOT_ARM_NO_CONN      = 15000; // 부팅 후 15초간 미연결 시 원거리로 간주해 자동 열림 무장
static constexpr uint32_t MS_AUTO_ARM_FAR_HOLD     = 3000;  // 연결 중 잠금 거리 이하 3초 유지 시 자동 열림 무장
static constexpr uint32_t MS_DRIVING_HOLD          = 60000; // 마지막 진동 후 DRIVING 유지 시간

static constexpr uint16_t BAT_WARN_MV              = 2600;  // 경고 플래그 기준
static constexpr uint16_t BAT_CRIT_MV              = 2400;  // 고전류 명령 차단 기준
