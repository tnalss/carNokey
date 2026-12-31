package com.carnokey.app.ui

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Color as AndroidColor
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.carnokey.app.ble.CarBleManager
import com.carnokey.app.ble.CarUiState
import com.carnokey.app.protocol.CarNokeyProtocol.CarCommand
import com.carnokey.app.service.AutoKeyForegroundService
import kotlinx.coroutines.launch

/**
 * Graphite Dark 오토모티브 컬러 토큰
 */
object CarColors {
    val Bg = Color(0xFF0D0F12)
    val Surface = Color(0xFF16191F)
    val Control = Color(0xFF1E222A)
    val Hairline = Color.White.copy(alpha = 0.08f)

    val TextPrimary = Color(0xFFF3F5F8)
    val TextSecondary = Color(0xFF9AA3B2)
    val TextMuted = Color(0xFF636C7B)

    val EngineRed = Color(0xFFD9383A)
    val StatusGreen = Color(0xFF2EB872)
    val StatusAmber = Color(0xFFE09F3E)
}

private val CarDarkScheme = darkColorScheme(
    primary = CarColors.TextPrimary,
    onPrimary = CarColors.Bg,
    background = CarColors.Bg,
    onBackground = CarColors.TextPrimary,
    surface = CarColors.Surface,
    onSurface = CarColors.TextPrimary,
    surfaceVariant = CarColors.Control,
    onSurfaceVariant = CarColors.TextSecondary,
    error = CarColors.EngineRed
)

class MainActivity : ComponentActivity() {

    private var bleManagerState by mutableStateOf<CarBleManager?>(null)
    private var serviceBound = false

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as AutoKeyForegroundService.LocalBinder
            bleManagerState = binder.getBleManager()
            serviceBound = true
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            bleManagerState = null
            serviceBound = false
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results.values.all { it }) {
            startAndBindService()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)
        requestBlePermissionsAndStart()

        setContent {
            MaterialTheme(colorScheme = CarDarkScheme) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = CarColors.Bg
                ) {
                    val manager = bleManagerState
                    val state by manager?.uiState?.collectAsState()
                        ?: remember { mutableStateOf(CarUiState()) }

                    CarNokeyScreen(
                        state = state,
                        onConnectClick = { manager?.startScan() },
                        onToggleAutoKey = { manager?.setAutoKeyEnabled(it) },
                        onSendCommand = { manager?.sendCommand(it) }
                    )
                }
            }
        }
    }

    override fun onDestroy() {
        if (serviceBound) {
            unbindService(serviceConnection)
            serviceBound = false
        }
        super.onDestroy()
    }

    private fun requestBlePermissionsAndStart() {
        val perms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms.add(Manifest.permission.BLUETOOTH_SCAN)
            perms.add(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            perms.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        permissionLauncher.launch(perms.toTypedArray())
    }

    private fun startAndBindService() {
        val intent = Intent(this, AutoKeyForegroundService::class.java)
        ContextCompat.startForegroundService(this, intent)
        bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }
}

