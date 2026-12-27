package dev.takt.app.compute

import dev.takt.app.compute.core.DatedMetric
import dev.takt.app.compute.core.MeasurementQuality
import dev.takt.app.compute.strain.StrainCalibration
import dev.takt.app.compute.strain.WhoopWearSite

/**
 * Core domain models & user-tunable OpenStrap algorithm parameters.
 */
data class OneHzSample(
    val epochSec: Long,
    val hrBpm: Int,                   // 0 = absent / off-wrist
    val rrMs: List<Int> = emptyList(),
    val motionG: Float? = null,       // dynamicAccelerationG / ENMO proxy
    val skinTempC: Float? = null,
    val spo2Pct: Int? = null,
    val coarseAsleep: Boolean = false,
    val coarseSleepState: Int = if (coarseAsleep) 2 else 0,
    val opticalSaturated: Boolean = false,
    val stepCadence: Int? = null,
    val activityClass: Int? = null,   // 0=unknown, 1=walk, 2=run
    val signalQualityLogVar: Float? = null
) {
    /**
     * Physically corroborated step cadence (steps/min), or null if absent/uncorroborated.
     * Guards against unverified/corrupted firmware bytes (e.g., non-zero values during sedentary/sleep):
     * a real cadence requires firmware walk/run `activityClass` (1/2) OR IMU motion >= 0.08g
     * (when neither IMU nor activityClass is present in synthetic fixtures, passes through).
     */
    val corroboratedStepCadence: Int?
        get() {
            val c = stepCadence ?: return null
            if (c !in 40..240) return null
            if (activityClass == 1 || activityClass == 2) return c
            if (motionG != null) return if (motionG >= 0.08f) c else null
            return if (activityClass == 0) null else c
        }
}

enum class SleepStage(val labelRu: String) {
    AWAKE("Бодрствование"),
    LIGHT("Лёгкий"),
    DEEP("Глубокий"),
    REM("REM")
}

data class SleepEpoch(
    val epochStartSec: Long,
    val durationSec: Int = 30,
    val stage: SleepStage,
    val avgHr: Double,
    val rmssdMs: Double,
    val motionG: Double
)

data class SleepAnalysis(
    val startEpochSec: Long,
    val endEpochSec: Long,
    val totalSleepMin: Int,
    val awakeMin: Int,
    val lightMin: Int,
    val deepMin: Int,
    val remMin: Int,
    val efficiencyPct: Int,
    val sleepPerformancePct: Int,
    val sleepNeedMin: Int,
    val sleepDebtMin: Int,
    val sleepRhrBpm: Double?,
    val sleepHrvRmssdMs: Double?,
    val sdnnIndexMs: Double?,
    val respiratoryRateBpm: Double?,
    val avgSkinTempC: Double?,
    val skinTempDeltaC: Double?,
    val avgSpo2Pct: Double?,
    val epochs: List<SleepEpoch>,
    val napMin: Int = 0,
    val sleepOnsetLatencyMin: Int = 0,
    val wasoMin: Int = 0,
    val awakeningsCount: Int = 0,
    val restorativePct: Int = 0,
    val sleepSriPct: Int? = null,
    val circadianScorePct: Int = 85,
    val circadianRecoveryPenaltyPct: Int = 0,
    val circadianNoteRu: String? = null,
    val hrDipPct: Double? = null,
    val hrNadirProgress0To1: Double? = null,
    val spo2LowPct: Double? = null,
    val spo2DesatPerHour: Double? = null,
    val spo2ValidMin: Int = 0,
    val hrvQuality: MeasurementQuality = MeasurementQuality.HIGH,
    val hrvValidWindows: Int = 0,
    val rhrQuality: MeasurementQuality = MeasurementQuality.HIGH,
    val stageConfidence0To1: Double = 1.0
)

data class BaselineHistory(
    val hrvValues: List<Double> = emptyList(),
    val rhrValues: List<Double> = emptyList(),
    val respValues: List<Double> = emptyList(),
    val skinTempValues: List<Double> = emptyList(),
    val quietHrrValues: List<Double> = emptyList(),
    val recentStrains: List<Double> = emptyList(),
    /** Prior nightly SpO2 medians (most recent first) for relative, personal-baseline judgements. */
    val spo2Values: List<Double> = emptyList(),
    /** Optional calendar-dated HRV & RHR metrics for true 7d/28d gap-aware calendar windows. */
    val hrvDated: List<DatedMetric> = emptyList(),
    val rhrDated: List<DatedMetric> = emptyList(),
    val asOfDateIso: String? = null
)

enum class RecoveryStatus { READY, CALIBRATING, NO_NIGHT_DATA }

