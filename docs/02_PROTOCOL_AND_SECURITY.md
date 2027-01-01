# 02. BLE GATT 프로토콜, 보안 및 상태 머신 설계

이 문서의 UUID, 명령 코드, 패킷 길이, 암호화 방식은 **`firmware/include/config.h`** 및 **`android/.../CarNokeyProtocol.kt`**와 **100% 동일**해야 합니다.

---

## 1. BLE GATT 서비스 및 캐릭터리스틱 규격

- **디바이스 이름 (Advertising):** `CarNokey-Seltos`
- **Service UUID:** `7a9c0001-4e3b-4c9a-9f12-8b7d6e5a4c00`

| 이름 | UUID | 속성 | 길이 | 설명 |
| :--- | :--- | :---: | :---: | :--- |
| **Challenge** | `7a9c0002-4e3b-4c9a-9f12-8b7d6e5a4c00` | Read / Notify | **20 Bytes** | 연결 시 및 매 명령 완료 후 갱신되는 일회용 난수 + 다음 카운터 |
| **Command** | `7a9c0003-4e3b-4c9a-9f12-8b7d6e5a4c00` | Write | **21 Bytes** | HMAC-SHA256 서명이 포함된 제어 명령 |
| **Status** | `7a9c0004-4e3b-4c9a-9f12-8b7d6e5a4c00` | Read / Notify | **8 Bytes** | 현재 차량키 상태, 전압, RSSI, 직전 명령 결과 |
| **Config** | `7a9c0005-4e3b-4c9a-9f12-8b7d6e5a4c00` | Read / Notify / Write | **4B / 24B** | 오토 폰키·RSSI 거리 임계값(Flash 영구 저장)·발렛 타이머 |

### Config 패킷 (Read/Notify 4B, Write 24B)
- **Read / Notify (4 Bytes):** `auto_enabled(1B) | unlock_rssi_i8(1B) | lock_rssi_i8(1B) | valet_min_rem(1B)`
- **Write (24 Bytes):** `auto_enabled(1B) | unlock_rssi_i8(1B) | lock_rssi_i8(1B) | valet_min(1B) | counter_le(4B) | hmac_trunc(16B)`
  - `valet_min`: `0`=해제, `1~60`=N분 유지 시작, `0xFF`=기존 발렛 유지하고 RSSI/오토만 저장
  - HMAC 입력(25B): `nonce(16B) || 0x08(1B) || byte[0..3](4B) || counter_le(4B)`

---

## 2. 바이너리 패킷 구조 (모든 다중 바이트 정수: Little-Endian)

### Challenge 패킷 (20 Bytes)
```text
오프셋:   0               15  16          19
        +-------------------+---------------+
필드:    |  nonce (16 B)     | next_cnt (4B) |
        +-------------------+---------------+
```
- `nonce`: `nRF52840` 하드웨어 RNG(NRF_RNG)로 매번 생성하는 16바이트 난수
- `next_counter`: 다음에 수락할 기대 카운터 값 (`uint32` LE, 재시작 시 1부터 시작; `counter >= next_counter` 조건 검사)

### Command 패킷 (21 Bytes)
```text
오프셋:   0      1           4  5                  20
        +------+--------------+--------------------+
필드:    | cmd  | counter (4B) | hmac_trunc (16 B)  |
        +------+--------------+--------------------+
```
- `cmd`: 명령 코드 (아래 표 참조)
- `counter`: Challenge에서 받은 `next_counter` (또는 그 이상)
- `hmac_trunc`: 다음 입력으로 계산한 `HMAC-SHA256` 32바이트 중 **앞 16바이트**
  - 입력 메시지(21 Bytes): `nonce (16B) || cmd (1B) || counter_le (4B)`
  - 키(32 Bytes): 사전 공유 비밀키 `PSK_32B`

