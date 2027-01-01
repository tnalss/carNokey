import { createWidget, widget, prop, align, text_style, setStatusBarVisible } from '@zos/ui'
import { setPageBrightTime, resetPageBrightTime } from '@zos/display'
import { Vibrator } from '@zos/sensor'
import { CarStateCode } from '../utils/crypto_hmac'
import { CarWatchBleController, LinkMode, ConnPhase } from '../utils/car_ble'

// Amazfit Bip 6 (390 x 450) 순정 오토모티브 다크 스튜디오 팔레트
const C = {
  BG: 0x090b0e,
  SURFACE: 0x13171f,
  BORDER: 0x222936,
  TEXT_PRIMARY: 0xf3f5f8,
  TEXT_SECONDARY: 0x8f99a8,
  TEXT_MUTED: 0x687282,

  UNLOCK_BG: 0x132820,
  UNLOCK_PRESS: 0x1f4235,
  UNLOCK_TEXT: 0x45df90,

  LOCK_BG: 0x161c26,
  LOCK_PRESS: 0x252f40,
  LOCK_TEXT: 0xf0f4f8,

  START_BG: 0x141820,
  START_PRESS: 0x222834,
  START_TEXT: 0x9ba6b5,
  START_ARMED_BG: 0x332012,
  START_ARMED_PRESS: 0x4a2e19,
  START_ARMED_TEXT: 0xffb454,

  DOT_RELAY: 0x4da3ff,
  DOT_DIRECT: 0x2eb872,
  DOT_SCAN: 0xe5a93b,
  DOT_OFF: 0x5c6470,

  BADGE_BG: 0x161b24
}

