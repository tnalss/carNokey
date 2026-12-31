package com.carnokey.app.ui

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.carnokey.app.ble.CarUiState
import com.carnokey.app.protocol.CarNokeyProtocol.CarState

/**
 * 2020 기아 셀토스 탑뷰 SUV 실루엣 + 하단 3열 계기판 텔레메트리 스트립
 */
@Composable
fun SeltosHeroStage(
    state: CarUiState,
    modifier: Modifier = Modifier
) {
    val carState = state.status?.state ?: CarState.LOCKED_IDLE
    val isUnlocked = state.connected && (carState == CarState.UNLOCKED_READY || carState == CarState.DRIVING)
    val isRemoteStarting = state.connected && carState == CarState.REMOTE_STARTING

    val lightAlpha by animateFloatAsState(
        targetValue = when {
            isRemoteStarting -> 1f
            isUnlocked -> 0.85f
            else -> 0f
        },
        animationSpec = tween(durationMillis = 360, easing = FastOutSlowInEasing),
        label = "headlightAlpha"
    )
    val ringAlpha by animateFloatAsState(
        targetValue = if (state.connected) 0.55f else 0.14f,
        animationSpec = tween(durationMillis = 360, easing = FastOutSlowInEasing),
        label = "ringAlpha"
    )

    val stateLabel = when {
        !state.connected -> state.statusText
        carState == CarState.LOCKED_IDLE -> "잠금 대기"
        carState == CarState.UNLOCKED_READY -> "열림 · 시동 가능"
        carState == CarState.DRIVING -> "주행 중"
        carState == CarState.REMOTE_STARTING -> "원격시동 실행 중"
        else -> "대기"
    }

    val stateColor = when {
        !state.connected -> CarColors.TextMuted
        isRemoteStarting -> CarColors.EngineRed
        isUnlocked -> CarColors.StatusGreen
        else -> CarColors.TextPrimary
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = CarColors.Surface,
        border = BorderStroke(1.dp, CarColors.Hairline)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // 상단 현재 상태 라벨
            Text(
                text = stateLabel,
                color = stateColor,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
                letterSpacing = (-0.2).sp
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = if (state.connected) {
                    if (state.status?.keyPowerOn == true) "스마트키 회로 활성" else "스마트키 회로 차단됨"
                } else {
                    "블루투스 범위 내 진입 대기"
                },
                color = CarColors.TextMuted,
                fontSize = 12.sp
            )

            // 셀토스 탑뷰 실루엣 스테이지 (px 고정 상한 제거 -> 고해상도 화면에서도 시원한 크기 유지)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(188.dp)
                    .padding(horizontal = 24.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center
            ) {
                Canvas(modifier = Modifier.fillMaxWidth().height(172.dp)) {
                    val cx = size.width / 2f
                    val cy = size.height / 2f
                    val carH = size.height * 0.80f
                    val carW = carH * 0.48f
                    val left = cx - carW / 2f
                    val top = cy - carH / 2f

                    val ringColor = when {
                        isRemoteStarting -> CarColors.EngineRed.copy(alpha = 0.55f)
                        isUnlocked -> CarColors.StatusGreen.copy(alpha = 0.35f)
                        else -> CarColors.TextPrimary.copy(alpha = ringAlpha * 0.25f)
                    }

                    // 외곽 근접 레이더 링 (정적인 계기판 헤어라인)
                    drawCircle(
                        color = ringColor,
                        radius = carH * 0.58f,
                        center = Offset(cx, cy),
                        style = Stroke(width = 1.dp.toPx())
                    )
                    drawCircle(
                        color = CarColors.TextPrimary.copy(alpha = 0.06f),
                        radius = carH * 0.44f,
                        center = Offset(cx, cy),
                        style = Stroke(width = 1.dp.toPx())
                    )

                    // 웰컴 헤드라이트 빔 (열림/원격시동 시에만 조용히 점등)
                    if (lightAlpha > 0.02f) {
                        val beamColor = if (isRemoteStarting) {
                            CarColors.EngineRed.copy(alpha = lightAlpha * 0.16f)
                        } else {
                            Color(0xFFF3F5F8).copy(alpha = lightAlpha * 0.12f)
                        }
                        val beamPath = Path().apply {
                            moveTo(left + carW * 0.14f, top + 2.dp.toPx())
                            lineTo(left - carW * 0.30f, top - 16.dp.toPx())
                            lineTo(left + carW * 1.30f, top - 16.dp.toPx())
                            lineTo(left + carW * 0.86f, top + 2.dp.toPx())
                            close()
                        }
                        drawPath(beamPath, color = beamColor)
                    }

                    // 사이드미러 좌/우
                    val mirrorY = top + carH * 0.30f
                    val mirrorW = carW * 0.17f
                    val mirrorH = carH * 0.055f
                    val mirrorR = CornerRadius(4.dp.toPx(), 4.dp.toPx())
                    drawRoundRect(
                        color = Color(0xFF232833),
                        topLeft = Offset(left - mirrorW * 0.82f, mirrorY),
                        size = Size(mirrorW, mirrorH),
                        cornerRadius = mirrorR
                    )
                    drawRoundRect(
                        color = Color(0xFF232833),
                        topLeft = Offset(left + carW - mirrorW * 0.18f, mirrorY),
                        size = Size(mirrorW, mirrorH),
                        cornerRadius = mirrorR
                    )

                    // 차체 메인 셸 (셀토스 각진 컴팩트 SUV 비율)
                    val bodyFill = if (state.connected) Color(0xFF20252F) else Color(0xFF191D24)
                    val bodyStroke = if (state.connected) Color(0xFF475163) else Color(0xFF2B313D)
                    drawRoundRect(
                        color = bodyFill,
                        topLeft = Offset(left, top),
                        size = Size(carW, carH),
                        cornerRadius = CornerRadius(carW * 0.27f, carW * 0.27f)
                    )
                    drawRoundRect(
                        color = bodyStroke,
                        topLeft = Offset(left, top),
                        size = Size(carW, carH),
                        cornerRadius = CornerRadius(carW * 0.27f, carW * 0.27f),
                        style = Stroke(width = 1.4.dp.toPx())
                    )

                    // 보닛 캐릭터 라인
                    val hoodTop = top + carH * 0.07f
                    val hoodBot = top + carH * 0.24f
                    drawLine(
                        color = Color.White.copy(alpha = 0.07f),
                        start = Offset(cx - carW * 0.28f, hoodTop),
                        end = Offset(cx - carW * 0.22f, hoodBot),
                        strokeWidth = 1.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                    drawLine(
                        color = Color.White.copy(alpha = 0.07f),
                        start = Offset(cx + carW * 0.28f, hoodTop),
                        end = Offset(cx + carW * 0.22f, hoodBot),
                        strokeWidth = 1.dp.toPx(),
                        cap = StrokeCap.Round
                    )

                    // 앞 유리 (윈드실드)
                    val wsPath = Path().apply {
                        moveTo(left + carW * 0.14f, top + carH * 0.26f)
                        lineTo(left + carW * 0.86f, top + carH * 0.26f)
                        lineTo(left + carW * 0.80f, top + carH * 0.37f)
                        lineTo(left + carW * 0.20f, top + carH * 0.37f)
                        close()
                    }
                    drawPath(wsPath, color = Color(0xFF0E1116))

                    // 루프 패널
                    drawRoundRect(
                        color = Color(0xFF171B22),
                        topLeft = Offset(left + carW * 0.18f, top + carH * 0.39f),
                        size = Size(carW * 0.64f, carH * 0.38f),
                        cornerRadius = CornerRadius(6.dp.toPx(), 6.dp.toPx())
                    )
                    // 루프랙 라인 좌/우 (셀토스 특징)
                    drawLine(
                        color = Color.White.copy(alpha = 0.14f),
                        start = Offset(left + carW * 0.17f, top + carH * 0.40f),
                        end = Offset(left + carW * 0.17f, top + carH * 0.80f),
                        strokeWidth = 1.3.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                    drawLine(
                        color = Color.White.copy(alpha = 0.14f),
                        start = Offset(left + carW * 0.83f, top + carH * 0.40f),
                        end = Offset(left + carW * 0.83f, top + carH * 0.80f),
                        strokeWidth = 1.3.dp.toPx(),
                        cap = StrokeCap.Round
                    )

                    // 뒤 유리
                    val rearPath = Path().apply {
                        moveTo(left + carW * 0.21f, top + carH * 0.79f)
                        lineTo(left + carW * 0.79f, top + carH * 0.79f)
                        lineTo(left + carW * 0.85f, top + carH * 0.87f)
                        lineTo(left + carW * 0.15f, top + carH * 0.87f)
                        close()
                    }
                    drawPath(rearPath, color = Color(0xFF0E1116))

                    // 앞 DRL 헤드라이트 바
                    val drlColor = if (lightAlpha > 0.02f) {
                        Color(0xFFF3F5F8).copy(alpha = 0.35f + lightAlpha * 0.65f)
                    } else {
                        Color.White.copy(alpha = 0.16f)
                    }
                    drawLine(
                        color = drlColor,
                        start = Offset(left + carW * 0.14f, top + carH * 0.032f),
                        end = Offset(left + carW * 0.36f, top + carH * 0.022f),
                        strokeWidth = 2.8.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                    drawLine(
                        color = drlColor,
                        start = Offset(left + carW * 0.86f, top + carH * 0.032f),
                        end = Offset(left + carW * 0.64f, top + carH * 0.022f),
                        strokeWidth = 2.8.dp.toPx(),
                        cap = StrokeCap.Round
                    )

                    // 뒤 테일램프 바
                    val tailColor = if (lightAlpha > 0.02f) {
                        CarColors.EngineRed.copy(alpha = 0.45f + lightAlpha * 0.55f)
                    } else {
                        CarColors.EngineRed.copy(alpha = 0.28f)
                    }
                    drawLine(
                        color = tailColor,
                        start = Offset(left + carW * 0.16f, top + carH * 0.968f),
                        end = Offset(left + carW * 0.36f, top + carH * 0.974f),
                        strokeWidth = 2.6.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                    drawLine(
                        color = tailColor,
                        start = Offset(left + carW * 0.84f, top + carH * 0.968f),
                        end = Offset(left + carW * 0.64f, top + carH * 0.974f),
                        strokeWidth = 2.6.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                }
            }

            HorizontalDivider(thickness = 1.dp, color = CarColors.Hairline)

            // 하단 3열 계기판 텔레메트리 스트립 (tabular-nums)
            val battText = state.status?.let {
                String.format("%.2f V", it.batteryMv / 1000.0)
            } ?: "--"
            val rssiText = if (state.phoneRssiAvg > -120) "${state.phoneRssiAvg} dBm" else "--"
            val pwrText = when {
                !state.connected -> "--"
                state.status?.keyPowerOn == true -> "ON"
                else -> "OFF"
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 12.dp, horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TelemetryCell(
                    label = "키 전원",
                    value = pwrText,
                    valueColor = when {
                        !state.connected -> CarColors.TextMuted
                        state.status?.keyPowerOn == true -> CarColors.StatusGreen
                        else -> CarColors.TextSecondary
                    },
                    modifier = Modifier.weight(1f)
                )
                VerticalHairline()
                TelemetryCell(
                    label = "신호 세기",
                    value = rssiText,
                    valueColor = if (state.phoneRssiAvg > -120) CarColors.TextPrimary else CarColors.TextMuted,
                    modifier = Modifier.weight(1f)
                )
                VerticalHairline()
                TelemetryCell(
                    label = "보드 전압",
                    value = battText,
                    valueColor = when {
                        state.status == null -> CarColors.TextMuted
                        state.status.lowBatteryWarn -> CarColors.StatusAmber
                        else -> CarColors.TextPrimary
                    },
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

@Composable
private fun TelemetryCell(
    label: String,
    value: String,
    valueColor: Color,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Text(
            text = label,
            color = CarColors.TextMuted,
            fontSize = 11.sp,
            fontWeight = FontWeight.Normal
        )
        Text(
            text = value,
            color = valueColor,
            style = TextStyle(
                fontFamily = FontFamily.Monospace,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                fontFeatureSettings = "tnum"
            )
        )
    }
}

@Composable
private fun VerticalHairline() {
    Box(
        modifier = Modifier
            .width(1.dp)
            .height(28.dp)
            .background(CarColors.Hairline)
    )
}
