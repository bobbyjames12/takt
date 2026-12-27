package dev.takt.app.protocol.xiaomi

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Verified Xiaomi Protocol V2 framing (`0xA5 0xA5`) shared identically by
 * BT Classic SPP V2 and BLE V2 (`0x005e`/`0x005f`) on Redmi Watch 5/6 family.
 */
object XiaomiPacketV2 {
    const val PREAMBLE_0: Byte = 0xA5.toByte()
    const val PREAMBLE_1: Byte = 0xA5.toByte()

    const val TYPE_NACK = 0
    const val TYPE_ACK = 1
    const val TYPE_SESSION_CONFIG = 2
    const val TYPE_DATA = 3

    const val CHANNEL_PROTOBUF = 1
    const val CHANNEL_DATA = 2
    const val CHANNEL_ACTIVITY = 5

    const val OP_SEND_PLAINTEXT = 1
    const val OP_SEND_ENCRYPTED = 2

    /** SPP V1 version probe sent immediately after RFCOMM connect */
    val SPP_V1_VERSION_PROBE = byteArrayOf(
        0xBA.toByte(), 0xDC.toByte(), 0xFE.toByte(),
        0x00, 0xC0.toByte(), 0x03, 0x00, 0x00, 0x00, 0x00, 0xEF.toByte()
    )

    data class Frame(
        val flags: Int,
        val packetType: Int,
        val seq: Int,
        val payload: ByteArray,
        val crcOk: Boolean
    ) {
        val dataChannel: Int get() = if (payload.isNotEmpty()) payload[0].toInt() and 0x0F else -1
        val dataOpCode: Int get() = if (payload.size > 1) payload[1].toInt() and 0xFF else -1
        val dataBody: ByteArray get() = if (payload.size > 2) payload.copyOfRange(2, payload.size) else ByteArray(0)
    }

    /** Build SESSION_CONFIG START_REQ (packetType=2, seq=0) with verified HyperOS TLVs */
    fun buildSessionConfigStart(seq: Int = 0): ByteArray {
        val payload = ByteArrayOutputStream().apply {
            write(0x01) // START_REQ
            // Key 1: VERSION = 01 00 00
            write(0x01); write(0x03); write(0x00); write(byteArrayOf(0x01, 0x00, 0x00))
            // Key 2: MAX_PACKET_SIZE = 64512 (0xFC00 LE)
            write(0x02); write(0x02); write(0x00); write(byteArrayOf(0x00, 0xFC.toByte()))
            // Key 3: TX_WIN = 32 (0x0020 LE)
            write(0x03); write(0x02); write(0x00); write(byteArrayOf(0x20, 0x00))
            // Key 4: SEND_TIMEOUT = 10000 ms (0x2710 LE)
            write(0x04); write(0x02); write(0x00); write(byteArrayOf(0x10, 0x27))
        }.toByteArray()
        return encode(packetType = TYPE_SESSION_CONFIG, seq = seq, payload = payload)
    }

    fun buildAck(seq: Int): ByteArray = encode(packetType = TYPE_ACK, seq = seq, payload = ByteArray(0))

    fun buildData(
        seq: Int,
        channel: Int,
        encrypted: Boolean,
        body: ByteArray
    ): ByteArray {
        val payload = ByteArray(2 + body.size)
        payload[0] = (channel and 0x0F).toByte()
        payload[1] = (if (encrypted) OP_SEND_ENCRYPTED else OP_SEND_PLAINTEXT).toByte()
        System.arraycopy(body, 0, payload, 2, body.size)
        return encode(packetType = TYPE_DATA, seq = seq, payload = payload)
    }

    fun encode(
        packetType: Int,
        seq: Int,
        payload: ByteArray,
        flags: Int = 0
    ): ByteArray {
        val crc = crc16Arc(payload)
        return ByteBuffer.allocate(8 + payload.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(PREAMBLE_0)
            put(PREAMBLE_1)
            put((((flags and 0x0F) shl 4) or (packetType and 0x0F)).toByte())
            put((seq and 0xFF).toByte())
            putShort((payload.size and 0xFFFF).toShort())
            putShort((crc and 0xFFFF).toShort())
            put(payload)
        }.array()
    }

    /** CRC-16/ARC (poly=0x8005 reflected 0xA001, init=0x0000, refin=true, refout=true, xorout=0x0000) */
    fun crc16Arc(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Int {
        var crc = 0x0000
        for (i in offset until offset + length) {
            crc = crc xor (data[i].toInt() and 0xFF)
            repeat(8) {
                crc = if ((crc and 1) != 0) (crc ushr 1) xor 0xA001 else crc ushr 1
            }
        }
        return crc and 0xFFFF
    }

    /** Stream reassembler for both RFCOMM SPP V2 and BLE V2 notifications */
    class StreamParser {
        private var buf = ByteArray(4096)
        private var start = 0
        private var end = 0

        fun feed(chunk: ByteArray): List<Frame> {
            val frames = mutableListOf<Frame>()
            ensureCapacity(chunk.size)
            System.arraycopy(chunk, 0, buf, end, chunk.size)
            end += chunk.size

            while (end - start >= 8) {
                if (buf[start] != PREAMBLE_0 || buf[start + 1] != PREAMBLE_1) {
                    start++
                    continue
                }
                val typeByte = buf[start + 2].toInt() and 0xFF
                val flags = (typeByte ushr 4) and 0x0F
                val packetType = typeByte and 0x0F
                val seq = buf[start + 3].toInt() and 0xFF
                val payloadLen = (buf[start + 4].toInt() and 0xFF) or
                    ((buf[start + 5].toInt() and 0xFF) shl 8)
                val storedCrc = (buf[start + 6].toInt() and 0xFF) or
                    ((buf[start + 7].toInt() and 0xFF) shl 8)

                if (packetType !in 0..3 || payloadLen > 65000) {
                    start += 1
                    continue
                }
                val total = 8 + payloadLen
                if (end - start < total) break

                val payload = buf.copyOfRange(start + 8, start + total)
                val calcCrc = crc16Arc(payload)
                if (calcCrc != storedCrc) {
                    // Advance by 1 byte so an overlapping preamble like [0xA5, 0xA5, 0xA5, ...]
                    // or a corrupted frame never skips the real 0xA5 0xA5 frame right after it.
                    start += 1
                    continue
                }
                frames.add(Frame(flags, packetType, seq, payload, crcOk = true))
                start += total
            }

            if (start == end) {
                start = 0
                end = 0
            } else if (start > 2048) {
                val rem = end - start
                System.arraycopy(buf, start, buf, 0, rem)
                start = 0
                end = rem
            }
            return frames
        }

        fun reset() {
            start = 0
            end = 0
        }

        private fun ensureCapacity(extra: Int) {
            if (end + extra <= buf.size) return
            val live = end - start
            val needed = live + extra
            val target = if (needed > buf.size) ByteArray(maxOf(needed * 2, 4096)) else buf
            System.arraycopy(buf, start, target, 0, live)
            buf = target
            start = 0
            end = live
        }
    }
}
