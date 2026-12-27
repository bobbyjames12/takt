package dev.takt.app.protocol.omron

import dev.takt.app.compute.BloodPressureAnalyzer
import dev.takt.app.data.db.BloodPressureEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset

class OmronBpAndAnalyzerTest {

    private fun packEepromRecord16(
        sys: Int,
        dia: Int,
        bpm: Int,
        year: Int,
        month: Int,
        day: Int,
        hour: Int,
        minute: Int,
        second: Int,
        mov: Int = 0,
        ihb: Int = 0
    ): ByteArray {
        var big = BigInteger.ZERO
        fun putBits(firstBit: Int, lastBit: Int, value: Int) {
            val shift = 128 - (lastBit + 1)
            big = big.or(BigInteger.valueOf(value.toLong()).shiftLeft(shift))
        }
        putBits(68, 73, minute)
        putBits(74, 79, second)
        putBits(80, 80, mov)
        putBits(81, 81, ihb)
        putBits(82, 85, month)
        putBits(86, 90, day)
        putBits(91, 95, hour)
        putBits(98, 103, year - 2000)
        putBits(104, 111, bpm)
        putBits(112, 119, dia)
        putBits(120, 127, sys - 25)

        val out = ByteArray(16)
        for (i in 0 until 16) {
            out[i] = big.shiftRight(i * 8).and(BigInteger.valueOf(0xFF)).toByte()
        }
        return out
    }

    @Test
    fun parseEepromRecord16_decodesHem7361tAndHem7380tAccurately() {
        val raw = packEepromRecord16(
            sys = 138,
            dia = 86,
            bpm = 71,
            year = 2026,
            month = 12,
            day = 24,
            hour = 8,
            minute = 15,
            second = 42,
            mov = 1,
            ihb = 1
        )
        val parsed = OmronBpProtocol.parseEepromRecord16(raw, userSlot = 1, zoneId = ZoneOffset.UTC)
        assertNotNull(parsed)
        assertEquals(138, parsed!!.sysMmHg)
        assertEquals(86, parsed.diaMmHg)
        assertEquals(71, parsed.pulseBpm)
        assertTrue(parsed.bodyMovement)
        assertTrue(parsed.irregularHeartbeat)
        val expectedEpoch = LocalDateTime.of(2026, 12, 24, 8, 15, 42).toEpochSecond(ZoneOffset.UTC)
        assertEquals(expectedEpoch, parsed.epochSec)
    }

    @Test
    fun parseEepromRecord16_ignoresEmptyAllFfSlot() {
        val empty = ByteArray(16) { 0xFF.toByte() }
        assertNull(OmronBpProtocol.parseEepromRecord16(empty))
    }

    @Test
    fun parseStandard2a35_decodesMmHgWithTimestampPulseUserAndStatus() {
        // flags = 0x1E (mmHg, timestamp, pulse, userId, status)
        // sys=134 (0x0086), dia=84 (0x0054), map=101 (0x0065)
        // ts = 2026-12-24 07:30:10
        // pulse = 68 (0x0044), userId = 0 (-> User 1), status = 0x0005 (movement + irregular pulse)
        val pkt = byteArrayOf(
            0x1E,
            0x86.toByte(), 0x00,
            0x54, 0x00,
            0x65, 0x00,
            0xEA.toByte(), 0x07, 12, 24, 7, 30, 10,
            0x44, 0x00,
            0x00,
            0x05, 0x00
        )
        val rec = OmronBpProtocol.parseStandard2a35(pkt, zoneId = ZoneOffset.UTC)
        assertNotNull(rec)
        assertEquals(134, rec!!.sysMmHg)
        assertEquals(84, rec.diaMmHg)
        assertEquals(101, rec.mapMmHg)
        assertEquals(68, rec.pulseBpm)
        assertEquals(1, rec.userSlot)
        assertTrue(rec.bodyMovement)
        assertTrue(rec.irregularHeartbeat)
        assertFalse(rec.cuffWrapLoose)
    }

