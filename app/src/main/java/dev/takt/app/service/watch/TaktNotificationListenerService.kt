package dev.takt.app.service.watch

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import android.util.Log
import androidx.core.content.ContextCompat
import dev.takt.app.TaktApplication
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Native Android Notification, Call, Media, DND & Silent-Mode bridge for Redmi Watch 6 Lite.
 * Replaces Mi Fitness entirely using only Android system APIs (zero cloud / middleware).
 */
class TaktNotificationListenerService : NotificationListenerService() {
    companion object {
        private const val TAG = "TaktNotifBridge"
        private const val CALL_NOTIF_ID = 0
        private const val CALL_PKG = "phone"

        private val _isListenerBound = MutableStateFlow(false)
        val isListenerBound: StateFlow<Boolean> = _isListenerBound.asStateFlow()

        @Volatile
        var instance: TaktNotificationListenerService? = null
            private set

        fun isPermissionGranted(context: Context): Boolean {
            val flat = android.provider.Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners"
            ) ?: return false
            val target = ComponentName(context, TaktNotificationListenerService::class.java).flattenToString()
            return flat.contains(target) || flat.contains("${context.packageName}/")
        }
    }

    private var mediaSessionManager: MediaSessionManager? = null
    private var activeController: MediaController? = null
    private val keyById = LinkedHashMap<Int, String>()
    private var receiverRegistered = false

    private val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
        attachTopMediaController(controllers.orEmpty())
    }

    private val mediaCallback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) = pushCurrentMedia()
        override fun onMetadataChanged(metadata: MediaMetadata?) = pushCurrentMedia()
    }

    private val systemReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val app = application as? TaktApplication ?: return
            when (intent.action) {
                NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED -> {
                    if (!app.secureStore.watchDndSyncEnabled) return
                    val nm = getSystemService(NotificationManager::class.java) ?: return
                    val dndOn = nm.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL
                    app.xiaomiClient.setDnd(dndOn)
                }
                AudioManager.RINGER_MODE_CHANGED_ACTION -> {
                    if (!app.secureStore.watchSilentSyncEnabled) return
                    val am = getSystemService(AudioManager::class.java) ?: return
                    val silent = am.ringerMode != AudioManager.RINGER_MODE_NORMAL
                    app.xiaomiClient.setPhoneSilent(silent)
                }
                TelephonyManager.ACTION_PHONE_STATE_CHANGED -> {
                    if (!app.secureStore.watchCallsEnabled) return
                    val state = intent.getStringExtra(TelephonyManager.EXTRA_STATE) ?: return
                    @Suppress("DEPRECATION")
                    val number = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER).orEmpty()
                    if (state == TelephonyManager.EXTRA_STATE_RINGING) {
                        val caller = app.phoneDataSync.lookupContactName(number) ?: number.ifBlank { "Входящий вызов" }
                        val body = if (number.isNotBlank() && caller != number) number else "Телефон"
                        app.xiaomiClient.sendNotification(
                            id = CALL_NOTIF_ID,
                            pkg = CALL_PKG,
                            appName = "Телефон",
                            title = caller,
                            body = body,
                            key = "",
                            isCall = true,
                            timestampMs = System.currentTimeMillis()
                        )
                    } else if (state == TelephonyManager.EXTRA_STATE_IDLE || state == TelephonyManager.EXTRA_STATE_OFFHOOK) {
                        app.xiaomiClient.dismissNotification(CALL_NOTIF_ID, CALL_PKG, "")
                    }
                }
            }
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        _isListenerBound.value = true
        Log.i(TAG, "NotificationListener connected")
        setupMediaObserver()
        registerSystemReceiver()
    }

    override fun onListenerDisconnected() {
        teardownObservers()
        instance = null
        _isListenerBound.value = false
        Log.i(TAG, "NotificationListener disconnected")
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        teardownObservers()
        instance = null
        _isListenerBound.value = false
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        val app = application as? TaktApplication ?: return
        if (!app.secureStore.watchNotificationsEnabled) return
        if (sbn.packageName == packageName) return

        val n = sbn.notification ?: return
        val flags = n.flags
        if ((flags and Notification.FLAG_GROUP_SUMMARY) != 0) return
        if ((flags and Notification.FLAG_ONGOING_EVENT) != 0) return

        val extras = n.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString()
            ?: extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
            ?: ""
        val body = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
            ?: extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
            ?: ""
        if (title.isBlank() && body.isBlank()) return

        val appName = runCatching {
            val ai = packageManager.getApplicationInfo(sbn.packageName, 0)
            packageManager.getApplicationLabel(ai).toString()
        }.getOrDefault(sbn.packageName.substringAfterLast('.'))

        val notifId = sbn.key.hashCode() and 0x7FFFFFFF
        synchronized(keyById) {
            keyById[notifId] = sbn.key
            if (keyById.size > 128) {
                val firstKey = keyById.keys.firstOrNull()
                if (firstKey != null) keyById.remove(firstKey)
            }
        }

        app.xiaomiClient.sendNotification(
            id = notifId,
            pkg = sbn.packageName,
            appName = appName.take(40),
            title = title.take(120),
            body = body.take(400),
            key = sbn.key,
            isCall = false,
            timestampMs = sbn.postTime.takeIf { it > 0 } ?: System.currentTimeMillis()
        )
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        sbn ?: return
        val app = application as? TaktApplication ?: return
        if (sbn.packageName == packageName) return
        val notifId = sbn.key.hashCode() and 0x7FFFFFFF
        synchronized(keyById) { keyById.remove(notifId) }
        app.xiaomiClient.dismissNotification(notifId, sbn.packageName, sbn.key)
    }

    fun dismissFromWatch(id: Int, key: String) {
        val resolvedKey = key.ifBlank { synchronized(keyById) { keyById[id] }.orEmpty() }
        if (resolvedKey.isNotBlank()) {
            runCatching { cancelNotification(resolvedKey) }
        }
    }

    fun pushCurrentMedia() {
        val app = application as? TaktApplication ?: return
        if (!app.secureStore.watchMusicEnabled) return
        val ctrl = activeController
        val am = getSystemService(AudioManager::class.java)
        val volPct = if (am != null) {
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            (am.getStreamVolume(AudioManager.STREAM_MUSIC) * 100) / max
        } else 50

        if (ctrl == null) {
            app.xiaomiClient.sendMusicInfo(0, volPct, "", "", 0, 0)
            return
        }
        val ps = ctrl.playbackState?.state ?: PlaybackState.STATE_NONE
        val watchState = when (ps) {
            PlaybackState.STATE_PLAYING, PlaybackState.STATE_BUFFERING -> 1
            PlaybackState.STATE_PAUSED -> 2
            else -> 0
        }
        val meta = ctrl.metadata
        val track = meta?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty().take(100)
        val artist = meta?.getString(MediaMetadata.METADATA_KEY_ARTIST).orEmpty().take(80)
        val durSec = ((meta?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L) / 1000L).toInt().coerceAtLeast(0)
        val posSec = ((ctrl.playbackState?.position ?: 0L) / 1000L).toInt().coerceAtLeast(0)
        app.xiaomiClient.sendMusicInfo(watchState, volPct, track, artist, posSec, durSec)
    }

    fun handleMediaButton(key: Int, volume: Int?) {
        val app = application as? TaktApplication ?: return
        if (!app.secureStore.watchMusicEnabled) return
        val ctrl = activeController
        when (key) {
            0 -> ctrl?.transportControls?.play()
            1 -> ctrl?.transportControls?.pause()
            3 -> ctrl?.transportControls?.skipToPrevious()
            4 -> ctrl?.transportControls?.skipToNext()
            5 -> {
                val am = getSystemService(AudioManager::class.java) ?: return
                val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                val curPct = (cur * 100) / max
                val target = volume ?: curPct
                val dir = if (target >= curPct) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, 0)
                pushCurrentMedia()
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun rejectIncomingCall() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ANSWER_PHONE_CALLS) != PackageManager.PERMISSION_GRANTED) return
        val tm = getSystemService(TelecomManager::class.java) ?: return
        @Suppress("DEPRECATION")
        runCatching { tm.endCall() }
    }

    @SuppressLint("MissingPermission")
    fun silenceIncomingCall() {
        val tm = getSystemService(TelecomManager::class.java) ?: return
        runCatching { tm.silenceRinger() }
    }

    fun applyPhoneSilentMode(silent: Boolean) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (!nm.isNotificationPolicyAccessGranted) return
        val am = getSystemService(AudioManager::class.java) ?: return
        am.ringerMode = if (silent) AudioManager.RINGER_MODE_VIBRATE else AudioManager.RINGER_MODE_NORMAL
    }

    private fun setupMediaObserver() {
        runCatching {
            val msm = getSystemService(MediaSessionManager::class.java) ?: return
            mediaSessionManager = msm
            val cn = ComponentName(this, TaktNotificationListenerService::class.java)
            msm.addOnActiveSessionsChangedListener(sessionsListener, cn)
            attachTopMediaController(msm.getActiveSessions(cn))
        }.onFailure { Log.w(TAG, "MediaSession setup failed: ${it.message}") }
    }

    private fun attachTopMediaController(list: List<MediaController>) {
        activeController?.unregisterCallback(mediaCallback)
        activeController = list.firstOrNull {
            it.playbackState?.state == PlaybackState.STATE_PLAYING
        } ?: list.firstOrNull()
        activeController?.registerCallback(mediaCallback)
        pushCurrentMedia()
    }

    private fun registerSystemReceiver() {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED)
            addAction(AudioManager.RINGER_MODE_CHANGED_ACTION)
            addAction(TelephonyManager.ACTION_PHONE_STATE_CHANGED)
        }
        ContextCompat.registerReceiver(this, systemReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
        receiverRegistered = true
    }

    private fun teardownObservers() {
        runCatching { activeController?.unregisterCallback(mediaCallback) }
        activeController = null
        runCatching { mediaSessionManager?.removeOnActiveSessionsChangedListener(sessionsListener) }
        if (receiverRegistered) {
            runCatching { unregisterReceiver(systemReceiver) }
            receiverRegistered = false
        }
    }
}
