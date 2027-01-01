/**
 * CarNokey Zepp OS 듀얼 모드 BLE 클라이언트 (Amazfit Bip 6)
 *
 * 1) RELAY (폰 경유 모드):
 *    - 휴대폰이 켜져 있고 차량 보드와 연결된 동안 휴대폰이 광고하는 7a9c1001-... (또는 0xC9A1 "CNK1")에 연결
 *    - Challenge + HMAC-SHA256 인증 후 명령 중계 (폰이 예열 및 2연타 열림 대행)
 * 2) DIRECT (차량 직접 모드):
 *    - 휴대폰이 0% 방전되었거나 집에 두고 왔을 때 차량 보드(CarNokey-Seltos, 7a9c0001-...)에 직접 연결
 *    - 0V 콜드 상태 열림 요청 시 KEY_POWER_ON -> 650ms 예열 -> 1차 UNLOCK -> 450ms -> 2차 확인 UNLOCK 자동 수행
 * 3) 백그라운드 배터리 소모 0%:
 *    - 워치 앱을 열었을 때만 스캔·연결하고, 앱을 닫거나 45초 무조작 시 즉시 연결 해제
 */

import {
  mstStartScan,
  mstStopScan,
  mstConnect,
  mstDisconnect,
  mstBuildProfile,
  mstGetProfileInstance,
  mstPrepare,
  mstOnPrepare,
  mstReadCharacteristic,
  mstWriteCharacteristic,
  mstWriteDescriptor,
  mstOnCharaValueArrived,
  mstOnCharaNotification,
  mstOnCharaWriteComplete,
  mstDestroyProfileInstance,
  mstOffAllCb
} from '@zos/ble'

import {
  hexToBytes,
  parseChallenge,
  parseStatus,
  buildSignedCommand,
  CarCmd,
  CarStateCode,
  CmdResultCode
} from './crypto_hmac'
import { CARNOKEY_PSK_HEX } from './secrets'

export const LinkMode = {
  NONE: 'NONE',
  RELAY: 'RELAY',
  DIRECT: 'DIRECT'
}

export const ConnPhase = {
  IDLE: 'IDLE',
  SCANNING: 'SCANNING',
  CONNECTING: 'CONNECTING',
  READY: 'READY',
  ERROR: 'ERROR'
}

const DIRECT_SERVICE_UUID = '7a9c0001-4e3b-4c9a-9f12-8b7d6e5a4c00'
const RELAY_SERVICE_UUID = '7a9c1001-4e3b-4c9a-9f12-8b7d6e5a4c00'
const CHALLENGE_UUID = '7a9c0002-4e3b-4c9a-9f12-8b7d6e5a4c00'
const COMMAND_UUID = '7a9c0003-4e3b-4c9a-9f12-8b7d6e5a4c00'
const STATUS_UUID = '7a9c0004-4e3b-4c9a-9f12-8b7d6e5a4c00'
const CCCD_UUID = '00002902-0000-1000-8000-00805f9b34fb'
const PROFILE_NAME = 'CARNOKEY_WATCH'

const SCAN_TIMEOUT_MS = 12000
const IDLE_DISCONNECT_MS = 45000

function normalizeUuid(u) {
  return String(u || '').toLowerCase().replace(/[^0-9a-f]/g, '')
}

function detectTargetMode(scanResult) {
  if (!scanResult) return LinkMode.NONE

  const name = String(scanResult.dev_name || '').toLowerCase()
  if (name.indexOf('carnokey') !== -1) {
    return LinkMode.DIRECT
  }

  const uuids = Array.isArray(scanResult.service_uuid_array)
    ? scanResult.service_uuid_array
    : []
  for (let i = 0; i < uuids.length; i++) {
    const clean = normalizeUuid(uuids[i])
    // 정방향 또는 리틀엔디언 역순 바이트 표기 모두 대응
    if (clean.indexOf('7a9c1001') !== -1 || clean.indexOf('01109c7a') !== -1) {
      return LinkMode.RELAY
    }
    if (clean.indexOf('7a9c0001') !== -1 || clean.indexOf('01009c7a') !== -1) {
      return LinkMode.DIRECT
    }
  }

  const sdata = Array.isArray(scanResult.service_data_array)
    ? scanResult.service_data_array
    : []
  for (let i = 0; i < sdata.length; i++) {
    const item = sdata[i]
    if (!item) continue
    const su = normalizeUuid(item.uuid)
    if (su.indexOf('c9a1') !== -1 || su.indexOf('a1c9') !== -1) {
      return LinkMode.RELAY
    }
    if (item.service_data && item.service_data.byteLength >= 4) {
      const b = new Uint8Array(item.service_data)
      if (b[0] === 0x43 && b[1] === 0x4e && b[2] === 0x4b && b[3] === 0x31) {
        return LinkMode.RELAY
      }
    }
  }

  return LinkMode.NONE
}