### Status 패킷 (8 Bytes)
```text
오프셋:   0       1         2         3    4         5         6            7
        +-------+---------+---------+----+---------+---------+------------+-------+
필드:    | state | key_pwr | batt_mv (2B) | rssi_i8 | lastCmd | lastResult | flags |
        +-------+---------+---------+----+---------+---------+------------+-------+
```
- `state`: `0=LOCKED_IDLE`, `1=UNLOCKED_READY`, `2=DRIVING`, `3=REMOTE_STARTING`
- `key_power`: `0=OFF`, `1=ON`
- `battery_mv`: `uint16` LE (예: `3050` = 3.05V)
- `rssi_avg`: `int8` (예: `-68` = -68dBm, 미연결/미측정 시 `-127`)
- `last_cmd`: 마지막으로 처리 시도한 `cmd`
- `last_result`: 결과 코드
- `flags`: `bit0 (0x01)` = 최근 진동 감지(`DRIVING` 보조), `bit1 (0x02)` = 저전압 경고(`<= 2600mV`)

---

## 3. 명령 코드 및 결과 코드

### 명령 코드 (`cmd`)

| 코드 | 이름 | 동작 시퀀스 |
| :---: | :--- | :--- |
| `0x01` | `CMD_UNLOCK` | (전원 꺼져있던 경우 ON → `900ms` 대기) → `UNLOCK(SW2)` `250ms` 누름 (**전원 유지**, 상태=`UNLOCKED_READY`) |
| `0x02` | `CMD_LOCK` | (전원 꺼져있던 경우 ON → `900ms` 대기) → `LOCK(SW1)` `250ms` → `300ms` → **키 전원 OFF** (상태=`LOCKED_IDLE`) |
| `0x03` | `CMD_REMOTE_START` | (전원 꺼져있던 경우 ON → `900ms` 대기) → `LOCK(SW1)` `250ms` → `1000ms` → `IGN(SW5)` `3500ms` → `500ms` → **키 전원 OFF** (상태=`LOCKED_IDLE`) |
| `0x04` | `CMD_TRUNK` | (전원 꺼져있던 경우 ON → `900ms` 대기) → `TRUNK(SW3)` `1500ms` → **원래 전원 상태 복원** |
| `0x05` | `CMD_KEY_POWER_ON` | 키 전원만 ON (시동 허용용) |
| `0x06` | `CMD_KEY_POWER_OFF` | 키 전원만 OFF |
| `0x07` | `CMD_PING` | 키 조작 없이 전압/상태/RSSI 갱신 후 `Status` Notify |

### 결과 코드 (`last_result`)

| 코드 | 이름 | 의미 |
| :---: | :--- | :--- |
| `0x00` | `OK` | 정상 실행 완료 |
| `0x01` | `AUTH_FAIL` | HMAC 불일치 또는 패킷 길이 오류 |
| `0x02` | `REPLAY` | 카운터가 `next_counter`보다 작음 (재전송 공격 차단) |
| `0x03` | `BUSY` | 이미 다른 버튼 매크로 실행 중 |
| `0x04` | `LOW_BAT` | 배터리 위험 전압(`<= 2400mV`)으로 고전류 명령 차단 |
| `0xFF` | `UNKNOWN_CMD` | 정의되지 않은 명령 코드 |

---

## 4. 챌린지-응답 보안 시퀀스

```mermaid
sequenceDiagram
    participant Phone as Android 앱
    participant Key as SuperMini nRF52840
    participant Fob as 셀토스 스마트키 PCB

    Phone->>Key: BLE 연결 (Bonding AES-128 암호화 권장)
    Key->>Key: RNG로 16B Nonce 생성
    Key-->>Phone: Challenge Notify (nonce 16B + next_cnt 4B)
    Phone->>Phone: hmac = HMAC-SHA256(PSK, nonce || cmd || cnt)[0..15]
    Phone->>Key: Command Write (cmd 1B + cnt 4B + hmac 16B)
    Key->>Key: 상수시간 HMAC 검증 + 카운터 >= next_cnt 확인
    alt 검증 성공
        Key->>Key: next_cnt = cnt + 1, 새 Nonce 생성
        Key->>Fob: 키 전원 제어 + 포토MOS 버튼 펄스 실행
        Key-->>Phone: Status Notify (OK, state, batt_mv, rssi)
        Key-->>Phone: 새 Challenge Notify (다음 명령 준비)
    else 검증 실패 / 재전송
        Key-->>Phone: Status Notify (AUTH_FAIL / REPLAY)
        Key-->>Phone: 새 Challenge Notify (nonce 갱신)
    end
```

