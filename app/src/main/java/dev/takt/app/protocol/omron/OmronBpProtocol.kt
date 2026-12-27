package dev.takt.app.protocol.omron

import java.time.LocalDateTime
import java.time.ZoneId
import java.util.UUID
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Pure Kotlin protocol & binary decoders for Omron M7 Intelli IT Bluetooth blood pressure monitors.
 *
 * Supports ALL THREE BLE communication paths transparently:
 *  1. Standard Bluetooth SIG Blood Pressure Service (`0x1810` / `0x2A35` Indications + `0x1805` CTS)
 *  2. Omron HEM-7380T / HEM-7380T1 (M7 Intelli IT AFib 2024+) EEPROM GATT Service (`0xFE4A`, single RX/TX, OS bonding)
 *  3. Omron HEM-7361T (M7 Intelli IT 2019–2023) EEPROM GATT Service (`ecbe3980-...`, 4×RX/4×TX + 16B unlock key + clock sync)
 *
 * Byte offsets and checksum rules verified against `userx14/omblepy` (`hem-7361t.py`, `hem-7380t.py`, `sharedDriver.py`).
 */
object OmronBpProtocol {

    // ── Standard Bluetooth SIG GATT UUIDs ──
    val SERVICE_BLOOD_PRESSURE: UUID = UUID.fromString("00001810-0000-1000-8000-00805f9b34fb")
    val CHAR_BP_MEASUREMENT: UUID = UUID.fromString("00002a35-0000-1000-8000-00805f9b34fb")
    val CHAR_BP_FEATURE: UUID = UUID.fromString("00002a49-0000-1000-8000-00805f9b34fb")
    val SERVICE_CURRENT_TIME: UUID = UUID.fromString("00001805-0000-1000-8000-00805f9b34fb")
    val CHAR_CURRENT_TIME: UUID = UUID.fromString("00002a2b-0000-1000-8000-00805f9b34fb")
    val SERVICE_BATTERY: UUID = UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb")
    val CHAR_BATTERY_LEVEL: UUID = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb")
    val SERVICE_DEVICE_INFO: UUID = UUID.fromString("0000180a-0000-1000-8000-00805f9b34fb")
    val CHAR_MODEL_NUMBER: UUID = UUID.fromString("00002a24-0000-1000-8000-00805f9b34fb")
    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    // ── Omron Custom EEPROM GATT UUIDs ──
    val SERVICE_OMRON_LEGACY: UUID = UUID.fromString("ecbe3980-c9a2-11e1-b1bd-0002a5d5c51b")
    val SERVICE_OMRON_FE4A: UUID = UUID.fromString("0000fe4a-0000-1000-8000-00805f9b34fb")
    val CHAR_OMRON_UNLOCK: UUID = UUID.fromString("b305b680-aee7-11e1-a730-0002a5d5c51b")

    val LEGACY_RX_CHANNELS: List<UUID> = listOf(
        UUID.fromString("49123040-aee8-11e1-a74d-0002a5d5c51b"),
        UUID.fromString("4d0bf320-aee8-11e1-a0d9-0002a5d5c51b"),
        UUID.fromString("5128ce60-aee8-11e1-b84b-0002a5d5c51b"),
        UUID.fromString("560f1420-aee8-11e1-8184-0002a5d5c51b")
    )

    val LEGACY_TX_CHANNELS: List<UUID> = listOf(
        UUID.fromString("db5b55e0-aee7-11e1-965e-0002a5d5c51b"),
        UUID.fromString("e0b8a060-aee7-11e1-92f4-0002a5d5c51b"),
        UUID.fromString("0ae12b00-aee8-11e1-a192-0002a5d5c51b"),
        UUID.fromString("10e1ba60-aee8-11e1-89e5-0002a5d5c51b")
    )

    val FE4A_RX_CHANNEL: UUID = LEGACY_RX_CHANNELS[0]
    val FE4A_TX_CHANNEL: UUID = LEGACY_TX_CHANNELS[0]

    val CMD_START_TRANSMISSION: ByteArray = byteArrayOf(0x08, 0x00, 0x00, 0x00, 0x00, 0x10, 0x00, 0x18)
    val CMD_END_TRANSMISSION: ByteArray = byteArrayOf(0x08, 0x0F, 0x00, 0x00, 0x00, 0x00, 0x00, 0x07)

