package dev.takt.app.compute.strain

import dev.takt.app.compute.AlgorithmParams
import dev.takt.app.compute.RecoveryAndStrainEngine
import dev.takt.app.compute.StrainResult
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.tanh

/**
 * Unified, personally calibrated cardiovascular Strain engine.
 *
 * Physics & Mathematical Properties:
 *  1. Integrates instantaneous cardiovascular impulse at 1Hz resolution (eliminating 1-minute
 *     Jensen-inequality underestimation on interval runs):
 *       h(t) = clamp((HR(t) - steadyRHR) / (maxHR - steadyRHR), 0, 1)
 *       r(h) = h * aSex * exp(kSex * h)                 [linear load / minute]
 *  2. Motion-Aware Autonomic Gate (beats WHOOP on sedentary stimulant/stress days while preserving
 *     100% of walking, Zone 1-2 aerobic base, cycling, strength, and running):
 *       - Above aerobic onset (h >= 0.42) or inside a logged workout: activeWeight = 1.0
 *       - Below h < 0.42 outside workouts: blends locomotorConfidence (Gen5 activityClass/cadence +
 *         wear-site-normalized 30s median motionG) with smooth HR-intensity ramp.
 *       - Stationary fraction (1 - activeWeight) contributes a gentle waking metabolic baseline +
 *         attenuated autonomic excess above personal quiet-sitting HRR (routing desk stress/espresso
 *         into Stress rather than fake Strain).
 *  3. Strictly concave, C∞-invertible Weibull-Borg 0..21 scale:
 *       S(L) = 21 * (1 - exp(-(L / C)^p))
 *       L(S) = C * (-ln(1 - S / 21))^(1 / p)
 *     Exact inversion guarantees scale-invariant linear-load EWMA for CTL / ATL / ACWR.
 */
object StrainEngine {

    private const val FEMALE_K_RATIO = 1.67 / 1.92
    private const val MALE_A = 0.64
    private const val FEMALE_A = 0.86
    private const val STATIONARY_METABOLIC_FLOOR_PER_MIN = 0.014
    private const val STATIONARY_AUTONOMIC_EXCESS_WEIGHT = 0.12

    data class WorkoutTimeWindow(
        val startSec: Long,
        val endSec: Long
    )

    /** Instantaneous linear cardiovascular load rate (per minute) at normalized reserve `hrr` in [0..1]. */
    fun impulseRatePerMinute(
        hrr: Double,
        isFemale: Boolean,
        calibration: StrainCalibration = StrainCalibration.DEFAULT
    ): Double {
        val h = hrr.coerceIn(0.0, 1.0)
        if (h <= 0.0) return 0.0
        val cal = calibration.clamped()
        val a = if (isFemale) FEMALE_A else MALE_A
        val k = if (isFemale) cal.intensityK * FEMALE_K_RATIO else cal.intensityK
        return h * a * exp(k * h)
    }

    /** Exact Weibull-Borg mapping from linear cardiovascular load -> 0.0 .. 21.0 WHOOP-compatible scale. */
    fun linearLoadToStrain21(
        linearLoad: Double,
        calibration: StrainCalibration = StrainCalibration.DEFAULT
    ): Double {
        if (!linearLoad.isFinite() || linearLoad <= 0.0) return 0.0
        val cal = calibration.clamped()
        val ratio = (linearLoad / cal.capacityC).coerceAtLeast(0.0)
        val exponent = ratio.pow(cal.concavityP)
        return (21.0 * (1.0 - exp(-exponent))).coerceIn(0.0, 21.0)
    }

    /** Exact analytical inverse of [linearLoadToStrain21] for scale-invariant linear-load EWMA math. */
    fun strain21ToLinearLoad(
        strain: Double,
        calibration: StrainCalibration = StrainCalibration.DEFAULT
    ): Double {
        if (!strain.isFinite() || strain <= 0.0) return 0.0
        val cal = calibration.clamped()
        val s = strain.coerceAtMost(20.95)
        val negLn = -ln((1.0 - s / 21.0).coerceAtLeast(1e-9))
        return (cal.capacityC * negLn.pow(1.0 / cal.concavityP)).coerceAtLeast(0.0)
    }

