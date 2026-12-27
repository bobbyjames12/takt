package dev.takt.app.service.watch

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dev.takt.app.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Handles watch-initiated "Find My Phone" alerts (type=2 sub=17) using USAGE_ALARM so it rings
 * even when the phone is on silent, with a 30s safety timeout and one-tap stop notification.
 */
class TaktFindPhoneController(private val context: Context) {
    companion object {
        private const val CHANNEL_ID = "takt_find_phone"
        private const val NOTIF_ID = 2002
        private const val ACTION_STOP = "dev.takt.app.action.STOP_FIND_PHONE"
        private const val AUTO_STOP_MS = 30_000L
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var ringtone: Ringtone? = null
    private var timeoutJob: Job? = null
    private var receiverRegistered = false

    private val stopReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            if (intent.action == ACTION_STOP) stopRinging()
        }
    }

    fun startRinging() {
        scope.launch {
            ensureChannelAndReceiver()
            stopInternal(clearNotif = false)

            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            val rt = runCatching { RingtoneManager.getRingtone(context, uri) }.getOrNull()
            if (rt != null) {
                rt.audioAttributes = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    rt.isLooping = true
                }
                runCatching { rt.play() }
                ringtone = rt
            }

            getVibrator()?.let { vib ->
                val pattern = longArrayOf(0, 500, 300, 500, 300)
                runCatching { vib.vibrate(VibrationEffect.createWaveform(pattern, 0)) }
            }

            postStopNotification()
            timeoutJob = scope.launch {
                delay(AUTO_STOP_MS)
                stopRinging()
            }
        }
    }

    fun stopRinging() {
        scope.launch { stopInternal(clearNotif = true) }
    }

    private fun stopInternal(clearNotif: Boolean) {
        timeoutJob?.cancel()
        timeoutJob = null
        runCatching { ringtone?.stop() }
        ringtone = null
        runCatching { getVibrator()?.cancel() }
        if (clearNotif) {
            val nm = context.getSystemService(NotificationManager::class.java)
            nm?.cancel(NOTIF_ID)
        }
    }

    private fun getVibrator(): Vibrator? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }

    private fun postStopNotification() {
        val stopIntent = Intent(ACTION_STOP).setPackage(context.packageName)
        val pi = PendingIntent.getBroadcast(
            context,
            0,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("Поиск телефона с Redmi Watch")
            .setContentText("Нажмите, чтобы остановить сигнал")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setOngoing(true)
            .setContentIntent(pi)
            .addAction(0, "Остановить", pi)
            .build()
        context.getSystemService(NotificationManager::class.java)?.notify(NOTIF_ID, notif)
    }

    private fun ensureChannelAndReceiver() {
        val nm = context.getSystemService(NotificationManager::class.java)
        if (nm?.getNotificationChannel(CHANNEL_ID) == null) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Поиск телефона",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Звуковой сигнал при поиске телефона с часов Redmi Watch 6 Lite"
                setSound(null, null)
            }
            nm?.createNotificationChannel(ch)
        }
        if (!receiverRegistered) {
            ContextCompat.registerReceiver(
                context,
                stopReceiver,
                IntentFilter(ACTION_STOP),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            receiverRegistered = true
        }
    }
}
