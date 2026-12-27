package dev.takt.app.protocol

import dev.takt.app.protocol.xiaomi.XiaomiScaleS400Decoder
import dev.takt.app.protocol.xiaomi.XiaomiWeatherFetcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Automated verification of weather location helpers and S400 background beacon decode paths
 * used when the app is closed and woken by hardware-filtered BLE PendingIntents.
 */
class BackgroundWakeAndWeatherTest {

    @Test
    fun cityLocationKeyAndWmoMappingStayInSafeWatchBounds() {
        val key = XiaomiWeatherFetcher.makeLocationKey("Санкт-Петербург")
        assertTrue(key.startsWith("accu:"))
        for (wmo in 0..100) {
            val mapped = XiaomiWeatherFetcher.mapWmoToXiaomiCondition(wmo)
            assertTrue("Xiaomi watch firmware requires condition 0..33 (got $mapped for WMO $wmo)", mapped in 0..33)
        }
    }

    @Test
    fun s400IdleBeaconDetectionRecognizesProductIdAndFrameCounter() {
        // Real Xiaomi Scale S400 (PID 0x3BD5) MiBeacon v5 idle frame (no object payload, fcByte = 0x42)
        val idleSvcData = byteArrayOf(
            0x30, 0x58,             // frameCtrl = 0x5830 (v5, MAC present, no object)
            0xD5.toByte(), 0x3B,    // productId = 0x3BD5 (MJTZC01YM)
            0x42,                   // frameCounter = 0x42
            0x01, 0x02, 0x03, 0x04, 0x05, 0x06 // reversed MAC
        )
        assertTrue(XiaomiScaleS400Decoder.isS400ServiceData(idleSvcData))
        val attempt = XiaomiScaleS400Decoder.decodeMiBeaconVerbose(
            serviceData = idleSvcData,
            macAddress = "06:05:04:03:02:01",
            bindKeyHex = ""
        )
        assertTrue("Idle S400 beacon must decode as Idle (even without bindKey)", attempt is XiaomiScaleS400Decoder.DecodeAttempt.Idle)
        val idle = attempt as XiaomiScaleS400Decoder.DecodeAttempt.Idle
        assertEquals(0x3BD5, idle.productId)
        assertEquals("idle_no_object", idle.reason)
    }

    @Test
    fun s400EncryptedWakePacketWithoutBindKeyReportsFailedSoGattStillWakes() {
        // Encrypted MiBeacon v5 with object payload (bit 3 encrypted + bit 6 hasObject) and blank bindKey
        val encWakeSvcData = byteArrayOf(
            0x58, 0x58,             // frameCtrl = 0x5858 (v5, encrypted=1, mac=1, object=1)
            0xD5.toByte(), 0x3B,    // productId = 0x3BD5
            0x43,                   // frameCounter = 0x43
            0x01, 0x02, 0x03, 0x04, 0x05, 0x06, // MAC
            0x11, 0x22, 0x33, 0x44, 0x55, 0x66, // encrypted object
            0x00, 0x00, 0x00,                   // ext counter
            0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte() // MIC
        )
        val attempt = XiaomiScaleS400Decoder.decodeMiBeaconVerbose(
            serviceData = encWakeSvcData,
            macAddress = "06:05:04:03:02:01",
            bindKeyHex = ""
        )
        assertTrue(
            "Token-only S400 wake frame without bindKey must return Failed/Idle so scanner wakes GATT",
            attempt is XiaomiScaleS400Decoder.DecodeAttempt.Failed || attempt is XiaomiScaleS400Decoder.DecodeAttempt.Idle
        )
    }
}