    /** Calibration-relative soft saturation cap preventing ultra-extreme days (>19.8) from exploding ATL/ACWR. */
    fun ewmaInputLoad(
        rawLoad: Double,
        calibration: StrainCalibration = StrainCalibration.DEFAULT
    ): Double {
        val cap = strain21ToLinearLoad(19.8, calibration).coerceAtLeast(300.0)
        return cap * tanh(rawLoad.coerceAtLeast(0.0) / cap)
    }

    /**
     * Primary 1Hz daily Strain calculation on conditioned samples (with optional Redmi gap-fill minute map
     * and workout windows so workouts always receive full active cardiovascular credit).
     */
    fun computeDailyStrain1Hz(
        conditionedWaking: List<SignalConditioner.ConditionedSecond>,
        restingHrBpm: Double,
        params: AlgorithmParams,
        workoutWindows: List<WorkoutTimeWindow> = emptyList(),
        redmiGapFillMinutes: Map<Long, Double> = emptyMap(),
        recoveryScorePct: Int? = 70,
        quietHrrPersonal: Double? = null,
        prevCtl: Double? = null,
        prevAtl: Double? = null,
        isDayInProgress: Boolean = false,
        yesterdayStrain: Double = 0.0,
        gapDays: Int = 1,
        prevCtlLoadRaw: Double? = null,
        prevAtlLoadRaw: Double? = null,
        circadianPenaltyPct: Int = 0,
        illnessRisk0To1: Double = 0.0,
        prior6dLinearLoads: List<Double> = emptyList(),
        hrr60DeltaBpm: Double? = null,
        hrv7dCvPct: Double? = null,
        mechanicalLoad: Int = 0,
        effectiveMaxHrBpmOverride: Int? = null
    ): StrainResult {
        val cal = params.strainCalibration.clamped()
        val maxHr = (effectiveMaxHrBpmOverride ?: RecoveryAndStrainEngine.effectiveMaxHrBpm(params))
            .toDouble().coerceAtLeast(restingHrBpm + 40.0)
        val span = maxHr - restingHrBpm

        // Measure today's personal quiet-sitting HRR (30th percentile of calm stationary waking minutes)
        val calmMinuteHrs = LinkedHashMap<Long, MutableList<Double>>()
        val observedMinutes = HashSet<Long>()
        val minuteHrAccum = LinkedHashMap<Long, MutableList<Double>>()

        for (c in conditionedWaking) {
            if (c.isAsleep) continue
            if (c.hrBpm !in 35.0..235.0) continue
            val mKey = c.epochSec / 60L
            observedMinutes.add(mKey)
            minuteHrAccum.getOrPut(mKey) { ArrayList() }.add(c.hrBpm)
            val hrr = ((c.hrBpm - restingHrBpm) / span).coerceIn(0.0, 1.0)
            if (hrr < 0.40 && c.locomotorConfidence < 0.35) {
                calmMinuteHrs.getOrPut(mKey) { ArrayList() }.add(c.hrBpm)
            }
        }
        val measuredQuietHrr = if (!isDayInProgress && calmMinuteHrs.size >= 300) {
            val sortedHrr = calmMinuteHrs.values
                .map { ((it.average() - restingHrBpm) / span).coerceIn(0.0, 1.0) }
                .sorted()
            // 35th percentile captures true seated quiet waking HR without walking inflation
            sortedHrr[(sortedHrr.size * 0.35).toInt()].coerceIn(0.10, 0.26)
        } else null

        val stimShift = if (params.usesStimulants) 0.015 else 0.0
        val quietHrr = (quietHrrPersonal ?: (params.quietHrrFallback + stimShift)).coerceIn(0.10, 0.26)
        val quietRatePerMin = impulseRatePerMinute(quietHrr, params.isFemale, cal)

        var totalLoad = 0.0
        var stationaryLoad = 0.0
        val zoneSec = IntArray(5)

        // Sort workout windows once for fast membership check
        val sortedWindows = workoutWindows.sortedBy { it.startSec }
        var winPtr = 0

        for (c in conditionedWaking) {
            if (c.isAsleep) continue
            if (c.hrBpm !in 35.0..235.0) continue
            while (winPtr < sortedWindows.size && sortedWindows[winPtr].endSec < c.epochSec) winPtr++
            val inWorkout = winPtr < sortedWindows.size &&
                c.epochSec >= sortedWindows[winPtr].startSec &&
                c.epochSec <= sortedWindows[winPtr].endSec

            val hrr = ((c.hrBpm - restingHrBpm) / span).coerceIn(0.0, 1.0)
            val ratePerMin = impulseRatePerMinute(hrr, params.isFemale, cal)
            val activeW = computeActiveWeight(hrr, c.locomotorConfidence, inWorkout)
            val secActive = (ratePerMin * activeW) / 60.0
            val secStationary = ((1.0 - activeW) * (
                STATIONARY_METABOLIC_FLOOR_PER_MIN +
                    (ratePerMin - quietRatePerMin).coerceAtLeast(0.0) * STATIONARY_AUTONOMIC_EXCESS_WEIGHT
                )) / 60.0

            totalLoad += secActive + secStationary
            stationaryLoad += secStationary
            zoneSec[karvonenZoneIndex(hrr)] += 1
        }

        // Fill off-wrist WHOOP minutes during workouts directly from exact per-minute Redmi HR
        for ((mKey, rHr) in redmiGapFillMinutes) {
            if (mKey in observedMinutes) continue
            if (rHr !in 35.0..235.0) continue
            val hrr = ((rHr - restingHrBpm) / span).coerceIn(0.0, 1.0)
            totalLoad += impulseRatePerMinute(hrr, params.isFemale, cal)
            zoneSec[karvonenZoneIndex(hrr)] += 60
            minuteHrAccum.getOrPut(mKey) { ArrayList() }.add(rHr)
        }

        val wakingMinuteHr = minuteHrAccum.entries.sortedBy { it.key }.map { it.value.average() }
        val quietMotionG = SignalConditioner.measureQuietMotionG(
            conditioned = conditionedWaking,
            restingHrBpm = restingHrBpm,
            maxHrBpm = maxHr,
            profile = params.wearSite.profile(),
            isCycleOpen = isDayInProgress
        )

        return finalizeStrainResult(
            rawTotalLoad = totalLoad,
            rawStationaryLoad = stationaryLoad,
            zoneSec = zoneSec,
            wakingMinuteHr = wakingMinuteHr,
            restingHrBpm = restingHrBpm,
            maxHr = maxHr,
            params = params,
            calibration = cal,
            recoveryScorePct = recoveryScorePct,
            measuredQuietHrr = measuredQuietHrr,
            measuredQuietMotionG = quietMotionG,
            prevCtl = prevCtl,
            prevAtl = prevAtl,
            isDayInProgress = isDayInProgress,
            yesterdayStrain = yesterdayStrain,
            gapDays = gapDays,
            prevCtlLoadRaw = prevCtlLoadRaw,
            prevAtlLoadRaw = prevAtlLoadRaw,
            circadianPenaltyPct = circadianPenaltyPct,
            illnessRisk0To1 = illnessRisk0To1,
            prior6dLinearLoads = prior6dLinearLoads,
            hrr60DeltaBpm = hrr60DeltaBpm,
            hrv7dCvPct = hrv7dCvPct,
            mechanicalLoad = mechanicalLoad
        )
    }

