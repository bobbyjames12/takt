package dev.takt.app.protocol

import dev.takt.app.ai.AiClient
import dev.takt.app.alarm.SmartAlarmScheduler
import dev.takt.app.compute.AlgorithmParams
import dev.takt.app.data.WhoopExportImporter
import dev.takt.app.protocol.omron.OmronBpProtocol
import dev.takt.app.protocol.whoop.WhoopFraming
import dev.takt.app.protocol.xiaomi.XiaomiCloudAuthClient
import dev.takt.app.protocol.xiaomi.XiaomiPacketV2
import dev.takt.app.protocol.xiaomi.XiaomiWireProto
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Regression suite locking in fixes from the BLE BugHunter Audit across all 4 device protocols:
 *  - BUG-01: WHOOP Reassembler counts lostFrames on header CRC resync & >8192B buffer overflow
 *  - BUG-13: Xiaomi Packet V2 StreamParser advances by +2 on bad CRC instead of swallowing next frame
 *  - BUG-17: Xiaomi WireProto Auth Step 4 rejects non-zero status codes
 *  - Opt #2: Omron ring-buffer incremental read ranges handle wrap-around cleanly
 */
class BugHunterRegressionTest {

    @Test
    fun bug01_whoopReassemblerTracksLostFramesOnResyncAndOverflow() {
        val reassembler = WhoopFraming.Reassembler(WhoopFraming.BandProfile.GEN5)
        val goodFrame = WhoopFraming.buildFrame(byteArrayOf(0x2F, 0x01, 0x10, 0x22), WhoopFraming.BandProfile.GEN5)

        // Corrupt header CRC byte of a leading frame -> must trigger resync AND increment lostFrames
        val badHeaderFrame = goodFrame.copyOf().apply { this[6] = (this[6].toInt() xor 0xFF).toByte() }
        val frames = reassembler.feed(badHeaderFrame + goodFrame)

        assertEquals(1, frames.size)
        assertTrue(frames[0].valid)
        assertTrue("lostFrames must increment on header resync", reassembler.lostFrames >= 1)
        assertTrue("resyncs must increment on header resync", reassembler.resyncs >= 1)

        // Now test >8192B buffer overflow guard
        val overflowReassembler = WhoopFraming.Reassembler(WhoopFraming.BandProfile.GEN5)
        // Build valid header declaring 3000 bytes, feed garbage chunks totaling >8192 without finishing
        val fakeStart = WhoopFraming.BandProfile.GEN5.buildHeader(3000)
        // Wait: 3000 + 8 <= 4096 so it stays buffered waiting for completion; feed a second oversized garbage payload
        // Actually use an incomplete 4000B frame header + 8300 bytes of non-SOF padding after a valid header?
        // Easier: two feeds — valid header declaring 3500B won't exceed 8192 unless fed in one big chunk!
        val bigChunk = fakeStart + ByteArray(8300) { 0x00 }
        overflowReassembler.feed(bigChunk)
        // Even if the 3500B frame fails CRC32 and resyncs, lostFrames MUST be > 0!
        assertTrue("lostFrames must increment on corrupted/oversized stream", overflowReassembler.lostFrames >= 1)
    }

    @Test
    fun bug13_xiaomiPacketV2RecoversNextValidFrameAfterCorruptedPreamble() {
        val validFrame = XiaomiPacketV2.buildData(
            seq = 7,
            channel = XiaomiPacketV2.CHANNEL_PROTOBUF,
            encrypted = false,
            body = byteArrayOf(0x11, 0x22, 0x33, 0x44)
        )
        // Craft a false 0xA5 0xA5 header whose declared payloadLen (10) overlaps into validFrame with bad CRC!
        val falseHeader = byteArrayOf(
            XiaomiPacketV2.PREAMBLE_0,
            XiaomiPacketV2.PREAMBLE_1,
            XiaomiPacketV2.TYPE_DATA.toByte(),
            0x01,
            10, 0x00, // declaredLen = 10 -> total = 18 -> would swallow validFrame if parser did start += total!
            0xBE.toByte(), 0xEF.toByte(), // bogus CRC
            0x00, 0x00 // 2 bytes before real validFrame starts
        )

        val parser = XiaomiPacketV2.StreamParser()
        val parsed = parser.feed(falseHeader + validFrame)

        assertEquals(1, parsed.size)
        assertTrue(parsed[0].crcOk)
        assertEquals(7, parsed[0].seq)
        assertArrayEquals(byteArrayOf(0x11, 0x22, 0x33, 0x44), parsed[0].dataBody)
    }

