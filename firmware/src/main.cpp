#include <Arduino.h>
#include <bluefruit.h>
#include <Adafruit_LittleFS.h>
#include <InternalFileSystem.h>
#include <nrf.h>
#include <string.h>

#include "config.h"
#include "crypto_hmac.h"
#include "key_controller.h"
#include "pins.h"

using namespace Adafruit_LittleFS_Namespace;

namespace {

static constexpr const char* CFG_PATH = "/carnokey.cfg";
static constexpr uint8_t     CFG_MAGIC = 0xC7;
static constexpr uint8_t     CFG_VERSION = 1;

struct PersistedConfig {
    uint8_t magic;
    uint8_t version;
    uint8_t auto_enabled;
    int8_t  unlock_rssi;
    int8_t  lock_rssi;
};

KeyController g_key;

// BLE 서비스 및 캐릭터리스틱
BLEService        g_service(UUID_CARNOKEY_SERVICE);
BLECharacteristic g_chr_challenge(UUID_CHAR_CHALLENGE);
BLECharacteristic g_chr_command(UUID_CHAR_COMMAND);
BLECharacteristic g_chr_status(UUID_CHAR_STATUS);
BLECharacteristic g_chr_config(UUID_CHAR_CONFIG);

// 인증 상태 (Nonce + 단조 증가 카운터)
uint8_t  g_current_nonce[NONCE_LEN];
uint32_t g_next_counter = 1;
uint8_t  g_last_cmd     = 0x00;
uint8_t  g_last_result  = RES_OK;

// 연결 및 RSSI 이동평균 필터
uint16_t g_conn_handle = BLE_CONN_HANDLE_INVALID;
bool     g_connected   = false;
uint32_t g_disconnected_at_ms = 0;

static constexpr size_t RSSI_WINDOW = 5;
int8_t   g_rssi_buf[RSSI_WINDOW] = { -127, -127, -127, -127, -127 };
size_t   g_rssi_count = 0;
size_t   g_rssi_idx   = 0;
int8_t   g_rssi_avg   = -127;

// 런타임 & 영구 저장 설정값 (오토 폰키 / 거리 임계값 / 발렛 타이머)
bool     g_auto_enabled      = AUTO_KEY_ENABLED_ON_BOOT;
int8_t   g_unlock_rssi       = RSSI_UNLOCK_DBM;
int8_t   g_lock_rssi         = RSSI_LOCK_DBM;
bool     g_valet_active      = false;
uint32_t g_valet_until_ms    = 0;
uint8_t  g_last_valet_min    = 0;

uint32_t g_unlock_cond_since = 0;
uint32_t g_lock_cond_since   = 0;
uint32_t g_last_auto_action  = 0;
uint32_t g_last_status_push  = 0;

// 자동 열림 안전 무장 (전원 인가/수동 잠금/근접 원격시동 직후 오열림 차단)
bool     g_auto_unlock_armed         = false;
bool     g_ever_connected_since_boot = false;
uint32_t g_boot_ms                   = 0;
uint32_t g_far_cond_since            = 0;
bool     g_unarmed_log_printed       = false;

inline void writeU16LE(uint8_t* dst, uint16_t val) {
    dst[0] = static_cast<uint8_t>(val & 0xFFu);
    dst[1] = static_cast<uint8_t>((val >> 8) & 0xFFu);
}

inline void writeU32LE(uint8_t* dst, uint32_t val) {
    dst[0] = static_cast<uint8_t>(val & 0xFFu);
    dst[1] = static_cast<uint8_t>((val >> 8) & 0xFFu);
    dst[2] = static_cast<uint8_t>((val >> 16) & 0xFFu);
    dst[3] = static_cast<uint8_t>((val >> 24) & 0xFFu);
}

inline uint32_t readU32LE(const uint8_t* src) {
    return static_cast<uint32_t>(src[0]) |
           (static_cast<uint32_t>(src[1]) << 8) |
           (static_cast<uint32_t>(src[2]) << 16) |
           (static_cast<uint32_t>(src[3]) << 24);
}

inline int8_t clampI8(int8_t v, int8_t lo, int8_t hi) {
    if (v < lo) return lo;
    if (v > hi) return hi;
    return v;
}

void logMsg(const char* msg) {
#if CARNOKEY_DEBUG_SERIAL
    if (Serial) {
        Serial.println(msg);
    }
#else
    (void)msg;
#endif
}

void normalizeThresholds() {
    g_unlock_rssi = clampI8(g_unlock_rssi, RSSI_UNLOCK_MIN, RSSI_UNLOCK_MAX);
    g_lock_rssi   = clampI8(g_lock_rssi,   RSSI_LOCK_MIN,   RSSI_LOCK_MAX);
    if (g_lock_rssi > (g_unlock_rssi - RSSI_HYST_MIN_GAP)) {
        g_lock_rssi = static_cast<int8_t>(g_unlock_rssi - RSSI_HYST_MIN_GAP);
        if (g_lock_rssi < RSSI_LOCK_MIN) g_lock_rssi = RSSI_LOCK_MIN;
    }
}

void loadConfigFromFlash() {
    InternalFS.begin();
    File f(InternalFS);
    if (f.open(CFG_PATH, FILE_O_READ)) {
        PersistedConfig cfg{};
        if (f.read(reinterpret_cast<uint8_t*>(&cfg), sizeof(cfg)) == sizeof(cfg) &&
            cfg.magic == CFG_MAGIC && cfg.version == CFG_VERSION) {
            g_auto_enabled = (cfg.auto_enabled != 0);
            g_unlock_rssi  = cfg.unlock_rssi;
            g_lock_rssi    = cfg.lock_rssi;
            normalizeThresholds();
            logMsg("[CFG] Flash 설정 로드 완료");
        }
        f.close();
    }
}

void saveConfigToFlash() {
    PersistedConfig cfg{};
    cfg.magic        = CFG_MAGIC;
    cfg.version      = CFG_VERSION;
    cfg.auto_enabled = g_auto_enabled ? 1u : 0u;
    cfg.unlock_rssi  = g_unlock_rssi;
    cfg.lock_rssi    = g_lock_rssi;

    InternalFS.remove(CFG_PATH);
    File f(InternalFS);
    if (f.open(CFG_PATH, FILE_O_WRITE)) {
        f.write(reinterpret_cast<const uint8_t*>(&cfg), sizeof(cfg));
        f.close();
        logMsg("[CFG] Flash 설정 저장 완료");
    }
}

uint8_t getValetRemainingMin(uint32_t now_ms) {
    if (!g_valet_active) return 0;
    const int32_t rem_ms = static_cast<int32_t>(g_valet_until_ms - now_ms);
    if (rem_ms <= 0) return 0;
    uint32_t mins = (static_cast<uint32_t>(rem_ms) + 59999u) / 60000u;
    if (mins > VALET_MAX_MIN) mins = VALET_MAX_MIN;
    return static_cast<uint8_t>(mins);
}

// nRF52840 하드웨어 RNG(또는 SoftDevice 랜덤 API)로 Nonce 생성
void generateNonce(uint8_t out[NONCE_LEN]) {
    uint8_t got = 0;
    uint32_t tries = 0;
    while (got < NONCE_LEN && tries < 200) {
        uint8_t avail = 0;
        if (sd_rand_application_bytes_available_get(&avail) == NRF_SUCCESS && avail > 0) {
            const uint8_t need = static_cast<uint8_t>(NONCE_LEN - got);
            const uint8_t take = (avail < need) ? avail : need;
            if (sd_rand_application_vector_get(out + got, take) == NRF_SUCCESS) {
                got += take;
            }
        }
        ++tries;
        delay(1);
    }
    while (got < NONCE_LEN) {
        const uint8_t idx = got;
        out[idx] = static_cast<uint8_t>(micros() ^ (idx * 37u));
        ++got;
    }
}

void resetRssiFilter() {
    g_rssi_count = 0;
    g_rssi_idx = 0;
    g_rssi_avg = -127;
    for (size_t i = 0; i < RSSI_WINDOW; ++i) g_rssi_buf[i] = -127;
}

void pushRssiSample(int8_t rssi) {
    g_rssi_buf[g_rssi_idx] = rssi;
    g_rssi_idx = (g_rssi_idx + 1) % RSSI_WINDOW;
    if (g_rssi_count < RSSI_WINDOW) ++g_rssi_count;

    int32_t sum = 0;
    for (size_t i = 0; i < g_rssi_count; ++i) sum += g_rssi_buf[i];
    g_rssi_avg = static_cast<int8_t>(sum / static_cast<int32_t>(g_rssi_count));
}

void publishChallenge(bool notify_client) {
    uint8_t pkt[CHALLENGE_PACKET_LEN];
    memcpy(pkt, g_current_nonce, NONCE_LEN);
    writeU32LE(pkt + NONCE_LEN, g_next_counter);

    g_chr_challenge.write(pkt, sizeof(pkt));
    if (notify_client && g_connected && g_chr_challenge.notifyEnabled(g_conn_handle)) {
        g_chr_challenge.notify(pkt, sizeof(pkt));
    }
}

void publishStatus(bool notify_client) {
    const uint32_t now_ms = millis();
    const uint16_t batt_mv = g_key.readBatteryMv();

    uint8_t pkt[STATUS_PACKET_LEN];
    pkt[0] = static_cast<uint8_t>(g_key.getState());
    pkt[1] = g_key.isKeyPowerOn() ? 1u : 0u;
    writeU16LE(pkt + 2, batt_mv);
    pkt[4] = static_cast<uint8_t>(g_rssi_avg);
    pkt[5] = g_last_cmd;
    pkt[6] = g_last_result;
    pkt[7] = g_key.buildFlags(now_ms, batt_mv);

    g_chr_status.write(pkt, sizeof(pkt));
    if (notify_client && g_connected && g_chr_status.notifyEnabled(g_conn_handle)) {
        g_chr_status.notify(pkt, sizeof(pkt));
    }
}

void publishConfig(bool notify_client) {
    const uint8_t valet_rem = getValetRemainingMin(millis());
    g_last_valet_min = valet_rem;

    uint8_t pkt[CONFIG_READ_LEN];
    pkt[0] = g_auto_enabled ? 1u : 0u;
    pkt[1] = static_cast<uint8_t>(g_unlock_rssi);
    pkt[2] = static_cast<uint8_t>(g_lock_rssi);
    pkt[3] = valet_rem;

    g_chr_config.write(pkt, sizeof(pkt));
    if (notify_client && g_connected && g_chr_config.notifyEnabled(g_conn_handle)) {
        g_chr_config.notify(pkt, sizeof(pkt));
    }
}

void rotateNonceAndNotify() {
    generateNonce(g_current_nonce);
    publishChallenge(true);
}

void onCommandWrite(uint16_t conn_hdl, BLECharacteristic* chr, uint8_t* data, uint16_t len) {
    (void)conn_hdl;
    (void)chr;

    if (len != COMMAND_PACKET_LEN) {
        g_last_cmd = (len > 0) ? data[0] : 0x00;
        g_last_result = RES_AUTH_FAIL;
        logMsg("[BLE] 잘못된 명령 패킷 길이");
        publishStatus(true);
        rotateNonceAndNotify();
        return;
    }

    const uint8_t  cmd = data[0];
    const uint32_t counter = readU32LE(data + 1);
    const uint8_t* recv_hmac = data + 5;
    g_last_cmd = cmd;

    if (counter < g_next_counter) {
        g_last_result = RES_REPLAY;
        logMsg("[BLE] 재전송 차단 (counter 불일치)");
        publishStatus(true);
        rotateNonceAndNotify();
        return;
    }

    uint8_t auth_msg[NONCE_LEN + 1 + 4];
    memcpy(auth_msg, g_current_nonce, NONCE_LEN);
    auth_msg[NONCE_LEN] = cmd;
    writeU32LE(auth_msg + NONCE_LEN + 1, counter);

    uint8_t full_mac[32];
    hmac_sha256_compute(CARNOKEY_PSK, sizeof(CARNOKEY_PSK), auth_msg, sizeof(auth_msg), full_mac);

    if (!hmac_constant_time_eq(full_mac, recv_hmac, HMAC_TRUNC_LEN)) {
        g_last_result = RES_AUTH_FAIL;
        logMsg("[BLE] 인증 실패 (HMAC 불일치)");
        publishStatus(true);
        rotateNonceAndNotify();
        return;
    }

    g_next_counter = counter + 1;
    // 수동 LOCK 또는 키 전원 OFF 시 발렛 타이머 자동 해제 + 자동 열림 미무장 (근접 재열림 방지)
    if (cmd == CMD_LOCK || cmd == CMD_KEY_POWER_OFF) {
        g_valet_active = false;
        g_valet_until_ms = 0;
        g_auto_unlock_armed = false;
        g_far_cond_since = 0;
        g_unarmed_log_printed = false;
    } else if (cmd == CMD_REMOTE_START && g_rssi_count > 0 && g_rssi_avg > g_lock_rssi) {
        // 차 바로 옆 원격시동 테스트 직후 자동 열림으로 시동이 꺼지는 현상 방지
        g_auto_unlock_armed = false;
        g_far_cond_since = 0;
        g_unarmed_log_printed = false;
    }
    g_last_result = g_key.executeCommand(static_cast<CarCommand>(cmd), millis());

#if CARNOKEY_DEBUG_SERIAL
    if (Serial) {
        Serial.print("[BLE] 명령 실행 cmd=0x");
        Serial.print(cmd, HEX);
        Serial.print(" res=0x");
        Serial.println(g_last_result, HEX);
    }
#endif

    publishStatus(true);
    publishConfig(true);
    rotateNonceAndNotify();
}

void onConfigWrite(uint16_t conn_hdl, BLECharacteristic* chr, uint8_t* data, uint16_t len) {
    (void)conn_hdl;
    (void)chr;

    g_last_cmd = CMD_SET_CONFIG;
    if (len != CONFIG_WRITE_LEN) {
        g_last_result = RES_AUTH_FAIL;
        logMsg("[CFG] 잘못된 설정 패킷 길이");
        publishStatus(true);
        rotateNonceAndNotify();
        return;
    }

    const uint8_t  auto_en   = data[0];
    const int8_t   unlk_rssi = static_cast<int8_t>(data[1]);
    const int8_t   lock_rssi = static_cast<int8_t>(data[2]);
    const uint8_t  valet_min = data[3];
    const uint32_t counter   = readU32LE(data + 4);
    const uint8_t* recv_hmac = data + 8;

    if (counter < g_next_counter) {
        g_last_result = RES_REPLAY;
        logMsg("[CFG] 재전송 차단");
        publishStatus(true);
        rotateNonceAndNotify();
        return;
    }

    // HMAC 입력(25B): nonce(16B) || 0x08(1B) || auto/unlk/lock/valet(4B) || counter_le(4B)
    uint8_t auth_msg[NONCE_LEN + 1 + 4 + 4];
    memcpy(auth_msg, g_current_nonce, NONCE_LEN);
    auth_msg[NONCE_LEN] = CMD_SET_CONFIG;
    memcpy(auth_msg + NONCE_LEN + 1, data, 4);
    writeU32LE(auth_msg + NONCE_LEN + 5, counter);

    uint8_t full_mac[32];
    hmac_sha256_compute(CARNOKEY_PSK, sizeof(CARNOKEY_PSK), auth_msg, sizeof(auth_msg), full_mac);

    if (!hmac_constant_time_eq(full_mac, recv_hmac, HMAC_TRUNC_LEN)) {
        g_last_result = RES_AUTH_FAIL;
        logMsg("[CFG] 인증 실패");
        publishStatus(true);
        rotateNonceAndNotify();
        return;
    }

    g_next_counter = counter + 1;
    g_auto_enabled = (auto_en != 0);
    g_unlock_rssi  = unlk_rssi;
    g_lock_rssi    = lock_rssi;
    normalizeThresholds();
    saveConfigToFlash();

    const uint32_t now_ms = millis();
    if (valet_min == 0) {
        g_valet_active = false;
        g_valet_until_ms = 0;
        logMsg("[CFG] 발렛 모드 해제");
    } else if (valet_min != VALET_KEEP) {
        const uint8_t clamped = (valet_min > VALET_MAX_MIN) ? VALET_MAX_MIN : valet_min;
        g_valet_active = true;
        g_valet_until_ms = now_ms + static_cast<uint32_t>(clamped) * 60000u;
        g_disconnected_at_ms = 0;
        g_lock_cond_since = 0;
        // 발렛 활성화 시 스마트키 전원 ON 고정
        if (!g_key.isKeyPowerOn()) {
            g_key.executeCommand(CMD_KEY_POWER_ON, now_ms);
        }
        logMsg("[CFG] 발렛 유지 모드 시작");
    }

    g_last_result = RES_OK;
    publishConfig(true);
    publishStatus(true);
    rotateNonceAndNotify();
}

void onBleConnect(uint16_t conn_handle) {
    g_conn_handle = conn_handle;
    g_connected = true;
    g_ever_connected_since_boot = true;
    g_disconnected_at_ms = 0;
    g_unlock_cond_since = 0;
    g_lock_cond_since = 0;
    g_far_cond_since = 0;
    g_unarmed_log_printed = false;
    resetRssiFilter();

    BLEConnection* conn = Bluefruit.Connection(conn_handle);
    if (conn) {
        conn->monitorRssi();
    }

    logMsg("[BLE] 스마트폰 연결됨");
    generateNonce(g_current_nonce);
    publishChallenge(true);
    publishConfig(true);
    publishStatus(true);
}

void onBleDisconnect(uint16_t conn_handle, uint8_t reason) {
    (void)conn_handle;
    (void)reason;

    g_connected = false;
    g_conn_handle = BLE_CONN_HANDLE_INVALID;
    g_disconnected_at_ms = millis();
    g_auto_unlock_armed = true; // 연결이 끊길 만큼 멀어졌으므로 다음 접근 시 자동 열림 무장
    g_unlock_cond_since = 0;
    g_lock_cond_since = 0;
    g_far_cond_since = 0;
    g_unarmed_log_printed = false;
    resetRssiFilter();

    logMsg("[BLE] 스마트폰 연결 해제됨 (유예 타이머 시작)");
}

void setupBle() {
    Bluefruit.autoConnLed(false); // 파란색 연결 표시 LED 완전 OFF (대기전류 절약)
    Bluefruit.begin();
    g_key.setStatusLed(false);
    Bluefruit.setTxPower(8); // 아파트 4층 원격시동 및 센터콘솔 투과력 극대화 (+8dBm)
    Bluefruit.setName(CARNOKEY_DEVICE_NAME);
    Bluefruit.Periph.setConnectCallback(onBleConnect);
    Bluefruit.Periph.setDisconnectCallback(onBleDisconnect);

    g_service.begin();

    // Challenge (Read / Notify)
    g_chr_challenge.setProperties(CHR_PROPS_READ | CHR_PROPS_NOTIFY);
    g_chr_challenge.setPermission(SECMODE_OPEN, SECMODE_NO_ACCESS);
    g_chr_challenge.setFixedLen(CHALLENGE_PACKET_LEN);
    g_chr_challenge.begin();

    // Command (Write)
    g_chr_command.setProperties(CHR_PROPS_WRITE | CHR_PROPS_WRITE_WO_RESP);
    g_chr_command.setPermission(SECMODE_NO_ACCESS, SECMODE_OPEN);
    g_chr_command.setFixedLen(COMMAND_PACKET_LEN);
    g_chr_command.setWriteCallback(onCommandWrite);
    g_chr_command.begin();

    // Status (Read / Notify)
    g_chr_status.setProperties(CHR_PROPS_READ | CHR_PROPS_NOTIFY);
    g_chr_status.setPermission(SECMODE_OPEN, SECMODE_NO_ACCESS);
    g_chr_status.setFixedLen(STATUS_PACKET_LEN);
    g_chr_status.begin();

    // Config (Read / Notify / Write - 가변 길이: Read 4B, Write 24B)
    g_chr_config.setProperties(CHR_PROPS_READ | CHR_PROPS_NOTIFY | CHR_PROPS_WRITE | CHR_PROPS_WRITE_WO_RESP);
    g_chr_config.setPermission(SECMODE_OPEN, SECMODE_OPEN);
    g_chr_config.setFixedLen(0);
    g_chr_config.setMaxLen(CONFIG_WRITE_LEN);
    g_chr_config.setWriteCallback(onConfigWrite);
    g_chr_config.begin();

    generateNonce(g_current_nonce);
    publishChallenge(false);
    publishConfig(false);
    publishStatus(false);

    Bluefruit.Advertising.addFlags(BLE_GAP_ADV_FLAGS_LE_ONLY_GENERAL_DISC_MODE);
    Bluefruit.Advertising.addTxPower();
    Bluefruit.Advertising.addService(g_service);
    Bluefruit.ScanResponse.addName();
    Bluefruit.Advertising.restartOnDisconnect(true);
    Bluefruit.Advertising.setInterval(160, 400);
    Bluefruit.Advertising.setFastTimeout(30);
    Bluefruit.Advertising.start(0);
}

void updateAutoKeyLogic(uint32_t now_ms) {
    // 1) 발렛 유지 타이머 만료 확인 -> 자동 잠금 + 전원 OFF + 발렛 해제
    if (g_valet_active) {
        const int32_t rem_ms = static_cast<int32_t>(g_valet_until_ms - now_ms);
        if (rem_ms <= 0) {
            g_valet_active = false;
            g_valet_until_ms = 0;
            logMsg("[VALET] 유지 타이머 만료 -> 자동 잠금 및 전원 차단");
            g_last_cmd = CMD_LOCK;
            g_last_result = g_key.executeCommand(CMD_LOCK, now_ms);
            publishConfig(true);
            publishStatus(true);
        }
        // 발렛 활성 중에는 자동 잠금 및 연결 끊김 잠금 억제
        return;
    }

    if (!g_auto_enabled || g_key.isBusy()) return;

    const bool cooldown_ok = (now_ms - g_last_auto_action) >= MS_AUTO_COOLDOWN;
    const CarState st = g_key.getState();

    if (g_connected) {
        BLEConnection* conn = Bluefruit.Connection(g_conn_handle);
        if (conn) {
            const int8_t rssi = conn->getRssi();
            if (rssi != 0 && rssi > -120) {
                pushRssiSample(rssi);
            }
        }

        if (g_rssi_count < 3) return;

        // 자동 열림 안전 무장 판정: 미무장 상태일 때는 잠금 거리 이하 3초 유지 시에만 무장
        if (!g_auto_unlock_armed) {
            if (g_rssi_avg <= g_lock_rssi) {
                if (g_far_cond_since == 0) g_far_cond_since = now_ms;
                if ((now_ms - g_far_cond_since) >= MS_AUTO_ARM_FAR_HOLD) {
                    g_auto_unlock_armed = true;
                    g_far_cond_since = 0;
                    g_unarmed_log_printed = false;
                    logMsg("[AUTO] 원거리 이탈 확인 -> 자동 열림 무장");
                }
            } else {
                g_far_cond_since = 0;
                if (st == STATE_LOCKED_IDLE && g_rssi_avg >= g_unlock_rssi && !g_unarmed_log_printed) {
                    logMsg("[AUTO] 안전 대기 중 (멀어졌다 재접근 시 자동 열림 활성화)");
                    g_unarmed_log_printed = true;
                }
            }
        }

        // 오토 열림: LOCKED_IDLE && 무장 상태 && RSSI >= g_unlock_rssi 2초 유지
        if (st == STATE_LOCKED_IDLE && g_auto_unlock_armed && g_rssi_avg >= g_unlock_rssi && cooldown_ok) {
            if (g_unlock_cond_since == 0) g_unlock_cond_since = now_ms;
            if ((now_ms - g_unlock_cond_since) >= MS_AUTO_UNLOCK_HOLD) {
                logMsg("[AUTO] 접근 감지 -> 자동 열림 실행");
                g_last_cmd = CMD_UNLOCK;
                g_last_result = g_key.executeCommand(CMD_UNLOCK, now_ms);
                g_last_auto_action = millis();
                g_unlock_cond_since = 0;
                publishStatus(true);
            }
        } else {
            g_unlock_cond_since = 0;
        }

        // 오토 잠금: UNLOCKED_READY && RSSI <= g_lock_rssi 10초 유지 && 최근 진동 없음
        if (st == STATE_UNLOCKED_READY && !g_key.isVibrationRecent(now_ms) &&
            g_rssi_avg <= g_lock_rssi && cooldown_ok) {
            if (g_lock_cond_since == 0) g_lock_cond_since = now_ms;
            if ((now_ms - g_lock_cond_since) >= MS_AUTO_LOCK_HOLD) {
                logMsg("[AUTO] 이탈 감지 -> 자동 잠금 실행");
                g_last_cmd = CMD_LOCK;
                g_last_result = g_key.executeCommand(CMD_LOCK, now_ms);
                g_last_auto_action = millis();
                g_lock_cond_since = 0;
                g_auto_unlock_armed = true; // 이탈로 인한 자동 잠금이므로 다음 접근 시 자동 열림 무장 유지
                publishStatus(true);
            }
        } else {
            g_lock_cond_since = 0;
        }
    } else {
        if (!g_auto_unlock_armed && !g_ever_connected_since_boot &&
            (now_ms - g_boot_ms) >= MS_BOOT_ARM_NO_CONN) {
            g_auto_unlock_armed = true;
            logMsg("[AUTO] 부팅 후 원거리 확인 -> 자동 열림 무장");
        }
        if (st == STATE_UNLOCKED_READY && !g_key.isVibrationRecent(now_ms) &&
            g_disconnected_at_ms > 0 && cooldown_ok &&
            (now_ms - g_disconnected_at_ms) >= MS_DISCONNECT_LOCK_GRACE) {
            logMsg("[AUTO] 연결 끊김 유예 초과 -> 자동 잠금 및 전원 차단");
            g_last_cmd = CMD_LOCK;
            g_last_result = g_key.executeCommand(CMD_LOCK, now_ms);
            g_last_auto_action = millis();
            g_disconnected_at_ms = 0;
            publishStatus(false);
        }
    }
}

void handleSerialCli() {
#if CARNOKEY_DEBUG_SERIAL
    if (!Serial || !Serial.available()) return;

    String line = Serial.readStringUntil('\n');
    line.trim();
    line.toLowerCase();
    if (line.length() == 0) return;

    if (line == "help") {
        Serial.println("사용 가능 명령: help | status | cfg | bat | pwr on | pwr off | unlock | lock | start | trunk | auto on | auto off");
    } else if (line == "cfg") {
        Serial.print("auto=");
        Serial.print(g_auto_enabled ? "ON" : "OFF");
        Serial.print(" unlock=");
        Serial.print(g_unlock_rssi);
        Serial.print("dBm lock=");
        Serial.print(g_lock_rssi);
        Serial.print("dBm valetRem=");
        Serial.print(getValetRemainingMin(millis()));
        Serial.println("m");
    } else if (line == "bat") {
        Serial.print("건전지 전압: ");
        Serial.print(g_key.readBatteryMv());
        Serial.println(" mV");
    } else if (line == "status") {
        Serial.print("state=");
        Serial.print(static_cast<int>(g_key.getState()));
        Serial.print(" pwr=");
        Serial.print(g_key.isKeyPowerOn() ? "ON" : "OFF");
        Serial.print(" batt=");
        Serial.print(g_key.readBatteryMv());
        Serial.print("mV rssi=");
        Serial.print(g_rssi_avg);
        Serial.print(" auto=");
        Serial.print(g_auto_enabled ? "ON" : "OFF");
        Serial.print(" valet=");
        Serial.print(getValetRemainingMin(millis()));
        Serial.print("m conn=");
        Serial.print(g_connected ? "Y" : "N");
        Serial.print(" armed=");
        Serial.println(g_auto_unlock_armed ? "Y" : "N");
    } else if (line == "pwr on") {
        g_key.executeCommand(CMD_KEY_POWER_ON, millis());
        Serial.println("키 전원 ON 완료");
    } else if (line == "pwr off") {
        g_valet_active = false;
        g_auto_unlock_armed = false;
        g_far_cond_since = 0;
        g_unarmed_log_printed = false;
        g_key.executeCommand(CMD_KEY_POWER_OFF, millis());
        Serial.println("키 전원 OFF 완료");
    } else if (line == "unlock") {
        g_key.executeCommand(CMD_UNLOCK, millis());
        Serial.println("UNLOCK 실행 완료");
    } else if (line == "lock") {
        g_valet_active = false;
        g_auto_unlock_armed = false;
        g_far_cond_since = 0;
        g_unarmed_log_printed = false;
        g_key.executeCommand(CMD_LOCK, millis());
        Serial.println("LOCK 실행 완료");
    } else if (line == "start") {
        Serial.println("원격시동 매크로 시작...");
        g_key.executeCommand(CMD_REMOTE_START, millis());
        Serial.println("원격시동 매크로 완료");
    } else if (line == "trunk") {
        g_key.executeCommand(CMD_TRUNK, millis());
        Serial.println("TRUNK 실행 완료");
    } else if (line == "auto on") {
        g_auto_enabled = true;
        saveConfigToFlash();
        publishConfig(true);
        Serial.println("오토 폰키 ON (저장됨)");
    } else if (line == "auto off") {
        g_auto_enabled = false;
        saveConfigToFlash();
        publishConfig(true);
        Serial.println("오토 폰키 OFF (저장됨)");
    } else {
        Serial.println("알 수 없는 명령입니다. help 를 입력하세요.");
    }
#endif
}

} // namespace

void setup() {
#if CARNOKEY_DEBUG_SERIAL
    Serial.begin(115200);
    const uint32_t wait_start = millis();
    while (!Serial && (millis() - wait_start) < 1500) {}
    Serial.println("\n=== CarNokey Seltos nRF52840 부팅 ===");
#endif

    g_boot_ms = millis();
    loadConfigFromFlash();
    g_key.begin();
    setupBle();

    logMsg("준비 완료! (시리얼 명령: help)");
}

void loop() {
    const uint32_t now_ms = millis();

    g_key.update(now_ms);
    updateAutoKeyLogic(now_ms);
    handleSerialCli();

    // 연결 중에는 2초마다 상태(전압/RSSI/플래그) 및 발렛 남은 분 갱신
    if (g_connected && (now_ms - g_last_status_push) >= 2000) {
        g_last_status_push = now_ms;
        publishStatus(true);
        const uint8_t valet_rem = getValetRemainingMin(now_ms);
        if (valet_rem != g_last_valet_min) {
            publishConfig(true);
        }
    }

    delay(100);
}
