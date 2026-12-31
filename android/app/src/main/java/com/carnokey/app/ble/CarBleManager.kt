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
    val unlockRssiThreshold: Int = CarNokeyProtocol.DEFAULT_RSSI_UNLOCK_DBM,
    val lockRssiThreshold: Int = CarNokeyProtocol.DEFAULT_RSSI_LOCK_DBM,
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
 * BLE 스캔 · 연결 · Challenge-Response 인증 명령/설정 큐 · RSSI 모니터링 관리자
 */
@SuppressLint("MissingPermission")
class CarBleManager(private val context: Context) {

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

    private val _uiState = MutableStateFlow(CarUiState())
    val uiState: StateFlow<CarUiState> = _uiState.asStateFlow()

    private val rssiPollRunnable = object : Runnable {
        override fun run() {
            val activeGatt = gatt
            if (activeGatt != null && _uiState.value.connected) {
                activeGatt.readRemoteRssi()
                mainHandler.postDelayed(this, RSSI_POLL_INTERVAL_MS)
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
                    statusText = "검색 중"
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
                    _uiState.update { it.copy(connected = true, statusText = "동기화 중") }
                    g.discoverServices()
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    mainHandler.removeCallbacks(connectTimeoutRunnable)
                    mainHandler.removeCallbacks(rssiPollRunnable)
                    closeGattLocked()
                    latestChallenge = null
                    waitingAck = false
                    rssiSamples.clear()
                    _uiState.update {
                        it.copy(
                            connected = false,
                            savingConfig = false,
                            configSynced = false,
                            phoneRssiAvg = -127,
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
                mainHandler.postDelayed(rssiPollRunnable, RSSI_POLL_INTERVAL_MS)
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            mainHandler.post {
                if (g !== gatt) return@post
                enableNextNotification(g)
                if (enableNotifyQueue.isEmpty()) {
                    // 초기 Challenge 읽기는 Config가 있으면 Config Notify 직후 readQueue 대신 바로 Challenge → Config 순으로 진행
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
                rssiSamples.addLast(rssi)
                if (rssiSamples.size > 5) rssiSamples.removeFirst()
                val avg = rssiSamples.average().toInt()
                _uiState.update { it.copy(phoneRssiAvg = avg) }
            }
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
                _uiState.update {
                    it.copy(
                        autoKeyEnabled = cfg.autoEnabled,
                        unlockRssiThreshold = cfg.unlockRssiDbm,
                        lockRssiThreshold = cfg.lockRssiDbm,
                        valetMinutesRemaining = cfg.valetMinutesRemaining,
                        configSynced = true,
                        savingConfig = false
                    )
                }
            }

            CarNokeyProtocol.STATUS_UUID -> {
                val status = CarNokeyProtocol.parseStatus(bytes) ?: return
                val lastLabel = when (status.lastCmd) {
                    (CarNokeyProtocol.CMD_SET_CONFIG.toInt() and 0xFF) -> "설정 저장"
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
            }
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
        latestChallenge = null
        waitingAck = false
        rssiSamples.clear()
        _uiState.update {
            it.copy(
                connected = false,
                savingConfig = false,
                configSynced = false,
                phoneRssiAvg = -127,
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
        enqueueAction(PendingAction.Command(cmd))
    }

    fun updateConfig(
        autoEnabled: Boolean,
        unlockRssiDbm: Int,
        lockRssiDbm: Int,
        valetMin: Int = CarNokeyProtocol.VALET_KEEP
    ) {
        if (!_uiState.value.connected) {
            _uiState.update { it.copy(lastMessage = "차량 연결 후 설정을 저장할 수 있습니다") }
            return
        }
        if (configChar == null) {
            _uiState.update { it.copy(lastMessage = "펌웨어에 설정 채널이 없습니다") }
            return
        }
        _uiState.update { it.copy(savingConfig = true, lastMessage = "설정 저장 중") }
        enqueueAction(PendingAction.Config(autoEnabled, unlockRssiDbm, lockRssiDbm, valetMin))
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
        private const val CONNECT_TIMEOUT_MS = 10_000L
        private const val BOOST_SCAN_DURATION_MS = 15_000L
        private const val RSSI_POLL_INTERVAL_MS = 2_000L
    }
}