function resultLabel(code) {
  switch (code) {
    case CmdResultCode.OK:
      return '완료'
    case CmdResultCode.AUTH_FAIL:
      return '인증 실패 (PSK 확인)'
    case CmdResultCode.REPLAY:
      return '카운터 재동기화 필요'
    case CmdResultCode.BUSY:
      return '키 동작 중'
    case CmdResultCode.LOW_BAT:
      return '전압 낮음'
    default:
      return '응답 코드 ' + code
  }
}

export class CarWatchBleController {
  constructor(onStateChange, onFeedback) {
    this.onStateChange = onStateChange || (() => {})
    this.onFeedback = onFeedback || (() => {})
    this.psk = hexToBytes(CARNOKEY_PSK_HEX)

    this.phase = ConnPhase.IDLE
    this.mode = LinkMode.NONE
    this.rssi = null
    this.connectId = null
    this.profilePtr = null
    this.remoteAddr = null

    this.challenge = null
    this.challengeFresh = false
    this.carStatus = null
    this.statusNote = '차량 또는 휴대폰 검색 준비'
    this.busyCommand = false

    this.scanTimer = null
    this.idleTimer = null
    this.challengeWaiters = []
    this.pendingTimers = []
    this.destroyed = false
  }

  _schedule(fn, delayMs) {
    const id = setTimeout(() => {
      const idx = this.pendingTimers.indexOf(id)
      if (idx !== -1) this.pendingTimers.splice(idx, 1)
      if (!this.destroyed) fn()
    }, delayMs)
    this.pendingTimers.push(id)
    return id
  }

  _clearPendingTimers() {
    for (let i = 0; i < this.pendingTimers.length; i++) {
      clearTimeout(this.pendingTimers[i])
    }
    this.pendingTimers = []
  }

  _touchIdleWatchdog() {
    if (this.idleTimer) {
      clearTimeout(this.idleTimer)
      this.idleTimer = null
    }
    if (this.destroyed) return
    this.idleTimer = setTimeout(() => {
      if (!this.destroyed && this.phase === ConnPhase.READY && !this.busyCommand) {
        this._disconnectCurrent('절전 자동 해제 (탭하여 재연결)')
      }
    }, IDLE_DISCONNECT_MS)
  }

  _emit() {
    if (this.destroyed) return
    this.onStateChange({
      phase: this.phase,
      mode: this.mode,
      rssi: this.rssi,
      carStatus: this.carStatus,
      challengeReady: Boolean(this.challenge && this.challengeFresh),
      busy: this.busyCommand,
      note: this.statusNote
    })
  }

  start() {
    if (this.destroyed) return
    this._disconnectCurrent(null, true)
    this._registerCallbacks()
    this._beginScan()
  }

  reconnect() {
    if (this.destroyed) return
    this.busyCommand = false
    this.start()
  }

  destroy() {
    this.destroyed = true
    if (this.scanTimer) {
      clearTimeout(this.scanTimer)
      this.scanTimer = null
    }
    if (this.idleTimer) {
      clearTimeout(this.idleTimer)
      this.idleTimer = null
    }
    this._clearPendingTimers()
    this._resolveChallengeWaiters(null)
    this._teardownBle()
  }

  _teardownBle() {
    try {
      mstStopScan()
    } catch (_) {}
    if (this.profilePtr !== null) {
      try {
        mstDestroyProfileInstance(this.profilePtr)
      } catch (_) {}
      this.profilePtr = null
    }
    if (this.connectId !== null) {
      try {
        mstDisconnect(this.connectId)
      } catch (_) {}
      this.connectId = null
    }
    try {
      mstOffAllCb()
    } catch (_) {}
  }

  _disconnectCurrent(reasonNote, silent) {
    if (this.scanTimer) {
      clearTimeout(this.scanTimer)
      this.scanTimer = null
    }
    this._clearPendingTimers()
    this._resolveChallengeWaiters(null)
    this._teardownBle()

    this.mode = LinkMode.NONE
    this.challenge = null
    this.challengeFresh = false
    this.busyCommand = false
    this.phase = ConnPhase.IDLE
    if (reasonNote) {
      this.statusNote = reasonNote
    }
    if (!silent) {
      this._emit()
    }
  }

