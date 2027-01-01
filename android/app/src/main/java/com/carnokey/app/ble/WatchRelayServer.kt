package com.carnokey.app.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.util.Log
import androidx.core.content.ContextCompat
import com.carnokey.app.BuildConfig
import com.carnokey.app.protocol.CarNokeyProtocol
import com.carnokey.app.protocol.CarNokeyProtocol.CommandResult
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

/**
 * 스마트폰이 차량 보드(CarNokey-Seltos)와 연결되어 있는 동안에만 활성화되는 스마트워치용 암호화 BLE 중계 서버.
 * - 차 보드의 1대 동시 연결 제한을 보드 수정 없이 우회하여, 폰이 차와 연결된 상태에서도 시계로 문을 열고 잠글 수 있게 합니다.
 * - 차 보드와 100% 동일한 Challenge(16B Nonce + Counter) + HMAC-SHA256(32B PSK) 인증을 수행합니다.
 * - 차량 미연결 시(집·회사 등 평소)에는 광고를 완전히 종료하여 스마트폰 배터리 소모가 0입니다.
 */
@SuppressLint("MissingPermission")
class WatchRelayServer(
    private val context: Context,
    private val bleManager: CarBleManager
) {
    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val adapter: BluetoothAdapter? get() = bluetoothManager.adapter
    private val mainHandler = Handler(Looper.getMainLooper())
    private val secureRandom = SecureRandom()
    private val psk: ByteArray = CarNokeyProtocol.hexToBytes(BuildConfig.CARNOKEY_PSK_HEX)

    private var gattServer: BluetoothGattServer? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var challengeChar: BluetoothGattCharacteristic? = null
    private var commandChar: BluetoothGattCharacteristic? = null
    private var statusChar: BluetoothGattCharacteristic? = null

    private var active = false
    private var advertising = false
    private val currentNonce = ByteArray(CarNokeyProtocol.NONCE_LEN)
    private var nextCounter: Long = 1L
    private var lastRelayCmd: Int = 0
    private var lastRelayRes: CommandResult = CommandResult.OK
    private var latestCarState: CarUiState = CarUiState()

    private val connectedWatches = ConcurrentHashMap.newKeySet<BluetoothDevice>()
    private val challengeNotifyWatches = ConcurrentHashMap.newKeySet<String>()
    private val statusNotifyWatches = ConcurrentHashMap.newKeySet<String>()

    private fun hasAdvertisePermissions(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val advOk = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_ADVERTISE
            ) == PackageManager.PERMISSION_GRANTED
            val connOk = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
            return advOk && connOk
        }
        return true
    }

    fun syncWithCarState(state: CarUiState) {
        mainHandler.post {
            latestCarState = state
            if (state.connected) {
                startIfNeeded()
                pushStatusToWatches()
            } else {
                stop()
            }
        }
    }

    private fun rotateNonce() {
        secureRandom.nextBytes(currentNonce)
    }

    private fun currentChallengeBytes(): ByteArray =
        CarNokeyProtocol.encodeChallenge(currentNonce, nextCounter)

    private fun currentStatusBytes(): ByteArray =
        CarNokeyProtocol.encodeStatus(
            status = latestCarState.status,
            lastCmdOverride = if (lastRelayCmd != 0) lastRelayCmd else null,
            lastResultOverride = if (lastRelayCmd != 0) lastRelayRes else null
        )

    private fun startIfNeeded() {
        if (active) {
            if (!advertising) startAdvertising()
            return
        }
        val btAdapter = adapter ?: return
        if (!btAdapter.isEnabled || !hasAdvertisePermissions()) return

        rotateNonce()
        nextCounter = 1L
        lastRelayCmd = 0
        lastRelayRes = CommandResult.OK

        val server = try {
            bluetoothManager.openGattServer(context, gattServerCallback)
        } catch (e: Exception) {
            Log.w(TAG, "openGattServer failed: ${e.javaClass.simpleName}")
            null
        } ?: return

        val service = BluetoothGattService(
            CarNokeyProtocol.RELAY_SERVICE_UUID,
            BluetoothGattService.SERVICE_TYPE_PRIMARY
        )

        val chChallenge = BluetoothGattCharacteristic(
            CarNokeyProtocol.CHALLENGE_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ
        ).apply {
            addDescriptor(
                BluetoothGattDescriptor(
                    CarNokeyProtocol.CCCD_UUID,
                    BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
                )
            )
        }

        val chCommand = BluetoothGattCharacteristic(
            CarNokeyProtocol.COMMAND_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            BluetoothGattCharacteristic.PERMISSION_WRITE
        )

        val chStatus = BluetoothGattCharacteristic(
            CarNokeyProtocol.STATUS_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ
        ).apply {
            addDescriptor(
                BluetoothGattDescriptor(
                    CarNokeyProtocol.CCCD_UUID,
                    BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
                )
            )
        }

        service.addCharacteristic(chChallenge)
        service.addCharacteristic(chCommand)
        service.addCharacteristic(chStatus)

        val added = try {
            server.addService(service)
        } catch (_: Exception) {
            false
        }
        if (!added) {
            try {
                server.close()
            } catch (_: Exception) {}
            return
        }

        gattServer = server
        challengeChar = chChallenge
        commandChar = chCommand
        statusChar = chStatus
        active = true

        startAdvertising()
    }

    private fun startAdvertising() {
        if (advertising) return
        val btAdapter = adapter ?: return
        if (!btAdapter.isEnabled || !hasAdvertisePermissions()) return
        val adv = btAdapter.bluetoothLeAdvertiser ?: return

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
            .setConnectable(true)
            .build()

        // 128-bit RELAY_SERVICE_UUID (20B) -> 31B Legacy Advertising 한도 내 정확히 수용
        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addServiceUuid(ParcelUuid(CarNokeyProtocol.RELAY_SERVICE_UUID))
            .build()

        // Zepp OS 등 다양한 임베디드 BLE 스캐너가 16-bit Service Data로도 즉시 식별하도록 Scan Response 병행 송출
        val scanResponse = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addServiceData(
                ParcelUuid(CarNokeyProtocol.RELAY_SCAN_DATA_UUID),
                CarNokeyProtocol.RELAY_SCAN_MAGIC
            )
            .build()

        try {
            adv.startAdvertising(settings, data, scanResponse, advertiseCallback)
            advertiser = adv
        } catch (e: Exception) {
            Log.w(TAG, "startAdvertising failed: ${e.javaClass.simpleName}")
        }
    }

    fun stop() {
        mainHandler.post {
            if (advertising) {
                try {
                    advertiser?.stopAdvertising(advertiseCallback)
                } catch (_: Exception) {}
                advertising = false
            }
            advertiser = null
            connectedWatches.clear()
            challengeNotifyWatches.clear()
            statusNotifyWatches.clear()
            if (active || gattServer != null) {
                try {
                    gattServer?.clearServices()
                    gattServer?.close()
                } catch (_: Exception) {}
                gattServer = null
                challengeChar = null
                commandChar = null
                statusChar = null
                active = false
            }
        }
    }

    private fun notifyCharacteristic(
        device: BluetoothDevice,
        characteristic: BluetoothGattCharacteristic,
        payload: ByteArray
    ) {
        val server = gattServer ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                server.notifyCharacteristicChanged(device, characteristic, false, payload)
            } else {
                @Suppress("DEPRECATION")
                characteristic.value = payload
                @Suppress("DEPRECATION")
                server.notifyCharacteristicChanged(device, characteristic, false)
            }
        } catch (_: Exception) {}
    }

    private fun pushChallengeToWatches() {
        val ch = challengeChar ?: return
        val bytes = currentChallengeBytes()
        for (watch in connectedWatches) {
            if (challengeNotifyWatches.contains(watch.address)) {
                notifyCharacteristic(watch, ch, bytes)
            }
        }
    }

    private fun pushStatusToWatches() {
        val ch = statusChar ?: return
        val bytes = currentStatusBytes()
        for (watch in connectedWatches) {
            if (statusNotifyWatches.contains(watch.address)) {
                notifyCharacteristic(watch, ch, bytes)
            }
        }
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            advertising = true
            Log.i(TAG, "Watch BLE relay advertising active")
        }

        override fun onStartFailure(errorCode: Int) {
            advertising = false
            Log.w(TAG, "Watch BLE relay advertise failed: $errorCode")
        }
    }

    private val gattServerCallback = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            mainHandler.post {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    connectedWatches.add(device)
                    rotateNonce()
                    Log.i(TAG, "Watch connected to phone relay")
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    connectedWatches.remove(device)
                    challengeNotifyWatches.remove(device.address)
                    statusNotifyWatches.remove(device.address)
                    Log.i(TAG, "Watch disconnected from phone relay")
                    // 일부 기기에서 연결 시 광고가 중단되므로 아직 차량 연결 중이면 재광고 보장
                    if (active && latestCarState.connected) {
                        advertising = false
                        startAdvertising()
                    }
                }
            }
        }

        override fun onCharacteristicReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic
        ) {
            mainHandler.post {
                val server = gattServer ?: return@post
                val full = when (characteristic.uuid) {
                    CarNokeyProtocol.CHALLENGE_UUID -> currentChallengeBytes()
                    CarNokeyProtocol.STATUS_UUID -> currentStatusBytes()
                    else -> null
                }
                if (full == null) {
                    server.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null)
                    return@post
                }
                val slice = if (offset <= 0) {
                    full
                } else if (offset < full.size) {
                    full.copyOfRange(offset, full.size)
                } else {
                    ByteArray(0)
                }
                server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, slice)
            }
        }

        override fun onDescriptorReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            descriptor: BluetoothGattDescriptor
        ) {
            mainHandler.post {
                val server = gattServer ?: return@post
                val enabled = when (descriptor.characteristic.uuid) {
                    CarNokeyProtocol.CHALLENGE_UUID -> challengeNotifyWatches.contains(device.address)
                    CarNokeyProtocol.STATUS_UUID -> statusNotifyWatches.contains(device.address)
                    else -> false
                }
                val value = if (enabled) {
                    BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                } else {
                    BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
                }
                server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, value)
            }
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?
        ) {
            mainHandler.post {
                val server = gattServer ?: return@post
                val enable = value != null && value.isNotEmpty() && value[0].toInt() != 0
                when (descriptor.characteristic.uuid) {
                    CarNokeyProtocol.CHALLENGE_UUID -> {
                        if (enable) challengeNotifyWatches.add(device.address)
                        else challengeNotifyWatches.remove(device.address)
                    }
                    CarNokeyProtocol.STATUS_UUID -> {
                        if (enable) statusNotifyWatches.add(device.address)
                        else statusNotifyWatches.remove(device.address)
                    }
                }
                if (responseNeeded) {
                    server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                }
                if (enable && descriptor.characteristic.uuid == CarNokeyProtocol.CHALLENGE_UUID) {
                    challengeChar?.let { notifyCharacteristic(device, it, currentChallengeBytes()) }
                } else if (enable && descriptor.characteristic.uuid == CarNokeyProtocol.STATUS_UUID) {
                    statusChar?.let { notifyCharacteristic(device, it, currentStatusBytes()) }
                }
            }
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?
        ) {
            val copy = value?.copyOf()
            mainHandler.post {
                val server = gattServer ?: return@post
                if (characteristic.uuid != CarNokeyProtocol.COMMAND_UUID || copy == null || offset != 0) {
                    if (responseNeeded) {
                        server.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null)
                    }
                    return@post
                }

                if (responseNeeded) {
                    server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                }

                lastRelayCmd = copy[0].toInt() and 0xFF
                val (verifiedCmd, result) = CarNokeyProtocol.verifySignedCommand(
                    psk = psk,
                    currentNonce = currentNonce,
                    nextCounter = nextCounter,
                    packet = copy
                )
                lastRelayRes = result

                if (result == CommandResult.OK && verifiedCmd != null) {
                    val recvCounter = ByteBuffer.wrap(copy, 1, 4)
                        .order(ByteOrder.LITTLE_ENDIAN)
                        .int
                        .toLong() and 0xFFFF_FFFFL
                    nextCounter = recvCounter + 1L
                    Log.i(TAG, "Verified watch relay command: ${verifiedCmd.name}")
                    bleManager.sendCommand(verifiedCmd)
                } else {
                    Log.w(TAG, "Rejected watch relay command: res=${result.name}")
                }

                rotateNonce()
                pushStatusToWatches()
                pushChallengeToWatches()
            }
        }
    }

    companion object {
        private const val TAG = "CarNokeyWatchRelay"
    }
}
