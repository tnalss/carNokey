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
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.os.SystemClock
import com.carnokey.app.BuildConfig
import com.carnokey.app.protocol.CarNokeyProtocol
import com.carnokey.app.protocol.CarNokeyProtocol.CarCommand
import com.carnokey.app.protocol.CarNokeyProtocol.CarState
import com.carnokey.app.protocol.CarNokeyProtocol.ChallengePacket
import com.carnokey.app.protocol.CarNokeyProtocol.CommandResult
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
    val valetMinutesRemaining: Int = 0,
    val configSynced: Boolean = false,
    val savingConfig: Boolean = false,
    val phoneRssiAvg: Int = -127,
    val status: StatusPacket? = null,
    val lastMessage: String = "",
    val usingTestPsk: Boolean = BuildConfig.USING_TEST_PSK
)

private sealed class PendingAction {
    data class Command(val cmd: CarCommand, val retryCount: Int = 0) : PendingAction()
    data class Config(
        val autoEnabled: Boolean,
        val unlockRssiDbm: Int,
        val lockRssiDbm: Int,
        val valetMin: Int,
        val retryCount: Int = 0
    ) : PendingAction()

    fun withIncrementedRetry(): PendingAction = when (this) {
        is Command -> copy(retryCount = retryCount + 1)
        is Config -> copy(retryCount = retryCount + 1)
    }

    val retries: Int
        get() = when (this) {
            is Command -> retryCount
            is Config -> retryCount
        }
}

