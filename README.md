# CarNokey — 2020 기아 셀토스 DIY BLE 디지털키

2020년식 기아 셀토스 5버튼 스마트키(`KFOB_3G V1.2`, `SP2 5B_D`, 서연전자)를 `SuperMini nRF52840` 보드와 `TLP222A` 포토MOS 릴레이로 제어하고, 안드로이드 스마트폰으로 **수동 제어 · 자동 열림·잠금 · 원클릭 원격시동 · 발렛 유지**를 수행하는 DIY 프로젝트입니다.

---

## 핵심 실전 스펙 (현재 제작 완료 기준)

| 항목 | 적용 사양 |
| :--- | :--- |
| **대상 차량/스마트키** | 2020년식 기아 셀토스 5버튼 (`KFOB_3G V1.2`, `SP2 5B_D`, 서연전자) |
| **스마트키 연결** | 5포인트 점납땜 + **미니 JST `1.25mm` 5P** 암·수 분리형 *(옵션: 무납땜 포고핀 지그)* |
| **메인 보드** | `TENSTAR SuperMini nRF52840` (Nice!Nano v2 호환, TX `+8dBm`, 상태·충전 LED OFF/제거) |
| **절연 스위칭** | `TLP222A` DIP-4 포토MOS × 3 + `220Ω` 저항 × 3 (`SW1 LOCK`, `SW2 UNLOCK`, `SW5 IGN`) |
| **키 전원 제어** | 보드 내장 `EXT_VCC (P0.13)` 스위칭 (`3.3V ↔ 0V`, 부팅 직후·잠금 시 OFF, 열림·주행·발렛 시 ON) |
| **전원 공급** | 실내 퓨즈박스 `예비전원(B+) 10A` (또는 `도어잠금 20A`) 상시 12V + 인라인 퓨즈 + 12V→5V 시거잭 분해 컨버터 (`USB-A to C`, **내장 배터리 미사용**) |
| **보안 프로토콜** | 일회용 Nonce(16B) + 단조 증가 카운터 + `HMAC-SHA256` (16바이트 절단) |
| **자동 열림·잠금 & 안전장치** | 앱 내 실시간 RSSI 거리·반응시간 정밀 튜닝(`SharedPreferences` 저장) + 접근 반경 진입 시 **키 선예열(문 앞 대기 `0초` 즉시 열림, 미접근 20초 후 자동 `0V` 차단)**<br>`0005 Config GATT` 기반 발렛 유지 타이머(10/30/60분) 및 연결 끊김 25초 보드 백업 잠금, 부팅·수동잠금·근접 원격시동 직후 **자동 열림 안전 무장(`armed`)** 가드 |
| **안드로이드 앱** | Kotlin + Jetpack Compose 다크 스튜디오 UI, 스노우 화이트 펄 히어로(무지 번호판 공용본 + `debug` 오버라이드 커스텀 가능)<br>셀토스 정면 Adaptive/단색 테마 아이콘, 상태표시줄 SUV 실루엣 아이콘, 간결한 상시 알림(`Seltos` / `키 켜짐`·`키 연결됨`)<br>`Hold-to-Start`(1.2초), 설정 바텀시트(거리 튜닝·발렛·장치 진단), 차량 연결 시 시계 전용 암호화 BLE 중계 서버(`WatchRelayServer`)<br>백그라운드 `SCAN_MODE_BALANCED`(원거리 미약 신호 필터 + 4분 갱신 + 모션 감지 복구) + 앱 열기/탭 시 **15초 `LOW_LATENCY` 부스트 자동 복귀** |
| **스마트워치 미니앱** | `Amazfit Bip 6` (`390×450`, Zepp OS) 전용 **자동 2중 모드(폰 경유 BLE 중계 + 폰 방전 시 차량 직접 연결)** 디지털키 (`zepp-watch/`, 백그라운드 배터리 소모 `0%`) |

---

## 최종 실전 결선도

![CarNokey 최종 실전 결선도](hardware/wiring_diagram.png)

*(전선 색상: `1번 빨강 = VCC +3.3V` / `2번 검정 = 공통 GND` / `3번 흰색 = LOCK (017)` / `4번 노랑 = UNLOCK (020)` / `5번 주황 = IGN 원격시동 (022)`)*

---

## 디렉터리 구조