data class RecoveryResult(
    val scorePct: Int,               // 1..99 when READY/CALIBRATING; 0 when NO_NIGHT_DATA
    val compositeZ: Double,
    val hrvZ: Double?,
    val rhrZ: Double?,
    val respZ: Double?,
    val skinTempZ: Double?,
    val isCalibrating: Boolean,
    val stateLabelRu: String,        // "Высокое", "Среднее", "Низкое", "Нет данных сна"
    val hrv7dRollingMs: Double? = null,
    val hrv7dCvPct: Double? = null,
    val autonomicState: String = "BALANCED",
    val illnessRisk0To1: Double = 0.0,
    val circadianPenaltyPct: Int = 0,
    val insightRu: String? = null,
    val status: RecoveryStatus = RecoveryStatus.READY,
    val calibrationNightsCount: Int = 14,
    val sleepSufficiencyZ: Double? = null
) {
    val scorePctOrNull: Int? get() = if (status == RecoveryStatus.NO_NIGHT_DATA) null else scorePct
}

data class StrainResult(
    val score0To21: Double,          // 0.0 .. 21.0
    val trimpAboveQuiet: Double,
    val targetMin: Double,
    val targetMax: Double,
    val hrZoneSeconds: IntArray,     // [Z1, Z2, Z3, Z4, Z5]
    val quietHrrMeasured: Double? = null,
    val energyKcal: Int = 0,
    val ctlLoad: Double? = null,
    val atlLoad: Double? = null,
    val acwrRatio: Double? = null,
    val ctlRaw: Double? = null,
    val atlRaw: Double? = null,
    val ctlTrimpRaw: Double? = null,
    val atlTrimpRaw: Double? = null,
    val autonomicLoadSharePct: Int = 0,
    val quietMotionGMeasured: Double? = null,
    val effectiveStrainCost: Double? = null,
    val trainingMonotony: Double? = null,
    val mechanicalLoad: Int = 0
)

data class StressResult(
    val baevskySi: Double?,
    val score0To100: Double?,
    val score0To3: Double?,          // WHOOP-familiar 0.0 .. 3.0 scale
    val levelRu: String              // "Низкий", "Умеренный", "Высокий"
)

/**
 * User-adjustable OpenStrap physiological algorithm parameters.
 * Defaults mirror published OpenStrap scientific baselines.
 */
data class AlgorithmParams(
    val maxHrBpm: Int = 193,
    val maxHrAutoMode: Boolean = true,
    val ageYears: Int = 24,
    val heightCm: Int = 187,
    val weightKg: Double = 92.4,
    val leanBodyMassKg: Double? = null,
    val restingHrFallbackBpm: Double = 59.0,
    val isFemale: Boolean = false,
    val baseSleepNeedMin: Int = 510,        // 8h 30m personal sleep baseline
    val weightHrv: Double = 0.42,
    val weightRhr: Double = 0.26,
    val weightSleep: Double = 0.15,
    val weightResp: Double = 0.10,
    val weightSkinTemp: Double = 0.07,
    val quietHrrFallback: Double = 0.19,    // quiet-waking HR reserve baseline
    val strainScaleFactor: Double = 1.0,    // user multiplier for strain sensitivity
    val lightAlarmMotionSensitivity: Float = 1.0f,
    val trainingFrequency: String = "EVERY_OTHER_DAY", // LOW, EVERY_OTHER_DAY, DAILY, ATHLETE
    val primaryGoal: String = "FITNESS",               // RECOVERY, WEIGHT_LOSS, FITNESS, PEAK
    val usesStimulants: Boolean = true,
    val usesBetaBlockers: Boolean = false,
    val wearSite: WhoopWearSite = WhoopWearSite.RIGHT_WRIST,
    val strainCalibration: StrainCalibration = StrainCalibration.DEFAULT,
    val learnedSleepNeedMin: Int? = null,
    val dfaLt1HrBpm: Int? = null,
    val dfaLt2HrBpm: Int? = null,
    val dfaConfidence0To1: Double = 0.0
)

enum class EvidenceTier(val labelRu: String) {
    SIGNIFICANT("Надёжная связь"),
    MODERATE("Вероятная связь"),
    PRELIMINARY("Предварительно")
}

data class FactorImpact(
    val factorKey: String,
    val labelRu: String,
    val category: String,
    val sampleDaysWith: Int,
    val sampleDaysWithout: Int,
    val deltaRecoveryPct: Double,
    val deltaHrvMs: Double,
    val deltaRhrBpm: Double,
    val deltaDeepMin: Double,
    val deltaRemMin: Double,
    val confidence0To1: Double,
    val recoveryCi95Low: Double = deltaRecoveryPct,
    val recoveryCi95High: Double = deltaRecoveryPct,
    val pValue: Double = 1.0,
    val qValueFdr: Double = 1.0,
    val hedgesG: Double = 0.0,
    val evidenceTier: EvidenceTier = EvidenceTier.PRELIMINARY,
    val confounderNoteRu: String? = null
)