    /**
     * Minute-series Strain calculation (used for HR-only inputs, synthetic tests, and isolated workouts
     * where per-second IMU telemetry is absent).
     */
    fun computeDailyStrainFromMinutes(
        wakingMinuteHr: List<Double>,
        restingHrBpm: Double,
        params: AlgorithmParams,
        recoveryScorePct: Int? = 70,
        quietHrrPersonal: Double? = null,
        prevCtl: Double? = null,
        prevAtl: Double? = null,
        isDayInProgress: Boolean = false,
        yesterdayStrain: Double = 0.0,
        gapDays: Int = 1,
        includeWakingBaseline: Boolean = true,
        isWorkoutSeries: Boolean = !includeWakingBaseline,
        prevCtlLoadRaw: Double? = null,
        prevAtlLoadRaw: Double? = null,
        effectiveMaxHrBpmOverride: Int? = null
    ): StrainResult {
        val cal = params.strainCalibration.clamped()
        val maxHr = (effectiveMaxHrBpmOverride ?: RecoveryAndStrainEngine.effectiveMaxHrBpm(params))
            .toDouble().coerceAtLeast(restingHrBpm + 40.0)
        val span = maxHr - restingHrBpm

        val quietCandidates = ArrayList<Double>()
        for (hr in wakingMinuteHr) {
            if (hr in 35.0..235.0) {
                val hrr = ((hr - restingHrBpm) / span).coerceIn(0.0, 1.0)
                if (hrr < 0.40) quietCandidates.add(hrr)
            }
        }
        val measuredQuietHrr = if (!isDayInProgress && !isWorkoutSeries && quietCandidates.size >= 300) {
            val s = quietCandidates.sorted()
            s[(s.size * 0.35).toInt()].coerceIn(0.10, 0.26)
        } else null

        val stimShift = if (params.usesStimulants) 0.015 else 0.0
        val quietHrr = (quietHrrPersonal ?: (params.quietHrrFallback + stimShift)).coerceIn(0.10, 0.26)
        val quietRatePerMin = impulseRatePerMinute(quietHrr, params.isFemale, cal)

        var totalLoad = 0.0
        var stationaryLoad = 0.0
        val zoneSec = IntArray(5)

        for (hr in wakingMinuteHr) {
            if (hr < 35.0 || hr > 235.0) continue
            val hrr = ((hr - restingHrBpm) / span).coerceIn(0.0, 1.0)
            val ratePerMin = impulseRatePerMinute(hrr, params.isFemale, cal)
            if (isWorkoutSeries) {
                totalLoad += ratePerMin
            } else {
                val activeW = computeActiveWeight(hrr, locomotorConfidence = null, inWorkout = false)
                val act = ratePerMin * activeW
                val floor = if (includeWakingBaseline) STATIONARY_METABOLIC_FLOOR_PER_MIN else 0.0
                val stat = (1.0 - activeW) * (
                    floor + (ratePerMin - quietRatePerMin).coerceAtLeast(0.0) * STATIONARY_AUTONOMIC_EXCESS_WEIGHT
                    )
                totalLoad += act + stat
                stationaryLoad += stat
            }
            zoneSec[karvonenZoneIndex(hrr)] += 60
        }

        return finalizeStrainResult(
            rawTotalLoad = totalLoad,
            rawStationaryLoad = stationaryLoad,
            zoneSec = zoneSec,
            wakingMinuteHr = wakingMinuteHr,
            restingHrBpm = restingHrBpm,
            maxHr = maxHr,
            params = params,
            calibration = cal,
            recoveryScorePct = recoveryScorePct,
            measuredQuietHrr = measuredQuietHrr,
            measuredQuietMotionG = null,
            prevCtl = prevCtl,
            prevAtl = prevAtl,
            isDayInProgress = isDayInProgress,
            yesterdayStrain = yesterdayStrain,
            gapDays = gapDays,
            prevCtlLoadRaw = prevCtlLoadRaw,
            prevAtlLoadRaw = prevAtlLoadRaw,
            circadianPenaltyPct = 0,
            illnessRisk0To1 = 0.0,
            prior6dLinearLoads = emptyList(),
            hrr60DeltaBpm = null,
            hrv7dCvPct = null,
            mechanicalLoad = 0
        )
    }

