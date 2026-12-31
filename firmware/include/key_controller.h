#pragma once
#include <stdint.h>
#include "config.h"

class KeyController {
public:
    void begin();
    void update(uint32_t now_ms);

    // 스마트키 3.0V 전원 제어
    void setKeyPower(bool on);
    bool isKeyPowerOn() const { return key_power_on_; }

    // 명령 실행 (명령별 블로킹 매크로, 실행 중에는 busy 플래그로 중복 진입 방지)
    CommandResult executeCommand(CarCommand cmd, uint32_t now_ms);

    // 상태 조회
    CarState getState() const { return state_; }
    bool isBusy() const { return busy_; }
    bool isVibrationRecent(uint32_t now_ms) const;
    uint16_t readBatteryMv() const;
    uint8_t buildFlags(uint32_t now_ms, uint16_t batt_mv) const;
    void setStatusLed(bool on);

private:
    void pulseButton(uint32_t pin, uint32_t duration_ms);

    bool     key_power_on_ = false;
    bool     busy_         = false;
    CarState state_        = STATE_LOCKED_IDLE;
    uint32_t last_vib_ms_  = 0;
    bool     has_vib_      = false;
};
