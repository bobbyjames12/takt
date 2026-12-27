package dev.takt.app.protocol.xiaomi

import java.util.UUID

/**
 * Verified BLE & BT Classic SPP UUIDs for Xiaomi / Redmi HyperOS & Vela watches
 * (Redmi Watch 6 Lite, Redmi Watch 6 / 6 Active, Redmi Watch 5 Lite / 5).
 */
object XiaomiUuids {
    /** Standard RFCOMM SPP service used by Android Mi Fitness on Redmi Watch 5/6 family */
    val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805f9b34fb")

    /** Xiaomi Wearable BLE primary service (both BLE V1 & BLE V2) */
    val BLE_SERVICE: UUID = UUID.fromString("0000fe95-0000-1000-8000-00805f9b34fb")

    /** BLE V2 Characteristics (HyperOS / Vela modern BLE transport — shares V2 framing with SPP V2) */
    val BLE_V2_RX_NOTIFY: UUID = UUID.fromString("0000005e-0000-1000-8000-00805f9b34fb")
    val BLE_V2_TX_WRITE: UUID = UUID.fromString("0000005f-0000-1000-8000-00805f9b34fb")

    /** BLE V1 Characteristics (Encrypted chunked channel layout) */
    val BLE_V1_CMD_READ: UUID = UUID.fromString("00000051-0000-1000-8000-00805f9b34fb")
    val BLE_V1_CMD_WRITE: UUID = UUID.fromString("00000052-0000-1000-8000-00805f9b34fb")
    val BLE_V1_ACTIVITY_DATA: UUID = UUID.fromString("00000053-0000-1000-8000-00805f9b34fb")
    val BLE_V1_DATA_UPLOAD: UUID = UUID.fromString("00000055-0000-1000-8000-00805f9b34fb")

    /** Standard Bluetooth CCCD descriptor */
    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    /** Device name matcher covering Redmi Watch 6 Lite and sibling 5/6 models */
    val REDMI_WATCH_REGEX = Regex(
        """^(Redmi|Xiaomi)\s+Watch\s+(6\s+Lite|6\s+Active|6(\s+NFC)?|5\s+Lite|5\s+Active|5|4|S\d+)(\s+[0-9A-Fa-f]{4})?$""",
        RegexOption.IGNORE_CASE
    )

    fun isSupportedRedmiWatch(name: String?): Boolean {
        if (name.isNullOrBlank()) return false
        return REDMI_WATCH_REGEX.matches(name.trim()) ||
            name.contains("Redmi Watch", ignoreCase = true)
    }
}