---

## 5. 상태 머신

```mermaid
stateDiagram-v2
    [*] --> LOCKED_IDLE
    LOCKED_IDLE --> UNLOCKED_READY: CMD_UNLOCK (키 전원 ON)
    LOCKED_IDLE --> UNLOCKED_READY: 오토 열림 (RSSI >= -65dBm, 2초)
    LOCKED_IDLE --> REMOTE_STARTING: CMD_REMOTE_START
    REMOTE_STARTING --> LOCKED_IDLE: 매크로 완료 (키 전원 OFF)
    UNLOCKED_READY --> DRIVING: 진동 감지 (SW-18010P)
    DRIVING --> UNLOCKED_READY: 진동 없음 60초 경과
    UNLOCKED_READY --> LOCKED_IDLE: CMD_LOCK / 오토 잠금 (RSSI <= -85dBm, 10초)
    UNLOCKED_READY --> LOCKED_IDLE: 연결 끊김 유예 25초 초과 (진동 없을 때)
```

---

## 6. 20년식 셀토스 원격시동 매크로 타이밍

기아 순정 매뉴얼 기준: *잠금 후 4초 이내에 원격시동(HOLD) 버튼을 2초 이상 누름.*

```text
키 전원(3V)  : ____/████████████████████████████████████████████████████\____
                   |<900ms>|
SW1 (LOCK)   : ____________/███\____________________________________________
                           |250|
대기         :                 |<---- 1000ms ---->|
SW5 (IGN)    : ___________________________________/██████████████████\______
                                                  |<---- 3500ms ---->|
안정화 대기  :                                                        |500ms|
```
- 완료 후 키 전원은 다시 **OFF**로 전환되어 실내 키 미인식(도난 방지) 상태를 유지합니다.
- 이후 차주 접근 시 `CMD_UNLOCK`(키 전원 ON → `UNLOCK`)이 실행되어 문을 열어도 시동이 꺼지지 않고 그대로 유지됩니다.

---

## 7. 오토 폰키 RSSI 히스테리시스 및 안전장치

- **이동평균 필터:** 최근 5개 RSSI 샘플 평균 사용 (순간 전파 튐 방지).
- **오토 열림 조건:** `state == LOCKED_IDLE` && `rssi_avg >= -65 dBm` 상태가 **2초** 연속 유지 && 쿨다운 종료.
- **오토 잠금 조건:** `state == UNLOCKED_READY` && `rssi_avg <= -85 dBm` 상태가 **10초** 연속 유지 && 최근 진동 없음 && 쿨다운 종료.
- **연결 끊김 유예:** `UNLOCKED_READY` 상태에서 BLE가 끊겨도 지하주차장·차내 주머니 간섭을 고려해 **25초** 유예 후(재연결 및 진동이 없을 때만) 자동 잠금.
- **쿨다운:** 자동 열림/잠금 직후 **8초**간 추가 자동 동작 금지(문 앞 핑퐁 방지).

> [!TIP]
> 위 RSSI 기준값은 차량/스마트폰/센터콘솔 위치에 따라 ±10dBm 정도 차이가 납니다. 앱에 표시되는 실시간 RSSI를 보면서 차 문 앞(1~2m)과 멀어진 거리(8~12m)를 측정해 `config.h` 및 앱 설정 값을 미세 조정하세요.

---

## 8. 초기 비밀키(PSK) 생성 방법 (Windows PowerShell)

```powershell
$bytes = New-Object byte[] 32
[System.Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($bytes)
Write-Host "=== firmware/include/secrets.h 용 (C 배열) ==="
($bytes | ForEach-Object { "0x{0:X2}" -f $_ }) -join ", "
Write-Host "=== android/local.properties 용 (carnokey.pskHex) ==="
"carnokey.pskHex=" + (($bytes | ForEach-Object { "{0:x2}" -f $_ }) -join "")
```
생성된 키는 절대로 Git 저장소에 커밋하지 마세요(`.gitignore`에 이미 등록됨).
