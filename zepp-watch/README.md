# CarNokey — Amazfit Bip 6 (Zepp OS) 워치 디지털키

어메이즈핏 빕 6 (`Amazfit Bip 6`, `390×450`, Zepp OS 4.5 / 5.0)에서 동작하는 **자동 2중 모드(Dual-Mode) BLE 디지털키 미니앱**입니다.

## 동작 방식 (자동 2중 연결)

1. **폰 경유 모드 (`시계 → 휴대폰 → 차량 보드`)**
   - 휴대폰이 켜져 있고 차량과 연결되어 있을 때는 차량 보드(`CarNokey-Seltos`)가 1대 연결 제한으로 광고를 멈추는 대신, 휴대폰 `CarNokey` 앱이 시계 전용 암호화 BLE 중계 서비스(`7a9c1001-...`)를 광고합니다.
   - 시계에서 앱을 열면 휴대폰 중계 서버에 즉시 연결되어 `열림` · `잠금` · `원격시동`을 수행합니다.
   - 차량과 떨어져 있는 평소에는 휴대폰 중계 광고가 완전히 꺼져 있어 **휴대폰 추가 배터리 소모가 0%**입니다.

2. **차량 직접 모드 (`시계 → 차량 보드`)**
   - 휴대폰 배터리가 `0%` 방전되었거나 차 안/집에 폰을 두고 나왔을 때는 차량 보드(`CarNokey-Seltos`, `7a9c0001-...`)가 광고 중이므로 시계가 차 보드에 **직접 연결**합니다.
   - `0V` 완전 절전 상태에서도 시계가 자동으로 `키 전원 ON → 예열 대기 → 2연타 확인 열림` 시퀀스를 수행해 보드 펌웨어 수정 없이 확실하게 문을 엽니다.

3. **시계 배터리 소모 0%**
   - 백그라운드 스캔을 전혀 돌리지 않으며, 시계에서 앱을 열었을 때만 연결하고 화면을 닫으면(`onDestroy`) 즉시 BLE 연결을 해제합니다.

---

## 빌드 및 어메이즈핏 빕 6 시계 설치 방법

### 1. 비밀키(PSK) 동기화 (최초 1회)
`android/local.properties`에 설정된 `carnokey.pskHex`(64자리 HEX)를 읽어 로컬 전용 `utils/secrets.js`(Git 추적 제외)를 생성합니다.

```powershell
Set-Location c:\workspace\carNokey\zepp-watch
npm install
powershell -ExecutionPolicy Bypass -File .\scripts\sync_psk.ps1
npm run test:crypto
```

### 2. 시계에 QR 코드로 설치하기 (로컬 Wi-Fi 직결 · 클라우드 업로드 없음)
1. 스마트폰과 PC를 **같은 Wi-Fi**에 연결합니다.
2. 스마트폰 **Zepp 앱** 실행 → `프로필` → `설정` → `정보`에서 **Zepp 아이콘을 7번 연속 탭**하여 개발자 모드를 활성화합니다.
3. `프로필` → `내 기기(Amazfit Bip 6)` → `개발자 모드(Developer Mode)` → `미니 프로그램(Mini Program)`으로 이동합니다.
4. PC PowerShell에서 아래 명령을 실행하면 **Zepp 계정 로그인이나 외부 클라우드 업로드 없이**(PSK 유출 걱정 0%) 로컬 LAN 설치용 **QR 코드**가 터미널에 출력됩니다.

```powershell
Set-Location c:\workspace\carNokey\zepp-watch
npm run preview
```

5. 스마트폰 Zepp 앱 개발자 모드의 **`스캔(Scan)`** 버튼으로 터미널의 QR 코드를 찍으면 어메이즈핏 빕 6 시계에 **`셀토스 키 (Seltos Key)`** 앱이 즉시 설치됩니다. 설치가 끝나면 터미널에서 `Ctrl + C`로 로컬 서버를 닫으면 됩니다.
