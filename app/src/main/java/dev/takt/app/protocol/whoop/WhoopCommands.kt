package dev.takt.app.protocol.whoop

import dev.takt.app.protocol.whoop.WhoopFraming.BandProfile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Byte-exact WHOOP 5.0 MG (Gen5) & WHOOP 4.0 (Gen4) command builders
 * ported from OpenStrap/protocol (`constants.dart` & `commands.dart`),
 * including the hard safety gate preventing destructive NVM/firmware commands.
 */
object WhoopCommands {
    // Packet types (inner[0])
    const val PKT_COMMAND = 0x23
    const val PKT_COMMAND_RESPONSE = 0x24
    const val PKT_REALTIME_DATA = 0x28
    const val PKT_REALTIME_RAW = 0x2B
    const val PKT_HISTORICAL_DATA = 0x2F
    const val PKT_EVENT = 0x30
    const val PKT_METADATA = 0x31
    const val PKT_REALTIME_IMU = 0x33

    // Safe command opcodes
    const val CMD_LINK_VALID = 0x01
    const val CMD_TOGGLE_REALTIME_HR = 0x03
    const val CMD_SET_CLOCK = 0x0A
    const val CMD_GET_CLOCK = 0x0B
    const val CMD_RUN_HAPTIC_MAVERICK = 0x13 // Gen5 / WHOOP 5 MG instant haptic buzz!
    const val CMD_ABORT_HISTORICAL = 0x14
    const val CMD_SEND_HISTORICAL = 0x16
    const val CMD_HISTORICAL_RESULT = 0x17
    const val CMD_GET_BATTERY = 0x1A
    const val CMD_GET_DATA_RANGE = 0x22
    const val CMD_GET_HELLO_HARVARD = 0x23
    const val CMD_SEND_EVENTS = 0x30
    const val CMD_SET_ALARM_TIME = 0x42
    const val CMD_GET_ALARM_TIME = 0x43
    const val CMD_RUN_ALARM = 0x44
    const val CMD_DISABLE_ALARM = 0x45
    const val CMD_RUN_HAPTICS_GEN4 = 0x4F
    const val CMD_GET_BODY_STATUS = 0x54
    const val CMD_ENTER_HIGH_FREQ_SYNC = 0x60
    const val CMD_EXIT_HIGH_FREQ_SYNC = 0x61
    const val CMD_TOGGLE_IMU = 0x6A
    const val CMD_STOP_HAPTICS = 0x7A
    const val CMD_SELECT_WRIST = 0x7B
    const val CMD_LABRADOR_DATA_GEN = 0x7C
    const val CMD_LABRADOR_RAW_SAVE = 0x7D
    const val CMD_LABRADOR_LIVE_RAW_ECG = 0x7E
    const val CMD_LABRADOR_FILTERED = 0x8B
    const val CMD_GET_HELLO_GEN5 = 0x91

    /** Destructive / NVM-brick / stuck-LED opcodes strictly blocked from automatic transmission */
    val DANGEROUS_CMDS: Set<Int> = setOf(
        0x0E, 0x0F, 0x19, 0x1D, 0x20, 0x21, 0x24, 0x25, 0x26, 0x2D,
        0x77, 0x78, 0x8A, 0x8E, 0x8F, 0x90, 0x94, 0x95, 0x99, 0x9A
    )

    /** Hardware-verified 12-byte WHOOP wake alarm haptic waveform */
    val DEFAULT_ALARM_HAPTICS = byteArrayOf(
        47, 152.toByte(), 0, 0, 0, 0, 0, 0,
        0, 0, // per-effect loopControl (u16 LE)
        7,    // overallLoop
        30    // max duration seconds
    )

    fun buildCommand(
        seq: Int,
        opcode: Int,
        payload: ByteArray = byteArrayOf(0x00),
        profile: BandProfile = BandProfile.GEN5
    ): ByteArray {
        require(opcode !in DANGEROUS_CMDS) {
            "Blocked dangerous WHOOP opcode 0x${opcode.toString(16)}"
        }
        val inner = ByteArray(3 + payload.size)
        inner[0] = PKT_COMMAND.toByte()
        inner[1] = (seq and 0xFF).toByte()
        inner[2] = (opcode and 0xFF).toByte()
        System.arraycopy(payload, 0, inner, 3, payload.size)
        return WhoopFraming.buildFrame(inner, profile)
    }

