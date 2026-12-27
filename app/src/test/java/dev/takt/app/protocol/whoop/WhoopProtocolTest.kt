package dev.takt.app.protocol.whoop

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class WhoopProtocolTest {

    @Test
    fun gen5ClientHelloMatchesHardwareGoldenVectorByteForByte() {
        val frame = WhoopCommands.gen5ClientHello(seq = 1)
        val expected = byteArrayOf(
            0xAA.toByte(), 0x01, 0x08, 0x00, 0x00, 0x01, 0xE6.toByte(), 0x71,
            0x23, 0x01, 0x91.toByte(), 0x01, 0x36, 0x3E, 0x5C, 0x8D.toByte()
        )
        assertArrayEquals(expected, frame)
    }

    @Test
    fun gen5ReassemblerParsesChunkedMaverickBuzzAndAlarmFrames() {
        val buzz = WhoopCommands.cmdBuzzGen5Maverick(seq = 2, overallLoop = 5)
        val alarm = WhoopCommands.cmdSetAlarmGen5(seq = 3, whenEpochMs = 1_765_000_000_000L, slotId = 1)
        val stream = buzz + alarm

        val reassembler = WhoopFraming.Reassembler(WhoopFraming.BandProfile.GEN5)
        val out = mutableListOf<WhoopFraming.Frame>()
        // Feed 5-byte BLE fragments
        var i = 0
        while (i < stream.size) {
            val end = minOf(i + 5, stream.size)
            out.addAll(reassembler.feed(stream.copyOfRange(i, end)))
            i = end
        }

        assertEquals(2, out.size)
        assertTrue(out[0].decodable)
        assertEquals(WhoopCommands.CMD_RUN_HAPTIC_MAVERICK, out[0].opcode)
        assertTrue(out[1].decodable)
        assertEquals(WhoopCommands.CMD_SET_ALARM_TIME, out[1].opcode)
        assertEquals(0, reassembler.lostFrames)
    }

    @Test
    fun maverickBuzzClampsOverallLoopAwayFromInfiniteSeven() {
        // Opcode 0x13 has no maxDurationSeconds cap; overallLoop=7 (0b111) triggers infinite loop on WHOOP 5.0 MG.
        for (requested in listOf(-5, 0, 1, 3, 6, 7, 15, 255)) {
            val raw = WhoopCommands.cmdBuzzGen5Maverick(seq = 4, overallLoop = requested)
            val parsed = WhoopFraming.parseFrame(raw, profile = WhoopFraming.BandProfile.GEN5)
            assertNotNull(parsed)
            assertTrue(parsed!!.decodable)
            assertEquals(WhoopCommands.CMD_RUN_HAPTIC_MAVERICK, parsed.opcode)
            // body = [0x01, 8 effect bytes, 2 loopControl bytes, overallLoop] (frame is 4-byte padded after body[11])
            val encodedLoop = parsed.body[11].toInt() and 0xFF
            assertTrue("overallLoop=$encodedLoop must be in 1..6 (never 7/infinite)", encodedLoop in 1..6)
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun dangerousOpcodesAreStrictlyBlocked() {
        WhoopCommands.buildCommand(1, 0x19, byteArrayOf(0), WhoopFraming.BandProfile.GEN5)
    }

    @Test
    fun gen5V18DecoderParsesFieldsAndRespectsTempSentinel() {
        val inner = ByteArray(112)
        val bb = ByteBuffer.wrap(inner).order(ByteOrder.LITTLE_ENDIAN)
        inner[0] = WhoopCommands.PKT_HISTORICAL_DATA.toByte()
        inner[1] = 18
        bb.putInt(3, 42)
        bb.putInt(7, 1_765_000_123)
        inner[14] = 56 // HR = 56 bpm
        inner[15] = 2  // 2 RR beats
        bb.putShort(16, 1050)
        bb.putShort(18, 1082)
        bb.putFloat(33, 0.012f)
        bb.putShort(65, -5000) // sentinel unavailable skin temp
        inner[73] = (2 shl 4).toByte() // SLEEP coarse state
        inner[74] = 98 // SpO2 98%
        bb.putFloat(105, -2.5f)

        val sample = WhoopDecoders.parseGen5V18(inner)
        assertNotNull(sample)
        assertEquals(56, sample!!.heartRate)
        assertEquals(listOf(1050, 1082), sample.rrIntervalsMs)
        assertNull(sample.skinTempC)
        assertEquals(WhoopDecoders.CoarseSleepState.SLEEP, sample.coarseSleepState)
        assertEquals(98, sample.spo2PctOrNull)
    }

    @Test
    fun gen5HistoryEndFixtureExtractsExactTrimTokenAndRoundTripsAck() {
        // Real hardware-captured WHOOP Gen5 HISTORY_END frame (openstrap-protocol test fixture)
        val hex = "aa011c00010023d1319102b949596a705d3b000000fdba010010000000000000f269faec"
        val raw = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val parsed = WhoopFraming.parseFrame(raw, profile = WhoopFraming.BandProfile.GEN5)
        assertNotNull(parsed)
        assertTrue(parsed!!.decodable)

        val meta = WhoopDecoders.parseSyncMeta(parsed.inner)
        assertTrue(meta is WhoopDecoders.SyncMetaEvent.HistoryEnd)
        val end = meta as WhoopDecoders.SyncMetaEvent.HistoryEnd
        val trimCursor = ByteBuffer.wrap(end.token8).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
        assertEquals(113405L, trimCursor)

        // Verify verbatim echo in CMD_HISTORICAL_RESULT (0x17) ACK frame
        val ack = WhoopCommands.buildHistoryResultOk(seq = 5, token8 = end.token8, profile = WhoopFraming.BandProfile.GEN5)
        val ackFrame = WhoopFraming.parseFrame(ack, profile = WhoopFraming.BandProfile.GEN5)
        assertNotNull(ackFrame)
        assertTrue(ackFrame!!.decodable)
        assertEquals(WhoopCommands.CMD_HISTORICAL_RESULT, ackFrame.opcode)
        assertEquals(0x01, ackFrame.inner[3].toInt() and 0xFF)
        assertArrayEquals(end.token8, ackFrame.inner.copyOfRange(4, 12))
    }

    @Test
    fun gen5HelloRequiresStatusOkAndBatteryIsDirectPercent() {
        val inner = ByteArray(5 + 104)
        inner[0] = WhoopCommands.PKT_COMMAND_RESPONSE.toByte()
        inner[1] = 1
        inner[2] = WhoopCommands.CMD_GET_HELLO_GEN5.toByte()
        inner[3] = 1
        inner[4] = 2 // PENDING
        assertEquals(2, WhoopDecoders.parseCommandResponseStatus(inner))
        assertNull(WhoopDecoders.parseGen5HelloFromFrame(inner))

        inner[4] = 0 // FAILURE
        assertNull(WhoopDecoders.parseGen5HelloFromFrame(inner))

        inner[4] = 1 // OK
        val bb = ByteBuffer.wrap(inner, 5, 104).slice().order(ByteOrder.LITTLE_ENDIAN)
        inner[5] = 1 // helloRevision = 1
        bb.putInt(1, 875) // 87.5%
        bb.putInt(6, 1_797_900_000)
        "MGB0225305".toByteArray().copyInto(inner, 5 + 14)
        bb.putInt(87, 0) // Maverick MG optical discriminator < 38
        inner[5 + 91] = 50
        inner[5 + 92] = 40
        inner[5 + 93] = 1
        inner[5 + 102] = 1 // wristOn

        val hello = WhoopDecoders.parseGen5HelloFromFrame(inner)
        assertNotNull(hello)
        assertTrue(hello!!.isMaverickMg)
        assertEquals("WHOOP 5.0 MG", hello.modelLabel)
        assertEquals("MGB0225305", hello.serial)
        assertEquals(87.5, hello.batteryPct!!, 0.01)

        // Direct-percent battery response (0x1A)
        val batInner = byteArrayOf(0x24, 2, 0x1A, 2, 1, 74)
        assertEquals(74, WhoopDecoders.parseGen5BatteryResponse(batInner))
        val batFail = byteArrayOf(0x24, 2, 0x1A, 2, 0, 74)
        assertNull(WhoopDecoders.parseGen5BatteryResponse(batFail))
    }
}
