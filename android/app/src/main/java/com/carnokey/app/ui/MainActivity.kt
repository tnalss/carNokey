package com.carnokey.app.ui

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.carnokey.app.R
import com.carnokey.app.ble.CarBleManager
import com.carnokey.app.ble.CarUiState
import com.carnokey.app.protocol.CarNokeyProtocol
import com.carnokey.app.protocol.CarNokeyProtocol.CarCommand
import com.carnokey.app.protocol.CarNokeyProtocol.CarState
import com.carnokey.app.service.AutoKeyForegroundService
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * 순수 다크 스튜디오 오토모티브 컬러 토큰 (#090B0E 기반)
 */
object CarColors {
    val Bg = Color(0xFF090B0E)
    val Sheet = Color(0xFF12151A)
    val Surface = Color(0xFF151920)
    val Control = Color(0xFF1C2029)
    val Hairline = Color.White.copy(alpha = 0.08f)

    val TextPrimary = Color(0xFFF3F5F8)
    val TextSecondary = Color(0xFF9AA3B2)
    val TextMuted = Color(0xFF626B7A)

    val EngineRed = Color(0xFFD9383A)
    val StatusGreen = Color(0xFF2EB872)
    val StatusAmber = Color(0xFFE09F3E)
}

private val CarDarkScheme = darkColorScheme(
    primary = CarColors.TextPrimary,
    onPrimary = CarColors.Bg,
    background = CarColors.Bg,
    onBackground = CarColors.TextPrimary,
    surface = CarColors.Sheet,
    onSurface = CarColors.TextPrimary,
    surfaceVariant = CarColors.Control,
    onSurfaceVariant = CarColors.TextSecondary,
    error = CarColors.EngineRed
)

class MainActivity : ComponentActivity() {

    private var bleManagerState by mutableStateOf<CarBleManager?>(null)
    private var batteryOptIgnored by mutableStateOf(true)
    private var serviceBound = false

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as AutoKeyForegroundService.LocalBinder
            bleManagerState = binder.getBleManager()
            bleManagerState?.boostScanIfDisconnected()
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
        val coreGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            results[Manifest.permission.BLUETOOTH_SCAN] == true &&
                results[Manifest.permission.BLUETOOTH_CONNECT] == true
        } else {
            results[Manifest.permission.ACCESS_FINE_LOCATION] == true
        }
        if (coreGranted) {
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
                        batteryOptIgnored = batteryOptIgnored,
                        onConnectClick = { manager?.reconnect() },
                        onSendCommand = { manager?.sendCommand(it) },
                        onSaveSettings = { auto, unlockRssi, lockRssi, unlockHoldSec, lockHoldSec ->
                            manager?.saveSettings(auto, unlockRssi, lockRssi, unlockHoldSec, lockHoldSec, usePhoneRssi = true)
                        },
                        onSetValetMinutes = { mins -> manager?.setValetMinutes(mins) }
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        batteryOptIgnored = pm?.isIgnoringBatteryOptimizations(packageName) ?: true
        bleManagerState?.boostScanIfDisconnected()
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
            perms.add(Manifest.permission.BLUETOOTH_ADVERTISE)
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CarNokeyScreen(
    state: CarUiState,
    batteryOptIgnored: Boolean,
    onConnectClick: () -> Unit,
    onSendCommand: (CarCommand) -> Unit,
    onSaveSettings: (
        autoEnabled: Boolean,
        unlockRssi: Int,
        lockRssi: Int,
        unlockHoldSec: Int,
        lockHoldSec: Int
    ) -> Unit,
    onSetValetMinutes: (Int) -> Unit
) {
    val haptic = LocalHapticFeedback.current
    var showSettings by remember { mutableStateOf(false) }
    var hintMessage by remember { mutableStateOf("") }

    val carState = state.status?.state ?: CarState.LOCKED_IDLE
    val valetActive = state.valetMinutesRemaining > 0
    val isUnlocked = state.connected && (carState == CarState.UNLOCKED_READY || carState == CarState.DRIVING)
    val isRemoteStarting = state.connected && carState == CarState.REMOTE_STARTING

    val dotColor = when {
        !state.connected && state.scanning -> CarColors.StatusAmber
        !state.connected -> CarColors.TextMuted
        isRemoteStarting -> CarColors.EngineRed
        valetActive -> CarColors.StatusAmber
        isUnlocked -> CarColors.StatusGreen
        else -> CarColors.TextSecondary
    }

    val statusLabel = when {
        !state.connected -> state.statusText
        isRemoteStarting -> "원격시동 중"
        valetActive -> "발렛 ${state.valetMinutesRemaining}분"
        else -> carState.label
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(CarColors.Bg)
            .systemBarsPadding()
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 24.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            // 1. 미니멀 상단 헤더 (테두리 박스 0개)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(enabled = !state.connected) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onConnectClick()
                        }
                        .padding(vertical = 4.dp, horizontal = 2.dp)
                ) {
                    Text(
                        text = "Seltos",
                        color = CarColors.TextPrimary,
                        fontSize = 28.sp,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = (-0.4).sp
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(dotColor)
                        )
                        Text(
                            text = statusLabel,
                            color = CarColors.TextSecondary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Normal
                        )
                    }
                }

                // 테두리 없는 설정(거리 튜닝·발렛·진단) 아이콘 버튼
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .clickable {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            showSettings = true
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = CarIcons.Settings,
                        contentDescription = "설정",
                        tint = CarColors.TextSecondary,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }

            // 2. 셀토스 스튜디오 렌더링 히어로 (배경 #090B0E와 완벽히 하나가 됨)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                if (state.usingTestPsk) {
                    Text(
                        text = "테스트용 기본 키 사용 중",
                        color = CarColors.StatusAmber,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(bottom = 8.dp)
                    )
                } else if (state.status?.lowBatteryWarn == true) {
                    Text(
                        text = "키 보드 전압 낮음 · 설정에서 확인",
                        color = CarColors.StatusAmber,
                        fontSize = 12.sp,
                        modifier = Modifier
                            .padding(bottom = 8.dp)
                            .clickable { showSettings = true }
                    )
                }

                Image(
                    painter = painterResource(id = R.drawable.seltos_hero),
                    contentDescription = "2020 기아 셀토스",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxWidth()
                        .alpha(if (state.connected) 1f else 0.72f)
                )
            }

            // 3. 하단 순정급 컨트롤 영역
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                // 3열 원형/스퀴클 퀵 액션: 열림 · 잠금 · 발렛
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    QuickActionTile(
                        label = "열림",
                        icon = CarIcons.Unlock,
                        enabled = state.connected,
                        active = isUnlocked && !valetActive,
                        accentColor = CarColors.StatusGreen,
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            hintMessage = ""
                            onSendCommand(CarCommand.UNLOCK)
                        },
                        modifier = Modifier.weight(1f)
                    )
                    QuickActionTile(
                        label = "잠금",
                        icon = CarIcons.Lock,
                        enabled = state.connected,
                        active = state.connected && carState == CarState.LOCKED_IDLE && !valetActive,
                        accentColor = CarColors.TextPrimary,
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            hintMessage = ""
                            onSendCommand(CarCommand.LOCK)
                        },
                        modifier = Modifier.weight(1f)
                    )
                    QuickActionTile(
                        label = if (valetActive) "${state.valetMinutesRemaining}분" else "발렛",
                        icon = CarIcons.Valet,
                        enabled = state.connected,
                        active = valetActive,
                        accentColor = CarColors.StatusAmber,
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            hintMessage = ""
                            if (valetActive) {
                                onSetValetMinutes(0)
                            } else {
                                onSetValetMinutes(30)
                            }
                        },
                        modifier = Modifier.weight(1f)
                    )
                }

                // 1.2초 길게 눌러 원격시동 바
                HoldToStartBar(
                    enabled = state.connected,
                    onTriggered = {
                        hintMessage = ""
                        onSendCommand(CarCommand.REMOTE_START)
                    },
                    onShortTap = {
                        hintMessage = "1.2초 길게 누르면 시동이 걸립니다"
                    }
                )

                // 하단 순수 상태 표시 1줄 (클릭 시 설정으로 이동하지 않음 — 설정은 우측 상단 아이콘 전용)
                val footerText = when {
                    hintMessage.isNotBlank() -> hintMessage
                    state.lastMessage.isNotBlank() -> state.lastMessage
                    state.autoKeyEnabled -> "자동 열림·잠금 켜짐"
                    else -> "자동 열림·잠금 꺼짐"
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 6.dp),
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
    }

    if (showSettings) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showSettings = false },
            sheetState = sheetState,
            containerColor = CarColors.Sheet,
            contentColor = CarColors.TextPrimary,
            shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
        ) {
            SettingsSheetContent(
                state = state,
                batteryOptIgnored = batteryOptIgnored,
                onSendCommand = onSendCommand,
                onSaveSettings = onSaveSettings,
                onSetValetMinutes = onSetValetMinutes
            )
        }
    }
}

