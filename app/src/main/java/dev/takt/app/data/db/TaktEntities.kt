package dev.takt.app.data.db

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "biometric_samples")
data class BiometricSampleEntity(
    @PrimaryKey val epochSec: Long,
    val hrBpm: Int,
    val rrCsv: String = "",
    val motionG: Float? = null,
    val skinTempC: Float? = null,
    val spo2Pct: Int? = null,
    val coarseSleepState: Int = 0,
    val opticalSaturated: Boolean = false,
    val source: String = "WHOOP_5_MG",
    val stepCadence: Int? = null,
    val activityClass: Int? = null,
    val signalQualityLogVar: Float? = null
)

@Entity(tableName = "daily_summaries")
data class DailySummaryEntity(
    @PrimaryKey val dateIso: String, // YYYY-MM-DD
    val recoveryPct: Int,
    val recoveryLabelRu: String,
    val hrvRmssdMs: Double,
    val hrvDeltaPct: Int,
    val rhrBpm: Double,
    val strainScore: Double,
    val strainTargetMin: Double,
    val strainTargetMax: Double,
    val stressScore0To3: Double,
    val stressLevelRu: String,
    val sleepTotalMin: Int,
    val sleepNeedMin: Int,
    val sleepDebtMin: Int,
    val sleepEfficiencyPct: Int,
    val sleepPerformancePct: Int,
    val awakeMin: Int,
    val lightMin: Int,
    val deepMin: Int,
    val remMin: Int,
    val respiratoryRateBpm: Double?,
    val skinTempC: Double?,
    val skinTempDeltaC: Double?,
    val spo2Pct: Double?,
    val sleepStartEpochSec: Long,
    val sleepEndEpochSec: Long,
    val hypnogramJson: String = "[]", // compact [{s:0..3, m:mins}]
    val stressSeriesCsv: String = "", // 2h bucket stress scores 0.0..3.0 (real telemetry or seeded demo)
    val isDemo: Boolean = false,
    val napMin: Int = 0,
    val quietHrr: Double? = null,
    val energyKcal: Int = 0,
    val acwrRatio: Double? = null,
    val ctlLoad: Double? = null,
    val atlLoad: Double? = null,
    val bodyInsightRu: String = "",
    val sourceKind: String = "WHOOP_1HZ",
    val quietMotionG: Double? = null,
    val wearSite: String = "RIGHT_WRIST",
    val autonomicLoadPct: Int = 0,
    val sleepSolMin: Int? = null,
    val sleepWasoMin: Int? = null,
    val sleepAwakenings: Int? = null,
    val sleepSriPct: Int? = null,
    val circadianPenaltyPct: Int = 0,
    val hrv7dRollingMs: Double? = null,
    val hrv7dCvPct: Double? = null,
    val autonomicState: String = "BALANCED",
    val illnessRisk0To1: Double = 0.0,
    val hrDipPct: Double? = null,
    val trainingMonotony: Double? = null,
    val effectiveStrainCost: Double? = null,
    val mechanicalLoad: Int = 0,
    /** Nightly SpO2 10th percentile of clean 30-s epochs (robust "lowest" level). */
    val spo2LowPct: Double? = null,
    /** SpO2 dips of ≥3 points below the local 5-min baseline per hour of clean sleep (ODI-3-like). */
    val spo2DesatPerHour: Double? = null,
    /** Minutes of clean, motion-free, unsaturated asleep SpO2 coverage behind the nightly numbers. */
    val spo2ValidMin: Int? = null,
    /** Daytime quiet seated resting HR baseline (p20 of stationary non-workout 15-min buckets). */
    val daytimeRestHrBpm: Double? = null,
    /** Daytime quiet seated RMSSD baseline (p70 of stationary non-workout 15-min buckets). */
    val daytimeRestRmssdMs: Double? = null,
    /** Explicit recovery readiness state: READY, CALIBRATING, or NO_NIGHT_DATA. */
    val recoveryStatus: String = "READY",
    /** Nightly HRV extraction quality: HIGH, MEDIUM, LOW, INSUFFICIENT. */
    val hrvQuality: String = "HIGH",
    /** Number of clean 5-minute nocturnal windows backing [hrvRmssdMs]. */
    val hrvValidWindows: Int? = null,
    /** Nightly RHR extraction quality: HIGH, MEDIUM, LOW, INSUFFICIENT. */
    val rhrQuality: String = "HIGH",
    /** HSMM sleep staging confidence (0.0..1.0); null for imported/legacy summaries. */
    val sleepStageConfidence: Double? = null
)