    /**
     * Canonical WHOOP 5.0 / MG CLIENT_HELLO.
     * For seq=1, reproduces the exact 16-byte hardware vector:
     * `aa 01 08 00 00 01 e6 71 23 01 91 01 36 3e 5c 8d`
     */
    fun gen5ClientHello(seq: Int = 1): ByteArray =
        buildCommand(seq, CMD_GET_HELLO_GEN5, byteArrayOf(0x01), BandProfile.GEN5)

    fun cmdGetBattery(seq: Int, profile: BandProfile = BandProfile.GEN5): ByteArray =
        buildCommand(seq, CMD_GET_BATTERY, ByteArray(0), profile)

    fun cmdGetClock(seq: Int, profile: BandProfile = BandProfile.GEN5): ByteArray =
        buildCommand(seq, CMD_GET_CLOCK, ByteArray(0), profile)

    /** Shared 8-byte RTC payload `[u32 epochSec LE][u16 subsec(1/32768s) LE][00 00]` */
    fun cmdSetClock(seq: Int, nowEpochMs: Long = System.currentTimeMillis(), profile: BandProfile = BandProfile.GEN5): ByteArray {
        val sec = (nowEpochMs / 1000L).toInt()
        val subsec = (((nowEpochMs % 1000L) * 32768L) / 1000L).toInt()
        val payload = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(sec)
            .putShort(subsec.toShort())
            .putShort(0)
            .array()
        return buildCommand(seq, CMD_SET_CLOCK, payload, profile)
    }

    fun cmdGetDataRange(seq: Int, profile: BandProfile = BandProfile.GEN5): ByteArray =
        buildCommand(seq, CMD_GET_DATA_RANGE, if (profile.isGen5) ByteArray(0) else byteArrayOf(0x00), profile)

    fun cmdSendHistorical(seq: Int, profile: BandProfile = BandProfile.GEN5): ByteArray =
        buildCommand(seq, CMD_SEND_HISTORICAL, if (profile.isGen5) ByteArray(0) else byteArrayOf(0x00), profile)

    fun cmdAbortHistorical(seq: Int, profile: BandProfile = BandProfile.GEN5): ByteArray =
        buildCommand(seq, CMD_ABORT_HISTORICAL, byteArrayOf(0x00), profile)

    fun buildHistoryResultOk(seq: Int, token8: ByteArray, profile: BandProfile = BandProfile.GEN5): ByteArray {
        require(token8.size == 8) { "Batch token must be 8 bytes" }
        val payload = ByteArray(9)
        payload[0] = 0x01
        System.arraycopy(token8, 0, payload, 1, 8)
        return buildCommand(seq, CMD_HISTORICAL_RESULT, payload, profile)
    }

    fun buildHistoryResultFail(seq: Int, profile: BandProfile = BandProfile.GEN5): ByteArray =
        buildCommand(seq, CMD_HISTORICAL_RESULT, if (profile.isGen5) byteArrayOf(0x00, 0x00) else byteArrayOf(0x00), profile)

    fun cmdToggleRealtimeHr(seq: Int, enable: Boolean, profile: BandProfile = BandProfile.GEN5): ByteArray =
        buildCommand(seq, CMD_TOGGLE_REALTIME_HR, byteArrayOf(if (enable) 0x01 else 0x00), profile)

    fun cmdToggleImu(seq: Int, enable: Boolean, profile: BandProfile = BandProfile.GEN5): ByteArray =
        buildCommand(
            seq,
            CMD_TOGGLE_IMU,
            if (profile.isGen5) byteArrayOf(0x01, if (enable) 0x01 else 0x00)
            else byteArrayOf(if (enable) 0x01 else 0x00),
            profile
        )

    /**
     * Hard upper bound for opcode 0x13 (`CMD_RUN_HAPTIC_MAVERICK`) `overallLoop`.
     * In the WHOOP 5.0 MG / DRV2605 haptic controller, 3-bit value `7` (`0b111`) means
     * INFINITE LOOP, and opcode 0x13 has no `maxDurationSeconds` timeout byte (unlike 0x42).
     * Clamping to 1..6 guarantees a buzz always terminates on-band even if BLE drops.
     */
    const val MAX_SAFE_MAVERICK_LOOP = 6

