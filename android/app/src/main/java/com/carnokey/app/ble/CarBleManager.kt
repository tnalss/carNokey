package com.carnokey.app.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import com.carnokey.app.BuildConfig
import com.carnokey.app.protocol.CarNokeyProtocol
import com.carnokey.app.protocol.CarNokeyProtocol.CarCommand
import com.carnokey.app.protocol.CarNokeyProtocol.CarState
import com.carnokey.app.protocol.CarNokeyProtocol.ChallengePacket
import com.carnokey.app.protocol.CarNokeyProtocol.StatusPacket
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.ArrayDeque
import java.util.UUID

data class CarUiState(
    val connected: Boolean = false,
    val scanning: Boolean = false,
    val statusText: String = "연결 대기",
    val autoKeyEnabled: Boolean = true,
    val unlockRssiThreshold: Int = CarBleManager.DEFAULT_UNLOCK_RSSI,
    val lockRssiThreshold: Int = CarBleManager.DEFAULT_LOCK_RSSI,
    val unlockHoldSec: Int = CarBleManager.DEFAULT_UNLOCK_HOLD_SEC,
    val lockHoldSec: Int = CarBleManager.DEFAULT_LOCK_HOLD_SEC,
    val usePhoneRssi: Boolean = true,
    val autoUnlockArmed: Boolean = false,
    val autoHint: String = "",
    val valetMinutesRemaining: Int = 0,
    val configSynced: Boolean = false,
    val savingConfig: Boolean = false,
    val phoneRssiAvg: Int = -127,
    val status: StatusPacket? = null,
    val lastMessage: String = "",
    val usingTestPsk: Boolean = BuildConfig.USING_TEST_PSK
)

private sealed class PendingAction {
    data class Command(val cmd: CarCommand) : PendingAction()
    data class Config(
        val autoEnabled: Boolean,
        val unlockRssiDbm: Int,
        val lockRssiDbm: Int,
        val valetMin: Int
    ) : PendingAction()
}

/**
 * BLE 스캔 · 연결 · Challenge-Response 인증 큐 · 앱 정밀 자동 열림/잠금(보드 끊김 25초 백업) 관리자
 */
