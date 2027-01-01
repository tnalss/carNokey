#include "key_controller.h"
#include "pins.h"
#include <Arduino.h>

#if defined(ARDUINO_ARCH_NRF52) || defined(NRF52840_XXAA)
#include <nrf.h>
#include <nrf_gpio.h>
#endif

namespace {

inline void cfgOutputLow(uint32_t pin) {
#if defined(ARDUINO_ARCH_NRF52) || defined(NRF52840_XXAA)
    nrf_gpio_cfg_output(pin);
    nrf_gpio_pin_clear(pin);
#else
    pinMode(pin, OUTPUT);
    digitalWrite(pin, LOW);
#endif
}

inline void writePin(uint32_t pin, bool high) {
#if defined(ARDUINO_ARCH_NRF52) || defined(NRF52840_XXAA)
    if (high) {
        nrf_gpio_pin_set(pin);
    } else {
        nrf_gpio_pin_clear(pin);
    }
#else
    digitalWrite(pin, high ? HIGH : LOW);
#endif
}

inline bool readPinLow(uint32_t pin) {
#if defined(ARDUINO_ARCH_NRF52) || defined(NRF52840_XXAA)
    return nrf_gpio_pin_read(pin) == 0;
#else
    return digitalRead(pin) == LOW;
#endif
}

} // namespace

void KeyController::begin() {
    // 버튼 절연 스위치 출력 핀 초기화 (모두 OFF)
    cfgOutputLow(PIN_BTN_LOCK);
    cfgOutputLow(PIN_BTN_UNLOCK);
    cfgOutputLow(PIN_BTN_IGN);
    cfgOutputLow(PIN_BTN_TRUNK);

    // LED 핀 초기화
    cfgOutputLow(PIN_LED_STATUS);
    setStatusLed(false);

    // 키 전원 핀 초기화 (부팅 직후 항상 OFF -> 실내 키 미인식 유지)
#if defined(ARDUINO_ARCH_NRF52) || defined(NRF52840_XXAA)
    nrf_gpio_cfg_output(PIN_KEY_PWR);
#else
    pinMode(PIN_KEY_PWR, OUTPUT);
#endif
    setKeyPower(false);

#if USE_VIBRATION_SENSOR
#if defined(ARDUINO_ARCH_NRF52) || defined(NRF52840_XXAA)
    nrf_gpio_cfg_input(PIN_VIBRATION, NRF_GPIO_PIN_PULLUP);
#else
    pinMode(PIN_VIBRATION, INPUT_PULLUP);
#endif
#endif

    state_ = STATE_LOCKED_IDLE;
}

void KeyController::update(uint32_t now_ms) {
#if USE_VIBRATION_SENSOR
    if (readPinLow(PIN_VIBRATION)) {
        last_vib_ms_ = now_ms;
        has_vib_ = true;
    }
#endif

    const bool vib_recent = isVibrationRecent(now_ms);
    if (state_ == STATE_UNLOCKED_READY && vib_recent) {
        state_ = STATE_DRIVING;
    } else if (state_ == STATE_DRIVING && !vib_recent) {
        state_ = STATE_UNLOCKED_READY;
    }
}

void KeyController::setKeyPower(bool on) {
    key_power_on_ = on;
    const bool level = KEY_PWR_ACTIVE_HIGH ? on : !on;
    writePin(PIN_KEY_PWR, level);
}

void KeyController::setStatusLed(bool on) {
#if !ENABLE_STATUS_LED
    (void)on;
    writePin(PIN_LED_STATUS, LED_ACTIVE_HIGH ? false : true);
#else
    const bool level = LED_ACTIVE_HIGH ? on : !on;
    writePin(PIN_LED_STATUS, level);
#endif
}

void KeyController::pulseButton(uint32_t pin, uint32_t duration_ms) {
    writePin(pin, true);
    delay(duration_ms);
    writePin(pin, false);
}

bool KeyController::isVibrationRecent(uint32_t now_ms) const {
    if (!has_vib_) return false;
    return (now_ms - last_vib_ms_) <= MS_DRIVING_HOLD;
}

