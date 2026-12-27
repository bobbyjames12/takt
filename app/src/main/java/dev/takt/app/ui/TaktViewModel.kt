package dev.takt.app.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.Immutable
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.takt.app.TaktApplication
import dev.takt.app.ai.AiProvider
import dev.takt.app.ai.AiProviderConfig
import dev.takt.app.compute.AlgorithmParams
import dev.takt.app.compute.BloodPressureAnalyzer
import dev.takt.app.compute.SleepStageEngine
import dev.takt.app.compute.strain.PersonalStrainCalibrator
import dev.takt.app.compute.strain.StrainCalibration
import dev.takt.app.compute.strain.WhoopWearSite
import dev.takt.app.data.CalendarRecurrence
import dev.takt.app.data.db.CalendarTaskEntity
import dev.takt.app.data.db.SmartAlarmEntity
import dev.takt.app.data.db.TaktDatabase
import dev.takt.app.data.db.UnifiedAlarmEntity
import dev.takt.app.protocol.omron.OmronBpProtocol
import dev.takt.app.protocol.whoop.WhoopBleClient
import dev.takt.app.protocol.xiaomi.WatchNoteReconciler
import dev.takt.app.protocol.xiaomi.XiaomiCloudAuthClient
import dev.takt.app.protocol.xiaomi.XiaomiWireProto
import dev.takt.app.service.DiscoveredWearable
import dev.takt.app.service.WearableSyncService
import dev.takt.app.service.watch.TaktNotificationListenerService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.File
import java.time.LocalDate

@Immutable
data class CoachMessage(
    val id: Long,
    val isUser: Boolean,
    val text: String
)

@Immutable
data class BannerEvent(
    val message: String,
    val actionLabel: String? = null,
    val onAction: (() -> Unit)? = null
)

@Immutable
data class WatchCompanionPrefs(
    val notificationsEnabled: Boolean = true,
    val screenOnOnNotif: Boolean = true,
    val callsEnabled: Boolean = true,
    val musicEnabled: Boolean = true,
    val cameraRemoteEnabled: Boolean = true,
    val dndSyncEnabled: Boolean = true,
    val silentSyncEnabled: Boolean = true,
    val calendarSyncEnabled: Boolean = true,
    val contactsSyncEnabled: Boolean = true,
    val gpsAssistEnabled: Boolean = true,
    val raiseMode: Int = 0,
    val raiseStartH: Int = 7,
    val raiseStartM: Int = 0,
    val raiseEndH: Int = 23,
    val raiseEndM: Int = 0,
    val sleepModeEnabled: Boolean = false,
    val sleepStartH: Int = 23,
    val sleepStartM: Int = 0,
    val sleepEndH: Int = 7,
    val sleepEndM: Int = 0,
    val hrIntervalMin: Int = 0,
    val hrHighAlert: Int = 160,
    val hrLowAlert: Int = 45,
    val spo2Mode: Int = 1,
    val stressAllDay: Boolean = false,
    val standingEnabled: Boolean = true,
    val stepGoal: Int = 10000,
    val calorieGoal: Int = 500,
    val standingGoal: Int = 12
)

class TaktViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as TaktApplication
    private val repo = app.repository

    val latestDaily = repo.latestDailySummary
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    val recentDays = repo.recentDailySummaries
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val workouts = repo.allWorkouts
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val latestWorkout = repo.latestWorkout
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    val journalEntries = repo.journalEntries
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val allFactors = repo.allFactors
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val factorImpacts = repo.factorImpacts
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    private val todayDateIso = MutableStateFlow(LocalDate.now().toString())

    val habits = repo.activeHabits
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val allCompletedHabitLogs = repo.allCompletedHabitLogs
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val calendarTasks = repo.allCalendarTasks
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val dayNotes = repo.visibleDayNotes
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    @OptIn(ExperimentalCoroutinesApi::class)
    val todayHabitLogs = todayDateIso
        .flatMapLatest { date -> repo.observeHabitLogsForDate(date) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val smartAlarm = repo.smartAlarm
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    val unifiedAlarms = repo.unifiedAlarms
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val latestBody = repo.latestBodyMeasurement
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    val bodyHistory = repo.recentBodyMeasurements
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val latestBp = repo.latestBloodPressure
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    val bpHistory = repo.recentBloodPressures
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val whoopStatus = app.whoopClient.status
    val whoopLiveHr: StateFlow<WhoopBleClient.LiveHrSnapshot> = app.whoopClient.liveHrState
    val redmiStatus = app.xiaomiClient.status
    val omronStatus = app.omronClient.status
    val omronScanStatus = app.omronScanner.status
    val watchfaces = app.xiaomiClient.watchfaces
    val watchAlarms = app.xiaomiClient.watchAlarms
    val watchReminders = app.xiaomiClient.watchReminders
    val watchWorldClocks = app.xiaomiClient.watchWorldClocks
    val watchUploadProgress = app.xiaomiClient.uploadProgressPct
    val watchUploadError = app.xiaomiClient.uploadError
    val runningGpsActive = app.xiaomiClient.runningGpsActive
    val notificationListenerEnabled = TaktNotificationListenerService.isListenerBound
    val scaleStatus = app.scaleScanner.status
    val scaleGattStatus = app.scaleGattClient.status
    val liveAlarmStatus = app.smartAlarmEngine.status
    val discoveryState = app.discoveryManager.state

    private val _watchPrefs = MutableStateFlow(loadWatchPrefs())
    val watchPrefs: StateFlow<WatchCompanionPrefs> = _watchPrefs.asStateFlow()

    private val _aiConfig = MutableStateFlow(app.secureStore.getAiConfig())
    val aiConfig: StateFlow<AiProviderConfig> = _aiConfig.asStateFlow()

    private val _algoParams = MutableStateFlow(app.secureStore.getEffectiveAlgorithmParams())
    val algoParams: StateFlow<AlgorithmParams> = _algoParams.asStateFlow()

    val srpeDrift: StateFlow<PersonalStrainCalibrator.SrpeDriftAssessment> =
        combine(repo.allWorkouts, _algoParams) { ws, params ->
            PersonalStrainCalibrator.evaluateSrpeDrift(ws, params.strainCalibration)
        }.stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5000),
            PersonalStrainCalibrator.SrpeDriftAssessment(0, 0.0, false, null, null)
        )

    private val _whoopMac = MutableStateFlow(app.secureStore.whoopMac)
    val whoopMac: StateFlow<String> = _whoopMac.asStateFlow()

    private val _whoopName = MutableStateFlow(app.secureStore.whoopName)
    val whoopName: StateFlow<String> = _whoopName.asStateFlow()

    private val _redmiMac = MutableStateFlow(app.secureStore.redmiMac)
    val redmiMac: StateFlow<String> = _redmiMac.asStateFlow()

    private val _redmiName = MutableStateFlow(app.secureStore.redmiName)
    val redmiName: StateFlow<String> = _redmiName.asStateFlow()

    private val _redmiAuthKey = MutableStateFlow(app.secureStore.redmiAuthKeyHex)
    val redmiAuthKey: StateFlow<String> = _redmiAuthKey.asStateFlow()

    private val _scaleMac = MutableStateFlow(app.secureStore.scaleMac)
    val scaleMac: StateFlow<String> = _scaleMac.asStateFlow()

    private val _scaleName = MutableStateFlow(app.secureStore.scaleName)
    val scaleName: StateFlow<String> = _scaleName.asStateFlow()

    private val _scaleBindKey = MutableStateFlow(app.secureStore.scaleBindKeyHex)
    val scaleBindKey: StateFlow<String> = _scaleBindKey.asStateFlow()

    private val _scaleLoginToken = MutableStateFlow(app.secureStore.scaleLoginTokenHex)
    val scaleLoginToken: StateFlow<String> = _scaleLoginToken.asStateFlow()

    private val _omronMac = MutableStateFlow(app.secureStore.omronMac)
    val omronMac: StateFlow<String> = _omronMac.asStateFlow()

    private val _omronName = MutableStateFlow(app.secureStore.omronName)
    val omronName: StateFlow<String> = _omronName.asStateFlow()

    private val _omronUserSlot = MutableStateFlow(app.secureStore.omronUserSlot)
    val omronUserSlot: StateFlow<Int> = _omronUserSlot.asStateFlow()

    private val _omronPaired = MutableStateFlow(app.secureStore.omronPaired)
    val omronPaired: StateFlow<Boolean> = _omronPaired.asStateFlow()

    private val _weatherCity = MutableStateFlow(app.secureStore.weatherCity)
    val weatherCity: StateFlow<String> = _weatherCity.asStateFlow()

    private val _userHeightCm = MutableStateFlow(app.secureStore.userHeightCm)
    val userHeightCm: StateFlow<Int> = _userHeightCm.asStateFlow()

    private val _userAgeYears = MutableStateFlow(app.secureStore.userAgeYears)
    val userAgeYears: StateFlow<Int> = _userAgeYears.asStateFlow()

    private val _cloudFetchBusy = MutableStateFlow(false)
    val cloudFetchBusy: StateFlow<Boolean> = _cloudFetchBusy.asStateFlow()

    private val _cloudFetchResult = MutableStateFlow<XiaomiCloudAuthClient.FetchResult?>(null)
    val cloudFetchResult: StateFlow<XiaomiCloudAuthClient.FetchResult?> = _cloudFetchResult.asStateFlow()

    private val _redmiPreferBle = MutableStateFlow(app.secureStore.redmiPreferBle)
    val redmiPreferBle: StateFlow<Boolean> = _redmiPreferBle.asStateFlow()

    private val _demoMode = MutableStateFlow(app.secureStore.demoModeEnabled)
    val demoMode: StateFlow<Boolean> = _demoMode.asStateFlow()

    private val _journalBusy = MutableStateFlow(false)
    val journalBusy: StateFlow<Boolean> = _journalBusy.asStateFlow()

    private val _aiChatBusy = MutableStateFlow(false)
    val aiChatBusy: StateFlow<Boolean> = _aiChatBusy.asStateFlow()

    private val _whoopImportBusy = MutableStateFlow(false)
    val whoopImportBusy: StateFlow<Boolean> = _whoopImportBusy.asStateFlow()

    private val _coachMessages = MutableStateFlow<List<CoachMessage>>(emptyList())
    val coachMessages: StateFlow<List<CoachMessage>> = _coachMessages.asStateFlow()

    private val _bannerEvent = MutableStateFlow<BannerEvent?>(null)
    val bannerEvent: StateFlow<BannerEvent?> = _bannerEvent.asStateFlow()

    fun observeWorkout(id: Long) = repo.observeWorkoutById(id)

    private val _sleepEndedToday = MutableStateFlow(isManualSleepEndedToday())
    val sleepEndedToday: StateFlow<Boolean> = _sleepEndedToday.asStateFlow()

    private fun isManualSleepEndedToday(): Boolean {
        val today = LocalDate.now().toString()
        return app.secureStore.manualSleepEndDateIso == today && app.secureStore.manualSleepEndEpochSec > 0L
    }

    fun refreshCurrentDate() {
        val now = LocalDate.now().toString()
        if (todayDateIso.value != now) todayDateIso.value = now
        _sleepEndedToday.value = isManualSleepEndedToday()
    }

    fun endSleepNow() {
        val today = LocalDate.now().toString()
        val nowSec = System.currentTimeMillis() / 1000L
        app.secureStore.setManualSleepEnd(today, nowSec)
        _sleepEndedToday.value = true
        viewModelScope.launch {
            runCatching { app.whoopClient.triggerHistorySync() }
            repo.recomputeTodayFromWhoopRaw(forceFullWindow = true)
            _bannerEvent.value = BannerEvent("Сон завершён · показатели обновлены")
        }
    }

    fun resumeSleepToday() {
        app.secureStore.clearManualSleepEnd()
        _sleepEndedToday.value = false
        viewModelScope.launch {
            repo.recomputeTodayFromWhoopRaw(forceFullWindow = true)
            _bannerEvent.value = BannerEvent("Сон снова открыт · досыпание засчитается")
        }
    }

    fun exportDatabaseBackup(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            val tmp = File(app.cacheDir, "takt_export.db")
            try {
                if (tmp.exists()) tmp.delete()
                val exported = TaktDatabase.exportDatabaseToFile(app, tmp)
                if (!exported || !tmp.exists() || tmp.length() == 0L) {
                    _bannerEvent.value = BannerEvent("Не удалось создать резервную копию БД")
                    return@launch
                }
                val out = app.contentResolver.openOutputStream(uri)
                if (out == null) {
                    _bannerEvent.value = BannerEvent("Не удалось открыть файл для сохранения")
                    return@launch
                }
                tmp.inputStream().use { input ->
                    out.use { output ->
                        input.copyTo(output)
                        output.flush()
                    }
                }
                _bannerEvent.value = BannerEvent("Резервная копия сохранена")
            } catch (e: Exception) {
                _bannerEvent.value = BannerEvent("Ошибка сохранения копии: ${e.message ?: "не удалось записать файл"}")
            } finally {
                runCatching { tmp.delete() }
            }
        }
    }

    fun ensureBackgroundSyncStarted() {
        WearableSyncService.safeStart(app, WearableSyncService.ACTION_START)
    }

    fun startBackgroundSync() {
        WearableSyncService.safeStart(app, WearableSyncService.ACTION_SYNC_NOW)
    }

    fun updateSmartAlarm(config: SmartAlarmEntity) {
        viewModelScope.launch {
            repo.saveSmartAlarm(config)
            app.smartAlarmEngine.arm(config)
        }
    }

    fun saveUnifiedAlarm(alarm: UnifiedAlarmEntity) {
        viewModelScope.launch(Dispatchers.IO) {
            repo.saveUnifiedAlarm(alarm, app.xiaomiClient, app.smartAlarmEngine)
        }
    }

    fun toggleUnifiedAlarm(alarm: UnifiedAlarmEntity, enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            repo.saveUnifiedAlarm(alarm.copy(enabled = enabled), app.xiaomiClient, app.smartAlarmEngine)
        }
    }

    fun deleteUnifiedAlarm(id: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            repo.deleteUnifiedAlarm(id, app.xiaomiClient, app.smartAlarmEngine)
        }
    }

    fun testWhoopHaptics() {
        viewModelScope.launch {
            app.whoopClient.buzzMaverick(loopCount = 2)
            _bannerEvent.value = BannerEvent("Отправлен импульс вибрации на WHOOP 5.0 MG")
        }
    }

    fun startWhoopEcg() {
        viewModelScope.launch {
            app.whoopClient.startEcgReading(leftWrist = true)
            _bannerEvent.value = BannerEvent("Запуск ЭКГ на WHOOP 5.0 MG — положите палец на датчик")
        }
    }

    fun dismissRingingAlarm() {
        app.smartAlarmEngine.dismiss()
    }

    @Volatile private var lastHoldHintMs: Long = 0L

    fun toggleHabit(habitKey: String, completed: Boolean) {
        toggleHabitForDate(LocalDate.now().toString(), habitKey, completed, showUndo = false)
    }

    fun toggleHabitForDate(
        dateIso: String,
        habitKey: String,
        completed: Boolean,
        showUndo: Boolean = true
    ) {
        viewModelScope.launch {
            repo.toggleHabitForDate(dateIso, habitKey, completed)
            if (showUndo) {
                _bannerEvent.value = BannerEvent(
                    message = if (completed) "Выполнено" else "Снято",
                    actionLabel = "Отменить"
                ) {
                    viewModelScope.launch { repo.toggleHabitForDate(dateIso, habitKey, !completed) }
                }
            }
        }
    }

    fun showHabitHoldHint() {
        val now = System.currentTimeMillis()
        if (now - lastHoldHintMs < 3_000L) return
        lastHoldHintMs = now
        _bannerEvent.value = BannerEvent("Удерживайте, чтобы отметить")
    }

    fun addHabit(name: String, colorHex: String = "#1CD760") {
        viewModelScope.launch { repo.addCustomHabit(name, colorHex = colorHex) }
    }

    fun updateHabit(key: String, name: String, colorHex: String) {
        viewModelScope.launch { repo.updateHabit(key, name, colorHex) }
    }

    fun archiveHabitWithUndo(key: String, labelRu: String) {
        viewModelScope.launch {
            repo.setHabitActive(key, false)
            _bannerEvent.value = BannerEvent(
                message = "Удалено: $labelRu",
                actionLabel = "Отменить"
            ) {
                viewModelScope.launch { repo.setHabitActive(key, true) }
            }
        }
    }

    // ── Calendar Tasks (synced to Redmi Watch Calendar) ──
    private suspend fun pushCalendarToWatchSilent() {
        if (!app.xiaomiClient.isConnected()) return
        val events = repo.buildMergedWatchCalendarEvents(app.phoneDataSync.readUpcomingCalendarEvents())
        app.xiaomiClient.syncCalendar(events, disabled = !_watchPrefs.value.calendarSyncEnabled)
    }

    fun saveCalendarTask(
        id: Long = 0L,
        dateIso: String,
        title: String,
        startMinuteOfDay: Int?,
        notifyMinBefore: Int = 10,
        repeatWeekly: Boolean = false
    ) {
        val clean = title.trim()
        if (clean.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            val existing = if (id != 0L) repo.getCalendarTask(id) else null
            val weekday = if (repeatWeekly) {
                runCatching { java.time.LocalDate.parse(dateIso).dayOfWeek.value }.getOrNull()
            } else null
            repo.upsertCalendarTask(
                CalendarTaskEntity(
                    id = id,
                    dateIso = dateIso,
                    title = clean,
                    startMinuteOfDay = startMinuteOfDay,
                    durationMin = if (startMinuteOfDay == null) 1440 else 60,
                    notifyMinBefore = notifyMinBefore,
                    completed = existing?.completed ?: false,
                    createdAtMs = existing?.createdAtMs ?: System.currentTimeMillis(),
                    repeatWeekday = weekday,
                    completedDatesCsv = if (weekday != null) existing?.completedDatesCsv.orEmpty() else "",
                    excludedDatesCsv = if (weekday != null) existing?.excludedDatesCsv.orEmpty() else ""
                )
            )
            pushCalendarToWatchSilent()
        }
    }

    /** Toggle a task on a specific day (for weekly series only that occurrence is marked). */
    fun toggleCalendarTask(id: Long, completed: Boolean, dateIso: String? = null) {
        viewModelScope.launch(Dispatchers.IO) {
            val task = repo.getCalendarTask(id) ?: return@launch
            if (task.repeatWeekday != null && dateIso != null) {
                repo.upsertCalendarTask(
                    task.copy(completedDatesCsv = CalendarRecurrence.withDate(task.completedDatesCsv, dateIso, completed))
                )
            } else {
                repo.setCalendarTaskCompleted(id, completed)
            }
            pushCalendarToWatchSilent()
        }
    }

    /** Remove one occurrence from a weekly series. */
    fun skipCalendarOccurrence(id: Long, dateIso: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val task = repo.getCalendarTask(id) ?: return@launch
            if (task.repeatWeekday == null) {
                repo.deleteCalendarTask(id)
            } else {
                repo.upsertCalendarTask(
                    task.copy(excludedDatesCsv = CalendarRecurrence.withDate(task.excludedDatesCsv, dateIso, true))
                )
            }
            pushCalendarToWatchSilent()
        }
    }

    fun deleteCalendarTask(id: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            repo.deleteCalendarTask(id)
            pushCalendarToWatchSilent()
        }
    }

    // ── Day Notes (two-way synced with Redmi Watch Reminders) ──
    fun createDayNote(dateIso: String, hour: Int, minute: Int, text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            val saved = repo.createDayNote(dateIso, hour, minute, clean)
            if (app.xiaomiClient.isConnected() && dateIso >= LocalDate.now().toString()) {
                val d = runCatching { LocalDate.parse(dateIso) }.getOrNull() ?: return@launch
                repo.markNoteCreateInFlight(saved.id)
                app.xiaomiClient.createWatchReminder(
                    d.year, d.monthValue, d.dayOfMonth, hour, minute,
                    WatchNoteReconciler.watchTitleFor(clean)
                )
            }
        }
    }

    fun updateDayNote(id: Long, dateIso: String, hour: Int, minute: Int, text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            val updated = repo.updateDayNote(id, dateIso, hour, minute, clean) ?: return@launch
            if (!app.xiaomiClient.isConnected()) return@launch
            val wid = updated.watchReminderId
            if (wid != null) {
                val d = runCatching { LocalDate.parse(dateIso) }.getOrNull() ?: return@launch
                app.xiaomiClient.editWatchReminder(
                    wid, d.year, d.monthValue, d.dayOfMonth, hour, minute,
                    WatchNoteReconciler.watchTitleFor(clean)
                )
            } else {
                app.xiaomiClient.requestReminders()
            }
        }
    }

    fun toggleDayNoteCompleted(id: Long, completed: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            val updated = repo.toggleDayNoteCompleted(id, completed) ?: return@launch
            if (!app.xiaomiClient.isConnected()) return@launch
            val wid = updated.watchReminderId
            if (completed && wid != null) {
                app.xiaomiClient.deleteWatchReminder(wid)
            } else if (!completed && wid == null && updated.dateIso >= LocalDate.now().toString()) {
                val d = runCatching { LocalDate.parse(updated.dateIso) }.getOrNull() ?: return@launch
                repo.markNoteCreateInFlight(updated.id)
                app.xiaomiClient.createWatchReminder(
                    d.year, d.monthValue, d.dayOfMonth, updated.hour, updated.minute,
                    WatchNoteReconciler.watchTitleFor(updated.text)
                )
            }
        }
    }

    fun deleteDayNote(id: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            val watchId = repo.markDayNoteDeleted(id)
            if (watchId != null && app.xiaomiClient.isConnected()) {
                app.xiaomiClient.deleteWatchReminder(watchId)
            }
        }
    }

    fun submitJournalForDate(dateIso: String, text: String, isIllness: Boolean = false) {
        if (text.isBlank()) return
        viewModelScope.launch {
            _journalBusy.value = true
            val byAi = repo.saveAndAnalyzeJournal(dateIso, text, isIllness = isIllness)
            _journalBusy.value = false
            _bannerEvent.value = BannerEvent(
                if (byAi) "ИИ разобрал запись и обновил корреляции"
                else "Сохранено локально · подключите ключ DeepSeek для ИИ-разбора"
            )
        }
    }

    fun toggleIllnessForDate(dateIso: String, isIllness: Boolean) {
        viewModelScope.launch {
            repo.toggleIllnessForDate(dateIso, isIllness)
            _bannerEvent.value = BannerEvent(
                if (isIllness) "День отмечен как болезнь · исключён из корреляций"
                else "Отметка болезни снята"
            )
        }
    }

    fun updateWorkoutFeedback(workoutId: Long, sRpe: Int?, legsFeel: Int?) {
        viewModelScope.launch {
            repo.updateWorkoutFeedback(workoutId, sRpe, legsFeel)
        }
    }

    fun submitJournalYesterday(text: String) {
        submitJournalForDate(LocalDate.now().minusDays(1).toString(), text)
    }

    fun deleteJournalEntry(dateIso: String) {
        viewModelScope.launch {
            repo.deleteJournalEntry(dateIso)
            _bannerEvent.value = BannerEvent("Запись за $dateIso удалена")
        }
    }

    fun askAiAnalyst(question: String) {
        if (question.isBlank()) return
        val trimmed = question.trim()
        val now = System.currentTimeMillis()
        _coachMessages.value = _coachMessages.value + CoachMessage(id = now, isUser = true, text = trimmed)
        viewModelScope.launch {
            _aiChatBusy.value = true
            val sri = SleepStageEngine.computeSleepRegularityIndex(
                recentDays.value
                    .filter { !it.isDemo && it.sleepStartEpochSec > 0L && it.sleepEndEpochSec > it.sleepStartEpochSec }
                    .map { it.sleepStartEpochSec to it.sleepEndEpochSec }
            )
            val illnessDates = journalEntries.value
                .filter { it.isIllness && !it.isDemo }
                .map { it.dateIso }
                .toSet()
            val res = app.journalAiService.askBiometricAnalyst(
                config = app.secureStore.getAiConfig(),
                question = trimmed,
                recentDays = recentDays.value,
                recentWorkouts = workouts.value,
                impacts = factorImpacts.value,
                latestBody = latestBody.value,
                sri = sri,
                illnessDates = illnessDates,
                bpReadings = bpHistory.value,
                algoParams = app.secureStore.getEffectiveAlgorithmParams()
            )
            val reply = res.getOrElse { err ->
                val hint = if (app.secureStore.getAiConfig().apiKey.isBlank()) {
                    "Откройте «Датчики и настройки» и добавьте API-ключ."
                } else {
                    "Проверьте интернет-соединение, API-ключ и Base URL в настройках."
                }
                "Не удалось получить ответ (${err.message ?: "ошибка сети"}). $hint"
            }
            _coachMessages.value = _coachMessages.value + CoachMessage(
                id = System.currentTimeMillis(),
                isUser = false,
                text = reply
            )
            _aiChatBusy.value = false
        }
    }

    fun clearCoachHistoryWithUndo() {
        val backup = _coachMessages.value
        if (backup.isEmpty()) return
        _coachMessages.value = emptyList()
        _bannerEvent.value = BannerEvent(
            message = "Диалог коуча очищен",
            actionLabel = "Отменить",
            onAction = { _coachMessages.value = backup }
        )
    }

    fun refreshAndScanWearables() {
        _whoopMac.value = app.secureStore.whoopMac
        _whoopName.value = app.secureStore.whoopName
        _redmiMac.value = app.secureStore.redmiMac
        _redmiName.value = app.secureStore.redmiName
        _redmiAuthKey.value = app.secureStore.redmiAuthKeyHex
        _omronMac.value = app.secureStore.omronMac
        _omronName.value = app.secureStore.omronName
        _omronUserSlot.value = app.secureStore.omronUserSlot
        _omronPaired.value = app.secureStore.omronPaired
        _demoMode.value = app.secureStore.demoModeEnabled
        app.discoveryManager.startScan()
    }

    fun refreshBondedOnly() {
        app.discoveryManager.refreshBondedDevices()
    }

    fun stopWearableScan() {
        app.discoveryManager.stopScan()
    }

    /** 1-tap connect already-paired or discovered WHOOP 5.0 MG (zero keys, zero MAC typing!) */
    fun bindDiscoveredWhoop(device: DiscoveredWearable) {
        app.secureStore.whoopMac = device.mac
        app.secureStore.whoopName = device.name
        _whoopMac.value = app.secureStore.whoopMac
        _whoopName.value = app.secureStore.whoopName
        startBackgroundSync()
        _bannerEvent.value = BannerEvent("${device.name} подключён · автосвязь активна")
    }

    /** 1-tap select already-paired or discovered Redmi Watch 6 Lite */
    fun bindDiscoveredRedmi(device: DiscoveredWearable) {
        app.secureStore.redmiMac = device.mac
        app.secureStore.redmiName = device.name
        _redmiMac.value = app.secureStore.redmiMac
        _redmiName.value = app.secureStore.redmiName
        if (app.secureStore.redmiAuthKeyHex.length >= 32) {
            startBackgroundSync()
            _bannerEvent.value = BannerEvent("${device.name} подключены · автосинхр. запущена")
        } else {
            _bannerEvent.value = BannerEvent("${device.name} выбраны · осталось получить ключ Xiaomi")
        }
    }

    /** In-app 1-time Xiaomi Cloud login to fetch the 16-byte watch key automatically */
    fun fetchXiaomiWatchKeyFromCloud(
        username: String,
        password: String,
        region: XiaomiCloudAuthClient.Region
    ) {
        viewModelScope.launch {
            _cloudFetchBusy.value = true
            _cloudFetchResult.value = null
            val result = XiaomiCloudAuthClient.fetchWearableKeys(username, password, region)
            handleCloudFetchResult(result)
        }
    }

    /** Complete in-app Xiaomi 2FA with the 6-digit email/SMS code */
    fun submitXiaomi2faCode(code: String) {
        viewModelScope.launch {
            _cloudFetchBusy.value = true
            val result = XiaomiCloudAuthClient.complete2faAndFetchKeys(code)
            handleCloudFetchResult(result)
        }
    }

    private fun handleCloudFetchResult(result: XiaomiCloudAuthClient.FetchResult) {
        _cloudFetchBusy.value = false
        _cloudFetchResult.value = result

        if (result is XiaomiCloudAuthClient.FetchResult.Success) {
            // Auto-apply Xiaomi Scale S400 beaconkey if present in cloud list!
            result.watches.firstOrNull { it.isScale }?.let { scale ->
                applyCloudScaleKey(scale)
            }
            val watchList = result.watches.filterNot { it.isScale }
            val targetMac = _redmiMac.value.uppercase()
            val exactMatch = watchList.firstOrNull { it.mac.equals(targetMac, ignoreCase = true) }
            val picked = exactMatch ?: watchList.singleOrNull()
            if (picked != null) {
                applyCloudWatchKey(picked)
            }
        }
    }

    fun bindDiscoveredScale(device: DiscoveredWearable) {
        app.secureStore.scaleMac = device.mac
        app.secureStore.scaleName = device.name
        _scaleMac.value = app.secureStore.scaleMac
        _scaleName.value = app.secureStore.scaleName
        if (app.secureStore.scaleBindKeyHex.length >= 32) {
            startBackgroundSync()
            _bannerEvent.value = BannerEvent("${device.name} подключены · автоподхват после взвешивания активен")
        } else {
            _bannerEvent.value = BannerEvent("${device.name} выбраны · получите ключ через Xiaomi")
        }
    }

    fun applyCloudScaleKey(scale: XiaomiCloudAuthClient.CloudWatchKey) {
        if (scale.mac.isNotBlank()) {
            app.secureStore.scaleMac = scale.mac
            _scaleMac.value = app.secureStore.scaleMac
        }
        if (scale.name.isNotBlank()) {
            app.secureStore.scaleName = scale.name
            _scaleName.value = app.secureStore.scaleName
        }
        if (scale.authKeyHex.length >= 32) {
            app.secureStore.scaleBindKeyHex = scale.authKeyHex
            _scaleBindKey.value = app.secureStore.scaleBindKeyHex
        }
        if (scale.loginTokenHex.length == 24) {
            app.secureStore.scaleLoginTokenHex = scale.loginTokenHex
            _scaleLoginToken.value = app.secureStore.scaleLoginTokenHex
        }
        startBackgroundSync()
        val mode = if (scale.loginTokenHex.length == 24) "GATT + эфир" else "эфир"
        _bannerEvent.value = BannerEvent("Ключи весов ${scale.name} получены ($mode) · автоподхват активен")
    }

    fun saveScaleConfig(mac: String, bindKey: String, loginToken: String = _scaleLoginToken.value) {
        val cleanMac = mac.trim().uppercase()
        val cleanKey = bindKey.trim().lowercase()
        val cleanTok = loginToken.trim().lowercase()
        if (cleanMac.isNotEmpty() && !MAC_REGEX.matches(cleanMac)) {
            _bannerEvent.value = BannerEvent("Неверный MAC весов (нужно AA:BB:CC:DD:EE:FF)")
            return
        }
        if (cleanKey.isNotEmpty() && !HEX32_REGEX.matches(cleanKey)) {
            _bannerEvent.value = BannerEvent("BindKey весов должен состоять из 32 hex-символов")
            return
        }
        if (cleanTok.isNotEmpty() && !Regex("^[0-9a-f]{24}$").matches(cleanTok)) {
            _bannerEvent.value = BannerEvent("Login Token весов должен состоять из 24 hex-символов")
            return
        }
        app.secureStore.scaleMac = cleanMac
        app.secureStore.scaleBindKeyHex = cleanKey
        app.secureStore.scaleLoginTokenHex = cleanTok
        _scaleMac.value = app.secureStore.scaleMac
        _scaleBindKey.value = app.secureStore.scaleBindKeyHex
        _scaleLoginToken.value = app.secureStore.scaleLoginTokenHex
        startBackgroundSync()
        _bannerEvent.value = BannerEvent("Xiaomi Scale S400 сохранены · фоновый приём активен")
    }

    fun syncScaleGattNow() {
        val mac = app.secureStore.scaleMac
        val tok = app.secureStore.scaleLoginTokenHex
        if (mac.isBlank() || tok.length != 24) {
            _bannerEvent.value = BannerEvent("Для GATT-загрузки замеров нужен 24-hex Login Token из Xiaomi Cloud")
            return
        }
        val bm = app.getSystemService(android.content.Context.BLUETOOTH_SERVICE) as? android.bluetooth.BluetoothManager
        val adapter = bm?.adapter
        if (adapter == null || !adapter.isEnabled) {
            _bannerEvent.value = BannerEvent("Включите Bluetooth для синхронизации весов")
            return
        }
        app.scaleGattClient.triggerSyncIfReady(adapter, mac, tok, force = true)
        _bannerEvent.value = BannerEvent("Подключаюсь к весам S400 для загрузки замеров…")
    }

    fun saveCalibrationProfile(params: AlgorithmParams, heightCm: Int, ageYears: Int) {
        app.secureStore.userHeightCm = heightCm
        app.secureStore.userAgeYears = ageYears
        app.secureStore.saveAlgorithmParams(params.copy(ageYears = ageYears, heightCm = heightCm))
        _userHeightCm.value = app.secureStore.userHeightCm
        _userAgeYears.value = app.secureStore.userAgeYears
        _algoParams.value = app.secureStore.getEffectiveAlgorithmParams()
        viewModelScope.launch(Dispatchers.IO) {
            repo.recomputeBodyHistoryWithProfile()
            repo.recomputeTodayFromWhoopRaw(forceFullWindow = true)
            _algoParams.value = app.secureStore.getEffectiveAlgorithmParams()
        }
        _bannerEvent.value = BannerEvent("Профиль (${params.wearSite.labelRu}) сохранён · пересчитываю историю")
    }

    fun applyStrainCalibration(calibration: StrainCalibration) {
        viewModelScope.launch(Dispatchers.IO) {
            repo.applyStrainCalibration(calibration)
            _algoParams.value = app.secureStore.getEffectiveAlgorithmParams()
            _bannerEvent.value = BannerEvent("Калибровка нагрузки обновлена: ${calibration.source.labelRu}")
        }
    }

    fun recalibrateStrainFromBundledWhoop() {
        viewModelScope.launch(Dispatchers.IO) {
            val fitted = runCatching {
                app.assets.open("local_whoop_export.zip").use { stream ->
                    repo.recalibrateStrainFromWhoopZip(stream)
                }
            }.getOrNull()
            _algoParams.value = app.secureStore.getEffectiveAlgorithmParams()
            if (fitted != null) {
                val maeBit = fitted.fitMae?.let { " · ±${String.format(java.util.Locale.US, "%.2f", it)}" }.orEmpty()
                _bannerEvent.value = BannerEvent("Калибровка под твой WHOOP готова (${fitted.sampleCount} трен.$maeBit)")
            } else {
                repo.applyStrainCalibration(StrainCalibration.DEFAULT)
                _algoParams.value = app.secureStore.getEffectiveAlgorithmParams()
                _bannerEvent.value = BannerEvent("Установлена базовая физиологическая модель нагрузки")
            }
        }
    }

    fun importWhoopExportUri(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            _whoopImportBusy.value = true
            try {
                val res = app.contentResolver.openInputStream(uri)?.use { stream ->
                    repo.importWhoopExportZip(stream)
                }
                _algoParams.value = app.secureStore.getAlgorithmParams()
                if (res != null) {
                    val hrBit = res.observedMaxHr?.let { " · пик ЧСС $it" }.orEmpty()
                    _bannerEvent.value = BannerEvent(
                        "WHOOP: +${res.daysImported} дн., ${res.workoutsImported} трен., ${res.journalEntriesImported} зап.$hrBit"
                    )
                } else {
                    _bannerEvent.value = BannerEvent("Не удалось открыть архив WHOOP")
                }
            } catch (e: Exception) {
                _bannerEvent.value = BannerEvent("Ошибка импорта WHOOP: ${e.message ?: "неверный архив"}")
            } finally {
                _whoopImportBusy.value = false
            }
        }
    }

    fun addManualWeight(weightKg: Double) {
        viewModelScope.launch {
            repo.addManualWeight(weightKg)
            _bannerEvent.value = BannerEvent("Вес ${String.format(java.util.Locale.US, "%.1f", weightKg)} кг сохранён")
        }
    }

    fun deleteBodyMeasurement(id: Long) {
        viewModelScope.launch { repo.deleteBodyMeasurement(id) }
    }

    // ── Omron M7 Intelli IT & Guided Triple Measurement (3×) ──

    fun bindDiscoveredOmron(device: DiscoveredWearable, startPairingNow: Boolean = true) {
        app.secureStore.omronMac = device.mac
        app.secureStore.omronName = device.name.ifBlank { "Omron M7 Intelli IT" }
        _omronMac.value = app.secureStore.omronMac
        _omronName.value = app.secureStore.omronName
        if (startPairingNow) {
            pairOmronNow()
        } else {
            startBackgroundSync()
            _bannerEvent.value = BannerEvent("${device.name} выбран · автоподхват активен")
        }
    }

    fun saveOmronConfig(mac: String, userSlot: Int = _omronUserSlot.value) {
        val cleanMac = mac.trim().uppercase()
        if (cleanMac.isNotEmpty() && !MAC_REGEX.matches(cleanMac)) {
            _bannerEvent.value = BannerEvent("Неверный MAC тонометра (нужно AA:BB:CC:DD:EE:FF)")
            return
        }
        app.secureStore.omronMac = cleanMac
        app.secureStore.omronUserSlot = userSlot.coerceIn(0, 2)
        _omronMac.value = app.secureStore.omronMac
        _omronUserSlot.value = app.secureStore.omronUserSlot
        startBackgroundSync()
        _bannerEvent.value = BannerEvent("Omron M7 сохранён · автосинхронизация активна")
    }

    fun setOmronUserSlot(slot: Int) {
        app.secureStore.omronUserSlot = slot.coerceIn(0, 2)
        _omronUserSlot.value = app.secureStore.omronUserSlot
    }

    fun pairOmronNow() {
        val mac = app.secureStore.omronMac
        if (mac.isBlank()) {
            _bannerEvent.value = BannerEvent("Сначала выберите Omron M7 в списке устройств")
            return
        }
        val bm = app.getSystemService(android.content.Context.BLUETOOTH_SERVICE) as? android.bluetooth.BluetoothManager
        val adapter = bm?.adapter
        if (adapter == null || !adapter.isEnabled) {
            _bannerEvent.value = BannerEvent("Включите Bluetooth для сопряжения с Omron")
            return
        }
        app.omronClient.pairAndSyncAsync(
            adapter = adapter,
            macAddress = mac,
            unlockKeyHex = app.secureStore.omronUnlockKeyHex,
            userSlotFilter = app.secureStore.omronUserSlot
        ) { modelName, keyHex ->
            app.secureStore.omronName = modelName
            app.secureStore.omronUnlockKeyHex = keyHex
            app.secureStore.omronPaired = true
            _omronName.value = modelName
            _omronPaired.value = true
            app.omronScanner.startListening(adapter, mac, forceRefresh = true)
        }
        _bannerEvent.value = BannerEvent("Сопряжение с Omron M7 (убедитесь, что на экране мигает «P»)…")
    }

    fun syncOmronNow() {
        val mac = app.secureStore.omronMac
        if (mac.isBlank()) {
            _bannerEvent.value = BannerEvent("Сначала подключите Omron M7 в Настройках")
            return
        }
        val bm = app.getSystemService(android.content.Context.BLUETOOTH_SERVICE) as? android.bluetooth.BluetoothManager
        val adapter = bm?.adapter
        if (adapter == null || !adapter.isEnabled) {
            _bannerEvent.value = BannerEvent("Включите Bluetooth для синхронизации Omron")
            return
        }
        app.omronClient.triggerSyncIfReady(
            adapter = adapter,
            macAddress = mac,
            unlockKeyHex = app.secureStore.omronUnlockKeyHex,
            userSlotFilter = app.secureStore.omronUserSlot,
            force = true
        )
    }

    fun deleteBloodPressure(id: Long) {
        viewModelScope.launch {
            val deleted = repo.deleteBloodPressure(id)
            if (deleted != null) {
                _bannerEvent.value = BannerEvent(
                    message = "Замер ${deleted.sysMmHg}/${deleted.diaMmHg} удалён",
                    actionLabel = "Отменить",
                    onAction = {
                        viewModelScope.launch { repo.restoreBloodPressure(deleted) }
                    }
                )
            }
        }
    }

    fun parseBpSubReadings(rawJson: String) = repo.parseSubReadings(rawJson)

    fun startOmronActiveListen() {
        val bm = app.getSystemService(android.content.Context.BLUETOOTH_SERVICE) as? android.bluetooth.BluetoothManager
        val mac = app.secureStore.omronMac
        if (bm?.adapter?.isEnabled == true && mac.isNotBlank()) {
            app.omronScanner.startActiveSessionListening(bm.adapter, mac)
        }
    }

    fun stopOmronActiveListen() {
        app.omronScanner.stopActiveSessionListening()
    }

    override fun onCleared() {
        app.omronScanner.stopActiveSessionListening()
        super.onCleared()
    }

    fun applyCloudWatchKey(watch: XiaomiCloudAuthClient.CloudWatchKey) {
        if (watch.mac.isNotBlank() && _redmiMac.value.isBlank()) {
            app.secureStore.redmiMac = watch.mac
            _redmiMac.value = app.secureStore.redmiMac
        }
        if (watch.name.isNotBlank() && _redmiName.value.isBlank()) {
            app.secureStore.redmiName = watch.name
            _redmiName.value = app.secureStore.redmiName
        }
        app.secureStore.redmiAuthKeyHex = watch.authKeyHex
        _redmiAuthKey.value = app.secureStore.redmiAuthKeyHex
        _cloudFetchResult.value = null
        startBackgroundSync()
        _bannerEvent.value = BannerEvent("Ключ ${watch.name} получен автоматически · автосинхр. активна")
    }

    fun clearCloudFetchResult() {
        _cloudFetchResult.value = null
    }

    fun saveWhoopMac(whoopMac: String) {
        val clean = whoopMac.trim().uppercase()
        if (clean.isNotEmpty() && !MAC_REGEX.matches(clean)) {
            _bannerEvent.value = BannerEvent("Неверный формат MAC (нужно AA:BB:CC:DD:EE:FF)")
            return
        }
        app.secureStore.whoopMac = clean
        _whoopMac.value = app.secureStore.whoopMac
        startBackgroundSync()
        _bannerEvent.value = BannerEvent("WHOOP 5.0 MG сохранён · фоновая связь запущена")
    }

    fun saveRedmiConfig(redmiMac: String, redmiAuthKey: String, preferBle: Boolean) {
        val cleanMac = redmiMac.trim().uppercase()
        val cleanKey = redmiAuthKey.trim()
        if (cleanMac.isNotEmpty() && !MAC_REGEX.matches(cleanMac)) {
            _bannerEvent.value = BannerEvent("Неверный MAC часов (нужно 11:22:33:44:55:66)")
            return
        }
        if (cleanKey.isNotEmpty() && !HEX32_REGEX.matches(cleanKey)) {
            _bannerEvent.value = BannerEvent("Auth Key должен состоять из 32 hex-символов")
            return
        }
        app.secureStore.redmiMac = cleanMac
        app.secureStore.redmiAuthKeyHex = cleanKey
        app.secureStore.redmiPreferBle = preferBle
        _redmiMac.value = app.secureStore.redmiMac
        _redmiAuthKey.value = app.secureStore.redmiAuthKeyHex
        _redmiPreferBle.value = preferBle
        startBackgroundSync()
        _bannerEvent.value = BannerEvent("Redmi Watch 6 Lite сохранены · автосинхр. активна")
    }

    fun saveWeatherCity(city: String) {
        val clean = city.trim()
        app.secureStore.weatherCity = clean
        app.secureStore.clearWeatherLocationCache()
        _weatherCity.value = clean
        app.xiaomiClient.pushWeatherNow(forceRefresh = true)
        _bannerEvent.value = BannerEvent("Город для погоды: ${clean.ifBlank { "Авто" }}")
    }

    fun syncWatchWeatherNow() {
        app.xiaomiClient.pushWeatherNow(forceRefresh = true)
        _bannerEvent.value = BannerEvent("Обновляю погоду на Redmi Watch…")
    }

    // ── Redmi Watch 6 Lite Companion Controls (#1–#11) ──
    private fun loadWatchPrefs(): WatchCompanionPrefs = with(app.secureStore) {
        WatchCompanionPrefs(
            notificationsEnabled = watchNotificationsEnabled,
            screenOnOnNotif = watchScreenOnOnNotif,
            callsEnabled = watchCallsEnabled,
            musicEnabled = watchMusicEnabled,
            cameraRemoteEnabled = watchCameraRemoteEnabled,
            dndSyncEnabled = watchDndSyncEnabled,
            silentSyncEnabled = watchSilentSyncEnabled,
            calendarSyncEnabled = watchCalendarSyncEnabled,
            contactsSyncEnabled = watchContactsSyncEnabled,
            gpsAssistEnabled = watchGpsAssistEnabled,
            raiseMode = watchRaiseToWakeMode,
            raiseStartH = watchRaiseStartHour,
            raiseStartM = watchRaiseStartMin,
            raiseEndH = watchRaiseEndHour,
            raiseEndM = watchRaiseEndMin,
            sleepModeEnabled = watchSleepModeEnabled,
            sleepStartH = watchSleepStartHour,
            sleepStartM = watchSleepStartMin,
            sleepEndH = watchSleepEndHour,
            sleepEndM = watchSleepEndMin,
            hrIntervalMin = watchHrIntervalMin,
            hrHighAlert = watchHrHighAlert,
            hrLowAlert = watchHrLowAlert,
            spo2Mode = watchSpo2Mode,
            stressAllDay = watchStressAllDay,
            standingEnabled = watchStandingEnabled,
            stepGoal = watchStepGoal,
            calorieGoal = watchCalorieGoal,
            standingGoal = watchStandingGoal
        )
    }

    fun updateWatchPrefs(next: WatchCompanionPrefs, pushSleepMode: Boolean = false) {
        with(app.secureStore) {
            watchNotificationsEnabled = next.notificationsEnabled
            watchScreenOnOnNotif = next.screenOnOnNotif
            watchCallsEnabled = next.callsEnabled
            watchMusicEnabled = next.musicEnabled
            watchCameraRemoteEnabled = next.cameraRemoteEnabled
            watchDndSyncEnabled = next.dndSyncEnabled
            watchSilentSyncEnabled = next.silentSyncEnabled
            watchCalendarSyncEnabled = next.calendarSyncEnabled
            watchContactsSyncEnabled = next.contactsSyncEnabled
            watchGpsAssistEnabled = next.gpsAssistEnabled
            watchRaiseToWakeMode = next.raiseMode
            watchRaiseStartHour = next.raiseStartH
            watchRaiseStartMin = next.raiseStartM
            watchRaiseEndHour = next.raiseEndH
            watchRaiseEndMin = next.raiseEndM
            watchSleepModeEnabled = next.sleepModeEnabled
            watchSleepStartHour = next.sleepStartH
            watchSleepStartMin = next.sleepStartM
            watchSleepEndHour = next.sleepEndH
            watchSleepEndMin = next.sleepEndM
            watchHrIntervalMin = next.hrIntervalMin
            watchHrHighAlert = next.hrHighAlert
            watchHrLowAlert = next.hrLowAlert
            watchSpo2Mode = next.spo2Mode
            watchStressAllDay = next.stressAllDay
            watchStandingEnabled = next.standingEnabled
            watchStepGoal = next.stepGoal
            watchCalorieGoal = next.calorieGoal
            watchStandingGoal = next.standingGoal
        }
        val prev = _watchPrefs.value
        _watchPrefs.value = next
        if (prev.screenOnOnNotif != next.screenOnOnNotif) {
            app.xiaomiClient.setScreenOnOnNotifications(next.screenOnOnNotif)
        }
        if (prev.cameraRemoteEnabled != next.cameraRemoteEnabled) {
            app.xiaomiClient.setCameraRemote(next.cameraRemoteEnabled)
        }
        if (prev.dndSyncEnabled != next.dndSyncEnabled) {
            app.xiaomiClient.setDndSync(next.dndSyncEnabled)
        }
        if (pushSleepMode || prev.sleepModeEnabled != next.sleepModeEnabled) {
            app.xiaomiClient.setSleepMode(
                next.sleepModeEnabled, next.sleepStartH, next.sleepStartM, next.sleepEndH, next.sleepEndM
            )
        }
    }

    fun findWatch(start: Boolean) {
        app.xiaomiClient.findWatch(start)
        _bannerEvent.value = BannerEvent(if (start) "Поиск часов запущен" else "Поиск часов остановлен")
    }

    fun syncCalendarToWatch() {
        viewModelScope.launch(Dispatchers.IO) {
            val events = repo.buildMergedWatchCalendarEvents(app.phoneDataSync.readUpcomingCalendarEvents())
            app.xiaomiClient.syncCalendar(events, disabled = !_watchPrefs.value.calendarSyncEnabled)
            _bannerEvent.value = BannerEvent(
                if (events.isEmpty() && !app.phoneDataSync.hasCalendarPermission()) "Нет доступа к календарю Android"
                else "Отправлено событий на часы: ${events.size}"
            )
        }
    }

    fun syncContactsToWatch() {
        viewModelScope.launch(Dispatchers.IO) {
            val contacts = app.phoneDataSync.readFavoriteContacts()
            app.xiaomiClient.syncContacts(contacts)
            _bannerEvent.value = BannerEvent(
                if (!app.phoneDataSync.hasContactsPermission()) "Нет доступа к контактам Android"
                else "Отправлено контактов на часы: ${contacts.size}"
            )
        }
    }

    fun refreshWatchfaces() = app.xiaomiClient.requestWatchfaces()
    fun activateWatchface(id: String) = app.xiaomiClient.activateWatchface(id)
    fun deleteWatchface(id: String) = app.xiaomiClient.deleteWatchface(id)

    fun installWatchfaceUri(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            val bytes = runCatching {
                app.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            }.getOrNull()
            if (bytes == null || bytes.isEmpty()) {
                _bannerEvent.value = BannerEvent("Не удалось прочитать файл циферблата")
                return@launch
            }
            app.xiaomiClient.installWatchface(bytes)
        }
    }

    fun installBundledWatchface(assetPath: String = "watchfaces/takt_edge_rails_410x502.bin") {
        viewModelScope.launch(Dispatchers.IO) {
            val bytes = runCatching {
                app.assets.open(assetPath).use { it.readBytes() }
            }.getOrNull()
            if (bytes == null || bytes.isEmpty()) {
                _bannerEvent.value = BannerEvent("Встроенный циферблат не найден")
                return@launch
            }
            app.xiaomiClient.installWatchface(bytes)
        }
    }

    fun createWatchAlarm(
        hour: Int,
        minute: Int,
        repeatMode: Int = 1,
        repeatFlags: Int = 0,
        smartEnabled: Boolean = false
    ) {
        saveUnifiedAlarm(
            UnifiedAlarmEntity(
                hour = hour,
                minute = minute,
                enabled = true,
                repeatMode = repeatMode,
                repeatFlags = repeatFlags,
                smartEnabled = smartEnabled,
                smartWindowMin = 30
            )
        )
        _bannerEvent.value = BannerEvent("Будильник сохранён и отправлен на часы и WHOOP")
    }

    fun toggleWatchAlarm(alarm: XiaomiWireProto.WatchAlarm, enabled: Boolean) =
        app.xiaomiClient.toggleWatchAlarm(alarm, enabled)

    fun deleteWatchAlarm(id: Int) = app.xiaomiClient.deleteWatchAlarm(id)

    fun createWatchReminder(year: Int, month: Int, day: Int, hour: Int, minute: Int, title: String) {
        app.xiaomiClient.createWatchReminder(year, month, day, hour, minute, title)
        _bannerEvent.value = BannerEvent("Напоминание отправлено на часы")
    }

    fun deleteWatchReminder(id: Int) = app.xiaomiClient.deleteWatchReminder(id)

    fun applyWatchHealthSettings() {
        val p = _watchPrefs.value
        app.xiaomiClient.applyRemoteWatchSettings(
            raiseMode = p.raiseMode,
            raiseStartH = p.raiseStartH,
            raiseStartM = p.raiseStartM,
            raiseEndH = p.raiseEndH,
            raiseEndM = p.raiseEndM,
            hrIntervalMin = p.hrIntervalMin,
            hrHighAlert = p.hrHighAlert,
            hrLowAlert = p.hrLowAlert,
            spo2Mode = p.spo2Mode,
            stressAllDay = p.stressAllDay,
            standingEnabled = p.standingEnabled,
            heightCm = app.secureStore.userHeightCm,
            weightKg = latestBody.value?.weightKg?.toFloat() ?: app.secureStore.getAlgorithmParams().weightKg.toFloat(),
            maxHr = app.secureStore.getResolvedEffectiveMaxHrBpm(),
            stepGoal = p.stepGoal,
            calorieGoal = p.calorieGoal,
            standingGoal = p.standingGoal
        )
        _bannerEvent.value = BannerEvent("Настройки здоровья и экрана отправлены на часы")
    }

    /** Switch provider WITHOUT wiping any previously saved API keys */
    fun selectAiProvider(provider: AiProvider) {
        _aiConfig.value = app.secureStore.setActiveAiProvider(provider)
    }

    fun saveAiConfig(config: AiProviderConfig) {
        app.secureStore.saveAiConfig(config)
        _aiConfig.value = app.secureStore.getAiConfig()
        _bannerEvent.value = BannerEvent("ИИ-провайдер ${config.provider.displayName} сохранён")
    }

    fun saveAlgorithmParams(params: AlgorithmParams) {
        app.secureStore.saveAlgorithmParams(params)
        _algoParams.value = params
        viewModelScope.launch(Dispatchers.IO) { repo.recomputeTodayFromWhoopRaw(forceFullWindow = true) }
        _bannerEvent.value = BannerEvent("Параметры алгоритмов обновлены")
    }

    fun toggleDemoMode(enabled: Boolean) {
        viewModelScope.launch {
            repo.toggleDemoMode(enabled)
            _demoMode.value = enabled
        }
    }

    fun clearBanner() {
        _bannerEvent.value = null
    }

    companion object {
        private val MAC_REGEX = Regex("^([0-9A-F]{2}:){5}[0-9A-F]{2}$")
        private val HEX32_REGEX = Regex("^[0-9a-fA-F]{32}$")
    }
}
