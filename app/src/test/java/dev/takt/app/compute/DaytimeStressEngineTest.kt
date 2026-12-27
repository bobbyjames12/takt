package dev.takt.app.compute

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

class DaytimeStressEngineTest {

    private val anchorSec = 1_766_736_000L

    /** Generate 1 Hz waking samples with realistic sinusoidal RSA over [startSec, startSec + durationSec). */
    private fun makeWakingSegment(
        startSec: Long,
        durationSec: Int,
        hrBpm: Int,
        rsaAmpMs: Double,
        motionG: Float = 0.015f,
        activityClass: Int = 0,
        stepCadence: Int = 0
    ): List<OneHzSample> {
        val meanRrMs = 60_000.0 / hrBpm.toDouble()
        val rrBySec = HashMap<Long, MutableList<Int>>()
        var tMs = startSec * 1000L
        val endMs = (startSec + durationSec) * 1000L
        while (tMs < endMs) {
            val elapsedSec = (tMs - startSec * 1000L) / 1000.0
            val rr = (meanRrMs + rsaAmpMs * sin(2.0 * PI * 0.25 * elapsedSec)).roundToInt().coerceIn(330, 1750)
            rrBySec.getOrPut(tMs / 1000L) { ArrayList(2) }.add(rr)
            tMs += rr.toLong()
        }
        return (0 until durationSec).map { i ->
            val sec = startSec + i
            OneHzSample(
                epochSec = sec,
                hrBpm = hrBpm,
                rrMs = rrBySec[sec].orEmpty(),
                motionG = motionG,
                activityClass = activityClass,
                stepCadence = stepCadence
            )
        }
    }

    @Test
    fun calmSeatedDeskDayAgainstNocturnalBaselineScoresLow() {
        // Sleeping RHR = 55, sleeping HRV = 75. Seated calmly at desk: HR = 66 (+11 over sleep),
        // physiological RSA swing ~14% (±130 ms) -> daytime RMSSD ~50 ms. Must be "Низкий" (< 1.0).
        val samples = makeWakingSegment(anchorSec, 900, hrBpm = 66, rsaAmpMs = 130.0)
        val score = HrvAndStressEngine.computeDaytimeWindowStress(
            samples = samples,
            personalRhrBpm = 55.0,
            personalHrvMs = 75.0
        )
        assertNotNull(score)
        assertTrue("Calm seated user must score Low (< 1.0), got $score", score!! < 1.0)
    }

    @Test
    fun genuineSeatedStressScoresHigh() {
        // Same person under acute seated stress: HR = 94 (+29 over daytime rest), flat RR (tiny RSA).
        val samples = makeWakingSegment(anchorSec, 900, hrBpm = 94, rsaAmpMs = 12.0)
        val score = HrvAndStressEngine.computeDaytimeWindowStress(
            samples = samples,
            personalRhrBpm = 55.0,
            personalHrvMs = 75.0
        )
        assertNotNull(score)
        assertTrue("Acute seated stress must score High (>= 2.0), got $score", score!! >= 2.0)
    }

    @Test
    fun workoutAndLocomotionAreExcludedAndPreserveClockAlignment() {
        // Slot 0 (00:00..00:15): calm desk
        // Slot 1 (00:15..00:30): recorded workout (running at 162 bpm) -> MUST be null / empty slot
        // Slot 2 (00:30..00:45): brisk walk (activityClass = 1, cadence = 110) -> MUST be null / empty slot
        // Slot 3 (00:45..01:00): calm desk
        val s0 = makeWakingSegment(anchorSec, 900, hrBpm = 66, rsaAmpMs = 120.0)
        val s1 = makeWakingSegment(anchorSec + 900, 900, hrBpm = 162, rsaAmpMs = 10.0, motionG = 0.02f)
        val s2 = makeWakingSegment(anchorSec + 1800, 900, hrBpm = 118, rsaAmpMs = 15.0, motionG = 0.03f, activityClass = 1, stepCadence = 110)
        val s3 = makeWakingSegment(anchorSec + 2700, 900, hrBpm = 67, rsaAmpMs = 115.0)

        val res = HrvAndStressEngine.computeDaytimeStressSeries(
            wakingSamples = s0 + s1 + s2 + s3,
            anchorEpochSec = anchorSec,
            nocturnalRhrBpm = 55.0,
            nocturnalHrvMs = 75.0,
            workoutRanges = listOf((anchorSec + 900)..(anchorSec + 1799))
        )
        assertNotNull(res.dayMeanScore)
        assertTrue("Run + walk must NOT inflate calm day mean (< 1.0), got ${res.dayMeanScore}", res.dayMeanScore!! < 1.0)
        assertEquals("Низкий", res.dayLevelRu)

        val slots = res.bucketsCsv.split(",")
        assertEquals("Must preserve 4 clock-aligned slots (2 gaps in middle)", 4, slots.size)
        assertTrue("Slot 0 must be scored", slots[0].isNotEmpty())
        assertEquals("Slot 1 (workout) must be empty", "", slots[1])
        assertEquals("Slot 2 (walking) must be empty", "", slots[2])
        assertTrue("Slot 3 (post-walk calm) must stay at slot index 3", slots[3].isNotEmpty())
    }

    @Test
    fun shortFragmentUnderThreeMinutesIsIgnored() {
        val brief = makeWakingSegment(anchorSec, 60, hrBpm = 90, rsaAmpMs = 15.0)
        val score = HrvAndStressEngine.computeDaytimeWindowStress(
            samples = brief,
            personalRhrBpm = 55.0,
            personalHrvMs = 75.0
        )
        assertNull("60s fragment must be rejected (min 180s stationary required)", score)
    }

    @Test
    fun sub60BpmCalmDaytimeStillExtractsContiguousRmssd() {
        // Athletic user at 54 bpm (RR ~1111 ms -> ~1 in 10 seconds legitimately has empty rrMs).
        val samples = makeWakingSegment(anchorSec, 600, hrBpm = 54, rsaAmpMs = 140.0)
        assertTrue("Sanity check: 54 bpm stream must contain empty-RR seconds", samples.any { it.rrMs.isEmpty() })
        val beats = HrvAndStressEngine.extractCleanDaytimeNn(samples, quietMotionG = 0.08f)
        val rmssd = HrvAndStressEngine.computeRmssd(beats)
        assertNotNull("Calm 54 bpm user must yield valid daytime RMSSD", rmssd)
        assertTrue("Physiological RSA at 54 bpm must not be crushed (> 40 ms), got $rmssd", rmssd!! > 40.0)
    }

    @Test
    fun rollingPriorDaytimeBaselineOverridesNocturnalFallback() {
        // User whose natural seated HR is 78 bpm (even though sleeping RHR is 55 bpm).
        val samples = makeWakingSegment(anchorSec, 900, hrBpm = 78, rsaAmpMs = 90.0)
        val withPrior = HrvAndStressEngine.computeDaytimeStressSeries(
            wakingSamples = samples + makeWakingSegment(anchorSec + 900, 900, hrBpm = 79, rsaAmpMs = 88.0),
            anchorEpochSec = anchorSec,
            nocturnalRhrBpm = 55.0,
            nocturnalHrvMs = 75.0,
            priorDaytimeRestHrs = listOf(78.0, 77.5, 79.0, 78.2),
            priorDaytimeRestRmssds = listOf(45.0, 48.0, 44.0, 46.0)
        )
        assertNotNull(withPrior.dayMeanScore)
        assertTrue("At personal daytime baseline (78 bpm), stress should be Low (< 1.0), got ${withPrior.dayMeanScore}", withPrior.dayMeanScore!! < 1.0)
    }
}
