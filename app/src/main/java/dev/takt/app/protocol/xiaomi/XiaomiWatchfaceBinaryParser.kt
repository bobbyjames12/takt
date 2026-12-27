package dev.takt.app.protocol.xiaomi

/**
 * Pure-JVM parser for Xiaomi Vela / HyperOS `5A A5 34 12` binary watchface packages (.bin / .face).
 */
object XiaomiWatchfaceBinaryParser {
    private const val MIN_HEADER_SIZE = 0xA8
    private const val ID_OFFSET = 0x28
    private const val TITLE_OFFSET = 0x68
    private const val MAX_STR_LEN = 63
    private val NUMERIC_ID_REGEX = Regex("^\\d+$")

    data class ParsedWatchface(
        val id: String,
        val name: String,
        val bytes: ByteArray
    )

    fun parse(bytes: ByteArray): Result<ParsedWatchface> {
        if (bytes.size < MIN_HEADER_SIZE) {
            return Result.failure(IllegalArgumentException("Файл слишком мал для циферблата (${bytes.size} байт)"))
        }
        if (bytes[0] != 0x5A.toByte() || bytes[1] != 0xA5.toByte()) {
            return Result.failure(IllegalArgumentException("Неверная сигнатура файла (ожидалось 5A A5)"))
        }

        val id = readNullTerminatedString(bytes, ID_OFFSET, MAX_STR_LEN, Charsets.US_ASCII)
        if (id.isBlank() || !NUMERIC_ID_REGEX.matches(id)) {
            return Result.failure(IllegalArgumentException("Некорректный числовой ID циферблата: '$id'"))
        }

        val isLocalized = bytes[TITLE_OFFSET] == 0xFF.toByte() &&
            bytes[TITLE_OFFSET + 1] == 0xFF.toByte() &&
            bytes[TITLE_OFFSET + 2] == 0xFF.toByte() &&
            bytes[TITLE_OFFSET + 3] == 0xFF.toByte()

        val name = if (isLocalized) {
            "Циферблат $id"
        } else {
            readNullTerminatedString(bytes, TITLE_OFFSET, MAX_STR_LEN, Charsets.UTF_8)
                .ifBlank { "Циферблат $id" }
        }

        return Result.success(ParsedWatchface(id = id, name = name, bytes = bytes))
    }

    private fun readNullTerminatedString(
        data: ByteArray,
        offset: Int,
        maxLen: Int,
        charset: java.nio.charset.Charset
    ): String {
        val end = minOf(data.size, offset + maxLen)
        var nul = offset
        while (nul < end && data[nul] != 0.toByte()) nul++
        return String(data, offset, (nul - offset).coerceAtLeast(0), charset).trim()
    }
}
