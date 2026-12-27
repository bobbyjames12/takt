package dev.takt.app.data

import dev.takt.app.ai.JournalAiService
import dev.takt.app.compute.BaselineHistory
import dev.takt.app.compute.BloodPressureAnalyzer
import dev.takt.app.compute.baseline.PersonalBaselineEngine
import dev.takt.app.compute.core.MeasurementQuality
import dev.takt.app.compute.core.MetricSource
import dev.takt.app.compute.extract.MaxHrEstimator
import dev.takt.app.compute.extract.MaxHrPeakEvent
import dev.takt.app.compute.CorrelationEngine
import dev.takt.app.compute.FactorImpact
import dev.takt.app.compute.HrvAndStressEngine
import dev.takt.app.compute.OneHzSample
import dev.takt.app.compute.RecoveryAndStrainEngine
import dev.takt.app.compute.SleepStage
import dev.takt.app.compute.SleepStageEngine
import dev.takt.app.compute.pipeline.DailyRecomputePipeline
import dev.takt.app.compute.sleep.CircadianAndSleepQualityEngine
import dev.takt.app.compute.strain.DfaAlpha1Analyzer
import dev.takt.app.compute.strain.MechanicalLoadAnalyzer
import dev.takt.app.compute.strain.PersonalStrainCalibrator
import dev.takt.app.compute.strain.PhysiologicalCycleSegmenter
import dev.takt.app.compute.strain.PostWorkoutHrrAnalyzer
import dev.takt.app.compute.strain.SignalConditioner
import dev.takt.app.compute.strain.StrainCalibration
import dev.takt.app.compute.strain.StrainEngine
import dev.takt.app.compute.strain.WorkoutFusionResolver
import dev.takt.app.data.db.BiometricSampleEntity
import dev.takt.app.data.db.BloodPressureEntity
import dev.takt.app.data.db.BodyMeasurementEntity
import dev.takt.app.data.db.CalendarTaskEntity
import dev.takt.app.data.db.DailySummaryEntity
import dev.takt.app.data.db.DayNoteEntity
import dev.takt.app.data.db.HabitEntity
import dev.takt.app.data.db.HabitLogEntity
import dev.takt.app.data.db.JournalEntryEntity
import dev.takt.app.data.db.JournalFactorEntity
import dev.takt.app.alarm.SmartAlarmEngine
import dev.takt.app.alarm.SmartAlarmScheduler
import dev.takt.app.data.db.SmartAlarmEntity
import dev.takt.app.data.db.TaktDao
import dev.takt.app.data.db.UnifiedAlarmEntity
import dev.takt.app.data.db.WorkoutEntity
import dev.takt.app.data.db.toWhoopReferenceEntity
import dev.takt.app.protocol.omron.OmronBpProtocol
import dev.takt.app.protocol.whoop.WhoopDecoders
import dev.takt.app.protocol.xiaomi.WatchAlarmReconciler
import dev.takt.app.protocol.xiaomi.WatchNoteReconciler
import dev.takt.app.protocol.xiaomi.XiaomiScaleS400Decoder
import dev.takt.app.protocol.xiaomi.XiaomiWatchClient
import dev.takt.app.protocol.xiaomi.XiaomiWireProto
import dev.takt.app.protocol.xiaomi.XiaomiWorkoutParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.InputStream
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