    enum class OmronHardwareProfile(
        val modelLabel: String,
        val serviceUuid: UUID,
        val rxChannels: List<UUID>,
        val txChannels: List<UUID>,
        val requiresUnlock: Boolean,
        val supportsPairingKey: Boolean,
        val userStartAddresses: IntArray,
        val perUserMaxRecords: IntArray,
        val recordByteSize: Int,
        val transmissionBlockSize: Int,
        val settingsReadAddress: Int?,
        val settingsWriteAddress: Int?,
        val unreadSlice: IntRange?,
        val timeSyncSlice: IntRange?
    ) {
        HEM_7361T(
            modelLabel = "Omron M7 Intelli IT (HEM-7361T)",
            serviceUuid = SERVICE_OMRON_LEGACY,
            rxChannels = LEGACY_RX_CHANNELS,
            txChannels = LEGACY_TX_CHANNELS,
            requiresUnlock = true,
            supportsPairingKey = true,
            userStartAddresses = intArrayOf(0x0098, 0x06D8),
            perUserMaxRecords = intArrayOf(100, 100),
            recordByteSize = 0x10,
            transmissionBlockSize = 0x10,
            settingsReadAddress = 0x0010,
            settingsWriteAddress = 0x0054,
            unreadSlice = 0x00 until 0x10,
            timeSyncSlice = 0x2C until 0x3C
        ),
        HEM_7380T(
            modelLabel = "Omron M7 Intelli IT AFib (HEM-7380T1)",
            serviceUuid = SERVICE_OMRON_FE4A,
            rxChannels = listOf(FE4A_RX_CHANNEL),
            txChannels = listOf(FE4A_TX_CHANNEL),
            requiresUnlock = false,
            supportsPairingKey = false,
            userStartAddresses = intArrayOf(0x01C4, 0x0804),
            perUserMaxRecords = intArrayOf(100, 100),
            recordByteSize = 0x10,
            transmissionBlockSize = 0x10,
            settingsReadAddress = null,
            settingsWriteAddress = null,
            unreadSlice = null,
            timeSyncSlice = null
        )
    }

    data class RawBpRecord(
        val epochSec: Long,
        val sysMmHg: Int,
        val diaMmHg: Int,
        val pulseBpm: Int?,
        val mapMmHg: Int? = null,
        val bodyMovement: Boolean = false,
        val irregularHeartbeat: Boolean = false,
        val cuffWrapLoose: Boolean = false,
        val afibDetected: Boolean = false,
        val userSlot: Int = 1,
        val sourceLabel: String = "Omron M7 Intelli IT"
    )

    data class EepromReadRange(val address: Int, val size: Int)

    data class ParsedOmronFrame(
        val packetTypeHex: String,
        val eepromAddress: Int,
        val payload: ByteArray
    )

    /** Extract inclusive bit slice firstBit..lastBit from a little-endian integer representation (matches omblepy._bytearrayBitsToInt). */
    fun extractLeBits(bytes: ByteArray, firstBit: Int, lastBit: Int): Int {
        var big = java.math.BigInteger.ZERO
        for (i in bytes.indices.reversed()) {
            big = big.shiftLeft(8).or(java.math.BigInteger.valueOf((bytes[i].toInt() and 0xFF).toLong()))
        }
        val totalBits = bytes.size * 8
        val numBits = (lastBit - firstBit) + 1
        val shift = totalBits - (lastBit + 1)
        val mask = java.math.BigInteger.ONE.shiftLeft(numBits).subtract(java.math.BigInteger.ONE)
        return big.shiftRight(shift).and(mask).toInt()
    }

