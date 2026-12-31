# CarNokey — 2020 기아 셀토스 DIY BLE 디지털키

2020년식 기아 셀토스 5버튼 스마트키(`KFOB_3G V1.2`, `SP2 5B_D`, 서연전자)를 `SuperMini nRF52840` 보드와 `TLP222A` 포토MOS 릴레이로 제어하고, 안드로이드 스마트폰으로 **수동 제어 · 오토 폰키 · 원클릭 원격시동**을 수행하는 DIY 프로젝트입니다.

---

## 핵심 실전 스펙 (현재 제작 완료 기준)

| 항목 | 적용 사양 |
| :--- | :--- |
| **대상 차량/스마트키** | 2020년식 기아 셀토스 5버튼 (`KFOB_3G V1.2`, `SP2 5B_D`, 서연전자) |
| **스마트키 연결** | 5포인트 점납땜 + **미니 JST `1.25mm` 5P** 암·수 분리형 *(옵션: 무납땜 포고핀 지그)* |
| **메인 보드** | `TENSTAR SuperMini nRF52840` (Nice!Nano v2 호환, TX `+8dBm`, 상태·연결 LED OFF) |
| **절연 스위칭** | `TLP222A` DIP-4 포토MOS × 3 + `220Ω` 저항 × 3 (`SW1 LOCK`, `SW2 UNLOCK`, `SW5 IGN`) |
| **키 전원 제어** | 보드 내장 `EXT_VCC (P0.13)` 스위칭 (`3.3V ↔ 0V`, 부팅 직후 OFF) |
| **전원 공급** | **실전:** OBD 스위치 앞단 상시 12V + `1~2A` 퓨즈 + 구형 시거잭 5V 분해 USB<br>**대안:** AA 2구 리튬 건전지(3.0V) 무배선 구동 |
| **보안 프로토콜** | 일회용 Nonce(16B) + 단조 증가 카운터 + `HMAC-SHA256` (16바이트 절단) |
| **오토 폰키 기본값** | RSSI 5샘플 이동평균 `-65dBm` 2초 유지 시 열림 / `-85dBm` 10초 유지(끊김 25초 유예) 시 잠금 |
| **안드로이드 앱** | Kotlin + Jetpack Compose 다크 오토모티브 UI, 커스텀 어댑티브 아이콘, `Hold-to-Start`(1.2초), Foreground Service |

---

## 최종 실전 결선도

![CarNokey 최종 실전 결선도](hardware/wiring_diagram.png)

*(전선 색상: `1번 빨강 = VCC +3.3V` / `2번 검정 = 공통 GND` / `3번 흰색 = LOCK (017)` / `4번 노랑 = UNLOCK (020)` / `5번 주황 = IGN 원격시동 (022)`)*

---

## 디렉터리 구조

```text
carNokey/
├── README.md                                       # 프로젝트 개요 및 빠른 시작
├── .gitignore                                      # 비밀키(PSK), 빌드 바이너리, PCB 실물 사진 제외
├── docs/
│   ├── 01_BOM_AND_HARDWARE.md                      # 부품 리스트, PCB 분석, 전원/회로 설계
│   └── 02_PROTOCOL_AND_SECURITY.md                 # BLE GATT 규격, 보안 시퀀스, 상태 머신, 타이밍 차트
├── hardware/
│   ├── README.md                                   # 클립 검증 및 포고핀 3D 지그 제작 가이드
│   ├── seltos_jig_template.scad                    # OpenSCAD 파라메트릭 지그 템플릿
│   └── wiring_diagram.png                          # 최종 실전 5색 결선도
├── firmware/                                       # SuperMini nRF52840 (PlatformIO / Arduino nRF52)
│   ├── platformio.ini
│   ├── include/
│   │   ├── config.h                                # UUID, 명령/상태 코드, 타이밍·임계값 상수
│   │   ├── pins.h                                  # 물리 핀맵(017/020/022, P0.13) 및 LED/센서 옵션
│   │   ├── crypto_hmac.h                           # SHA-256 / HMAC-SHA256 헤더
│   │   ├── key_controller.h                        # 키 전원·버튼·매크로·전압 제어 헤더
│   │   └── secrets.example.h                       # 32바이트 PSK 예시 파일 (secrets.h로 복사)
│   └── src/
│       ├── main.cpp                                # BLE GATT 서버, 인증, 오토 폰키, 시리얼 CLI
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
            ├── res/                                # 어댑티브 런처 아이콘 & 알림 키 아이콘
            └── java/com/carnokey/app/
                ├── protocol/CarNokeyProtocol.kt    # UUID, 패킷 인코딩/디코딩, HMAC 서명
                ├── ble/CarBleManager.kt            # 스캔, 연결, 인증 명령 큐, RSSI 모니터링
                ├── service/AutoKeyForegroundService.kt # 백그라운드 BLE 유지 및 상태 알림
                └── ui/
                    ├── CarIcons.kt                 # 24dp 통일 커스텀 라인 아이콘
                    ├── SeltosHeroStage.kt          # 셀토스 탑뷰 SUV 실루엣 + 3열 텔레메트리
                    └── MainActivity.kt             # 다크 오토모티브 UI & Hold-to-Start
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

시리얼 테스트 명령어: `help`, `status`, `bat`, `pwr on`, `pwr off`, `unlock`, `lock`, `start`

### 3단계: 안드로이드 앱 빌드 및 설치

```powershell
Set-Location .\android
.\gradlew.bat assembleDebug
adb install -r .\app\build\outputs\apk\debug\app-debug.apk
```

---

## 제작 · 검증 진행 현황

- [x] `SuperMini nRF52840` 펌웨어 빌드·업로드 (`TX +8dBm`, `LED OFF`)
- [x] `TLP222A × 3` + `220Ω × 3` + `JST 1.25mm 5P` 만능기판 결선 및 멀티미터 테스트 통과
- [x] 구형 시거잭 12V→5V 전원부 + 퓨즈 + 접지 마감
- [x] 안드로이드 앱 빌드 및 BLE 자동 연결 확인 (다크 오토모티브 UI 1차 리디자인 완료)
- [ ] 셀토스 스마트키 5포인트 납땜 (`+TERMINAL`, 중앙 바닥 `-`, `SW1`, `SW2`, `SW5`)
- [ ] 보조배터리 실차 3분 테스트 (잠금/열림/시동/원격시동 유지/4층 수신)
- [ ] 최종 UI 리디자인 (셀토스 스튜디오 렌더, 설정 바텀시트 분리)

---

## 필수 안전 주의사항

> [!CAUTION]
> 1. **리튬이온 / 리포(LiPo) 배터리 차량 내부 보관 금지:** 여름철 실내 온도 상승으로 화재 위험이 있습니다.
> 2. **USB-C 5V 입력 시 AA 1차 건전지 동시 연결 금지:** 충전 역류 위험이 있습니다.
> 3. **스마트키 `NRESET` 패드 혼동 금지:** 앞면 QR 왼쪽 흰 원 패드는 `-TERMINAL`이 아닙니다. 반드시 CR2032를 제거한 중앙 바닥 금속 판(`-`)에 납땜하세요.
> 4. **비상 물리키(블레이드 키) 상시 휴대:** 스마트폰 방전·분실 및 장치 이상 시 대비용입니다.
> 5. **도난 및 보험 리스크 인지:** 스마트키 기판이 차량 내부에 물리적으로 은닉되어 있으므로 은닉 위치 및 보험 약관상 책임을 충분히 인지하고 사용하세요.
