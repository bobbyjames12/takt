package dev.takt.app.data.db

import android.content.Context
import android.util.Log
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import java.io.File
import java.time.LocalDate

@Database(
    entities = [
        BiometricSampleEntity::class,
        DailySummaryEntity::class,
        WhoopReferenceSummaryEntity::class,
        WorkoutEntity::class,
        JournalEntryEntity::class,
        JournalFactorEntity::class,
        HabitEntity::class,
        HabitLogEntity::class,
        CalendarTaskEntity::class,
        DayNoteEntity::class,
        SmartAlarmEntity::class,
        UnifiedAlarmEntity::class,
        BodyMeasurementEntity::class,
        BloodPressureEntity::class
    ],
    version = 14,
    exportSchema = true
)
abstract class TaktDatabase : RoomDatabase() {
    abstract fun dao(): TaktDao

    companion object {
        @Volatile
        private var instance: TaktDatabase? = null

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE biometric_samples ADD COLUMN opticalSaturated INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE daily_summaries ADD COLUMN napMin INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE daily_summaries ADD COLUMN quietHrr REAL")
                db.execSQL("ALTER TABLE daily_summaries ADD COLUMN energyKcal INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE daily_summaries ADD COLUMN acwrRatio REAL")
                db.execSQL("ALTER TABLE daily_summaries ADD COLUMN ctlLoad REAL")
                db.execSQL("ALTER TABLE daily_summaries ADD COLUMN atlLoad REAL")
                db.execSQL("ALTER TABLE daily_summaries ADD COLUMN bodyInsightRu TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE daily_summaries ADD COLUMN sourceKind TEXT NOT NULL DEFAULT 'WHOOP_1HZ'")
            }
        }

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE workouts ADD COLUMN sRpe INTEGER")
                db.execSQL("ALTER TABLE workouts ADD COLUMN legsFeel INTEGER")
                db.execSQL("ALTER TABLE journal_entries ADD COLUMN isIllness INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE journal_factors ADD COLUMN hoursBeforeSleep REAL")
            }
        }

        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `blood_pressure_measurements` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `epochSec` INTEGER NOT NULL,
                        `dateIso` TEXT NOT NULL,
                        `sysMmHg` INTEGER NOT NULL,
                        `diaMmHg` INTEGER NOT NULL,
                        `pulseBpm` INTEGER,
                        `mapMmHg` INTEGER,
                        `sessionId` TEXT,
                        `readingIndex` INTEGER NOT NULL DEFAULT 0,
                        `isSessionSummary` INTEGER NOT NULL DEFAULT 0,
                        `tripleMethodRu` TEXT,
                        `rawSubReadingsJson` TEXT NOT NULL DEFAULT '',
                        `irregularHeartbeat` INTEGER NOT NULL DEFAULT 0,
                        `afibDetected` INTEGER NOT NULL DEFAULT 0,
                        `bodyMovement` INTEGER NOT NULL DEFAULT 0,
                        `cuffWrapLoose` INTEGER NOT NULL DEFAULT 0,
                        `armSide` TEXT NOT NULL DEFAULT 'LEFT',
                        `contextTag` TEXT NOT NULL DEFAULT '',
                        `note` TEXT NOT NULL DEFAULT '',
                        `userSlot` INTEGER NOT NULL DEFAULT 1,
                        `sourceDevice` TEXT NOT NULL DEFAULT 'Omron M7 Intelli IT',
                        `isDemo` INTEGER NOT NULL DEFAULT 0
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_blood_pressure_measurements_epochSec` ON `blood_pressure_measurements` (`epochSec`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_blood_pressure_measurements_sessionId` ON `blood_pressure_measurements` (`sessionId`)")
            }
        }

        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("DROP INDEX IF EXISTS `index_biometric_samples_epochSec`")
            }
        }

        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE habits ADD COLUMN colorHex TEXT NOT NULL DEFAULT '#1CD760'")
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `calendar_tasks` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `dateIso` TEXT NOT NULL,
                        `title` TEXT NOT NULL,
                        `startMinuteOfDay` INTEGER,
                        `durationMin` INTEGER NOT NULL DEFAULT 60,
                        `notifyMinBefore` INTEGER NOT NULL DEFAULT 10,
                        `completed` INTEGER NOT NULL DEFAULT 0,
                        `createdAtMs` INTEGER NOT NULL DEFAULT 0
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_calendar_tasks_dateIso` ON `calendar_tasks` (`dateIso`)")
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `day_notes` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `dateIso` TEXT NOT NULL,
                        `hour` INTEGER NOT NULL DEFAULT 9,
                        `minute` INTEGER NOT NULL DEFAULT 0,
                        `text` TEXT NOT NULL,
                        `completed` INTEGER NOT NULL DEFAULT 0,
                        `watchReminderId` INTEGER,
                        `dirtyForWatch` INTEGER NOT NULL DEFAULT 0,
                        `pendingDelete` INTEGER NOT NULL DEFAULT 0,
                        `createdAtMs` INTEGER NOT NULL DEFAULT 0
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_day_notes_dateIso` ON `day_notes` (`dateIso`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_day_notes_watchReminderId` ON `day_notes` (`watchReminderId`)")
            }
        }

        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE biometric_samples ADD COLUMN stepCadence INTEGER")
                db.execSQL("ALTER TABLE biometric_samples ADD COLUMN activityClass INTEGER")
                db.execSQL("ALTER TABLE biometric_samples ADD COLUMN signalQualityLogVar REAL")
                db.execSQL("ALTER TABLE daily_summaries ADD COLUMN quietMotionG REAL")
                db.execSQL("ALTER TABLE daily_summaries ADD COLUMN wearSite TEXT NOT NULL DEFAULT 'RIGHT_WRIST'")
                db.execSQL("ALTER TABLE daily_summaries ADD COLUMN autonomicLoadPct INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE workouts ADD COLUMN redmiMinuteHrJson TEXT NOT NULL DEFAULT ''")
            }
        }

        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE calendar_tasks ADD COLUMN repeatWeekday INTEGER")
                db.execSQL("ALTER TABLE calendar_tasks ADD COLUMN completedDatesCsv TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE calendar_tasks ADD COLUMN excludedDatesCsv TEXT NOT NULL DEFAULT ''")
                seedWeeklyFasting(db)
            }
        }

        val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE daily_summaries ADD COLUMN spo2LowPct REAL")
                db.execSQL("ALTER TABLE daily_summaries ADD COLUMN spo2DesatPerHour REAL")
                db.execSQL("ALTER TABLE daily_summaries ADD COLUMN spo2ValidMin INTEGER")
                db.execSQL("ALTER TABLE daily_summaries ADD COLUMN daytimeRestHrBpm REAL")
                db.execSQL("ALTER TABLE daily_summaries ADD COLUMN daytimeRestRmssdMs REAL")
                db.execSQL("ALTER TABLE daily_summaries ADD COLUMN recoveryStatus TEXT NOT NULL DEFAULT 'READY'")
                db.execSQL("ALTER TABLE daily_summaries ADD COLUMN hrvQuality TEXT NOT NULL DEFAULT 'HIGH'")
                db.execSQL("ALTER TABLE daily_summaries ADD COLUMN hrvValidWindows INTEGER")
                db.execSQL("ALTER TABLE daily_summaries ADD COLUMN rhrQuality TEXT NOT NULL DEFAULT 'HIGH'")
                db.execSQL("ALTER TABLE daily_summaries ADD COLUMN sleepStageConfidence REAL")
                db.execSQL("ALTER TABLE blood_pressure_measurements ADD COLUMN isArtifactCompromised INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `whoop_reference_summaries` (
                        `dateIso` TEXT NOT NULL,
                        `recoveryPct` INTEGER NOT NULL,
                        `hrvRmssdMs` REAL NOT NULL,
                        `rhrBpm` REAL NOT NULL,
                        `strainScore` REAL NOT NULL,
                        `sleepTotalMin` INTEGER NOT NULL,
                        `deepMin` INTEGER NOT NULL,
                        `remMin` INTEGER NOT NULL,
                        `lightMin` INTEGER NOT NULL,
                        `awakeMin` INTEGER NOT NULL,
                        `sleepEfficiencyPct` INTEGER NOT NULL,
                        `sleepPerformancePct` INTEGER NOT NULL,
                        `sleepStartEpochSec` INTEGER NOT NULL,
                        `sleepEndEpochSec` INTEGER NOT NULL,
                        `respiratoryRateBpm` REAL,
                        `skinTempC` REAL,
                        `spo2Pct` REAL,
                        `importedAtEpochMs` INTEGER NOT NULL,
                        PRIMARY KEY(`dateIso`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    INSERT OR IGNORE INTO `whoop_reference_summaries` (
                        dateIso, recoveryPct, hrvRmssdMs, rhrBpm, strainScore,
                        sleepTotalMin, deepMin, remMin, lightMin, awakeMin,
                        sleepEfficiencyPct, sleepPerformancePct, sleepStartEpochSec, sleepEndEpochSec,
                        respiratoryRateBpm, skinTempC, spo2Pct, importedAtEpochMs
                    )
                    SELECT dateIso, recoveryPct, hrvRmssdMs, rhrBpm, strainScore,
                           sleepTotalMin, deepMin, remMin, lightMin, awakeMin,
                           sleepEfficiencyPct, sleepPerformancePct, sleepStartEpochSec, sleepEndEpochSec,
                           respiratoryRateBpm, skinTempC, spo2Pct, 0
                    FROM `daily_summaries`
                    WHERE sourceKind = 'WHOOP_EXPORT' AND isDemo = 0
                    """.trimIndent()
                )
            }
        }

        val MIGRATION_13_14 = object : Migration(13, 14) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `unified_alarms` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `hour` INTEGER NOT NULL DEFAULT 7,
                        `minute` INTEGER NOT NULL DEFAULT 30,
                        `enabled` INTEGER NOT NULL DEFAULT 1,
                        `repeatMode` INTEGER NOT NULL DEFAULT 1,
                        `repeatFlags` INTEGER NOT NULL DEFAULT 0,
                        `smartEnabled` INTEGER NOT NULL DEFAULT 1,
                        `smartWindowMin` INTEGER NOT NULL DEFAULT 30,
                        `useWhoopHaptics` INTEGER NOT NULL DEFAULT 1,
                        `useWatchVibration` INTEGER NOT NULL DEFAULT 1,
                        `usePhoneBackupSound` INTEGER NOT NULL DEFAULT 1,
                        `backupDelaySec` INTEGER NOT NULL DEFAULT 45,
                        `watchAlarmId` INTEGER,
                        `dirtyForWatch` INTEGER NOT NULL DEFAULT 0,
                        `pendingDelete` INTEGER NOT NULL DEFAULT 0,
                        `suppressedUntilEpochMs` INTEGER NOT NULL DEFAULT 0,
                        `lastTriggeredText` TEXT,
                        `createdAtMs` INTEGER NOT NULL DEFAULT 0
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_unified_alarms_watchAlarmId` ON `unified_alarms` (`watchAlarmId`)")
                // Migrate legacy single SmartAlarmEntity into unified_alarms without losing schedule or toggles
                db.execSQL(
                    """
                    INSERT INTO `unified_alarms` (
                        hour, minute, enabled, repeatMode, repeatFlags, smartEnabled, smartWindowMin,
                        useWhoopHaptics, useWatchVibration, usePhoneBackupSound, backupDelaySec,
                        watchAlarmId, dirtyForWatch, pendingDelete, suppressedUntilEpochMs, lastTriggeredText, createdAtMs
                    )
                    SELECT
                        windowEndHour,
                        windowEndMinute,
                        enabled,
                        1,
                        0,
                        1,
                        CASE
                            WHEN ((windowEndHour * 60 + windowEndMinute) - (windowStartHour * 60 + windowStartMinute) + 1440) % 1440 BETWEEN 5 AND 60
                            THEN ((windowEndHour * 60 + windowEndMinute) - (windowStartHour * 60 + windowStartMinute) + 1440) % 1440
                            ELSE 30
                        END,
                        useWhoopHaptics,
                        1,
                        usePhoneBackupSound,
                        backupDelaySec,
                        NULL,
                        0,
                        0,
                        0,
                        lastTriggeredText,
                        0
                    FROM `smart_alarm_config`
                    WHERE id = 1
                    """.trimIndent()
                )
            }
        }

        /** One-day fast every Saturday (all-day weekly series starting this/next Saturday). */
        internal fun seedWeeklyFasting(db: SupportSQLiteDatabase) {
            val start = java.time.LocalDate.now()
                .with(java.time.temporal.TemporalAdjusters.nextOrSame(java.time.DayOfWeek.SATURDAY))
            db.execSQL(
                "INSERT INTO calendar_tasks (dateIso, title, startMinuteOfDay, durationMin, notifyMinBefore, completed, createdAtMs, repeatWeekday, completedDatesCsv, excludedDatesCsv) " +
                    "VALUES (?, ?, NULL, 1440, 0, 0, ?, 6, '', '')",
                arrayOf<Any>(start.toString(), "Голодание", System.currentTimeMillis())
            )
        }

        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE daily_summaries ADD COLUMN sleepSolMin INTEGER")
                db.execSQL("ALTER TABLE daily_summaries ADD COLUMN sleepWasoMin INTEGER")
                db.execSQL("ALTER TABLE daily_summaries ADD COLUMN sleepAwakenings INTEGER")
                db.execSQL("ALTER TABLE daily_summaries ADD COLUMN sleepSriPct INTEGER")
                db.execSQL("ALTER TABLE daily_summaries ADD COLUMN circadianPenaltyPct INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE daily_summaries ADD COLUMN hrv7dRollingMs REAL")
                db.execSQL("ALTER TABLE daily_summaries ADD COLUMN hrv7dCvPct REAL")
                db.execSQL("ALTER TABLE daily_summaries ADD COLUMN autonomicState TEXT NOT NULL DEFAULT 'BALANCED'")
                db.execSQL("ALTER TABLE daily_summaries ADD COLUMN illnessRisk0To1 REAL NOT NULL DEFAULT 0.0")
                db.execSQL("ALTER TABLE daily_summaries ADD COLUMN hrDipPct REAL")
                db.execSQL("ALTER TABLE daily_summaries ADD COLUMN trainingMonotony REAL")
                db.execSQL("ALTER TABLE daily_summaries ADD COLUMN effectiveStrainCost REAL")
                db.execSQL("ALTER TABLE daily_summaries ADD COLUMN mechanicalLoad INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE workouts ADD COLUMN hrr60Bpm INTEGER")
                db.execSQL("ALTER TABLE workouts ADD COLUMN hrr120Bpm INTEGER")
                db.execSQL("ALTER TABLE workouts ADD COLUMN mechanicalLoad INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE workouts ADD COLUMN dfaCleanWindows INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE workouts ADD COLUMN dfaEstimatedLt1Hr INTEGER")
                db.execSQL("ALTER TABLE workouts ADD COLUMN dfaEstimatedLt2Hr INTEGER")
            }
        }

        private const val DB_NAME = "takt_local.db"
        private val backupLock = Any()

        /**
         * Exports a transactionally consistent, compacted single-file SQLite snapshot using
         * `VACUUM INTO` into a sibling temp file, then atomically renames it into [destFile].
         */
        fun exportDatabaseToFile(context: Context, destFile: File): Boolean {
            return synchronized(backupLock) {
                destFile.parentFile?.mkdirs()
                val tmp = File(destFile.parentFile, "${destFile.name}.tmp")
                var succeeded = false
                try {
                    if (tmp.exists()) tmp.delete()
                    val db = getInstance(context).openHelper.writableDatabase
                    val escapedPath = tmp.absolutePath.replace("'", "''")
                    db.execSQL("VACUUM INTO '$escapedPath'")
                    if (tmp.exists() && tmp.length() > 0L) {
                        succeeded = tmp.renameTo(destFile) || run {
                            if (destFile.exists()) destFile.delete()
                            tmp.renameTo(destFile)
                        }
                    }
                    succeeded
                } catch (e: Exception) {
                    Log.w("TaktDatabase", "VACUUM INTO export failed: ${e.message}")
                    false
                } finally {
                    if (!succeeded && tmp.exists()) {
                        tmp.delete()
                    }
                }
            }
        }

        /**
         * Creates a non-destructive daily atomic snapshot `snap_YYYY-MM-DD/takt_local.db`
         * in filesDir/db_backups via `VACUUM INTO` so live WAL writes never corrupt backups.
         */
        fun backupDatabaseFilesIfNeeded(context: Context) {
            synchronized(backupLock) {
                runCatching {
                    val appCtx = context.applicationContext
                    val dbFile = appCtx.getDatabasePath(DB_NAME)
                    if (!dbFile.exists()) return
                    val backupsDir = File(appCtx.filesDir, "db_backups")
                    val targetDir = File(backupsDir, "snap_${LocalDate.now()}")
                    val targetFile = File(targetDir, DB_NAME)
                    if (targetFile.exists() && targetFile.length() > 0L) return
                    targetDir.mkdirs()
                    val ok = exportDatabaseToFile(appCtx, targetFile)
                    if (!ok) {
                        if (targetDir.listFiles().isNullOrEmpty()) targetDir.delete()
                        return
                    }
                    // Keep only the 2 newest snapshots by directory name
                    backupsDir.listFiles()
                        ?.filter { it.isDirectory && it.name.startsWith("snap_") }
                        ?.sortedByDescending { it.name }
                        ?.drop(2)
                        ?.forEach { it.deleteRecursively() }
                }
            }
        }

        fun getInstance(context: Context): TaktDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    TaktDatabase::class.java,
                    DB_NAME
                ).addMigrations(MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12, MIGRATION_12_13, MIGRATION_13_14)
                    .addCallback(object : RoomDatabase.Callback() {
                        override fun onCreate(db: SupportSQLiteDatabase) {
                            seedWeeklyFasting(db)
                        }
                    })
                    .build()
                    .also { instance = it }
            }
    }
}
