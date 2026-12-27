package dev.takt.app.alarm

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat
import dev.takt.app.MainActivity
import dev.takt.app.R
import dev.takt.app.compute.strain.WhoopWearSite
import dev.takt.app.data.db.SmartAlarmEntity
import dev.takt.app.data.db.UnifiedAlarmEntity
import dev.takt.app.protocol.whoop.WhoopBleClient
import dev.takt.app.protocol.xiaomi.XiaomiWatchClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicLong

/**
 * Unified Light-Sleep Smart Alarm Engine coordinating:
 *  - **WHOOP 5.0 MG**: live 0x28 HR/RR + IMU stream for AI Light-sleep detection (`PureRrSleepNetEngine`),
 *    progressive Maverick haptic buzz (`0x13`), on-band slot-1 hardware backup, and double-tap dismiss.
 *  - **Redmi Watch 6 Lite**: native two-way synced alarm at deadline `T`, simultaneous continuous
 *    wrist vibration on early Light-sleep wake (`isCall = true` full-screen alert), on-wrist Dismiss/Silence
 *    dismissing ALL devices, and automatic suppression of the watch's `T` alarm after early wake.
 *  - **Phone**: full-screen lock-screen notification + delayed gentle backup sound via `AlarmManager`.
 */
class SmartAlarmEngine(
    private val context: Context,
    private val whoopClient: WhoopBleClient,
    private val xiaomiClient: XiaomiWatchClient? = null
) {
    companion object {
        const val CHANNEL_ALARM = "takt_alarm_channel"
        private const val ALARM_NOTIF_ID = 1002
        private const val REQ_OPEN_ALARM = 4103
        private const val REQ_DISMISS_ALARM = 4104
        private const val WAKE_LOCK_TAG = "takt:smart_alarm"
        private const val WINDOW_WAKE_LOCK_TIMEOUT_MS = 65 * 60_000L
        private const val RING_WAKE_LOCK_TIMEOUT_MS = 10 * 60_000L
        private const val WATCH_ALARM_CALL_ID = 0
        private const val WATCH_ALARM_CALL_PKG = "phone"
        private const val WATCH_ALARM_CALL_KEY = "takt_smart_alarm_call"
    }

    enum class AlarmState { IDLE, ARMED, MONITORING_LIGHT_SLEEP, RINGING }

    data class LiveAlarmStatus(
        val state: AlarmState = AlarmState.IDLE,
        val lastFiredReason: String? = null,
        val liveHr: Int? = null,
        val activeAlarmId: Long? = null
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _status = MutableStateFlow(LiveAlarmStatus())
    val status: StateFlow<LiveAlarmStatus> = _status.asStateFlow()

    val isRinging: Boolean get() = _status.value.state == AlarmState.RINGING
    val activeRingingAlarmId: Long? get() = if (isRinging) activeUnifiedAlarm?.id else null
    val isWatchCallAlertRinging: Boolean get() = isRinging && watchCallAlertActive

    /** Invoked on early Light-sleep wake so repository suppresses today's watch deadline alarm. */
    @Volatile
    var onEarlyWakeSuppressWatch: (suspend (alarmId: Long, deadlineEpochMs: Long) -> Unit)? = null

    /** Invoked after dismiss() so repository disables one-shot alarms and re-arms the next alarm. */
    @Volatile
    var onDismissedReArm: (suspend (dismissedAlarmId: Long?) -> Unit)? = null

    private var monitorJob: Job? = null
    private var ringJob: Job? = null
    private val monitorGen = AtomicLong(0L)
    private val wakeLockMutex = Any()
    private var wakeLock: PowerManager.WakeLock? = null
    private val ringtoneLock = Any()
    @Volatile
    private var activeRingtone: Ringtone? = null
    @Volatile
    private var lastArmedConfig: SmartAlarmEntity? = null
    @Volatile
    private var activeUnifiedAlarm: UnifiedAlarmEntity? = null
    @Volatile
    private var watchCallAlertActive: Boolean = false

    fun armUnified(
        alarms: List<UnifiedAlarmEntity>,
        skipAlarmIds: Set<Long> = emptySet()
    ): SmartAlarmScheduler.ScheduledOccurrence? {
        val occ = SmartAlarmScheduler.scheduleUnified(context, alarms, skipAlarmIds = skipAlarmIds)
        if (occ == null) {
            if (_status.value.state == AlarmState.MONITORING_LIGHT_SLEEP) {
                monitorGen.incrementAndGet()
                monitorJob?.cancel()
                releaseWakeLock()
            }
            if (!isRinging) {
                _status.value = LiveAlarmStatus(AlarmState.IDLE)
            }
            scope.launch { runCatching { whoopClient.cancelOnBandAlarm(1) } }
            return null
        }
        val deadlineMs = occ.deadline.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        if (!isRinging && _status.value.state != AlarmState.MONITORING_LIGHT_SLEEP) {
            _status.value = LiveAlarmStatus(AlarmState.ARMED, activeAlarmId = occ.alarm.id)
        }
        if (occ.alarm.useWhoopHaptics) {
            scope.launch { runCatching { whoopClient.armOnBandBackupAlarm(deadlineMs, slotId = 1) } }
        } else {
            scope.launch { runCatching { whoopClient.cancelOnBandAlarm(1) } }
        }
        return occ
    }

    fun startUnifiedWakeWindowMonitoring(
        alarm: UnifiedAlarmEntity,
        baseline: AlarmNightBaseline,
        sensitivity: Float,
        wearSite: WhoopWearSite = WhoopWearSite.RIGHT_WRIST,
        windowDeadlineEpochSec: Long = System.currentTimeMillis() / 1000L + alarm.smartWindowMin.coerceIn(5, 60) * 60L,
        onTriggered: suspend (String) -> Unit
    ) {
        activeUnifiedAlarm = alarm
        val myGen = monitorGen.incrementAndGet()
        monitorJob?.cancel()
        _status.value = LiveAlarmStatus(AlarmState.MONITORING_LIGHT_SLEEP, activeAlarmId = alarm.id)
        acquireWakeLock(WINDOW_WAKE_LOCK_TIMEOUT_MS)

        val classifier = WakeWindowClassifier(
            baseline = baseline,
            wearProfile = wearSite.profile(),
            sensitivity = sensitivity,
            windowDeadlineEpochSec = windowDeadlineEpochSec
        )
        val classifierLock = Any()

        monitorJob = scope.launch {
            var imuJob: Job? = null
            try {
                whoopClient.setRealtimeHrDemand("alarm", true)
                whoopClient.setRealtimeImuDemand("alarm", true)

                imuJob = launch {
                    whoopClient.liveImuEvents.collect { imu ->
                        if (!isActive || _status.value.state != AlarmState.MONITORING_LIGHT_SLEEP) return@collect
                        val sec = imu.tsEpoch.takeIf { it > 1_600_000_000L } ?: (System.currentTimeMillis() / 1000L)
                        synchronized(classifierLock) {
                            classifier.onImuSample(sec, imu.dynamicMotionG)
                        }
                    }
                }

                whoopClient.liveHrEvents.collect { sample ->
                    if (!isActive || _status.value.state != AlarmState.MONITORING_LIGHT_SLEEP) return@collect
                    val sec = sample.tsEpoch.takeIf { it > 1_600_000_000L } ?: (System.currentTimeMillis() / 1000L)
                    if (sample.wearing != false && sample.hrBpm in 30..200) {
                        _status.value = _status.value.copy(liveHr = sample.hrBpm)
                    }
                    val decision = synchronized(classifierLock) {
                        classifier.onHrSample(
                            epochSec = sec,
                            hrBpm = sample.hrBpm,
                            rrMs = sample.rrMs,
                            wearing = sample.wearing
                        )
                    }
                    if (decision.shouldTrigger) {
                        val timeStr = LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm"))
                        val stageNote = decision.reasonRu ?: "Лёгкая фаза"
                        val reason = "Сработал в $timeStr · $stageNote"
                        triggerUnifiedAlarm(
                            alarm = alarm,
                            reason = reason,
                            shortWatchBody = stageNote,
                            isEarlyLightWake = true,
                            deadlineEpochMs = windowDeadlineEpochSec * 1000L
                        )
                        onTriggered(reason)
                        monitorJob?.cancel()
                    }
                }
            } finally {
                imuJob?.cancel()
                whoopClient.setRealtimeHrDemand("alarm", false)
                whoopClient.setRealtimeImuDemand("alarm", false)
                if (monitorGen.get() == myGen && _status.value.state != AlarmState.RINGING) {
                    releaseWakeLock()
                }
            }
        }
    }

    fun triggerUnifiedHardDeadline(alarm: UnifiedAlarmEntity, onTriggered: suspend (String) -> Unit) {
        if (_status.value.state == AlarmState.RINGING) return
        activeUnifiedAlarm = alarm
        monitorGen.incrementAndGet()
        val timeStr = LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm"))
        val label = if (alarm.smartEnabled) "Конец окна" else "Будильник"
        val reason = "Сработал в $timeStr · $label"
        triggerUnifiedAlarm(
            alarm = alarm,
            reason = reason,
            shortWatchBody = label,
            isEarlyLightWake = false,
            deadlineEpochMs = 0L
        )
        monitorJob?.cancel()
        scope.launch { onTriggered(reason) }
    }

    private fun triggerUnifiedAlarm(
        alarm: UnifiedAlarmEntity,
        reason: String,
        shortWatchBody: String,
        isEarlyLightWake: Boolean,
        deadlineEpochMs: Long
    ) {
        activeUnifiedAlarm = alarm
        ringJob?.cancel()
        SmartAlarmScheduler.cancel(context)
        _status.value = LiveAlarmStatus(AlarmState.RINGING, lastFiredReason = reason, activeAlarmId = alarm.id)
        acquireWakeLock(RING_WAKE_LOCK_TIMEOUT_MS)
        postAlarmNotification(reason)

        ringJob = scope.launch {
            runCatching { whoopClient.cancelOnBandAlarm(1) }

            // Suppress watch's native deadline alarm if we woke early in Light sleep so it never double-rings!
            if (isEarlyLightWake && deadlineEpochMs > System.currentTimeMillis() + 30_000L) {
                runCatching { onEarlyWakeSuppressWatch?.invoke(alarm.id, deadlineEpochMs) }
            }

            // Listen for WHOOP double-tap dismissal
            val dismissWatcher = launch {
                whoopClient.strapEvents.collect { evt ->
                    if (evt.hapticsDismissedByUser || evt.doubleTap) {
                        dismiss()
                    }
                }
            }

            val whoopState = whoopClient.status.value.state
            val whoopConnected = whoopState == WhoopBleClient.ConnectionState.CONNECTED ||
                whoopState == WhoopBleClient.ConnectionState.SYNCING
            val watchConnected = xiaomiClient?.isConnected() == true

            // 1. Fire WHOOP 5.0 MG Maverick vibration (finite loop <= 6, never 7/infinite)
            if (alarm.useWhoopHaptics && whoopConnected) {
                runCatching { whoopClient.buzzMaverick(loopCount = 5) }
            }

            // 2. Simultaneously vibrate Redmi Watch 6 Lite on early Light-sleep wake (or if alarm isn't on watch)
            //    using native full-screen incoming-alert channel (continuous vibration + on-wrist Dismiss button!).
            val needWatchCallAlert = alarm.useWatchVibration && watchConnected &&
                (isEarlyLightWake || alarm.watchAlarmId == null)
            if (needWatchCallAlert) {
                val timeStr = LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm"))
                watchCallAlertActive = true
                runCatching {
                    xiaomiClient?.sendNotification(
                        id = WATCH_ALARM_CALL_ID,
                        pkg = WATCH_ALARM_CALL_PKG,
                        appName = "ТАКТ",
                        title = "Будильник · $timeStr",
                        body = shortWatchBody,
                        key = WATCH_ALARM_CALL_KEY,
                        isCall = true,
                        timestampMs = System.currentTimeMillis()
                    )
                }
            }

            val wearableVibrating = (alarm.useWhoopHaptics && whoopConnected) ||
                (alarm.useWatchVibration && watchConnected)
            if (wearableVibrating) {
                delay(alarm.backupDelaySec.coerceIn(5, 180) * 1000L)
            }

            // 3. Gentle phone backup sound + vibration if still ringing
            if (isActive && _status.value.state == AlarmState.RINGING && alarm.usePhoneBackupSound) {
                startPhoneBackupAlert()
            }
            dismissWatcher.join()
        }
    }

    fun arm(config: SmartAlarmEntity, skipActiveWindow: Boolean = false) {
        lastArmedConfig = config
        val scheduled = SmartAlarmScheduler.schedule(context, config, skipActiveWindow = skipActiveWindow)
        if (scheduled == null) {
            if (_status.value.state == AlarmState.MONITORING_LIGHT_SLEEP) {
                monitorGen.incrementAndGet()
                monitorJob?.cancel()
                releaseWakeLock()
            }
            _status.value = LiveAlarmStatus(AlarmState.IDLE)
            scope.launch { runCatching { whoopClient.cancelOnBandAlarm(1) } }
            return
        }
        val (_, deadlineMs) = scheduled
        _status.value = LiveAlarmStatus(AlarmState.ARMED)
        if (config.useWhoopHaptics) {
            scope.launch { runCatching { whoopClient.armOnBandBackupAlarm(deadlineMs, slotId = 1) } }
        }
    }

    fun startWakeWindowMonitoring(
        config: SmartAlarmEntity,
        baseline: AlarmNightBaseline,
        sensitivity: Float,
        wearSite: WhoopWearSite = WhoopWearSite.RIGHT_WRIST,
        windowDeadlineEpochSec: Long = System.currentTimeMillis() / 1000L + 30L * 60L,
        onTriggered: suspend (String) -> Unit
    ) {
        val myGen = monitorGen.incrementAndGet()
        monitorJob?.cancel()
        _status.value = LiveAlarmStatus(AlarmState.MONITORING_LIGHT_SLEEP)
        acquireWakeLock(WINDOW_WAKE_LOCK_TIMEOUT_MS)

        val classifier = WakeWindowClassifier(
            baseline = baseline,
            wearProfile = wearSite.profile(),
            sensitivity = sensitivity,
            windowDeadlineEpochSec = windowDeadlineEpochSec
        )
        val classifierLock = Any()

        monitorJob = scope.launch {
            var imuJob: Job? = null
            try {
                whoopClient.setRealtimeHrDemand("alarm", true)
                whoopClient.setRealtimeImuDemand("alarm", true)

                imuJob = launch {
                    whoopClient.liveImuEvents.collect { imu ->
                        if (!isActive || _status.value.state != AlarmState.MONITORING_LIGHT_SLEEP) return@collect
                        val sec = imu.tsEpoch.takeIf { it > 1_600_000_000L } ?: (System.currentTimeMillis() / 1000L)
                        synchronized(classifierLock) {
                            classifier.onImuSample(sec, imu.dynamicMotionG)
                        }
                    }
                }

                whoopClient.liveHrEvents.collect { sample ->
                    if (!isActive || _status.value.state != AlarmState.MONITORING_LIGHT_SLEEP) return@collect
                    val sec = sample.tsEpoch.takeIf { it > 1_600_000_000L } ?: (System.currentTimeMillis() / 1000L)
                    if (sample.wearing != false && sample.hrBpm in 30..200) {
                        _status.value = _status.value.copy(liveHr = sample.hrBpm)
                    }
                    val decision = synchronized(classifierLock) {
                        classifier.onHrSample(
                            epochSec = sec,
                            hrBpm = sample.hrBpm,
                            rrMs = sample.rrMs,
                            wearing = sample.wearing
                        )
                    }
                    if (decision.shouldTrigger) {
                        val timeStr = LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm"))
                        val stageNote = decision.reasonRu ?: "Лёгкая фаза"
                        val reason = "Сработал в $timeStr · $stageNote"
                        triggerAlarm(config, reason)
                        onTriggered(reason)
                        monitorJob?.cancel()
                    }
                }
            } finally {
                imuJob?.cancel()
                whoopClient.setRealtimeHrDemand("alarm", false)
                whoopClient.setRealtimeImuDemand("alarm", false)
                if (monitorGen.get() == myGen && _status.value.state != AlarmState.RINGING) {
                    releaseWakeLock()
                }
            }
        }
    }

    fun triggerHardDeadline(config: SmartAlarmEntity, onTriggered: suspend (String) -> Unit) {
        if (_status.value.state == AlarmState.RINGING) return
        monitorGen.incrementAndGet()
        val timeStr = LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm"))
        val reason = "Сработал в $timeStr · Конец окна"
        triggerAlarm(config, reason)
        monitorJob?.cancel()
        scope.launch { onTriggered(reason) }
    }

    private fun triggerAlarm(config: SmartAlarmEntity, reason: String) {
        lastArmedConfig = config
        ringJob?.cancel()
        // Cancel today's pending hard-deadline & WHOOP slot-1 backup alarm immediately so waking in Light
        // sleep never double-rings at the end of the wake window!
        SmartAlarmScheduler.cancel(context)
        _status.value = LiveAlarmStatus(AlarmState.RINGING, lastFiredReason = reason)
        acquireWakeLock(RING_WAKE_LOCK_TIMEOUT_MS)
        postAlarmNotification(reason)

        ringJob = scope.launch {
            runCatching { whoopClient.cancelOnBandAlarm(1) }
            // Listen for WHOOP double-tap dismissal
            val dismissWatcher = launch {
                whoopClient.strapEvents.collect { evt ->
                    if (evt.hapticsDismissedByUser || evt.doubleTap) {
                        dismiss()
                    }
                }
            }

            // Fire WHOOP 5.0 MG Maverick vibration (finite loop <= 6, never 7/infinite)
            val whoopState = whoopClient.status.value.state
            val whoopConnected = whoopState == WhoopBleClient.ConnectionState.CONNECTED ||
                whoopState == WhoopBleClient.ConnectionState.SYNCING
            if (config.useWhoopHaptics && whoopConnected) {
                runCatching { whoopClient.buzzMaverick(loopCount = 5) }
                delay(config.backupDelaySec * 1000L)
            }

            // Gentle phone backup sound + vibration if still ringing
            if (isActive && _status.value.state == AlarmState.RINGING && config.usePhoneBackupSound) {
                startPhoneBackupAlert()
            }
            dismissWatcher.join()
        }
    }

    fun dismiss() {
        val dismissedUnifiedId = activeUnifiedAlarm?.id
        val hadWatchCallAlert = watchCallAlertActive
        watchCallAlertActive = false
        activeUnifiedAlarm = null

        monitorGen.incrementAndGet()
        monitorJob?.cancel()
        ringJob?.cancel()
        stopPhoneBackupAlert()
        cancelAlarmNotification()
        releaseWakeLock()
        SmartAlarmScheduler.cancel(context)
        val cfg = lastArmedConfig
        val reArmHook = onDismissedReArm
        scope.launch {
            if (hadWatchCallAlert) {
                runCatching {
                    xiaomiClient?.dismissNotification(WATCH_ALARM_CALL_ID, WATCH_ALARM_CALL_PKG, WATCH_ALARM_CALL_KEY)
                }
            }
            runCatching { whoopClient.stopHaptics() }
            runCatching { whoopClient.cancelOnBandAlarm(1) }
            whoopClient.setRealtimeHrDemand("alarm", false)
            whoopClient.setRealtimeImuDemand("alarm", false)
            if (reArmHook != null) {
                runCatching { reArmHook.invoke(dismissedUnifiedId) }
            } else if (cfg != null && cfg.enabled) {
                arm(cfg, skipActiveWindow = true)
            }
        }
        _status.value = _status.value.copy(
            state = if (reArmHook != null || cfg?.enabled == true) AlarmState.ARMED else AlarmState.IDLE,
            activeAlarmId = null
        )
    }

    private fun acquireWakeLock(timeoutMs: Long) = synchronized(wakeLockMutex) {
        runCatching {
            val wl = wakeLock ?: (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)
                ?.apply { setReferenceCounted(false) }
                ?.also { wakeLock = it }
            if (wl != null) {
                if (wl.isHeld) {
                    runCatching { wl.release() }
                }
                wl.acquire(timeoutMs)
            }
        }
    }

    private fun releaseWakeLock() = synchronized(wakeLockMutex) {
        runCatching {
            wakeLock?.let { wl ->
                if (wl.isHeld) wl.release()
            }
        }
    }

    private fun postAlarmNotification(reason: String) {
        runCatching {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return@runCatching
            if (nm.getNotificationChannel(CHANNEL_ALARM) == null) {
                val ch = NotificationChannel(
                    CHANNEL_ALARM,
                    "Умный будильник",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Срабатывание умного будильника ТАКТ"
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                    setBypassDnd(true)
                    setSound(null, null)
                    enableVibration(false)
                }
                nm.createNotificationChannel(ch)
            }
            val openMainIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val openMainPi = PendingIntent.getActivity(
                context,
                REQ_OPEN_ALARM,
                openMainIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val dismissIntent = Intent(context, SmartAlarmReceiver::class.java).apply {
                action = SmartAlarmReceiver.ACTION_DISMISS_ALARM
            }
            val dismissPi = PendingIntent.getBroadcast(
                context,
                REQ_DISMISS_ALARM,
                dismissIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notif = NotificationCompat.Builder(context, CHANNEL_ALARM)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle("Умный будильник ТАКТ")
                .setContentText(reason)
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setOngoing(true)
                .setAutoCancel(false)
                .setContentIntent(openMainPi)
                .setFullScreenIntent(openMainPi, true)
                .addAction(0, "Выключить", dismissPi)
                .build()
            nm.notify(ALARM_NOTIF_ID, notif)
        }
    }

    private fun cancelAlarmNotification() {
        runCatching {
            context.getSystemService(NotificationManager::class.java)?.cancel(ALARM_NOTIF_ID)
        }
    }

    private fun startPhoneBackupAlert() = synchronized(ringtoneLock) {
        if (_status.value.state != AlarmState.RINGING) return@synchronized
        try {
            activeRingtone?.stop()
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            val rt = RingtoneManager.getRingtone(context, uri)
            rt.audioAttributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                rt.isLooping = true
            }
            rt.play()
            activeRingtone = rt

            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            vibrator.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 400, 600), 0))
        } catch (_: Exception) {}
    }

    private fun stopPhoneBackupAlert() = synchronized(ringtoneLock) {
        try { activeRingtone?.stop() } catch (_: Exception) {}
        activeRingtone = null
        try {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            vibrator.cancel()
        } catch (_: Exception) {}
    }
}
