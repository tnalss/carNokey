#pragma once
#include <stdint.h>

// ============================================================================
// SuperMini nRF52840 (Nice!Nano v2 호환) 물리 핀맵 정의
//
// 주의:
//   Adafruit Feather nRF52840 보드 정의의 Arduino D핀 번호(D0, D5 등)는
//   SuperMini/Nice!Nano 클론의 실크스크린 표기와 다르므로, 아래에는
//   nRF52840 실제 포트 번호(NRF_GPIO_PIN_MAP(port, pin))를 사용합니다.
//   배선 전 보드 실크스크린(017, 020, 022, 024, 011, 013, 015)을 꼭 확인하세요.
// ============================================================================

#if defined(ARDUINO_ARCH_NRF52) || defined(NRF52840_XXAA)
#include <nrf_gpio.h>
#define CNK_PIN(port, pin) NRF_GPIO_PIN_MAP(port, pin)
#else
#define CNK_PIN(port, pin) (((port) * 32) + (pin))
#endif

// 키 3.0V 전원 스위치 제어 핀
// - 기본값: SuperMini/Nice!Nano 내장 EXT_VCC 제어 핀 (P0.13)
// - 외부 AO3401 P-MOSFET 사용 시 원하는 GPIO(예: P0.06)로 변경하고
//   KEY_PWR_ACTIVE_HIGH 를 0 으로 설정하세요.
// ※ 클론 보드 리비전에 따라 P0.13 극성이 다를 수 있으므로 멀티미터 확인 필수!
#define PIN_KEY_PWR         CNK_PIN(0, 13)
#define KEY_PWR_ACTIVE_HIGH 1

// 버튼 절연 스위치 (TLP222A / AQY212EH / PC817 + 330Ω 저항)
// GPIO HIGH -> 포토MOS/포토커플러 ON -> 스마트키 버튼 신호핀과 GND 연결
#define PIN_BTN_LOCK        CNK_PIN(0, 17) // SW1 (LOCK)   - 보드 표기: 017
#define PIN_BTN_UNLOCK      CNK_PIN(0, 20) // SW2 (UNLOCK) - 보드 표기: 020
#define PIN_BTN_IGN         CNK_PIN(0, 22) // SW5 (IGN)    - 보드 표기: 022
#define PIN_BTN_TRUNK       CNK_PIN(0, 24) // SW3 (TRUNK)  - 보드 표기: 024

// 선택: SW-18010P 진동 센서 스위치 (반대쪽은 GND 연결, INPUT_PULLUP 사용)
#define USE_VIBRATION_SENSOR 0
#define PIN_VIBRATION        CNK_PIN(0, 11) // 보드 표기: 011

// 보드 내장 상태 LED (SuperMini nRF52840: 보통 P0.15, Active-HIGH)
// 차량 배터리 절약 및 야간 빛샘 방지를 위해 기본 OFF (테스트 시 1로 변경)
#define ENABLE_STATUS_LED    0
#define PIN_LED_STATUS       CNK_PIN(0, 15)
#define LED_ACTIVE_HIGH      1