/**
 * Immutable official WHOOP export reference per date, stored separately from `daily_summaries`
 * so TAKT's `WHOOP_1HZ` recomputes never overwrite paired ground-truth nights.
 */
@Entity(tableName = "whoop_reference_summaries")
data class WhoopReferenceSummaryEntity(
    @PrimaryKey val dateIso: String,
    val recoveryPct: Int,
    val hrvRmssdMs: Double,
    val rhrBpm: Double,
    val strainScore: Double,
    val sleepTotalMin: Int,
    val deepMin: Int,
    val remMin: Int,
    val lightMin: Int,
    val awakeMin: Int,
    val sleepEfficiencyPct: Int,
    val sleepPerformancePct: Int,
    val sleepStartEpochSec: Long,
    val sleepEndEpochSec: Long,
    val respiratoryRateBpm: Double?,
    val skinTempC: Double?,
    val spo2Pct: Double?,
    val importedAtEpochMs: Long = System.currentTimeMillis()
)

fun DailySummaryEntity.toWhoopReferenceEntity(importedAtEpochMs: Long = System.currentTimeMillis()): WhoopReferenceSummaryEntity =
    WhoopReferenceSummaryEntity(
        dateIso = dateIso,
        recoveryPct = recoveryPct,
        hrvRmssdMs = hrvRmssdMs,
        rhrBpm = rhrBpm,
        strainScore = strainScore,
        sleepTotalMin = sleepTotalMin,
        deepMin = deepMin,
        remMin = remMin,
        lightMin = lightMin,
        awakeMin = awakeMin,
        sleepEfficiencyPct = sleepEfficiencyPct,
        sleepPerformancePct = sleepPerformancePct,
        sleepStartEpochSec = sleepStartEpochSec,
        sleepEndEpochSec = sleepEndEpochSec,
        respiratoryRateBpm = respiratoryRateBpm,
        skinTempC = skinTempC,
        spo2Pct = spo2Pct,
        importedAtEpochMs = importedAtEpochMs
    )

@Entity(
    tableName = "workouts",
    indices = [Index(value = ["startTimeSec"], unique = true)]
)
data class WorkoutEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val startTimeSec: Long,
    val endTimeSec: Long,
    val dateIso: String,
    val sportKind: String,          // SportKind.name
    val sportTitleRu: String,
    val sourceDevice: String,       // "Redmi Watch 6 Lite" or "Redmi + WHOOP"
    val durationSec: Int,
    val distanceMeters: Int,
    val calories: Int,
    val avgPaceSecPerKm: Int?,
    val bestPaceSecPerKm: Int?,
    val avgHr: Int?,
    val maxHr: Int?,
    val avgCadenceSpm: Int?,
    val avgStrideCm: Int?,
    val elevationGainM: Int? = null,
    val strainImpact: Double,
    val aerobicEffect: Float? = null,
    val anaerobicEffect: Float? = null,
    val vo2Max: Int? = null,
    val hrZonesSecCsv: String = "0,0,0,0,0",
    // Swimming fields
    val poolLengthMeters: Int? = null,
    val swimLaps: Int? = null,
    val totalStrokes: Int? = null,
    val avgSwolf: Int? = null,
    val swimStyleRu: String? = null,
    // Serialized track / splits / laps JSON
    val gpsPointsJson: String = "[]",
    val kmSplitsJson: String = "[]",
    val swimLapsJson: String = "[]",
    val syncedAtEpochMs: Long = System.currentTimeMillis(),
    val isDemo: Boolean = false,
    val sRpe: Int? = null,
    val legsFeel: Int? = null,
    val redmiMinuteHrJson: String = "",
    val hrr60Bpm: Int? = null,
    val hrr120Bpm: Int? = null,
    val mechanicalLoad: Int = 0,
    val dfaCleanWindows: Int = 0,
    val dfaEstimatedLt1Hr: Int? = null,
    val dfaEstimatedLt2Hr: Int? = null
)

