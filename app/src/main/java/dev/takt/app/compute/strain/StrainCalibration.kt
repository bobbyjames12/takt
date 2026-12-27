package dev.takt.app.compute.strain

/**
 * Origin of the active personal Strain calibration parameters.
 */
enum class CalibrationSource(val labelRu: String) {
    PHYSIOLOGICAL_PRIOR("Базовая модель"),
    WHOOP_EXPORT_FIT("Под твой WHOOP"),
    SRPE_REFINED("Уточнено по sRPE");

    companion object {
        fun fromStored(raw: String?): CalibrationSource =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) }
                ?: PHYSIOLOGICAL_PRIOR
    }
}

/**
 * Parametric, strictly invertible Weibull-Borg cardiovascular Strain curve:
 *   r(h) = h * aSex * exp(kSex * h)                     (linear impulse rate per minute)
 *   S(L) = 21 * (1 - exp(-(L / capacityC)^concavityP))  (0.0 .. 21.0 Borg scale)
 *   L(S) = capacityC * (-ln(1 - S / 21))^(1/concavityP) (exact analytical inverse for EWMA)
 *
 * Defaults reflect the physiological prior validated across walking, aerobic base, tempo running,
 * double-session days, and marathon-duration loads.
 */
data class StrainCalibration(
    val capacityC: Double = DEFAULT_CAPACITY_C,
    val concavityP: Double = DEFAULT_CONCAVITY_P,
    val intensityK: Double = DEFAULT_INTENSITY_K,
    val source: CalibrationSource = CalibrationSource.PHYSIOLOGICAL_PRIOR,
    val sampleCount: Int = 0,
    val fitMae: Double? = null,
    val updatedEpochSec: Long = 0L,
    /** Unshifted pre-DFA anchor for `intensityK` so DFA α1 refinement is strictly idempotent. */
    val baseIntensityK: Double? = null
) {
    fun clamped(): StrainCalibration = copy(
        capacityC = capacityC.coerceIn(MIN_CAPACITY_C, MAX_CAPACITY_C),
        concavityP = concavityP.coerceIn(MIN_CONCAVITY_P, MAX_CONCAVITY_P),
        intensityK = intensityK.coerceIn(MIN_INTENSITY_K, MAX_INTENSITY_K),
        sampleCount = sampleCount.coerceAtLeast(0),
        fitMae = fitMae?.takeIf { it.isFinite() && it >= 0.0 },
        baseIntensityK = baseIntensityK?.takeIf { it.isFinite() }?.coerceIn(MIN_INTENSITY_K, MAX_INTENSITY_K)
    )

    companion object {
        const val DEFAULT_CAPACITY_C = 200.0
        const val DEFAULT_CONCAVITY_P = 0.60
        const val DEFAULT_INTENSITY_K = 3.60

        const val MIN_CAPACITY_C = 110.0
        const val MAX_CAPACITY_C = 340.0
        const val MIN_CONCAVITY_P = 0.48
        const val MAX_CONCAVITY_P = 0.78
        const val MIN_INTENSITY_K = 2.80
        const val MAX_INTENSITY_K = 4.30

        val DEFAULT = StrainCalibration()
    }
}