  _registerCallbacks() {
    try {
      mstOffAllCb()
    } catch (_) {}

    mstOnPrepare((profile, status) => {
      if (this.destroyed) return
      this.profilePtr = profile
      if (status !== 0) {
        this.phase = ConnPhase.ERROR
        this.statusNote = 'GATT 프로필 준비 실패 (' + status + ')'
        this._emit()
        return
      }

      this.phase = ConnPhase.READY
      this.statusNote = this.mode === LinkMode.RELAY
        ? '휴대폰 중계 암호화 동기화 중...'
        : '차량 보드 암호화 동기화 중...'
      this._touchIdleWatchdog()
      this._emit()

      // CCCD Notify 구독 시도 후 순차 Read로 초기 Challenge 및 Status 확보
      const cccdEnable = new Uint8Array([0x01, 0x00]).buffer
      this._schedule(() => {
        if (this.profilePtr === null) return
        try {
          mstWriteDescriptor(this.profilePtr, CHALLENGE_UUID, CCCD_UUID, cccdEnable, 2)
        } catch (_) {}
      }, 60)

      this._schedule(() => {
        if (this.profilePtr === null) return
        try {
          mstWriteDescriptor(this.profilePtr, STATUS_UUID, CCCD_UUID, cccdEnable, 2)
        } catch (_) {}
      }, 160)

      this._schedule(() => {
        this._requestReadChallenge()
      }, 260)

      this._schedule(() => {
        this._requestReadStatus()
      }, 420)
    })

    const handleIncomingBytes = (uuid, arrayBuf, byteLen) => {
      if (this.destroyed || !arrayBuf) return
      const cleanUuid = normalizeUuid(uuid)
      const view = typeof byteLen === 'number' && byteLen > 0 && byteLen <= arrayBuf.byteLength
        ? new Uint8Array(arrayBuf, 0, byteLen)
        : new Uint8Array(arrayBuf)

      if (cleanUuid.indexOf('7a9c0002') !== -1) {
        const ch = parseChallenge(view)
        if (ch) {
          this.challenge = ch
          this.challengeFresh = true
          if (!this.busyCommand) {
            this.statusNote = this.mode === LinkMode.RELAY
              ? '휴대폰 경유 · 즉시 제어 준비됨'
              : '차량 직접 연결 · 비상 키 준비됨'
          }
          this._resolveChallengeWaiters(ch)
          this._emit()
        }
      } else if (cleanUuid.indexOf('7a9c0004') !== -1) {
        const st = parseStatus(view)
        if (st) {
          this.carStatus = st
          if (!this.busyCommand && st.lastCmd !== 0) {
            if (st.lastResult !== CmdResultCode.OK) {
              this.statusNote = resultLabel(st.lastResult)
            }
          }
          this._emit()
        }
      }
    }

    mstOnCharaValueArrived((_profile, uuid, data, status) => {
      if (status === 0 && data) {
        handleIncomingBytes(uuid, data, data.byteLength)
      }
    })

    mstOnCharaNotification((_profile, uuid, data, length) => {
      if (data) {
        handleIncomingBytes(uuid, data, length)
      }
    })

    mstOnCharaWriteComplete((_profile, _uuid, _status) => {
      // Write 완료 이후 능동 폴링 타이머가 후속 Challenge / Status를 회수함
    })
  }

  _beginScan() {
    this.phase = ConnPhase.SCANNING
    this.mode = LinkMode.NONE
    this.statusNote = '휴대폰 중계 / 차량 보드 검색 중...'
    this._emit()

    let lockedTarget = false

    const started = mstStartScan((result) => {
      if (this.destroyed || lockedTarget) return
      const detectedMode = detectTargetMode(result)
      if (detectedMode === LinkMode.NONE) return

      lockedTarget = true
      if (this.scanTimer) {
        clearTimeout(this.scanTimer)
        this.scanTimer = null
      }
      try {
        mstStopScan()
      } catch (_) {}

      const addrCopy = new Uint8Array(result.dev_addr).slice().buffer
      this.remoteAddr = addrCopy
      this.rssi = typeof result.rssi === 'number' ? result.rssi : null
      this.mode = detectedMode
      this.phase = ConnPhase.CONNECTING
      this.statusNote = detectedMode === LinkMode.RELAY
        ? '휴대폰 중계 서버 연결 중...'
        : '차량 보드 직접 연결 중...'
      this._emit()

      this._schedule(() => {
        this._connectToTarget(addrCopy, detectedMode)
      }, 60)
    })

    if (!started) {
      this.phase = ConnPhase.ERROR
      this.statusNote = '블루투스 스캔 시작 실패 (탭하여 재시도)'
      this._emit()
      return
    }

    this.scanTimer = setTimeout(() => {
      this.scanTimer = null
      if (this.destroyed || this.phase !== ConnPhase.SCANNING) return
      try {
        mstStopScan()
      } catch (_) {}
      this.phase = ConnPhase.IDLE
      this.statusNote = '주변에 차량/폰 없음 (탭하여 재검색)'
      this._emit()
    }, SCAN_TIMEOUT_MS)
  }