    /** Isolated workout Strain at native 1Hz resolution (or minute-scaled fallback). */
    fun computeWorkoutStrain1Hz(
        hrSeconds: List<Double>,
        restingHrBpm: Double,
        maxHrBpm: Int,
        params: AlgorithmParams
    ): Double {
        if (hrSeconds.isEmpty()) return 0.0
        val cal = params.strainCalibration.clamped()
        val maxHr = maxHrBpm.toDouble().coerceAtLeast(restingHrBpm + 40.0)
        val span = maxHr - restingHrBpm
        var load = 0.0
        for (hr in hrSeconds) {
            if (hr !in 35.0..235.0) continue
            val hrr = ((hr - restingHrBpm) / span).coerceIn(0.0, 1.0)
            load += impulseRatePerMinute(hrr, params.isFemale, cal) / 60.0
        }
        val scaled = load * params.strainScaleFactor
        val s = linearLoadToStrain21(scaled, cal)
        return (s * 10.0).roundToInt() / 10.0
    }

    private fun computeActiveWeight(
        hrr: Double,
        locomotorConfidence: Double?,
        inWorkout: Boolean
    ): Double {
        if (inWorkout || hrr >= 0.42) return 1.0
        val hrRamp = ((hrr - 0.30) / 0.12).coerceIn(0.0, 1.0)
        val hrWeight = hrRamp * hrRamp
        return if (locomotorConfidence != null) {
            maxOf(locomotorConfidence.coerceIn(0.0, 1.0), hrWeight)
        } else {
            hrWeight
        }
    }

