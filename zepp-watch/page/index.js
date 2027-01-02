import { createWidget, widget, prop, align, text_style, setStatusBarVisible } from '@zos/ui'
import { setPageBrightTime, resetPageBrightTime } from '@zos/display'
import { CarStateCode } from '../utils/crypto_hmac'
import { CarWatchBleController, LinkMode, ConnPhase } from '../utils/car_ble'

// Amazfit Bip 6 (390 x 450, 코너 반경 86px 안전 구역) 다크 스튜디오 팔레트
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
  START_ARMED_TEXT: 0xffb454,

  DOT_RELAY: 0x4da3ff,
  DOT_DIRECT: 0x2eb872,
  DOT_SCAN: 0xe5a93b,
  DOT_ERR: 0xd9383a,
  DOT_OFF: 0x5c6470,

  BADGE_BG: 0x161b24
}

function disableTouch(w) {
  if (!w) return w
  try {
    if (typeof w.setEnable === 'function') {
      w.setEnable(false)
    }
  } catch (_) {}
  return w
}

Page({
  state: {
    ble: null,
    remoteArmed: false,
    remoteArmTimer: null,
    widgets: {}
  },

  onInit() {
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
      color: C.BG
    })

    // 상단 차량 타이틀 (Bip 6 86px 둥근 코너 안전 여백 확보)
    createWidget(widget.TEXT, {
      x: 34,
      y: 28,
      w: 200,
      h: 38,
      text: 'SELTOS',
      text_size: 26,
      color: C.TEXT_PRIMARY,
      align_h: align.LEFT,
      align_v: align.CENTER_V
    })

    // 우측 상단 차량 도어 상태 알약 배지
    disableTouch(
      createWidget(widget.FILL_RECT, {
        x: 248,
        y: 28,
        w: 108,
        h: 36,
        radius: 18,
        color: C.BADGE_BG
      })
    )

    w.doorBadgeText = disableTouch(
      createWidget(widget.TEXT, {
        x: 248,
        y: 28,
        w: 108,
        h: 36,
        text: '대기',
        text_size: 19,
        color: C.TEXT_MUTED,
        align_h: align.CENTER_H,
        align_v: align.CENTER_V
      })
    )

    // 연결 모드 상태 카드 (하단 BUTTON으로 터치 수신, 위 오버레이는 setEnable(false))
    createWidget(widget.BUTTON, {
      x: 24,
      y: 78,
      w: 342,
      h: 72,
      radius: 20,
      normal_color: C.SURFACE,
      press_color: 0x1b212d,
      color: C.TEXT_PRIMARY,
      text_size: 18,
      text: '',
      click_func: () => {
        setTimeout(() => this.handleReconnectTap(), 20)
      }
    })

    disableTouch(
      createWidget(widget.STROKE_RECT, {
        x: 24,
        y: 78,
        w: 342,
        h: 72,
        radius: 20,
        line_width: 1,
        color: C.BORDER
      })
    )

    // CIRCLE + prop.MORE 대신 안전한 FILL_RECT + prop.COLOR 사용
    w.connDot = disableTouch(
      createWidget(widget.FILL_RECT, {
        x: 42,
        y: 97,
        w: 12,
        h: 12,
        radius: 6,
        color: C.DOT_SCAN
      })
    )

    w.connTitle = disableTouch(
      createWidget(widget.TEXT, {
        x: 64,
        y: 86,
        w: 286,
        h: 28,
        text: '검색 중...',
        text_size: 21,
        color: C.TEXT_PRIMARY,
        align_h: align.LEFT,
        align_v: align.CENTER_V,
        text_style: text_style.ELLIPSIS
      })
    )

    w.connSub = disableTouch(
      createWidget(widget.TEXT, {
        x: 64,
        y: 116,
        w: 286,
        h: 24,
        text: '휴대폰 중계 또는 차량 보드 탐색',
        text_size: 16,
        color: C.TEXT_SECONDARY,
        align_h: align.LEFT,
        align_v: align.CENTER_V,
        text_style: text_style.ELLIPSIS
      })
    )

    // 메인 2열 터치 타일: [열림] / [잠금]
    createWidget(widget.BUTTON, {
      x: 24,
      y: 164,
      w: 164,
      h: 146,
      radius: 26,
      normal_color: C.UNLOCK_BG,
      press_color: C.UNLOCK_PRESS,
      color: C.UNLOCK_TEXT,
      text_size: 33,
      text: '열림',
      click_func: () => {
        setTimeout(() => {
          this.disarmRemoteStart(false)
          this.state.ble && this.state.ble.triggerUnlock()
        }, 20)
      }
    })

    createWidget(widget.BUTTON, {
      x: 202,
      y: 164,
      w: 164,
      h: 146,
      radius: 26,
      normal_color: C.LOCK_BG,
      press_color: C.LOCK_PRESS,
      color: C.LOCK_TEXT,
      text_size: 33,
      text: '잠금',
      click_func: () => {
        setTimeout(() => {
          this.disarmRemoteStart(false)
          this.state.ble && this.state.ble.triggerLock()
        }, 20)
      }
    })

    // 하단 원격시동 안전 버튼 (2회 탭, BUTTON prop.MORE 미사용으로 네이티브 크래시 방지)
    createWidget(widget.BUTTON, {
      x: 32,
      y: 324,
      w: 326,
      h: 64,
      radius: 22,
      normal_color: C.START_BG,
      press_color: C.START_PRESS,
      color: C.START_TEXT,
      text_size: 24,
      text: '원격시동',
      click_func: () => {
        setTimeout(() => this.handleRemoteStartTap(), 20)
      },
      longpress_func: () => {
        setTimeout(() => this.executeRemoteStartNow(), 20)
      }
    })

    // 최하단 상태 마이크로 카피 (코너 안전 영역 안쪽 y: 396)
    w.footerText = disableTouch(
      createWidget(widget.TEXT, {
        x: 42,
        y: 396,
        w: 306,
        h: 26,
        text: 'HMAC-SHA256 암호화 보호',
        text_size: 16,
        color: C.TEXT_MUTED,
        align_h: align.CENTER_H,
        align_v: align.CENTER_V,
        text_style: text_style.ELLIPSIS
      })
    )

    this.state.ble = new CarWatchBleController((snap) => this.renderBleState(snap))
    this.state.ble.start()
  },

  handleReconnectTap() {
    if (!this.state.ble || this.state.ble.busyCommand) return
    this.disarmRemoteStart(false)
    this.state.ble.reconnect()
  },

  handleRemoteStartTap() {
    if (!this.state.ble || this.state.ble.busyCommand) return
    if (!this.state.remoteArmed) {
      this.state.remoteArmed = true
      const ft = this.state.widgets.footerText
      if (ft) {
        try {
          ft.setProperty(prop.COLOR, C.START_ARMED_TEXT)
          ft.setProperty(prop.TEXT, '3초 내 한 번 더 탭하면 원격시동')
        } catch (_) {}
      }
      if (this.state.remoteArmTimer) {
        clearTimeout(this.state.remoteArmTimer)
      }
      this.state.remoteArmTimer = setTimeout(() => {
        this.disarmRemoteStart(true)
      }, 3200)
    } else {
      this.executeRemoteStartNow()
    }
  },

  executeRemoteStartNow() {
    this.disarmRemoteStart(false)
    this.state.ble && this.state.ble.triggerRemoteStart()
  },

  disarmRemoteStart(restoreFooter) {
    if (this.state.remoteArmTimer) {
      clearTimeout(this.state.remoteArmTimer)
      this.state.remoteArmTimer = null
    }
    if (this.state.remoteArmed) {
      this.state.remoteArmed = false
      if (restoreFooter && this.state.widgets.footerText && this.state.ble) {
        try {
          this.state.widgets.footerText.setProperty(prop.COLOR, C.TEXT_MUTED)
          this.state.widgets.footerText.setProperty(prop.TEXT, this.state.ble.statusNote || '')
        } catch (_) {}
      }
    }
  },

  renderBleState(snap) {
    const w = this.state.widgets
    if (!w.connTitle) return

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
      dotColor = C.DOT_ERR
      title = '연결 오류 (탭하여 재시도)'
    } else {
      dotColor = C.DOT_OFF
      title = '미연결 (탭하여 재검색)'
    }

    try {
      w.connDot.setProperty(prop.COLOR, dotColor)
      w.connTitle.setProperty(prop.TEXT, title)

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

      if (!this.state.remoteArmed) {
        w.footerText.setProperty(prop.COLOR, C.TEXT_MUTED)
        w.footerText.setProperty(prop.TEXT, snap.note || '')
      }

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
        w.doorBadgeText.setProperty(prop.COLOR, badgeColor)
        w.doorBadgeText.setProperty(prop.TEXT, badgeLabel)
      } else {
        w.doorBadgeText.setProperty(prop.COLOR, C.TEXT_MUTED)
        w.doorBadgeText.setProperty(prop.TEXT, '대기')
      }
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