    /** Instant haptic buzz on WHOOP 5.0 / MG (Maverick opcode 0x13) for Light-sleep Smart Alarm */
    fun cmdBuzzGen5Maverick(seq: Int, overallLoop: Int = 3): ByteArray {
        val loop = overallLoop.coerceIn(1, MAX_SAFE_MAVERICK_LOOP).toByte()
        val payload = byteArrayOf(0x01, 47, 152.toByte(), 0, 0, 0, 0, 0, 0, 0, 0, loop)
        return buildCommand(seq, CMD_RUN_HAPTIC_MAVERICK, payload, BandProfile.GEN5)
    }

    fun cmdStopHaptics(seq: Int, profile: BandProfile = BandProfile.GEN5): ByteArray =
        buildCommand(seq, CMD_STOP_HAPTICS, byteArrayOf(0x00), profile)

    /**
     * Arm on-band backup alarm at wake-window end (Gen5 slot 1..6, 21-byte rich body with trailing alarm_type=0x00).
     */
    fun cmdSetAlarmGen5(
        seq: Int,
        whenEpochMs: Long,
        slotId: Int = 1,
        hapticPattern12: ByteArray = DEFAULT_ALARM_HAPTICS
    ): ByteArray {
        require(slotId in 1..6) { "Gen5 alarm slot must be 1..6" }
        require(hapticPattern12.size == 12)
        val sec = (whenEpochMs / 1000L).toInt()
        val subsec = (((whenEpochMs % 1000L) * 32768L) / 1000L).toInt()
        val payload = ByteBuffer.allocate(21).order(ByteOrder.LITTLE_ENDIAN)
            .put(0x04) // revision 4 rich alarm
            .put(slotId.toByte())
            .putInt(sec)
            .putShort(subsec.toShort())
            .put(hapticPattern12)
            .put(0x00) // Gen5 alarm type = 0
            .array()
        return buildCommand(seq, CMD_SET_ALARM_TIME, payload, BandProfile.GEN5)
    }

    fun cmdDisableAlarmGen5(seq: Int, slotId: Int? = null): ByteArray {
        val target = slotId?.also { require(it in 1..6) }?.toByte() ?: 0xFF.toByte()
        return buildCommand(seq, CMD_DISABLE_ALARM, byteArrayOf(0x02, target), BandProfile.GEN5)
    }

    /** MG ECG (Labrador) session control */
    fun cmdSelectWrist(seq: Int, leftWrist: Boolean = true): ByteArray =
        buildCommand(seq, CMD_SELECT_WRIST, byteArrayOf(0x01, if (leftWrist) 0x02 else 0x01), BandProfile.GEN5)

    fun cmdLabradorStartSequence(startSeq: Int, leftWrist: Boolean = true): List<ByteArray> = listOf(
        cmdSelectWrist(startSeq, leftWrist),
        buildCommand(startSeq + 1, CMD_LABRADOR_FILTERED, byteArrayOf(0x01, 0x01), BandProfile.GEN5),
        buildCommand(startSeq + 2, CMD_LABRADOR_RAW_SAVE, byteArrayOf(0x01, 0x01), BandProfile.GEN5),
        buildCommand(startSeq + 3, CMD_LABRADOR_DATA_GEN, byteArrayOf(0x01, 0x02), BandProfile.GEN5),
        buildCommand(startSeq + 4, CMD_LABRADOR_LIVE_RAW_ECG, byteArrayOf(0x01, 0x01, 0x00, 0x00, 0x00), BandProfile.GEN5)
    )

    fun cmdLabradorStopSequence(startSeq: Int): List<ByteArray> = listOf(
        buildCommand(startSeq, CMD_LABRADOR_DATA_GEN, byteArrayOf(0x01, 0x01), BandProfile.GEN5),
        buildCommand(startSeq + 1, CMD_LABRADOR_RAW_SAVE, byteArrayOf(0x01, 0x00), BandProfile.GEN5),
        buildCommand(startSeq + 2, CMD_LABRADOR_FILTERED, byteArrayOf(0x01, 0x00), BandProfile.GEN5)
    )
}