    @Test
    fun bug17_xiaomiWireProtoRejectsNonZeroAuthStep4Status() {
        // Protobuf Command: field 1 (type=1 AUTH), field 2 (subtype=27 AUTH_CONFIRM),
        // field 100 (status, tag = (100 << 3) | 0 = 800 -> varint 0xA0 0x06)
        val failProto = byteArrayOf(
            0x08, 0x01,             // type = 1
            0x10, 27,               // subtype = 27
            0xA0.toByte(), 0x06, 5  // status = 5 (failure!)
        )
        val failCmd = XiaomiWireProto.decodeCommand(failProto)
        assertEquals(XiaomiWireProto.TYPE_AUTH, failCmd.type)
        assertEquals(XiaomiWireProto.SUBTYPE_AUTH_CONFIRM, failCmd.subtype)
        assertEquals(5, failCmd.status)
        assertFalse("Non-zero status on Auth Step 4 MUST NOT mark authStep4Ok=true", failCmd.authStep4Ok)

        // Status == 0 -> must succeed
        val okProto = byteArrayOf(
            0x08, 0x01,
            0x10, 27,
            0xA0.toByte(), 0x06, 0
        )
        val okCmd = XiaomiWireProto.decodeCommand(okProto)
        assertEquals(0, okCmd.status)
        assertTrue("Zero status on Auth Step 4 must mark authStep4Ok=true", okCmd.authStep4Ok)

        // Omitted status (null) -> must still succeed for firmware variants omitting default 0
        val omitProto = byteArrayOf(
            0x08, 0x01,
            0x10, 27
        )
        val omitCmd = XiaomiWireProto.decodeCommand(omitProto)
        assertTrue("Omitted status on Auth Step 4 must mark authStep4Ok=true", omitCmd.authStep4Ok)
    }

    @Test
    fun opt2_omronRingBufferWrapAroundReadRanges() {
        // User 1 starts at 0x02AC, 100 slots × 16 bytes, lastSlot=2, want 4 newest records -> wraps 98,99,0,1
        val ranges = OmronBpProtocol.calcRingBufferReadRanges(
            userStartAddress = 0x02AC,
            maxRecords = 100,
            recordByteSize = 16,
            unreadCount = 4,
            lastWrittenSlot = 2
        )
        assertEquals(2, ranges.size)
        assertEquals(0x02AC, ranges[0].address)
        assertEquals(32, ranges[0].size) // slots 0..1
        assertEquals(0x02AC + 98 * 16, ranges[1].address)
        assertEquals(32, ranges[1].size) // slots 98..99
    }

    @Test
    fun f12_xiaomiPacketV2RecoversOverlappingTripleA5Preamble() {
        val validFrame = XiaomiPacketV2.buildData(
            seq = 12,
            channel = XiaomiPacketV2.CHANNEL_PROTOBUF,
            encrypted = false,
            body = byteArrayOf(0x0A, 0x0B, 0x0C)
        )
        // Single stray 0xA5 immediately before valid 0xA5 0xA5 frame -> [0xA5, 0xA5, 0xA5, ...]
        // Advancing by +2 would jump past index 1 and drop validFrame; +1 recovers it cleanly.
        val parser = XiaomiPacketV2.StreamParser()
        val parsed = parser.feed(byteArrayOf(XiaomiPacketV2.PREAMBLE_0) + validFrame)

        assertEquals(1, parsed.size)
        assertTrue(parsed[0].crcOk)
        assertEquals(12, parsed[0].seq)
        assertArrayEquals(byteArrayOf(0x0A, 0x0B, 0x0C), parsed[0].dataBody)
    }

    @Test
    fun f12_xiaomiProtoReaderHandlesHugeLengthVarintWithoutIntOverflowCrash() {
        // Field 3 (authBytes, wire=2 length-delimited) with varint len = 0x7FFFFFFF (2147483647)
        // followed by 3 trailing bytes — previously overflowed signed `pos + len` to negative!
        val malicious = byteArrayOf(
            0x08, 0x01,                                          // type = 1
            0x1A,                                                // field 3, wire 2
            0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0x07, // varint 0x7FFFFFFF
            0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte()
        )
        val cmd = XiaomiWireProto.decodeCommand(malicious)
        assertEquals(1, cmd.type)
    }