/**
 * BLE 스캔 · 연결 · 단일 스레드 GATT 직렬화 큐 · 앱 정밀 자동 열림/잠금(보드 끊김 25초 백업) 관리자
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
    private val enableNotifyQueue = ArrayDeque<BluetoothGattCharacteristic>()
    private val initialReadQueue = ArrayDeque<BluetoothGattCharacteristic>()
    private val rssiSamples = ArrayDeque<Int>()

    private var initialSyncDone = false
    private var readingChallenge = false
    private var readingStatus = false
    private var readingRssi = false
    private var waitingAck = false
    private var manualBoostActive = false
    private var lastWrittenCmd: CarCommand? = null
    private var needsStatusPoll = false
    private var warmupTargetCmd: CarCommand? = null
    private var awaitingTargetCmd: CarCommand? = null
    private var warmupTimerScheduled = false
    private var unconfirmedWarmupPowerOn = false
    private var manualPowerOnActive = false
    private var autoUnlockFollowUpPending = false
    private var autoUnlockFollowUpScheduled = false

    // 앱 정밀 자동 열림·잠금 상태 추적 (모두 mainHandler 스레드에서 접근)
    private var hasConnectedBefore = false
    private var lastDisconnectedAtElapsedMs = SystemClock.elapsedRealtime()
    private var disarmedByManualAction = prefs.getBoolean(KEY_MANUAL_DISARMED, false)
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
            autoUnlockArmed = false
        )
    }

    private fun setManualDisarmed(disarmed: Boolean) {
        if (disarmedByManualAction != disarmed) {
            disarmedByManualAction = disarmed
            prefs.edit().putBoolean(KEY_MANUAL_DISARMED, disarmed).apply()
        }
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
                evaluateAppAutoKey()
                // 초기 Read, 키 전원 예열/본 명령 완료 대기, Write/Read 응답 대기 중에는 GATT 충돌을 막기 위해 RSSI 요청을 건너뜀
                if (initialSyncDone && !waitingAck && !readingChallenge && !readingStatus && !readingRssi &&
                    warmupTargetCmd == null && awaitingTargetCmd == null &&
                    !autoUnlockFollowUpScheduled && pendingActions.isEmpty()
                ) {
                    if (activeGatt.readRemoteRssi()) {
                        readingRssi = true
                        mainHandler.removeCallbacks(rssiReadTimeoutRunnable)
                        mainHandler.postDelayed(rssiReadTimeoutRunnable, RSSI_READ_TIMEOUT_MS)
                    }
                }
                val nextDelay = if (_uiState.value.autoKeyEnabled) RSSI_POLL_AUTO_MS else RSSI_POLL_MANUAL_MS
                mainHandler.postDelayed(this, nextDelay)
            }
        }
    }

    private val rssiReadTimeoutRunnable = Runnable {
        if (readingRssi) {
            readingRssi = false
            if (pendingActions.isNotEmpty()) {
                flushActionQueue()
            }
        }
    }

    private val rescanRunnable = Runnable {
        if (!_uiState.value.connected && gatt == null) {
            startScan(forceRestart = true, highPower = false)
        }
    }

    private val boostTimeoutRunnable = Runnable {
        manualBoostActive = false
        if (!_uiState.value.connected && _uiState.value.scanning) {
            startScan(forceRestart = true, highPower = false)
        }
    }

    // 삼성 One UI의 5분(300,000ms) 연속 스캔 타임아웃/스로틀링을 피하기 위해 4분마다 가볍게 스캔 갱신
    private val scanRefreshRunnable = Runnable {
        if (!_uiState.value.connected && gatt == null && _uiState.value.scanning && !manualBoostActive) {
            startScan(forceRestart = true, highPower = false)
        }
    }

    private val connectTimeoutRunnable = Runnable {
        if (!_uiState.value.connected || !initialSyncDone) {
            closeGattLocked()
            lastDisconnectedAtElapsedMs = SystemClock.elapsedRealtime()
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
            scheduleRescan(1500L)
        }
    }

    // 보드가 Status->Config->Challenge 3연속 Notify 발송 시 SoftDevice TX 큐 포화로 3번째 Challenge Notify가
    // 드롭될 수 있으므로(실측 확인), 명령 실행 직후에도 Notify가 안 오면 8.5초 타임아웃을 기다리지 않고 즉시 직접 Read하여 회수
    private val postWriteChallengePollRunnable = Runnable {
        if (waitingAck && _uiState.value.connected && !readingChallenge && !readingStatus && !readingRssi) {
            val g = gatt ?: return@Runnable
            val c = challengeChar ?: return@Runnable
            if (awaitingTargetCmd != null) {
                needsStatusPoll = true
            }
            readingChallenge = true
            if (!g.readCharacteristic(c)) {
                readingChallenge = false
            }
        }
    }

    private val ackTimeoutRunnable = Runnable {
        if (waitingAck) {
            val hadInFlightCommand = warmupTargetCmd != null || awaitingTargetCmd != null
            mainHandler.removeCallbacks(postWriteChallengePollRunnable)
            waitingAck = false
            readingChallenge = false
            readingStatus = false
            readingRssi = false
            needsStatusPoll = false
            mainHandler.removeCallbacks(rssiReadTimeoutRunnable)
            cancelWarmupLocked()
            if (hadInFlightCommand) {
                lastAutoActionMs = 0L
            }
            _uiState.update {
                it.copy(
                    savingConfig = false,
                    lastMessage = "응답 지연 · 재동기화 중"
                )
            }
            requestFreshChallenge()
        }
    }

    private val flushRetryRunnable = Runnable {
        flushActionQueue()
    }

    private val warmupDispatchRunnable = Runnable {
        val target = warmupTargetCmd ?: return@Runnable
        warmupTargetCmd = null
        warmupTimerScheduled = false
        if (_uiState.value.connected) {
            awaitingTargetCmd = target
            enqueueAction(PendingAction.Command(target))
        } else {
            awaitingTargetCmd = null
        }
    }

    private val autoUnlockFollowUpRunnable = Runnable {
        autoUnlockFollowUpScheduled = false
        val st = _uiState.value
        if (st.connected && st.valetMinutesRemaining == 0) {
            awaitingTargetCmd = CarCommand.UNLOCK
            enqueueAction(PendingAction.Command(CarCommand.UNLOCK))
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            mainHandler.post {
                if (_uiState.value.connected || gatt != null) return@post
                val st = _uiState.value
                val minAutoConnectRssi = (minOf(st.unlockRssiThreshold, st.lockRssiThreshold) - 2)
                    .coerceIn(MIN_AUTO_CONNECT_FLOOR_DBM, MIN_AUTO_CONNECT_CEIL_DBM)
                // 앱을 직접 연 수동 부스트가 아닐 때는 집 안/극원거리 미약 신호(-94dBm 등) 연결 시도를 무시해 배터리 절약 및 접근 병목 방지
                if (!manualBoostActive && result.rssi < minAutoConnectRssi) {
                    return@post
                }
                mainHandler.removeCallbacks(rescanRunnable)
                mainHandler.removeCallbacks(boostTimeoutRunnable)
                mainHandler.removeCallbacks(scanRefreshRunnable)
                stopScan()
                closeGattLocked()
                _uiState.update { it.copy(statusText = "연결 중") }
                mainHandler.removeCallbacks(connectTimeoutRunnable)
                mainHandler.postDelayed(connectTimeoutRunnable, CONNECT_TIMEOUT_MS)
                gatt = result.device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            mainHandler.post {
                _uiState.update { it.copy(scanning = false, statusText = "검색 실패 ($errorCode)") }
                scheduleRescan(5000L)
            }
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

                    val nowElapsed = SystemClock.elapsedRealtime()
                    val disconnectedMs = nowElapsed - lastDisconnectedAtElapsedMs

                    // 수동 잠금 후 실제로 10초 이상 연결이 끊겼다가 다시 붙은 경우 원거리 이탈 후 재접근으로 간주해 해제
                    if (disarmedByManualAction && disconnectedMs >= MANUAL_DISARM_CLEAR_DISCONNECT_MS) {
                        setManualDisarmed(false)
                    }

                    // 1) 수동 잠금 직후 근접 상태면 미무장 유지
                    // 2) 앱 시작 직후 5초 이내 즉시 붙은 경우(차 옆에서 설치/재실행) 불시 열림 방지를 위해 미무장
                    // 3) 5초 이상 원거리 미연결 대기하다가 차에 접근해 붙었거나, 재연결인 경우 즉시 자동 열림 무장
                    val armedOnConnect = when {
                        disarmedByManualAction -> false
                        hasConnectedBefore -> true
                        disconnectedMs >= INITIAL_REMOTE_ARM_WAIT_MS -> true
                        else -> false
                    }

                    hasConnectedBefore = true
                    boardBackupSynced = false
                    initialSyncDone = false
                    readingChallenge = false
                    readingStatus = false
                    readingRssi = false
                    waitingAck = false
                    needsStatusPoll = false
                    lastWrittenCmd = null
                    mainHandler.removeCallbacks(rssiReadTimeoutRunnable)
                    mainHandler.removeCallbacks(postWriteChallengePollRunnable)
                    cancelWarmupLocked()
                    resetAutoTimers()

                    _uiState.update {
                        it.copy(
                            connected = true,
                            statusText = "동기화 중",
                            autoUnlockArmed = armedOnConnect
                        )
                    }
                    g.discoverServices()
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    mainHandler.removeCallbacks(connectTimeoutRunnable)
                    mainHandler.removeCallbacks(rssiPollRunnable)
                    mainHandler.removeCallbacks(rssiReadTimeoutRunnable)
                    mainHandler.removeCallbacks(postWriteChallengePollRunnable)
                    mainHandler.removeCallbacks(ackTimeoutRunnable)
                    mainHandler.removeCallbacks(flushRetryRunnable)
                    cancelWarmupLocked()
                    closeGattLocked()

                    lastDisconnectedAtElapsedMs = SystemClock.elapsedRealtime()
                    boardBackupSynced = false
                    latestChallenge = null
                    waitingAck = false
                    readingChallenge = false
                    readingStatus = false
                    readingRssi = false
                    needsStatusPoll = false
                    lastWrittenCmd = null
                    initialSyncDone = false
                    pendingActions.clear()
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
                            autoUnlockArmed = !disarmedByManualAction,
                            statusText = "검색 중"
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
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    mainHandler.removeCallbacks(connectTimeoutRunnable)
                    closeGattLocked()
                    lastDisconnectedAtElapsedMs = SystemClock.elapsedRealtime()
                    _uiState.update { it.copy(connected = false, statusText = "연결 오류 ($status)") }
                    scheduleRescan(2000L)
                    return@post
                }
                val service = g.getService(CarNokeyProtocol.SERVICE_UUID)
                if (service == null) {
                    mainHandler.removeCallbacks(connectTimeoutRunnable)
                    closeGattLocked()
                    lastDisconnectedAtElapsedMs = SystemClock.elapsedRealtime()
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

                initialReadQueue.clear()
                challengeChar?.let { initialReadQueue.add(it) }
                configChar?.let { initialReadQueue.add(it) }
                statusChar?.let { initialReadQueue.add(it) }

                _uiState.update { it.copy(statusText = "연결됨") }
                enableNextNotification(g)
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            mainHandler.post {
                if (g !== gatt) return@post
                if (enableNotifyQueue.isNotEmpty()) {
                    enableNextNotification(g)
                } else {
                    readNextInitialCharacteristic(g)
                }
            }
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicRead(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            @Suppress("DEPRECATION")
            val copy = characteristic.value?.copyOf()
            val uuid = characteristic.uuid
            mainHandler.post {
                if (g !== gatt) return@post
                onCharacteristicReadInternal(g, uuid, copy, status)
            }
        }

        override fun onCharacteristicRead(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int
        ) {
            val copy = value.copyOf()
            val uuid = characteristic.uuid
            mainHandler.post {
                if (g !== gatt) return@post
                onCharacteristicReadInternal(g, uuid, copy, status)
            }
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            val copy = characteristic.value?.copyOf() ?: return
            val uuid = characteristic.uuid
            mainHandler.post {
                if (g !== gatt) return@post
                handleCharacteristicValue(uuid, copy)
            }
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            val copy = value.copyOf()
            val uuid = characteristic.uuid
            mainHandler.post {
                if (g !== gatt) return@post
                handleCharacteristicValue(uuid, copy)
            }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            mainHandler.post {
                if (g !== gatt) return@post
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    val hadInFlightCommand = warmupTargetCmd != null || awaitingTargetCmd != null
                    mainHandler.removeCallbacks(postWriteChallengePollRunnable)
                    mainHandler.removeCallbacks(ackTimeoutRunnable)
                    waitingAck = false
                    cancelWarmupLocked()
                    if (hadInFlightCommand) {
                        lastAutoActionMs = 0L
                    }
                    _uiState.update {
                        it.copy(
                            savingConfig = false,
                            lastMessage = "전송 실패 (status=$status)"
                        )
                    }
                    requestFreshChallenge()
                } else if (waitingAck) {
                    // 보드 명령 수행 시간에 맞춰 Challenge Notify 누락 대비 능동 폴링 예약
                    val pollDelayMs = when (lastWrittenCmd) {
                        CarCommand.REMOTE_START -> 5_600L
                        CarCommand.TRUNK -> 2_000L
                        CarCommand.LOCK -> 750L
                        CarCommand.UNLOCK -> 450L
                        else -> 250L
                    }
                    mainHandler.removeCallbacks(postWriteChallengePollRunnable)
                    mainHandler.postDelayed(postWriteChallengePollRunnable, pollDelayMs)
                }
            }
        }

        override fun onReadRemoteRssi(g: BluetoothGatt, rssi: Int, status: Int) {
            mainHandler.post {
                if (g !== gatt) return@post
                readingRssi = false
                mainHandler.removeCallbacks(rssiReadTimeoutRunnable)
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    // 차에 빠르게 걸어 다가와 신호가 급상승(+4dB 이상)할 때는 이전 원거리 잔상 샘플을 비워 즉시 반응
                    val prevAvg = if (rssiSamples.isNotEmpty()) rssiSamples.average().toInt() else -127
                    if (prevAvg > -120 && rssi >= prevAvg + 4) {
                        rssiSamples.clear()
                    }
                    rssiSamples.addLast(rssi)
                    if (rssiSamples.size > 3) rssiSamples.removeFirst()
                    val avg = rssiSamples.average().toInt()
                    if (_uiState.value.phoneRssiAvg != avg) {
                        _uiState.update { it.copy(phoneRssiAvg = avg) }
                    }
                }
                if (pendingActions.isNotEmpty()) {
                    flushActionQueue()
                } else {
                    evaluateAppAutoKey()
                }
            }
        }
    }

    private fun onCharacteristicReadInternal(
        g: BluetoothGatt,
        uuid: UUID,
        bytes: ByteArray?,
        status: Int
    ) {
        if (uuid == CarNokeyProtocol.CHALLENGE_UUID) {
            readingChallenge = false
        } else if (uuid == CarNokeyProtocol.STATUS_UUID) {
            readingStatus = false
        }
        if (status == BluetoothGatt.GATT_SUCCESS && bytes != null) {
            handleCharacteristicValue(uuid, bytes)
        }
        if (!initialSyncDone) {
            readNextInitialCharacteristic(g)
        } else if (needsStatusPoll && !readingStatus && !readingChallenge) {
            needsStatusPoll = false
            val stChar = statusChar
            if (stChar != null) {
                readingStatus = true
                if (!g.readCharacteristic(stChar)) {
                    readingStatus = false
                    flushActionQueue()
                }
            } else {
                flushActionQueue()
            }
        } else {
            flushActionQueue()
        }
    }

    private fun readNextInitialCharacteristic(g: BluetoothGatt) {
        val next = initialReadQueue.pollFirst()
        if (next != null) {
            if (next.uuid == CarNokeyProtocol.CHALLENGE_UUID) {
                readingChallenge = true
            }
            val started = g.readCharacteristic(next)
            if (!started) {
                readingChallenge = false
                // 바쁜 경우 짧게 재시도
                initialReadQueue.addFirst(next)
                mainHandler.postDelayed({ if (g === gatt) readNextInitialCharacteristic(g) }, 80L)
            }
        } else {
            // 초기 Challenge + Config + Status 순차 Read 모두 완료!
            mainHandler.removeCallbacks(connectTimeoutRunnable)
            initialSyncDone = true
            mainHandler.removeCallbacks(rssiPollRunnable)
            mainHandler.post(rssiPollRunnable)
            flushActionQueue()
            evaluateAppAutoKey()
        }
    }

    private fun requestFreshChallenge() {
        val g = gatt ?: return
        val c = challengeChar ?: return
        if (!initialSyncDone || waitingAck || readingChallenge || readingStatus || readingRssi) return
        readingChallenge = true
        if (!g.readCharacteristic(c)) {
            readingChallenge = false
        }
    }

    private fun resetAutoTimers() {
        unlockCondSinceMs = 0L
        lockCondSinceMs = 0L
        armFarCondSinceMs = 0L
    }

    private fun cancelWarmupLocked() {
        mainHandler.removeCallbacks(warmupDispatchRunnable)
        mainHandler.removeCallbacks(autoUnlockFollowUpRunnable)
        warmupTargetCmd = null
        awaitingTargetCmd = null
        warmupTimerScheduled = false
        autoUnlockFollowUpPending = false
        autoUnlockFollowUpScheduled = false
    }

    /**
     * 스마트키 전원이 꺼져 있는 콜드 상태(keyPowerOn != true)에서 RF 버튼 명령을 보낼 때
     * 먼저 KEY_POWER_ON을 전송하고 1400ms 부팅 안정화 대기 후 본 명령을 전송합니다.
     */
    private fun requestCarCommand(cmd: CarCommand) {
        val needsRfPower = cmd == CarCommand.UNLOCK ||
            cmd == CarCommand.LOCK ||
            cmd == CarCommand.REMOTE_START ||
            cmd == CarCommand.TRUNK

        if (!needsRfPower) {
            cancelWarmupLocked()
            enqueueAction(PendingAction.Command(cmd))
            return
        }

        // 이미 예열 대기 중이면 최종 실행할 본 명령만 최신 요청으로 갱신 (중복 예열 방지)
        if (warmupTargetCmd != null) {
            warmupTargetCmd = cmd
            _uiState.update { it.copy(lastMessage = "${cmd.label} 준비 중...") }
            return
        }

        val isPowerAlreadyOn = _uiState.value.status?.keyPowerOn == true
        if (isPowerAlreadyOn) {
            awaitingTargetCmd = cmd
            enqueueAction(PendingAction.Command(cmd))
        } else {
            // 장시간 0V 완전 방전된 스마트키 콜드 부팅 시 첫 버튼 입력이 POR 과도기에 씹히는 특성을 고려해
            // 콜드 상태에서의 열림(자동/수동 공통)은 항상 2차 확인 UNLOCK까지 한 세트로 전송
            if (cmd == CarCommand.UNLOCK) {
                autoUnlockFollowUpPending = true
            }
            warmupTargetCmd = cmd
            awaitingTargetCmd = null
            warmupTimerScheduled = false
            unconfirmedWarmupPowerOn = true
            _uiState.update { it.copy(lastMessage = "${cmd.label} 준비 중...") }
            enqueueAction(PendingAction.Command(CarCommand.KEY_POWER_ON))
        }
    }

    private fun closeGattLocked() {
        gatt?.close()
        gatt = null
        challengeChar = null
        commandChar = null
        statusChar = null
        configChar = null
        enableNotifyQueue.clear()
        initialReadQueue.clear()
    }

    private fun scheduleRescan(delayMs: Long) {
        mainHandler.removeCallbacks(rescanRunnable)
        mainHandler.postDelayed(rescanRunnable, delayMs)
    }

    private fun enableNextNotification(g: BluetoothGatt) {
        val chr = enableNotifyQueue.pollFirst()
        if (chr == null) {
            readNextInitialCharacteristic(g)
            return
        }
        g.setCharacteristicNotification(chr, true)
        val cccd = chr.getDescriptor(CarNokeyProtocol.CCCD_UUID)
        if (cccd == null) {
            enableNextNotification(g)
            return
        }
        val started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            @Suppress("DEPRECATION")
            g.writeDescriptor(cccd)
        }
        if (!started) {
            enableNotifyQueue.addFirst(chr)
            mainHandler.postDelayed({ if (g === gatt) enableNextNotification(g) }, 80L)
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
        uuid: UUID,
        bytes: ByteArray
    ) {
        when (uuid) {
            CarNokeyProtocol.CHALLENGE_UUID -> {
                val challenge = CarNokeyProtocol.parseChallenge(bytes) ?: return
                latestChallenge = challenge
                mainHandler.removeCallbacks(postWriteChallengePollRunnable)
                mainHandler.removeCallbacks(ackTimeoutRunnable)
                waitingAck = false
                if (initialSyncDone && !needsStatusPoll) {
                    if (pendingActions.isNotEmpty()) {
                        flushActionQueue()
                    } else if (warmupTargetCmd != null && !warmupTimerScheduled) {
                        // KEY_POWER_ON 완료 후 새 Challenge 확보 -> 1200ms 부팅 안정화 뒤 1차 명령 발사
                        warmupTimerScheduled = true
                        mainHandler.postDelayed(warmupDispatchRunnable, KEY_COLD_BOOT_DELAY_MS)
                    } else if (autoUnlockFollowUpPending && awaitingTargetCmd == null && !autoUnlockFollowUpScheduled) {
                        // 1차 UNLOCK 완료 직후 600ms 뒤 2차 확인 UNLOCK 전송 (콜드 부팅 첫 펄스 씹힘 완벽 방어)
                        autoUnlockFollowUpPending = false
                        autoUnlockFollowUpScheduled = true
                        mainHandler.postDelayed(autoUnlockFollowUpRunnable, AUTO_UNLOCK_FOLLOWUP_DELAY_MS)
                    }
                }
            }

            CarNokeyProtocol.CONFIG_UUID -> {
                val cfg = CarNokeyProtocol.parseConfig(bytes) ?: return
                val cur = _uiState.value
                _uiState.update {
                    it.copy(
                        valetMinutesRemaining = cfg.valetMinutesRemaining,
                        configSynced = true,
                        savingConfig = false
                    )
                }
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
                val lastCmdEnum = CarCommand.fromCode(status.lastCmd)

                // 실제 RF 명령 또는 전원 OFF가 정상 실행되었으면 미확정 예열 상태 해제
                if (status.lastResult == CommandResult.OK && (
                        lastCmdEnum == CarCommand.UNLOCK ||
                        lastCmdEnum == CarCommand.LOCK ||
                        lastCmdEnum == CarCommand.REMOTE_START ||
                        lastCmdEnum == CarCommand.TRUNK ||
                        lastCmdEnum == CarCommand.KEY_POWER_OFF
                    )
                ) {
                    unconfirmedWarmupPowerOn = false
                    if (lastCmdEnum != CarCommand.UNLOCK) {
                        manualPowerOnActive = false
                    }
                    if (awaitingTargetCmd == lastCmdEnum) {
                        awaitingTargetCmd = null
                    }
                } else if (awaitingTargetCmd != null && lastCmdEnum == awaitingTargetCmd) {
                    // BUSY/재시도 등 결과 수신 시에도 대기 해제
                    awaitingTargetCmd = null
                }

                val inFlightCmd = warmupTargetCmd ?: awaitingTargetCmd
                if (inFlightCmd != null) {
                    // 예열 및 본 명령 완료 전까지는 보드가 KEY_POWER_ON만으로 보낸 UNLOCKED_READY로 화면을 바꾸지 않음
                    val preservedState = _uiState.value.status?.state ?: CarState.LOCKED_IDLE
                    _uiState.update {
                        it.copy(
                            status = status.copy(state = preservedState),
                            savingConfig = false,
                            lastMessage = "${inFlightCmd.label} 준비 중..."
                        )
                    }
                    return
                }

                // KEY_POWER_ON(0x05)만 실행되고 실제 UNLOCK(0x01) 버튼이 눌리지 않은 유령 열림 상태 보정
                val isPowerOnlyGhostUnlock = status.state == CarState.UNLOCKED_READY &&
                    _uiState.value.valetMinutesRemaining == 0 &&
                    !manualPowerOnActive &&
                    (unconfirmedWarmupPowerOn || lastCmdEnum == CarCommand.KEY_POWER_ON)
                val effectiveStatus = if (isPowerOnlyGhostUnlock) {
                    status.copy(state = CarState.LOCKED_IDLE)
                } else {
                    status
                }

                val lastLabel = when (effectiveStatus.lastCmd) {
                    (CarNokeyProtocol.CMD_SET_CONFIG.toInt() and 0xFF) -> "설정 동기화"
                    else -> lastCmdEnum?.label ?: ""
                }
                _uiState.update {
                    it.copy(
                        status = effectiveStatus,
                        savingConfig = false,
                        lastMessage = if (lastLabel.isNotBlank()) {
                            "$lastLabel · ${effectiveStatus.lastResult.label}"
                        } else {
                            it.lastMessage
                        }
                    )
                }
                if (initialSyncDone) {
                    if (!waitingAck && latestChallenge != null &&
                        autoUnlockFollowUpPending && awaitingTargetCmd == null && !autoUnlockFollowUpScheduled
                    ) {
                        autoUnlockFollowUpPending = false
                        autoUnlockFollowUpScheduled = true
                        mainHandler.postDelayed(autoUnlockFollowUpRunnable, AUTO_UNLOCK_FOLLOWUP_DELAY_MS)
                    } else {
                        evaluateAppAutoKey()
                    }
                }
            }
        }
    }

    private fun evaluateAppAutoKey() {
        val st = _uiState.value
        if (!st.connected || !initialSyncDone) return
        if (!st.autoKeyEnabled || st.valetMinutesRemaining > 0) {
            resetAutoTimers()
            return
        }
        if (waitingAck || readingChallenge || readingStatus || readingRssi || warmupTargetCmd != null ||
            awaitingTargetCmd != null || autoUnlockFollowUpScheduled || pendingActions.isNotEmpty()
        ) {
            return
        }

        val rssi = activeRssi(st)
        if (rssi <= -120) {
            resetAutoTimers()
            return
        }

        val carState = st.status?.state ?: return
        if (carState == CarState.REMOTE_STARTING || carState == CarState.DRIVING) {
            resetAutoTimers()
            return
        }

        val now = SystemClock.elapsedRealtime()
        val cooldownOk = lastAutoActionMs == 0L || (now - lastAutoActionMs) >= AUTO_COOLDOWN_MS

        // 미무장 상태: 잠금 거리 이하 2초 유지 시 자동 열림 무장
        if (!st.autoUnlockArmed) {
            if (rssi <= st.lockRssiThreshold) {
                if (armFarCondSinceMs == 0L) armFarCondSinceMs = now
                if ((now - armFarCondSinceMs) >= AUTO_ARM_FAR_HOLD_MS) {
                    armFarCondSinceMs = 0L
                    setManualDisarmed(false)
                    _uiState.update { it.copy(autoUnlockArmed = true) }
                }
            } else {
                armFarCondSinceMs = 0L
            }
            if (carState == CarState.LOCKED_IDLE) return
        }

        // 자동 열림 판정
        if (carState == CarState.LOCKED_IDLE && st.autoUnlockArmed) {
            if (rssi >= st.unlockRssiThreshold && cooldownOk) {
                lockCondSinceMs = 0L
                if (unlockCondSinceMs == 0L) unlockCondSinceMs = now
                if ((now - unlockCondSinceMs) >= st.unlockHoldSec * 1000L) {
                    unlockCondSinceMs = 0L
                    lastAutoActionMs = now
                    autoUnlockFollowUpPending = true
                    requestCarCommand(CarCommand.UNLOCK)
                }
            } else {
                unlockCondSinceMs = 0L
            }
            return
        }

        // 자동 잠금 판정
        if (carState == CarState.UNLOCKED_READY) {
            if (rssi <= st.lockRssiThreshold && cooldownOk) {
                unlockCondSinceMs = 0L
                if (lockCondSinceMs == 0L) lockCondSinceMs = now
                if ((now - lockCondSinceMs) >= st.lockHoldSec * 1000L) {
                    lockCondSinceMs = 0L
                    lastAutoActionMs = now
                    setManualDisarmed(false)
                    if (!st.autoUnlockArmed) {
                        _uiState.update { it.copy(autoUnlockArmed = true) }
                    }
                    requestCarCommand(CarCommand.LOCK)
                }
            } else {
                lockCondSinceMs = 0L
            }
        }
    }

    fun startScan(forceRestart: Boolean = false, highPower: Boolean = false) {
        mainHandler.removeCallbacks(rescanRunnable)
        mainHandler.removeCallbacks(boostTimeoutRunnable)
        mainHandler.removeCallbacks(scanRefreshRunnable)
        val scanner = adapter?.bluetoothLeScanner
        if (scanner == null) {
            manualBoostActive = false
            _uiState.update { it.copy(scanning = false, statusText = "블루투스 꺼짐") }
            scheduleRescan(5000L)
            return
        }
        if (_uiState.value.scanning) {
            if (!forceRestart) return
            stopScan()
        }

        manualBoostActive = highPower
        val filter = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(CarNokeyProtocol.SERVICE_UUID))
            .build()
        val scanMode = when {
            highPower -> ScanSettings.SCAN_MODE_LOW_LATENCY
            _uiState.value.autoKeyEnabled -> ScanSettings.SCAN_MODE_BALANCED
            else -> ScanSettings.SCAN_MODE_LOW_POWER
        }
        val settings = ScanSettings.Builder()
            .setScanMode(scanMode)
            .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
            .build()

        _uiState.update { it.copy(scanning = true, statusText = "검색 중") }
        try {
            scanner.startScan(listOf(filter), settings, scanCallback)
            if (highPower) {
                mainHandler.postDelayed(boostTimeoutRunnable, BOOST_SCAN_DURATION_MS)
            } else if (_uiState.value.autoKeyEnabled) {
                mainHandler.postDelayed(scanRefreshRunnable, SCAN_REFRESH_INTERVAL_MS)
            }
        } catch (_: Exception) {
            manualBoostActive = false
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
        mainHandler.removeCallbacks(rssiReadTimeoutRunnable)
        mainHandler.removeCallbacks(postWriteChallengePollRunnable)
        mainHandler.removeCallbacks(rescanRunnable)
        mainHandler.removeCallbacks(ackTimeoutRunnable)
        mainHandler.removeCallbacks(flushRetryRunnable)
        cancelWarmupLocked()
        closeGattLocked()
        boardBackupSynced = false
        initialSyncDone = false
        readingChallenge = false
        readingStatus = false
        readingRssi = false
        needsStatusPoll = false
        lastWrittenCmd = null
        latestChallenge = null
        waitingAck = false
        pendingActions.clear()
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
        mainHandler.removeCallbacks(scanRefreshRunnable)
        manualBoostActive = false
        if (!_uiState.value.scanning) return
        try {
            adapter?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (_: Exception) {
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
            manualPowerOnActive = false
            resetAutoTimers()
            lastAutoActionMs = SystemClock.elapsedRealtime()
            setManualDisarmed(true)
            _uiState.update { it.copy(autoUnlockArmed = false) }
        } else if (cmd == CarCommand.UNLOCK) {
            setManualDisarmed(false)
        } else if (cmd == CarCommand.KEY_POWER_ON) {
            manualPowerOnActive = true
            unconfirmedWarmupPowerOn = false
        } else if (cmd == CarCommand.REMOTE_START) {
            manualPowerOnActive = false
            val rssi = activeRssi(_uiState.value)
            if (rssi > _uiState.value.lockRssiThreshold) {
                resetAutoTimers()
                setManualDisarmed(true)
                _uiState.update { it.copy(autoUnlockArmed = false) }
            }
        }
        requestCarCommand(cmd)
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
        } else if (!_uiState.value.connected && gatt == null) {
            startScan(forceRestart = true, highPower = false)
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
        if (!initialSyncDone) return
        if (latestChallenge == null) {
            requestFreshChallenge()
        } else {
            flushActionQueue()
        }
    }

    private fun flushActionQueue() {
        mainHandler.removeCallbacks(flushRetryRunnable)
        if (!initialSyncDone || waitingAck || readingChallenge || readingStatus || readingRssi) return
        val action = pendingActions.pollFirst() ?: return
        val challenge = latestChallenge
        if (challenge == null) {
            pendingActions.addFirst(action)
            requestFreshChallenge()
            return
        }
        val g = gatt ?: return

        val (targetChar, payload, msg) = when (action) {
            is PendingAction.Command -> {
                val chr = commandChar ?: return
                lastWrittenCmd = action.cmd
                val bytes = CarNokeyProtocol.buildSignedCommand(psk, challenge.nonce, action.cmd, challenge.nextCounter)
                Triple(chr, bytes, "${action.cmd.label} 요청 중")
            }

            is PendingAction.Config -> {
                val chr = configChar ?: return
                lastWrittenCmd = null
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

        val started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeCharacteristic(targetChar, payload, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) ==
                BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            targetChar.value = payload
            targetChar.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            @Suppress("DEPRECATION")
            g.writeCharacteristic(targetChar)
        }

        if (!started) {
            // GATT가 일시 Busy인 경우 Challenge를 보존하고 넉넉히 재시도
            if (action.retries < MAX_WRITE_RETRIES) {
                pendingActions.addFirst(action.withIncrementedRetry())
                mainHandler.postDelayed(flushRetryRunnable, 150L)
            } else {
                _uiState.update {
                    it.copy(
                        savingConfig = false,
                        lastMessage = "전송 바쁨 · 다시 시도해 주세요"
                    )
                }
                cancelWarmupLocked()
            }
            return
        }

        waitingAck = true
        latestChallenge = null
        mainHandler.removeCallbacks(ackTimeoutRunnable)
        mainHandler.postDelayed(ackTimeoutRunnable, ACK_TIMEOUT_MS)
        _uiState.update { it.copy(lastMessage = msg) }
    }

    fun close() {
        mainHandler.removeCallbacks(rssiPollRunnable)
        mainHandler.removeCallbacks(rssiReadTimeoutRunnable)
        mainHandler.removeCallbacks(postWriteChallengePollRunnable)
        mainHandler.removeCallbacks(connectTimeoutRunnable)
        mainHandler.removeCallbacks(rescanRunnable)
        mainHandler.removeCallbacks(boostTimeoutRunnable)
        mainHandler.removeCallbacks(scanRefreshRunnable)
        mainHandler.removeCallbacks(ackTimeoutRunnable)
        mainHandler.removeCallbacks(flushRetryRunnable)
        cancelWarmupLocked()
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
        private const val KEY_MANUAL_DISARMED = "manual_disarmed"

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
        private const val SCAN_REFRESH_INTERVAL_MS = 240_000L
        private const val MIN_AUTO_CONNECT_FLOOR_DBM = -95
        private const val MIN_AUTO_CONNECT_CEIL_DBM = -88
        private const val ACK_TIMEOUT_MS = 8_500L
        private const val RSSI_READ_TIMEOUT_MS = 2_200L
        private const val KEY_COLD_BOOT_DELAY_MS = 1_200L
        private const val AUTO_UNLOCK_FOLLOWUP_DELAY_MS = 600L
        private const val MAX_WRITE_RETRIES = 12
        private const val INITIAL_REMOTE_ARM_WAIT_MS = 5_000L
        private const val MANUAL_DISARM_CLEAR_DISCONNECT_MS = 10_000L
        private const val RSSI_POLL_AUTO_MS = 650L
        private const val RSSI_POLL_MANUAL_MS = 3_000L
        private const val AUTO_COOLDOWN_MS = 6_000L
        private const val AUTO_ARM_FAR_HOLD_MS = 2_000L
    }
}
