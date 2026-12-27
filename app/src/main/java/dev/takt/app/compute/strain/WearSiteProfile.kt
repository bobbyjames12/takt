package dev.takt.app.compute.strain

/**
 * Physical sensor model per WHOOP 5.0 MG wear site.
 *
 * Wearing the band on the dominant (right) wrist raises non-locomotor IMU energy (mouse, typing,
 * phone, gestures) and increases transient wrist-flexion optical PPG spikes, while leaving true
 * cardiovascular load unchanged. Isolating all site-dependent constants here keeps Strain, Sleep,
 * and Smart Alarm strictly physics-based with zero downstream special cases.
 */
enum class WhoopWearSite(val labelRu: String) {
    LEFT_WRIST("Левая"),
    RIGHT_WRIST("Правая"),
    BICEP("Бицепс");

    fun profile(): WearSiteProfile = when (this) {
        LEFT_WRIST -> WearSiteProfile(
            site = this,
            motionNoiseScale = 1.0,
            hampelHalfWindowSec = 4,
            hampelSigmaThreshold = 3.2,
            minSpikeDeltaBpm = 14.0,
            sleepMotionActiveThresholdG = 0.040,
            smartAlarmMotionThresholdG = 0.045,
            locomotorMotionFloorG = 0.085,
            quietMotionBoundsG = 0.015 to 0.14
        )
        RIGHT_WRIST -> WearSiteProfile(
            site = this,
            motionNoiseScale = 1.45,
            hampelHalfWindowSec = 6,
            hampelSigmaThreshold = 2.6,
            minSpikeDeltaBpm = 12.0,
            sleepMotionActiveThresholdG = 0.058,
            smartAlarmMotionThresholdG = 0.065,
            locomotorMotionFloorG = 0.125,
            quietMotionBoundsG = 0.020 to 0.20
        )
        BICEP -> WearSiteProfile(
            site = this,
            motionNoiseScale = 0.60,
            hampelHalfWindowSec = 3,
            hampelSigmaThreshold = 3.5,
            minSpikeDeltaBpm = 16.0,
            sleepMotionActiveThresholdG = 0.028,
            smartAlarmMotionThresholdG = 0.032,
            locomotorMotionFloorG = 0.055,
            quietMotionBoundsG = 0.010 to 0.09
        )
    }

    companion object {
        fun fromStored(raw: String?): WhoopWearSite =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: RIGHT_WRIST
    }
}

data class WearSiteProfile(
    val site: WhoopWearSite,
    val motionNoiseScale: Double,
    val hampelHalfWindowSec: Int,
    val hampelSigmaThreshold: Double,
    val minSpikeDeltaBpm: Double,
    val sleepMotionActiveThresholdG: Double,
    val smartAlarmMotionThresholdG: Double,
    val locomotorMotionFloorG: Double,
    val quietMotionBoundsG: Pair<Double, Double>
)
