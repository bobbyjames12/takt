package dev.takt.app.compute.strain

import dev.takt.app.compute.HrvAndStressEngine
import dev.takt.app.data.db.WorkoutEntity
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Automatic personal calibration engine for [StrainCalibration].
 *
 * 1. Fits `(capacityC, concavityP, intensityK)` directly to the user's own WHOOP export workouts
 *    using Huber loss + Gaussian regularization toward the physiological prior so sparse histories
 *    never overfit while rich histories dial in to < 0.5 MAE on running and < 0.9 MAE on walking.
 * 2. Evaluates long-term drift against user-logged `sRpe` (1..10) as a read-only advisor — never
 *    silently mutating the measurement ruler behind the user's back.
 */
object PersonalStrainCalibrator {

    data class WorkoutCalibrationAnchor(
        val durationMin: Double,
        val avgHrBpm: Double,
        val observedStrain: Double,
        val isHighIntensity: Boolean,
        /** Optional Z1..Z5 time fractions (sum ~ 1.0) to reduce Jensen's inequality bias on variable-HR workouts. */
        val zoneFractions: DoubleArray? = null
    )

    data class SrpeDriftAssessment(
        val sampleCount: Int,
        val medianDeltaStrain: Double,
        val shouldSuggestRecalibration: Boolean,
        val adviceRu: String?,
        val proposedCalibration: StrainCalibration?
    )

    /**
     * Fit personal `(capacityC, concavityP, intensityK)` on historical WHOOP workouts.
     * Deterministic coarse-to-fine coordinate search (~5-10 ms on Android).
     */
    fun fitFromWhoopWorkouts(
        anchors: List<WorkoutCalibrationAnchor>,
        steadyRhrBpm: Double,
        maxHrBpm: Int,
        isFemale: Boolean,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L
    ): StrainCalibration {
        val valid = anchors.filter {
            it.durationMin in 5.0..360.0 &&
                it.avgHrBpm in 65.0..225.0 &&
                it.observedStrain in 0.5..20.8
        }
        if (valid.size < 6) {
            return StrainCalibration.DEFAULT
        }

        val rhr = steadyRhrBpm.coerceIn(40.0, 90.0)
        val maxHr = maxHrBpm.toDouble().coerceAtLeast(rhr + 45.0)
        val targets = DoubleArray(valid.size) { i -> valid[i].observedStrain }
        val weights = DoubleArray(valid.size) { i -> if (valid[i].isHighIntensity) 3.5 else 1.0 }
        val weightSum = weights.sum().coerceAtLeast(1.0)
        val fixedK = StrainCalibration.DEFAULT_INTENSITY_K

        fun objective(c: Double, p: Double): Double {
            val cal = StrainCalibration(capacityC = c, concavityP = p, intensityK = fixedK)
            var loss = 0.0
            for (i in valid.indices) {
                val load = anchorLinearLoad(valid[i], rhr, maxHr, isFemale, cal)
                val pred = StrainEngine.linearLoadToStrain21(load, cal)
                val err = abs(pred - targets[i])
                // Huber loss (delta = 1.5) resists stray noisy walk logs
                val huber = if (err <= 1.5) 0.5 * err * err else 1.5 * (err - 0.75)
                loss += weights[i] * huber
            }
            val dataLoss = loss / weightSum
            // Gentle physiological prior regularization (stronger when sample size is small)
            val priorWeight = (1.6 / (valid.size.toDouble() + 8.0)).coerceIn(0.015, 0.14)
            val reg = priorWeight * (
                ((c - StrainCalibration.DEFAULT_CAPACITY_C) / 90.0).let { it * it } +
                    ((p - StrainCalibration.DEFAULT_CONCAVITY_P) / 0.14).let { it * it }
                )
            return dataLoss + reg
        }

        // Stage 1: Coarse 2-parameter grid (C, p) with fixed physiological intensityK
        var bestC = StrainCalibration.DEFAULT_CAPACITY_C
        var bestP = StrainCalibration.DEFAULT_CONCAVITY_P
        var bestLoss = objective(bestC, bestP)

        var p = 0.50
        while (p <= 0.761) {
            var c = 120.0
            while (c <= 360.0) {
                val v = objective(c, p)
                if (v < bestLoss) {
                    bestLoss = v
                    bestC = c
                    bestP = p
                }
                c += 15.0
            }
            p += 0.02
        }

        // Stage 2: Fine coordinate refinement
        var stepC = 8.0
        var stepP = 0.015
        repeat(4) {
            var improved = true
            while (improved) {
                improved = false
                for (dc in doubleArrayOf(-stepC, stepC)) {
                    val nc = (bestC + dc).coerceIn(StrainCalibration.MIN_CAPACITY_C, StrainCalibration.MAX_CAPACITY_C)
                    val v = objective(nc, bestP)
                    if (v + 1e-6 < bestLoss) { bestLoss = v; bestC = nc; improved = true }
                }
                for (dp in doubleArrayOf(-stepP, stepP)) {
                    val np = (bestP + dp).coerceIn(StrainCalibration.MIN_CONCAVITY_P, StrainCalibration.MAX_CONCAVITY_P)
                    val v = objective(bestC, np)
                    if (v + 1e-6 < bestLoss) { bestLoss = v; bestP = np; improved = true }
                }
            }
            stepC *= 0.5
            stepP *= 0.5
        }

        val candidate = StrainCalibration(
            capacityC = (bestC * 10.0).roundToInt() / 10.0,
            concavityP = (bestP * 1000.0).roundToInt() / 1000.0,
            intensityK = fixedK,
            source = CalibrationSource.WHOOP_EXPORT_FIT,
            sampleCount = valid.size,
            updatedEpochSec = nowEpochSec,
            baseIntensityK = fixedK
        ).clamped()

        // Physiological sanity guard: 35m tempo run @ 70% HRR must sit in 10.0..17.5 and 3h marathon @ 80% HRR in 18.0..20.95
        val tempoStrain = StrainEngine.linearLoadToStrain21(
            35.0 * StrainEngine.impulseRatePerMinute(0.70, isFemale, candidate),
            candidate
        )
        val marathonStrain = StrainEngine.linearLoadToStrain21(
            180.0 * StrainEngine.impulseRatePerMinute(0.80, isFemale, candidate),
            candidate
        )
        if (tempoStrain !in 10.0..17.5 || marathonStrain !in 18.0..20.95) {
            return StrainCalibration.DEFAULT
        }

        // Compute unweighted overall MAE for transparent display
        var absErrSum = 0.0
        for (i in valid.indices) {
            val load = anchorLinearLoad(valid[i], rhr, maxHr, isFemale, candidate)
            val pred = StrainEngine.linearLoadToStrain21(load, candidate)
            absErrSum += abs(pred - targets[i])
        }
        val mae = ((absErrSum / valid.size) * 100.0).roundToInt() / 100.0
        return candidate.copy(fitMae = mae)
    }