@Composable
private fun CarNokeyScreen(
    state: CarUiState,
    onConnectClick: () -> Unit,
    onToggleAutoKey: (Boolean) -> Unit,
    onSendCommand: (CarCommand) -> Unit
) {
    val haptic = LocalHapticFeedback.current
    var hintMessage by remember { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(CarColors.Bg)
            .systemBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // 1. 상단 헤더
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column {
                Text(
                    text = "SELTOS",
                    color = CarColors.TextPrimary,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 1.6.sp
                )
                Text(
                    text = "2020 · 디지털키",
                    color = CarColors.TextMuted,
                    fontSize = 12.sp
                )
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                // 연결 상태 라이브 도트 배지 (미연결 시 탭하면 재스캔)
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = CarColors.Surface,
                    border = BorderStroke(1.dp, CarColors.Hairline),
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .clickable(enabled = !state.connected) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onConnectClick()
                        }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(
                                    when {
                                        state.connected -> CarColors.StatusGreen
                                        state.scanning -> CarColors.StatusAmber
                                        else -> CarColors.TextMuted
                                    }
                                )
                        )
                        Text(
                            text = when {
                                state.connected -> "연결됨"
                                state.scanning -> "검색 중"
                                else -> "재연결"
                            },
                            color = if (state.connected) CarColors.TextPrimary else CarColors.TextSecondary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }

                // 상태 갱신(PING) 아이콘 버튼
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = CarColors.Surface,
                    border = BorderStroke(1.dp, CarColors.Hairline),
                    modifier = Modifier
                        .size(36.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .clickable(enabled = state.connected) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onSendCommand(CarCommand.PING)
                        }
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = CarIcons.Refresh,
                            contentDescription = "상태 갱신",
                            tint = if (state.connected) CarColors.TextSecondary else CarColors.TextMuted,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
            }
        }

        // 테스트 PSK 사용 시에만 표시되는 절제된 경고 라인
        if (state.usingTestPsk) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = CarColors.StatusAmber.copy(alpha = 0.10f),
                border = BorderStroke(1.dp, CarColors.StatusAmber.copy(alpha = 0.30f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = CarIcons.ShieldAlert,
                        contentDescription = null,
                        tint = CarColors.StatusAmber,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = "테스트용 기본 PSK 적용 중 — 실차 전 키를 교체하세요",
                        color = CarColors.StatusAmber,
                        fontSize = 12.sp
                    )
                }
            }
        }

        // 2. 셀토스 히어로 스테이지 + 텔레메트리 스트립
        SeltosHeroStage(state = state)

        // 3. 메인 액션 1행: 문 열림 (오프화이트 주 액션) / 문 잠금 (다크 서피스)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            PrimaryKeyButton(
                label = "문 열림",
                icon = CarIcons.Unlock,
                enabled = state.connected,
                inverted = true,
                onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    hintMessage = ""
                    onSendCommand(CarCommand.UNLOCK)
                },
                modifier = Modifier.weight(1f)
            )
            PrimaryKeyButton(
                label = "문 잠금",
                icon = CarIcons.Lock,
                enabled = state.connected,
                inverted = false,
                onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    hintMessage = ""
                    onSendCommand(CarCommand.LOCK)
                },
                modifier = Modifier.weight(1f)
            )
        }

        // 4. 메인 액션 2행: 길게 눌러 원격시동 (1.2초 프레스-앤-홀드)
        HoldToStartButton(
            enabled = state.connected,
            onTriggered = {
                hintMessage = ""
                onSendCommand(CarCommand.REMOTE_START)
            },
            onShortTap = {
                hintMessage = "1.2초 길게 누르면 원격시동이 실행됩니다"
            }
        )

        // 5. 오토 폰키 & 보조 제어 통합 패널
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = CarColors.Surface,
            border = BorderStroke(1.dp, CarColors.Hairline),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                // 오토 폰키 토글 행
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(
                            imageVector = CarIcons.Radar,
                            contentDescription = null,
                            tint = if (state.autoKeyEnabled) CarColors.TextPrimary else CarColors.TextMuted,
                            modifier = Modifier.size(18.dp)
                        )
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = "오토 폰키",
                                color = CarColors.TextPrimary,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Medium
                            )
                            Text(
                                text = "열림 ${state.unlockRssiThreshold} dBm · 잠금 ${state.lockRssiThreshold} dBm",
                                color = CarColors.TextMuted,
                                fontSize = 12.sp,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                    }

                    Switch(
                        checked = state.autoKeyEnabled,
                        onCheckedChange = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onToggleAutoKey(it)
                        },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = CarColors.Bg,
                            checkedTrackColor = CarColors.TextPrimary,
                            uncheckedThumbColor = CarColors.TextSecondary,
                            uncheckedTrackColor = CarColors.Control,
                            uncheckedBorderColor = CarColors.Hairline
                        )
                    )
                }

                HorizontalDivider(thickness = 1.dp, color = CarColors.Hairline)

                // 보조 제어 3열 (전원 ON / 전원 OFF / 트렁크)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    SecondaryActionCell(
                        label = "전원 ON",
                        icon = CarIcons.KeyPower,
                        enabled = state.connected,
                        active = state.connected && state.status?.keyPowerOn == true,
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onSendCommand(CarCommand.KEY_POWER_ON)
                        },
                        modifier = Modifier.weight(1f)
                    )
                    SecondaryActionCell(
                        label = "전원 OFF",
                        icon = CarIcons.KeyPower,
                        enabled = state.connected,
                        active = false,
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onSendCommand(CarCommand.KEY_POWER_OFF)
                        },
                        modifier = Modifier.weight(1f)
                    )
                    SecondaryActionCell(
                        label = "트렁크",
                        icon = CarIcons.Trunk,
                        enabled = state.connected,
                        active = false,
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onSendCommand(CarCommand.TRUNK)
                        },
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }

        // 6. 하단 메타 라인 (최근 실행 결과 / 힌트)
        val footerText = when {
            hintMessage.isNotBlank() -> hintMessage
            state.lastMessage.isNotBlank() -> state.lastMessage
            else -> "로컬 HMAC-SHA256 암호화 채널"
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 4.dp, bottom = 8.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = footerText,
                color = CarColors.TextMuted,
                fontSize = 12.sp
            )
        }
    }
}