Page({
  state: {
    ble: null,
    vibrator: null,
    remoteArmed: false,
    remoteArmTimer: null,
    widgets: {}
  },

  onInit() {
    try {
      this.state.vibrator = new Vibrator()
    } catch (_) {
      this.state.vibrator = null
    }
    try {
      setPageBrightTime({ brightTime: 30000 })
    } catch (_) {}
  },

  build() {
    try {
      setStatusBarVisible(false)
    } catch (_) {}

    const w = this.state.widgets

    // 전체 배경
    createWidget(widget.FILL_RECT, {
      x: 0,
      y: 0,
      w: 390,
      h: 450,
      radius: 0,
      angle: 0,
      color: C.BG
    })

    // 상단 차량 타이틀
    createWidget(widget.TEXT, {
      x: 26,
      y: 26,
      w: 210,
      h: 42,
      text: 'SELTOS',
      text_size: 28,
      color: C.TEXT_PRIMARY,
      align_h: align.LEFT,
      align_v: align.CENTER_V
    })

    // 우측 상단 차량 도어 상태 알약 배지
    w.doorBadgeBg = createWidget(widget.FILL_RECT, {
      x: 252,
      y: 28,
      w: 114,
      h: 38,
      radius: 19,
      angle: 0,
      color: C.BADGE_BG
    })

    w.doorBadgeText = createWidget(widget.TEXT, {
      x: 252,
      y: 28,
      w: 114,
      h: 38,
      text: '대기',
      text_size: 20,
      color: C.TEXT_SECONDARY,
      align_h: align.CENTER_H,
      align_v: align.CENTER_V
    })

    // 연결 모드 상태 카드 (탭하면 재검색)
    w.connCardBg = createWidget(widget.FILL_RECT, {
      x: 22,
      y: 80,
      w: 346,
      h: 74,
      radius: 20,
      angle: 0,
      color: C.SURFACE,
      click_up: () => this.handleReconnectTap()
    })

    createWidget(widget.STROKE_RECT, {
      id: 'conn_border',
      x: 22,
      y: 80,
      w: 346,
      h: 74,
      radius: 20,
      angle: 0,
      line_width: 1,
      color: C.BORDER,
      click_up: () => this.handleReconnectTap()
    })

    w.connDot = createWidget(widget.CIRCLE, {
      center_x: 46,
      center_y: 105,
      radius: 6,
      color: C.DOT_SCAN,
      click_up: () => this.handleReconnectTap()
    })

    w.connTitle = createWidget(widget.TEXT, {
      x: 64,
      y: 88,
      w: 290,
      h: 30,
      text: '검색 중...',
      text_size: 22,
      color: C.TEXT_PRIMARY,
      align_h: align.LEFT,
      align_v: align.CENTER_V,
      text_style: text_style.ELLIPSIS,
      click_up: () => this.handleReconnectTap()
    })

    w.connSub = createWidget(widget.TEXT, {
      x: 64,
      y: 118,
      w: 290,
      h: 26,
      text: '휴대폰 중계 또는 차량 보드 탐색',
      text_size: 17,
      color: C.TEXT_SECONDARY,
      align_h: align.LEFT,
      align_v: align.CENTER_V,
      text_style: text_style.ELLIPSIS,
      click_up: () => this.handleReconnectTap()
    })

    // 메인 2열 터치 타일: [열림] / [잠금]
    w.unlockBtn = createWidget(widget.BUTTON, {
      x: 22,
      y: 168,
      w: 166,
      h: 152,
      radius: 26,
      normal_color: C.UNLOCK_BG,
      press_color: C.UNLOCK_PRESS,
      color: C.UNLOCK_TEXT,
      text_size: 34,
      text: '열림',
      click_func: () => {
        this.disarmRemoteStart()
        this.hapticTap()
        this.state.ble && this.state.ble.triggerUnlock()
      }
    })

    w.lockBtn = createWidget(widget.BUTTON, {
      x: 202,
      y: 168,
      w: 166,
      h: 152,
      radius: 26,
      normal_color: C.LOCK_BG,
      press_color: C.LOCK_PRESS,
      color: C.LOCK_TEXT,
      text_size: 34,
      text: '잠금',
      click_func: () => {
        this.disarmRemoteStart()
        this.hapticTap()
        this.state.ble && this.state.ble.triggerLock()
      }
    })

    // 하단 원격시동 안전 버튼 (2회 탭 또는 길게 누르기)
    w.startBtn = createWidget(widget.BUTTON, {
      x: 22,
      y: 334,
      w: 346,
      h: 74,
      radius: 22,
      normal_color: C.START_BG,
      press_color: C.START_PRESS,
      color: C.START_TEXT,
      text_size: 25,
      text: '원격시동',
      click_func: () => this.handleRemoteStartTap(),
      longpress_func: () => this.executeRemoteStartNow()
    })

    // 최하단 상태 마이크로 카피
    w.footerText = createWidget(widget.TEXT, {
      x: 20,
      y: 414,
      w: 350,
      h: 26,
      text: 'HMAC-SHA256 암호화 보호',
      text_size: 17,
      color: C.TEXT_MUTED,
      align_h: align.CENTER_H,
      align_v: align.CENTER_V,
      text_style: text_style.ELLIPSIS
    })

    // BLE 컨트롤러 시작
    this.state.ble = new CarWatchBleController(
      (snap) => this.renderBleState(snap),
      (kind) => {
        if (kind === 'SUCCESS') {
          this.hapticConfirm()
        } else {
          this.hapticTap()
        }
      }
    )
    this.state.ble.start()
  },

  handleReconnectTap() {
    if (!this.state.ble) return
    if (this.state.ble.busyCommand) return
    this.disarmRemoteStart()
    this.hapticTap()
    this.state.ble.reconnect()
  },

  handleRemoteStartTap() {
    if (!this.state.ble || this.state.ble.busyCommand) return
    if (!this.state.remoteArmed) {
      this.state.remoteArmed = true
      this.hapticTap()
      this.updateStartButtonVisual()
      if (this.state.remoteArmTimer) {
        clearTimeout(this.state.remoteArmTimer)
      }
      this.state.remoteArmTimer = setTimeout(() => {
        this.disarmRemoteStart()
      }, 3200)
    } else {
      this.executeRemoteStartNow()
    }
  },

  executeRemoteStartNow() {
    this.disarmRemoteStart()
    this.hapticConfirm()
    this.state.ble && this.state.ble.triggerRemoteStart()
  },

  disarmRemoteStart() {
    if (this.state.remoteArmTimer) {
      clearTimeout(this.state.remoteArmTimer)
      this.state.remoteArmTimer = null
    }
    if (this.state.remoteArmed) {
      this.state.remoteArmed = false
      this.updateStartButtonVisual()
    }
  },

  updateStartButtonVisual() {
    const btn = this.state.widgets.startBtn
    if (!btn) return
    if (this.state.remoteArmed) {
      btn.setProperty(prop.MORE, {
        x: 22,
        y: 334,
        w: 346,
        h: 74,
        radius: 22,
        normal_color: C.START_ARMED_BG,
        press_color: C.START_ARMED_PRESS,
        color: C.START_ARMED_TEXT,
        text_size: 23,
        text: '한 번 더 탭하면 원격시동'
      })
    } else {
      btn.setProperty(prop.MORE, {
        x: 22,
        y: 334,
        w: 346,
        h: 74,
        radius: 22,
        normal_color: C.START_BG,
        press_color: C.START_PRESS,
        color: C.START_TEXT,
        text_size: 25,
        text: '원격시동'
      })
    }
  },

  renderBleState(snap) {
    const w = this.state.widgets
    if (!w.connTitle) return

    // 1. 연결 모드 타이틀 & 인디케이터 점
    let dotColor = C.DOT_OFF
    let title = '연결 안 됨'

    if (snap.phase === ConnPhase.SCANNING) {
      dotColor = C.DOT_SCAN
      title = '차량 · 휴대폰 검색 중'
    } else if (snap.phase === ConnPhase.CONNECTING) {
      dotColor = C.DOT_SCAN
      title = snap.mode === LinkMode.RELAY ? '폰 중계 연결 중...' : '차량 직접 연결 중...'
    } else if (snap.phase === ConnPhase.READY) {
      if (snap.mode === LinkMode.RELAY) {
        dotColor = C.DOT_RELAY
        title = '폰 경유 연결됨'
      } else {
        dotColor = C.DOT_DIRECT
        title = '차량 직접 연결됨'
      }
    } else if (snap.phase === ConnPhase.ERROR) {
      dotColor = 0xd9383a
      title = '연결 오류 (탭하여 재시도)'
    } else {
      dotColor = C.DOT_OFF
      title = '미연결 (탭하여 재검색)'
    }

    w.connDot.setProperty(prop.MORE, {
      center_x: 46,
      center_y: 105,
      radius: 6,
      color: dotColor
    })
    w.connTitle.setProperty(prop.TEXT, title)

    // 2. 부제 및 하단 안내
    if (snap.phase === ConnPhase.READY) {
      if (snap.mode === LinkMode.RELAY) {
        w.connSub.setProperty(prop.TEXT, '휴대폰 BLE 암호화 중계 모드')
      } else {
        const pwrTxt = snap.carStatus && snap.carStatus.keyPowerOn ? '키 전원 ON' : '대기 0V 절전'
        w.connSub.setProperty(prop.TEXT, '비상 직접 모드 · ' + pwrTxt)
      }
    } else {
      w.connSub.setProperty(prop.TEXT, '이 카드를 탭하면 다시 검색합니다')
    }

    w.footerText.setProperty(prop.TEXT, snap.note || '')

    // 3. 우측 상단 차량 도어 상태 배지
    if (snap.phase === ConnPhase.READY && snap.carStatus) {
      let badgeLabel = '잠금'
      let badgeColor = C.TEXT_SECONDARY
      if (snap.carStatus.state === CarStateCode.UNLOCKED_READY) {
        badgeLabel = '열림'
        badgeColor = C.UNLOCK_TEXT
      } else if (snap.carStatus.state === CarStateCode.REMOTE_STARTING) {
        badgeLabel = '시동 중'
        badgeColor = C.START_ARMED_TEXT
      } else if (snap.carStatus.state === CarStateCode.DRIVING) {
        badgeLabel = '주행 중'
        badgeColor = C.DOT_RELAY
      }
      w.doorBadgeText.setProperty(prop.MORE, {
        x: 252,
        y: 28,
        w: 114,
        h: 38,
        text: badgeLabel,
        text_size: 20,
        color: badgeColor,
        align_h: align.CENTER_H,
        align_v: align.CENTER_V
      })
    } else {
      w.doorBadgeText.setProperty(prop.MORE, {
        x: 252,
        y: 28,
        w: 114,
        h: 38,
        text: '대기',
        text_size: 20,
        color: C.TEXT_MUTED,
        align_h: align.CENTER_H,
        align_v: align.CENTER_V
      })
    }
  },

  hapticTap() {
    const v = this.state.vibrator
    if (!v) return
    try {
      v.stop()
      v.start()
      setTimeout(() => {
        try {
          v.stop()
        } catch (_) {}
      }, 45)
    } catch (_) {}
  },

  hapticConfirm() {
    const v = this.state.vibrator
    if (!v) return
    try {
      v.stop()
      v.start()
      setTimeout(() => {
        try {
          v.stop()
        } catch (_) {}
      }, 110)
    } catch (_) {}
  },

  onDestroy() {
    if (this.state.remoteArmTimer) {
      clearTimeout(this.state.remoteArmTimer)
      this.state.remoteArmTimer = null
    }
    try {
      resetPageBrightTime()
    } catch (_) {}
    if (this.state.ble) {
      this.state.ble.destroy()
      this.state.ble = null
    }
  }
})
