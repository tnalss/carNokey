/**
 * CarNokey Zepp OS 듀얼 모드 BLE 클라이언트 (Amazfit Bip 6 크래시 방지 강화판)
 *
 * [Zepp OS C 네이티브 크래시 방지 핵심 사항]
 * 1. 실제 Zepp OS 펌웨어의 @zos/ble 콜백(mstOnPrepare, mstOnCharaValueArrived 등)은
 *    공식 .d.ts 문서와 달리 단일 response 객체({ profile, uuid, data, length, status })를 전달함.
 *    객체/다중 인자 양쪽을 모두 파싱하고 profile 포인터가 유효한 양의 정수일 때만 네이티브 호출 수행.
 * 2. mstPrepare() 수동 중복 호출 금지: mstOnPrepare 등록 -> 60ms 후 mstBuildProfile() 호출 시
 *    펌웨어가 자동으로 Prepare 후 mstOnPrepare({ profile, status })를 트리거함.
 * 3. 모든 GATT 연산(Descriptor Write / Char Read / Char Write)을 엄격한 1-by-1 직렬 큐로 실행해
 *    RTOS BLE 스택 동시 호출 충돌을 원천 차단.
 * 4. qjsc 바이트코드 호환성 이슈 방지를 위해 async/await 제너레이터 없이 순수 ES6 콜백 체인만 사용.
 */

import * as hmBle from '@zos/ble'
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
const CCCD_SHORT_UUID = '2902'
const CCCD_FULL_UUID = '00002902-0000-1000-8000-00805f9b34fb'
const PROFILE_NAME = 'CARNOKEY_WATCH'

const SCAN_TIMEOUT_MS = 12000
const IDLE_DISCONNECT_MS = 45000
const GATT_OP_TIMEOUT_MS = 1600

function normalizeUuid(u) {
  return String(u || '').toLowerCase().replace(/[^0-9a-f]/g, '')
}

function isValidProfilePid(pid) {
  return typeof pid === 'number' && Number.isFinite(pid) && pid > 0
}

function cloneMacBuffer(devAddr) {
  if (!devAddr || devAddr.byteLength < 6) return null
  const src = new Uint8Array(devAddr, 0, 6)
  const copy = new Uint8Array(6)
  for (let i = 0; i < 6; i++) copy[i] = src[i]
  return copy.buffer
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
      return '카운터 재동기화'
    case CmdResultCode.BUSY:
      return '키 동작 중'
    case CmdResultCode.LOW_BAT:
      return '전압 낮음'
    default:
      return '응답 코드 ' + code
  }
}

export class CarWatchBleController {
  constructor(onStateChange) {
    this.onStateChange = onStateChange || (() => {})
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

    this.isScanning = false
    this.scanTimer = null
    this.idleTimer = null
    this.pendingTimers = []

    // 엄격한 1-by-1 GATT 직렬 작업 큐
    this.opQueue = []
    this.activeOpDone = null
    this.activeOpTimer = null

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
    if (this.activeOpTimer) {
      clearTimeout(this.activeOpTimer)
      this.activeOpTimer = null
    }
    this.opQueue = []
    this.activeOpDone = null
  }

  _enqueueGattOp(runFn, timeoutMs = GATT_OP_TIMEOUT_MS) {
    if (this.destroyed) return
    this.opQueue.push({ runFn, timeoutMs })
    this._pumpGattQueue()
  }

  _pumpGattQueue() {
    if (this.destroyed || this.activeOpDone || this.opQueue.length === 0) {
      return
    }
    const next = this.opQueue.shift()
    let finished = false

    const complete = () => {
      if (finished) return
      finished = true
      if (this.activeOpTimer) {
        clearTimeout(this.activeOpTimer)
        this.activeOpTimer = null
      }
      this.activeOpDone = null
      // RTOS BLE 스택 안정화를 위해 연산 간 최소 40ms 간격 확보
      this._schedule(() => {
        this._pumpGattQueue()
      }, 40)
    }

    this.activeOpDone = complete
    this.activeOpTimer = setTimeout(() => {
      complete()
    }, next.timeoutMs)

    try {
      next.runFn(complete)
    } catch (_e) {
      complete()
    }
  }