    @Test
    fun eepromReadWritePackets_andTimeSyncCrc_verifyCorrectly() {
        val readCmd = OmronBpProtocol.buildReadEepromPacket(0x0098, 0x10)
        assertEquals(8, readCmd.size)
        var xor = 0
        for (b in readCmd) xor = xor xor (b.toInt() and 0xFF)
        assertEquals(0, xor)

        val base = ByteArray(16) { it.toByte() }
        val tsBytes = OmronBpProtocol.buildHem7361TimeSyncBytes(base, LocalDateTime.of(2026, 12, 24, 18, 45, 12))
        assertEquals(26, tsBytes[8].toInt() and 0xFF)
        assertEquals(12, tsBytes[9].toInt() and 0xFF)
        assertEquals(24, tsBytes[10].toInt() and 0xFF)
        var sum = 0
        for (i in 0..13) sum += (tsBytes[i].toInt() and 0xFF)
        assertEquals(sum and 0xFF, tsBytes[14].toInt() and 0xFF)
        assertEquals(0, tsBytes[15].toInt() and 0xFF)

        val wrap = OmronBpProtocol.calcRingBufferReadRanges(
            userStartAddress = 0x0098,
            maxRecords = 100,
            recordByteSize = 16,
            unreadCount = 5,
            lastWrittenSlot = 2
        )
        assertEquals(2, wrap.size)
        assertEquals(0x0098, wrap[0].address)
        assertEquals(32, wrap[0].size)
        assertEquals(0x0098 + 97 * 16, wrap[1].address)
        assertEquals(48, wrap[1].size)
    }

    @Test
    fun tripleEvaluation_discardsAlertingFirstReadingWhenDivergesOver5mmHg() {
        val eval = BloodPressureAnalyzer.evaluateTripleSession(
            listOf(
                BloodPressureAnalyzer.SingleBpInput(144, 88, 76),
                BloodPressureAnalyzer.SingleBpInput(132, 82, 70),
                BloodPressureAnalyzer.SingleBpInput(130, 80, 68)
            )
        )
        assertEquals(BloodPressureAnalyzer.TripleMethod.LAST_TWO_ALERTING_FILTERED, eval.method)
        assertEquals(131, eval.finalSys)
        assertEquals(81, eval.finalDia)
        assertEquals(69, eval.finalPulse)
        assertEquals(BloodPressureAnalyzer.BpCategory.ELEVATED, eval.category)
    }

    @Test
    fun tripleEvaluation_averagesAllThreeWhenStable() {
        val eval = BloodPressureAnalyzer.evaluateTripleSession(
            listOf(
                BloodPressureAnalyzer.SingleBpInput(128, 80, 66),
                BloodPressureAnalyzer.SingleBpInput(126, 78, 65),
                BloodPressureAnalyzer.SingleBpInput(127, 79, 64)
            )
        )
        assertEquals(BloodPressureAnalyzer.TripleMethod.ALL_THREE_MEAN, eval.method)
        assertEquals(127, eval.finalSys)
        assertEquals(79, eval.finalDia)
        assertEquals(65, eval.finalPulse)
    }

    @Test
    fun esc2024HomeThresholds_classifyCorrectly() {
        assertEquals(BloodPressureAnalyzer.BpCategory.OPTIMAL, BloodPressureAnalyzer.classifyHomeBp(116, 68))
        assertEquals(BloodPressureAnalyzer.BpCategory.ELEVATED, BloodPressureAnalyzer.classifyHomeBp(128, 78))
        assertEquals(BloodPressureAnalyzer.BpCategory.HYPERTENSION_STAGE1, BloodPressureAnalyzer.classifyHomeBp(136, 84))
        assertEquals(BloodPressureAnalyzer.BpCategory.HYPERTENSION_STAGE1, BloodPressureAnalyzer.classifyHomeBp(130, 86))
        assertEquals(BloodPressureAnalyzer.BpCategory.HYPERTENSION_STAGE2, BloodPressureAnalyzer.classifyHomeBp(158, 92))
        assertEquals(BloodPressureAnalyzer.BpCategory.CRISIS, BloodPressureAnalyzer.classifyHomeBp(182, 102))
    }