    @Test
    fun f03_smartAlarmSchedulerHandlesMidnightCrossingAndPostDismissalRollover() {
        val dec24 = LocalDate.of(2026, 12, 24)
        // 1) Midnight-crossing window 23:45–00:15 armed at 22:00 -> must schedule TONIGHT (Dec 24 23:45 -> Dec 25 00:15)
        val (s1, e1) = SmartAlarmScheduler.computeNextWindow(
            startTime = LocalTime.of(23, 45),
            endTime = LocalTime.of(0, 15),
            now = LocalDateTime.of(dec24, LocalTime.of(22, 0)),
            skipActiveWindow = false
        )
        assertEquals(LocalDateTime.of(dec24, LocalTime.of(23, 45)), s1)
        assertEquals(LocalDateTime.of(dec24.plusDays(1), LocalTime.of(0, 15)), e1)

        // 2) Dismissed at 07:09 inside 07:00–07:30 window -> skipActiveWindow=true must roll to TOMORROW 07:00–07:30!
        val (s2, e2) = SmartAlarmScheduler.computeNextWindow(
            startTime = LocalTime.of(7, 0),
            endTime = LocalTime.of(7, 30),
            now = LocalDateTime.of(dec24, LocalTime.of(7, 9)),
            skipActiveWindow = true
        )
        assertEquals(LocalDateTime.of(dec24.plusDays(1), LocalTime.of(7, 0)), s2)
        assertEquals(LocalDateTime.of(dec24.plusDays(1), LocalTime.of(7, 30)), e2)
    }

    @Test
    fun sec01_aiClientEnforcesHttpsAndRejectsCredentialsInBaseUrl() {
        assertEquals("https://api.deepseek.com/v1", AiClient.validateHttpsBaseUrl("https://api.deepseek.com/v1/"))
        assertTrue(runCatching { AiClient.validateHttpsBaseUrl("http://api.deepseek.com/v1") }.isFailure)
        assertTrue(runCatching { AiClient.validateHttpsBaseUrl("https://user:pass@api.deepseek.com/v1") }.isFailure)
        assertTrue(runCatching { AiClient.validateHttpsBaseUrl("javascript:alert(1)") }.isFailure)
        assertTrue(runCatching { AiClient.validateHttpsBaseUrl("") }.isFailure)
    }

    @Test
    fun sec02_xiaomiCloudRejectsUntrustedRedirectAndVerificationUrls() {
        assertTrue(XiaomiCloudAuthClient.isTrustedXiaomiUrl("https://account.xiaomi.com/identity/auth/verifyEmail"))
        assertTrue(XiaomiCloudAuthClient.isTrustedXiaomiUrl("https://sts.ru.io.mi.com/sts?d=1"))
        assertFalse(XiaomiCloudAuthClient.isTrustedXiaomiUrl("http://account.xiaomi.com/identity/auth/verifyEmail"))
        assertFalse(XiaomiCloudAuthClient.isTrustedXiaomiUrl("https://evil-xiaomi.com/phish"))
        assertFalse(XiaomiCloudAuthClient.isTrustedXiaomiUrl("https://account.xiaomi.com.evil.org/sts"))
        assertFalse(XiaomiCloudAuthClient.isTrustedXiaomiUrl("file:///etc/passwd"))
        assertFalse(XiaomiCloudAuthClient.isTrustedXiaomiUrl("intent://scan/#Intent;end"))
    }

    @Test
    fun sec03_whoopZipImporterIgnoresHugeUnrelatedEntriesAndCapsOversizedCsv() {
        // 1) A 20 MB unrelated binary entry inside the ZIP must be skipped without allocating memory
        val harmlessZip = ByteArrayOutputStream().use { baos ->
            ZipOutputStream(baos).use { zos ->
                zos.putNextEntry(ZipEntry("unrelated_junk.bin"))
                val chunk = ByteArray(1024 * 1024)
                repeat(20) { zos.write(chunk) }
                zos.closeEntry()
            }
            baos.toByteArray()
        }
        val bundle = WhoopExportImporter.parseZip(ByteArrayInputStream(harmlessZip), AlgorithmParams())
        assertTrue(bundle.dailySummaries.isEmpty())

        // 2) An oversized allowed CSV (> 16 MB) must throw IllegalArgumentException cleanly (no OOM)
        val bombZip = ByteArrayOutputStream().use { baos ->
            ZipOutputStream(baos).use { zos ->
                zos.putNextEntry(ZipEntry("physiological_cycles.csv"))
                val chunk = ByteArray(1024 * 1024) { 'a'.code.toByte() }
                repeat(17) { zos.write(chunk) }
                zos.closeEntry()
            }
            baos.toByteArray()
        }
        val res = runCatching { WhoopExportImporter.parseZip(ByteArrayInputStream(bombZip), AlgorithmParams()) }
        assertTrue("Oversized CSV entry >16 MB must be rejected", res.exceptionOrNull() is IllegalArgumentException)
    }
}
