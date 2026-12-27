package dev.takt.app.compute.strain

import dev.takt.app.compute.OneHzSample
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt

/**
 * GPS-free IMU Mechanical & Impact Load analyzer (PlayerLoad-inspired, wear-site normalized).
 *
 * Uses WHOOP 5.0 MG 1Hz `motionG` jerk (`|ΔmotionG|`) + `stepCadence` + `activityClass`,
 * normalized by [WearSiteProfile.motionNoiseScale] so dominant right-wrist desk gestures score ~0
 * while high-impact running, hills, strength, and plyometrics are quantified cleanly on a 0..100 scale.
 */
object MechanicalLoadAnalyzer {

    private const val WORKOUT_REF_IMPULSE = 850.0
    private const val DAILY_REF_IMPULSE = 1400.0

    /** Compute 0..100 mechanical/impact load for a single workout from raw 1Hz WHOOP samples. */
    fun computeWorkoutMechanicalLoad(
        samples: List<OneHzSample>,
        profile: WearSiteProfile
    ): Int {
        val impulse = integrateMechanicalImpulse(samples, profile, requireLocomotorGate = false)
        return mapImpulseTo100(impulse, WORKOUT_REF_IMPULSE)
    }

    /** Compute 0..100 daily waking mechanical/impact load (stricter desk-gesture rejection). */
    fun computeDailyMechanicalLoad(
        wakingSamples: List<OneHzSample>,
        profile: WearSiteProfile
    ): Int {
        val impulse = integrateMechanicalImpulse(wakingSamples, profile, requireLocomotorGate = true)
        return mapImpulseTo100(impulse, DAILY_REF_IMPULSE)
    }

    internal fun integrateMechanicalImpulse(
        samples: List<OneHzSample>,
        profile: WearSiteProfile,
        requireLocomotorGate: Boolean
    ): Double {
        if (samples.size < 10) return 0.0
        val sorted = if (isSorted(samples)) samples else samples.sortedBy { it.epochSec }
        val invScale = 1.0 / profile.motionNoiseScale.coerceAtLeast(0.3)

        var totalImpulse = 0.0
        var prevNorm = Double.NaN
        var prevEpoch = -1L

        for (s in sorted) {
            // Skip sleep AND off-wrist carrying (hrBpm == 0 without optical saturation)
            if (s.coarseAsleep || s.coarseSleepState == 2 || (s.hrBpm == 0 && !s.opticalSaturated)) {
                prevNorm = Double.NaN
                prevEpoch = s.epochSec
                continue
            }
            val rawM = s.motionG?.takeIf { it.isFinite() && it >= 0f }?.toDouble()
            if (rawM == null) {
                prevNorm = Double.NaN
                prevEpoch = s.epochSec
                continue
            }
            val normM = (rawM * invScale).coerceIn(0.0, 6.0)
            val jerk = if (prevNorm.isFinite() && s.epochSec - prevEpoch == 1L) {
                abs(normM - prevNorm)
            } else 0.0
            prevNorm = normM
            prevEpoch = s.epochSec

            val validCadence = s.corroboratedStepCadence
            val isLocomotor = (s.activityClass == 1 || s.activityClass == 2) ||
                ((validCadence ?: 0) >= 55) ||
                normM >= 0.22

            if (requireLocomotorGate && !isLocomotor) continue

            val activeM = (normM - 0.08).coerceAtLeast(0.0)
            if (activeM <= 0.0 && jerk <= 0.04) continue

            val cadenceFactor = when {
                validCadence != null && validCadence >= 55 -> (validCadence / 160.0).coerceIn(0.45, 1.45)
                s.activityClass == 2 -> 1.15
                s.activityClass == 1 -> 0.70
                requireLocomotorGate && s.activityClass == 0 -> 0.45
                else -> 1.0
            }
            totalImpulse += (0.65 * activeM + 0.35 * jerk) * cadenceFactor
        }
        return totalImpulse
    }

    private fun mapImpulseTo100(impulse: Double, refScale: Double): Int {
        if (impulse <= 0.0) return 0
        val score = 100.0 * (1.0 - exp(-impulse / refScale))
        return score.roundToInt().coerceIn(0, 100)
    }

    private fun isSorted(samples: List<OneHzSample>): Boolean {
        for (i in 1 until samples.size) {
            if (samples[i].epochSec < samples[i - 1].epochSec) return false
        }
        return true
    }
}
