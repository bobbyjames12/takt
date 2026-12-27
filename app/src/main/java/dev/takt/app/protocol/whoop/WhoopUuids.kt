package dev.takt.app.protocol.whoop

import java.util.UUID

/**
 * Verified GATT profiles for WHOOP 5.0 / MG (Gen5 "fd4b" / Maverick-Goose)
 * and WHOOP 4.0 (Gen4 "6108" / Harvard).
 */
data class WhoopGattProfile(
    val isGen5: Boolean,
    val service: UUID,
    val cmdTo: UUID,
    val cmdFrom: UUID,
    val events: UUID,
    val data: UUID,
    val memfault: UUID
) {
    companion object {
        val GEN5 = WhoopGattProfile(
            isGen5 = true,
            service = UUID.fromString("fd4b0001-cce1-4033-93ce-002d5875f58a"),
            cmdTo = UUID.fromString("fd4b0002-cce1-4033-93ce-002d5875f58a"),
            cmdFrom = UUID.fromString("fd4b0003-cce1-4033-93ce-002d5875f58a"),
            events = UUID.fromString("fd4b0004-cce1-4033-93ce-002d5875f58a"),
            data = UUID.fromString("fd4b0005-cce1-4033-93ce-002d5875f58a"),
            memfault = UUID.fromString("fd4b0007-cce1-4033-93ce-002d5875f58a")
        )

        val GEN4 = WhoopGattProfile(
            isGen5 = false,
            service = UUID.fromString("61080001-8d6d-82b8-614a-1c8cb0f8dcc6"),
            cmdTo = UUID.fromString("61080002-8d6d-82b8-614a-1c8cb0f8dcc6"),
            cmdFrom = UUID.fromString("61080003-8d6d-82b8-614a-1c8cb0f8dcc6"),
            events = UUID.fromString("61080004-8d6d-82b8-614a-1c8cb0f8dcc6"),
            data = UUID.fromString("61080005-8d6d-82b8-614a-1c8cb0f8dcc6"),
            memfault = UUID.fromString("61080007-8d6d-82b8-614a-1c8cb0f8dcc6")
        )

        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}