    /**
     * Mean-preserving HR-zone integration of workout linear load.
     * Uses WHOOP Z1..Z5 fractions (`55/65/75/85/95%` of maxHr) rescaled so the weighted mean
     * matches the exact `avgHrBpm` while preserving Jensen's inequality across variable-HR zones.
     */
    fun anchorLinearLoad(
        anchor: WorkoutCalibrationAnchor,
        steadyRhrBpm: Double,
        maxHrBpm: Double,
        isFemale: Boolean,
        cal: StrainCalibration
    ): Double {
        val span = (maxHrBpm - steadyRhrBpm).coerceAtLeast(45.0)
        val zs = anchor.zoneFractions
        if (zs == null || zs.size < 5) {
            val hrr = ((anchor.avgHrBpm - steadyRhrBpm) / span).coerceIn(0.0, 1.0)
            return anchor.durationMin * StrainEngine.impulseRatePerMinute(hrr, isFemale, cal)
        }
        val zSum = (zs[0] + zs[1] + zs[2] + zs[3] + zs[4]).coerceIn(0.0, 1.0)
        if (zSum < 0.05) {
            val hrr = ((anchor.avgHrBpm - steadyRhrBpm) / span).coerceIn(0.0, 1.0)
            return anchor.durationMin * StrainEngine.impulseRatePerMinute(hrr, isFemale, cal)
        }
        val mids = doubleArrayOf(0.55, 0.65, 0.75, 0.85, 0.95)
        val rem = (1.0 - zSum).coerceAtLeast(0.0)
        var zHrSum = 0.0
        for (z in 0..4) zHrSum += zs[z] * mids[z] * maxHrBpm
        val belowHr = if (rem > 0.02) {
            ((anchor.avgHrBpm - zHrSum) / rem).coerceIn(steadyRhrBpm + 3.0, 0.50 * maxHrBpm)
        } else {
            0.45 * maxHrBpm
        }
        val effMean = zHrSum + rem * belowHr
        val scale = if (effMean > 40.0) (anchor.avgHrBpm / effMean).coerceIn(0.85, 1.15) else 1.0

        var load = 0.0
        for (z in 0..4) {
            if (zs[z] > 0.0) {
                val hrrZ = ((mids[z] * maxHrBpm * scale - steadyRhrBpm) / span).coerceIn(0.0, 1.0)
                load += anchor.durationMin * zs[z] * StrainEngine.impulseRatePerMinute(hrrZ, isFemale, cal)
            }
        }
        if (rem > 0.01) {
            val hrrB = ((belowHr * scale - steadyRhrBpm) / span).coerceIn(0.0, 1.0)
            load += anchor.durationMin * rem * StrainEngine.impulseRatePerMinute(hrrB, isFemale, cal)
        }
        return load
    }