    /**
     * Decode a 16-byte Omron HEM-7361T / HEM-7380T1 EEPROM measurement slot.
     * Returns null for empty (`0xFF`-filled or `sys > 250`) or malformed slots.
     */
    fun parseEepromRecord16(
        recordBytes: ByteArray,
        userSlot: Int = 1,
        zoneId: ZoneId = ZoneId.systemDefault(),
        sourceLabel: String = "Omron M7 Intelli IT"
    ): RawBpRecord? {
        if (recordBytes.size < 16) return null
        val rec16 = if (recordBytes.size == 16) recordBytes else recordBytes.copyOf(16)
        if (rec16.all { it == 0xFF.toByte() }) return null

        val minute = extractLeBits(rec16, 68, 73)
        val second = extractLeBits(rec16, 74, 79).coerceAtMost(59)
        val mov = extractLeBits(rec16, 80, 80) == 1
        val ihb = extractLeBits(rec16, 81, 81) == 1
        val month = extractLeBits(rec16, 82, 85)
        val day = extractLeBits(rec16, 86, 90)
        val hour = extractLeBits(rec16, 91, 95)
        val year = extractLeBits(rec16, 98, 103) + 2000
        val bpm = extractLeBits(rec16, 104, 111)
        val dia = extractLeBits(rec16, 112, 119)
        val sys = extractLeBits(rec16, 120, 127) + 25

        // Reject raw 0xFF (sys == 280) while preserving genuine hypertensive crisis readings (251..279 mmHg)
        if (sys > 279 || sys < 40 || dia < 25 || dia > 200 || sys <= dia) return null
        if (year !in 2018..2099 || month !in 1..12 || day !in 1..31 || hour !in 0..23 || minute !in 0..59) {
            return null
        }

        val epochSec = runCatching {
            LocalDateTime.of(year, month, day, hour, minute, second)
                .atZone(zoneId)
                .toEpochSecond()
        }.getOrNull() ?: return null

        val cleanPulse = bpm.takeIf { it in 30..240 }
        val map = (dia + (sys - dia) / 3.0).roundToInt()

        return RawBpRecord(
            epochSec = epochSec,
            sysMmHg = sys,
            diaMmHg = dia,
            pulseBpm = cleanPulse,
            mapMmHg = map,
            bodyMovement = mov,
            irregularHeartbeat = ihb,
            userSlot = userSlot,
            sourceLabel = sourceLabel
        )
    }

    /**
     * Decode standard Bluetooth SIG Blood Pressure Measurement (`0x2A35`) indication packet.
     * Handles both mmHg and kPa units, IEEE 11073 16-bit SFLOAT values, timestamp, pulse, user ID,
     * and measurement status flags (body movement, cuff fit, irregular pulse).
     */
    fun parseStandard2a35(
        data: ByteArray,
        fallbackEpochSec: Long = System.currentTimeMillis() / 1000L,
        zoneId: ZoneId = ZoneId.systemDefault(),
        sourceLabel: String = "Omron M7 Intelli IT (BLE)"
    ): RawBpRecord? {
        if (data.size < 7) return null
        val flags = data[0].toInt() and 0xFF
        val isKpa = (flags and 0x01) != 0
        val hasTimestamp = (flags and 0x02) != 0
        val hasPulse = (flags and 0x04) != 0
        val hasUserId = (flags and 0x08) != 0
        val hasStatus = (flags and 0x10) != 0

        val rawSys = decodeSfloat16(data, 1) ?: return null
        val rawDia = decodeSfloat16(data, 3) ?: return null
        val rawMap = decodeSfloat16(data, 5)

        val factor = if (isKpa) 7.5006168 else 1.0
        val sys = (rawSys * factor).roundToInt()
        val dia = (rawDia * factor).roundToInt()
        val map = rawMap?.let { (it * factor).roundToInt() } ?: (dia + (sys - dia) / 3.0).roundToInt()

        if (sys !in 40..280 || dia !in 25..200 || sys <= dia) return null

        var offset = 7
        var epochSec = fallbackEpochSec
        if (hasTimestamp && offset + 7 <= data.size) {
            val year = (data[offset].toInt() and 0xFF) or ((data[offset + 1].toInt() and 0xFF) shl 8)
            val month = data[offset + 2].toInt() and 0xFF
            val day = data[offset + 3].toInt() and 0xFF
            val hour = data[offset + 4].toInt() and 0xFF
            val minute = data[offset + 5].toInt() and 0xFF
            val second = (data[offset + 6].toInt() and 0xFF).coerceAtMost(59)
            if (year in 2018..2099 && month in 1..12 && day in 1..31 && hour in 0..23 && minute in 0..59) {
                runCatching {
                    epochSec = LocalDateTime.of(year, month, day, hour, minute, second)
                        .atZone(zoneId)
                        .toEpochSecond()
                }
            }
            offset += 7
        }

        var pulse: Int? = null
        if (hasPulse && offset + 2 <= data.size) {
            pulse = decodeSfloat16(data, offset)?.roundToInt()?.takeIf { it in 30..240 }
            offset += 2
        }

        var userSlot = 1
        if (hasUserId && offset + 1 <= data.size) {
            val rawUid = data[offset].toInt() and 0xFF
            if (rawUid in 0..1) userSlot = rawUid + 1
            offset += 1
        }

        var bodyMovement = false
        var cuffLoose = false
        var irregularPulse = false
        if (hasStatus && offset + 2 <= data.size) {
            val status = (data[offset].toInt() and 0xFF) or ((data[offset + 1].toInt() and 0xFF) shl 8)
            bodyMovement = (status and 0x01) != 0
            cuffLoose = (status and 0x02) != 0
            irregularPulse = (status and 0x04) != 0
        }

        return RawBpRecord(
            epochSec = epochSec,
            sysMmHg = sys,
            diaMmHg = dia,
            pulseBpm = pulse,
            mapMmHg = map,
            bodyMovement = bodyMovement,
            irregularHeartbeat = irregularPulse,
            cuffWrapLoose = cuffLoose,
            userSlot = userSlot,
            sourceLabel = sourceLabel
        )
    }