  _connectToTarget(addrBuffer, targetMode) {
    if (this.destroyed) return
    const ok = mstConnect(addrBuffer, (res) => {
      if (this.destroyed || !res) return
      if (res.connected === 0) {
        this.connectId = res.connect_id
        this._buildAndPrepareProfile(res.connect_id, addrBuffer, targetMode)
      } else if (res.connected === 1) {
        this.connectId = null
        this.profilePtr = null
        this.phase = ConnPhase.ERROR
        this.statusNote = '연결 실패 (상단 탭하여 재시도)'
        this._emit()
      } else if (res.connected === 2) {
        this.connectId = null
        this.profilePtr = null
        this.challenge = null
        this.challengeFresh = false
        this.busyCommand = false
        this.phase = ConnPhase.IDLE
        this.statusNote = '연결 해제됨 (상단 탭하여 재연결)'
        this._emit()
      }
    })

    if (!ok) {
      this.phase = ConnPhase.ERROR
      this.statusNote = 'BLE 연결 요청 실패 (탭하여 재시도)'
      this._emit()
    }
  }

  _buildAndPrepareProfile(connectId, addrBuffer, targetMode) {
    const serviceUuid = targetMode === LinkMode.RELAY
      ? RELAY_SERVICE_UUID
      : DIRECT_SERVICE_UUID

    const profileObj = {
      pair: false,
      id: connectId,
      profile: PROFILE_NAME,
      dev: addrBuffer,
      len: 1,
      list: [
        {
          len: 1,
          list: [
            {
              uuid: serviceUuid,
              permission: 0,
              len1: 3,
              list: [
                {
                  uuid: CHALLENGE_UUID,
                  permission: 0,
                  len: 1,
                  list: [{ uuid: CCCD_UUID, permission: 0 }]
                },
                {
                  uuid: COMMAND_UUID,
                  permission: 0,
                  len: 0,
                  list: []
                },
                {
                  uuid: STATUS_UUID,
                  permission: 0,
                  len: 1,
                  list: [{ uuid: CCCD_UUID, permission: 0 }]
                }
              ]
            }
          ]
        }
      ]
    }

    const built = mstBuildProfile(profileObj)
    const ptr = typeof built === 'number'
      ? built
      : mstGetProfileInstance(PROFILE_NAME, connectId)

    if (typeof ptr === 'number') {
      this.profilePtr = ptr
      mstPrepare(ptr)
    } else if (!built) {
      this.phase = ConnPhase.ERROR
      this.statusNote = '프로필 구성 실패 (탭하여 재시도)'
      this._emit()
    }
  }

  _requestReadChallenge() {
    if (this.destroyed || this.profilePtr === null) return
    try {
      mstReadCharacteristic(this.profilePtr, CHALLENGE_UUID)
    } catch (_) {}
  }

  _requestReadStatus() {
    if (this.destroyed || this.profilePtr === null) return
    try {
      mstReadCharacteristic(this.profilePtr, STATUS_UUID)
    } catch (_) {}
  }

  _resolveChallengeWaiters(ch) {
    const list = this.challengeWaiters.slice()
    this.challengeWaiters = []
    for (let i = 0; i < list.length; i++) {
      list[i](ch)
    }
  }

  _ensureFreshChallenge(timeoutMs = 1400) {
    if (this.challenge && this.challengeFresh) {
      return Promise.resolve(this.challenge)
    }
    return new Promise((resolve) => {
      let done = false
      const finish = (val) => {
        if (done) return
        done = true
        resolve(val)
      }
      this.challengeWaiters.push(finish)
      this._requestReadChallenge()
      this._schedule(() => {
        if (!done) this._requestReadChallenge()
      }, 450)
      this._schedule(() => {
        finish(this.challenge && this.challengeFresh ? this.challenge : null)
      }, timeoutMs)
    })
  }

  _waitMs(ms) {
    return new Promise((resolve) => {
      this._schedule(resolve, ms)
    })
  }