```text
carNokey/
├── README.md                                       # 프로젝트 개요, 빠른 시작, 타 차종 이식 가이드
├── .gitignore                                      # 비밀키(PSK), 빌드 바이너리, PCB 실물/개인번호판 이미지 제외
├── docs/
│   ├── 01_BOM_AND_HARDWARE.md                      # 부품 리스트, PCB 분석, 전원/회로 설계
│   └── 02_PROTOCOL_AND_SECURITY.md                 # BLE GATT 규격(0001~0005), 보안 시퀀스, 상태 머신, 타이밍 차트
├── hardware/
│   ├── README.md                                   # 클립 검증 및 포고핀 3D 지그 제작 가이드
│   ├── seltos_jig_template.scad                    # OpenSCAD 파라메트릭 지그 템플릿
│   └── wiring_diagram.png                          # 최종 실전 5색 결선도
├── firmware/                                       # SuperMini nRF52840 (PlatformIO / Arduino nRF52)
│   ├── platformio.ini
│   ├── include/
│   │   ├── config.h                                # UUID, 명령/상태 코드, 타이밍·RSSI·안전 무장 상수
│   │   ├── pins.h                                  # 물리 핀맵(017/020/022, P0.13) 및 LED/센서 옵션
│   │   ├── crypto_hmac.h                           # SHA-256 / HMAC-SHA256 헤더
│   │   ├── key_controller.h                        # 키 전원·버튼·매크로·전압 제어 헤더
│   │   └── secrets.example.h                       # 32바이트 PSK 예시 파일 (secrets.h로 복사)
│   └── src/
│       ├── main.cpp                                # BLE GATT 서버, Config Flash 저장, 발렛, 안전 무장, 시리얼 CLI
│       ├── crypto_hmac.cpp                         # 외부 의존성 없는 SHA-256 / HMAC-SHA256 구현
│       └── key_controller.cpp                      # 하드웨어 제어 및 상태 머신 구현
└── android/                                        # Android (Kotlin + Jetpack Compose + Material3)
    ├── settings.gradle.kts
    ├── build.gradle.kts
    ├── gradle.properties
    ├── gradlew / gradlew.bat
    └── app/
        ├── build.gradle.kts
        └── src/main/
            ├── AndroidManifest.xml
            ├── res/
            │   ├── drawable/
            │   │   ├── ic_launcher_background.xml  # 어댑티브 런처 다크 배경 (#0D1015)
            │   │   ├── ic_launcher_monochrome.xml  # Android 13+/One UI 단색 테마 SUV 아이콘
            │   │   └── ic_stat_car.xml             # 상태표시줄 SUV 정면 실루엣 아이콘
            │   ├── drawable-nodpi/
            │   │   ├── ic_launcher_foreground_img.png # 셀토스 정면 LED 런처 전경
            │   │   └── seltos_hero.png             # 공용 스튜디오 히어로 (무지 번호판)
            │   └── mipmap-anydpi-v26/              # ic_launcher / ic_launcher_round
            └── java/com/carnokey/app/
                ├── protocol/CarNokeyProtocol.kt    # UUID(0001~0005, 중계 1001), 패킷 인코딩/디코딩, HMAC 서명·검증
                ├── ble/CarBleManager.kt            # BALANCED+15초 부스트 스캔, 선예열·2연타 열림, 모션/알람 스캔 복구
                ├── ble/WatchRelayServer.kt         # 차량 연결 중에만 켜지는 스마트워치용 암호화 BLE GATT 중계 서버
                ├── service/AutoKeyForegroundService.kt # 백그라운드 BLE 유지, 워치 중계 연동 및 간결한 알림
                └── ui/
                    ├── CarIcons.kt                 # 24dp 통일 커스텀 라인 아이콘
                    └── MainActivity.kt             # 다크 스튜디오 UI, Hold-to-Start, 설정 바텀시트
└── zepp-watch/                                     # Amazfit Bip 6 (Zepp OS 3.0+) 듀얼 모드 워치 미니앱
    ├── app.json / app.js                           # Bip 6 (390×450) 타깃 설정 및 앱 엔트리
    ├── page/index.js                               # 다크 스튜디오 터치 UI (열림·잠금·2단계 안전 원격시동)
    ├── utils/
    │   ├── car_ble.js                              # 폰 경유(7a9c1001) / 차량 직접(7a9c0001) 자동 감지·콜드 예열 제어
    │   ├── crypto_hmac.js                          # 외부 의존성 없는 순수 JS SHA-256 / HMAC-SHA256
    │   └── secrets.example.js                      # 32바이트 PSK 예시 (scripts/sync_psk.ps1로 secrets.js 생성)
    └── scripts/
        ├── sync_psk.ps1                            # android/local.properties PSK 자동 동기화 스크립트
        └── verify_crypto.mjs                       # Node crypto 대비 500회 패킷 서명 교차 검증 테스트
```

---

## 빠른 시작 가이드 (Windows PowerShell)

### 1단계: 공통 비밀키(PSK) 32바이트 생성

펌웨어와 안드로이드 앱이 동일한 32바이트 PSK를 공유해야 합니다.