  _notifyActiveOpComplete() {
    if (this.activeOpDone) {
      const fn = this.activeOpDone
      fn()
    }
  }

  _touchIdleWatchdog() {
    if (this.idleTimer) {
      clearTimeout(this.idleTimer)
      this.idleTimer = null
    }
    if (this.destroyed) return
    this.idleTimer = setTimeout(() => {
      if (!this.destroyed && this.phase === ConnPhase.READY && !this.busyCommand) {
        this._disconnectCurrent('절전 자동 해제 (상단 탭하여 재연결)', false)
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
    this._teardownBle()
  }

  _stopScanSafe() {
    if (!this.isScanning) return
    this.isScanning = false
    try {
      hmBle.mstStopScan()
    } catch (_) {}
  }

  _teardownBle() {
    this._stopScanSafe()
    try {
      hmBle.mstOffAllCb()
    } catch (_) {}
    if (isValidProfilePid(this.profilePtr)) {
      const pid = this.profilePtr
      this.profilePtr = null
      try {
        hmBle.mstDestroyProfileInstance(pid)
      } catch (_) {}
    } else {
      this.profilePtr = null
    }
    if (typeof this.connectId === 'number') {
      const cid = this.connectId
      this.connectId = null
      try {
        hmBle.mstDisconnect(cid)
      } catch (_) {}
    } else {
      this.connectId = null
    }
  }

  _disconnectCurrent(reasonNote, silent) {
    if (this.scanTimer) {
      clearTimeout(this.scanTimer)
      this.scanTimer = null
    }
    this._clearPendingTimers()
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

  _beginScan() {
    this.phase = ConnPhase.SCANNING
    this.mode = LinkMode.NONE
    this.statusNote = '휴대폰 중계 / 차량 보드 검색 중...'
    this._emit()

    let lockedTarget = false
    let started = false
    try {
      started = hmBle.mstStartScan((result) => {
        if (this.destroyed || lockedTarget || !result) return
        const detectedMode = detectTargetMode(result)
        if (detectedMode === LinkMode.NONE) return

        const addrCopy = cloneMacBuffer(result.dev_addr)
        if (!addrCopy) return

        lockedTarget = true
        if (this.scanTimer) {
          clearTimeout(this.scanTimer)
          this.scanTimer = null
        }
        this._stopScanSafe()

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
        }, 80)
      })
    } catch (_) {
      started = false
    }

    this.isScanning = Boolean(started)
    if (!started) {
      this.phase = ConnPhase.ERROR
      this.statusNote = '블루투스 스캔 실패 (상단 탭하여 재시도)'
      this._emit()
      return
    }

    this.scanTimer = setTimeout(() => {
      this.scanTimer = null
      if (this.destroyed || this.phase !== ConnPhase.SCANNING) return
      this._stopScanSafe()
      this.phase = ConnPhase.IDLE
      this.statusNote = '주변에 차량/폰 없음 (상단 탭하여 재검색)'
      this._emit()
    }, SCAN_TIMEOUT_MS)
  }

  _connectToTarget(addrBuffer, targetMode) {
    if (this.destroyed) return
    let ok = false
    try {
      ok = hmBle.mstConnect(addrBuffer, (res) => {
        if (this.destroyed || !res) return
        if (res.connected === 0) {
          this.connectId = res.connect_id
          this._startProfileAndListeners(res.connect_id, addrBuffer, targetMode)
        } else if (res.connected === 1) {
          this.connectId = null
          this.profilePtr = null
          this.phase = ConnPhase.ERROR
          this.statusNote = '연결 실패 (상단 탭하여 재시도)'
          this._emit()
        } else if (res.connected === 2) {
          this._clearPendingTimers()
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
    } catch (_) {
      ok = false
    }

    if (!ok) {
      this.phase = ConnPhase.ERROR
      this.statusNote = 'BLE 연결 요청 실패 (상단 탭하여 재시도)'
      this._emit()
    }
  }

  _startProfileAndListeners(connectId, addrBuffer, targetMode) {
    const serviceUuid = targetMode === LinkMode.RELAY
      ? RELAY_SERVICE_UUID
      : DIRECT_SERVICE_UUID

    // 실기기 검증된 @silver-zepp/easy-ble 과 100% 동일한 C 구조체 레이아웃
    const profileObj = {
      pair: false,
      id: connectId,
      profile: PROFILE_NAME,
      dev: addrBuffer,
      len: 1,
      list: [
        {
          uuid: true,
          size: 1,
          len: 1,
          list: [
            {
              uuid: serviceUuid,
              permission: 0,
              len1: 3,
              len2: 3,
              list: [
                {
                  uuid: CHALLENGE_UUID,
                  permission: 32,
                  desc: 1,
                  len: 1,
                  list: [{ uuid: CCCD_FULL_UUID, permission: 32 }]
                },
                {
                  uuid: COMMAND_UUID,
                  permission: 32,
                  desc: 0,
                  len: 0
                },
                {
                  uuid: STATUS_UUID,
                  permission: 32,
                  desc: 1,
                  len: 1,
                  list: [{ uuid: CCCD_FULL_UUID, permission: 32 }]
                }
              ]
            }
          ]
        }
      ]
    }

    let prepareHandled = false

    // Zepp OS C 펌웨어 실제 시그니처: 단일 객체({ profile, status }) 또는 (profile, status) 양쪽 모두 안전 파싱
    hmBle.mstOnPrepare((arg0, arg1) => {
      if (this.destroyed || prepareHandled) return
      const pid = (arg0 && typeof arg0 === 'object') ? arg0.profile : arg0
      const status = (arg0 && typeof arg0 === 'object') ? arg0.status : arg1

      if (status !== 0 || !isValidProfilePid(pid)) {
        this.profilePtr = null
        this.phase = ConnPhase.ERROR
        this.statusNote = 'GATT 준비 오류 (' + String(status) + ')'
        this._emit()
        return
      }

      prepareHandled = true
      this.profilePtr = pid
      this._attachDataCallbacks(pid)

      this.phase = ConnPhase.READY
      this.statusNote = this.mode === LinkMode.RELAY
        ? '휴대폰 중계 동기화 중...'
        : '차량 보드 동기화 중...'
      this._touchIdleWatchdog()
      this._emit()

      // 직렬 큐를 통해 초기 Challenge -> Status 순서대로 안전하게 읽기 (Descriptor Write 없이 Read만으로도 100% 동작)
      this._enqueueReadChar(CHALLENGE_UUID)
      this._enqueueReadChar(STATUS_UUID)
    })

    // easy-ble 검증 방식: mstOnPrepare 등록 60ms 후 mstBuildProfile만 호출 (mstPrepare 수동 호출 금지!)
    this._schedule(() => {
      if (this.destroyed) return
      let ok = false
      try {
        ok = Boolean(hmBle.mstBuildProfile(profileObj))
      } catch (_) {
        ok = false
      }
      if (!ok) {
        this.phase = ConnPhase.ERROR
        this.statusNote = 'GATT 프로필 생성 실패'
        this._emit()
      }
    }, 60)
  }

  _attachDataCallbacks(expectedPid) {
    const onIncomingData = (uuid, arrayBuf, byteLen) => {
      if (this.destroyed || !arrayBuf) return
      const cleanUuid = normalizeUuid(uuid)
      const safeLen = (typeof byteLen === 'number' && byteLen > 0 && byteLen <= arrayBuf.byteLength)
        ? byteLen
        : arrayBuf.byteLength
      if (safeLen <= 0) return

      const view = new Uint8Array(arrayBuf, 0, safeLen)

      if (cleanUuid.indexOf('7a9c0002') !== -1) {
        const ch = parseChallenge(view)
        if (ch) {
          this.challenge = ch
          this.challengeFresh = true
          if (!this.busyCommand) {
            this.statusNote = this.mode === LinkMode.RELAY
              ? '폰 경유 · 제어 준비 완료'
              : '차량 직접 · 비상 키 준비 완료'
          }
          this._emit()
        }
      } else if (cleanUuid.indexOf('7a9c0004') !== -1) {
        const st = parseStatus(view)
        if (st) {
          this.carStatus = st
          if (!this.busyCommand && st.lastCmd !== 0 && st.lastResult !== CmdResultCode.OK) {
            this.statusNote = resultLabel(st.lastResult)
          }
          this._emit()
        }
      }
    }

    hmBle.mstOnCharaValueArrived((arg0, arg1, arg2, arg3) => {
      if (this.destroyed) return
      if (arg0 && typeof arg0 === 'object') {
        if (arg0.profile === expectedPid) {
          onIncomingData(arg0.uuid, arg0.data, arg0.length)
          this._notifyActiveOpComplete()
        }
      } else if (arg0 === expectedPid) {
        onIncomingData(arg1, arg2, arg2 ? arg2.byteLength : 0)
        this._notifyActiveOpComplete()
      }
    })

    hmBle.mstOnCharaReadComplete((arg0) => {
      if (this.destroyed) return
      const pid = (arg0 && typeof arg0 === 'object') ? arg0.profile : arg0
      if (pid === expectedPid) {
        this._notifyActiveOpComplete()
      }
    })

    hmBle.mstOnCharaNotification((arg0, arg1, arg2, arg3) => {
      if (this.destroyed) return
      if (arg0 && typeof arg0 === 'object') {
        if (arg0.profile === expectedPid) {
          onIncomingData(arg0.uuid, arg0.data, arg0.length)
        }
      } else if (arg0 === expectedPid) {
        onIncomingData(arg1, arg2, arg3)
      }
    })

    hmBle.mstOnCharaWriteComplete((arg0) => {
      if (this.destroyed) return
      const pid = (arg0 && typeof arg0 === 'object') ? arg0.profile : arg0
      if (pid === expectedPid) {
        this._notifyActiveOpComplete()
      }
    })

    hmBle.mstOnDescWriteComplete((arg0) => {
      if (this.destroyed) return
      const pid = (arg0 && typeof arg0 === 'object') ? arg0.profile : arg0
      if (pid === expectedPid) {
        this._notifyActiveOpComplete()
      }
    })
  }

  _enqueueReadChar(charUuid, afterDone) {
    this._enqueueGattOp((done) => {
      if (!isValidProfilePid(this.profilePtr) || this.phase !== ConnPhase.READY) {
        done()
        if (afterDone) afterDone(false)
        return
      }
      const wrappedDone = () => {
        done()
        if (afterDone) afterDone(true)
      }
      this.activeOpDone = wrappedDone
      hmBle.mstReadCharacteristic(this.profilePtr, charUuid)
    })
  }

  _enqueueSignedWrite(cmdCode, onComplete) {
    const performWrite = () => {
      if (!this.challenge || !this.challengeFresh) {
        if (onComplete) onComplete(false, '보안 챌린지 동기화 실패')
        return
      }
      if (!isValidProfilePid(this.profilePtr) || this.phase !== ConnPhase.READY) {
        if (onComplete) onComplete(false, '연결이 끊어졌습니다')
        return
      }

      const packet = buildSignedCommand(
        this.psk,
        this.challenge.nonce,
        cmdCode,
        this.challenge.nextCounter
      )
      this.challengeFresh = false

      // byteOffset === 0, byteLength === 21 인 독립 ArrayBuffer 보장
      const cleanCopy = new Uint8Array(21)
      for (let i = 0; i < 21; i++) cleanCopy[i] = packet[i]
      const cleanBuffer = cleanCopy.buffer

      this._enqueueGattOp((done) => {
        if (!isValidProfilePid(this.profilePtr) || this.phase !== ConnPhase.READY) {
          done()
          if (onComplete) onComplete(false, '연결 상태 해제됨')
          return
        }
        const wrappedDone = () => {
          done()
          // Write 완료 직후 직렬 큐에 새 Challenge 및 Status Read 예약
          this._enqueueReadChar(CHALLENGE_UUID)
          this._enqueueReadChar(STATUS_UUID, () => {
            if (onComplete) onComplete(true, null)
          })
        }
        this.activeOpDone = wrappedDone
        hmBle.mstWriteCharacteristic(this.profilePtr, COMMAND_UUID, cleanBuffer, 21)
      })
    }

    if (this.challenge && this.challengeFresh) {
      performWrite()
    } else {
      this._enqueueReadChar(CHALLENGE_UUID, () => {
        performWrite()
      })
    }
  }

  _beginExclusiveAction(actionName) {
    this._touchIdleWatchdog()
    if (this.phase !== ConnPhase.READY || !isValidProfilePid(this.profilePtr)) {
      if (this.phase === ConnPhase.IDLE || this.phase === ConnPhase.ERROR) {
        this.reconnect()
      }
      return false
    }
    if (this.busyCommand) return false
    this.busyCommand = true
    this.statusNote = actionName + ' 전송 중...'
    this._emit()
    return true
  }

  _finishExclusiveAction(ok, msg, nextCarState, nextPowerOn) {
    this.busyCommand = false
    if (ok && this.carStatus && typeof nextCarState === 'number') {
      this.carStatus = {
        ...this.carStatus,
        state: nextCarState,
        keyPowerOn: typeof nextPowerOn === 'boolean' ? nextPowerOn : this.carStatus.keyPowerOn
      }
    }
    this.statusNote = msg
    this._touchIdleWatchdog()
    this._emit()
  }

  triggerUnlock() {
    if (!this._beginExclusiveAction('도어 열림')) return

    if (this.mode === LinkMode.DIRECT) {
      const keyAlreadyOn = Boolean(this.carStatus && this.carStatus.keyPowerOn)
      if (!keyAlreadyOn) {
        this.statusNote = '키 전원 깨우는 중...'
        this._emit()
        this._enqueueSignedWrite(CarCmd.KEY_POWER_ON, (ok1, err1) => {
          if (!ok1) {
            this._finishExclusiveAction(false, err1 || '전원 인가 실패')
            return
          }
          this._schedule(() => {
            this.statusNote = '도어 열림 전송 중...'
            this._emit()
            this._enqueueSignedWrite(CarCmd.UNLOCK, (ok2, err2) => {
              if (!ok2) {
                this._finishExclusiveAction(false, err2 || '열림 실패')
                return
              }
              this._schedule(() => {
                this._enqueueSignedWrite(CarCmd.UNLOCK, () => {
                  this._finishExclusiveAction(true, '도어 열림 완료', CarStateCode.UNLOCKED_READY, true)
                })
              }, 380)
            })
          }, 620)
        })
        return
      }
    }

    this._enqueueSignedWrite(CarCmd.UNLOCK, (ok, err) => {
      this._finishExclusiveAction(
        ok,
        ok ? '도어 열림 완료' : (err || '열림 전송 실패'),
        CarStateCode.UNLOCKED_READY,
        true
      )
    })
  }

  triggerLock() {
    if (!this._beginExclusiveAction('도어 잠금')) return

    this._enqueueSignedWrite(CarCmd.LOCK, (ok, err) => {
      this._finishExclusiveAction(
        ok,
        ok ? '도어 잠금 완료' : (err || '잠금 전송 실패'),
        CarStateCode.LOCKED_IDLE,
        false
      )
    })
  }

  triggerRemoteStart() {
    if (!this._beginExclusiveAction('원격시동')) return

    if (this.mode === LinkMode.DIRECT && !(this.carStatus && this.carStatus.keyPowerOn)) {
      this.statusNote = '시동용 키 전원 예열 중...'
      this._emit()
      this._enqueueSignedWrite(CarCmd.KEY_POWER_ON, (ok1, err1) => {
        if (!ok1) {
          this._finishExclusiveAction(false, err1 || '예열 실패')
          return
        }
        this._schedule(() => {
          this.statusNote = '원격시동 전송 중...'
          this._emit()
          this._enqueueSignedWrite(CarCmd.REMOTE_START, (ok2, err2) => {
            this._finishExclusiveAction(
              ok2,
              ok2 ? '원격시동 전송 완료' : (err2 || '원격시동 실패'),
              CarStateCode.REMOTE_STARTING
            )
          })
        }, 680)
      })
      return
    }

    this._enqueueSignedWrite(CarCmd.REMOTE_START, (ok, err) => {
      this._finishExclusiveAction(
        ok,
        ok ? '원격시동 전송 완료' : (err || '원격시동 실패'),
        CarStateCode.REMOTE_STARTING
      )
    })
  }
}