    /** Decode IEEE 11073 16-bit SFLOAT (little-endian). Returns null for NaN / NRes / RFU / Infinity sentinels. */
    fun decodeSfloat16(bytes: ByteArray, offset: Int): Double? {
        if (offset + 2 > bytes.size) return null
        val raw = (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)
        // IEEE 11073-20601 sentinels are strictly full 16-bit values with exponent nibble = 0:
        // 0x07FE (+INF), 0x07FF (NaN), 0x0800 (NRes), 0x0801 (RFU), 0x0802 (-INF).
        if (raw == 0x07FF || raw == 0x0800 || raw == 0x07FE || raw == 0x0801 || raw == 0x0802) {
            return null
        }
        var mantissa = raw and 0x0FFF
        if (mantissa >= 0x0800) mantissa -= 0x1000
        var exponent = (raw ushr 12) and 0x0F
        if (exponent >= 0x08) exponent -= 0x10
        return mantissa.toDouble() * 10.0.pow(exponent.toDouble())
    }

    /** Build standard Bluetooth SIG Current Time (`0x2A2B`) 10-byte payload for local clock sync. */
    fun buildCurrentTime2a2b(now: LocalDateTime = LocalDateTime.now()): ByteArray {
        val out = ByteArray(10)
        out[0] = (now.year and 0xFF).toByte()
        out[1] = ((now.year ushr 8) and 0xFF).toByte()
        out[2] = now.monthValue.toByte()
        out[3] = now.dayOfMonth.toByte()
        out[4] = now.hour.toByte()
        out[5] = now.minute.toByte()
        out[6] = now.second.toByte()
        out[7] = now.dayOfWeek.value.toByte() // 1=Monday .. 7=Sunday
        out[8] = 0 // Fractions256
        out[9] = 0x01 // Adjust Reason: Manual time update
        return out
    }

    /** Build Omron EEPROM block read packet (`08 01 00 <addrHi> <addrLo> <size> 00 <xorCrc>`). */
    fun buildReadEepromPacket(address: Int, blockSize: Int): ByteArray {
        val cmd = ByteArray(8)
        cmd[0] = 0x08
        cmd[1] = 0x01
        cmd[2] = 0x00
        cmd[3] = ((address ushr 8) and 0xFF).toByte()
        cmd[4] = (address and 0xFF).toByte()
        cmd[5] = (blockSize and 0xFF).toByte()
        cmd[6] = 0x00
        var xor = 0
        for (i in 0..5) xor = xor xor (cmd[i].toInt() and 0xFF)
        cmd[7] = (xor and 0xFF).toByte()
        return cmd
    }

    /** Build Omron EEPROM block write packet (`<len+8> 01 c0 <addrHi> <addrLo> <len> <data...> 00 <xorCrc>`). */
    fun buildWriteEepromPacket(address: Int, data: ByteArray): ByteArray {
        val total = data.size + 8
        val cmd = ByteArray(total)
        cmd[0] = (total and 0xFF).toByte()
        cmd[1] = 0x01
        cmd[2] = 0xC0.toByte()
        cmd[3] = ((address ushr 8) and 0xFF).toByte()
        cmd[4] = (address and 0xFF).toByte()
        cmd[5] = (data.size and 0xFF).toByte()
        System.arraycopy(data, 0, cmd, 6, data.size)
        cmd[total - 2] = 0x00
        var xor = 0
        for (i in 0 until total - 2) xor = xor xor (cmd[i].toInt() and 0xFF)
        cmd[total - 1] = (xor and 0xFF).toByte()
        return cmd
    }