    private fun finalizeStrainResult(
        rawTotalLoad: Double,
        rawStationaryLoad: Double,
        zoneSec: IntArray,
        wakingMinuteHr: List<Double>,
        restingHrBpm: Double,
        maxHr: Double,
        params: AlgorithmParams,
        calibration: StrainCalibration,
        recoveryScorePct: Int?,
        measuredQuietHrr: Double?,
        measuredQuietMotionG: Double?,
        prevCtl: Double?,
        prevAtl: Double?,
        isDayInProgress: Boolean,
        yesterdayStrain: Double,
        gapDays: Int,
        prevCtlLoadRaw: Double?,
        prevAtlLoadRaw: Double?,
        circadianPenaltyPct: Int,
        illnessRisk0To1: Double,
        prior6dLinearLoads: List<Double>,
        hrr60DeltaBpm: Double?,
        hrv7dCvPct: Double?,
        mechanicalLoad: Int
    ): StrainResult {
        val scaledLoad = rawTotalLoad * params.strainScaleFactor
        val strain = linearLoadToStrain21(scaledLoad, calibration)
        val roundedStrain = (strain * 10.0).roundToInt() / 10.0

        // Readiness-Adjusted Physiological Cost: objective `strainScore` stays pure;
        // `effectiveLoad` feeds acute fatigue (ATL) and Foster Training Monotony.
        val costMult = TrainingLoadBalancer.computeCostMultiplier(
            recoveryScorePct = recoveryScorePct,
            circadianPenaltyPct = circadianPenaltyPct,
            illnessRisk0To1 = illnessRisk0To1
        )
        val effectiveLoad = scaledLoad * costMult
        val effectiveStrainDisplay = (linearLoadToStrain21(effectiveLoad, calibration) * 10.0).roundToInt() / 10.0

        val seedStrain = when (params.trainingFrequency) {
            "LOW" -> 5.0
            "DAILY" -> 10.5
            "ATHLETE" -> 13.5
            else -> 7.5
        }
        val skipped = (gapDays - 1).coerceIn(0, 120)
        val baseCtlLoad = prevCtlLoadRaw ?: strain21ToLinearLoad(prevCtl ?: seedStrain, calibration)
        val baseAtlLoad = prevAtlLoadRaw ?: strain21ToLinearLoad(prevAtl ?: seedStrain, calibration)
        val decayedCtl = baseCtlLoad * (27.0 / 29.0).pow(skipped)
        val decayedAtl = baseAtlLoad * 0.75.pow(skipped)

        val minCtlForAcwr = strain21ToLinearLoad(2.5, calibration).coerceAtLeast(5.0)
        val prevAcwr = if (decayedCtl >= minCtlForAcwr) decayedAtl / decayedCtl else 1.0
        val dayEwmaCtlLoad = ewmaInputLoad(scaledLoad, calibration)
        val dayEwmaAtlLoad = ewmaInputLoad(effectiveLoad, calibration)

        // Independently protect in-progress ATL and CTL so a light morning jog neither drags CTL down
        // nor freezes CTL when a high-recovery hard workout exceeds CTL while effectiveLoad stays <= ATL.
        val atlLoadLinear = if (isDayInProgress && dayEwmaAtlLoad <= decayedAtl) {
            decayedAtl
        } else {
            decayedAtl + 0.25 * (dayEwmaAtlLoad - decayedAtl)
        }
        val ctlLoadLinear = if (isDayInProgress && dayEwmaCtlLoad <= decayedCtl) {
            decayedCtl
        } else {
            decayedCtl + (2.0 / 29.0) * (dayEwmaCtlLoad - decayedCtl)
        }
        val acwr = if (ctlLoadLinear >= minCtlForAcwr) atlLoadLinear / ctlLoadLinear else 1.0

        val ctlDisplay = linearLoadToStrain21(ctlLoadLinear, calibration)
        val atlDisplay = linearLoadToStrain21(atlLoadLinear, calibration)
        val prevCtlDisplay = linearLoadToStrain21(decayedCtl, calibration)
        val prevAtlDisplay = linearLoadToStrain21(decayedAtl, calibration)

        val monotonyWindow = if (isDayInProgress && prior6dLinearLoads.size >= 5) {
            prior6dLinearLoads.takeLast(7)
        } else {
            prior6dLinearLoads.takeLast(6) + effectiveLoad
        }
        val monotony = TrainingLoadBalancer.computeMonotony7d(monotonyWindow, calibration)

        val (tMin, tMax) = TrainingLoadBalancer.computeAdaptiveTargetV2(
            recoveryScorePct = recoveryScorePct,
            ctl = prevCtlDisplay,
            atl = prevAtlDisplay,
            acwr = prevAcwr,
            primaryGoal = params.primaryGoal,
            trainingFrequency = params.trainingFrequency,
            yesterdayStrain = yesterdayStrain,
            trainingMonotony = monotony,
            hrr60DeltaBpm = hrr60DeltaBpm,
            hrv7dCvPct = hrv7dCvPct,
            illnessRisk0To1 = illnessRisk0To1
        )
        val energyKcal = RecoveryAndStrainEngine.computeDailyEnergyKcal(wakingMinuteHr, restingHrBpm, maxHr, params)
        val autoSharePct = if (rawTotalLoad > 1e-6) {
            ((rawStationaryLoad / rawTotalLoad) * 100.0).roundToInt().coerceIn(0, 100)
        } else 0

        return StrainResult(
            score0To21 = roundedStrain,
            trimpAboveQuiet = scaledLoad,
            targetMin = tMin,
            targetMax = tMax,
            hrZoneSeconds = zoneSec,
            quietHrrMeasured = measuredQuietHrr,
            energyKcal = energyKcal,
            ctlLoad = (ctlDisplay * 10.0).roundToInt() / 10.0,
            atlLoad = (atlDisplay * 10.0).roundToInt() / 10.0,
            acwrRatio = (acwr * 100.0).roundToInt() / 100.0,
            ctlRaw = ctlDisplay,
            atlRaw = atlDisplay,
            ctlTrimpRaw = ctlLoadLinear,
            atlTrimpRaw = atlLoadLinear,
            autonomicLoadSharePct = autoSharePct,
            quietMotionGMeasured = measuredQuietMotionG,
            effectiveStrainCost = effectiveStrainDisplay,
            trainingMonotony = monotony,
            mechanicalLoad = mechanicalLoad
        )
    }

    private fun karvonenZoneIndex(hrr: Double): Int = when {
        hrr < 0.50 -> 0
        hrr < 0.60 -> 1
        hrr < 0.70 -> 2
        hrr < 0.85 -> 3
        else -> 4
    }
}
