package dev.takt.app.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

data class EpochHrRow(val epochSec: Long, val hrBpm: Int)

@Dao
interface TaktDao {
    // ── Raw 1Hz Biometric Samples ──
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSamples(samples: List<BiometricSampleEntity>)

    @Query("SELECT * FROM biometric_samples WHERE epochSec BETWEEN :fromSec AND :toSec ORDER BY epochSec ASC")
    suspend fun getSamplesBetween(fromSec: Long, toSec: Long): List<BiometricSampleEntity>

    @Query("SELECT epochSec, hrBpm FROM biometric_samples WHERE epochSec >= :fromSec AND opticalSaturated = 0 AND hrBpm BETWEEN 145 AND 225 ORDER BY epochSec ASC")
    suspend fun getHighHrCleanSamplesSince(fromSec: Long): List<EpochHrRow>

    @Query("SELECT COUNT(*) FROM biometric_samples")
    suspend fun countSamples(): Int

    @Query("SELECT MIN(epochSec) FROM biometric_samples")
    suspend fun getMinSampleEpoch(): Long?

    @Query("SELECT MAX(epochSec) FROM biometric_samples")
    suspend fun getMaxSampleEpoch(): Long?

    @Query("DELETE FROM biometric_samples WHERE epochSec < :cutoffEpochSec")
    suspend fun deleteSamplesOlderThan(cutoffEpochSec: Long): Int