class TaktRepository(
    private val dao: TaktDao,
    private val secureStore: SecureStore,
    private val journalAi: JournalAiService
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val recomputeMutex = Mutex()
    private val bodyMutex = Mutex()
    private val bpMutex = Mutex()
    private val notesSyncMutex = Mutex()
    private val inFlightNoteCreateMs = ConcurrentHashMap<Long, Long>()
    private val alarmsSyncMutex = Mutex()
    private val inFlightAlarmCreateMs = ConcurrentHashMap<Long, Long>()
    private val pendingDirtyMinEpochSec = AtomicLong(Long.MAX_VALUE)
    // Dirty watermark for incremental WHOOP recompute (epochs modified since last full pass)
    @Volatile private var lastPruneWallMs: Long = 0L

    private fun updateDirtyMin(epochSec: Long) {
        if (epochSec <= 0L) return
        pendingDirtyMinEpochSec.accumulateAndGet(epochSec) { prev, next -> if (next < prev) next else prev }
    }

    @Serializable
    data class HypnoBlock(val s: Int, val m: Int) // s: 0=AWAKE, 1=LIGHT, 2=DEEP, 3=REM

    @Serializable
    data class GpsPointDto(val lat: Double, val lon: Double, val hr: Int? = null, val pace: Int? = null, val alt: Float? = null)

    @Serializable
    data class KmSplitDto(val km: Int, val distM: Int, val sec: Int, val pace: Int, val hr: Int? = null, val cad: Int? = null)

    @Serializable
    data class SwimLapDto(val lap: Int, val sec: Int, val strokes: Int, val swolf: Int, val style: String, val hr: Int? = null)

    @Serializable
    data class SubBpDto(
        val sys: Int,
        val dia: Int,
        val pulse: Int? = null,
        val epochSec: Long = 0L,
        val ihb: Boolean = false,
        val mov: Boolean = false,
        val afib: Boolean = false,
        val cuffLoose: Boolean = false
    )

    val latestDailySummary: Flow<DailySummaryEntity?> = dao.observeLatestDailySummary()
    val recentDailySummaries: Flow<List<DailySummaryEntity>> = dao.observeRecentDailySummaries(180)
    val allWorkouts: Flow<List<WorkoutEntity>> = dao.observeAllWorkouts()
    val latestWorkout: Flow<WorkoutEntity?> = dao.observeLatestWorkout()
    val journalEntries: Flow<List<JournalEntryEntity>> = dao.observeJournalEntries()
    val allFactors: Flow<List<JournalFactorEntity>> = dao.observeAllFactors()
    val activeHabits: Flow<List<HabitEntity>> = dao.observeActiveHabits()
    val allCompletedHabitLogs: Flow<List<HabitLogEntity>> = dao.observeAllCompletedHabitLogs()
    val allCalendarTasks: Flow<List<CalendarTaskEntity>> = dao.observeAllCalendarTasks()
    val visibleDayNotes: Flow<List<DayNoteEntity>> = dao.observeVisibleDayNotes()
    val smartAlarm: Flow<SmartAlarmEntity?> = dao.observeSmartAlarm()
    val unifiedAlarms: Flow<List<UnifiedAlarmEntity>> = dao.observeVisibleUnifiedAlarms()
    val latestBodyMeasurement: Flow<BodyMeasurementEntity?> = dao.observeLatestBodyMeasurement()
    val recentBodyMeasurements: Flow<List<BodyMeasurementEntity>> = dao.observeBodyMeasurements(60)
    val latestBloodPressure: Flow<BloodPressureEntity?> = dao.observeLatestBloodPressure()
    val recentBloodPressures: Flow<List<BloodPressureEntity>> = dao.observeBloodPressures(200)

    fun observeWorkoutById(id: Long): Flow<WorkoutEntity?> = dao.observeWorkoutById(id)

    fun observeHabitLogsForDate(dateIso: String): Flow<List<HabitLogEntity>> =
        dao.observeHabitLogsForDate(dateIso)

    fun observeHabitLogsToday(): Flow<List<HabitLogEntity>> =
        dao.observeHabitLogsForDate(LocalDate.now().toString())

    /** Live statistical factor correlations (journal AI factors + completed habits -> next morning Recovery/HRV, illness & low-quality days masked) */
    val factorImpacts: Flow<List<FactorImpact>> = combine(
        recentDailySummaries,
        allFactors,
        dao.observeAllCompletedHabitLogs(),
        activeHabits,
        journalEntries
    ) { summaries, factors, habitLogs, habits, entries ->
        val summaryByDate = summaries.associateBy { it.dateIso }
        val metricsByDate = summaries
            .filter { s ->
                s.sleepTotalMin >= 180 &&
                    s.recoveryStatus != "NO_NIGHT_DATA" &&
                    s.recoveryPct > 0
            }
            .associate { s ->
                val prevDateIso = runCatching { LocalDate.parse(s.dateIso).minusDays(1).toString() }.getOrNull()
                val priorStrain = prevDateIso?.let { summaryByDate[it]?.strainScore }?.takeIf { it > 0.1 }
                val dow = runCatching { LocalDate.parse(s.dateIso).dayOfWeek.value }.getOrNull()
                val stageConf = s.sleepStageConfidence ?: 1.0
                s.dateIso to CorrelationEngine.DayMetricPoint(
                    dateIso = s.dateIso,
                    recoveryPct = s.recoveryPct.toDouble(),
                    hrvMs = s.hrvRmssdMs.takeIf { it > 1.0 && s.hrvQuality != "INSUFFICIENT" },
                    rhrBpm = s.rhrBpm.takeIf { it > 30.0 && s.rhrQuality != "INSUFFICIENT" },
                    deepMin = s.deepMin.toDouble().takeIf { stageConf >= 0.45 },
                    remMin = s.remMin.toDouble().takeIf { stageConf >= 0.45 },
                    sourceKind = s.sourceKind,
                    priorDayStrain = priorStrain,
                    dayOfWeek = dow
                )
            }
        val excludedIllnessDates = HashSet<String>()
        for (je in entries) {
            if (je.isIllness) {
                excludedIllnessDates.add(je.dateIso)
                runCatching { LocalDate.parse(je.dateIso).plusDays(1).toString() }
                    .getOrNull()?.let { excludedIllnessDates.add(it) }
            }
        }
        // Automatically mask prodromal/physiological illness mornings (+ following morning) from habit correlations
        for (s in summaries) {
            if (s.illnessRisk0To1 >= 0.55) {
                excludedIllnessDates.add(s.dateIso)
                runCatching { LocalDate.parse(s.dateIso).plusDays(1).toString() }
                    .getOrNull()?.let { excludedIllnessDates.add(it) }
            }
        }
        val habitLookup = habits.associateBy { it.key }
        val journalDateKeys = factors.map { it.affectsMorningDateIso to it.factorKey }.toHashSet()
        val tags = mutableListOf<CorrelationEngine.DayFactorTag>()
        for (f in factors) {
            tags.add(
                CorrelationEngine.DayFactorTag(
                    nextMorningDateIso = f.affectsMorningDateIso,
                    factorKey = f.factorKey,
                    labelRu = f.labelRu,
                    category = f.category
                )
            )
        }
        for (hl in habitLogs) {
            val h = habitLookup[hl.habitKey] ?: continue
            val nextDay = runCatching { LocalDate.parse(hl.dateIso).plusDays(1).toString() }.getOrNull() ?: continue
            if ((nextDay to h.key) in journalDateKeys) continue
            tags.add(
                CorrelationEngine.DayFactorTag(
                    nextMorningDateIso = nextDay,
                    factorKey = h.key,
                    labelRu = h.labelRu,
                    category = h.category
                )
            )
        }
        CorrelationEngine.computeImpacts(
            metricsByDate = metricsByDate,
            factorTags = tags,
            minSamplesWith = 5,
            excludedMorningDates = excludedIllnessDates,
            minSamplesWithout = 5
        )
    }.flowOn(Dispatchers.Default)

    suspend fun getLatestDailySummaryOnce(): DailySummaryEntity? =
        dao.getRecentDailySummaries(1).firstOrNull()

    suspend fun getOrCreateSmartAlarm(): SmartAlarmEntity {
        return dao.getSmartAlarm() ?: SmartAlarmEntity().also { dao.upsertSmartAlarm(it) }
    }

    suspend fun saveSmartAlarm(config: SmartAlarmEntity) {
        dao.upsertSmartAlarm(config)
    }

    suspend fun markAlarmTriggered(reason: String) {
        val current = getOrCreateSmartAlarm()
        dao.upsertSmartAlarm(current.copy(lastTriggeredText = reason))
    }

    // ── Unified Alarms (Single Source of Truth across ТАКТ, Redmi Watch 6 Lite, WHOOP 5.0 MG) ──

    suspend fun getAllUnifiedAlarmsRaw(): List<UnifiedAlarmEntity> = dao.getAllUnifiedAlarmsRaw()

    suspend fun resolveActiveUnifiedAlarm(alarmId: Long): UnifiedAlarmEntity? {
        if (alarmId > 0L) {
            dao.getUnifiedAlarmById(alarmId)?.let { return it }
        }
        val all = dao.getAllUnifiedAlarmsRaw()
        return SmartAlarmScheduler.computeNextOccurrence(all)?.alarm
            ?: all.firstOrNull { it.enabled && !it.pendingDelete }
    }

    suspend fun saveUnifiedAlarm(
        alarm: UnifiedAlarmEntity,
        watchClient: XiaomiWatchClient,
        smartAlarmEngine: SmartAlarmEngine
    ): Long = alarmsSyncMutex.withLock {
        val (normMode, normFlags) = WatchAlarmReconciler.normalizeRepeat(alarm.repeatMode, alarm.repeatFlags)
        val clean = alarm.copy(
            hour = alarm.hour.coerceIn(0, 23),
            minute = alarm.minute.coerceIn(0, 59),
            repeatMode = normMode,
            repeatFlags = normFlags,
            smartWindowMin = alarm.smartWindowMin.coerceIn(5, 60),
            dirtyForWatch = alarm.watchAlarmId != null,
            pendingDelete = false,
            suppressedUntilEpochMs = 0L
        )
        val savedId = dao.upsertUnifiedAlarm(clean)
        val wid = clean.watchAlarmId
        if (watchClient.isConnected()) {
            if (wid != null) {
                watchClient.editWatchAlarm(
                    XiaomiWireProto.WatchAlarm(
                        id = wid,
                        hour = clean.hour,
                        minute = clean.minute,
                        repeatMode = normMode,
                        repeatFlags = normFlags,
                        enabled = clean.enabled,
                        smart = clean.watchSmartCode()
                    )
                )
            } else {
                inFlightAlarmCreateMs[savedId] = System.currentTimeMillis()
                watchClient.createWatchAlarm(
                    hour = clean.hour,
                    minute = clean.minute,
                    repeatMode = normMode,
                    repeatFlags = normFlags,
                    enabled = clean.enabled,
                    smart = clean.watchSmartCode()
                )
            }
        }
        smartAlarmEngine.armUnified(dao.getAllUnifiedAlarmsRaw())
        savedId
    }

    suspend fun deleteUnifiedAlarm(
        id: Long,
        watchClient: XiaomiWatchClient,
        smartAlarmEngine: SmartAlarmEngine
    ) = alarmsSyncMutex.withLock {
        val existing = dao.getUnifiedAlarmById(id) ?: return@withLock
        val wid = existing.watchAlarmId
        if (wid == null) {
            dao.hardDeleteUnifiedAlarm(id)
            inFlightAlarmCreateMs.remove(id)
        } else {
            dao.upsertUnifiedAlarm(existing.copy(pendingDelete = true, dirtyForWatch = false))
            if (watchClient.isConnected()) {
                watchClient.deleteWatchAlarm(wid)
            }
        }
        smartAlarmEngine.armUnified(dao.getAllUnifiedAlarmsRaw())
    }

    suspend fun markUnifiedAlarmTriggered(alarmId: Long, reason: String) {
        val existing = dao.getUnifiedAlarmById(alarmId)
        if (existing != null) {
            dao.upsertUnifiedAlarm(existing.copy(lastTriggeredText = reason))
        }
        markAlarmTriggered(reason)
    }

    /**
     * Called when WHOOP AI Light-sleep wakes the user BEFORE the deadline `T`:
     *  - One-shot alarm: turns OFF immediately in Room + on Redmi Watch.
     *  - Repeating alarm: temporarily pauses the Redmi Watch copy until `deadline + 90s`
     *    so the watch won't double-ring at `T`, then restores it automatically for tomorrow!
     */
    suspend fun handleUnifiedAlarmEarlyWake(
        alarmId: Long,
        deadlineEpochMs: Long,
        watchClient: XiaomiWatchClient,
        smartAlarmEngine: SmartAlarmEngine
    ) = alarmsSyncMutex.withLock {
        val existing = dao.getUnifiedAlarmById(alarmId) ?: return@withLock
        val (normMode, normFlags) = WatchAlarmReconciler.normalizeRepeat(existing.repeatMode, existing.repeatFlags)
        val wid = existing.watchAlarmId
        if (normMode == 0) {
            dao.upsertUnifiedAlarm(
                existing.copy(
                    enabled = false,
                    dirtyForWatch = wid != null,
                    suppressedUntilEpochMs = 0L
                )
            )
        } else {
            dao.upsertUnifiedAlarm(
                existing.copy(
                    suppressedUntilEpochMs = deadlineEpochMs + 90_000L,
                    dirtyForWatch = wid != null
                )
            )
        }
        if (wid != null && watchClient.isConnected()) {
            watchClient.editWatchAlarm(
                XiaomiWireProto.WatchAlarm(
                    id = wid,
                    hour = existing.hour,
                    minute = existing.minute,
                    repeatMode = normMode,
                    repeatFlags = normFlags,
                    enabled = false,
                    smart = existing.watchSmartCode()
                )
            )
        }
        smartAlarmEngine.armUnified(dao.getAllUnifiedAlarmsRaw(), skipAlarmIds = setOf(alarmId))
    }

    suspend fun handleUnifiedAlarmDismissed(
        dismissedAlarmId: Long?,
        watchClient: XiaomiWatchClient,
        smartAlarmEngine: SmartAlarmEngine
    ) = alarmsSyncMutex.withLock {
        if (dismissedAlarmId != null) {
            val existing = dao.getUnifiedAlarmById(dismissedAlarmId)
            if (existing != null) {
                val (normMode, normFlags) = WatchAlarmReconciler.normalizeRepeat(existing.repeatMode, existing.repeatFlags)
                if (normMode == 0 && existing.enabled) {
                    val wid = existing.watchAlarmId
                    dao.upsertUnifiedAlarm(
                        existing.copy(
                            enabled = false,
                            dirtyForWatch = wid != null,
                            suppressedUntilEpochMs = 0L
                        )
                    )
                    if (wid != null && watchClient.isConnected()) {
                        watchClient.editWatchAlarm(
                            XiaomiWireProto.WatchAlarm(
                                id = wid,
                                hour = existing.hour,
                                minute = existing.minute,
                                repeatMode = 0,
                                repeatFlags = 0,
                                enabled = false,
                                smart = existing.watchSmartCode()
                            )
                        )
                    }
                }
            }
        }
        val all = dao.getAllUnifiedAlarmsRaw()
        val skip = if (dismissedAlarmId != null) setOf(dismissedAlarmId) else emptySet()
        smartAlarmEngine.armUnified(all, skipAlarmIds = skip)
    }

    suspend fun restoreSuppressedWatchAlarms(
        watchClient: XiaomiWatchClient,
        smartAlarmEngine: SmartAlarmEngine
    ) = alarmsSyncMutex.withLock {
        val nowMs = System.currentTimeMillis()
        val all = dao.getAllUnifiedAlarmsRaw()
        var restoredAny = false
        for (alarm in all) {
            if (alarm.pendingDelete) continue
            if (alarm.suppressedUntilEpochMs in 1L..nowMs) {
                restoredAny = true
                val (normMode, normFlags) = WatchAlarmReconciler.normalizeRepeat(alarm.repeatMode, alarm.repeatFlags)
                val wid = alarm.watchAlarmId
                dao.upsertUnifiedAlarm(
                    alarm.copy(
                        suppressedUntilEpochMs = 0L,
                        dirtyForWatch = wid != null
                    )
                )
                if (wid != null && watchClient.isConnected()) {
                    watchClient.editWatchAlarm(
                        XiaomiWireProto.WatchAlarm(
                            id = wid,
                            hour = alarm.hour,
                            minute = alarm.minute,
                            repeatMode = normMode,
                            repeatFlags = normFlags,
                            enabled = alarm.enabled,
                            smart = alarm.watchSmartCode()
                        )
                    )
                }
            }
        }
        if (restoredAny) {
            smartAlarmEngine.armUnified(dao.getAllUnifiedAlarmsRaw())
        }
    }

    suspend fun reconcileWatchAlarms(
        watchAlarms: List<XiaomiWireProto.WatchAlarm>,
        watchClient: XiaomiWatchClient,
        smartAlarmEngine: SmartAlarmEngine
    ) = alarmsSyncMutex.withLock {
        val now = System.currentTimeMillis()
        inFlightAlarmCreateMs.entries.removeIf { (_, ts) -> now - ts > 15_000L }

        val localAlarms = dao.getAllUnifiedAlarmsRaw()
        val plan = WatchAlarmReconciler.reconcile(
            localAlarms = localAlarms,
            watchAlarms = watchAlarms,
            inFlightCreateAlarmIds = inFlightAlarmCreateMs.keys.toSet(),
            nowMs = now
        )

        for (id in plan.toHardDeleteIds) {
            dao.hardDeleteUnifiedAlarm(id)
            inFlightAlarmCreateMs.remove(id)
        }
        for (alarm in plan.toUpdate) {
            dao.upsertUnifiedAlarm(alarm)
            if (alarm.watchAlarmId != null) {
                inFlightAlarmCreateMs.remove(alarm.id)
            }
        }
        for (alarm in plan.toInsert) {
            dao.upsertUnifiedAlarm(alarm)
        }

        if (watchClient.isConnected()) {
            if (plan.watchDeleteIds.isNotEmpty()) {
                watchClient.deleteWatchAlarms(plan.watchDeleteIds)
            }
            for (edit in plan.watchEdits) {
                watchClient.editWatchAlarm(edit.watchAlarm)
            }
            for (alarm in plan.watchCreates) {
                inFlightAlarmCreateMs[alarm.id] = now
                watchClient.createWatchAlarm(
                    hour = alarm.hour,
                    minute = alarm.minute,
                    repeatMode = alarm.repeatMode,
                    repeatFlags = alarm.repeatFlags,
                    enabled = alarm.enabled,
                    smart = alarm.watchSmartCode()
                )
            }
        }

        // If the currently ringing one-shot alarm was switched off on the watch, dismiss WHOOP & phone too!
        val ringingId = smartAlarmEngine.activeRingingAlarmId
        if (ringingId != null && ringingId in plan.disabledOnWatchLocalIds) {
            smartAlarmEngine.dismiss()
        } else {
            smartAlarmEngine.armUnified(dao.getAllUnifiedAlarmsRaw())
        }
    }

    suspend fun toggleHabitToday(habitKey: String, completed: Boolean) {
        toggleHabitForDate(LocalDate.now().toString(), habitKey, completed)
    }

    suspend fun toggleHabitForDate(dateIso: String, habitKey: String, completed: Boolean) {
        dao.upsertHabitLog(HabitLogEntity(dateIso, habitKey, completed))
    }

    suspend fun addCustomHabit(
        labelRu: String,
        colorHex: String = "#1CD760",
        category: String = "Привычка"
    ) {
        val clean = labelRu.trim()
        if (clean.isEmpty()) return
        val key = "custom_" + clean.lowercase().replace(Regex("[^a-zа-я0-9]+"), "_").take(24) + "_" + (System.currentTimeMillis() % 1000)
        dao.upsertHabit(
            HabitEntity(
                key = key,
                labelRu = clean,
                category = category,
                sortOrder = 50,
                active = true,
                colorHex = colorHex
            )
        )
    }

    suspend fun updateHabit(key: String, labelRu: String, colorHex: String) {
        val clean = labelRu.trim()
        if (clean.isEmpty()) return
        dao.updateHabitMeta(key, clean, colorHex)
    }

    suspend fun setHabitActive(key: String, active: Boolean) {
        dao.setHabitActive(key, active)
    }

    // ── Calendar Tasks (merged with Android Calendar -> Redmi Watch) ──

    suspend fun upsertCalendarTask(task: CalendarTaskEntity): Long =
        dao.upsertCalendarTask(task)

    suspend fun setCalendarTaskCompleted(id: Long, completed: Boolean) =
        dao.setCalendarTaskCompleted(id, completed)

    suspend fun deleteCalendarTask(id: Long) =
        dao.deleteCalendarTask(id)

    suspend fun getCalendarTask(id: Long): CalendarTaskEntity? =
        dao.getCalendarTaskById(id)

    suspend fun buildMergedWatchCalendarEvents(
        systemEvents: List<XiaomiWireProto.WatchCalendarEvent>
    ): List<XiaomiWireProto.WatchCalendarEvent> {
        val today = LocalDate.now()
        val zone = ZoneId.systemDefault()
        val occurrences = CalendarRecurrence.expand(dao.getAllCalendarTasks(), today, today.plusDays(30))
            .filter { !it.completed }
        val taskEvents = occurrences.mapNotNull { occ ->
            val task = occ.task
            val date = runCatching { LocalDate.parse(occ.dateIso) }.getOrNull() ?: return@mapNotNull null
            val min = task.startMinuteOfDay
            if (min == null) {
                val startSec = date.atStartOfDay(zone).toEpochSecond()
                val endSec = date.plusDays(1).atStartOfDay(zone).toEpochSecond() - 1L
                XiaomiWireProto.WatchCalendarEvent(
                    title = task.title.trim().take(100),
                    description = "",
                    location = "",
                    startSec = startSec,
                    endSec = endSec,
                    allDay = true,
                    notifyMinBefore = 0
                )
            } else {
                val startSec = date.atTime((min / 60).coerceIn(0, 23), (min % 60).coerceIn(0, 59))
                    .atZone(zone)
                    .toEpochSecond()
                val endSec = startSec + task.durationMin.coerceAtLeast(15) * 60L
                XiaomiWireProto.WatchCalendarEvent(
                    title = task.title.trim().take(100),
                    description = "",
                    location = "",
                    startSec = startSec,
                    endSec = endSec,
                    allDay = false,
                    notifyMinBefore = task.notifyMinBefore.coerceAtLeast(0)
                )
            }
        }
        return (taskEvents + systemEvents)
            .filter { it.title.isNotBlank() }
            .distinctBy { it.title.trim().lowercase() to it.startSec }
            .sortedBy { it.startSec }
            .take(30)
    }

    // ── Day Notes (two-way synced with Redmi Watch Reminders) ──

    suspend fun createDayNote(dateIso: String, hour: Int, minute: Int, text: String): DayNoteEntity {
        val clean = text.trim()
        val entity = DayNoteEntity(
            dateIso = dateIso,
            hour = hour.coerceIn(0, 23),
            minute = minute.coerceIn(0, 59),
            text = clean
        )
        val id = dao.upsertDayNote(entity)
        return entity.copy(id = id)
    }

    suspend fun updateDayNote(
        id: Long,
        dateIso: String,
        hour: Int,
        minute: Int,
        text: String
    ): DayNoteEntity? {
        val existing = dao.getDayNoteById(id) ?: return null
        val updated = existing.copy(
            dateIso = dateIso,
            hour = hour.coerceIn(0, 23),
            minute = minute.coerceIn(0, 59),
            text = text.trim(),
            dirtyForWatch = existing.watchReminderId != null
        )
        dao.upsertDayNote(updated)
        return updated
    }

    suspend fun toggleDayNoteCompleted(id: Long, completed: Boolean): DayNoteEntity? {
        val existing = dao.getDayNoteById(id) ?: return null
        val updated = existing.copy(completed = completed)
        dao.upsertDayNote(updated)
        return updated
    }

    suspend fun markDayNoteDeleted(id: Long): Int? {
        val existing = dao.getDayNoteById(id) ?: return null
        val wid = existing.watchReminderId
        if (wid == null) {
            dao.hardDeleteDayNote(id)
            inFlightNoteCreateMs.remove(id)
            return null
        }
        dao.upsertDayNote(existing.copy(pendingDelete = true, dirtyForWatch = false))
        return wid
    }

    fun markNoteCreateInFlight(noteId: Long) {
        inFlightNoteCreateMs[noteId] = System.currentTimeMillis()
    }

    suspend fun reconcileWatchReminders(
        watchReminders: List<XiaomiWireProto.WatchReminder>,
        watchClient: XiaomiWatchClient
    ) = notesSyncMutex.withLock {
        val now = System.currentTimeMillis()
        inFlightNoteCreateMs.entries.removeIf { (_, ts) -> now - ts > 15_000L }

        val localNotes = dao.getAllDayNotesRaw()
        val plan = WatchNoteReconciler.reconcile(
            localNotes = localNotes,
            watchReminders = watchReminders,
            inFlightCreateNoteIds = inFlightNoteCreateMs.keys.toSet(),
            todayIso = LocalDate.now().toString()
        )

        for (id in plan.toHardDeleteIds) {
            dao.hardDeleteDayNote(id)
            inFlightNoteCreateMs.remove(id)
        }
        for (note in plan.toUpdate) {
            dao.upsertDayNote(note)
            if (note.watchReminderId != null) {
                inFlightNoteCreateMs.remove(note.id)
            }
        }
        for (note in plan.toInsert) {
            dao.upsertDayNote(note)
        }

        if (watchClient.isConnected()) {
            if (plan.watchDeleteIds.isNotEmpty()) {
                watchClient.deleteWatchReminders(plan.watchDeleteIds)
            }
            for (note in plan.watchEdits) {
                val wid = note.watchReminderId ?: continue
                val d = runCatching { LocalDate.parse(note.dateIso) }.getOrNull() ?: continue
                watchClient.editWatchReminder(
                    id = wid,
                    year = d.year,
                    month = d.monthValue,
                    day = d.dayOfMonth,
                    hour = note.hour,
                    minute = note.minute,
                    title = WatchNoteReconciler.watchTitleFor(note.text)
                )
            }
            for (note in plan.watchCreates) {
                val d = runCatching { LocalDate.parse(note.dateIso) }.getOrNull() ?: continue
                inFlightNoteCreateMs[note.id] = now
                watchClient.createWatchReminder(
                    year = d.year,
                    month = d.monthValue,
                    day = d.dayOfMonth,
                    hour = note.hour,
                    minute = note.minute,
                    title = WatchNoteReconciler.watchTitleFor(note.text)
                )
            }
        }
    }

    /**
     * Ingest live Xiaomi Scale S400 Packet 1 (Weight + HR + 50 kHz) or Packet 2 (250 kHz BIA).
     * Automatically merges Packet 2 into the matching Packet 1 weigh-in and computes full body composition!
     */
    suspend fun ingestScaleS400Packet(mac: String, pkt: XiaomiScaleS400Decoder.DecodedPacket) = bodyMutex.withLock {
        if (secureStore.scaleMac.isBlank() && mac.isNotBlank()) {
            secureStore.scaleMac = mac
        }
        val params = secureStore.getAlgorithmParams()
        val heightCm = secureStore.userHeightCm
        val ageYears = secureStore.userAgeYears
        val nowSec = System.currentTimeMillis() / 1000L
        val latest = dao.getLatestBodyMeasurementOnce()?.takeUnless { it.isDemo }

        val sameWeighIn = latest != null && (
            (pkt.measurementSeq > 0L && latest.measurementSeq == pkt.measurementSeq) ||
                kotlin.math.abs(nowSec - latest.epochSec) <= 90L
            )

        if (pkt.weightKg == null) {
            // Packet 2 (250 kHz high-freq impedance) -> merge into latest non-GATT weigh-in!
            if (sameWeighIn && pkt.impedanceHighOhm != null && !latest!!.sourceDevice.contains("GATT")) {
                val base = latest!!
                val comp = XiaomiScaleS400Decoder.computeBodyComposition(
                    weightKg = base.weightKg,
                    heightCm = heightCm,
                    ageYears = ageYears,
                    isFemale = params.isFemale,
                    impedanceLowOhm = base.impedanceLowOhm,
                    impedanceHighOhm = pkt.impedanceHighOhm
                )
                dao.upsertBodyMeasurement(
                    base.copy(
                        impedanceHighOhm = pkt.impedanceHighOhm,
                        bmi = comp.bmi,
                        bodyFatPct = comp.bodyFatPct,
                        muscleMassKg = comp.muscleMassKg,
                        waterPct = comp.waterPct,
                        boneMassKg = comp.boneMassKg,
                        visceralFat = comp.visceralFat,
                        bmrKcal = comp.bmrKcal
                    )
                )
            }
            return@withLock
        }

        // Packet 1 (Weight + optional HR + optional 50 kHz impedance) — never overwrite native GATT BIA within 90s!
        val existing = if (sameWeighIn) latest else null
        if (existing != null && existing.sourceDevice.contains("GATT")) return@withLock
        val impLow = pkt.impedanceLowOhm ?: existing?.impedanceLowOhm
        val impHigh = existing?.impedanceHighOhm
        val comp = XiaomiScaleS400Decoder.computeBodyComposition(
            weightKg = pkt.weightKg,
            heightCm = heightCm,
            ageYears = ageYears,
            isFemale = params.isFemale,
            impedanceLowOhm = impLow,
            impedanceHighOhm = impHigh
        )

        dao.clearDemoBodyMeasurements()
        dao.upsertBodyMeasurement(
            BodyMeasurementEntity(
                id = existing?.id ?: 0L,
                epochSec = existing?.epochSec ?: nowSec,
                dateIso = LocalDate.now().toString(),
                weightKg = pkt.weightKg,
                bmi = comp.bmi,
                bodyFatPct = comp.bodyFatPct,
                muscleMassKg = comp.muscleMassKg,
                waterPct = comp.waterPct,
                boneMassKg = comp.boneMassKg,
                visceralFat = comp.visceralFat,
                bmrKcal = comp.bmrKcal,
                heartRateBpm = pkt.heartRateBpm ?: existing?.heartRateBpm,
                impedanceLowOhm = impLow,
                impedanceHighOhm = impHigh,
                measurementSeq = pkt.measurementSeq,
                sourceDevice = "Xiaomi Scale S400",
                isDemo = false
            )
        )
    }

    suspend fun addManualWeight(weightKg: Double) = bodyMutex.withLock {
        val clean = ((weightKg * 10.0).roundToInt() / 10.0).coerceIn(25.0, 250.0)
        val params = secureStore.getAlgorithmParams()
        val comp = XiaomiScaleS400Decoder.computeBodyComposition(
            weightKg = clean,
            heightCm = secureStore.userHeightCm,
            ageYears = secureStore.userAgeYears,
            isFemale = params.isFemale,
            impedanceLowOhm = null,
            impedanceHighOhm = null
        )
        dao.clearDemoBodyMeasurements()
        dao.upsertBodyMeasurement(
            BodyMeasurementEntity(
                epochSec = System.currentTimeMillis() / 1000L,
                dateIso = LocalDate.now().toString(),
                weightKg = clean,
                bmi = comp.bmi,
                bmrKcal = comp.bmrKcal,
                sourceDevice = "Вручную",
                isDemo = false
            )
        )
    }

    suspend fun deleteBodyMeasurement(id: Long) = bodyMutex.withLock {
        dao.getBodyMeasurementById(id)?.let { row ->
            if (!row.isDemo) {
                secureStore.markScaleEpochDeleted(row.epochSec)
                val rtcOffset = secureStore.scaleRtcOffsetSec
                if (kotlin.math.abs(rtcOffset) in 15L..(5L * 365L * 86_400L)) {
                    secureStore.markScaleEpochDeleted(row.epochSec - rtcOffset)
                }
            }
        }
        dao.deleteBodyMeasurement(id)
    }

    /**
     * Ingest full 33-field stored weigh-in records pulled over native BLE GATT from Xiaomi Scale S400.
     * Compensates for scale RTC drift (measured during live siid=8 pushes), deduplicates by epoch,
     * flash index, or weight+impedance fingerprint within ±15 min, and respects user deletions!
     */
    suspend fun ingestScaleS400OfflineRecords(
        records: List<dev.takt.app.protocol.xiaomi.XiaomiScaleS400GattClient.OfflineRecord>
    ): Int = bodyMutex.withLock {
        if (records.isEmpty()) return@withLock 0
        val zone = ZoneId.systemDefault()
        val params = secureStore.getAlgorithmParams()
        val heightCm = secureStore.userHeightCm
        val ageYears = secureStore.userAgeYears
        val rawRtcOffset = secureStore.scaleRtcOffsetSec
        val maxDriftSec = 5L * 365L * 86_400L
        val rtcOffset = if (kotlin.math.abs(rawRtcOffset) in 15L..maxDriftSec) rawRtcOffset else 0L
        var saved = 0

        dao.clearDemoBodyMeasurements()
        for (r in records.sortedBy { it.epochSec }) {
            val rawEpoch = if (r.epochSec > 1_600_000_000L) r.epochSec else System.currentTimeMillis() / 1000L
            val epoch = if (r.index > 0 && rtcOffset != 0L) rawEpoch + rtcOffset else rawEpoch
            if (secureStore.isScaleEpochDeleted(rawEpoch) || secureStore.isScaleEpochDeleted(epoch)) continue

            val nearRows = dao.getBodyMeasurementsInRange(
                minOf(rawEpoch, epoch) - 900L,
                maxOf(rawEpoch, epoch) + 900L
            )
            val existing = nearRows.firstOrNull {
                kotlin.math.abs(it.epochSec - epoch) <= 15L || kotlin.math.abs(it.epochSec - rawEpoch) <= 15L
            } ?: nearRows.firstOrNull { row ->
                r.index > 0 && row.measurementSeq == r.index.toLong() &&
                    kotlin.math.abs(row.weightKg - r.weightKg) <= 0.15
            } ?: nearRows.firstOrNull { row ->
                // Never merge two distinct GATT offline flash slots (e.g. index=10 vs index=11 taken 10 min apart)
                val distinctFlashSlots = r.index > 0 &&
                    row.sourceDevice.contains("GATT") &&
                    (row.measurementSeq ?: 0L) > 0L &&
                    row.measurementSeq != r.index.toLong()
                !distinctFlashSlots && kotlin.math.abs(row.weightKg - r.weightKg) <= 0.15 && (
                    (r.impedance50kOhm != null && row.impedanceLowOhm != null &&
                        kotlin.math.abs(row.impedanceLowOhm - r.impedance50kOhm) <= 2.0) ||
                    (kotlin.math.abs(row.epochSec - epoch) <= 180L &&
                        (r.impedance50kOhm == null || row.impedanceLowOhm == null))
                )
            }

            val fallback = XiaomiScaleS400Decoder.computeBodyComposition(
                weightKg = r.weightKg,
                heightCm = heightCm,
                ageYears = ageYears,
                isFemale = params.isFemale,
                impedanceLowOhm = r.impedance50kOhm,
                impedanceHighOhm = r.impedance250kOhm
            )
            val resolvedEpoch = if (r.index > 0 && rtcOffset != 0L) epoch else (existing?.epochSec ?: epoch)
            val dateIso = Instant.ofEpochSecond(resolvedEpoch).atZone(zone).toLocalDate().toString()
            dao.upsertBodyMeasurement(
                BodyMeasurementEntity(
                    id = existing?.id ?: 0L,
                    epochSec = resolvedEpoch,
                    dateIso = dateIso,
                    weightKg = r.weightKg,
                    bmi = r.bmi ?: fallback.bmi,
                    bodyFatPct = r.bodyFatPct ?: fallback.bodyFatPct,
                    muscleMassKg = r.muscleMassKg ?: fallback.muscleMassKg,
                    waterPct = r.waterPct ?: fallback.waterPct,
                    boneMassKg = r.boneMassKg ?: fallback.boneMassKg,
                    visceralFat = r.visceralFat ?: fallback.visceralFat,
                    bmrKcal = r.bmrKcal ?: fallback.bmrKcal,
                    heartRateBpm = r.heartRateBpm ?: existing?.heartRateBpm,
                    impedanceLowOhm = r.impedance50kOhm ?: existing?.impedanceLowOhm,
                    impedanceHighOhm = r.impedance250kOhm ?: existing?.impedanceHighOhm,
                    measurementSeq = if (r.index > 0) r.index.toLong() else (existing?.measurementSeq ?: 0L),
                    sourceDevice = "Xiaomi Scale S400 (GATT)",
                    isDemo = false
                )
            )
            if (existing == null) saved++
        }
        return saved
    }

    /**
     * Ingest measurements downloaded from Omron M7 Intelli IT over BLE.
     *  - Deduplicates by epochSec (±15s) and respects deleted epochs.
     *  - Automatically detects bursts of 2–3 consecutive readings taken 15–180s apart (e.g. Omron hardware
     *    3× AFib mode or back-to-back measurements) and computes the objective clinical ESC/ESH average!
     */
    suspend fun ingestOmronRecords(
        records: List<OmronBpProtocol.RawBpRecord>,
        modelLabel: String? = null
    ): Int = bpMutex.withLock {
        if (records.isEmpty()) return@withLock 0
        val zone = ZoneId.systemDefault()
        val sorted = records.sortedBy { it.epochSec }

        // Build complete set of already-absorbed epochs (BOTH top-level epochSec AND individual
        // sub-reading epochs inside `rawSubReadingsJson`) so a 3× session NEVER spawns phantom 2×/1× dupes!
        // Window uses ±600s to safely cover 3× sessions spanning up to 360s (2×180s).
        val minEp = sorted.first().epochSec
        val maxEp = sorted.last().epochSec
        val existingWindow = dao.getBloodPressuresInRange(minEp - 600L, maxEp + 600L).toMutableList()
        val absorbedEpochs = HashSet<Long>(existingWindow.size * 3)
        for (row in existingWindow) {
            absorbedEpochs.add(row.epochSec)
            if (row.rawSubReadingsJson.isNotBlank()) {
                parseSubReadings(row.rawSubReadingsJson).forEach { sub ->
                    if (sub.epochSec > 0L) absorbedEpochs.add(sub.epochSec)
                }
            }
        }

        // Filter out user-deleted & already-stored (or absorbed into a 3× session) records
        val fresh = mutableListOf<OmronBpProtocol.RawBpRecord>()
        for (r in sorted) {
            if (secureStore.isBpEpochDeleted(r.epochSec)) continue
            if (absorbedEpochs.any { kotlin.math.abs(it - r.epochSec) <= 15L }) continue
            absorbedEpochs.add(r.epochSec)
            fresh.add(r)
        }
        if (fresh.isEmpty()) return@withLock 0

        dao.clearDemoBloodPressures()

        // Group closely-spaced readings (within 180s of previous reading) into clusters
        val clusters = mutableListOf<MutableList<OmronBpProtocol.RawBpRecord>>()
        for (r in fresh) {
            val lastCluster = clusters.lastOrNull()
            if (lastCluster != null &&
                lastCluster.size < 3 &&
                (r.epochSec - lastCluster.last().epochSec) in 10L..180L &&
                r.userSlot == lastCluster.last().userSlot
            ) {
                lastCluster.add(r)
            } else {
                clusters.add(mutableListOf(r))
            }
        }

        var savedCount = 0
        for (cluster in clusters) {
            val source = modelLabel?.takeIf { it.isNotBlank() } ?: cluster.first().sourceLabel
            // If a single/double fresh reading arrived right after (10..180s) an unfinished Omron session
            // already in DB (e.g. manual consecutive 3× caught one-by-one by fast autoConnect), merge into it!
            val firstFresh = cluster.first()
            val prevOpenRow = existingWindow.firstOrNull { prev ->
                prev.sourceDevice != "Вручную" &&
                    prev.userSlot == firstFresh.userSlot &&
                    (firstFresh.epochSec - prev.epochSec) in 10L..180L &&
                    prev.readingIndex.coerceAtLeast(1) + cluster.size <= 3
            }

            if (prevOpenRow != null) {
                val priorSubs = parseSubReadings(prevOpenRow.rawSubReadingsJson).ifEmpty {
                    listOf(
                        SubBpDto(
                            sys = prevOpenRow.sysMmHg,
                            dia = prevOpenRow.diaMmHg,
                            pulse = prevOpenRow.pulseBpm,
                            epochSec = prevOpenRow.epochSec,
                            ihb = prevOpenRow.irregularHeartbeat,
                            mov = prevOpenRow.bodyMovement,
                            afib = prevOpenRow.afibDetected,
                            cuffLoose = prevOpenRow.cuffWrapLoose
                        )
                    )
                }
                val combinedSubs = (priorSubs + cluster.map {
                    SubBpDto(
                        sys = it.sysMmHg,
                        dia = it.diaMmHg,
                        pulse = it.pulseBpm,
                        epochSec = it.epochSec,
                        ihb = it.irregularHeartbeat,
                        mov = it.bodyMovement,
                        afib = it.afibDetected,
                        cuffLoose = it.cuffWrapLoose
                    )
                }).take(3)
                val eval = BloodPressureAnalyzer.evaluateTripleSession(
                    combinedSubs.map {
                        BloodPressureAnalyzer.SingleBpInput(
                            sysMmHg = it.sys,
                            diaMmHg = it.dia,
                            pulseBpm = it.pulse,
                            epochSec = it.epochSec,
                            irregularHeartbeat = it.ihb,
                            afibDetected = it.afib,
                            bodyMovement = it.mov,
                            cuffWrapLoose = it.cuffLoose
                        )
                    }
                )
                val endEpoch = combinedSubs.last().epochSec
                val dateIso = Instant.ofEpochSecond(endEpoch).atZone(zone).toLocalDate().toString()
                val mergedRow = prevOpenRow.copy(
                    id = 0L,
                    epochSec = endEpoch,
                    dateIso = dateIso,
                    sysMmHg = eval.finalSys,
                    diaMmHg = eval.finalDia,
                    pulseBpm = eval.finalPulse,
                    mapMmHg = eval.mapMmHg,
                    sessionId = prevOpenRow.sessionId ?: "omron_$endEpoch",
                    readingIndex = combinedSubs.size,
                    isSessionSummary = true,
                    tripleMethodRu = eval.methodLabelRu,
                    rawSubReadingsJson = json.encodeToString(combinedSubs),
                    irregularHeartbeat = eval.anyIhb,
                    afibDetected = eval.anyAfib,
                    bodyMovement = eval.anyMovement,
                    cuffWrapLoose = eval.anyCuffLoose,
                    sourceDevice = source,
                    isArtifactCompromised = eval.isArtifactCompromised
                )
                dao.replaceBloodPressureRow(prevOpenRow.id, mergedRow)
                existingWindow.remove(prevOpenRow)
                existingWindow.add(mergedRow)
                savedCount++
            } else if (cluster.size >= 2) {
                val inputs = cluster.map {
                    BloodPressureAnalyzer.SingleBpInput(
                        sysMmHg = it.sysMmHg,
                        diaMmHg = it.diaMmHg,
                        pulseBpm = it.pulseBpm,
                        epochSec = it.epochSec,
                        irregularHeartbeat = it.irregularHeartbeat,
                        afibDetected = it.afibDetected,
                        bodyMovement = it.bodyMovement,
                        cuffWrapLoose = it.cuffWrapLoose
                    )
                }
                val eval = BloodPressureAnalyzer.evaluateTripleSession(inputs)
                val endEpoch = cluster.last().epochSec
                val dateIso = Instant.ofEpochSecond(endEpoch).atZone(zone).toLocalDate().toString()
                val rawJson = json.encodeToString(
                    cluster.map {
                        SubBpDto(
                            sys = it.sysMmHg,
                            dia = it.diaMmHg,
                            pulse = it.pulseBpm,
                            epochSec = it.epochSec,
                            ihb = it.irregularHeartbeat,
                            mov = it.bodyMovement,
                            afib = it.afibDetected,
                            cuffLoose = it.cuffWrapLoose
                        )
                    }
                )
                dao.upsertBloodPressure(
                    BloodPressureEntity(
                        epochSec = endEpoch,
                        dateIso = dateIso,
                        sysMmHg = eval.finalSys,
                        diaMmHg = eval.finalDia,
                        pulseBpm = eval.finalPulse,
                        mapMmHg = eval.mapMmHg,
                        sessionId = "omron_${endEpoch}",
                        readingIndex = cluster.size,
                        isSessionSummary = true,
                        tripleMethodRu = eval.methodLabelRu,
                        rawSubReadingsJson = rawJson,
                        irregularHeartbeat = eval.anyIhb,
                        afibDetected = eval.anyAfib,
                        bodyMovement = eval.anyMovement,
                        cuffWrapLoose = eval.anyCuffLoose,
                        contextTag = BloodPressureAnalyzer.inferContextTag(endEpoch, zone),
                        userSlot = cluster.first().userSlot,
                        sourceDevice = source,
                        isDemo = false,
                        isArtifactCompromised = eval.isArtifactCompromised
                    )
                )
                savedCount++
            } else {
                val r = cluster.first()
                val dateIso = Instant.ofEpochSecond(r.epochSec).atZone(zone).toLocalDate().toString()
                dao.upsertBloodPressure(
                    BloodPressureEntity(
                        epochSec = r.epochSec,
                        dateIso = dateIso,
                        sysMmHg = r.sysMmHg,
                        diaMmHg = r.diaMmHg,
                        pulseBpm = r.pulseBpm,
                        mapMmHg = r.mapMmHg ?: BloodPressureAnalyzer.computeMap(r.sysMmHg, r.diaMmHg),
                        sessionId = null,
                        readingIndex = 0,
                        isSessionSummary = false,
                        tripleMethodRu = null,
                        rawSubReadingsJson = "",
                        irregularHeartbeat = r.irregularHeartbeat,
                        afibDetected = r.afibDetected,
                        bodyMovement = r.bodyMovement,
                        cuffWrapLoose = r.cuffWrapLoose,
                        isArtifactCompromised = r.bodyMovement || r.cuffWrapLoose,
                        contextTag = BloodPressureAnalyzer.inferContextTag(r.epochSec, zone),
                        userSlot = r.userSlot,
                        sourceDevice = source,
                        isDemo = false
                    )
                )
                savedCount++
            }
        }
        return savedCount
    }

    suspend fun saveTripleBpSession(
        readings: List<BloodPressureAnalyzer.SingleBpInput>,
        contextTag: String,
        armSide: String = "LEFT",
        note: String = "",
        sourceDevice: String = "Omron M7 · 3× протокол"
    ): BloodPressureAnalyzer.TripleEvaluation? = bpMutex.withLock {
        if (readings.isEmpty()) return@withLock null
        val eval = BloodPressureAnalyzer.evaluateTripleSession(readings)
        val zone = ZoneId.systemDefault()
        val nowEpoch = readings.maxOfOrNull { it.epochSec }?.takeIf { it > 1_600_000_000L }
            ?: (System.currentTimeMillis() / 1000L)
        val dateIso = Instant.ofEpochSecond(nowEpoch).atZone(zone).toLocalDate().toString()
        val rawJson = json.encodeToString(
            readings.map {
                SubBpDto(
                    sys = it.sysMmHg,
                    dia = it.diaMmHg,
                    pulse = it.pulseBpm,
                    epochSec = it.epochSec,
                    ihb = it.irregularHeartbeat,
                    mov = it.bodyMovement,
                    afib = it.afibDetected,
                    cuffLoose = it.cuffWrapLoose
                )
            }
        )

        dao.clearDemoBloodPressures()
        dao.upsertBloodPressure(
            BloodPressureEntity(
                epochSec = nowEpoch,
                dateIso = dateIso,
                sysMmHg = eval.finalSys,
                diaMmHg = eval.finalDia,
                pulseBpm = eval.finalPulse,
                mapMmHg = eval.mapMmHg,
                sessionId = "triple_${nowEpoch}",
                readingIndex = readings.size,
                isSessionSummary = true,
                tripleMethodRu = eval.methodLabelRu,
                rawSubReadingsJson = rawJson,
                irregularHeartbeat = eval.anyIhb,
                afibDetected = eval.anyAfib,
                bodyMovement = eval.anyMovement,
                cuffWrapLoose = eval.anyCuffLoose,
                armSide = armSide,
                contextTag = contextTag.ifBlank { BloodPressureAnalyzer.inferContextTag(nowEpoch, zone) },
                note = note.trim(),
                userSlot = secureStore.omronUserSlot.coerceAtLeast(1),
                sourceDevice = sourceDevice,
                isDemo = false,
                isArtifactCompromised = eval.isArtifactCompromised
            )
        )
        return eval
    }

    suspend fun addManualBpReading(
        sysMmHg: Int,
        diaMmHg: Int,
        pulseBpm: Int?,
        contextTag: String,
        armSide: String = "LEFT",
        note: String = "",
        irregularHeartbeat: Boolean = false
    ) = bpMutex.withLock {
        val nowSec = System.currentTimeMillis() / 1000L
        val zone = ZoneId.systemDefault()
        val dateIso = Instant.ofEpochSecond(nowSec).atZone(zone).toLocalDate().toString()
        dao.clearDemoBloodPressures()
        dao.upsertBloodPressure(
            BloodPressureEntity(
                epochSec = nowSec,
                dateIso = dateIso,
                sysMmHg = sysMmHg.coerceIn(50, 260),
                diaMmHg = diaMmHg.coerceIn(30, 180),
                pulseBpm = pulseBpm?.coerceIn(30, 220),
                mapMmHg = BloodPressureAnalyzer.computeMap(sysMmHg, diaMmHg),
                sessionId = null,
                readingIndex = 0,
                isSessionSummary = false,
                contextTag = contextTag.ifBlank { BloodPressureAnalyzer.inferContextTag(nowSec, zone) },
                armSide = armSide,
                note = note.trim(),
                irregularHeartbeat = irregularHeartbeat,
                sourceDevice = "Вручную",
                isDemo = false
            )
        )
    }

    suspend fun deleteBloodPressure(id: Long): BloodPressureEntity? = bpMutex.withLock {
        val row = dao.getBloodPressureById(id)
        if (row != null) {
            if (!row.isDemo) {
                secureStore.markBpEpochDeleted(row.epochSec)
                // Also mark individual sub-reading epochs deleted so EEPROM sync never re-imports them
                if (row.rawSubReadingsJson.isNotBlank()) {
                    runCatching {
                        json.decodeFromString<List<SubBpDto>>(row.rawSubReadingsJson).forEach { sub ->
                            if (sub.epochSec > 0L) secureStore.markBpEpochDeleted(sub.epochSec)
                        }
                    }
                }
            }
            if (!row.sessionId.isNullOrBlank()) {
                dao.deleteBloodPressureBySession(row.sessionId)
            } else {
                dao.deleteBloodPressureById(id)
            }
        }
        row
    }

    suspend fun restoreBloodPressure(row: BloodPressureEntity) = bpMutex.withLock {
        if (!row.isDemo) {
            secureStore.unmarkBpEpochDeleted(row.epochSec)
            if (row.rawSubReadingsJson.isNotBlank()) {
                parseSubReadings(row.rawSubReadingsJson).forEach { sub ->
                    if (sub.epochSec > 0L) secureStore.unmarkBpEpochDeleted(sub.epochSec)
                }
            }
        }
        dao.upsertBloodPressure(row.copy(id = 0L))
    }

    fun parseSubReadings(rawJson: String): List<SubBpDto> {
        if (rawJson.isBlank()) return emptyList()
        return runCatching { json.decodeFromString<List<SubBpDto>>(rawJson) }.getOrDefault(emptyList())
    }

    suspend fun deleteJournalEntry(dateIso: String) {
        dao.deleteFactorsForEntry(dateIso)
        dao.deleteJournalEntry(dateIso)
    }

    suspend fun toggleIllnessForDate(dateIso: String, isIllness: Boolean) {
        val existing = dao.getJournalEntry(dateIso)
        if (existing != null) {
            dao.setJournalIllness(dateIso, isIllness)
        } else if (isIllness) {
            dao.upsertJournalEntry(
                JournalEntryEntity(
                    dateIso = dateIso,
                    rawText = "Болезнь / симптомы",
                    aiSummaryRu = "День болезни исключён из корреляций привычек",
                    parsedByAi = false,
                    isDemo = false,
                    isIllness = true
                )
            )
        }
        recomputeTodayFromWhoopRaw(forceFullWindow = true)
    }

    suspend fun updateWorkoutFeedback(workoutId: Long, sRpe: Int?, legsFeel: Int?) {
        dao.updateWorkoutFeedback(workoutId, sRpe?.coerceIn(1, 10), legsFeel?.coerceIn(1, 5))
        recomputeTodayFromWhoopRaw()
    }

    /** Save free-form Russian reflection & run DeepSeek AI factor extraction (timing + illness masking) */
    suspend fun saveAndAnalyzeJournal(
        entryDateIso: String,
        rawText: String,
        isIllness: Boolean = false
    ): Boolean {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) return false
        val latest = getLatestDailySummaryOnce()
        val (parsed, byAi) = journalAi.parseFreeFormJournal(
            config = secureStore.getAiConfig(),
            rawText = trimmed,
            latestMetrics = latest
        )
        val effectiveIllness = isIllness || parsed.isIllness
        dao.upsertJournalEntry(
            JournalEntryEntity(
                dateIso = entryDateIso,
                rawText = trimmed,
                aiSummaryRu = parsed.summaryRu,
                parsedByAi = byAi,
                isDemo = false,
                isIllness = effectiveIllness
            )
        )
        val affectsDate = runCatching { LocalDate.parse(entryDateIso).plusDays(1).toString() }
            .getOrDefault(LocalDate.now().toString())
        val zone = ZoneId.systemDefault()
        val nextDaySummary = dao.getRecentDailySummaries(30).firstOrNull { it.dateIso == affectsDate }
        val fallbackSleepStart = runCatching {
            LocalDate.parse(entryDateIso).atTime(23, 30).atZone(zone).toEpochSecond()
        }.getOrDefault(0L)
        val targetSleepStart = nextDaySummary?.sleepStartEpochSec?.takeIf { it > 1_600_000_000L } ?: fallbackSleepStart

        dao.deleteFactorsForEntry(entryDateIso)
        dao.insertJournalFactors(
            parsed.factors.map { f ->
                val computedHours = f.hoursBeforeSleep ?: run {
                    val m = Regex("""^([01]?\d|2[0-3]):([0-5]\d)$""").matchEntire(f.timeOfDay.trim())
                    if (m != null && targetSleepStart > 0L) {
                        val h = m.groupValues[1].toInt()
                        val min = m.groupValues[2].toInt()
                        val factorDate = runCatching {
                            val base = LocalDate.parse(entryDateIso)
                            if (h in 0..4) base.plusDays(1) else base
                        }.getOrNull()
                        val factorSec = factorDate?.atTime(h, min)?.atZone(zone)?.toEpochSecond()
                        if (factorSec != null) {
                            val deltaH = (targetSleepStart - factorSec) / 3600.0
                            if (deltaH in 0.0..18.0) ((deltaH * 10.0).roundToInt() / 10.0) else null
                        } else null
                    } else null
                }
                val enrichedIntensity = when {
                    f.intensity.isNotBlank() -> f.intensity
                    f.timeOfDay.isNotBlank() && computedHours != null ->
                        "${f.timeOfDay} · за ${String.format(java.util.Locale.US, "%.1f", computedHours)}ч"
                    f.timeOfDay.isNotBlank() -> f.timeOfDay
                    else -> ""
                }
                JournalFactorEntity(
                    entryDateIso = entryDateIso,
                    affectsMorningDateIso = affectsDate,
                    factorKey = f.key,
                    labelRu = f.labelRu,
                    category = f.category,
                    intensity = enrichedIntensity,
                    valence = f.valence,
                    hoursBeforeSleep = computedHours
                )
            }
        )
        if (effectiveIllness) {
            recomputeTodayFromWhoopRaw(forceFullWindow = true)
        }
        return byAi
    }

    /**
     * Ingest raw 1Hz WHOOP 5.0 MG v18 historical batch -> fast Room WAL commit ONLY (<5ms)
     * so BLE HISTORY_END ACK fires at full speed without writing half-downloaded sleep/recovery
     * numbers to `daily_summaries`. Final multi-day recompute runs atomically on HistoryComplete!
     */
    suspend fun ingestWhoopHistoryBatch(samples: List<WhoopDecoders.Gen5HistorySample>): Boolean {
        if (samples.isEmpty()) return true
        return runCatching {
            val entities = samples.map { s ->
                BiometricSampleEntity(
                    epochSec = s.unixSec,
                    hrBpm = s.heartRate,
                    rrCsv = s.rrIntervalsMs.joinToString(","),
                    motionG = s.dynamicAccelerationG,
                    skinTempC = s.skinTempC,
                    spo2Pct = s.spo2PctOrNull,
                    coarseSleepState = s.coarseSleepState.ordinal,
                    opticalSaturated = s.opticalSaturated,
                    source = "WHOOP_5_MG",
                    stepCadence = s.stepCadence,
                    activityClass = s.activityClass,
                    signalQualityLogVar = s.signalQualityLogVar
                )
            }
            dao.insertSamples(entities)
            samples.minOfOrNull { it.unixSec }?.let { updateDirtyMin(it) }
            true
        }.getOrDefault(false)
    }

    /**
     * Recompute real multi-day Sleep / HRV / Recovery / Strain / Stress / Energy / ACWR summaries
     * across physiological days stored in `biometric_samples` (oldest -> newest).
     * Runs on [Dispatchers.Default] so Main-thread callers never stall UI, uses dirty watermark
     * for fast incremental WHOOP syncs, and seamlessly incorporates prior `WHOOP_EXPORT` history.
     */
    suspend fun recomputeTodayFromWhoopRaw(forceFullWindow: Boolean = false) = withContext(Dispatchers.Default) {
        recomputeMutex.withLock {
            recomputeTodayFromWhoopRawLocked(forceFullWindow = forceFullWindow)
        }
    }

    private suspend fun recomputeTodayFromWhoopRawLocked(forceFullWindow: Boolean = true) {
        val dirtyMin = pendingDirtyMinEpochSec.getAndSet(Long.MAX_VALUE)
        try {
            val minEpoch = dao.getMinSampleEpoch() ?: return
            val maxEpoch = dao.getMaxSampleEpoch() ?: return
            val zone = ZoneId.systemDefault()
            val maxDate = Instant.ofEpochSecond(maxEpoch).atZone(zone).toLocalDate()
            val minDate = Instant.ofEpochSecond(minEpoch).atZone(zone).toLocalDate()

            val existingReal = dao.getRealDailySummaries(200)
                .associateBy { it.dateIso }
                .toMutableMap()
            val hasAnyFullNightAnywhere = existingReal.values.any { it.sleepTotalMin >= 180 }

            val isIncremental = !forceFullWindow && dirtyMin != Long.MAX_VALUE && existingReal.isNotEmpty()
            val queryStartEpoch = DailyRecomputePipeline.computeQueryStartEpoch(
                minEpoch = minEpoch,
                maxEpoch = maxEpoch,
                isIncremental = isIncremental,
                dirtyMinEpochSec = dirtyMin
            )
            val fullWindowStartDate = if (minDate.isBefore(maxDate.minusDays(13))) maxDate.minusDays(13) else minDate

            val bodyHistory = dao.getRealBodyMeasurements(60)
            val latestBody = bodyHistory.firstOrNull()
            val baseParams = secureStore.getAlgorithmParams()
            val agePrior = MaxHrEstimator.agePriorBpm(baseParams.ageYears, baseParams.isFemale)
            val initialMaxHrPeaks = secureStore.getMaxHrPeaks()
            val effectiveMaxHr = MaxHrEstimator.resolve(baseParams, initialMaxHrPeaks, maxDate).effectiveMaxHrBpm

            val liveLbm = latestBody?.let { b ->
                when {
                    b.bodyFatPct != null && b.bodyFatPct in 4.0..55.0 -> b.weightKg * (1.0 - b.bodyFatPct / 100.0)
                    b.muscleMassKg != null && b.boneMassKg != null -> b.muscleMassKg + b.boneMassKg
                    else -> null
                }
            }
            // Mask both the journal illness day AND the following morning's overnight sleep (dateIso + 1)
            val illnessDates = HashSet<String>()
            for (je in dao.observeJournalEntries().first()) {
                if (!je.isDemo && je.isIllness) {
                    illnessDates.add(je.dateIso)
                    runCatching { LocalDate.parse(je.dateIso).plusDays(1).toString() }
                        .getOrNull()?.let { illnessDates.add(it) }
                }
            }
            val learnedNeed = PersonalBaselineEngine.learnNonCircularSleepNeedMin(
                history = existingReal.values.toList(),
                params = baseParams,
                preferredSource = MetricSource.WHOOP_1HZ,
                illnessDates = illnessDates
            )?.also {
                if (it != baseParams.learnedSleepNeedMin) secureStore.saveLearnedSleepNeedMin(it)
            } ?: baseParams.learnedSleepNeedMin
            val personalStagePrior = PersonalBaselineEngine.computePersonalStagePrior(
                history = existingReal.values.toList(),
                zoneId = zone,
                illnessDates = illnessDates
            )

            val params = baseParams.copy(
                maxHrBpm = effectiveMaxHr,
                ageYears = secureStore.userAgeYears,
                heightCm = secureStore.userHeightCm,
                weightKg = latestBody?.weightKg ?: baseParams.weightKg,
                leanBodyMassKg = liveLbm,
                learnedSleepNeedMin = learnedNeed
            )
            // Causal timestamped HRR60 history `(endTimeSec -> hrr60Bpm)` so future/stale workouts never leak
            val causalHrr60ByEndSec = LinkedHashMap<Long, Int>()
            dao.getRealWorkouts().forEach { w ->
                w.hrr60Bpm?.takeIf { it in 5..90 }?.let { causalHrr60ByEndSec[w.endTimeSec] = it }
            }

            val workoutsInWindow = dao.findOverlappingWorkouts(queryStartEpoch, maxEpoch)
            val sampleFetchStart = minOf(
                queryStartEpoch,
                workoutsInWindow.minOfOrNull { it.startTimeSec } ?: queryStartEpoch
            )
            val windowSamples = getSamplesBetweenChunked(sampleFetchStart, maxEpoch).map { it.toOneHzSample() }

            // Delegate ALL pure multi-day physiological recomputation to DailyRecomputePipeline
            // (exact same production code exercised by hourly streaming incremental-vs-full tests!).
            val baseRequest = DailyRecomputePipeline.RecomputeRequest(
                windowSamples = windowSamples,
                existingReal = existingReal,
                workoutsInWindow = workoutsInWindow,
                params = params,
                effectiveMaxHr = effectiveMaxHr,
                agePriorBpm = agePrior,
                initialMaxHrPeaks = initialMaxHrPeaks,
                illnessDates = illnessDates,
                causalHrr60ByEndSec = causalHrr60ByEndSec,
                personalStagePrior = personalStagePrior,
                zone = zone,
                maxDate = maxDate,
                fullWindowStartDate = fullWindowStartDate,
                isIncremental = isIncremental,
                dirtyMinEpochSec = dirtyMin,
                hasAnyFullNightAnywhere = hasAnyFullNightAnywhere,
                manualSleepEndDateIso = secureStore.manualSleepEndDateIso,
                manualSleepEndEpochSec = secureStore.manualSleepEndEpochSec
            )
            var recomputeResult = DailyRecomputePipeline.recompute(baseRequest)

            // Persist rolling self-correcting Max HR peak buffer WITHOUT overwriting user's manual algo_max_hr;
            // if a retracted optical spike or newly confirmed PR changed effectiveMaxHr, run ONE clean second
            // pass immediately so today's Strain & Karvonen zones never lag by 1 sync cycle (BUG-4).
            val resolvedMaxHr = MaxHrEstimator.resolve(baseParams, recomputeResult.updatedMaxHrPeaks, maxDate)
            if (recomputeResult.updatedMaxHrPeaks != secureStore.getMaxHrPeaks() ||
                secureStore.getResolvedAutoMaxHrOrNull() != resolvedMaxHr.effectiveMaxHrBpm
            ) {
                secureStore.saveMaxHrPeaks(recomputeResult.updatedMaxHrPeaks, resolvedMaxHr.effectiveMaxHrBpm)
            }
            val finalEffectiveMaxHr = resolvedMaxHr.effectiveMaxHrBpm
            if (finalEffectiveMaxHr != effectiveMaxHr) {
                recomputeResult = DailyRecomputePipeline.recompute(
                    baseRequest.copy(
                        params = params.copy(maxHrBpm = finalEffectiveMaxHr),
                        effectiveMaxHr = finalEffectiveMaxHr,
                        initialMaxHrPeaks = recomputeResult.updatedMaxHrPeaks
                    )
                )
            }

            recomputeResult.updatedWorkouts.forEach { dao.upsertWorkout(it) }
            recomputeResult.workoutIdsToDelete.forEach { dao.deleteWorkoutById(it) }

            val accumulatedDfaWindows = recomputeResult.accumulatedDfaWindows
            val lastSteadyRhr = recomputeResult.lastSteadyRhr
            val builtSummaries = recomputeResult.builtSummaries.toMutableList()

            // Strictly-gated multi-workout DFA α1 personal threshold aggregation (updates ONLY at >= 0.70 confidence)
            if (accumulatedDfaWindows.size >= 12) {
                val est = DfaAlpha1Analyzer.estimateThresholds(accumulatedDfaWindows, lastSteadyRhr, finalEffectiveMaxHr)
                if (est != null && est.confidence0To1 >= 0.70) {
                    secureStore.saveDfaThresholds(est.lt1HrBpm, est.lt2HrBpm, est.confidence0To1)
                    val refined = PersonalStrainCalibrator.refineWithDfaThresholds(
                        current = secureStore.getStrainCalibration(),
                        estimate = est,
                        steadyRhrBpm = lastSteadyRhr,
                        maxHrBpm = finalEffectiveMaxHr
                    )
                    if (refined.intensityK != secureStore.getStrainCalibration().intensityK) {
                        secureStore.saveStrainCalibration(refined)
                    }
                }
            }

            if (builtSummaries.isNotEmpty()) {
                val lastIdx = builtSummaries.lastIndex
                val newest = builtSummaries[lastIdx]
                val s400Note = RecoveryAndStrainEngine.computeBodyCompositionInsight(bodyHistory, newest.strainScore)
                val realWorkouts = dao.getRealWorkouts()
                val runWarn = RecoveryAndStrainEngine.computeRunningImpactSummary(realWorkouts, newest.dateIso).warningRu
                val monotonyNote = if (newest.trainingMonotony != null && newest.trainingMonotony >= 2.0) {
                    "Монотонность нагрузок за 7 дн высокая (${String.format(java.util.Locale.US, "%.1f", newest.trainingMonotony)}) — добавь лёгкий разгрузочный день."
                } else null
                val combinedInsight = listOfNotNull(
                    newest.bodyInsightRu.ifBlank { null },
                    monotonyNote,
                    s400Note.ifBlank { null },
                    runWarn
                ).joinToString(" ")
                if (combinedInsight.isNotBlank()) {
                    builtSummaries[lastIdx] = newest.copy(bodyInsightRu = combinedInsight)
                }
                val replaceFrom = recomputeResult.replaceFrom ?: builtSummaries.first().dateIso
                val replaceTo = recomputeResult.replaceTo ?: maxOf(maxDate.toString(), builtSummaries.last().dateIso)
                // Atomic Room @Transaction replacement so UI never flashes empty summaries
                dao.replaceWhoop1HzSummariesInRange(replaceFrom, replaceTo, builtSummaries)
            }

            // 90-day 1Hz raw sample retention (runs at most once per 24h once real daily summaries exist)
            val pruneNowMs = System.currentTimeMillis()
            if (pruneNowMs - lastPruneWallMs >= 24L * 3600_000L && dao.getRealDailySummaries(1).isNotEmpty()) {
                val cutoff = (pruneNowMs / 1000L) - 90L * 86_400L
                dao.deleteSamplesOlderThan(cutoff)
                lastPruneWallMs = pruneNowMs
            }
        } catch (t: Throwable) {
            if (dirtyMin != Long.MAX_VALUE) updateDirtyMin(dirtyMin)
            throw t
        }
    }

    /**
     * Recompute BMI/BIA on non-GATT rows after profile edits; NEVER overwrite native dual-frequency
     * Xiaomi Scale S400 GATT measurements with hand-to-foot fallback BIA (avoids -4% fat ping-pong).
     */
    suspend fun recomputeBodyHistoryWithProfile() {
        val params = secureStore.getAlgorithmParams()
        val heightCm = secureStore.userHeightCm
        val ageYears = secureStore.userAgeYears
        val rows = dao.getRealBodyMeasurements(120)
        if (rows.isEmpty()) return
        val updated = rows.map { row ->
            val comp = XiaomiScaleS400Decoder.computeBodyComposition(
                weightKg = row.weightKg,
                heightCm = heightCm,
                ageYears = ageYears,
                isFemale = params.isFemale,
                impedanceLowOhm = row.impedanceLowOhm,
                impedanceHighOhm = row.impedanceHighOhm
            )
            if (row.sourceDevice.contains("GATT") && row.bodyFatPct != null) {
                row.copy(bmi = comp.bmi)
            } else {
                row.copy(
                    bmi = comp.bmi,
                    bodyFatPct = comp.bodyFatPct ?: row.bodyFatPct,
                    muscleMassKg = comp.muscleMassKg ?: row.muscleMassKg,
                    waterPct = comp.waterPct ?: row.waterPct,
                    boneMassKg = comp.boneMassKg ?: row.boneMassKg,
                    visceralFat = comp.visceralFat ?: row.visceralFat,
                    bmrKcal = comp.bmrKcal ?: row.bmrKcal
                )
            }
        }
        dao.upsertBodyMeasurements(updated)
    }

    /** Import an official WHOOP export ZIP archive safely under `recomputeMutex` without overwriting live `WHOOP_1HZ` days */
    suspend fun importWhoopExportZip(input: InputStream): WhoopExportImporter.ImportResult = recomputeMutex.withLock {
        val baseParams = secureStore.getAlgorithmParams()
        val bundle = WhoopExportImporter.parseZip(input, baseParams)

        // Replace prior export rows cleanly (restores wake-date-fixed days & linear TRIMP CTL/ATL)
        dao.deleteWhoopExportSummaries()
        dao.deleteWhoopExportWorkouts(WhoopExportImporter.SOURCE_WHOOP_EXPORT)
        dao.deleteWhoopExportJournalEntries(WhoopExportImporter.JOURNAL_IMPORT_SUMMARY_RU)
        dao.clearOrphanJournalFactors()

        // Persist ALL official WHOOP reference summaries in their own table so paired days accumulate
        // even when `daily_summaries` holds TAKT's own `WHOOP_1HZ` calculation for the same date.
        if (bundle.dailySummaries.isNotEmpty()) {
            dao.upsertWhoopReferenceSummaries(bundle.dailySummaries.map { it.toWhoopReferenceEntity() })
        }

        // Keep ONLY real WHOOP_1HZ full nights (>= 180 min) protected from export overwrite
        val liveFullDates = dao.getRealDailySummaries(200)
            .filter { it.sourceKind == "WHOOP_1HZ" && it.sleepTotalMin >= 180 }
            .map { it.dateIso }
            .toHashSet()
        val daysToInsert = bundle.dailySummaries.filterNot { it.dateIso in liveFullDates }

        if (daysToInsert.isNotEmpty()) {
            dao.clearDemoDailySummaries()
            dao.upsertDailySummaries(daysToInsert)
        }
        var workoutsImportedCount = 0
        if (bundle.workouts.isNotEmpty()) {
            dao.clearDemoWorkouts()
            val dedupedWorkouts = mutableListOf<WorkoutEntity>()
            for (w in bundle.workouts) {
                val overlaps = dao.findOverlappingWorkouts(w.startTimeSec - 900L, w.endTimeSec + 900L)
                if (overlaps.any { it.sourceDevice.startsWith("Redmi") }) continue
                overlaps.filter { it.sourceDevice == RecoveryAndStrainEngine.SOURCE_WHOOP_AUTO }
                    .forEach { dao.deleteWorkoutById(it.id) }
                dedupedWorkouts.add(w)
            }
            workoutsImportedCount = dedupedWorkouts.size
            if (dedupedWorkouts.isNotEmpty()) dao.upsertWorkouts(dedupedWorkouts)
        }
        if (bundle.journalEntries.isNotEmpty()) {
            dao.clearDemoJournalEntries()
            for (je in bundle.journalEntries) {
                if (dao.getJournalEntry(je.dateIso) == null) {
                    dao.upsertJournalEntry(je)
                }
            }
            for ((dateIso, factors) in bundle.journalFactors.groupBy { it.entryDateIso }) {
                if (dao.getJournalEntry(dateIso)?.aiSummaryRu == WhoopExportImporter.JOURNAL_IMPORT_SUMMARY_RU) {
                    dao.deleteFactorsForEntry(dateIso)
                    dao.insertJournalFactors(factors)
                }
            }
        }
        if (bundle.observedMaxHr != null && baseParams.maxHrAutoMode && !baseParams.usesBetaBlockers) {
            // Seed rolling Max HR peak buffer from WHOOP Export (0.80 source weight, never mutates manual algo_max_hr)
            var peaks = secureStore.getMaxHrPeaks()
            val today = LocalDate.now()
            val topExportDays = bundle.workouts
                .filter { (it.maxHr ?: 0) >= 165 }
                .groupBy { it.dateIso }
                .mapNotNull { (d, list) ->
                    val best = list.maxByOrNull { it.maxHr ?: 0 } ?: return@mapNotNull null
                    MaxHrPeakEvent(
                        dateIso = d,
                        epochSec = best.startTimeSec,
                        sustained20sBpm = best.maxHr ?: return@mapNotNull null,
                        dualSensorConfirmed = false,
                        source = MetricSource.WHOOP_EXPORT
                    )
                }
            for (ev in topExportDays) {
                peaks = MaxHrEstimator.mergePeak(peaks, ev, today)
            }
            val resolved = MaxHrEstimator.resolve(baseParams, peaks, today)
            secureStore.saveMaxHrPeaks(peaks, resolved.effectiveMaxHrBpm)
        }
        if (bundle.calibratedStrain != null) {
            secureStore.saveStrainCalibration(bundle.calibratedStrain)
        }
        if (bundle.learnedSleepNeedMin != null) {
            secureStore.saveLearnedSleepNeedMin(bundle.learnedSleepNeedMin)
        }
        recomputeTodayFromWhoopRawLocked(forceFullWindow = true)
        WhoopExportImporter.ImportResult(
            daysImported = daysToInsert.size,
            workoutsImported = workoutsImportedCount,
            journalEntriesImported = bundle.journalEntries.size,
            observedMaxHr = bundle.observedMaxHr,
            calibratedStrain = bundle.calibratedStrain,
            learnedSleepNeedMin = bundle.learnedSleepNeedMin
        )
    }

    /** Re-fit personal StrainCalibration directly from an official WHOOP export archive without altering stored rows */
    suspend fun recalibrateStrainFromWhoopZip(input: InputStream): StrainCalibration? = recomputeMutex.withLock {
        val baseParams = secureStore.getAlgorithmParams()
        val bundle = WhoopExportImporter.parseZip(input, baseParams)
        val fitted = bundle.calibratedStrain ?: return@withLock null
        secureStore.saveStrainCalibration(fitted)
        recomputeTodayFromWhoopRawLocked(forceFullWindow = true)
        fitted
    }

    /** Apply a confirmed calibration (e.g. sRPE-refined or reset to physiological prior) and recompute history */
    suspend fun applyStrainCalibration(calibration: StrainCalibration) = recomputeMutex.withLock {
        secureStore.saveStrainCalibration(calibration.clamped())
        recomputeTodayFromWhoopRawLocked(forceFullWindow = true)
    }

    private fun BiometricSampleEntity.toOneHzSample() = OneHzSample(
        epochSec = epochSec,
        hrBpm = hrBpm,
        rrMs = rrCsv.split(",").mapNotNull { it.toIntOrNull() },
        motionG = motionG,
        skinTempC = skinTempC,
        spo2Pct = spo2Pct,
        coarseAsleep = coarseSleepState == 2,
        coarseSleepState = coarseSleepState,
        opticalSaturated = opticalSaturated,
        stepCadence = stepCadence,
        activityClass = activityClass,
        signalQualityLogVar = signalQualityLogVar
    )

    private fun encodeMinuteHrMap(map: Map<Long, Double>): String {
        if (map.isEmpty()) return ""
        return runCatching {
            val rounded = map.entries.sortedBy { it.key }.associate { (k, v) ->
                k.toString() to ((v * 10.0).roundToInt() / 10.0)
            }
            json.encodeToString(rounded)
        }.getOrDefault("")
    }

    private fun decodeMinuteHrMap(raw: String): Map<Long, Double> {
        if (raw.isBlank()) return emptyMap()
        return runCatching {
            val decoded = json.decodeFromString<Map<String, Double>>(raw)
            val out = LinkedHashMap<Long, Double>(decoded.size)
            for ((k, v) in decoded) {
                val mKey = k.toLongOrNull() ?: continue
                if (v in 35.0..235.0) out[mKey] = v
            }
            out
        }.getOrDefault(emptyMap())
    }

    /** Query Room in 4-hour chunks (~14k rows) so Android's 2MB CursorWindow limit is never hit */
    private suspend fun getSamplesBetweenChunked(fromSec: Long, toSec: Long): List<BiometricSampleEntity> {
        if (toSec < fromSec) return emptyList()
        val chunkSec = 4 * 3600L
        if (toSec - fromSec <= chunkSec) return dao.getSamplesBetween(fromSec, toSec)
        val out = ArrayList<BiometricSampleEntity>()
        var cursor = fromSec
        while (cursor <= toSec) {
            val end = minOf(cursor + chunkSec - 1L, toSec)
            out.addAll(dao.getSamplesBetween(cursor, end))
            cursor = end + 1L
        }
        return out
    }

    /** Ingest ANY workout synced automatically from Redmi Watch 6 Lite & fuse with WHOOP HR/Strain atomically */
    suspend fun ingestRedmiWorkout(
        bundle: XiaomiWatchClient.WorkoutBundle,
        recomputeAfter: Boolean = true
    ) = recomputeMutex.withLock {
        val summary = bundle.summary
        val startSec = summary?.startTimeSec ?: bundle.startTimestampSec
        val endSec = summary?.endTimeSec ?: (startSec + 1800)
        val durationSec = summary?.activeSeconds ?: (endSec - startSec).toInt().coerceAtLeast(60)

        val baseParams = secureStore.getAlgorithmParams()
        val latestBody = dao.getRealBodyMeasurements(1).firstOrNull()
        val liveLbm = latestBody?.let { b ->
            when {
                b.bodyFatPct != null && b.bodyFatPct in 4.0..55.0 -> b.weightKg * (1.0 - b.bodyFatPct / 100.0)
                b.muscleMassKg != null && b.boneMassKg != null -> b.muscleMassKg + b.boneMassKg
                else -> null
            }
        }
        val params = baseParams.copy(
            ageYears = secureStore.userAgeYears,
            heightCm = secureStore.userHeightCm,
            weightKg = latestBody?.weightKg ?: baseParams.weightKg,
            leanBodyMassKg = liveLbm
        )

        val recentSameEngine = dao.getRealDailySummaries(28).filter {
            !it.isDemo &&
                it.sourceKind == "WHOOP_1HZ" &&
                it.sleepTotalMin >= 180 &&
                it.recoveryStatus != "NO_NIGHT_DATA" &&
                it.rhrBpm > 30.0 &&
                MeasurementQuality.parseOrDefault(it.rhrQuality) != MeasurementQuality.INSUFFICIENT
        }
        val steadyRhr = if (recentSameEngine.size >= 3) {
            HrvAndStressEngine.median(recentSameEngine.map { it.rhrBpm })
        } else {
            recentSameEngine.firstOrNull()?.rhrBpm ?: params.restingHrFallbackBpm
        }
        val siteQuietMotionVals = recentSameEngine
            .filter { it.wearSite == params.wearSite.name }
            .take(14)
            .mapNotNull { it.quietMotionG }
        val personalQuietMotionG = if (siteQuietMotionVals.size >= 3) {
            HrvAndStressEngine.median(siteQuietMotionVals)
        } else null

        // Use the EXACT same self-correcting MaxHrEstimator as daily Strain (never stale manual 193 or 1s spikes)
        val effectiveMaxHr = MaxHrEstimator.resolve(
            params = params,
            recentPeaks = secureStore.getMaxHrPeaks()
        ).effectiveMaxHrBpm

        // Exact timestamped per-minute Redmi HR (persisted so Step A & Step C always share one source of truth)
        val redmiMinuteHr = bundle.details
            .mapNotNull { d -> d.hr?.takeIf { it in 40..230 }?.let { (d.timestampSec / 60L) to it.toDouble() } }
            .groupBy { it.first }
            .mapValues { (_, list) -> list.map { it.second }.average() }

        // Fetch simultaneous WHOOP 1Hz samples PLUS +180s tail for post-workout HRR60 / HRR120 analysis
        val whoopRawWithTail = getSamplesBetweenChunked(startSec, endSec + 180L).map { it.toOneHzSample() }
        val whoopRawInWorkout = whoopRawWithTail.filter { it.epochSec <= endSec }
        val conditionedWithTail = SignalConditioner.condition(
            samples = whoopRawWithTail,
            profile = params.wearSite.profile(),
            personalQuietMotionG = personalQuietMotionG
        )
        val watchSummaryZonesCsv = summary?.hrZoneSeconds
            ?.takeIf { it.any { z -> z > 0 } }
            ?.joinToString(",")
            .orEmpty()
        val fused = WorkoutFusionResolver.resolve(
            startSec = startSec,
            endSec = endSec,
            activeDurationSec = durationSec,
            existingCalories = summary?.calories ?: 0,
            redmiAvgHr = summary?.avgHr,
            redmiMaxHr = summary?.maxHr,
            redmiMinuteHr = redmiMinuteHr,
            conditionedWhoop = conditionedWithTail,
            steadyRhrBpm = steadyRhr,
            effectiveMaxHrBpm = effectiveMaxHr,
            params = params,
            existingHrZonesSecCsv = watchSummaryZonesCsv
        )
        val hrrRes = PostWorkoutHrrAnalyzer.analyze(
            workoutEndSec = endSec,
            conditionedSamples = conditionedWithTail,
            restingHrBpm = steadyRhr
        )
        val workoutMech = MechanicalLoadAnalyzer.computeWorkoutMechanicalLoad(whoopRawInWorkout, params.wearSite.profile())
        val dfaWins = DfaAlpha1Analyzer.extractCleanWindows(whoopRawInWorkout)
        val singleWorkoutDfa = DfaAlpha1Analyzer.estimateThresholds(dfaWins, steadyRhr, effectiveMaxHr)
        val computedZones = fused.hrZonesSecCsv

        val (mergedGps, kmSplits) = XiaomiWorkoutParser.mergeTrackAndComputeSplits(bundle.gpsTrack, bundle.details)
        val elevationGainM = XiaomiWorkoutParser.computeElevationGainMeters(mergedGps)
        val swimStyleRu = summary?.swimStyleRu
            ?: bundle.swimLaps.groupingBy { it.styleRu }.eachCount().maxByOrNull { it.value }?.key
        val dateIso = Instant.ofEpochSecond(startSec).atZone(ZoneId.systemDefault()).toLocalDate().toString()
        val sportKind = summary?.sportKind ?: XiaomiWorkoutParser.SportKind.OUTDOOR_RUN

        dao.clearDemoWorkouts()
        // Deduplicate against overlapping WHOOP Export, auto-detected WHOOP 5.0 MG, or shifted Redmi re-sync rows
        val overlaps = dao.findOverlappingWorkouts(startSec - 900L, endSec + 900L)
        var existingRedmiId = 0L
        for (near in overlaps) {
            when {
                near.sourceDevice == WhoopExportImporter.SOURCE_WHOOP_EXPORT ||
                    near.sourceDevice == RecoveryAndStrainEngine.SOURCE_WHOOP_AUTO -> {
                    dao.deleteWorkoutById(near.id)
                }
                near.sourceDevice.startsWith("Redmi") && near.startTimeSec <= endSec && near.endTimeSec >= startSec -> {
                    if (existingRedmiId == 0L) {
                        existingRedmiId = near.id
                    } else {
                        dao.deleteWorkoutById(near.id)
                    }
                }
            }
        }
        val prevWorkout = if (existingRedmiId != 0L) dao.getWorkoutByIdOnce(existingRedmiId) else null
        val persistedRedmiMinJson = encodeMinuteHrMap(redmiMinuteHr).ifBlank { prevWorkout?.redmiMinuteHrJson ?: "" }
        dao.upsertWorkout(
            WorkoutEntity(
                id = existingRedmiId,
                startTimeSec = startSec,
                endTimeSec = endSec,
                dateIso = dateIso,
                sportKind = sportKind.name,
                sportTitleRu = sportKind.labelRu,
                sourceDevice = fused.sourceDevice,
                durationSec = durationSec,
                distanceMeters = summary?.distanceMeters ?: 0,
                calories = fused.calories,
                avgPaceSecPerKm = summary?.avgPaceSecPerKm,
                bestPaceSecPerKm = summary?.bestPaceSecPerKm,
                avgHr = fused.avgHr,
                maxHr = fused.maxHr,
                avgCadenceSpm = summary?.avgCadenceSpm,
                avgStrideCm = summary?.avgStrideCm,
                elevationGainM = elevationGainM,
                strainImpact = fused.strainImpact,
                aerobicEffect = summary?.aerobicEffect,
                anaerobicEffect = summary?.anaerobicEffect,
                vo2Max = summary?.vo2Max,
                hrZonesSecCsv = computedZones,
                poolLengthMeters = summary?.poolLengthMeters,
                swimLaps = summary?.swimLaps ?: bundle.swimLaps.size.takeIf { it > 0 },
                totalStrokes = summary?.totalStrokes,
                avgSwolf = summary?.avgSwolf,
                swimStyleRu = swimStyleRu,
                gpsPointsJson = json.encodeToString(mergedGps.map { GpsPointDto(it.lat, it.lon, it.heartRate, it.paceSecPerKm, it.altitudeMeters) }),
                kmSplitsJson = json.encodeToString(kmSplits.map { KmSplitDto(it.kmIndex, it.distanceMeters, it.durationSec, it.paceSecPerKm, it.avgHr, it.avgCadence) }),
                swimLapsJson = json.encodeToString(bundle.swimLaps.map { SwimLapDto(it.lapIndex, it.durationSec, it.strokes, it.swolf, it.styleRu, it.avgHr) }),
                isDemo = false,
                sRpe = prevWorkout?.sRpe,
                legsFeel = prevWorkout?.legsFeel,
                redmiMinuteHrJson = persistedRedmiMinJson,
                hrr60Bpm = hrrRes?.hrr60Bpm ?: prevWorkout?.hrr60Bpm,
                hrr120Bpm = hrrRes?.hrr120Bpm ?: prevWorkout?.hrr120Bpm,
                mechanicalLoad = if (workoutMech > 0) workoutMech else (prevWorkout?.mechanicalLoad ?: 0),
                dfaCleanWindows = dfaWins.size,
                dfaEstimatedLt1Hr = singleWorkoutDfa?.lt1HrBpm ?: prevWorkout?.dfaEstimatedLt1Hr,
                dfaEstimatedLt2Hr = singleWorkoutDfa?.lt2HrBpm ?: prevWorkout?.dfaEstimatedLt2Hr
            )
        )
        updateDirtyMin(startSec)
        if (recomputeAfter) {
            recomputeTodayFromWhoopRawLocked(forceFullWindow = false)
        }
    }

    /** Seed defaults & clearly-labeled demonstration preview history when database is empty */
    suspend fun ensureSeeded() {
        secureStore.applyCalibratedProfileDefaultsOnce()
        if (dao.countHabits() == 0) {
            dao.upsertHabits(
                listOf(
                    HabitEntity("magnesium", "Магний", "Восстановление", 1),
                    HabitEntity("no_late_meal", "Без еды за 3ч до сна", "Питание", 2),
                    HabitEntity("caffeine_before_14", "Кофе до 14:00", "Кофеин", 3),
                    HabitEntity("hydration_2l", "Вода 2+ л", "Питание", 4),
                    HabitEntity("stretching", "Растяжка", "Восстановление", 5),
                    HabitEntity("no_screens", "Без экранов перед сном", "Сон", 6),
                    HabitEntity("no_fast_food", "Без фастфуда и жирного", "Питание", 7),
                    HabitEntity("daily_cardio", "Бег / кардио", "Тренировка", 8)
                )
            )
        }
        val existingAlarm = dao.getSmartAlarm()
        if (existingAlarm == null) {
            dao.upsertSmartAlarm(
                SmartAlarmEntity(
                    enabled = true,
                    windowStartHour = 7,
                    windowStartMinute = 0,
                    windowEndHour = 7,
                    windowEndMinute = 30,
                    targetStage = "LIGHT",
                    useWhoopHaptics = true,
                    usePhoneBackupSound = true,
                    lastTriggeredText = null
                )
            )
        } else if (existingAlarm.lastTriggeredText == "07:12 · Лёгкая фаза") {
            dao.upsertSmartAlarm(existingAlarm.copy(lastTriggeredText = null))
        }

        // One-time cleanup of legacy demo data so the user sees 100% real personal data only
        if (!secureStore.demoPurgeMigrationDone) {
            secureStore.demoModeEnabled = false
            clearAllDemoData()
            secureStore.demoPurgeMigrationDone = true
        } else if (!secureStore.demoModeEnabled) {
            clearAllDemoData()
        } else if (dao.getRecentDailySummaries(1).isEmpty()) {
            seedDemoCalibrationData()
        }
    }

    private suspend fun clearAllDemoData() {
        dao.clearDemoDailySummaries()
        dao.clearDemoWorkouts()
        dao.clearDemoJournalEntries()
        dao.clearOrphanJournalFactors()
        dao.clearDemoBodyMeasurements()
        dao.clearDemoBloodPressures()
    }

    suspend fun toggleDemoMode(enabled: Boolean) {
        secureStore.demoModeEnabled = enabled
        if (enabled) {
            if (dao.getRecentDailySummaries(1).isEmpty()) seedDemoCalibrationData()
        } else {
            clearAllDemoData()
        }
    }

    private suspend fun seedDemoCalibrationData() {
        val today = LocalDate.now()
        val zone = ZoneId.systemDefault()

        // Seed realistic 7-day Xiaomi Scale S400 demo history (auto-cleared on first real weigh-in!)
        val demoWeights = listOf(78.4, 78.6, 78.9, 79.1, 78.8, 79.3, 79.5)
        val bodyRows = demoWeights.mapIndexed { idx, wKg ->
            val d = today.minusDays(idx.toLong())
            val ts = d.atTime(7, 25).atZone(zone).toEpochSecond()
            val comp = XiaomiScaleS400Decoder.computeBodyComposition(
                weightKg = wKg,
                heightCm = secureStore.userHeightCm,
                ageYears = secureStore.userAgeYears,
                isFemale = false,
                impedanceLowOhm = 488.0 + idx * 3.0,
                impedanceHighOhm = 415.0 + idx * 2.5
            )
            BodyMeasurementEntity(
                epochSec = ts,
                dateIso = d.toString(),
                weightKg = wKg,
                bmi = comp.bmi,
                bodyFatPct = comp.bodyFatPct,
                muscleMassKg = comp.muscleMassKg,
                waterPct = comp.waterPct,
                boneMassKg = comp.boneMassKg,
                visceralFat = comp.visceralFat,
                bmrKcal = comp.bmrKcal,
                heartRateBpm = 56 + (idx % 4),
                impedanceLowOhm = 488.0 + idx * 3.0,
                impedanceHighOhm = 415.0 + idx * 2.5,
                sourceDevice = "Xiaomi Scale S400",
                isDemo = true
            )
        }
        dao.upsertBodyMeasurements(bodyRows)
        val hypno = listOf(
            HypnoBlock(0, 12), HypnoBlock(1, 28), HypnoBlock(2, 54), HypnoBlock(1, 24),
            HypnoBlock(3, 28), HypnoBlock(1, 32), HypnoBlock(2, 42), HypnoBlock(1, 26),
            HypnoBlock(3, 44), HypnoBlock(0, 8), HypnoBlock(1, 48), HypnoBlock(2, 16),
            HypnoBlock(3, 42), HypnoBlock(1, 58)
        )
        val hypnoStr = json.encodeToString(hypno)

        // 10 realistic days so trends & journal factor correlations immediately demonstrate real math
        data class SeedDay(
            val offset: Long, val rec: Int, val hrv: Double, val rhr: Double,
            val strain: Double, val stress: Double, val sleepM: Int, val deepM: Int, val remM: Int,
            val lateMeal: Boolean, val highCoffee: Boolean, val magnesium: Boolean, val note: String
        )
        val days = listOf(
            SeedDay(0, 82, 74.0, 51.0, 13.4, 1.1, 462, 112, 114, false, false, true, "Спокойный вечер, выпил магний, лёг в 23:20. Утром лёгкость."),
            SeedDay(1, 61, 60.0, 55.0, 15.8, 1.7, 412, 82, 92, true, true, false, "Поздно съел пиццу в 22:30, переел, днём 3 кофе, лёг около 01:00."),
            SeedDay(2, 86, 78.0, 50.0, 11.2, 0.9, 485, 124, 120, false, false, true, "Ранняя пробежка, растяжка, магний перед сном, без кофе после обеда."),
            SeedDay(3, 54, 55.0, 56.0, 16.4, 2.1, 392, 74, 86, true, true, false, "Завал по работе, много кофе, поздно поужинал пастой."),
            SeedDay(4, 79, 71.0, 52.0, 14.1, 1.2, 456, 108, 110, false, false, true, "Плавание в бассейне, баня, магний, спалось крепко."),
            SeedDay(5, 64, 62.0, 54.0, 12.6, 1.5, 424, 88, 96, true, false, false, "Поздний ужин в 22:45, немного переел."),
            SeedDay(6, 88, 81.0, 49.0, 9.8, 0.8, 492, 128, 124, false, false, true, "День восстановления, прогулка, магний, сон 8+ часов."),
            SeedDay(7, 58, 57.0, 55.0, 17.2, 1.9, 405, 78, 90, true, true, false, "Тяжёлый интервальный бег, потом поздно поел и 3 эспрессо за день.")
        )

        val summaryEntities = days.map { d ->
            val date = today.minusDays(d.offset)
            val sleepStart = date.minusDays(1).atTime(23, 30).atZone(zone).toEpochSecond()
            val sleepEnd = sleepStart + (d.sleepM + 20) * 60L
            // Distinct per-day realistic stress series derived from that day's stress & strain
            val daySeries = List(12) { h ->
                val phase = h / 11.0
                val morningDip = if (h < 3) 0.45 else 1.0
                val workoutPeak = if (h in 7..9) (d.strain / 21.0) * 1.4 else 0.0
                val v = ((d.stress * 0.72 * morningDip) + workoutPeak + 0.25 * sin((h + d.offset) * 0.85))
                    .coerceIn(0.25, 2.95)
                String.format(java.util.Locale.US, "%.2f", if (h == 11) d.stress else v)
            }.joinToString(",")

            DailySummaryEntity(
                dateIso = date.toString(),
                recoveryPct = d.rec,
                recoveryLabelRu = when { d.rec >= 67 -> "Высокое"; d.rec >= 34 -> "Среднее"; else -> "Низкое" },
                hrvRmssdMs = d.hrv,
                hrvDeltaPct = (((d.hrv - 67.0) / 67.0) * 100.0).roundToInt(),
                rhrBpm = d.rhr,
                strainScore = d.strain,
                strainTargetMin = 12.0,
                strainTargetMax = 15.5,
                stressScore0To3 = d.stress,
                stressLevelRu = when { d.stress < 1.0 -> "Низкий"; d.stress < 2.0 -> "Умеренный"; else -> "Высокий" },
                sleepTotalMin = d.sleepM,
                sleepNeedMin = 465,
                sleepDebtMin = (465 - d.sleepM).coerceAtLeast(0),
                sleepEfficiencyPct = 92,
                sleepPerformancePct = ((d.sleepM * 100.0) / 465.0).roundToInt().coerceAtMost(100),
                awakeMin = 20,
                lightMin = (d.sleepM - d.deepM - d.remM).coerceAtLeast(100),
                deepMin = d.deepM,
                remMin = d.remM,
                respiratoryRateBpm = 14.4 + (d.offset % 3) * 0.1,
                skinTempC = 33.4,
                skinTempDeltaC = if (d.rec < 60) 0.4 else 0.1,
                spo2Pct = if (d.rec < 60) 97.0 else 98.0,
                sleepStartEpochSec = sleepStart,
                sleepEndEpochSec = sleepEnd,
                hypnogramJson = hypnoStr,
                stressSeriesCsv = daySeries,
                isDemo = true
            )
        }
        dao.upsertDailySummaries(summaryEntities)

        for (d in days) {
            val entryDate = today.minusDays(d.offset + 1).toString()
            val affectsDate = today.minusDays(d.offset).toString()
            dao.upsertJournalEntry(
                JournalEntryEntity(
                    dateIso = entryDate,
                    rawText = d.note,
                    aiSummaryRu = "Структурировано для расчёта корреляций",
                    parsedByAi = true,
                    isDemo = true
                )
            )
            val tags = mutableListOf<JournalFactorEntity>()
            if (d.lateMeal) tags.add(JournalFactorEntity(entryDateIso = entryDate, affectsMorningDateIso = affectsDate, factorKey = "late_meal", labelRu = "Поздняя еда", category = "Питание", valence = "negative"))
            if (d.highCoffee) tags.add(JournalFactorEntity(entryDateIso = entryDate, affectsMorningDateIso = affectsDate, factorKey = "high_caffeine", labelRu = "Много кофе", category = "Кофеин", valence = "negative"))
            if (d.magnesium) tags.add(JournalFactorEntity(entryDateIso = entryDate, affectsMorningDateIso = affectsDate, factorKey = "magnesium", labelRu = "Магний", category = "Восстановление", valence = "positive"))
            if (tags.isNotEmpty()) dao.insertJournalFactors(tags)
        }

        // Seed realistic GPS Running + Pool Swimming + Tempo Run workouts (clearly marked isDemo = true)
        val loopGps = List(48) { i ->
            val angle = (i / 48.0) * 2.0 * Math.PI
            val lat = 55.7520 + 0.0085 * sin(angle) + 0.0018 * sin(2 * angle)
            val lon = 37.6175 + 0.0135 * cos(angle)
            val hr = 150 + (28 * sin(angle * 1.5)).roundToInt()
            val pace = 294 - (14 * sin(angle)).roundToInt()
            GpsPointDto(lat, lon, hr, pace, 138f + (12f * sin(angle)).toFloat())
        }
        val runSplits = listOf(
            KmSplitDto(1, 1000, 306, 306, 142, 172),
            KmSplitDto(2, 1000, 298, 298, 148, 174),
            KmSplitDto(3, 1000, 292, 292, 151, 176),
            KmSplitDto(4, 1000, 286, 286, 156, 178),
            KmSplitDto(5, 1000, 284, 284, 159, 179),
            KmSplitDto(6, 1000, 290, 290, 157, 177),
            KmSplitDto(7, 1000, 294, 294, 154, 175),
            KmSplitDto(8, 1000, 298, 298, 152, 174),
            KmSplitDto(9, 420, 121, 288, 155, 176)
        )
        val swimLaps = List(16) { i ->
            SwimLapDto(i + 1, 47 + (i % 4), 19 + (i % 3), 66 + (i % 5), "Кроль", 134 + (i % 8))
        }

        val runStart = today.atTime(18, 0).atZone(zone).toEpochSecond()
        val swimStart = today.minusDays(2).atTime(19, 15).atZone(zone).toEpochSecond()
        val tempoStart = today.minusDays(4).atTime(8, 10).atZone(zone).toEpochSecond()

        dao.upsertWorkouts(
            listOf(
                WorkoutEntity(
                    startTimeSec = runStart,
                    endTimeSec = runStart + 2475,
                    dateIso = today.toString(),
                    sportKind = XiaomiWorkoutParser.SportKind.OUTDOOR_RUN.name,
                    sportTitleRu = "Бег на улице",
                    sourceDevice = "Redmi + WHOOP",
                    durationSec = 2475,
                    distanceMeters = 8420,
                    calories = 584,
                    avgPaceSecPerKm = 294,
                    bestPaceSecPerKm = 284,
                    avgHr = 152,
                    maxHr = 178,
                    avgCadenceSpm = 176,
                    avgStrideCm = 115,
                    elevationGainM = 64,
                    strainImpact = 11.4,
                    aerobicEffect = 3.6f,
                    anaerobicEffect = 1.4f,
                    vo2Max = 53,
                    hrZonesSecCsv = "180,540,1080,585,90",
                    gpsPointsJson = json.encodeToString(loopGps),
                    kmSplitsJson = json.encodeToString(runSplits),
                    isDemo = true
                ),
                WorkoutEntity(
                    startTimeSec = swimStart,
                    endTimeSec = swimStart + 2160,
                    dateIso = today.minusDays(2).toString(),
                    sportKind = XiaomiWorkoutParser.SportKind.POOL_SWIM.name,
                    sportTitleRu = "Плавание в бассейне",
                    sourceDevice = "Redmi + WHOOP",
                    durationSec = 2160,
                    distanceMeters = 1500,
                    calories = 412,
                    avgPaceSecPerKm = 1440,
                    bestPaceSecPerKm = 1320,
                    avgHr = 138,
                    maxHr = 156,
                    avgCadenceSpm = null,
                    avgStrideCm = null,
                    strainImpact = 9.2,
                    aerobicEffect = 3.1f,
                    anaerobicEffect = 0.8f,
                    hrZonesSecCsv = "320,760,840,240,0",
                    poolLengthMeters = 25,
                    swimLaps = 60,
                    totalStrokes = 1180,
                    avgSwolf = 67,
                    swimStyleRu = "Кроль",
                    swimLapsJson = json.encodeToString(swimLaps),
                    isDemo = true
                ),
                WorkoutEntity(
                    startTimeSec = tempoStart,
                    endTimeSec = tempoStart + 1530,
                    dateIso = today.minusDays(4).toString(),
                    sportKind = XiaomiWorkoutParser.SportKind.OUTDOOR_RUN.name,
                    sportTitleRu = "Бег на улице",
                    sourceDevice = "Redmi + WHOOP",
                    durationSec = 1530,
                    distanceMeters = 5250,
                    calories = 398,
                    avgPaceSecPerKm = 276,
                    bestPaceSecPerKm = 262,
                    avgHr = 161,
                    maxHr = 178,
                    avgCadenceSpm = 180,
                    avgStrideCm = 121,
                    elevationGainM = 38,
                    strainImpact = 12.1,
                    aerobicEffect = 3.9f,
                    anaerobicEffect = 2.4f,
                    vo2Max = 53,
                    hrZonesSecCsv = "90,210,540,570,120",
                    gpsPointsJson = json.encodeToString(loopGps),
                    kmSplitsJson = json.encodeToString(runSplits.take(5)),
                    isDemo = true
                )
            )
        )
    }

    private fun compressEpochsToBlocks(
        stages: List<SleepStage>,
        targetStageMins: IntArray? = null
    ): List<HypnoBlock> {
        if (stages.isEmpty()) return emptyList()
        val blocks = mutableListOf<HypnoBlock>()
        var cur = stages.first()
        var count = 0
        var accHalf = 0
        var prevRounded = 0
        for (st in stages) {
            if (st == cur) {
                count++
            } else {
                val curRounded = ((accHalf + count) * 0.5).roundToInt()
                val mins = (curRounded - prevRounded).coerceAtLeast(0)
                if (mins > 0) blocks.add(HypnoBlock(cur.ordinal, mins))
                accHalf += count
                prevRounded = curRounded
                cur = st
                count = 1
            }
        }
        val curRounded = ((accHalf + count) * 0.5).roundToInt()
        val mins = (curRounded - prevRounded).coerceAtLeast(0)
        if (mins > 0) blocks.add(HypnoBlock(cur.ordinal, mins))

        // Enforce exact per-stage conservation against Hamilton KPI minutes (0 min discrepancy per stage!)
        if (targetStageMins != null && targetStageMins.size == 4) {
            for (s in 0..3) {
                var diff = targetStageMins[s] - blocks.filter { it.s == s }.sumOf { it.m }
                if (diff > 0) {
                    val idx = blocks.withIndex().filter { it.value.s == s }.maxByOrNull { it.value.m }?.index
                    if (idx != null) {
                        blocks[idx] = blocks[idx].copy(m = blocks[idx].m + diff)
                    } else {
                        blocks.add(HypnoBlock(s, diff))
                    }
                } else if (diff < 0) {
                    var rem = -diff
                    while (rem > 0) {
                        val idx = blocks.withIndex().filter { it.value.s == s && it.value.m > 1 }.maxByOrNull { it.value.m }?.index
                            ?: blocks.indexOfFirst { it.s == s }
                        if (idx < 0) break
                        val curM = blocks[idx].m
                        val take = minOf(rem, curM - 1).takeIf { it > 0 } ?: 1
                        val nextM = curM - take
                        if (nextM <= 0) blocks.removeAt(idx) else blocks[idx] = blocks[idx].copy(m = nextM)
                        rem -= take
                    }
                }
            }
        }
        return blocks
    }
}