@Composable
private fun PrimaryKeyButton(
    label: String,
    icon: ImageVector,
    enabled: Boolean,
    inverted: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val bgColor = when {
        !enabled -> CarColors.Surface
        inverted -> CarColors.TextPrimary
        else -> CarColors.Control
    }
    val fgColor = when {
        !enabled -> CarColors.TextMuted
        inverted -> CarColors.Bg
        else -> CarColors.TextPrimary
    }
    val border = if (inverted && enabled) null else BorderStroke(1.dp, CarColors.Hairline)

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = bgColor,
        border = border,
        modifier = modifier
            .height(60.dp)
            .clip(RoundedCornerShape(14.dp))
            .clickable(enabled = enabled, onClick = onClick)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = fgColor,
                modifier = Modifier.size(18.dp)
            )
            Spacer(modifier = Modifier.width(10.dp))
            Text(
                text = label,
                color = fgColor,
                fontSize = 16.sp,
                fontWeight = FontWeight.Medium
            )
        }
    }
}

@Composable
private fun HoldToStartButton(
    enabled: Boolean,
    onTriggered: () -> Unit,
    onShortTap: () -> Unit
) {
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val progress = remember { Animatable(0f) }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = CarColors.Surface,
        border = BorderStroke(
            width = 1.dp,
            color = if (enabled) CarColors.EngineRed.copy(alpha = 0.45f) else CarColors.Hairline
        ),
        modifier = Modifier
            .fillMaxWidth()
            .height(56.dp)
            .clip(RoundedCornerShape(14.dp))
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                detectTapGestures(
                    onPress = {
                        val animJob = scope.launch {
                            progress.snapTo(0f)
                            progress.animateTo(
                                targetValue = 1f,
                                animationSpec = tween(durationMillis = 1200, easing = LinearEasing)
                            )
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            onTriggered()
                            progress.snapTo(0f)
                        }
                        tryAwaitRelease()
                        if (animJob.isActive) {
                            animJob.cancel()
                            val held = progress.value
                            scope.launch {
                                progress.animateTo(0f, tween(durationMillis = 180))
                            }
                            if (held < 0.95f) onShortTap()
                        }
                    }
                )
            }
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            // 홀드 진행률 채움 바
            if (progress.value > 0f) {
                Box(
                    modifier = Modifier
                        .fillMaxHeight()
                        .fillMaxWidth(progress.value)
                        .background(CarColors.EngineRed.copy(alpha = 0.28f))
                )
            }

            Row(
                modifier = Modifier.fillMaxSize(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center
            ) {
                Icon(
                    imageVector = CarIcons.EngineStart,
                    contentDescription = null,
                    tint = if (enabled) CarColors.EngineRed else CarColors.TextMuted,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(10.dp))
                Text(
                    text = if (progress.value > 0.05f) "유지 중..." else "길게 눌러 원격시동",
                    color = if (enabled) CarColors.TextPrimary else CarColors.TextMuted,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium
                )
            }
        }
    }
}

@Composable
private fun SecondaryActionCell(
    label: String,
    icon: ImageVector,
    enabled: Boolean,
    active: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val bgColor = if (active) CarColors.StatusGreen.copy(alpha = 0.14f) else CarColors.Control
    val fgColor = when {
        !enabled -> CarColors.TextMuted
        active -> CarColors.StatusGreen
        else -> CarColors.TextSecondary
    }
    val borderColor = if (active) CarColors.StatusGreen.copy(alpha = 0.38f) else CarColors.Hairline

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = bgColor,
        border = BorderStroke(1.dp, borderColor),
        modifier = modifier
            .height(52.dp)
            .clip(RoundedCornerShape(12.dp))
            .clickable(enabled = enabled, onClick = onClick)
    ) {
        Column(
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.fillMaxSize()
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = fgColor,
                modifier = Modifier.size(16.dp)
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = label,
                color = fgColor,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium
            )
        }
    }
}
