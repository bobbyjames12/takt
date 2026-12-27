package dev.takt.app.compute.strain

import dev.takt.app.compute.HrvAndStressEngine
import kotlin.math.roundToInt

/**
 * Post-exercise Heart Rate Recovery (`HRR60` & `HRR120`) analyzer.
 *
 * Requires ONLY 1Hz conditioned WHOOP HR (zero GPS or running speed needed).
 * Measures vagal reactivation 60s and 120s immediately after workout completion, gated so
 * continued running/activity after an early watch stop never produces a false HRR60 = 0 reading.
 */
object PostWorkoutHrrAnalyzer {

    data class HrrResult(
        val endHrBpm: Int,
        val hrr60Bpm: Int?,
        val hrr120Bpm: Int?
    )

    fun analyze(
        workoutEndSec: Long,
        conditionedSamples: List<SignalConditioner.ConditionedSecond>,
        restingHrBpm: Double
    ): HrrResult? {
        if (conditionedSamples.isEmpty()) return null

        val endHrs = ArrayList<Double>(20)
        val hr60Window = ArrayList<Double>(24)
        val hr120Window = ArrayList<Double>(24)
        val postLocomotor = ArrayList<Double>(60)
        var hasPostImu = false

        for (c in conditionedSamples) {
            // Exclude sleep, invalid HR, and linearly bridged synthetic saturation seconds
            if (c.isAsleep || c.isBridged || c.hrBpm !in 35.0..235.0) continue
            val dt = c.epochSec - workoutEndSec
            when {
                dt in -15L..0L -> endHrs.add(c.hrBpm)
                dt in 15L..70L -> {
                    if (c.rawMotionG != null) hasPostImu = true
                    postLocomotor.add(c.locomotorConfidence)
                    if (dt in 50L..70L) hr60Window.add(c.hrBpm)
                }
                dt in 110L..130L -> hr120Window.add(c.hrBpm)
            }
        }

        if (endHrs.size < 6) return null
        val endHr = HrvAndStressEngine.median(endHrs)
        // Must end at meaningful cardiovascular elevation (>= RHR + 30 bpm)
        if (endHr < restingHrBpm + 30.0) return null

        // Stop-activity gate:
        //  - When IMU motion is present, STRICTLY require >= 10 post-workout seconds and low locomotor activity
        //    (avgPostLoco < 0.55) so an active cooldown jog NEVER logs a falsely depressed HRR60!
        //  - When IMU is absent (HR-only stream), require a clear physiological HR drop instead.
        val stoppedByImu = if (hasPostImu) {
            postLocomotor.size >= 10 && postLocomotor.average() < 0.55
        } else null

        val hrr60 = if (hr60Window.size >= 6) {
            val hr60 = HrvAndStressEngine.median(hr60Window)
            val drop = endHr - hr60
            val allowed = stoppedByImu ?: (drop >= 6.0)
            if (allowed && drop >= 0.0) {
                drop.roundToInt().coerceIn(0, 90)
            } else null
        } else null

        val hrr120 = if (hr120Window.size >= 6) {
            val hr120 = HrvAndStressEngine.median(hr120Window)
            val drop = endHr - hr120
            val allowed = stoppedByImu ?: (drop >= 10.0)
            if (allowed && drop >= 0.0 && (hrr60 == null || drop >= hrr60 - 5)) {
                drop.roundToInt().coerceIn(0, 120)
            } else null
        } else null

        if (hrr60 == null && hrr120 == null) return null
        return HrrResult(
            endHrBpm = endHr.roundToInt(),
            hrr60Bpm = hrr60,
            hrr120Bpm = hrr120
        )
    }

    /** Compare latest HRR60 against rolling personal median (returns signed delta in bpm, null if <4 prior). */
    fun evaluateDeltaVsBaseline(latestHrr60: Int?, priorHrr60s: List<Int>): Double? {
        if (latestHrr60 == null) return null
        val valid = priorHrr60s.filter { it in 5..90 }.map { it.toDouble() }
        if (valid.size < 4) return null
        val med = HrvAndStressEngine.median(valid)
        return ((latestHrr60 - med) * 10.0).roundToInt() / 10.0
    }
}