    /** Verify XOR CRC and split an assembled Omron RX frame into packetType, EEPROM address, and payload. */
    fun parseOmronRxFrame(combined: ByteArray): ParsedOmronFrame? {
        if (combined.size < 8) return null
        val declaredLen = combined[0].toInt() and 0xFF
        if (declaredLen !in 8..combined.size) return null
        val slice = combined.copyOf(declaredLen)
        var xor = 0
        for (b in slice) xor = xor xor (b.toInt() and 0xFF)
        if (xor != 0) return null
        val typeHex = "%02x%02x".format(slice[1].toInt() and 0xFF, slice[2].toInt() and 0xFF)
        val addr = ((slice[3].toInt() and 0xFF) shl 8) or (slice[4].toInt() and 0xFF)
        val payload = slice.copyOfRange(6, slice.size - 2)
        return ParsedOmronFrame(typeHex, addr, payload)
    }

    /** Build 16-byte HEM-7361T time-sync settings block preserving first 8 EEPROM bytes. */
    fun buildHem7361TimeSyncBytes(existing16: ByteArray, now: LocalDateTime = LocalDateTime.now()): ByteArray {
        require(existing16.size >= 16)
        val out = ByteArray(16)
        System.arraycopy(existing16, 0, out, 0, 8)
        out[8] = ((now.year - 2000).coerceIn(0, 99)).toByte()
        out[9] = now.monthValue.toByte()
        out[10] = now.dayOfMonth.toByte()
        out[11] = now.hour.toByte()
        out[12] = now.minute.toByte()
        out[13] = now.second.toByte()
        var sum = 0
        for (i in 0..13) sum += (out[i].toInt() and 0xFF)
        out[14] = (sum and 0xFF).toByte()
        out[15] = 0x00
        return out
    }

    /** Build ring-buffer EEPROM read ranges for `unreadCount` newest records ending at `lastWrittenSlot`. */
    fun calcRingBufferReadRanges(
        userStartAddress: Int,
        maxRecords: Int,
        recordByteSize: Int,
        unreadCount: Int,
        lastWrittenSlot: Int
    ): List<EepromReadRange> {
        val count = unreadCount.coerceIn(0, maxRecords)
        if (count == 0) return emptyList()
        val slot = lastWrittenSlot.coerceIn(0, maxRecords)
        return if (slot < count) {
            buildList {
                if (slot > 0) {
                    add(EepromReadRange(userStartAddress, slot * recordByteSize))
                }
                val wrapStart = userStartAddress + (maxRecords + slot - count) * recordByteSize
                val wrapSize = (count - slot) * recordByteSize
                if (wrapSize > 0) add(EepromReadRange(wrapStart, wrapSize))
            }
        } else {
            listOf(
                EepromReadRange(
                    address = userStartAddress + (slot - count) * recordByteSize,
                    size = count * recordByteSize
                )
            )
        }
    }

    /** Parse HEM-7361T 16-byte unread pointer header -> list of (lastWrittenSlot, unreadCount) per user. */
    fun parseHem7361UnreadPointers(unread16: ByteArray, userCount: Int = 2): List<Pair<Int, Int>> {
        if (unread16.size < 4 + userCount * 2) return emptyList()
        return List(userCount) { u ->
            val lastSlot = extractLeBits(unread16.copyOfRange(2 * u, 2 * u + 2), 8, 15)
            val unreadRaw = extractLeBits(unread16.copyOfRange(4 + 2 * u, 6 + 2 * u), 0, 15)
            val unreadCount = if ((unreadRaw and 0x8000) != 0) 0 else (unreadRaw and 0xFF)
            lastSlot to unreadCount
        }
    }

    fun isLikelyOmronName(name: String): Boolean {
        val lower = name.lowercase()
        return lower.startsWith("blesmart_") ||
            lower.contains("omron") ||
            lower.contains("hem-7361") ||
            lower.contains("hem-7380") ||
            lower.contains("hem-7") ||
            lower.contains("m7 intelli")
    }
}
