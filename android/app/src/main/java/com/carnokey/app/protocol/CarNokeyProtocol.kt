package com.carnokey.app.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder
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
    val CHALLENGE_UUID: UUID = UUID.fromString("7a9c0002-4e3b-4c9a-9f12-8b7d6e5a4c00")
    val COMMAND_UUID: UUID = UUID.fromString("7a9c0003-4e3b-4c9a-9f12-8b7d6e5a4c00")
    val STATUS_UUID: UUID = UUID.fromString("7a9c0004-4e3b-4c9a-9f12-8b7d6e5a4c00")
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    const val NONCE_LEN = 16
    const val HMAC_TRUNC_LEN = 16
    const val CHALLENGE_PACKET_LEN = 20
    const val COMMAND_PACKET_LEN = 21
    const val STATUS_PACKET_LEN = 8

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
        LOCKED_IDLE(0, "잠금 대기 (키 OFF)"),
        UNLOCKED_READY(1, "열림 · 시동 가능 (키 ON)"),
        DRIVING(2, "주행 중 (진동 감지)"),
        REMOTE_STARTING(3, "원격시동 실행 중");

        companion object {
            fun fromCode(code: Int): CarState = entries.firstOrNull { it.code == code } ?: LOCKED_IDLE
        }
    }

    enum class CommandResult(val code: Int, val label: String) {
        OK(0x00, "성공"),
        AUTH_FAIL(0x01, "인증 실패"),
        REPLAY(0x02, "재전송 차단"),
        BUSY(0x03, "동작 중"),
        LOW_BAT(0x04, "건전지 저전압"),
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
}