    // ── Daily Summaries ──
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertDailySummary(summary: DailySummaryEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertDailySummaries(summaries: List<DailySummaryEntity>)

    @Query("SELECT * FROM daily_summaries ORDER BY dateIso DESC LIMIT :limit")
    fun observeRecentDailySummaries(limit: Int = 30): Flow<List<DailySummaryEntity>>

    @Query("SELECT * FROM daily_summaries ORDER BY dateIso DESC LIMIT 1")
    fun observeLatestDailySummary(): Flow<DailySummaryEntity?>

    @Query("SELECT * FROM daily_summaries ORDER BY dateIso DESC LIMIT :limit")
    suspend fun getRecentDailySummaries(limit: Int = 60): List<DailySummaryEntity>

    @Query("SELECT * FROM daily_summaries WHERE isDemo = 0 ORDER BY dateIso DESC LIMIT :limit")
    suspend fun getRealDailySummaries(limit: Int = 200): List<DailySummaryEntity>

    @Query("DELETE FROM daily_summaries WHERE isDemo = 1")
    suspend fun clearDemoDailySummaries()

    @Query("DELETE FROM daily_summaries WHERE sourceKind = 'WHOOP_1HZ' AND dateIso BETWEEN :fromIso AND :toIso")
    suspend fun deleteWhoop1HzSummariesInRange(fromIso: String, toIso: String)

    @Transaction
    suspend fun replaceWhoop1HzSummariesInRange(fromIso: String, toIso: String, summaries: List<DailySummaryEntity>) {
        deleteWhoop1HzSummariesInRange(fromIso, toIso)
        clearDemoDailySummaries()
        upsertDailySummaries(summaries)
    }

    @Query("DELETE FROM daily_summaries WHERE sourceKind = 'WHOOP_EXPORT'")
    suspend fun deleteWhoopExportSummaries()

    // ── Official WHOOP Reference Summaries (never overwritten by TAKT 1Hz recomputes) ──
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertWhoopReferenceSummaries(rows: List<WhoopReferenceSummaryEntity>)

    @Query("SELECT * FROM whoop_reference_summaries ORDER BY dateIso DESC LIMIT :limit")
    suspend fun getWhoopReferenceSummaries(limit: Int = 400): List<WhoopReferenceSummaryEntity>

    @Query("SELECT * FROM whoop_reference_summaries ORDER BY dateIso DESC LIMIT :limit")
    fun observeWhoopReferenceSummaries(limit: Int = 400): Flow<List<WhoopReferenceSummaryEntity>>

    // ── Workouts (All types synced from Redmi Watch 6 Lite + WHOOP) ──
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertWorkout(workout: WorkoutEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertWorkouts(workouts: List<WorkoutEntity>)

    @Query(
        "SELECT id, startTimeSec, endTimeSec, dateIso, sportKind, sportTitleRu, sourceDevice, " +
            "durationSec, distanceMeters, calories, avgPaceSecPerKm, bestPaceSecPerKm, " +
            "avgHr, maxHr, avgCadenceSpm, avgStrideCm, elevationGainM, strainImpact, " +
            "aerobicEffect, anaerobicEffect, vo2Max, hrZonesSecCsv, " +
            "poolLengthMeters, swimLaps, totalStrokes, avgSwolf, swimStyleRu, " +
            "'' AS gpsPointsJson, '' AS kmSplitsJson, '' AS swimLapsJson, " +
            "syncedAtEpochMs, isDemo, sRpe, legsFeel, '' AS redmiMinuteHrJson, " +
            "hrr60Bpm, hrr120Bpm, mechanicalLoad, dfaCleanWindows, dfaEstimatedLt1Hr, dfaEstimatedLt2Hr " +
            "FROM workouts ORDER BY startTimeSec DESC"
    )
    fun observeAllWorkouts(): Flow<List<WorkoutEntity>>

    @Query("SELECT * FROM workouts WHERE id = :id LIMIT 1")
    fun observeWorkoutById(id: Long): Flow<WorkoutEntity?>

    @Query("SELECT * FROM workouts WHERE id = :id LIMIT 1")
    suspend fun getWorkoutByIdOnce(id: Long): WorkoutEntity?

    @Query("UPDATE workouts SET sRpe = :sRpe, legsFeel = :legsFeel WHERE id = :id")
    suspend fun updateWorkoutFeedback(id: Long, sRpe: Int?, legsFeel: Int?)

    @Query("SELECT * FROM workouts ORDER BY startTimeSec DESC LIMIT 1")
    fun observeLatestWorkout(): Flow<WorkoutEntity?>

    @Query("SELECT * FROM workouts WHERE dateIso = :dateIso AND isDemo = 0")
    suspend fun getRealWorkoutsForDate(dateIso: String): List<WorkoutEntity>

    @Query(
        "SELECT id, startTimeSec, endTimeSec, dateIso, sportKind, sportTitleRu, sourceDevice, " +
            "durationSec, distanceMeters, calories, avgPaceSecPerKm, bestPaceSecPerKm, " +
            "avgHr, maxHr, avgCadenceSpm, avgStrideCm, elevationGainM, strainImpact, " +
            "aerobicEffect, anaerobicEffect, vo2Max, hrZonesSecCsv, " +
            "poolLengthMeters, swimLaps, totalStrokes, avgSwolf, swimStyleRu, " +
            "'' AS gpsPointsJson, '' AS kmSplitsJson, '' AS swimLapsJson, " +
            "syncedAtEpochMs, isDemo, sRpe, legsFeel, '' AS redmiMinuteHrJson, " +
            "hrr60Bpm, hrr120Bpm, mechanicalLoad, dfaCleanWindows, dfaEstimatedLt1Hr, dfaEstimatedLt2Hr " +
            "FROM workouts WHERE isDemo = 0 ORDER BY startTimeSec DESC"
    )
    suspend fun getRealWorkouts(): List<WorkoutEntity>

    @Query("DELETE FROM workouts WHERE isDemo = 1")
    suspend fun clearDemoWorkouts()

    @Query("DELETE FROM workouts WHERE sourceDevice = :sourceDevice")
    suspend fun deleteWhoopExportWorkouts(sourceDevice: String)

    @Query("SELECT * FROM workouts WHERE isDemo = 0 AND startTimeSec BETWEEN :fromSec AND :toSec LIMIT 1")
    suspend fun findWorkoutNear(fromSec: Long, toSec: Long): WorkoutEntity?

    @Query("SELECT * FROM workouts WHERE isDemo = 0 AND startTimeSec <= :endWithMargin AND endTimeSec >= :startWithMargin ORDER BY startTimeSec ASC")
    suspend fun findOverlappingWorkouts(startWithMargin: Long, endWithMargin: Long): List<WorkoutEntity>

    @Query("DELETE FROM workouts WHERE id = :id")
    suspend fun deleteWorkoutById(id: Long)

    // ── Journal & Structured AI Factors ──
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertJournalEntry(entry: JournalEntryEntity)

    @Query("SELECT * FROM journal_entries ORDER BY dateIso DESC")
    fun observeJournalEntries(): Flow<List<JournalEntryEntity>>

    @Query("SELECT * FROM journal_entries WHERE dateIso = :dateIso LIMIT 1")
    suspend fun getJournalEntry(dateIso: String): JournalEntryEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertJournalFactors(factors: List<JournalFactorEntity>)

    @Query("DELETE FROM journal_factors WHERE entryDateIso = :entryDateIso")
    suspend fun deleteFactorsForEntry(entryDateIso: String)

    @Query("SELECT * FROM journal_factors ORDER BY entryDateIso DESC")
    fun observeAllFactors(): Flow<List<JournalFactorEntity>>

    @Query("DELETE FROM journal_entries WHERE dateIso = :dateIso")
    suspend fun deleteJournalEntry(dateIso: String)

    @Query("UPDATE journal_entries SET isIllness = :isIllness WHERE dateIso = :dateIso")
    suspend fun setJournalIllness(dateIso: String, isIllness: Boolean)

    @Query("DELETE FROM journal_entries WHERE isDemo = 1")
    suspend fun clearDemoJournalEntries()

    @Query("DELETE FROM journal_entries WHERE aiSummaryRu = :summaryRu")
    suspend fun deleteWhoopExportJournalEntries(summaryRu: String)

    @Query("DELETE FROM journal_factors WHERE entryDateIso NOT IN (SELECT dateIso FROM journal_entries)")
    suspend fun clearOrphanJournalFactors()

    // ── Habits ──
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertHabits(habits: List<HabitEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertHabit(habit: HabitEntity)

    @Query("SELECT * FROM habits WHERE active = 1 ORDER BY sortOrder ASC")
    fun observeActiveHabits(): Flow<List<HabitEntity>>

    @Query("SELECT COUNT(*) FROM habits")
    suspend fun countHabits(): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertHabitLog(log: HabitLogEntity)

    @Query("SELECT * FROM habit_logs WHERE dateIso = :dateIso")
    fun observeHabitLogsForDate(dateIso: String): Flow<List<HabitLogEntity>>

    @Query("SELECT * FROM habit_logs WHERE completed = 1")
    fun observeAllCompletedHabitLogs(): Flow<List<HabitLogEntity>>

    @Query("UPDATE habits SET active = :active WHERE `key` = :key")
    suspend fun setHabitActive(key: String, active: Boolean)

    @Query("UPDATE habits SET labelRu = :labelRu, colorHex = :colorHex WHERE `key` = :key")
    suspend fun updateHabitMeta(key: String, labelRu: String, colorHex: String)

    // ── Calendar Tasks (synced to Redmi Watch Calendar) ──
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertCalendarTask(task: CalendarTaskEntity): Long

    @Query(
        "SELECT * FROM calendar_tasks " +
            "ORDER BY dateIso ASC, CASE WHEN startMinuteOfDay IS NULL THEN -1 ELSE startMinuteOfDay END ASC, id ASC"
    )
    fun observeAllCalendarTasks(): Flow<List<CalendarTaskEntity>>

    @Query(
        "SELECT * FROM calendar_tasks " +
            "WHERE completed = 0 AND dateIso BETWEEN :fromIso AND :toIso " +
            "ORDER BY dateIso ASC, CASE WHEN startMinuteOfDay IS NULL THEN -1 ELSE startMinuteOfDay END ASC"
    )
    suspend fun getUpcomingActiveCalendarTasks(fromIso: String, toIso: String): List<CalendarTaskEntity>

    @Query("SELECT * FROM calendar_tasks WHERE id = :id LIMIT 1")
    suspend fun getCalendarTaskById(id: Long): CalendarTaskEntity?

    @Query("SELECT * FROM calendar_tasks")
    suspend fun getAllCalendarTasks(): List<CalendarTaskEntity>

    @Query("UPDATE calendar_tasks SET completed = :completed WHERE id = :id")
    suspend fun setCalendarTaskCompleted(id: Long, completed: Boolean)

    @Query("DELETE FROM calendar_tasks WHERE id = :id")
    suspend fun deleteCalendarTask(id: Long)

    // ── Day Notes (two-way synced with Redmi Watch Reminders) ──
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertDayNote(note: DayNoteEntity): Long

    @Query("SELECT * FROM day_notes WHERE pendingDelete = 0 ORDER BY dateIso ASC, hour ASC, minute ASC, id ASC")
    fun observeVisibleDayNotes(): Flow<List<DayNoteEntity>>

    @Query("SELECT * FROM day_notes ORDER BY id ASC")
    suspend fun getAllDayNotesRaw(): List<DayNoteEntity>

    @Query("SELECT * FROM day_notes WHERE id = :id LIMIT 1")
    suspend fun getDayNoteById(id: Long): DayNoteEntity?

    @Query("DELETE FROM day_notes WHERE id = :id")
    suspend fun hardDeleteDayNote(id: Long)

    // ── Smart Alarm (legacy single-row config kept for backward compatibility) ──
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSmartAlarm(config: SmartAlarmEntity)

    @Query("SELECT * FROM smart_alarm_config WHERE id = 1 LIMIT 1")
    fun observeSmartAlarm(): Flow<SmartAlarmEntity?>

    @Query("SELECT * FROM smart_alarm_config WHERE id = 1 LIMIT 1")
    suspend fun getSmartAlarm(): SmartAlarmEntity?

    // ── Unified Alarms (two-way synced between ТАКТ, Redmi Watch 6 Lite, and WHOOP 5.0 MG) ──
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertUnifiedAlarm(alarm: UnifiedAlarmEntity): Long

    @Query("SELECT * FROM unified_alarms WHERE pendingDelete = 0 ORDER BY hour ASC, minute ASC, id ASC")
    fun observeVisibleUnifiedAlarms(): Flow<List<UnifiedAlarmEntity>>

    @Query("SELECT * FROM unified_alarms ORDER BY id ASC")
    suspend fun getAllUnifiedAlarmsRaw(): List<UnifiedAlarmEntity>

    @Query("SELECT * FROM unified_alarms WHERE id = :id LIMIT 1")
    suspend fun getUnifiedAlarmById(id: Long): UnifiedAlarmEntity?

    @Query("DELETE FROM unified_alarms WHERE id = :id")
    suspend fun hardDeleteUnifiedAlarm(id: Long)

    // ── Body Composition & Weight (Xiaomi Scale S400 + Manual) ──
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertBodyMeasurement(measurement: BodyMeasurementEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertBodyMeasurements(measurements: List<BodyMeasurementEntity>)

    @Query("SELECT * FROM body_measurements ORDER BY epochSec DESC LIMIT :limit")
    fun observeBodyMeasurements(limit: Int = 60): Flow<List<BodyMeasurementEntity>>

    @Query("SELECT * FROM body_measurements ORDER BY epochSec DESC LIMIT 1")
    fun observeLatestBodyMeasurement(): Flow<BodyMeasurementEntity?>

    @Query("SELECT * FROM body_measurements ORDER BY epochSec DESC LIMIT 1")
    suspend fun getLatestBodyMeasurementOnce(): BodyMeasurementEntity?

    @Query("SELECT * FROM body_measurements WHERE isDemo = 0 ORDER BY epochSec DESC LIMIT :limit")
    suspend fun getRealBodyMeasurements(limit: Int = 60): List<BodyMeasurementEntity>

    @Query("SELECT * FROM body_measurements WHERE isDemo = 0 AND epochSec BETWEEN :fromSec AND :toSec LIMIT 1")
    suspend fun findBodyMeasurementNear(fromSec: Long, toSec: Long): BodyMeasurementEntity?

    @Query("SELECT * FROM body_measurements WHERE isDemo = 0 AND epochSec BETWEEN :fromSec AND :toSec ORDER BY epochSec DESC")
    suspend fun getBodyMeasurementsInRange(fromSec: Long, toSec: Long): List<BodyMeasurementEntity>

    @Query("SELECT * FROM body_measurements WHERE id = :id LIMIT 1")
    suspend fun getBodyMeasurementById(id: Long): BodyMeasurementEntity?

    @Query("DELETE FROM body_measurements WHERE id = :id")
    suspend fun deleteBodyMeasurement(id: Long)

    @Query("DELETE FROM body_measurements WHERE isDemo = 1")
    suspend fun clearDemoBodyMeasurements()

    // ── Blood Pressure (Omron M7 Intelli IT + Guided Triple Measurement + Manual) ──
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertBloodPressure(measurement: BloodPressureEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertBloodPressures(measurements: List<BloodPressureEntity>)

    @Query("SELECT * FROM blood_pressure_measurements ORDER BY epochSec DESC LIMIT :limit")
    fun observeBloodPressures(limit: Int = 200): Flow<List<BloodPressureEntity>>

    @Query("SELECT * FROM blood_pressure_measurements ORDER BY epochSec DESC LIMIT 1")
    fun observeLatestBloodPressure(): Flow<BloodPressureEntity?>

    @Query("SELECT * FROM blood_pressure_measurements WHERE isDemo = 0 AND epochSec BETWEEN :fromSec AND :toSec LIMIT 1")
    suspend fun findBloodPressureNear(fromSec: Long, toSec: Long): BloodPressureEntity?

    @Query("SELECT * FROM blood_pressure_measurements WHERE isDemo = 0 AND epochSec BETWEEN :fromSec AND :toSec ORDER BY epochSec DESC")
    suspend fun getBloodPressuresInRange(fromSec: Long, toSec: Long): List<BloodPressureEntity>

    @Query("SELECT * FROM blood_pressure_measurements WHERE id = :id LIMIT 1")
    suspend fun getBloodPressureById(id: Long): BloodPressureEntity?

    @Query("DELETE FROM blood_pressure_measurements WHERE id = :id")
    suspend fun deleteBloodPressureById(id: Long)

    @Transaction
    suspend fun replaceBloodPressureRow(oldId: Long, updated: BloodPressureEntity) {
        deleteBloodPressureById(oldId)
        upsertBloodPressure(updated)
    }

    @Query("DELETE FROM blood_pressure_measurements WHERE sessionId = :sessionId")
    suspend fun deleteBloodPressureBySession(sessionId: String)

    @Query("DELETE FROM blood_pressure_measurements WHERE isDemo = 1")
    suspend fun clearDemoBloodPressures()
}
