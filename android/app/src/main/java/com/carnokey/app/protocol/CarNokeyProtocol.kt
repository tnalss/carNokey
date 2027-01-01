package com.carnokey.app.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * CarNokey BLE GATT 프로토콜 규격 정의
 * (docs/02_PROTOCOL_AND_SECURITY.md 및 firmware/include/config.h 와 100% 일치)
 */
object CarNokeyProtocol {
    const val DEVICE_NAME = "CarNokey-Seltos"

    val SERVICE_UUID: UUID = UUID.fromString("7a9c0001-4e3b-4c9a-9f12-8b7d6e5a4c00")
    val RELAY_SERVICE_UUID: UUID = UUID.fromString("7a9c1001-4e3b-4c9a-9f12-8b7d6e5a4c00")
    val RELAY_SCAN_DATA_UUID: UUID = UUID.fromString("0000c9a1-0000-1000-8000-00805f9b34fb")
    val RELAY_SCAN_MAGIC: ByteArray = byteArrayOf(0x43, 0x4E, 0x4B, 0x31) // "CNK1"
    val CHALLENGE_UUID: UUID = UUID.fromString("7a9c0002-4e3b-4c9a-9f12-8b7d6e5a4c00")
    val COMMAND_UUID: UUID = UUID.fromString("7a9c0003-4e3b-4c9a-9f12-8b7d6e5a4c00")
    val STATUS_UUID: UUID = UUID.fromString("7a9c0004-4e3b-4c9a-9f12-8b7d6e5a4c00")
    val CONFIG_UUID: UUID = UUID.fromString("7a9c0005-4e3b-4c9a-9f12-8b7d6e5a4c00")
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    const val NONCE_LEN = 16
    const val HMAC_TRUNC_LEN = 16
    const val CHALLENGE_PACKET_LEN = 20
    const val COMMAND_PACKET_LEN = 21
    const val STATUS_PACKET_LEN = 8
    const val CONFIG_READ_LEN = 4
    const val CONFIG_WRITE_LEN = 24

    const val CMD_SET_CONFIG: Byte = 0x08
    const val VALET_KEEP: Int = 0xFF
    const val VALET_MAX_MIN: Int = 60

    const val RSSI_UNLOCK_MIN = -85
    const val RSSI_UNLOCK_MAX = -45
    const val RSSI_LOCK_MIN = -100
    const val RSSI_LOCK_MAX = -55
    const val RSSI_HYST_MIN_GAP = 8

    const val FLAG_VIBRATION = 0x01
    const val FLAG_LOW_BAT_WARN = 0x02

    const val DEFAULT_RSSI_UNLOCK_DBM = -65
    const val DEFAULT_RSSI_LOCK_DBM = -85
    const val BAT_WARN_MV = 2600

    enum class CarCommand(val code: Byte, val label: String) {
        UNLOCK(0x01, "열림"),
        LOCK(0x02, "잠금"),
        REMOTE_START(0x03, "원격시동"),
        TRUNK(0x04, "트렁크"),
        KEY_POWER_ON(0x05, "키 전원 ON"),
        KEY_POWER_OFF(0x06, "키 전원 OFF"),
        PING(0x07, "상태 갱신");

        companion object {
            fun fromCode(code: Int): CarCommand? = entries.firstOrNull { (it.code.toInt() and 0xFF) == code }
        }
    }

    enum class CarState(val code: Int, val label: String) {
        LOCKED_IDLE(0, "잠금"),
        UNLOCKED_READY(1, "열림"),
        DRIVING(2, "주행 중"),
        REMOTE_STARTING(3, "원격시동 중");

        companion object {
            fun fromCode(code: Int): CarState = entries.firstOrNull { it.code == code } ?: LOCKED_IDLE
        }
    }

    enum class CommandResult(val code: Int, val label: String) {
        OK(0x00, "완료"),
        AUTH_FAIL(0x01, "인증 실패"),
        REPLAY(0x02, "재전송 차단"),
        BUSY(0x03, "동작 중"),
        LOW_BAT(0x04, "전압 낮음"),
        UNKNOWN_CMD(0xFF, "알 수 없는 명령");

        companion object {
            fun fromCode(code: Int): CommandResult = entries.firstOrNull { it.code == code } ?: UNKNOWN_CMD
        }
    }

    data class ChallengePacket(
        val nonce: ByteArray,
        val nextCounter: Long
    )

    data class StatusPacket(
        val state: CarState,
        val keyPowerOn: Boolean,
        val batteryMv: Int,
        val rssiAvg: Int,
        val lastCmd: Int,
        val lastResult: CommandResult,
        val flags: Int
    ) {
        val vibrationRecent: Boolean get() = (flags and FLAG_VIBRATION) != 0
        val lowBatteryWarn: Boolean get() = (flags and FLAG_LOW_BAT_WARN) != 0 || batteryMv <= BAT_WARN_MV
    }