  async _sendSignedSingle(cmdCode) {
    if (this.phase !== ConnPhase.READY || this.profilePtr === null) {
      throw new Error('먼저 차량 또는 폰에 연결해주세요')
    }
    const ch = await this._ensureFreshChallenge(1500)
    if (!ch) {
      throw new Error('보안 챌린지 수신 대기 시간 초과')
    }

    const packet = buildSignedCommand(this.psk, ch.nonce, cmdCode, ch.nextCounter)
    this.challengeFresh = false
    const rawBuf = packet.buffer.slice(packet.byteOffset, packet.byteOffset + packet.byteLength)
    mstWriteCharacteristic(this.profilePtr, COMMAND_UUID, rawBuf, rawBuf.byteLength)

    // nRF52840 SoftDevice 3번째 Notify 드롭 방어: 능동 Read 폴백으로 다음 Challenge & Status 회수
    this._schedule(() => this._requestReadChallenge(), 240)
    this._schedule(() => this._requestReadStatus(), 390)
  }

  async triggerUnlock() {
    return this._runExclusive('열림', async () => {
      if (this.mode === LinkMode.DIRECT) {
        const keyAlreadyOn = Boolean(this.carStatus && this.carStatus.keyPowerOn)
        if (!keyAlreadyOn) {
          this.statusNote = '스마트키 전원 깨우는 중...'
          this._emit()
          await this._sendSignedSingle(CarCmd.KEY_POWER_ON)
          await this._waitMs(650)
        }
        this.statusNote = '도어 열림 신호 전송 중...'
        this._emit()
        await this._sendSignedSingle(CarCmd.UNLOCK)
        if (!keyAlreadyOn) {
          await this._waitMs(450)
          await this._sendSignedSingle(CarCmd.UNLOCK)
        }
      } else {
        // 폰 경유(RELAY) 모드: 휴대폰의 CarBleManager가 예열 및 2연타 확인 열림을 모두 자동 처리
        this.statusNote = '폰 경유 열림 요청 중...'
        this._emit()
        await this._sendSignedSingle(CarCmd.UNLOCK)
      }

      if (this.carStatus) {
        this.carStatus = { ...this.carStatus, state: CarStateCode.UNLOCKED_READY, keyPowerOn: true }
      }
      this.statusNote = '도어 열림 완료'
      this.onFeedback('SUCCESS', '열림 완료')
    })
  }

  async triggerLock() {
    return this._runExclusive('잠금', async () => {
      this.statusNote = '도어 잠금 신호 전송 중...'
      this._emit()
      await this._sendSignedSingle(CarCmd.LOCK)
      if (this.carStatus) {
        this.carStatus = { ...this.carStatus, state: CarStateCode.LOCKED_IDLE, keyPowerOn: false }
      }
      this.statusNote = '도어 잠금 완료'
      this.onFeedback('SUCCESS', '잠금 완료')
    })
  }

  async triggerRemoteStart() {
    return this._runExclusive('원격시동', async () => {
      if (this.mode === LinkMode.DIRECT) {
        const keyAlreadyOn = Boolean(this.carStatus && this.carStatus.keyPowerOn)
        if (!keyAlreadyOn) {
          this.statusNote = '시동용 키 전원 예열 중...'
          this._emit()
          await this._sendSignedSingle(CarCmd.KEY_POWER_ON)
          await this._waitMs(700)
        }
      }
      this.statusNote = '원격시동 시퀀스 전송 중...'
      this._emit()
      await this._sendSignedSingle(CarCmd.REMOTE_START)
      if (this.carStatus) {
        this.carStatus = { ...this.carStatus, state: CarStateCode.REMOTE_STARTING }
      }
      this.statusNote = '원격시동 명령 전송됨'
      this.onFeedback('SUCCESS', '원격시동 전송')
    })
  }

  async _runExclusive(label, taskFn) {
    this._touchIdleWatchdog()
    if (this.phase !== ConnPhase.READY) {
      if (this.phase === ConnPhase.IDLE || this.phase === ConnPhase.ERROR) {
        this.reconnect()
        this.onFeedback('WARN', '재연결 중입니다. 연결 후 다시 눌러주세요')
      } else {
        this.onFeedback('WARN', '연결 준비 중입니다')
      }
      return
    }
    if (this.busyCommand) return

    this.busyCommand = true
    this._emit()
    try {
      await taskFn()
    } catch (e) {
      this.statusNote = label + ' 실패: ' + (e && e.message ? e.message : '통신 오류')
      this.onFeedback('ERROR', this.statusNote)
    } finally {
      this.busyCommand = false
      this._touchIdleWatchdog()
      this._emit()
    }
  }
}