```powershell
$bytes = New-Object byte[] 32
[System.Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($bytes)
# 펌웨어(C 배열) 형식 출력
"C: " + (($bytes | ForEach-Object { "0x{0:X2}" -f $_ }) -join ", ")
# 안드로이드(HEX 문자열) 형식 출력
"HEX: " + (($bytes | ForEach-Object { "{0:x2}" -f $_ }) -join "")
```

1. `firmware\include\secrets.example.h`를 `firmware\include\secrets.h`로 복사하고 위 C 배열 값을 넣습니다.
   ```powershell
   Copy-Item .\firmware\include\secrets.example.h .\firmware\include\secrets.h
   ```
2. `android\local.properties` 파일에 아래 두 줄을 설정합니다. *(파일은 `.gitignore`에 등록되어 있습니다.)*
   ```properties
   sdk.dir=C\:\\Users\\<사용자>\\AppData\\Local\\Android\\Sdk
   carnokey.pskHex=여기에_위에서_출력된_64자리_HEX_문자열
   ```

### 2단계: 펌웨어 빌드 및 업로드

```powershell
Set-Location .\firmware
pio run
pio run -t upload
pio device monitor -b 115200
```

시리얼 테스트 명령어: `help`, `status`, `cfg`, `bat`, `pwr on`, `pwr off`, `unlock`, `lock`, `start`, `auto on`, `auto off`

### 3단계: 안드로이드 앱 빌드 및 설치

```powershell
Set-Location .\android
.\gradlew.bat assembleDebug
adb install -r .\app\build\outputs\apk\debug\app-debug.apk
```

---

## 다른 차량에 적용하기 (타 차종 이식 가이드)

핵심 회로(`SuperMini nRF52840 + TLP222A × 3 + 220Ω × 3`), BLE 보안 프로토콜, 안드로이드 앱은 범용 구조이므로 다른 차량에도 그대로 응용할 수 있습니다.

1. **호환 조건 확인**
   - `3V` 코인전지(`CR2032`, `CR2450` 등)를 사용하고, 버튼을 눌렀을 때 신호선이 **`GND(-)`로 떨어지는(Active-Low)** 스마트키라면 현대·기아·제네시스 및 대다수 차량에 적용 가능합니다.
2. **스마트키 5포인트 찾기 (건전지 제거 후 멀티미터 도통 모드)**
   - **`+` (빨강):** 코인전지 `(+)` 클립과 `0Ω`으로 도통되는 패턴/다리
   - **`-` (검정):** 코인전지 `(-)` 중앙 판과 `0Ω`으로 도통되는 공통 GND 패드 *(※ `NRESET` 등 테스트/리셋 패드 주의)*
   - **`LOCK / UNLOCK / IGN` (흰색/노랑/주황):** 각 택트 스위치 다리 중 평소에는 `GND`와 끊어져 있다가 **버튼을 누를 때만 `GND`와 도통**되는 신호 다리 3곳
3. **펌웨어 확인·수정**
   - **전원 스위치 극성 (`firmware/include/pins.h`):** 보드 클론 리비전에 따라 `EXT_VCC (P0.13)` 극성이 다를 수 있습니다. 앱의 **`설정 → 장치 진단 → 전원 ON / OFF`**를 눌러 **`전원 ON`일 때만 리모컨 물리 버튼이 작동**하는지 확인하세요. 반대면 `KEY_PWR_ACTIVE_HIGH`를 `0`으로 바꿉니다.
   - **콜드 부팅 전원 안정화 시간 (`firmware/include/config.h`):** 스마트키 전원을 `0V`로 완전히 껐다 켤 때 부팅 직후 버튼 신호가 씹히지 않도록 `MS_PWR_STABILIZE` / `MS_REMOTE_PWR_WAIT`가 **`900ms`(0.9초)**로 설정되어 있습니다(앱에서도 전원 OFF 상태일 때 `0.9초` 선예열 후 명령 전송). 너무 짧게(`300ms` 이하) 줄이면 첫 열림 RF 송신이 누락될 수 있습니다.
   - **원격시동 매크로 (`firmware/include/config.h`, `firmware/src/key_controller.cpp`):** 차종별로 원격시동 버튼 순서나 홀드 시간이 다르면 `MS_REMOTE_*` 상수와 `CMD_REMOTE_START` 시퀀스를 본인 차량 규격에 맞게 수정합니다.
4. **차량 상시전원 연결**
   - 실내 퓨즈박스에서 시동 OFF 상태에도 12V가 나오는 **`예비전원(B+)`**(1순위) 또는 **`도어잠금`**(2순위) 슬롯에 연결합니다. *(※ `ACC`, `IG1/IG2`, `에어백`, `제동스위치`, `통합제어기/모듈` 금지)*
   - 퓨즈를 뽑고 멀티미터로 찍어 **`0V`가 나오는 부하 쪽(OUT)** 다리에 연결하면 차량 퓨즈 보호를 정상적으로 받을 수 있습니다.
   - `SuperMini nRF52840` 저가형 클론은 USB-C CC 핀 `5.1kΩ` 저항이 생략된 경우가 많아 `C-to-C` 케이블로 켜지지 않을 수 있으므로 **`USB-A to C` 케이블 + USB-A 5V 컨버터** 조합을 권장합니다.