@SuppressLint("MissingPermission")
class CarBleManager(private val context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val adapter: BluetoothAdapter? get() = bluetoothManager.adapter
    private val mainHandler = Handler(Looper.getMainLooper())

    private val psk: ByteArray = CarNokeyProtocol.hexToBytes(BuildConfig.CARNOKEY_PSK_HEX)

    private var gatt: BluetoothGatt? = null
    private var challengeChar: BluetoothGattCharacteristic? = null
    private var commandChar: BluetoothGattCharacteristic? = null
    private var statusChar: BluetoothGattCharacteristic? = null
    private var configChar: BluetoothGattCharacteristic? = null

    private var latestChallenge: ChallengePacket? = null
    private val pendingActions = ArrayDeque<PendingAction>()
    private var waitingAck = false
    private val rssiSamples = ArrayDeque<Int>()
    private val enableNotifyQueue = ArrayDeque<BluetoothGattCharacteristic>()

    // 앱 정밀 자동 열림·잠금 상태 추적
    private var disconnectedOnceAfterConnect = false
    private var unlockCondSinceMs = 0L
    private var lockCondSinceMs = 0L
    private var armFarCondSinceMs = 0L
    private var lastAutoActionMs = 0L
    private var boardBackupSynced = false

    private val _uiState = MutableStateFlow(loadInitialUiState())
    val uiState: StateFlow<CarUiState> = _uiState.asStateFlow()

    private fun loadInitialUiState(): CarUiState {
        val auto = prefs.getBoolean(KEY_AUTO_ENABLED, true)
        val unlock = prefs.getInt(KEY_UNLOCK_RSSI, DEFAULT_UNLOCK_RSSI)
            .coerceIn(APP_UNLOCK_MIN, APP_UNLOCK_MAX)
        val maxLock = (unlock - APP_HYST_MIN_GAP).coerceAtMost(APP_LOCK_MAX)
        val lock = prefs.getInt(KEY_LOCK_RSSI, DEFAULT_LOCK_RSSI)
            .coerceIn(APP_LOCK_MIN, maxLock)
        val unlockHold = prefs.getInt(KEY_UNLOCK_HOLD_SEC, DEFAULT_UNLOCK_HOLD_SEC)
            .coerceIn(1, 3)
        val lockHold = prefs.getInt(KEY_LOCK_HOLD_SEC, DEFAULT_LOCK_HOLD_SEC)
            .let { if (it in listOf(3, 5, 10)) it else DEFAULT_LOCK_HOLD_SEC }
        val usePhone = prefs.getBoolean(KEY_USE_PHONE_RSSI, true)

        return CarUiState(
            autoKeyEnabled = auto,
            unlockRssiThreshold = unlock,
            lockRssiThreshold = lock,
            unlockHoldSec = unlockHold,
            lockHoldSec = lockHold,
            usePhoneRssi = usePhone,
            autoUnlockArmed = false,
            autoHint = if (auto) "차량 연결 대기 중" else "수동 모드"
        )
    }

    private fun activeRssi(state: CarUiState): Int {
        return if (state.usePhoneRssi) {
            state.phoneRssiAvg
        } else {
            state.status?.rssiAvg ?: -127
        }
    }

    private val rssiPollRunnable = object : Runnable {
        override fun run() {
            val activeGatt = gatt
            if (activeGatt != null && _uiState.value.connected) {
                activeGatt.readRemoteRssi()
                evaluateAppAutoKey()
                val nextDelay = if (_uiState.value.autoKeyEnabled) RSSI_POLL_AUTO_MS else RSSI_POLL_MANUAL_MS
                mainHandler.postDelayed(this, nextDelay)
            }
        }
    }

    private val rescanRunnable = Runnable {
        if (!_uiState.value.connected && gatt == null) {
            startScan(forceRestart = true)
        }
    }

    private val boostTimeoutRunnable = Runnable {
        if (!_uiState.value.connected && _uiState.value.scanning) {
            startScan(forceRestart = true, highPower = false)
        }
    }

    private val connectTimeoutRunnable = Runnable {
        if (!_uiState.value.connected) {
            closeGattLocked()
            _uiState.update {
                it.copy(
                    connected = false,
                    savingConfig = false,
                    configSynced = false,
                    phoneRssiAvg = -127,
                    status = null,
                    valetMinutesRemaining = 0,
                    statusText = "검색 중",
                    autoHint = if (it.autoKeyEnabled) "차량 연결 대기 중" else "수동 모드"
                )
            }
            scheduleRescan(1500L)
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            mainHandler.removeCallbacks(rescanRunnable)
            mainHandler.removeCallbacks(boostTimeoutRunnable)
            stopScan()
            closeGattLocked()
            _uiState.update { it.copy(statusText = "연결 중") }
            mainHandler.removeCallbacks(connectTimeoutRunnable)
            mainHandler.postDelayed(connectTimeoutRunnable, CONNECT_TIMEOUT_MS)
            gatt = result.device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        }

        override fun onScanFailed(errorCode: Int) {
            _uiState.update { it.copy(scanning = false, statusText = "검색 실패 ($errorCode)") }
            scheduleRescan(5000L)
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            mainHandler.post {
                if (g !== gatt) {
                    g.close()
                    return@post
                }
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    mainHandler.removeCallbacks(rescanRunnable)
                    mainHandler.removeCallbacks(connectTimeoutRunnable)
                    mainHandler.postDelayed(connectTimeoutRunnable, CONNECT_TIMEOUT_MS)
                    boardBackupSynced = false
                    resetAutoTimers()
                    val armedOnConnect = disconnectedOnceAfterConnect
                    _uiState.update {
                        it.copy(
                            connected = true,
                            statusText = "동기화 중",
                            autoUnlockArmed = armedOnConnect,
                            autoHint = if (!it.autoKeyEnabled) {
                                "수동 모드"
                            } else if (armedOnConnect) {
                                "신호 측정 중 · 열림 준비됨"
                            } else {
                                "안전 대기 중 · 멀어지면 활성화"
                            }
                        )
                    }
                    g.discoverServices()
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    mainHandler.removeCallbacks(connectTimeoutRunnable)
                    mainHandler.removeCallbacks(rssiPollRunnable)
                    closeGattLocked()
                    disconnectedOnceAfterConnect = true
                    boardBackupSynced = false
                    latestChallenge = null
                    waitingAck = false
                    rssiSamples.clear()
                    resetAutoTimers()
                    _uiState.update {
                        it.copy(
                            connected = false,
                            savingConfig = false,
                            configSynced = false,
                            phoneRssiAvg = -127,
                            status = null,
                            valetMinutesRemaining = 0,
                            autoUnlockArmed = true,
                            statusText = "검색 중",
                            autoHint = if (it.autoKeyEnabled) "연결 끊김 · 재접근 시 자동 열림 준비" else "수동 모드"
                        )
                    }
                    scheduleRescan(1500L)
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            mainHandler.post {
                if (g !== gatt) {
                    g.close()
                    return@post
                }
                mainHandler.removeCallbacks(connectTimeoutRunnable)
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    closeGattLocked()
                    _uiState.update { it.copy(connected = false, statusText = "연결 오류 ($status)") }
                    scheduleRescan(2000L)
                    return@post
                }
                val service = g.getService(CarNokeyProtocol.SERVICE_UUID)
                if (service == null) {
                    closeGattLocked()
                    _uiState.update { it.copy(connected = false, statusText = "장치를 찾을 수 없음") }
                    scheduleRescan(2000L)
                    return@post
                }

                challengeChar = service.getCharacteristic(CarNokeyProtocol.CHALLENGE_UUID)
                commandChar = service.getCharacteristic(CarNokeyProtocol.COMMAND_UUID)
                statusChar = service.getCharacteristic(CarNokeyProtocol.STATUS_UUID)
                configChar = service.getCharacteristic(CarNokeyProtocol.CONFIG_UUID)

                enableNotifyQueue.clear()
                challengeChar?.let { enableNotifyQueue.add(it) }
                statusChar?.let { enableNotifyQueue.add(it) }
                configChar?.let { enableNotifyQueue.add(it) }

                _uiState.update { it.copy(statusText = "연결됨") }
                enableNextNotification(g)
                mainHandler.removeCallbacks(rssiPollRunnable)
                mainHandler.postDelayed(rssiPollRunnable, RSSI_POLL_AUTO_MS)
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            mainHandler.post {
                if (g !== gatt) return@post
                enableNextNotification(g)
                if (enableNotifyQueue.isEmpty()) {
                    challengeChar?.let { g.readCharacteristic(it) }
                }
            }
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicRead(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                handleCharacteristicValue(g, characteristic.uuid, characteristic.value ?: return, fromRead = true)
            }
        }

        override fun onCharacteristicRead(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int
        ) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                handleCharacteristicValue(g, characteristic.uuid, value, fromRead = true)
            }
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            handleCharacteristicValue(g, characteristic.uuid, characteristic.value ?: return, fromRead = false)
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            handleCharacteristicValue(g, characteristic.uuid, value, fromRead = false)
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                waitingAck = false
                _uiState.update {
                    it.copy(
                        savingConfig = false,
                        lastMessage = "전송 실패 (status=$status)"
                    )
                }
            }
        }

        override fun onReadRemoteRssi(g: BluetoothGatt, rssi: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                mainHandler.post {
                    rssiSamples.addLast(rssi)
                    if (rssiSamples.size > 3) rssiSamples.removeFirst()
                    val avg = rssiSamples.average().toInt()
                    _uiState.update { it.copy(phoneRssiAvg = avg) }
                    evaluateAppAutoKey()
                }
            }
        }
    }

    private fun resetAutoTimers() {
        unlockCondSinceMs = 0L
        lockCondSinceMs = 0L
        armFarCondSinceMs = 0L
    }

    private fun closeGattLocked() {
        gatt?.close()
        gatt = null
        challengeChar = null
        commandChar = null
        statusChar = null
        configChar = null
        enableNotifyQueue.clear()
    }

    private fun scheduleRescan(delayMs: Long) {
        mainHandler.removeCallbacks(rescanRunnable)
        mainHandler.postDelayed(rescanRunnable, delayMs)
    }

    private fun enableNextNotification(g: BluetoothGatt) {
        val chr = enableNotifyQueue.pollFirst() ?: return
        g.setCharacteristicNotification(chr, true)
        val cccd = chr.getDescriptor(CarNokeyProtocol.CCCD_UUID) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
        } else {
            @Suppress("DEPRECATION")
            cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            @Suppress("DEPRECATION")
            g.writeDescriptor(cccd)
        }
    }

    private fun pushBoardBackupPolicy(valetMin: Int = CarNokeyProtocol.VALET_KEEP) {
        val st = _uiState.value
        if (!st.connected || configChar == null) return
        // 연결 중에는 앱이 정밀 제어하고, 보드는 끊김 25초 백업 잠금만 담당하도록 충돌 방지 임계값 전송
        val boardAuto = st.autoKeyEnabled
        val boardUnlock = if (boardAuto) -45 else -65
        val boardLock = if (boardAuto) -100 else -85
        enqueueAction(PendingAction.Config(boardAuto, boardUnlock, boardLock, valetMin))
    }

    private fun handleCharacteristicValue(
        g: BluetoothGatt,
        uuid: UUID,
        bytes: ByteArray,
        fromRead: Boolean
    ) {
        when (uuid) {
            CarNokeyProtocol.CHALLENGE_UUID -> {
                val challenge = CarNokeyProtocol.parseChallenge(bytes) ?: return
                latestChallenge = challenge
                waitingAck = false
                if (fromRead && !_uiState.value.configSynced) {
                    configChar?.let { g.readCharacteristic(it) }
                }
                flushActionQueue()
            }

            CarNokeyProtocol.CONFIG_UUID -> {
                val cfg = CarNokeyProtocol.parseConfig(bytes) ?: return
                val cur = _uiState.value
                // 보드의 백업 임계값(-45/-100)으로 앱 정밀 슬라이더 값을 덮어쓰지 않고 발렛 잔여 시간만 동기화
                _uiState.update {
                    it.copy(
                        valetMinutesRemaining = cfg.valetMinutesRemaining,
                        configSynced = true,
                        savingConfig = false
                    )
                }
                // 처음 연결 시 보드 정책과 앱 정책이 다르면 1회 자동 동기화
                val desiredBoardAuto = cur.autoKeyEnabled
                val desiredUnlock = if (desiredBoardAuto) -45 else -65
                val desiredLock = if (desiredBoardAuto) -100 else -85
                if (!boardBackupSynced) {
                    boardBackupSynced = true
                    if (cfg.autoEnabled != desiredBoardAuto ||
                        cfg.unlockRssiDbm != desiredUnlock ||
                        cfg.lockRssiDbm != desiredLock
                    ) {
                        pushBoardBackupPolicy(CarNokeyProtocol.VALET_KEEP)
                    }
                }
            }

            CarNokeyProtocol.STATUS_UUID -> {
                val status = CarNokeyProtocol.parseStatus(bytes) ?: return
                val lastLabel = when (status.lastCmd) {
                    (CarNokeyProtocol.CMD_SET_CONFIG.toInt() and 0xFF) -> "설정 동기화"
                    else -> CarCommand.fromCode(status.lastCmd)?.label ?: ""
                }
                _uiState.update {
                    it.copy(
                        status = status,
                        savingConfig = false,
                        lastMessage = if (lastLabel.isNotBlank()) {
                            "$lastLabel · ${status.lastResult.label}"
                        } else {
                            it.lastMessage
                        }
                    )
                }
                mainHandler.post { evaluateAppAutoKey() }
            }
        }
    }

    private fun evaluateAppAutoKey() {
        val st = _uiState.value
        val now = System.currentTimeMillis()

        if (!st.connected) return
        if (!st.autoKeyEnabled) {
            resetAutoTimers()
            updateHint("수동 모드")
            return
        }
        if (st.valetMinutesRemaining > 0) {
            resetAutoTimers()
            updateHint("발렛 유지 중 (${st.valetMinutesRemaining}분 남음)")
            return
        }
        if (waitingAck) return

        val rssi = activeRssi(st)
        val srcLabel = if (st.usePhoneRssi) "폰" else "보드"
        if (rssi <= -120) {
            resetAutoTimers()
            updateHint("$srcLabel 신호 측정 중...")
            return
        }

        val carState = st.status?.state ?: return
        if (carState == CarState.REMOTE_STARTING || carState == CarState.DRIVING) {
            resetAutoTimers()
            updateHint(if (carState == CarState.DRIVING) "주행 중 · 자동 잠금 대기" else "원격시동 중")
            return
        }

        val cooldownOk = (now - lastAutoActionMs) >= AUTO_COOLDOWN_MS

        // 미무장 상태: 잠금 신호 이하 2초 유지 시 자동 열림 무장
        if (!st.autoUnlockArmed) {
            if (rssi <= st.lockRssiThreshold) {
                if (armFarCondSinceMs == 0L) armFarCondSinceMs = now
                val elapsed = now - armFarCondSinceMs
                if (elapsed >= AUTO_ARM_FAR_HOLD_MS) {
                    armFarCondSinceMs = 0L
                    _uiState.update { it.copy(autoUnlockArmed = true) }
                    updateHint("자동 열림 준비됨 ($srcLabel $rssi dBm)")
                } else {
                    updateHint("멀어짐 확인 중 (${elapsed / 1000 + 1}/2초)")
                }
            } else {
                armFarCondSinceMs = 0L
                val need = rssi - st.lockRssiThreshold
                updateHint(
                    if (carState == CarState.LOCKED_IDLE) {
                        "안전 대기 중 · 잠금선보다 ${need}dB 더 멀어지거나 [지금 준비]"
                    } else {
                        "열림 유지 중 · 잠금선까지 ${need}dB"
                    }
                )
            }
            if (carState == CarState.LOCKED_IDLE) return
        }

        // 자동 열림 판정
        if (carState == CarState.LOCKED_IDLE && st.autoUnlockArmed) {
            if (rssi >= st.unlockRssiThreshold) {
                lockCondSinceMs = 0L
                if (!cooldownOk) {
                    val waitSec = ((AUTO_COOLDOWN_MS - (now - lastAutoActionMs)) / 1000L + 1L).coerceAtLeast(1L)
                    updateHint("열림선 도달 · 재실행 대기 ${waitSec}초")
                    return
                }
                if (unlockCondSinceMs == 0L) unlockCondSinceMs = now
                val elapsed = now - unlockCondSinceMs
                val targetMs = st.unlockHoldSec * 1000L
                if (elapsed >= targetMs) {
                    unlockCondSinceMs = 0L
                    lastAutoActionMs = now
                    updateHint("접근 감지 · 자동 열림 실행")
                    enqueueAction(PendingAction.Command(CarCommand.UNLOCK))
                } else {
                    val secDone = (elapsed / 1000L + 1L).coerceAtMost(st.unlockHoldSec.toLong())
                    updateHint("열림선 도달 · ${secDone}/${st.unlockHoldSec}초")
                }
            } else {
                unlockCondSinceMs = 0L
                val gap = st.unlockRssiThreshold - rssi
                updateHint("열림 준비됨 · ${gap}dB 더 가까워지면 열림")
            }
            return
        }

        // 자동 잠금 판정
        if (carState == CarState.UNLOCKED_READY) {
            if (rssi <= st.lockRssiThreshold) {
                unlockCondSinceMs = 0L
                if (!cooldownOk) {
                    val waitSec = ((AUTO_COOLDOWN_MS - (now - lastAutoActionMs)) / 1000L + 1L).coerceAtLeast(1L)
                    updateHint("잠금선 도달 · 재실행 대기 ${waitSec}초")
                    return
                }
                if (lockCondSinceMs == 0L) lockCondSinceMs = now
                val elapsed = now - lockCondSinceMs
                val targetMs = st.lockHoldSec * 1000L
                if (elapsed >= targetMs) {
                    lockCondSinceMs = 0L
                    lastAutoActionMs = now
                    _uiState.update { it.copy(autoUnlockArmed = true) }
                    updateHint("이탈 감지 · 자동 잠금 실행")
                    enqueueAction(PendingAction.Command(CarCommand.LOCK))
                } else {
                    val secDone = (elapsed / 1000L + 1L).coerceAtMost(st.lockHoldSec.toLong())
                    updateHint("잠금선 도달 · ${secDone}/${st.lockHoldSec}초")
                }
            } else {
                lockCondSinceMs = 0L
                val gap = rssi - st.lockRssiThreshold
                updateHint("열림 유지 중 · ${gap}dB 더 멀어지면 잠금")
            }
        }
    }

    private fun updateHint(hint: String) {
        if (_uiState.value.autoHint != hint) {
            _uiState.update { it.copy(autoHint = hint) }
        }
    }

    fun startScan(forceRestart: Boolean = false, highPower: Boolean = false) {
        mainHandler.removeCallbacks(rescanRunnable)
        mainHandler.removeCallbacks(boostTimeoutRunnable)
        val scanner = adapter?.bluetoothLeScanner
        if (scanner == null) {
            _uiState.update { it.copy(scanning = false, statusText = "블루투스 꺼짐") }
            scheduleRescan(5000L)
            return
        }
        if (_uiState.value.scanning) {
            if (!forceRestart) return
            stopScan()
        }

        val filter = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(CarNokeyProtocol.SERVICE_UUID))
            .build()
        val scanMode = if (highPower) {
            ScanSettings.SCAN_MODE_LOW_LATENCY
        } else {
            ScanSettings.SCAN_MODE_LOW_POWER
        }
        val settings = ScanSettings.Builder()
            .setScanMode(scanMode)
            .build()

        _uiState.update { it.copy(scanning = true, statusText = "검색 중") }
        try {
            scanner.startScan(listOf(filter), settings, scanCallback)
            if (highPower) {
                mainHandler.postDelayed(boostTimeoutRunnable, BOOST_SCAN_DURATION_MS)
            }
        } catch (_: IllegalStateException) {
            _uiState.update { it.copy(scanning = false, statusText = "검색 실패") }
            scheduleRescan(5000L)
        }
    }

    fun boostScanIfDisconnected() {
        if (!_uiState.value.connected && gatt == null) {
            startScan(forceRestart = true, highPower = true)
        }
    }

    fun reconnect() {
        mainHandler.removeCallbacks(connectTimeoutRunnable)
        mainHandler.removeCallbacks(rssiPollRunnable)
        mainHandler.removeCallbacks(rescanRunnable)
        closeGattLocked()
        boardBackupSynced = false
        latestChallenge = null
        waitingAck = false
        rssiSamples.clear()
        resetAutoTimers()
        _uiState.update {
            it.copy(
                connected = false,
                savingConfig = false,
                configSynced = false,
                phoneRssiAvg = -127,
                status = null,
                valetMinutesRemaining = 0,
                statusText = "검색 중"
            )
        }
        startScan(forceRestart = true, highPower = true)
    }

    fun stopScan() {
        mainHandler.removeCallbacks(boostTimeoutRunnable)
        if (!_uiState.value.scanning) return
        try {
            adapter?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (_: IllegalStateException) {
            // 블루투스 OFF 중 무시
        }
        _uiState.update { it.copy(scanning = false) }
    }

    fun sendCommand(cmd: CarCommand) {
        if (!_uiState.value.connected) {
            _uiState.update { it.copy(lastMessage = "차량과 연결되어 있지 않습니다") }
            return
        }
        // 수동 잠금 / 전원 OFF / 근접 원격시동 직후에는 자동 열림 안전 대기
        if (cmd == CarCommand.LOCK || cmd == CarCommand.KEY_POWER_OFF) {
            resetAutoTimers()
            lastAutoActionMs = System.currentTimeMillis()
            _uiState.update { it.copy(autoUnlockArmed = false) }
        } else if (cmd == CarCommand.REMOTE_START) {
            val rssi = activeRssi(_uiState.value)
            if (rssi > _uiState.value.lockRssiThreshold) {
                resetAutoTimers()
                _uiState.update { it.copy(autoUnlockArmed = false) }
            }
        }
        enqueueAction(PendingAction.Command(cmd))
    }

    fun armAutoUnlockNow() {
        resetAutoTimers()
        lastAutoActionMs = 0L
        _uiState.update {
            it.copy(
                autoUnlockArmed = true,
                autoHint = "자동 열림 준비됨"
            )
        }
        evaluateAppAutoKey()
    }

    fun saveSettings(
        autoEnabled: Boolean,
        unlockRssiDbm: Int,
        lockRssiDbm: Int,
        unlockHoldSec: Int,
        lockHoldSec: Int,
        usePhoneRssi: Boolean
    ) {
        val safeUnlock = unlockRssiDbm.coerceIn(APP_UNLOCK_MIN, APP_UNLOCK_MAX)
        val maxLock = (safeUnlock - APP_HYST_MIN_GAP).coerceAtMost(APP_LOCK_MAX)
        val safeLock = lockRssiDbm.coerceIn(APP_LOCK_MIN, maxLock)
        val safeUnlockHold = unlockHoldSec.coerceIn(1, 3)
        val safeLockHold = if (lockHoldSec in listOf(3, 5, 10)) lockHoldSec else DEFAULT_LOCK_HOLD_SEC

        prefs.edit()
            .putBoolean(KEY_AUTO_ENABLED, autoEnabled)
            .putInt(KEY_UNLOCK_RSSI, safeUnlock)
            .putInt(KEY_LOCK_RSSI, safeLock)
            .putInt(KEY_UNLOCK_HOLD_SEC, safeUnlockHold)
            .putInt(KEY_LOCK_HOLD_SEC, safeLockHold)
            .putBoolean(KEY_USE_PHONE_RSSI, usePhoneRssi)
            .apply()

        resetAutoTimers()
        _uiState.update {
            it.copy(
                autoKeyEnabled = autoEnabled,
                unlockRssiThreshold = safeUnlock,
                lockRssiThreshold = safeLock,
                unlockHoldSec = safeUnlockHold,
                lockHoldSec = safeLockHold,
                usePhoneRssi = usePhoneRssi,
                lastMessage = if (it.connected) "설정 저장 중" else "설정 저장 완료"
            )
        }

        if (_uiState.value.connected && configChar != null) {
            _uiState.update { it.copy(savingConfig = true) }
            pushBoardBackupPolicy(CarNokeyProtocol.VALET_KEEP)
            evaluateAppAutoKey()
        } else {
            updateHint(if (autoEnabled) "차량 연결 대기 중" else "수동 모드")
        }
    }

    fun setValetMinutes(valetMin: Int) {
        if (!_uiState.value.connected) {
            _uiState.update { it.copy(lastMessage = "차량 연결 후 발렛 설정이 가능합니다") }
            return
        }
        if (configChar == null) {
            _uiState.update { it.copy(lastMessage = "펌웨어에 설정 채널이 없습니다") }
            return
        }
        _uiState.update { it.copy(savingConfig = true) }
        pushBoardBackupPolicy(valetMin)
    }

    private fun enqueueAction(action: PendingAction) {
        pendingActions.addLast(action)
        if (latestChallenge == null) {
            val g = gatt
            val c = challengeChar
            if (g != null && c != null) g.readCharacteristic(c)
        } else {
            flushActionQueue()
        }
    }

    private fun flushActionQueue() {
        if (waitingAck) return
        val action = pendingActions.pollFirst() ?: return
        val challenge = latestChallenge ?: return
        val g = gatt ?: return

        val (targetChar, payload, msg) = when (action) {
            is PendingAction.Command -> {
                val chr = commandChar ?: return
                val bytes = CarNokeyProtocol.buildSignedCommand(psk, challenge.nonce, action.cmd, challenge.nextCounter)
                Triple(chr, bytes, "${action.cmd.label} 요청 중")
            }

            is PendingAction.Config -> {
                val chr = configChar ?: return
                val bytes = CarNokeyProtocol.buildSignedConfig(
                    psk = psk,
                    nonce = challenge.nonce,
                    autoEnabled = action.autoEnabled,
                    unlockRssiDbm = action.unlockRssiDbm,
                    lockRssiDbm = action.lockRssiDbm,
                    valetMin = action.valetMin,
                    counter = challenge.nextCounter
                )
                val label = when {
                    action.valetMin == 0 -> "발렛 해제 중"
                    action.valetMin != CarNokeyProtocol.VALET_KEEP -> "발렛 ${action.valetMin}분 설정 중"
                    else -> "설정 저장 중"
                }
                Triple(chr, bytes, label)
            }
        }

        waitingAck = true
        latestChallenge = null

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeCharacteristic(targetChar, payload, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
        } else {
            @Suppress("DEPRECATION")
            targetChar.value = payload
            targetChar.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            @Suppress("DEPRECATION")
            g.writeCharacteristic(targetChar)
        }
        _uiState.update { it.copy(lastMessage = msg) }
    }

    fun close() {
        mainHandler.removeCallbacks(rssiPollRunnable)
        mainHandler.removeCallbacks(connectTimeoutRunnable)
        mainHandler.removeCallbacks(rescanRunnable)
        mainHandler.removeCallbacks(boostTimeoutRunnable)
        stopScan()
        closeGattLocked()
    }

    companion object {
        private const val PREFS_NAME = "carnokey_prefs"
        private const val KEY_AUTO_ENABLED = "auto_enabled"
        private const val KEY_UNLOCK_RSSI = "unlock_rssi"
        private const val KEY_LOCK_RSSI = "lock_rssi"
        private const val KEY_UNLOCK_HOLD_SEC = "unlock_hold_sec"
        private const val KEY_LOCK_HOLD_SEC = "lock_hold_sec"
        private const val KEY_USE_PHONE_RSSI = "use_phone_rssi"

        const val APP_UNLOCK_MIN = -95
        const val APP_UNLOCK_MAX = -45
        const val APP_LOCK_MIN = -105
        const val APP_LOCK_MAX = -55
        const val APP_HYST_MIN_GAP = 5

        const val DEFAULT_UNLOCK_RSSI = -74
        const val DEFAULT_LOCK_RSSI = -88
        const val DEFAULT_UNLOCK_HOLD_SEC = 1
        const val DEFAULT_LOCK_HOLD_SEC = 5

        private const val CONNECT_TIMEOUT_MS = 10_000L
        private const val BOOST_SCAN_DURATION_MS = 15_000L
        private const val RSSI_POLL_AUTO_MS = 1_000L
        private const val RSSI_POLL_MANUAL_MS = 3_000L
        private const val AUTO_COOLDOWN_MS = 6_000L
        private const val AUTO_ARM_FAR_HOLD_MS = 2_000L
    }
}
