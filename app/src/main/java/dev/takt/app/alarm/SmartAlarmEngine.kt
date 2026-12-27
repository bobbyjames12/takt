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
import dev.takt.app.protocol.whoop.WhoopBleClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicLong

/**
 * Light-Sleep Smart Alarm Engine powered by live WHOOP 5.0 MG HR/RR stream.
 *
 * Wake flow:
 *  1. When armed, also sets WHOOP 5.0 MG on-band slot-1 alarm at window end (hardware fail-safe).
 *  2. At wake-window start, enables WHOOP 0x28 realtime HR/RR stream under a bounded WakeLock.
 *  3. Continuously evaluates sliding 180-second physiological window via [WakeWindowClassifier].
 *  4. The moment Light sleep is detected (or hard deadline arrives):
 *     - Acquires/refreshes bounded WakeLock & posts high-priority full-screen lock-screen alarm notification
 *     - Fires progressive WHOOP 5.0 MG Maverick haptic vibration (`cmdBuzzGen5Maverick`)
 *     - Listens for WHOOP double-tap (`hapticsDismissedByUser`) to dismiss silently
 *     - After [backupDelaySec] if not dismissed (or if WHOOP disconnected), starts gentle phone alarm backup
 */
class SmartAlarmEngine(
    private val context: Context,
    private val whoopClient: WhoopBleClient
) {
    companion object {
        const val CHANNEL_ALARM = "takt_alarm_channel"
        private const val ALARM_NOTIF_ID = 1002
        private const val REQ_OPEN_ALARM = 4103
        private const val REQ_DISMISS_ALARM = 4104
        private const val WAKE_LOCK_TAG = "takt:smart_alarm"
        private const val WINDOW_WAKE_LOCK_TIMEOUT_MS = 45 * 60_000L
        private const val RING_WAKE_LOCK_TIMEOUT_MS = 10 * 60_000L
    }

    enum class AlarmState { IDLE, ARMED, MONITORING_LIGHT_SLEEP, RINGING }

    data class LiveAlarmStatus(
        val state: AlarmState = AlarmState.IDLE,
        val lastFiredReason: String? = null,
        val liveHr: Int? = null
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _status = MutableStateFlow(LiveAlarmStatus())
    val status: StateFlow<LiveAlarmStatus> = _status.asStateFlow()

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

            // Fire bounded finite WHOOP 5.0 MG Maverick vibration bursts (never loopCount=7 / infinite,
            // so the strap always stops on its own if BLE disconnects and double-tap stays detectable!)
            if (config.useWhoopHaptics) {
                val backupWaitMs = (config.backupDelaySec.coerceAtLeast(1)) * 1000L
                val phaseEndMs = System.currentTimeMillis() + backupWaitMs
                val burstIntervalMs = 7_000L
                var sentAny = false
                while (isActive && _status.value.state == AlarmState.RINGING) {
                    val whoopState = whoopClient.status.value.state
                    val whoopConnected = whoopState == WhoopBleClient.ConnectionState.CONNECTED ||
                        whoopState == WhoopBleClient.ConnectionState.SYNCING
                    if (!whoopConnected) {
                        if (!sentAny) break
                    } else {
                        runCatching { whoopClient.buzzMaverick(loopCount = 3) }
                        sentAny = true
                    }
                    val remainingMs = phaseEndMs - System.currentTimeMillis()
                    if (remainingMs <= 0L) break
                    delay(minOf(burstIntervalMs, remainingMs))
                }
            }

            // Gentle phone backup sound + vibration if still ringing
            if (isActive && _status.value.state == AlarmState.RINGING && config.usePhoneBackupSound) {
                startPhoneBackupAlert()
            }
            dismissWatcher.join()
        }
    }

    fun dismiss() {
        monitorGen.incrementAndGet()
        monitorJob?.cancel()
        ringJob?.cancel()
        stopPhoneBackupAlert()
        cancelAlarmNotification()
        releaseWakeLock()
        SmartAlarmScheduler.cancel(context)
        val cfg = lastArmedConfig
        scope.launch {
            runCatching { whoopClient.stopHaptics() }
            runCatching { whoopClient.cancelOnBandAlarm(1) }
            whoopClient.setRealtimeHrDemand("alarm", false)
            whoopClient.setRealtimeImuDemand("alarm", false)
            if (cfg != null && cfg.enabled) {
                // Re-arm automatically for tomorrow's wake window!
                arm(cfg, skipActiveWindow = true)
            }
        }
        _status.value = _status.value.copy(
            state = if (cfg?.enabled == true) AlarmState.ARMED else AlarmState.IDLE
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