@Entity(tableName = "journal_entries")
data class JournalEntryEntity(
    @PrimaryKey val dateIso: String, // Represents the day being reflected on (e.g. yesterday -> affects today's recovery)
    val rawText: String,
    val aiSummaryRu: String = "",
    val createdAtMs: Long = System.currentTimeMillis(),
    val parsedByAi: Boolean = false,
    val isDemo: Boolean = false,
    val isIllness: Boolean = false
)

@Entity(
    tableName = "journal_factors",
    indices = [Index(value = ["entryDateIso"]), Index(value = ["factorKey"])]
)
data class JournalFactorEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val entryDateIso: String,        // Day the habit/event occurred
    val affectsMorningDateIso: String, // Next morning's recovery date (entryDateIso + 1 day)
    val factorKey: String,           // Normalized canonical key, e.g. "late_heavy_meal"
    val labelRu: String,             // Clean Russian chip label, e.g. "Поздняя еда"
    val category: String,            // "Питание", "Кофеин", "Сон", "Восстановление", "Стресс", "Привычка"
    val intensity: String = "",      // e.g. "3 чашки", "22:30"
    val valence: String = "neutral", // "positive", "negative", "neutral"
    val hoursBeforeSleep: Double? = null
)

@Entity(tableName = "habits")
data class HabitEntity(
    @PrimaryKey val key: String,
    val labelRu: String,
    val category: String,
    val sortOrder: Int = 0,
    val active: Boolean = true,
    val colorHex: String = "#1CD760"
)

@Entity(
    tableName = "calendar_tasks",
    indices = [Index(value = ["dateIso"])]
)
data class CalendarTaskEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val dateIso: String, // YYYY-MM-DD
    val title: String,
    val startMinuteOfDay: Int? = null, // null = all-day; 0..1439 = timed
    val durationMin: Int = 60,
    val notifyMinBefore: Int = 10,
    val completed: Boolean = false, // one-off tasks only; recurring tasks use completedDatesCsv
    val createdAtMs: Long = System.currentTimeMillis(),
    /** ISO day-of-week 1..7 (Mon..Sun) for weekly series starting at [dateIso]; null = one-off. */
    val repeatWeekday: Int? = null,
    /** Recurring only: comma-separated YYYY-MM-DD occurrences marked done. */
    val completedDatesCsv: String = "",
    /** Recurring only: comma-separated YYYY-MM-DD occurrences removed from the series. */
    val excludedDatesCsv: String = ""
)

@Entity(
    tableName = "day_notes",
    indices = [Index(value = ["dateIso"]), Index(value = ["watchReminderId"])]
)
data class DayNoteEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val dateIso: String, // YYYY-MM-DD
    val hour: Int = 9,
    val minute: Int = 0,
    val text: String,
    val completed: Boolean = false,
    val watchReminderId: Int? = null,
    val dirtyForWatch: Boolean = false,
    val pendingDelete: Boolean = false,
    val createdAtMs: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "habit_logs",
    primaryKeys = ["dateIso", "habitKey"]
)
data class HabitLogEntity(
    val dateIso: String,
    val habitKey: String,
    val completed: Boolean
)

@Entity(tableName = "smart_alarm_config")
data class SmartAlarmEntity(
    @PrimaryKey val id: Int = 1,
    val enabled: Boolean = true,
    val windowStartHour: Int = 7,
    val windowStartMinute: Int = 0,
    val windowEndHour: Int = 7,
    val windowEndMinute: Int = 30,
    val targetStage: String = "LIGHT",   // LIGHT (default per user)
    val useWhoopHaptics: Boolean = true,
    val usePhoneBackupSound: Boolean = true,
    val backupDelaySec: Int = 45,
    val lastTriggeredText: String? = null
)

