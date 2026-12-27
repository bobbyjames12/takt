package dev.takt.app.compute.sleep

import dev.takt.app.compute.OneHzSample
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpO2NightAnalyzerTest {

    private val t0 = 1_766_700_000L

    private fun night(
        minutes: Int,
        spo2: (Int) -> Int?,
        motion: (Int) -> Float = { 0.005f },
        saturated: (Int) -> Boolean = { false }
    ): List<OneHzSample> = (0 until minutes * 60).map { i ->
        OneHzSample(
            epochSec = t0 + i,
            hrBpm = 55,
            motionG = motion(i),
            spo2Pct = spo2(i),
            opticalSaturated = saturated(i)
        )
    }

    private fun allAsleep(minutes: Int) = (0 until minutes * 2).toHashSet()

    @Test
    fun cleanNightGivesMedianAndCoverage() {
        val s = night(120, { i -> if ((i / 60) % 2 == 0) 96 else 97 })
        val r = SpO2NightAnalyzer.analyze(s, allAsleep(120), t0, 0.04)
        assertNotNull(r.medianPct)
        assertTrue(r.medianPct!! in 96.0..97.0)
        assertEquals(120, r.validMin)
        assertEquals(0.0, r.desatPerHour!!, 0.01)
    }

    @Test
    fun tooLittleCleanDataYieldsNoValue() {
        // 10 minutes only -> below the 15-minute dense coverage requirement
        val r = SpO2NightAnalyzer.analyze(night(10, { 97 }), allAsleep(10), t0, 0.04)
        assertNull(r.medianPct)
    }

    @Test
    fun motionAndSaturationArtefactsAreRejected() {
        // Restless minutes report fake 85 %, a saturated stretch reports 80 %; real level is 97 %.
        val s = night(
            minutes = 120,
            spo2 = { i ->
                when {
                    (i / 60) % 10 == 3 -> 85
                    (i / 60) % 10 == 6 -> 80
                    else -> 97
                }
            },
            motion = { i -> if ((i / 60) % 10 == 3) 0.2f else 0.005f },
            saturated = { i -> (i / 60) % 10 == 6 }
        )
        val r = SpO2NightAnalyzer.analyze(s, allAsleep(120), t0, 0.04)
        assertEquals(97.0, r.medianPct!!, 0.01)
        assertEquals(97.0, r.p10Pct!!, 0.01)
    }

    @Test
    fun desaturationEventsAreCounted() {
        // 2 hours at 96 % with a 1-minute dip to 91 % every 20 minutes -> 6 events / 2 h = 3/h
        val s = night(120, { i -> if (i % 1200 in 600 until 660) 91 else 96 })
        val r = SpO2NightAnalyzer.analyze(s, allAsleep(120), t0, 0.04)
        assertEquals(3.0, r.desatPerHour!!, 0.6)
        assertEquals(96.0, r.medianPct!!, 0.01)
    }

    @Test
    fun sparseDutyCycledNightProducesMedianAndRejectsSingleSpikeAndOmitsOdi() {
        // 1 reading every 5 minutes over 6 hours (72 readings); one isolated fake 82 % glitch.
        val s = night(360, { i ->
            if (i % 300 == 0) {
                if (i == 9000) 82 else 97
            } else null
        })
        val r = SpO2NightAnalyzer.analyze(s, allAsleep(360), t0, 0.04)
        assertEquals(97.0, r.medianPct!!, 0.01)
        assertEquals(97.0, r.p10Pct!!, 0.01)
        assertNull(r.desatPerHour) // 5-min gaps are too sparse to estimate ODI-3 honestly
    }

    @Test
    fun awakeEpochsAreIgnored() {
        val s = night(120, { i -> if (i < 3600) 88 else 97 })
        val asleepSecondHourOnly = (120 until 240).toHashSet()
        val r = SpO2NightAnalyzer.analyze(s, asleepSecondHourOnly, t0, 0.04)
        assertEquals(97.0, r.medianPct!!, 0.01)
    }

    @Test
    fun baselineDropNeedsFiveNights() {
        assertNull(SpO2NightAnalyzer.dropVsBaseline(94.0, listOf(97.0, 97.0, 96.0)))
        assertEquals(3.0, SpO2NightAnalyzer.dropVsBaseline(94.0, listOf(97.0, 97.0, 96.0, 97.0, 98.0))!!, 0.01)
    }
}