@Composable
private fun QuickActionTile(
    label: String,
    icon: ImageVector,
    enabled: Boolean,
    active: Boolean,
    accentColor: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val bgColor = when {
        !enabled -> CarColors.Surface.copy(alpha = 0.6f)
        active -> accentColor.copy(alpha = 0.14f)
        else -> CarColors.Surface
    }
    val fgColor = when {
        !enabled -> CarColors.TextMuted
        active -> accentColor
        else -> CarColors.TextPrimary
    }
    val borderColor = if (active && enabled) accentColor.copy(alpha = 0.40f) else CarColors.Hairline

    Surface(
        shape = RoundedCornerShape(18.dp),
        color = bgColor,
        border = BorderStroke(1.dp, borderColor),
        modifier = modifier
            .height(84.dp)
            .clip(RoundedCornerShape(18.dp))
            .clickable(enabled = enabled, onClick = onClick)
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = fgColor,
                modifier = Modifier.size(22.dp)
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = label,
                color = if (enabled) CarColors.TextSecondary else CarColors.TextMuted,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium
            )
        }
    }
}

@Composable
private fun HoldToStartBar(
    enabled: Boolean,
    onTriggered: () -> Unit,
    onShortTap: () -> Unit
) {
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val progress = remember { Animatable(0f) }

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = CarColors.Surface,
        border = BorderStroke(
            width = 1.dp,
            color = if (enabled) CarColors.EngineRed.copy(alpha = 0.42f) else CarColors.Hairline
        ),
        modifier = Modifier
            .fillMaxWidth()
            .height(60.dp)
            .clip(RoundedCornerShape(16.dp))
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
private fun SettingsSheetContent(
    state: CarUiState,
    batteryOptIgnored: Boolean,
    onSendCommand: (CarCommand) -> Unit,
    onSaveSettings: (
        autoEnabled: Boolean,
        unlockRssi: Int,
        lockRssi: Int,
        unlockHoldSec: Int,
        lockHoldSec: Int
    ) -> Unit,
    onSetValetMinutes: (Int) -> Unit
) {
    val haptic = LocalHapticFeedback.current
    val context = LocalContext.current
    var draftAuto by remember { mutableStateOf(state.autoKeyEnabled) }
    var draftUnlock by remember { mutableFloatStateOf(state.unlockRssiThreshold.toFloat()) }
    var draftLock by remember { mutableFloatStateOf(state.lockRssiThreshold.toFloat()) }
    var draftUnlockHold by remember { mutableIntStateOf(state.unlockHoldSec) }
    var draftLockHold by remember { mutableIntStateOf(state.lockHoldSec) }
    var savedNotice by remember { mutableStateOf(false) }

    LaunchedEffect(
        state.autoKeyEnabled,
        state.unlockRssiThreshold,
        state.lockRssiThreshold,
        state.unlockHoldSec,
        state.lockHoldSec
    ) {
        draftAuto = state.autoKeyEnabled
        draftUnlock = state.unlockRssiThreshold.toFloat()
        draftLock = state.lockRssiThreshold.toFloat()
        draftUnlockHold = state.unlockHoldSec
        draftLockHold = state.lockHoldSec
    }

    val liveRssi = if (state.connected) state.phoneRssiAvg else -127
    val hasLiveRssi = liveRssi > -120

    val unlockInt = draftUnlock.roundToInt().coerceIn(CarBleManager.APP_UNLOCK_MIN, CarBleManager.APP_UNLOCK_MAX)
    val maxAllowedLock = (unlockInt - CarBleManager.APP_HYST_MIN_GAP).coerceAtMost(CarBleManager.APP_LOCK_MAX)
    val lockInt = draftLock.roundToInt().coerceIn(CarBleManager.APP_LOCK_MIN, maxAllowedLock)

    fun setUnlockValue(v: Int) {
        val u = v.coerceIn(CarBleManager.APP_UNLOCK_MIN, CarBleManager.APP_UNLOCK_MAX)
        draftUnlock = u.toFloat()
        val maxL = (u - CarBleManager.APP_HYST_MIN_GAP).coerceAtMost(CarBleManager.APP_LOCK_MAX)
        if (draftLock > maxL) draftLock = maxL.toFloat()
        savedNotice = false
    }

    fun setLockValue(v: Int) {
        val maxL = (unlockInt - CarBleManager.APP_HYST_MIN_GAP).coerceAtMost(CarBleManager.APP_LOCK_MAX)
        draftLock = v.coerceIn(CarBleManager.APP_LOCK_MIN, maxL).toFloat()
        savedNotice = false
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .navigationBarsPadding()
            .padding(horizontal = 24.dp)
            .padding(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp)
    ) {
        // 1. 헤더
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "설정",
                fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold,
                color = CarColors.TextPrimary
            )
            Text(
                text = if (hasLiveRssi) "현재 $liveRssi dBm" else "미연결",
                style = TextStyle(
                    fontFamily = FontFamily.Monospace,
                    fontSize = 13.sp,
                    fontFeatureSettings = "tnum"
                ),
                color = if (hasLiveRssi) CarColors.StatusGreen else CarColors.TextMuted
            )
        }

        // 2. 자동 열림·잠금 스위치
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("자동 열림·잠금", fontSize = 15.sp, fontWeight = FontWeight.Medium)
                Text("가까워지면 열림 · 멀어지면 잠금", fontSize = 12.sp, color = CarColors.TextMuted)
            }
            Switch(
                checked = draftAuto,
                onCheckedChange = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    draftAuto = it
                    savedNotice = false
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

        if (!batteryOptIgnored) {
            SmallChipButton(
                text = "백그라운드 절전 제외 설정 (권장)",
                enabled = true,
                highlighted = true,
                onClick = {
                    try {
                        val intent = Intent(
                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:${context.packageName}")
                        )
                        context.startActivity(intent)
                    } catch (_: Exception) {
                        context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                    }
                },
                modifier = Modifier.fillMaxWidth()
            )
        }

        // 3. 열림 거리 (-95 ~ -45 dBm)
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("열림 거리", fontSize = 13.sp, color = CarColors.TextSecondary)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    SmallChipButton(
                        text = "-",
                        enabled = unlockInt > CarBleManager.APP_UNLOCK_MIN,
                        onClick = { setUnlockValue(unlockInt - 1) },
                        modifier = Modifier.width(34.dp)
                    )
                    Text(
                        text = "$unlockInt dBm",
                        style = TextStyle(
                            fontFamily = FontFamily.Monospace,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            fontFeatureSettings = "tnum"
                        ),
                        color = CarColors.TextPrimary
                    )
                    SmallChipButton(
                        text = "+",
                        enabled = unlockInt < CarBleManager.APP_UNLOCK_MAX,
                        onClick = { setUnlockValue(unlockInt + 1) },
                        modifier = Modifier.width(34.dp)
                    )
                    SmallChipButton(
                        text = "현재 위치",
                        enabled = hasLiveRssi,
                        onClick = { setUnlockValue(liveRssi) }
                    )
                }
            }
            Slider(
                value = draftUnlock,
                onValueChange = { setUnlockValue(it.roundToInt()) },
                valueRange = CarBleManager.APP_UNLOCK_MIN.toFloat()..CarBleManager.APP_UNLOCK_MAX.toFloat(),
                colors = SliderDefaults.colors(
                    thumbColor = CarColors.TextPrimary,
                    activeTrackColor = CarColors.TextPrimary,
                    inactiveTrackColor = CarColors.Control
                )
            )
        }

        // 4. 잠금 거리 (-105 ~ -55 dBm)
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("잠금 거리", fontSize = 13.sp, color = CarColors.TextSecondary)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    SmallChipButton(
                        text = "-",
                        enabled = lockInt > CarBleManager.APP_LOCK_MIN,
                        onClick = { setLockValue(lockInt - 1) },
                        modifier = Modifier.width(34.dp)
                    )
                    Text(
                        text = "$lockInt dBm",
                        style = TextStyle(
                            fontFamily = FontFamily.Monospace,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            fontFeatureSettings = "tnum"
                        ),
                        color = CarColors.TextPrimary
                    )
                    SmallChipButton(
                        text = "+",
                        enabled = lockInt < maxAllowedLock,
                        onClick = { setLockValue(lockInt + 1) },
                        modifier = Modifier.width(34.dp)
                    )
                    SmallChipButton(
                        text = "현재 위치",
                        enabled = hasLiveRssi,
                        onClick = { setLockValue(liveRssi) }
                    )
                }
            }
            Slider(
                value = draftLock,
                onValueChange = { setLockValue(it.roundToInt()) },
                valueRange = CarBleManager.APP_LOCK_MIN.toFloat()..CarBleManager.APP_LOCK_MAX.toFloat(),
                colors = SliderDefaults.colors(
                    thumbColor = CarColors.TextPrimary,
                    activeTrackColor = CarColors.TextSecondary,
                    inactiveTrackColor = CarColors.Control
                )
            )
        }

        // 5. 반응 시간 (1줄 2그룹)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text("열림 반응", fontSize = 12.sp, color = CarColors.TextSecondary)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(1, 2, 3).forEach { sec ->
                        SmallChipButton(
                            text = "${sec}초",
                            enabled = true,
                            highlighted = draftUnlockHold == sec,
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                draftUnlockHold = sec
                                savedNotice = false
                            },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text("잠금 대기", fontSize = 12.sp, color = CarColors.TextSecondary)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(3, 5, 10).forEach { sec ->
                        SmallChipButton(
                            text = "${sec}초",
                            enabled = true,
                            highlighted = draftLockHold == sec,
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                draftLockHold = sec
                                savedNotice = false
                            },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
        }

        // 6. 저장 버튼
        Button(
            onClick = {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onSaveSettings(draftAuto, unlockInt, lockInt, draftUnlockHold, draftLockHold)
                savedNotice = true
            },
            enabled = !state.savingConfig,
            shape = RoundedCornerShape(12.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = CarColors.TextPrimary,
                contentColor = CarColors.Bg,
                disabledContainerColor = CarColors.Control,
                disabledContentColor = CarColors.TextMuted
            ),
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
        ) {
            Text(
                text = when {
                    state.savingConfig -> "저장 중..."
                    savedNotice -> "저장 완료"
                    else -> "저장"
                },
                fontWeight = FontWeight.Medium,
                fontSize = 14.sp
            )
        }

        HorizontalDivider(thickness = 1.dp, color = CarColors.Hairline)

        // 7. 발렛 타이머
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("발렛 · 키 유지", fontSize = 14.sp, fontWeight = FontWeight.Medium)
                if (state.connected && state.valetMinutesRemaining > 0) {
                    Text(
                        text = "${state.valetMinutesRemaining}분 남음",
                        fontSize = 12.sp,
                        color = CarColors.StatusAmber
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                val options = listOf(0 to "해제", 10 to "10분", 30 to "30분", 60 to "60분")
                options.forEach { (mins, text) ->
                    val selected = if (mins == 0) {
                        state.connected && state.valetMinutesRemaining == 0
                    } else {
                        state.connected && state.valetMinutesRemaining in (mins - 9)..mins
                    }
                    SmallChipButton(
                        text = text,
                        enabled = state.connected,
                        highlighted = selected,
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onSetValetMinutes(mins)
                        },
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }

        HorizontalDivider(thickness = 1.dp, color = CarColors.Hairline)

        // 8. 장치 진단 (미연결 시 3개 모두 "--")
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("장치 진단", fontSize = 14.sp, fontWeight = FontWeight.Medium, color = CarColors.TextSecondary)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                DiagItem("키 전원", if (!state.connected) "--" else if (state.status?.keyPowerOn == true) "ON" else "OFF")
                DiagItem("보드 전압", if (!state.connected) "--" else state.status?.let { String.format("%.2f V", it.batteryMv / 1000.0) } ?: "--")
                DiagItem("신호 세기", if (!state.connected || !hasLiveRssi) "--" else "$liveRssi dBm")
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                SmallChipButton(
                    text = "갱신",
                    enabled = state.connected,
                    onClick = { onSendCommand(CarCommand.PING) },
                    modifier = Modifier.weight(1f)
                )
                SmallChipButton(
                    text = "전원 ON",
                    enabled = state.connected,
                    onClick = { onSendCommand(CarCommand.KEY_POWER_ON) },
                    modifier = Modifier.weight(1f)
                )
                SmallChipButton(
                    text = "전원 OFF",
                    enabled = state.connected,
                    onClick = { onSendCommand(CarCommand.KEY_POWER_OFF) },
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

@Composable
private fun DiagItem(label: String, value: String) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, fontSize = 11.sp, color = CarColors.TextMuted)
        Text(
            text = value,
            style = TextStyle(
                fontFamily = FontFamily.Monospace,
                fontSize = 13.sp,
                fontFeatureSettings = "tnum"
            ),
            color = CarColors.TextPrimary
        )
    }
}

@Composable
private fun SmallChipButton(
    text: String,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    highlighted: Boolean = false
) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = if (highlighted) CarColors.TextPrimary.copy(alpha = 0.14f) else CarColors.Control,
        border = BorderStroke(
            1.dp,
            if (highlighted) CarColors.TextPrimary.copy(alpha = 0.36f) else CarColors.Hairline
        ),
        modifier = modifier
            .height(34.dp)
            .clip(RoundedCornerShape(8.dp))
            .clickable(enabled = enabled, onClick = onClick)
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.padding(horizontal = 6.dp)
        ) {
            Text(
                text = text,
                fontSize = 12.sp,
                maxLines = 1,
                softWrap = false,
                color = when {
                    !enabled -> CarColors.TextMuted
                    highlighted -> CarColors.TextPrimary
                    else -> CarColors.TextSecondary
                },
                fontWeight = if (highlighted) FontWeight.SemiBold else FontWeight.Medium
            )
        }
    }
}