    data class ConfigPacket(
        val autoEnabled: Boolean,
        val unlockRssiDbm: Int,
        val lockRssiDbm: Int,
        val valetMinutesRemaining: Int
    )

    fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim()
        require(clean.length % 2 == 0) { "HEX 문자열 길이가 짝수여야 합니다." }
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    fun parseChallenge(bytes: ByteArray): ChallengePacket? {
        if (bytes.size != CHALLENGE_PACKET_LEN) return null
        val nonce = bytes.copyOfRange(0, NONCE_LEN)
        val bb = ByteBuffer.wrap(bytes, NONCE_LEN, 4).order(ByteOrder.LITTLE_ENDIAN)
        val nextCounter = bb.int.toLong() and 0xFFFF_FFFFL
        return ChallengePacket(nonce, nextCounter)
    }

    fun parseStatus(bytes: ByteArray): StatusPacket? {
        if (bytes.size != STATUS_PACKET_LEN) return null
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val stateCode = bb.get().toInt() and 0xFF
        val keyPwr = (bb.get().toInt() and 0xFF) != 0
        val battMv = bb.short.toInt() and 0xFFFF
        val rssiAvg = bb.get().toInt() // signed int8
        val lastCmd = bb.get().toInt() and 0xFF
        val lastRes = bb.get().toInt() and 0xFF
        val flags = bb.get().toInt() and 0xFF

        return StatusPacket(
            state = CarState.fromCode(stateCode),
            keyPowerOn = keyPwr,
            batteryMv = battMv,
            rssiAvg = rssiAvg,
            lastCmd = lastCmd,
            lastResult = CommandResult.fromCode(lastRes),
            flags = flags
        )
    }

    fun parseConfig(bytes: ByteArray): ConfigPacket? {
        if (bytes.size != CONFIG_READ_LEN) return null
        val autoEnabled = (bytes[0].toInt() and 0xFF) != 0
        val unlockRssi = bytes[1].toInt() // signed int8
        val lockRssi = bytes[2].toInt()   // signed int8
        val valetMinRem = bytes[3].toInt() and 0xFF
        return ConfigPacket(autoEnabled, unlockRssi, lockRssi, valetMinRem)
    }

    /**
     * 21바이트 서명 명령 패킷 생성:
     *   [cmd(1B) | counter_le(4B) | HMAC-SHA256(PSK, nonce || cmd || counter_le)[0..15]]
     */
    fun buildSignedCommand(
        psk: ByteArray,
        nonce: ByteArray,
        cmd: CarCommand,
        counter: Long
    ): ByteArray {
        require(psk.size == 32) { "PSK는 32바이트여야 합니다." }
        require(nonce.size == NONCE_LEN) { "Nonce는 16바이트여야 합니다." }

        val counterInt = counter.toInt()
        val authMsg = ByteBuffer.allocate(NONCE_LEN + 1 + 4)
            .order(ByteOrder.LITTLE_ENDIAN)
            .put(nonce)
            .put(cmd.code)
            .putInt(counterInt)
            .array()

        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(psk, "HmacSHA256"))
        val fullMac = mac.doFinal(authMsg)

