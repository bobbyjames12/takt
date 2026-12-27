package dev.takt.app.compute.strain

import dev.takt.app.compute.AlgorithmParams
import dev.takt.app.compute.OneHzSample
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * Verification suite for Strain v2 (100% GPS/speed-independent):
 *  - Post-workout HRR60 / HRR120 extraction & stop-activity gating
 *  - Foster Training Monotony & Readiness-Adjusted Physiological Cost (pure objective Strain vs fatigue ATL)
 *  - Wear-site-normalized IMU Mechanical / Impact Load
 *  - Strictly-gated DFA α1 (< 5% RR artifact gate) & LT1/LT2 threshold estimation
 */
class StrainV2EngineTest {

    @Test
    fun postWorkoutHrr60AndHrr120ExtractCleanDropAndRejectContinuedRunning() {
        val endSec = 1_798_200_000L
        // User finishes run at 165 bpm, stops moving, HR drops to 133 bpm @ +60s (HRR60=32) and 115 bpm @ +120s (HRR120=50)
        val stopped = (-30L..150L).map { dt ->
            val hr = when {
                dt <= 0L -> 165.0
                dt <= 60L -> 165.0 - (32.0 * dt / 60.0)
                dt <= 120L -> 133.0 - (18.0 * (dt - 60L) / 60.0)
                else -> 115.0
            }
            val loco = if (dt <= 0L) 1.0 else 0.1
            SignalConditioner.ConditionedSecond(endSec + dt, hr, 0.2, 0.14, loco, isAsleep = false, isBridged = false)
        }
        val res = PostWorkoutHrrAnalyzer.analyze(endSec, stopped, restingHrBpm = 60.0)
        assertNotNull(res)
        assertEquals(32, res!!.hrr60Bpm!!, 2)
        assertEquals(50, res.hrr120Bpm!!, 2)

        // If user kept running at 164 bpm after watch auto-stop (locomotor=1.0, HR flat), must reject!
        val keptRunning = (-30L..150L).map { dt ->
            SignalConditioner.ConditionedSecond(endSec + dt, 164.0, 0.9, 0.62, 1.0, isAsleep = false, isBridged = false)
        }
        assertNull("Continued running past end timestamp must not record bogus HRR60=0", PostWorkoutHrrAnalyzer.analyze(endSec, keptRunning, 60.0))
    }

    @Test
    fun readinessAdjustedCostRaisesAtlWithoutAlteringObjectiveStrainAndMonotonyLowersTarget() {
        val t0 = 1_798_210_000L
        val params = AlgorithmParams(maxHrBpm = 193, wearSite = WhoopWearSite.RIGHT_WRIST)
        val runDay = List(35 * 60) { i ->
            SignalConditioner.ConditionedSecond(t0 + i, 155.0, 0.85, 0.59, 1.0, isAsleep = false, isBridged = false)
        } + List(10 * 3600) { i ->
            SignalConditioner.ConditionedSecond(t0 + 35 * 60 + i, 74.0, 0.03, 0.02, 0.0, isAsleep = false, isBridged = false)
        }

        val wellRecovered = StrainEngine.computeDailyStrain1Hz(
            conditionedWaking = runDay,
            restingHrBpm = 60.0,
            params = params,
            recoveryScorePct = 88,
            prevCtl = 10.0,
            prevAtl = 10.0
        )
        val depleted = StrainEngine.computeDailyStrain1Hz(
            conditionedWaking = runDay,
            restingHrBpm = 60.0,
            params = params,
            recoveryScorePct = 24,
            circadianPenaltyPct = 10,
            illnessRisk0To1 = 0.60,
            prevCtl = 10.0,
            prevAtl = 10.0
        )

        assertEquals(
            "Objective Strain score must remain identical regardless of morning Recovery",
            wellRecovered.score0To21,
            depleted.score0To21,
            0.01
        )
        assertTrue(
            "Effective fatigue cost on depleted morning (${depleted.effectiveStrainCost}) must exceed well-recovered (${wellRecovered.effectiveStrainCost})",
            depleted.effectiveStrainCost!! > wellRecovered.effectiveStrainCost!! + 1.0
        )
        assertTrue(
            "Acute fatigue ATL must rise faster when training depleted (${depleted.atlLoad} > ${wellRecovered.atlLoad})",
            depleted.atlLoad!! > wellRecovered.atlLoad!!
        )

        // Foster Training Monotony: 7 nearly identical hard days -> Monotony > 2.0 -> lowers adaptive target
        val steadyLoad = StrainEngine.strain21ToLinearLoad(13.0)
        val monoHigh = TrainingLoadBalancer.computeMonotony7d(List(7) { steadyLoad })
        assertNotNull(monoHigh)
        assertTrue("7 identical hard days must trigger Foster Monotony > 2.0, got $monoHigh", monoHigh!! > 2.0)

        val normalTarget = TrainingLoadBalancer.computeAdaptiveTargetV2(75, 11.0, 11.0, 1.0, "FITNESS", trainingMonotony = 1.2)
        val monotonousTarget = TrainingLoadBalancer.computeAdaptiveTargetV2(75, 11.0, 11.0, 1.0, "FITNESS", trainingMonotony = monoHigh)
        assertTrue(
            "High Foster Monotony must pull target down (${monotonousTarget.second} < ${normalTarget.second})",
            monotonousTarget.second < normalTarget.second - 1.0
        )
    }