@Entity(
    tableName = "unified_alarms",
    indices = [Index(value = ["watchAlarmId"])]
)
data class UnifiedAlarmEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val hour: Int = 7,
    val minute: Int = 30,
    val enabled: Boolean = true,
    /** Xiaomi V2 repeatMode: 0 = once, 1 = daily, 5 = weekly bitmask (repeatFlags) */
    val repeatMode: Int = 1,
    /** Weekday bitmask when repeatMode == 5: bit 0 = Mon (1) .. bit 6 = Sun (64) */
    val repeatFlags: Int = 0,
    /** 1:1 with Redmi Watch smart toggle (watch smart=1 -> true, smart=2 -> false). */
    val smartEnabled: Boolean = true,
    /** AI Light-sleep wake window before hour:minute when smartEnabled == true (15..45 min). */
    val smartWindowMin: Int = 30,
    val useWhoopHaptics: Boolean = true,
    val useWatchVibration: Boolean = true,
    val usePhoneBackupSound: Boolean = true,
    val backupDelaySec: Int = 45,
    val watchAlarmId: Int? = null,
    val dirtyForWatch: Boolean = false,
    val pendingDelete: Boolean = false,
    /** Temporarily pauses a repeating alarm's watch copy until deadline+90s after an early Light-sleep wake. */
    val suppressedUntilEpochMs: Long = 0L,
    val lastTriggeredText: String? = null,
    val createdAtMs: Long = System.currentTimeMillis()
) {
    fun windowStartHourMinute(): Pair<Int, Int> {
        val total = hour * 60 + minute
        val win = if (smartEnabled) smartWindowMin.coerceIn(5, 60) else 0
        val start = ((total - win) % 1440 + 1440) % 1440
        return (start / 60) to (start % 60)
    }

    fun watchSmartCode(): Int = if (smartEnabled) 1 else 2
}

@Entity(
    tableName = "body_measurements",
    indices = [Index(value = ["epochSec"], unique = true)]
)
data class BodyMeasurementEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val epochSec: Long,
    val dateIso: String,
    val weightKg: Double,
    val bmi: Double? = null,
    val bodyFatPct: Double? = null,
    val muscleMassKg: Double? = null,
    val waterPct: Double? = null,
    val boneMassKg: Double? = null,
    val visceralFat: Int? = null,
    val bmrKcal: Int? = null,
    val heartRateBpm: Int? = null,
    val impedanceLowOhm: Double? = null,
    val impedanceHighOhm: Double? = null,
    val measurementSeq: Long? = null,
    val sourceDevice: String = "Xiaomi Scale S400",
    val isDemo: Boolean = false
)

@Entity(
    tableName = "blood_pressure_measurements",
    indices = [Index(value = ["epochSec"], unique = true), Index(value = ["sessionId"])]
)
data class BloodPressureEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val epochSec: Long,
    val dateIso: String,
    val sysMmHg: Int,
    val diaMmHg: Int,
    val pulseBpm: Int? = null,
    val mapMmHg: Int? = null,
    val sessionId: String? = null,
    val readingIndex: Int = 0,
    val isSessionSummary: Boolean = false,
    val tripleMethodRu: String? = null,
    val rawSubReadingsJson: String = "",
    val irregularHeartbeat: Boolean = false,
    val afibDetected: Boolean = false,
    val bodyMovement: Boolean = false,
    val cuffWrapLoose: Boolean = false,
    val armSide: String = "LEFT",
    val contextTag: String = "",
    val note: String = "",
    val userSlot: Int = 1,
    val sourceDevice: String = "Omron M7 Intelli IT",
    val isDemo: Boolean = false,
    /** True when all sub-readings in this BP session had cuff-wrap or body-movement flags. */
    val isArtifactCompromised: Boolean = false
)
