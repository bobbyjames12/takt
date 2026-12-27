package dev.takt.app.protocol.xiaomi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class XiaomiScaleS400Test {

    private val testMac = "AA:BB:CC:DD:EE:FF"
    private val testKeyHex = "0123456789abcdef0123456789abcdef"

    private fun buildEncryptedS400Frame(
        profileId: Int,
        rawMassTenths: Int,
        hrMinus50: Int,
        rawImpTenths: Int,
        seqTs: Long,
        frameCounter: Int = 0x2A
    ): ByteArray {
        val key = XiaomiScaleS400Decoder.parseHex16(testKeyHex)!!
        val macRev = XiaomiScaleS400Decoder.parseMacReversed(testMac)!!

        val packed = (rawMassTenths.toLong() and 0x7FFL) or
            ((hrMinus50.toLong() and 0x7FL) shl 11) or
            ((rawImpTenths.toLong() and 0x3FFFL) shl 18)

        // Plaintext object: 0x6E16 (LE) + len=9 + profile + packed(4) + seqTs(4)
        val plain = ByteArray(12)
        plain[0] = 0x16
        plain[1] = 0x6E
        plain[2] = 0x09
        plain[3] = profileId.toByte()
        for (i in 0..3) plain[4 + i] = ((packed ushr (8 * i)) and 0xFF).toByte()
        for (i in 0..3) plain[8 + i] = ((seqTs ushr (8 * i)) and 0xFF).toByte()

        val counterExt = byteArrayOf(0x01, 0x02, 0x03)
        val nonce = ByteArray(12)
        System.arraycopy(macRev, 0, nonce, 0, 6)
        nonce[6] = 0xD5.toByte() // 0x3BD5 LE
        nonce[7] = 0x3B.toByte()
        nonce[8] = frameCounter.toByte()
        System.arraycopy(counterExt, 0, nonce, 9, 3)

        val encAndTag = XiaomiScaleS400Decoder.encryptCcm(key, nonce, plain)
        val cipher = encAndTag.copyOfRange(0, plain.size)
        val tag = encAndTag.copyOfRange(plain.size, plain.size + 4)

        // Header: frameCtrl (v5=0x5000 | enc=0x0008 | mac=0x0010 | obj=0x0040 = 0x5058) + pid + cnt + macRev + cipher + counterExt + tag
        return byteArrayOf(0x58, 0x50, 0xD5.toByte(), 0x3B, frameCounter.toByte()) +
            macRev + cipher + counterExt + tag
    }

    @Test
    fun `decodes encrypted Xiaomi Scale S400 Packet 1 (weight, HR, 50kHz impedance)`() {
        val frame = buildEncryptedS400Frame(
            profileId = 1,
            rawMassTenths = 784, // 78.4 kg
            hrMinus50 = 18,      // 68 bpm
            rawImpTenths = 4920, // 492.0 Ohm (50 kHz)
            seqTs = 123456L
        )
        assertTrue(XiaomiScaleS400Decoder.isS400ServiceData(frame))

        val decoded = XiaomiScaleS400Decoder.decodeMiBeacon(frame, testMac, testKeyHex)
        assertNotNull(decoded)
        assertEquals(78.4, decoded!!.weightKg!!, 0.01)
        assertEquals(68, decoded.heartRateBpm)
        assertEquals(492.0, decoded.impedanceLowOhm!!, 0.01)
        assertNull(decoded.impedanceHighOhm)
        assertEquals(123456L, decoded.measurementSeq)
    }

    @Test
    fun `decodes encrypted Xiaomi Scale S400 Packet 2 (250kHz high-freq impedance)`() {
        val frame = buildEncryptedS400Frame(
            profileId = 1,
            rawMassTenths = 0,   // mass == 0 signals Packet 2!
            hrMinus50 = 0,
            rawImpTenths = 4180, // 418.0 Ohm (250 kHz)
            seqTs = 123456L,
            frameCounter = 0x2B
        )
        val decoded = XiaomiScaleS400Decoder.decodeMiBeacon(frame, testMac, testKeyHex)
        assertNotNull(decoded)
        assertNull(decoded!!.weightKg)
        assertNull(decoded.impedanceLowOhm)
        assertEquals(418.0, decoded.impedanceHighOhm!!, 0.01)
    }

    @Test
    fun `rejects corrupted bindKey via AES-CCM tag authentication`() {
        val frame = buildEncryptedS400Frame(1, 784, 18, 4920, 999L)
        val bad = XiaomiScaleS400Decoder.decodeMiBeacon(frame, testMac, "ffffffffffffffffffffffffffffffff")
        assertNull(bad)
    }

    @Test
    fun `computes realistic dual-frequency body composition metrics`() {
        val comp = XiaomiScaleS400Decoder.computeBodyComposition(
            weightKg = 78.4,
            heightCm = 180,
            ageYears = 28,
            isFemale = false,
            impedanceLowOhm = 492.0,
            impedanceHighOhm = 418.0
        )
        assertEquals(24.2, comp.bmi, 0.1)
        assertNotNull(comp.bodyFatPct)
        assertTrue(comp.bodyFatPct!! in 8.0..30.0)
        assertNotNull(comp.muscleMassKg)
        assertTrue(comp.muscleMassKg!! in 45.0..70.0)
        assertTrue(comp.waterPct!! in 45.0..70.0)
        assertTrue(comp.visceralFat!! in 1..20)
    }

    @Test
    fun `decodes openScale 24-byte 0x181B S400 advertisement without embedded MAC`() {
        val key = XiaomiScaleS400Decoder.parseHex16(testKeyHex)!!
        val macRev = XiaomiScaleS400Decoder.parseMacReversed(testMac)!!
        val packed = (792L and 0x7FFL) or ((22L and 0x7FL) shl 11) or ((4850L and 0x3FFFL) shl 18)
        val plain = ByteArray(12)
        plain[0] = 0x16
        plain[1] = 0x6E
        plain[2] = 0x09
        plain[3] = 1
        for (i in 0..3) plain[4 + i] = ((packed ushr (8 * i)) and 0xFF).toByte()
        for (i in 0..3) plain[8 + i] = ((5555L ushr (8 * i)) and 0xFF).toByte()

        val counterExt = byteArrayOf(0x11, 0x22, 0x33)
        val nonce = ByteArray(12)
        System.arraycopy(macRev, 0, nonce, 0, 6)
        nonce[6] = 0xD5.toByte()
        nonce[7] = 0x3B.toByte()
        nonce[8] = 0x09
        System.arraycopy(counterExt, 0, nonce, 9, 3)

        val encAndTag = XiaomiScaleS400Decoder.encryptCcm(key, nonce, plain)
        // 24 bytes total: [fc:2][pid:2][cnt:1][cipher:12][cntExt:3][mic:4] (no embedded MAC!)
        val frame24 = byteArrayOf(0x48, 0x59, 0xD5.toByte(), 0x3B, 0x09) +
            encAndTag.copyOfRange(0, 12) + counterExt + encAndTag.copyOfRange(12, 16)
        assertEquals(24, frame24.size)

        val res = XiaomiScaleS400Decoder.decodeOpenScale24(frame24, testMac, testKeyHex)
        assertTrue(res is XiaomiScaleS400Decoder.DecodeAttempt.Ok)
        val pkt = (res as XiaomiScaleS400Decoder.DecodeAttempt.Ok).packet
        assertEquals(79.2, pkt.weightKg!!, 0.01)
        assertEquals(72, pkt.heartRateBpm)
        assertEquals(485.0, pkt.impedanceLowOhm!!, 0.01)
    }

    @Test
    fun `S400 GATT MIoT action matches hardware-verified golden vector byte-for-byte`() {
        val action = XiaomiScaleS400GattClient.buildMiotAction(
            tid = 1,
            siid = XiaomiScaleS400GattClient.SIID_OFFLINE,
            aiid = XiaomiScaleS400GattClient.AIID_REQUEST_OFFLINE,
            uint8Args = listOf(XiaomiScaleS400GattClient.PIID_ONLY_UPLOAD_COUNT to 0)
        )
        val hex = action.joinToString("") { "%02x".format(it) }
        assertEquals("0e20010005090100010400011000", hex)
    }

    @Test
    fun `S400 GATT HKDF-SHA256 + AES-CCM round-trip and 33-field CSV offline parser`() {
        val keys = XiaomiScaleS400GattClient.deriveLoginKeys(
            token12 = "123456789012".toByteArray(),
            appRand16 = ByteArray(16) { 'A'.code.toByte() },
            devRand16 = ByteArray(16) { 'B'.code.toByte() }
        )
        assertEquals(16, keys.devKey.size)
        assertEquals(16, keys.appKey.size)
        assertEquals(4, keys.devIv.size)
        assertEquals(4, keys.appIv.size)

        val body = XiaomiScaleS400GattClient.buildMiotAction(7, 9, 1, listOf(4 to 0))
        val enc = XiaomiScaleS400GattClient.encryptForDevice(keys, counter = 5, plaintext = body)
        val mirror = XiaomiScaleS400GattClient.SessionKeys(keys.appKey, keys.appKey, keys.appIv, keys.appIv)
        val dec = XiaomiScaleS400GattClient.decryptFromDevice(mirror, enc)
        assertNotNull(dec)
        assertEquals(body.toList(), dec!!.toList())

        val csv = "42,1234567,1,1,750,64,0,1790000000,200,565,580,32,7,170,310,231,700,0,0,0,0,1666,4,38,82,753,43,150,600,435,128,5200,4750,0"
        val recs = XiaomiScaleS400GattClient.parseOfflineRecords(csv)
        assertEquals(1, recs.size)
        val r = recs.single()
        assertEquals(75.0, r.weightKg, 0.01)
        assertEquals(64, r.heartRateBpm)
        assertEquals(20.0, r.bodyFatPct!!, 0.01)
        assertEquals(56.5, r.muscleMassKg!!, 0.01)
        assertEquals(58.0, r.waterPct!!, 0.01)
        assertEquals(3.2, r.boneMassKg!!, 0.01)
        assertEquals(7, r.visceralFat)
        assertEquals(23.1, r.bmi!!, 0.01)
        assertEquals(1666, r.bmrKcal)
        assertEquals(520.0, r.impedance50kOhm!!, 0.01)
        assertEquals(475.0, r.impedance250kOhm!!, 0.01)

        // Verify live siid=8/eiid=1 weight stream and siid=8/eiid=2 32-field final push parser
        val live = XiaomiScaleS400GattClient.parseOnlineLiveWeight("925,4")
        assertNotNull(live)
        assertEquals(92.5, live!!.first, 0.01)
        assertEquals(true, live.second)

        val liveFinalCsv = "0,0,1,925,74,0,1797726500,239,664,598,40,8,110,412,265,749,0,0,0,0,1890,0,30,85,717,43,221,704,553,101,4274,3776"
        val lf = XiaomiScaleS400GattClient.parseOnlineFinalRecord(liveFinalCsv)
        assertNotNull(lf)
        assertEquals(92.5, lf!!.weightKg, 0.01)
        assertEquals(74, lf.heartRateBpm)
        assertEquals(23.9, lf.bodyFatPct!!, 0.01)
        assertEquals(427.4, lf.impedance50kOhm!!, 0.01)
        assertEquals(377.6, lf.impedance250kOhm!!, 0.01)
        // Drifted RTC timestamp in live siid=8 push must auto-correct to current wall-clock time
        val nowSec = System.currentTimeMillis() / 1000L
        assertTrue(kotlin.math.abs(lf.epochSec - nowSec) <= 5L)

        // Blank optional CSV slot (HR at index 5) must NOT shift weight or impedance column indices
        val blankSlotCsv = "43,1234567,1,1,750,,0,1790000000,200,565,580,32,7,170,310,231,700,0,0,0,0,1666,4,38,82,753,43,150,600,435,128,5200,4750,0"
        val blankRecs = XiaomiScaleS400GattClient.parseOfflineRecords(blankSlotCsv)
        assertEquals(1, blankRecs.size)
        assertEquals(75.0, blankRecs.single().weightKg, 0.01)
        assertNull(blankRecs.single().heartRateBpm)
        assertEquals(520.0, blankRecs.single().impedance50kOhm!!, 0.01)
        assertEquals(475.0, blankRecs.single().impedance250kOhm!!, 0.01)

        // 32-field live payload WITH trailing ,0 (33 fields total, no offline index) must stay on live layout
        val liveWithTrailingZero = "$liveFinalCsv,0"
        val lfTrailing = XiaomiScaleS400GattClient.parseOnlineFinalRecord(liveWithTrailingZero)
        assertNotNull(lfTrailing)
        assertEquals(92.5, lfTrailing!!.weightKg, 0.01)
        assertEquals(427.4, lfTrailing.impedance50kOhm!!, 0.01)
        assertEquals(377.6, lfTrailing.impedance250kOhm!!, 0.01)
    }
}