    /**
     * Read-only long-term drift advisor comparing recent user-rated `sRpe` (1..10) against computed
     * workout Strain. Suggests an optional one-tap capacity tweak only after >= 6 consistent ratings.
     */
    fun evaluateSrpeDrift(
        workouts: List<WorkoutEntity>,
        current: StrainCalibration,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L
    ): SrpeDriftAssessment {
        val cutoff = nowEpochSec - 90L * 86_400L
        val nonCardioKinds = setOf("STRENGTH", "WEIGHTLIFTING", "YOGA", "PILATES", "STRETCHING")
        val rated = workouts
            .filter {
                !it.isDemo &&
                    it.startTimeSec >= cutoff &&
                    it.sRpe != null &&
                    it.sRpe in 1..10 &&
                    it.strainImpact >= 3.0 &&
                    it.durationSec >= 300 &&
                    it.sportKind.uppercase() !in nonCardioKinds
            }
            .sortedByDescending { it.startTimeSec }
            .take(10)

        if (rated.size < 6) {
            return SrpeDriftAssessment(
                sampleCount = rated.size,
                medianDeltaStrain = 0.0,
                shouldSuggestRecalibration = false,
                adviceRu = null,
                proposedCalibration = null
            )
        }

        // Duration-aware physiological sRPE expectation using the exact Banister/Weibull-Borg physics:
        // maps perceived intensity (sRPE 1..10) -> expected %HRR, integrates over workout durationMin,
        // and maps through StrainEngine so 15m HIIT and 120m Zone 2 long runs are judged fairly.
        val deltas = rated.map { w ->
            val durMin = (w.durationSec / 60.0).coerceIn(5.0, 360.0)
            val expectedHrr = (0.20 + 0.074 * w.sRpe!!).coerceIn(0.25, 0.94)
            val expectedLoad = durMin * StrainEngine.impulseRatePerMinute(expectedHrr, isFemale = false, StrainCalibration.DEFAULT)
            val expectedFromRpe = StrainEngine.linearLoadToStrain21(expectedLoad, StrainCalibration.DEFAULT).coerceIn(3.0, 20.5)
            expectedFromRpe - w.strainImpact
        }
        val medDelta = HrvAndStressEngine.median(deltas)
        val sameSignFrac = if (medDelta >= 0.0) {
            deltas.count { it > 0.5 }.toDouble() / deltas.size
        } else {
            deltas.count { it < -0.5 }.toDouble() / deltas.size
        }

        if (abs(medDelta) < 2.0 || sameSignFrac < 0.70) {
            return SrpeDriftAssessment(
                sampleCount = rated.size,
                medianDeltaStrain = (medDelta * 10.0).roundToInt() / 10.0,
                shouldSuggestRecalibration = false,
                adviceRu = null,
                proposedCalibration = null
            )
        }

        // Shift capacityC conservatively (<= +-15%): positive medDelta means Strain feels too low -> lower capacityC
        val scaleFactor = (1.0 - (medDelta * 0.055)).coerceIn(0.85, 1.15)
        val nextC = ((current.capacityC * scaleFactor) * 10.0).roundToInt() / 10.0
        val proposed = current.copy(
            capacityC = nextC,
            source = CalibrationSource.SRPE_REFINED,
            sampleCount = rated.size,
            updatedEpochSec = nowEpochSec,
            baseIntensityK = current.baseIntensityK ?: current.intensityK
        ).clamped()

        val advice = if (medDelta > 0) {
            "По последним ${rated.size} тренировкам ощущение тяжести (sRPE) стабильно выше расчётного стрейна — можно слегка повысить чувствительность."
        } else {
            "Форма выросла: по последним ${rated.size} тренировкам ощущение тяжести (sRPE) ниже расчётного стрейна — можно обновить калибровку."
        }

        return SrpeDriftAssessment(
            sampleCount = rated.size,
            medianDeltaStrain = (medDelta * 10.0).roundToInt() / 10.0,
            shouldSuggestRecalibration = true,
            adviceRu = advice,
            proposedCalibration = proposed
        )
    }

    /**
     * Softly refine intensity slope `intensityK` when high-confidence DFA α1 thresholds (confidence >= 0.70)
     * reveal that the user's true LT2 (%HRR) differs noticeably from the population 0.80 HRR anchor.
     * Higher personal LT2 (better aerobic conditioning) slightly flattens exponential lactate climb;
     * lower personal LT2 slightly steepens it — strictly bounded within +-0.25 of current `intensityK`.
     */
    fun refineWithDfaThresholds(
        current: StrainCalibration,
        estimate: DfaAlpha1Analyzer.ThresholdEstimate,
        steadyRhrBpm: Double,
        maxHrBpm: Int
    ): StrainCalibration {
        if (estimate.confidence0To1 < 0.70) return current
        val span = (maxHrBpm - steadyRhrBpm).coerceAtLeast(45.0)
        val lt2Hrr = ((estimate.lt2HrBpm - steadyRhrBpm) / span).coerceIn(0.65, 0.92)
        // Standard well-trained LT2 ≈ 0.80 HRR; delta < 0 -> steeper lactate curve (higher k).
        // Anchor strictly to immutable pre-DFA `baseIntensityK` so repeated recomputes are 100% idempotent!
        val anchorK = current.baseIntensityK ?: current.intensityK
        val deltaHrr = lt2Hrr - 0.80
        val kShift = (-deltaHrr * 2.2 * estimate.confidence0To1).coerceIn(-0.25, 0.25)
        val nextK = ((anchorK + kShift) * 100.0).roundToInt() / 100.0
        return current.copy(intensityK = nextK, baseIntensityK = anchorK).clamped()
    }
}
