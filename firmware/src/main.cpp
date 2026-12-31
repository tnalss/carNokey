#include <Arduino.h>
#include <bluefruit.h>
#include <nrf.h>
#include <string.h>

#include "config.h"
#include "crypto_hmac.h"
#include "key_controller.h"
#include "pins.h"

namespace {

KeyController g_key;

// BLE 서비스 및 캐릭터리스틱
BLEService        g_service(UUID_CARNOKEY_SERVICE);
BLECharacteristic g_chr_challenge(UUID_CHAR_CHALLENGE);
BLECharacteristic g_chr_command(UUID_CHAR_COMMAND);
BLECharacteristic g_chr_status(UUID_CHAR_STATUS);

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

// 오토 폰키 상태
bool     g_auto_enabled       = AUTO_KEY_ENABLED_ON_BOOT;
uint32_t g_unlock_cond_since  = 0;
uint32_t g_lock_cond_since    = 0;
uint32_t g_last_auto_action   = 0;
uint32_t g_last_status_push   = 0;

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

void logMsg(const char* msg) {
#if CARNOKEY_DEBUG_SERIAL
    if (Serial) {
        Serial.println(msg);
    }
#else
    (void)msg;
#endif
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
    // 비상 폴백 (정상 동작에서는 SoftDevice RNG가 항상 채움)
    while (got < NONCE_LEN) {
        out[got++] = static_cast<uint8_t>(micros() ^ (got * 37u));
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

    // 1) 재전송(Replay) 방지 카운터 확인
    if (counter < g_next_counter) {
        g_last_result = RES_REPLAY;
        logMsg("[BLE] 재전송 차단 (counter 불일치)");
        publishStatus(true);
        rotateNonceAndNotify();
        return;
    }

    // 2) HMAC-SHA256(PSK, nonce || cmd || counter_le) 검증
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

    // 검증 통과 -> 즉시 카운터 증가 및 Nonce 교체 준비
    g_next_counter = counter + 1;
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
    rotateNonceAndNotify();
}

void onBleConnect(uint16_t conn_handle) {
    g_conn_handle = conn_handle;
    g_connected = true;
    g_disconnected_at_ms = 0;
    g_unlock_cond_since = 0;
    g_lock_cond_since = 0;
    resetRssiFilter();

    BLEConnection* conn = Bluefruit.Connection(conn_handle);
    if (conn) {
        conn->monitorRssi();
    }

    logMsg("[BLE] 스마트폰 연결됨");
    generateNonce(g_current_nonce);
    publishChallenge(true);
    publishStatus(true);
}

void onBleDisconnect(uint16_t conn_handle, uint8_t reason) {
    (void)conn_handle;
    (void)reason;

    g_connected = false;
    g_conn_handle = BLE_CONN_HANDLE_INVALID;
    g_disconnected_at_ms = millis();
    g_unlock_cond_since = 0;
    g_lock_cond_since = 0;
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

    generateNonce(g_current_nonce);
    publishChallenge(false);
    publishStatus(false);

    // 저전력 BLE Advertising 설정
    Bluefruit.Advertising.addFlags(BLE_GAP_ADV_FLAGS_LE_ONLY_GENERAL_DISC_MODE);
    Bluefruit.Advertising.addTxPower();
    Bluefruit.Advertising.addService(g_service);
    Bluefruit.ScanResponse.addName();
    Bluefruit.Advertising.restartOnDisconnect(true);
    Bluefruit.Advertising.setInterval(160, 400); // 100ms(빠름) -> 250ms(절전)
    Bluefruit.Advertising.setFastTimeout(30);
    Bluefruit.Advertising.start(0);
}

void updateAutoKeyLogic(uint32_t now_ms) {
    if (!g_auto_enabled || g_key.isBusy()) return;

    const bool cooldown_ok = (now_ms - g_last_auto_action) >= MS_AUTO_COOLDOWN;
    const CarState st = g_key.getState();

    // 연결 중 RSSI 기반 자동 열림 / 자동 잠금
    if (g_connected) {
        BLEConnection* conn = Bluefruit.Connection(g_conn_handle);
        if (conn) {
            const int8_t rssi = conn->getRssi();
            if (rssi != 0 && rssi > -120) {
                pushRssiSample(rssi);
            }
        }

        if (g_rssi_count < 3) return;

        // 오토 열림: LOCKED_IDLE && RSSI >= -65dBm 2초 유지
        if (st == STATE_LOCKED_IDLE && g_rssi_avg >= RSSI_UNLOCK_DBM && cooldown_ok) {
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

        // 오토 잠금: UNLOCKED_READY && RSSI <= -85dBm 10초 유지 && 최근 진동 없음
        if (st == STATE_UNLOCKED_READY && !g_key.isVibrationRecent(now_ms) &&
            g_rssi_avg <= RSSI_LOCK_DBM && cooldown_ok) {
            if (g_lock_cond_since == 0) g_lock_cond_since = now_ms;
            if ((now_ms - g_lock_cond_since) >= MS_AUTO_LOCK_HOLD) {
                logMsg("[AUTO] 이탈 감지 -> 자동 잠금 실행");
                g_last_cmd = CMD_LOCK;
                g_last_result = g_key.executeCommand(CMD_LOCK, now_ms);
                g_last_auto_action = millis();
                g_lock_cond_since = 0;
                publishStatus(true);
            }
        } else {
            g_lock_cond_since = 0;
        }
    } else {
        // 연결 끊김 유예 시간 초과 시 자동 잠금 (주행 진동 없을 때만)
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
        Serial.println("사용 가능 명령: help | status | bat | pwr on | pwr off | unlock | lock | start | trunk | auto on | auto off");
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
        Serial.print(" conn=");
        Serial.println(g_connected ? "Y" : "N");
    } else if (line == "pwr on") {
        g_key.executeCommand(CMD_KEY_POWER_ON, millis());
        Serial.println("키 전원 ON 완료");
    } else if (line == "pwr off") {
        g_key.executeCommand(CMD_KEY_POWER_OFF, millis());
        Serial.println("키 전원 OFF 완료");
    } else if (line == "unlock") {
        g_key.executeCommand(CMD_UNLOCK, millis());
        Serial.println("UNLOCK 실행 완료");
    } else if (line == "lock") {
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
        Serial.println("오토 폰키 ON");
    } else if (line == "auto off") {
        g_auto_enabled = false;
        Serial.println("오토 폰키 OFF");
    } else {
        Serial.println("알 수 없는 명령입니다. help 를 입력하세요.");
    }
#endif
}

} // namespace

void setup() {
#if CARNOKEY_DEBUG_SERIAL
    Serial.begin(115200);
    // USB 연결 대기 없이도 차량에서 즉시 부팅되도록 짧게 대기
    const uint32_t wait_start = millis();
    while (!Serial && (millis() - wait_start) < 1500) {}
    Serial.println("\n=== CarNokey Seltos nRF52840 부팅 ===");
#endif

    g_key.begin();
    setupBle();

    logMsg("준비 완료! (시리얼 명령: help)");
}

void loop() {
    const uint32_t now_ms = millis();

    g_key.update(now_ms);
    updateAutoKeyLogic(now_ms);
    handleSerialCli();

    // 연결 중에는 2초마다 상태(전압/RSSI/플래그) 주기적 갱신
    if (g_connected && (now_ms - g_last_status_push) >= 2000) {
        g_last_status_push = now_ms;
        publishStatus(true);
    }

    delay(100);
}