uint16_t KeyController::readBatteryMv() const {
#if defined(ARDUINO_ARCH_NRF52) || defined(NRF52840_XXAA)
    // nRF52840 내장 SAADC로 VDD(3.0V 건전지 전압) 직접 측정
    // 기준전압: Internal 0.6V, Gain: 1/6 -> 측정 범위 0 ~ 3.6V, 12bit (0~4095)
    volatile int16_t sample = 0;

    NRF_SAADC->RESOLUTION = SAADC_RESOLUTION_VAL_12bit;
    NRF_SAADC->OVERSAMPLE = SAADC_OVERSAMPLE_OVERSAMPLE_Bypass;
    NRF_SAADC->CH[0].PSELP = SAADC_CH_PSELP_PSELP_VDD;
    NRF_SAADC->CH[0].PSELN = SAADC_CH_PSELN_PSELN_NC;
    NRF_SAADC->CH[0].CONFIG =
        (SAADC_CH_CONFIG_RESP_Bypass << SAADC_CH_CONFIG_RESP_Pos) |
        (SAADC_CH_CONFIG_RESN_Bypass << SAADC_CH_CONFIG_RESN_Pos) |
        (SAADC_CH_CONFIG_GAIN_Gain1_6 << SAADC_CH_CONFIG_GAIN_Pos) |
        (SAADC_CH_CONFIG_REFSEL_Internal << SAADC_CH_CONFIG_REFSEL_Pos) |
        (SAADC_CH_CONFIG_TACQ_10us << SAADC_CH_CONFIG_TACQ_Pos) |
        (SAADC_CH_CONFIG_MODE_SE << SAADC_CH_CONFIG_MODE_Pos);
    NRF_SAADC->RESULT.PTR = reinterpret_cast<uint32_t>(&sample);
    NRF_SAADC->RESULT.MAXCNT = 1;
    NRF_SAADC->ENABLE = SAADC_ENABLE_ENABLE_Enabled;

    NRF_SAADC->EVENTS_STARTED = 0;
    NRF_SAADC->TASKS_START = 1;
    uint32_t guard = 0;
    while (!NRF_SAADC->EVENTS_STARTED && ++guard < 10000) {}

    NRF_SAADC->EVENTS_END = 0;
    NRF_SAADC->TASKS_SAMPLE = 1;
    guard = 0;
    while (!NRF_SAADC->EVENTS_END && ++guard < 10000) {}

    NRF_SAADC->TASKS_STOP = 1;
    NRF_SAADC->ENABLE = SAADC_ENABLE_ENABLE_Disabled;

    int32_t raw = sample;
    if (raw < 0) raw = 0;
    // mV = raw * 3600 / 4096
    return static_cast<uint16_t>((raw * 3600L) / 4096L);
#else
    return 3000;
#endif
}

uint8_t KeyController::buildFlags(uint32_t now_ms, uint16_t batt_mv) const {
    uint8_t flags = 0;
    if (isVibrationRecent(now_ms)) flags |= FLAG_VIBRATION;
    if (batt_mv <= BAT_WARN_MV)    flags |= FLAG_LOW_BAT_WARN;
    return flags;
}

CommandResult KeyController::executeCommand(CarCommand cmd, uint32_t now_ms) {
    (void)now_ms;
    if (busy_) return RES_BUSY;

    const uint16_t batt_mv = readBatteryMv();
    // 고전류 RF 송신이 필요한 명령은 저전압 위험 시 차단 (PING / POWER_OFF는 항상 허용)
    if (batt_mv <= BAT_CRIT_MV &&
        (cmd == CMD_UNLOCK || cmd == CMD_LOCK || cmd == CMD_REMOTE_START || cmd == CMD_TRUNK)) {
        return RES_LOW_BAT;
    }

    busy_ = true;
    setStatusLed(true);
    CommandResult res = RES_OK;

    switch (cmd) {
        case CMD_UNLOCK:
            if (!key_power_on_) {
                setKeyPower(true);
                delay(MS_PWR_STABILIZE);
            }
            pulseButton(PIN_BTN_UNLOCK, MS_BTN_SHORT);
            state_ = STATE_UNLOCKED_READY;
            break;

        case CMD_LOCK:
            if (!key_power_on_) {
                setKeyPower(true);
                delay(MS_PWR_STABILIZE);
            }
            pulseButton(PIN_BTN_LOCK, MS_BTN_SHORT);
            delay(MS_LOCK_BEFORE_OFF);
            setKeyPower(false);
            state_ = STATE_LOCKED_IDLE;
            break;

        case CMD_REMOTE_START:
            // 20년식 셀토스 원격시동: (전원 꺼져있을 때 ON -> 900ms) -> LOCK 250ms -> 1000ms -> IGN 3500ms -> 500ms -> 전원 OFF
            state_ = STATE_REMOTE_STARTING;
            if (!key_power_on_) {
                setKeyPower(true);
                delay(MS_REMOTE_PWR_WAIT);
            }
            pulseButton(PIN_BTN_LOCK, MS_BTN_SHORT);
            delay(MS_REMOTE_GAP);
            pulseButton(PIN_BTN_IGN, MS_REMOTE_IGN_HOLD);
            delay(MS_REMOTE_AFTER_WAIT);
            setKeyPower(false);
            state_ = STATE_LOCKED_IDLE;
            break;

        case CMD_TRUNK: {
            const bool prev_power = key_power_on_;
            if (!prev_power) {
                setKeyPower(true);
                delay(MS_PWR_STABILIZE);
            }
            pulseButton(PIN_BTN_TRUNK, MS_TRUNK_HOLD);
            if (!prev_power) {
                delay(MS_LOCK_BEFORE_OFF);
                setKeyPower(false);
            }
            break;
        }

        case CMD_KEY_POWER_ON:
            setKeyPower(true);
            if (state_ == STATE_LOCKED_IDLE) {
                state_ = STATE_UNLOCKED_READY;
            }
            break;

        case CMD_KEY_POWER_OFF:
            setKeyPower(false);
            state_ = STATE_LOCKED_IDLE;
            break;

        case CMD_PING:
            break;

        default:
            res = RES_UNKNOWN_CMD;
            break;
    }

    setStatusLed(false);
    busy_ = false;
    return res;
}