        return ByteBuffer.allocate(COMMAND_PACKET_LEN)
            .order(ByteOrder.LITTLE_ENDIAN)
            .put(cmd.code)
            .putInt(counterInt)
            .put(fullMac, 0, HMAC_TRUNC_LEN)
            .array()
    }

    /**
     * 24바이트 서명 설정 패킷 생성 (UUID_CHAR_CONFIG 쓰기용):
     *   [auto(1B) | unlockRssi(1B) | lockRssi(1B) | valetMin(1B) | counter_le(4B) | hmac_trunc(16B)]
     *   HMAC 입력(25B): nonce(16B) || 0x08(1B) || body(4B) || counter_le(4B)
     */
    fun buildSignedConfig(
        psk: ByteArray,
        nonce: ByteArray,
        autoEnabled: Boolean,
        unlockRssiDbm: Int,
        lockRssiDbm: Int,
        valetMin: Int,
        counter: Long
    ): ByteArray {
        require(psk.size == 32) { "PSK는 32바이트여야 합니다." }
        require(nonce.size == NONCE_LEN) { "Nonce는 16바이트여야 합니다." }

        val autoByte: Byte = if (autoEnabled) 1 else 0
        val unlockByte: Byte = unlockRssiDbm.coerceIn(RSSI_UNLOCK_MIN, RSSI_UNLOCK_MAX).toByte()
        val maxLock = (unlockRssiDbm.coerceIn(RSSI_UNLOCK_MIN, RSSI_UNLOCK_MAX) - RSSI_HYST_MIN_GAP)
            .coerceAtMost(RSSI_LOCK_MAX)
        val lockByte: Byte = lockRssiDbm.coerceIn(RSSI_LOCK_MIN, maxLock).toByte()
        val valetByte: Byte = if (valetMin == VALET_KEEP) {
            VALET_KEEP.toByte()
        } else {
            valetMin.coerceIn(0, VALET_MAX_MIN).toByte()
        }

        val counterInt = counter.toInt()
        val authMsg = ByteBuffer.allocate(NONCE_LEN + 1 + 4 + 4)
            .order(ByteOrder.LITTLE_ENDIAN)
            .put(nonce)
            .put(CMD_SET_CONFIG)
            .put(autoByte)
            .put(unlockByte)
            .put(lockByte)
            .put(valetByte)
            .putInt(counterInt)
            .array()

        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(psk, "HmacSHA256"))
        val fullMac = mac.doFinal(authMsg)

        return ByteBuffer.allocate(CONFIG_WRITE_LEN)
            .order(ByteOrder.LITTLE_ENDIAN)
            .put(autoByte)
            .put(unlockByte)
            .put(lockByte)
            .put(valetByte)
            .putInt(counterInt)
            .put(fullMac, 0, HMAC_TRUNC_LEN)
            .array()
    }

    fun encodeChallenge(nonce: ByteArray, nextCounter: Long): ByteArray {
        require(nonce.size == NONCE_LEN) { "Nonce는 16바이트여야 합니다." }
        return ByteBuffer.allocate(CHALLENGE_PACKET_LEN)
            .order(ByteOrder.LITTLE_ENDIAN)
            .put(nonce)
            .putInt(nextCounter.toInt())
            .array()
    }

    fun encodeStatus(
        status: StatusPacket?,
        lastCmdOverride: Int? = null,
        lastResultOverride: CommandResult? = null
    ): ByteArray {
        val stateByte = (status?.state?.code ?: CarState.LOCKED_IDLE.code).toByte()
        val pwrByte: Byte = if (status?.keyPowerOn == true) 1 else 0
        val battShort = (status?.batteryMv ?: 3300).coerceIn(0, 65535).toShort()
        val rssiByte = (status?.rssiAvg ?: -127).coerceIn(-127, 20).toByte()
        val cmdByte = ((lastCmdOverride ?: status?.lastCmd ?: 0) and 0xFF).toByte()
        val resByte = ((lastResultOverride?.code ?: status?.lastResult?.code ?: CommandResult.OK.code) and 0xFF).toByte()
        val flagsByte = ((status?.flags ?: 0) and 0xFF).toByte()

        return ByteBuffer.allocate(STATUS_PACKET_LEN)
            .order(ByteOrder.LITTLE_ENDIAN)
            .put(stateByte)
            .put(pwrByte)
            .putShort(battShort)
            .put(rssiByte)
            .put(cmdByte)
            .put(resByte)
            .put(flagsByte)
            .array()
    }

    /**
     * 시계(Watch)로부터 수신한 21바이트 서명 명령 패킷을 상수 시간 HMAC-SHA256으로 검증합니다.
     */
    fun verifySignedCommand(
        psk: ByteArray,
        currentNonce: ByteArray,
        nextCounter: Long,
        packet: ByteArray
    ): Pair<CarCommand?, CommandResult> {
        if (psk.size != 32 || currentNonce.size != NONCE_LEN || packet.size != COMMAND_PACKET_LEN) {
            return null to CommandResult.AUTH_FAIL
        }
        val cmdCode = packet[0].toInt() and 0xFF
        val recvCounter = ByteBuffer.wrap(packet, 1, 4)
            .order(ByteOrder.LITTLE_ENDIAN)
            .int
            .toLong() and 0xFFFF_FFFFL

        if (recvCounter < nextCounter) {
            return CarCommand.fromCode(cmdCode) to CommandResult.REPLAY
        }

        val authMsg = ByteBuffer.allocate(NONCE_LEN + 1 + 4)
            .order(ByteOrder.LITTLE_ENDIAN)
            .put(currentNonce)
            .put(packet[0])
            .putInt(recvCounter.toInt())
            .array()

        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(psk, "HmacSHA256"))
        val expectedTrunc = mac.doFinal(authMsg).copyOfRange(0, HMAC_TRUNC_LEN)
        val recvTrunc = packet.copyOfRange(5, 5 + HMAC_TRUNC_LEN)

        if (!MessageDigest.isEqual(expectedTrunc, recvTrunc)) {
            return CarCommand.fromCode(cmdCode) to CommandResult.AUTH_FAIL
        }

        val parsedCmd = CarCommand.fromCode(cmdCode)
            ?: return null to CommandResult.UNKNOWN_CMD
        return parsedCmd to CommandResult.OK
    }
}
