package dev.takt.app.compute.strain

import dev.takt.app.compute.HrvAndStressEngine
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Advanced longitudinal training load model (Foster Training Monotony, Banister Fitness-Fatigue
 * balance, and Readiness-Adjusted Physiological Cost).
 *
 * Keeps TWO clean quantities under the hood:
 *  1. Objective Strain (`0..21`): strictly compares what work you performed across time.
 *  2. Effective Fatigue Cost (`objectiveLoad * costMultiplier`): adjusts acute fatigue (`ATL`)
 *     for poor Recovery, circadian jetlag, or prodromal illness so tomorrow's target protects you.
 */
object TrainingLoadBalancer {

    /**
     * Compute Readiness-Adjusted Fatigue Cost multiplier in [0.90 .. 1.35].
     * Circadian misalignment is already reflected once in [recoveryScorePct] and is NOT triple-counted here.
     */
    fun computeCostMultiplier(
        recoveryScorePct: Int?,
        @Suppress("UNUSED_PARAMETER") circadianPenaltyPct: Int = 0,
        illnessRisk0To1: Double = 0.0
    ): Double {
        var mult = 1.0
        val validRec = recoveryScorePct?.takeIf { it in 1..99 }
        if (validRec != null) {
            when {
                validRec < 50 -> mult += (50 - validRec) * 0.0045 // up to +0.22 at Rec=1%
                validRec >= 80 && illnessRisk0To1 < 0.25 -> mult -= 0.07
            }
        }
        if (illnessRisk0To1 >= 0.45) {
            mult += illnessRisk0To1 * 0.22
        }
        return mult.coerceIn(0.90, 1.35)
    }

    /**
     * Foster 7-day Training Monotony = mean(7d linear loads) / max(SD(7d linear loads), floor).
     * Returns null when fewer than 5 days are available; returns 0.0 when weekly average load
     * sits in the everyday walking / light-activity band (< Strain 9.0) so normal daily walks never
     * trigger false overtraining monotony alerts.
     */
    fun computeMonotony7d(
        recent7dLinearLoads: List<Double>,
        calibration: StrainCalibration = StrainCalibration.DEFAULT
    ): Double? {
        if (recent7dLinearLoads.size < 5) return null
        val window = recent7dLinearLoads.takeLast(7).map { it.coerceAtLeast(0.0) }
        val mean = window.average()
        val activeThreshold = StrainEngine.strain21ToLinearLoad(9.0, calibration)
        if (mean < activeThreshold) return 0.0
        val sdFloor = StrainEngine.strain21ToLinearLoad(3.0, calibration).coerceAtLeast(8.0)
        val sd = (HrvAndStressEngine.stddev(window) ?: sdFloor).coerceAtLeast(sdFloor)
        val mono = (mean / sd).coerceIn(0.0, 5.0)
        return (mono * 100.0).roundToInt() / 100.0
    }

    /**
     * Enhanced adaptive strain target corridor integrating Recovery, Fitness-Fatigue balance,
     * Foster Monotony, HRR60 vagal drop, HRV-CV instability, illness warning, and polarization.
     * When [recoveryScorePct] is null (`NO_NIGHT_DATA`), anchors neutrally at 67%.
     */
    fun computeAdaptiveTargetV2(
        recoveryScorePct: Int?,
        ctl: Double,
        atl: Double,
        acwr: Double,
        primaryGoal: String,
        trainingFrequency: String = "EVERY_OTHER_DAY",
        yesterdayStrain: Double = 0.0,
        trainingMonotony: Double? = null,
        hrr60DeltaBpm: Double? = null,
        hrv7dCvPct: Double? = null,
        illnessRisk0To1: Double = 0.0
    ): Pair<Double, Double> {
        val effectiveRec = recoveryScorePct?.takeIf { it in 1..99 } ?: 67
        val baseCenter = 4.0 + 12.5 * (effectiveRec / 100.0).pow(1.10)
        val ctlShift = ((ctl - 8.0) * 0.25).coerceIn(-1.5, 2.5)

        // Fitness-Fatigue balance (CTL - ATL on Borg scale) complements ACWR without denominator blowups
        val tsbShift = ((ctl - atl) * 0.35).coerceIn(-2.0, 1.2)
        val acwrShift = when {
            acwr > 1.50 -> -2.8
            acwr > 1.30 -> -1.5
            acwr < 0.75 && effectiveRec >= 67 -> 0.8
            else -> 0.0
        }
        val loadBalanceShift = if (acwr > 1.30) minOf(acwrShift, tsbShift) else (0.5 * acwrShift + 0.5 * tsbShift)

        val goalShift = when (primaryGoal) {
            "RECOVERY" -> -1.5
            "WEIGHT_LOSS" -> 0.0
            "PEAK" -> 1.2
            else -> 0.4
        }
        val polarizationShift = if (yesterdayStrain >= 13.0) {
            when (trainingFrequency) {
                "DAILY" -> -2.2
                "EVERY_OTHER_DAY" -> -1.5
                "LOW" -> -2.0
                "ATHLETE" -> -0.8
                else -> -1.5
            }
        } else 0.0

        // Foster Training Monotony > 2.0: force an easy recovery day to break monotonous overload
        val monotonyShift = when {
            trainingMonotony != null && trainingMonotony >= 2.3 -> -2.4
            trainingMonotony != null && trainingMonotony >= 2.0 -> -1.6
            else -> 0.0
        }
        // Depressed HRR60 or unstable 7d HRV-CV pulls target down
        val hrrShift = if (hrr60DeltaBpm != null && hrr60DeltaBpm <= -6.0) -1.2 else 0.0
        val cvShift = if (hrv7dCvPct != null && hrv7dCvPct >= 9.0) -1.0 else 0.0
        val illnessShift = if (illnessRisk0To1 >= 0.55) -4.0 else 0.0

        val center = (
            baseCenter + ctlShift + loadBalanceShift + goalShift +
                polarizationShift + monotonyShift + hrrShift + cvShift + illnessShift
            ).coerceIn(4.5, 18.5)
        val tMin = ((center - 2.0).coerceIn(3.0, 16.5) * 10.0).roundToInt() / 10.0
        val tMax = ((center + 2.0).coerceIn(tMin + 2.5, 20.5) * 10.0).roundToInt() / 10.0
        return tMin to tMax
    }
}