    @Test
    fun hbpm7DayReport_computesMorningEveningAndDay1Excluded() {
        val baseDate = LocalDate.of(2026, 12, 24)
        val rows = mutableListOf<BloodPressureEntity>()
        for (d in 0 until 4) {
            val day = baseDate.minusDays(d.toLong())
            val mEpoch = day.atTime(8, 0).toEpochSecond(ZoneOffset.UTC)
            val eEpoch = day.atTime(20, 30).toEpochSecond(ZoneOffset.UTC)
            val extra = if (d == 3) 14 else 0 // First day elevated alerting reaction
            rows.add(
                BloodPressureEntity(
                    epochSec = mEpoch,
                    dateIso = day.toString(),
                    sysMmHg = 138 + extra,
                    diaMmHg = 86,
                    pulseBpm = 68,
                    contextTag = "MORNING",
                    isSessionSummary = true,
                    sessionId = "m_$d"
                )
            )
            rows.add(
                BloodPressureEntity(
                    epochSec = eEpoch,
                    dateIso = day.toString(),
                    sysMmHg = 126 + extra,
                    diaMmHg = 80,
                    pulseBpm = 64,
                    contextTag = "EVENING",
                    isSessionSummary = true,
                    sessionId = "e_$d"
                )
            )
        }
        val report = BloodPressureAnalyzer.evaluateHbpm7DayReport(rows, today = baseDate, zoneId = ZoneOffset.UTC)
        assertEquals(4, report.daysCovered)
        assertEquals(4, report.completeDaysBothSlots)
        assertEquals(8, report.sessionCount)
        assertEquals(12, report.morningEveningDiffMmHg)
        assertTrue(report.isDiagnosticReady)
        assertTrue(report.day1ExcludedApplied)
        assertEquals(132, report.day1ExcludedMeanSys)
        assertEquals(83, report.day1ExcludedMeanDia)
        assertEquals(BloodPressureAnalyzer.BpCategory.ELEVATED, report.category)
    }

    @Test
    fun daytimeStress_ignoresNoisyOpticalRrArtifactsAndReflectsHrAndHrv() {
        val t0 = 1_798_000_000L
        // High seated stress: HR 88 bpm (+28 above RHR 60), corrupted optical RR (333ms / 1665ms jitter)
        val noisyHighStress = (0 until 180).map { i ->
            dev.takt.app.compute.OneHzSample(
                epochSec = t0 + i,
                hrBpm = 88,
                rrMs = if (i % 2 == 0) listOf(333, 1665) else listOf(680, 685),
                motionG = 0.015f
            )
        }
        val highScore = dev.takt.app.compute.HrvAndStressEngine.computeDaytimeWindowStress(
            samples = noisyHighStress,
            personalRhrBpm = 60.0,
            personalHrvMs = 55.0
        )
        assertNotNull(highScore)
        assertTrue("Expected high stress >= 2.0 despite optical RR noise, got $highScore", highScore!! >= 2.0)

        // Calm seated rest: HR 61 bpm, realistic respiratory sinus arrhythmia (~12 breaths/min, 900..1060 ms)
        val calmRest = (0 until 180).map { i ->
            val rr = (985.0 + 85.0 * kotlin.math.sin(2.0 * kotlin.math.PI * i / 5.0)).toInt()
            dev.takt.app.compute.OneHzSample(
                epochSec = t0 + i,
                hrBpm = 61,
                rrMs = listOf(rr),
                motionG = 0.008f
            )
        }
        val calmScore = dev.takt.app.compute.HrvAndStressEngine.computeDaytimeWindowStress(
            samples = calmRest,
            personalRhrBpm = 60.0,
            personalHrvMs = 55.0
        )
        assertNotNull(calmScore)
        assertTrue("Expected calm stress < 1.0, got $calmScore", calmScore!! < 1.0)
    }
}