5. **앱 내 차량 커스터마이징 (선택)**
   - `android/app/src/main/java/com/carnokey/app/ui/MainActivity.kt`의 차량명(`Seltos`)과 `android/app/src/main/res/drawable-nodpi/seltos_hero.png`를 본인 차량 이미지로 교체합니다.
   - 실제 번호판 등이 포함된 개인화 이미지는 **`android/app/src/debug/res/drawable-nodpi/seltos_hero.png`**에 두면 디버그 빌드에 자동 오버라이드되면서 `.gitignore`로 공개 저장소 노출을 막을 수 있습니다.

---

## 제작 · 검증 진행 현황

- [x] `SuperMini nRF52840` 펌웨어 빌드·업로드 (`TX +8dBm`, 상태 LED OFF, 파란 충전 LED 제거)
- [x] `TLP222A × 3` + `220Ω × 3` + `JST 1.25mm 5P` 만능기판 결선 및 멀티미터 테스트 통과
- [x] 구형 시거잭 12V→5V 전원부 + 인라인 퓨즈 + 접지 마감 및 캡톤·흡음테이프 패키징
- [x] 셀토스 스마트키 5포인트 납땜 및 실차 열림·잠금·원격시동 성공
- [x] `P0.13` 전원 ON/OFF 극성 검증 완료 (`장치 진단 → 전원 ON` 시 리모컨 물리 버튼 작동 확인)
- [x] `0005 Config GATT` 가변 길이 수정 + Flash 영구 저장 + 발렛 유지 타이머 + 자동 열림 안전 무장(`armed`) 구현·플래시·BLE 실연결 검증
- [x] 안드로이드 앱 스노우 화이트 펄 다크 UI 전면 리디자인, 정면 셀토스 Adaptive/단색 테마 아이콘, 상태표시줄 SUV 아이콘, 간결한 알림(`Seltos / 키 켜짐`)
- [x] 백그라운드 `SCAN_MODE_BALANCED`(원거리 오연결 필터 + 4분 주기 갱신) + 앱 열기/탭 시 15초 `LOW_LATENCY` 부스트 자동 복귀 최적화 및 무선 디버깅 설치 완료
- [x] 퓨즈박스 상시전원(`예비전원(B+)` / `도어잠금`) 실차 장착 및 접근 선예열·자동 열림/잠금 실차 검증 완료
- [x] `Amazfit Bip 6` (Zepp OS) 듀얼 모드(휴대폰 경유 중계 + 폰 방전 시 차량 직접 연결) 워치 디지털키 및 휴대폰 암호화 BLE 중계 서버 구현 완료

---

## 필수 안전 주의사항

> [!CAUTION]
> 1. **퓨즈박스 안전 슬롯 결선 및 낙하 방지 고정:** `에어백`·`제동스위치`·`통합제어기` 등 주행 안전 슬롯을 피하고 `예비전원(B+)` 또는 `도어잠금`의 부하(OUT) 측에 인라인 퓨즈를 거쳐 연결하세요. 주행 중 페달 공간으로 떨어지지 않도록 반드시 케이블 타이 등으로 단단히 고정해야 합니다.
> 2. **차량 내부 리튬 배터리 추가 장착 금지:** 본 프로젝트는 여름철 실내 고온(70~80℃) 화재·팽창 위험을 원천 차단하기 위해 **배터리 없는 12V→5V 상시전원 직결 구조**로 설계되었습니다. 보드의 `B+/B-` 단자에 리튬이온(18650)·리포(LiPo) 배터리를 임의로 달아 차 안에 방치하지 마세요.
> 3. **스마트키 `NRESET` 패드 혼동 금지:** 앞면 QR 왼쪽 흰 원 패드는 `-TERMINAL`이 아닙니다. 반드시 CR2032 `(-)` 판과 `0Ω`으로 도통되는 공통 GND 패드에 납땜하세요.
> 4. **스마트폰 방전·분실 대비:** 스마트폰 완전 방전 시에도 `Amazfit Bip 6` 워치 앱의 차량 직접 연결 모드로 개문할 수 있으나, 모든 기기 방전이나 분실에 대비해 비상 물리키(열쇠 날) 보관 또는 긴급출동 개문 수단도 함께 염두에 두세요.
> 5. **도난 및 보험 리스크 인지:** 스마트키 기판이 차량 내부에 물리적으로 은닉되어 있으므로 은닉 위치 및 보험 약관상 책임을 충분히 인지하고 사용하세요.
