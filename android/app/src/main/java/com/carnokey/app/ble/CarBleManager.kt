package com.carnokey.app.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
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

data class CarUiState(
    val connected: Boolean = false,
    val scanning: Boolean = false,
    val statusText: String = "대기 중",
    val autoKeyEnabled: Boolean = true,
    val unlockRssiThreshold: Int = CarNokeyProtocol.DEFAULT_RSSI_UNLOCK_DBM,
    val lockRssiThreshold: Int = CarNokeyProtocol.DEFAULT_RSSI_LOCK_DBM,
    val phoneRssiAvg: Int = -127,
    val status: StatusPacket? = null,
    val lastMessage: String = "",
    val usingTestPsk: Boolean = BuildConfig.USING_TEST_PSK
)

/**
 * BLE 스캔 · 연결 · Challenge-Response 인증 명령 큐 · RSSI 모니터링 관리자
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

    private var latestChallenge: ChallengePacket? = null
    private val pendingCommands = ArrayDeque<CarCommand>()
    private var waitingCommandAck = false
    private val rssiSamples = ArrayDeque<Int>()
    private val enableNotifyQueue = ArrayDeque<BluetoothGattCharacteristic>()

    private val _uiState = MutableStateFlow(CarUiState())
    val uiState: StateFlow<CarUiState> = _uiState.asStateFlow()

    private val rssiPollRunnable = object : Runnable {
        override fun run() {
            val activeGatt = gatt
            if (activeGatt != null && _uiState.value.connected) {
                activeGatt.readRemoteRssi()
                mainHandler.postDelayed(this, 1000L)
            }
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            stopScan()
            _uiState.update { it.copy(statusText = "CarNokey 발견 · 연결 중...") }
            gatt = result.device.connectGatt(context, true, gattCallback, android.bluetooth.BluetoothDevice.TRANSPORT_LE)
        }

        override fun onScanFailed(errorCode: Int) {
            _uiState.update { it.copy(scanning = false, statusText = "스캔 실패 (코드: $errorCode)") }
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                _uiState.update { it.copy(connected = true, statusText = "연결됨 · 서비스 탐색 중...") }
                g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                mainHandler.removeCallbacks(rssiPollRunnable)
                latestChallenge = null
                waitingCommandAck = false
                rssiSamples.clear()
                _uiState.update {
                    it.copy(
                        connected = false,
                        phoneRssiAvg = -127,
                        statusText = "연결 해제됨 (재연결 대기)"
                    )
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                _uiState.update { it.copy(statusText = "서비스 탐색 실패 ($status)") }
                return
            }
            val service = g.getService(CarNokeyProtocol.SERVICE_UUID)
            if (service == null) {
                _uiState.update { it.copy(statusText = "CarNokey 서비스를 찾을 수 없음") }
                return
            }

            challengeChar = service.getCharacteristic(CarNokeyProtocol.CHALLENGE_UUID)
            commandChar = service.getCharacteristic(CarNokeyProtocol.COMMAND_UUID)
            statusChar = service.getCharacteristic(CarNokeyProtocol.STATUS_UUID)

            enableNotifyQueue.clear()
            challengeChar?.let { enableNotifyQueue.add(it) }
            statusChar?.let { enableNotifyQueue.add(it) }

            _uiState.update { it.copy(statusText = "연결 완료") }
            enableNextNotification(g)
            mainHandler.removeCallbacks(rssiPollRunnable)
            mainHandler.postDelayed(rssiPollRunnable, 1000L)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            enableNextNotification(g)
            if (enableNotifyQueue.isEmpty()) {
                challengeChar?.let { g.readCharacteristic(it) }
            }
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicRead(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                handleCharacteristicValue(characteristic.uuid, characteristic.value ?: return)
            }
        }

        override fun onCharacteristicRead(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int
        ) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                handleCharacteristicValue(characteristic.uuid, value)
            }
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            handleCharacteristicValue(characteristic.uuid, characteristic.value ?: return)
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            handleCharacteristicValue(characteristic.uuid, value)
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            if (characteristic.uuid == CarNokeyProtocol.COMMAND_UUID && status != BluetoothGatt.GATT_SUCCESS) {
                waitingCommandAck = false
                _uiState.update { it.copy(lastMessage = "명령 전송 실패 (status=$status)") }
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

    private fun handleCharacteristicValue(uuid: java.util.UUID, bytes: ByteArray) {
        when (uuid) {
            CarNokeyProtocol.CHALLENGE_UUID -> {
                val challenge = CarNokeyProtocol.parseChallenge(bytes) ?: return
                latestChallenge = challenge
                waitingCommandAck = false
                flushCommandQueue()
            }

            CarNokeyProtocol.STATUS_UUID -> {
                val status = CarNokeyProtocol.parseStatus(bytes) ?: return
                val lastCmdLabel = CarCommand.fromCode(status.lastCmd)?.label ?: "-"
                _uiState.update {
                    it.copy(
                        status = status,
                        lastMessage = if (status.lastCmd != 0) {
                            "$lastCmdLabel: ${status.lastResult.label}"
                        } else {
                            it.lastMessage
                        }
                    )
                }
            }
        }
    }

    fun startScan() {
        val scanner = adapter?.bluetoothLeScanner
        if (scanner == null) {
            _uiState.update { it.copy(statusText = "블루투스를 켜주세요") }
            return
        }
        if (_uiState.value.scanning) return

        val filter = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(CarNokeyProtocol.SERVICE_UUID))
            .build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
            .build()

        _uiState.update { it.copy(scanning = true, statusText = "CarNokey 검색 중...") }
        scanner.startScan(listOf(filter), settings, scanCallback)
    }

    fun stopScan() {
        if (!_uiState.value.scanning) return
        adapter?.bluetoothLeScanner?.stopScan(scanCallback)
        _uiState.update { it.copy(scanning = false) }
    }

    fun setAutoKeyEnabled(enabled: Boolean) {
        _uiState.update { it.copy(autoKeyEnabled = enabled) }
    }

    fun sendCommand(cmd: CarCommand) {
        if (!_uiState.value.connected) {
            _uiState.update { it.copy(lastMessage = "차량 키와 연결되어 있지 않습니다") }
            return
        }
        pendingCommands.addLast(cmd)
        if (latestChallenge == null) {
            val g = gatt
            val c = challengeChar
            if (g != null && c != null) g.readCharacteristic(c)
        } else {
            flushCommandQueue()
        }
    }

    private fun flushCommandQueue() {
        if (waitingCommandAck) return
        val cmd = pendingCommands.pollFirst() ?: return
        val challenge = latestChallenge ?: return
        val g = gatt ?: return
        val chr = commandChar ?: return

        val payload = CarNokeyProtocol.buildSignedCommand(
            psk = psk,
            nonce = challenge.nonce,
            cmd = cmd,
            counter = challenge.nextCounter
        )

        waitingCommandAck = true
        latestChallenge = null

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeCharacteristic(chr, payload, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
        } else {
            @Suppress("DEPRECATION")
            chr.value = payload
            chr.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            @Suppress("DEPRECATION")
            g.writeCharacteristic(chr)
        }
        _uiState.update { it.copy(lastMessage = "${cmd.label} 명령 전송 중...") }
    }

    fun close() {
        mainHandler.removeCallbacks(rssiPollRunnable)
        stopScan()
        gatt?.close()
        gatt = null
    }
}
