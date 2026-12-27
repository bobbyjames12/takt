package dev.takt.app.protocol.whoop

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Multi-generation WHOOP wire framing (Gen5 WHOOP 5.0/MG + Gen4 WHOOP 4.0)
 * ported faithfully from OpenStrap/protocol (`band.dart` & `framing.dart`).
 *
 * Gen5 header (8B): `[0xAA][0x01][u16 declared LE][dir0, dir1][u16 crc16Modbus LE]`
 *   outbound dir = [0x00, 0x01], inbound dir = [0x01, 0x00] (never gate inbound on dir!)
 * Gen4 header (4B): `[0xAA][u16 declared LE][u8 crc8]`
 * Body + trailer:   `[pad4(inner)][u32 IEEE CRC32 LE]` where `declared = innerPadded.size + 4`
 */
object WhoopFraming {
    const val SOF: Byte = 0xAA.toByte()
    const val REV_1: Byte = 0x01

    enum class BandProfile(val isGen5: Boolean, val headerLen: Int, val sizeOffset: Int) {
        GEN4(isGen5 = false, headerLen = 4, sizeOffset = 1),
        GEN5(isGen5 = true, headerLen = 8, sizeOffset = 2);

        fun gatt(): WhoopGattProfile = if (isGen5) WhoopGattProfile.GEN5 else WhoopGattProfile.GEN4

        fun declaredLen(raw: ByteArray, offset: Int = 0): Int =
            (raw[offset + sizeOffset].toInt() and 0xFF) or
                ((raw[offset + sizeOffset + 1].toInt() and 0xFF) shl 8)

        fun headerCrcValid(raw: ByteArray, offset: Int = 0): Boolean {
            if (raw.size - offset < headerLen) return false
            return if (!isGen5) {
                (raw[offset + 3].toInt() and 0xFF) ==
                    WhoopCrc.crc8(raw[offset + 1].toInt(), raw[offset + 2].toInt())
            } else {
                val want = (raw[offset + 6].toInt() and 0xFF) or
                    ((raw[offset + 7].toInt() and 0xFF) shl 8)
                WhoopCrc.crc16Modbus(raw, offset, 6) == want
            }
        }

        fun buildHeader(declared: Int): ByteArray {
            if (!isGen5) {
                val lo = declared and 0xFF
                val hi = (declared ushr 8) and 0xFF
                return byteArrayOf(SOF, lo.toByte(), hi.toByte(), WhoopCrc.crc8(lo, hi).toByte())
            }
            val h = ByteArray(8)
            h[0] = SOF
            h[1] = REV_1
            h[2] = (declared and 0xFF).toByte()
            h[3] = ((declared ushr 8) and 0xFF).toByte()
            h[4] = 0x00
            h[5] = 0x01
            val c16 = WhoopCrc.crc16Modbus(h, 0, 6)
            h[6] = (c16 and 0xFF).toByte()
            h[7] = ((c16 ushr 8) and 0xFF).toByte()
            return h
        }
    }

    data class Frame(
        val inner: ByteArray,
        val headerCrcOk: Boolean,
        val crc32Ok: Boolean,
        val frameRevOk: Boolean = true
    ) {
        val valid: Boolean get() = headerCrcOk && crc32Ok
        val decodable: Boolean get() = valid && frameRevOk
        val packetType: Int get() = if (inner.isNotEmpty()) inner[0].toInt() and 0xFF else -1
        val seq: Int get() = if (inner.size > 1) inner[1].toInt() and 0xFF else -1
        val opcode: Int get() = if (inner.size > 2) inner[2].toInt() and 0xFF else -1
        val body: ByteArray get() = if (inner.size > 3) inner.copyOfRange(3, inner.size) else ByteArray(0)
    }

    fun pad4(data: ByteArray): ByteArray {
        val rem = data.size % 4
        if (rem == 0) return data
        return data.copyOf(data.size + (4 - rem))
    }

    fun buildFrame(inner: ByteArray, profile: BandProfile = BandProfile.GEN5): ByteArray {
        val padded = pad4(inner)
        val declared = padded.size + 4
        val header = profile.buildHeader(declared)
        val crc = WhoopCrc.crc32(padded)
        return ByteBuffer.allocate(header.size + padded.size + 4)
            .order(ByteOrder.LITTLE_ENDIAN)
            .put(header)
            .put(padded)
            .putInt(crc.toInt())
            .array()
    }

    fun parseFrame(raw: ByteArray, offset: Int = 0, length: Int = raw.size - offset, profile: BandProfile = BandProfile.GEN5): Frame? {
        val hLen = profile.headerLen
        if (length < hLen + 4 || raw[offset] != SOF) return null
        val declared = profile.declaredLen(raw, offset)
        if (declared < 4 || hLen + declared > length) return null
        val headerOk = profile.headerCrcValid(raw, offset)
        val innerLen = declared - 4
        val inner = raw.copyOfRange(offset + hLen, offset + hLen + innerLen)
        val storedCrc = ByteBuffer.wrap(raw, offset + hLen + innerLen, 4)
            .order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
        val crcOk = storedCrc == WhoopCrc.crc32(inner)
        val revOk = !profile.isGen5 || raw[offset + 1] == REV_1
        return Frame(inner, headerOk, crcOk, revOk)
    }

    /** Length-based reassembler (never resets blindly on 0xAA inside payloads) */
    class Reassembler(val profile: BandProfile = BandProfile.GEN5) {
        private var buf = ByteArray(2048)
        private var s = 0
        private var e = 0
        var lostFrames: Int = 0
            private set
        var resyncs: Int = 0
            private set

        fun feed(chunk: ByteArray): List<Frame> {
            val out = mutableListOf<Frame>()
            ensureCapacity(chunk.size)
            System.arraycopy(chunk, 0, buf, e, chunk.size)
            e += chunk.size

            val hLen = profile.headerLen
            while (e - s >= hLen + 4) {
                if (buf[s] != SOF) {
                    if (!resync()) break
                    continue
                }
                val declared = profile.declaredLen(buf, s)
                val total = hLen + declared
                if (declared < 4 || total > 4096 || !profile.headerCrcValid(buf, s)) {
                    if (!resync()) break
                    continue
                }
                if (e - s < total) break

                val frame = parseFrame(buf, s, total, profile)
                if (frame != null) {
                    out.add(frame)
                    if (!frame.valid) lostFrames++
                    if (!frame.crc32Ok) {
                        if (!resync()) break
                        continue
                    }
                }
                s += total
                while (s < e && buf[s] == 0.toByte()) s++
            }

            if (e - s > 8192) {
                lostFrames++
                resyncs++
                s = 0
                e = 0
            }
            if (s == e) { s = 0; e = 0 }
            return out
        }

        fun reset() {
            s = 0; e = 0; lostFrames = 0; resyncs = 0
        }

        private fun resync(): Boolean {
            resyncs++
            lostFrames++
            for (i in s + 1 until e) {
                if (buf[i] == SOF) {
                    s = i
                    return true
                }
            }
            s = 0; e = 0
            return false
        }

        private fun ensureCapacity(extra: Int) {
            if (e + extra <= buf.size) return
            val live = e - s
            val target = if (live + extra > buf.size) ByteArray(maxOf((live + extra) * 2, 2048)) else buf
            System.arraycopy(buf, s, target, 0, live)
            buf = target; s = 0; e = live
        }
    }
}
