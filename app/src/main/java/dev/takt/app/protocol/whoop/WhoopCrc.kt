package dev.takt.app.protocol.whoop

import java.util.zip.CRC32

/**
 * Byte-verified CRC primitives from OpenStrap/protocol:
 *  - CRC-8 (poly 0x07) over Gen4 2-byte length
 *  - CRC-16/MODBUS (init 0xFFFF, reflected poly 0xA001) over Gen5 header[0..5]
 *    Verified vector: `aa 01 08 00 00 01` -> 0x71E6 (LE bytes `e6 71`)
 *  - IEEE 802.3 CRC-32 over 4-byte-padded inner payload on both Gen4 & Gen5
 */
object WhoopCrc {
    private val crc8Table: IntArray = IntArray(256) { n ->
        var c = n
        repeat(8) {
            c = if ((c and 0x80) != 0) ((c shl 1) xor 0x07) and 0xFF else (c shl 1) and 0xFF
        }
        c
    }

    fun crc8(b0: Int, b1: Int): Int {
        var crc = 0
        crc = crc8Table[(crc xor (b0 and 0xFF)) and 0xFF]
        crc = crc8Table[(crc xor (b1 and 0xFF)) and 0xFF]
        return crc
    }

    fun crc16Modbus(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Int {
        var crc = 0xFFFF
        for (i in offset until offset + length) {
            crc = crc xor (data[i].toInt() and 0xFF)
            repeat(8) {
                crc = if ((crc and 1) != 0) (crc ushr 1) xor 0xA001 else crc ushr 1
            }
        }
        return crc and 0xFFFF
    }

    fun crc32(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Long {
        val c = CRC32()
        c.update(data, offset, length)
        return c.value and 0xFFFFFFFFL
    }
}