    @Test
    fun imuMechanicalLoadRespectsRightWristAndSeparatesDeskFromWalkAndRun() {
        val t0 = 1_798_220_000L
        val rightProfile = WhoopWearSite.RIGHT_WRIST.profile()

        // 4h desk work on right wrist with frequent mouse/typing flicks (activityClass=0)
        val desk = List(4 * 3600) { i ->
            OneHzSample(t0 + i, 74, motionG = if (i % 30 == 0) 0.18f else 0.03f, activityClass = 0, stepCadence = 0)
        }
        val deskMech = MechanicalLoadAnalyzer.computeDailyMechanicalLoad(desk, rightProfile)
        assertTrue("Right-wrist desk gestures must score <= 5 mechanical load, got $deskMech", deskMech <= 5)

        // 30m brisk walk (motionG ~ 0.36, cadence 112, activityClass=1)
        val walk = List(1800) { i ->
            OneHzSample(t0 + i, 112, motionG = 0.36f + (if (i % 2 == 0) 0.05f else -0.05f), activityClass = 1, stepCadence = 112)
        }
        val walkMech = MechanicalLoadAnalyzer.computeWorkoutMechanicalLoad(walk, rightProfile)

        // 35m hard run (motionG ~ 1.15, cadence 176, activityClass=2)
        val run = List(2100) { i ->
            OneHzSample(t0 + i, 160, motionG = 1.15f + (if (i % 2 == 0) 0.25f else -0.25f), activityClass = 2, stepCadence = 176)
        }
        val runMech = MechanicalLoadAnalyzer.computeWorkoutMechanicalLoad(run, rightProfile)

        assertTrue("Walk mechanical load ($walkMech) must clearly exceed desk ($deskMech)", walkMech in 12..40)
        assertTrue("Run mechanical load ($runMech) must clearly exceed walk ($walkMech)", runMech > walkMech + 20)
    }

    @Test
    fun dfaAlpha1ComputesExactFractalScalingEnforces5PctGateAndEstimatesLt1Lt2() {
        val rng = Random(12345)
        // 1. White noise RR (1200 beats) -> exact canonical Peng/Kubios DFA1(n=4..16) asymptotic value is 0.589
        val white = DoubleArray(1200) { 400.0 + (rng.nextDouble() - 0.5) * 40.0 }
        val alphaWhite = DfaAlpha1Analyzer.computeAlpha1(white)
        assertNotNull(alphaWhite)
        assertTrue("White noise Peng DFA1(n=4..16) must sit near 0.59 (0.48..0.68), got $alphaWhite", alphaWhite!! in 0.48..0.68)

        // 2. Strongly correlated AR(1) RR (phi = 0.85) -> DFA α1 > 0.90 (aerobic correlated signature)
        val correlated = DoubleArray(1200)
        var x = 0.0
        for (i in correlated.indices) {
            x = 0.85 * x + (rng.nextDouble() - 0.5) * 18.0
            correlated[i] = 520.0 + x
        }
        val alphaCorr = DfaAlpha1Analyzer.computeAlpha1(correlated)
        assertNotNull(alphaCorr)
        assertTrue("Correlated RR DFA α1 must exceed 0.88, got $alphaCorr", alphaCorr!! > 0.88)

        // 3. Hard < 5% artifact gate: inject 8% ectopic RR beats into a 2-min workout window -> MUST return 0 clean windows
        val t0 = 1_798_230_000L
        val dirtySamples = List(130) { i ->
            val bad = (i % 10 == 0) // 10% bad beats (> 5% gate!)
            val rr = if (bad) 950 else 430 // 430ms ≈ 140 bpm; 950ms is massive missed-beat artifact
            OneHzSample(t0 + i, hrBpm = 140, rrMs = listOf(rr, rr))
        }
        assertTrue(
            "Window with 10% RR artifacts must be strictly rejected by <5% DFA gate",
            DfaAlpha1Analyzer.extractCleanWindows(dirtySamples).isEmpty()
        )

        // 4. Clean multi-window LT1/LT2 estimation: planted α1(HR) = 0.75 at HR=145 (LT1) and 0.50 at HR=165 (LT2)
        //    slope = -0.25 / 20 = -0.0125 per bpm, intercept = 0.75 + 0.0125*145 = 2.5625
        val cleanWindows = (0 until 18).map { idx ->
            val hr = 128.0 + idx * 2.5
            val a1 = (2.5625 - 0.0125 * hr + ((idx % 3) - 1) * 0.015).coerceIn(0.30, 1.30)
            DfaAlpha1Analyzer.Alpha1Window(t0 + idx * 120L, hr, a1, artifactFraction = 0.01, cleanBeatCount = 260)
        }
        val est = DfaAlpha1Analyzer.estimateThresholds(cleanWindows, restingHrBpm = 60.0, maxHrBpm = 193)
        assertNotNull(est)
        assertTrue("Estimated LT1 (${est!!.lt1HrBpm}) must match planted 145 ± 3 bpm", abs(est.lt1HrBpm - 145) <= 3)
        assertTrue("Estimated LT2 (${est.lt2HrBpm}) must match planted 165 ± 3 bpm", abs(est.lt2HrBpm - 165) <= 3)
        assertTrue("Clean multi-window fit must have high confidence >= 0.70, got ${est.confidence0To1}", est.confidence0To1 >= 0.70)

        // Verify bounded calibration refinement from DFA thresholds
        val refined = PersonalStrainCalibrator.refineWithDfaThresholds(StrainCalibration.DEFAULT, est, 60.0, 193)
        assertTrue(
            "DFA refinement must keep intensityK cleanly bounded within +-0.25 of current",
            abs(refined.intensityK - StrainCalibration.DEFAULT_INTENSITY_K) <= 0.25
        )
    }

    private fun assertEquals(expected: Int, actual: Int, delta: Int) {
        assertTrue("Expected $expected ± $delta, got $actual", abs(expected - actual) <= delta)
    }
}
