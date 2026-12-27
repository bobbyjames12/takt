package dev.takt.app.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dev.takt.app.MainActivity
import dev.takt.app.R
import dev.takt.app.TaktApplication
import dev.takt.app.alarm.SmartAlarmScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Rock-solid persistent Android `connectedDevice` ForegroundService.
 *
 * Guarantees zero-friction background reliability:
 *  - Maintains automatic background BLE link to WHOOP 5.0 MG (`autoConnect = true`)
 *  - Auto-connects & pulls workouts from Redmi Watch 6 Lite the moment it re-enters Bluetooth range
 *    (triggered by CompanionDeviceService presence, Bluetooth state changes, and periodic soft probes)
 *  - Hosts the Light-Sleep Smart Alarm wake-window monitor overnight without Doze interruptions
 */
class WearableSyncService : Service() {

    companion object {
        private const val TAG = "TaktSyncService"
        const val CHANNEL_SYNC = "takt_sync_channel"
        const val NOTIF_ID = 1001
        const val ACTION_START = "dev.takt.app.service.START"
        const val ACTION_DEVICE_APPEARED = "dev.takt.app.service.DEVICE_APPEARED"
        const val ACTION_SYNC_NOW = "dev.takt.app.service.SYNC_NOW"

        fun hasBluetoothConnectPermission(context: Context): Boolean {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.BLUETOOTH_CONNECT
                ) == PackageManager.PERMISSION_GRANTED
            } else {
                true
            }
        }

        /**
         * Safely start WearableSyncService as a `connectedDevice` ForegroundService without crashing
         * on Android 14/15 `SecurityException` (missing BLUETOOTH_CONNECT) or
         * `ForegroundServiceStartNotAllowedException` (background start restrictions).
         */
        fun safeStart(
            context: Context,
            action: String = ACTION_START,
            alarmId: Long = -1L,
            deadlineEpochSec: Long = -1L
        ): Boolean {
            if (!hasBluetoothConnectPermission(context)) {
                Log.w(TAG, "Skip starting WearableSyncService ($action): BLUETOOTH_CONNECT not granted")
                return false
            }
            return try {
                val intent = Intent(context, WearableSyncService::class.java).setAction(action).apply {
                    if (alarmId > 0L) putExtra(SmartAlarmScheduler.EXTRA_ALARM_ID, alarmId)
                    if (deadlineEpochSec > 0L) putExtra(SmartAlarmScheduler.EXTRA_DEADLINE_EPOCH_SEC, deadlineEpochSec)
                }
                ContextCompat.startForegroundService(context, intent)
                true
            } catch (e: Exception) {
                Log.w(TAG, "Unable to start WearableSyncService ($action): ${e.javaClass.simpleName}: ${e.message}")
                false
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val connectMutex = Mutex()
    private var watchdogJob: Job? = null
    private var btReceiverRegistered: Boolean = false
    @Volatile
    private var initialized: Boolean = false

    private val btStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == BluetoothAdapter.ACTION_STATE_CHANGED) {
                when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                    BluetoothAdapter.STATE_ON -> {
                        scheduleEnsureConnections(forceScaleRefresh = true)
                    }
                    BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> {
                        scope.launch {
                            connectMutex.withLock {
                                val app = application as TaktApplication
                                Log.i(TAG, "Bluetooth turned off — resetting active wearable links cleanly")
                                runCatching { app.whoopClient.disconnect() }
                                runCatching { app.omronClient.stopBackgroundWatcher() }
                                runCatching { app.xiaomiClient.disconnect() }
                                runCatching { app.scaleScanner.stopLiveCallbacksOnly() }
                                runCatching { app.omronScanner.stopActiveSessionListening() }
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        if (!hasBluetoothConnectPermission(this)) {
            Log.w(TAG, "Stopping WearableSyncService in onCreate: BLUETOOTH_CONNECT missing")
            stopSelf()
            return
        }
        createChannel()
        val notif = buildNotification("Автосинхронизация WHOOP, Redmi Watch, S400 и Omron M7")
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(NOTIF_ID, notif)
            }
        } catch (e: Exception) {
            Log.w(TAG, "startForeground failed in onCreate: ${e.javaClass.simpleName}: ${e.message}")
            stopSelf()
            return
        }
        ContextCompat.registerReceiver(
            this,
            btStateReceiver,
            IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
            ContextCompat.RECEIVER_EXPORTED
        )
        btReceiverRegistered = true
        initialized = true
        startWatchdog()
        // Re-arm unified Smart Alarms automatically on boot / app upgrade / service restart
        scope.launch {
            runCatching {
                val app = application as TaktApplication
                app.repository.restoreSuppressedWatchAlarms(app.xiaomiClient, app.smartAlarmEngine)
                app.smartAlarmEngine.armUnified(app.repository.getAllUnifiedAlarmsRaw())
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!initialized) return START_NOT_STICKY
        val app = application as TaktApplication
        val alarmId = intent?.getLongExtra(SmartAlarmScheduler.EXTRA_ALARM_ID, -1L) ?: -1L
        val deadlineExtraSec = intent?.getLongExtra(SmartAlarmScheduler.EXTRA_DEADLINE_EPOCH_SEC, -1L) ?: -1L
        when (intent?.action) {
            SmartAlarmScheduler.ACTION_WINDOW_START -> {
                scope.launch {
                    val alarm = app.repository.resolveActiveUnifiedAlarm(alarmId) ?: return@launch
                    if (!alarm.enabled || alarm.pendingDelete || !alarm.smartEnabled) return@launch
                    val params = app.secureStore.getAlgorithmParams()
                    val baseline = dev.takt.app.alarm.SmartAlarmBaselineResolver.resolve(app.database.dao(), app.secureStore)
                    val deadlineSec = deadlineExtraSec.takeIf { it > 0L }
                        ?: (System.currentTimeMillis() / 1000L + alarm.smartWindowMin.coerceIn(5, 60) * 60L)
                    app.smartAlarmEngine.startUnifiedWakeWindowMonitoring(
                        alarm = alarm,
                        baseline = baseline,
                        sensitivity = params.lightAlarmMotionSensitivity,
                        wearSite = params.wearSite,
                        windowDeadlineEpochSec = deadlineSec,
                        onTriggered = { reason -> app.repository.markUnifiedAlarmTriggered(alarm.id, reason) }
                    )
                }
            }
            SmartAlarmScheduler.ACTION_HARD_DEADLINE -> {
                scope.launch {
                    val alarm = app.repository.resolveActiveUnifiedAlarm(alarmId) ?: return@launch
                    if (!alarm.enabled || alarm.pendingDelete) return@launch
                    app.smartAlarmEngine.triggerUnifiedHardDeadline(alarm) { reason ->
                        app.repository.markUnifiedAlarmTriggered(alarm.id, reason)
                    }
                }
            }
            SmartAlarmScheduler.ACTION_RESTORE_WATCH_ALARM -> {
                scope.launch {
                    app.repository.restoreSuppressedWatchAlarms(app.xiaomiClient, app.smartAlarmEngine)
                }
            }
            ACTION_SYNC_NOW -> {
                scheduleEnsureConnections(immediateDirect = true)
            }
            ACTION_DEVICE_APPEARED, ACTION_START, null -> {
                scheduleEnsureConnections(immediateDirect = false)
            }
        }
        return START_STICKY
    }

    private fun startWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = scope.launch {
            while (isActive) {
                // Delay FIRST so cold-start onCreate() never races onStartCommand() on the first tick!
                delay(60_000L)
                connectMutex.withLock {
                    ensureConnectionsLocked(immediateDirect = false, forceScaleRefresh = false)
                }
                // Keep connection recovery every 60s, but only run idle WHOOP fallback poll every 60 min.
                // Real-time push catch-up still fires instantly via EVENT_STRAP_CONDITION (pagesBehind > 0) and ACTION_SYNC_NOW.
                val app = application as TaktApplication
                val ws = app.whoopClient.status.value
                val stale = ws.lastSyncEpochMs == null || (System.currentTimeMillis() - ws.lastSyncEpochMs) >= 60 * 60_000L
                val behind = (ws.pagesBehind ?: 0L) > 0L
                if (ws.state == dev.takt.app.protocol.whoop.WhoopBleClient.ConnectionState.CONNECTED && (stale || behind)) {
                    app.whoopClient.triggerHistorySync()
                }
            }
        }
    }

    private fun scheduleEnsureConnections(immediateDirect: Boolean = false, forceScaleRefresh: Boolean = false) {
        scope.launch {
            connectMutex.withLock {
                ensureConnectionsLocked(immediateDirect = immediateDirect, forceScaleRefresh = forceScaleRefresh)
            }
        }
    }

    private fun ensureConnectionsLocked(immediateDirect: Boolean = false, forceScaleRefresh: Boolean = false) {
        if (!hasBluetoothConnectPermission(this)) return
        val app = application as TaktApplication
        val btMgr = getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager ?: return
        val adapter = btMgr.adapter ?: return
        if (!adapter.isEnabled) return

        // Zero-click auto-bind if a WHOOP or Redmi Watch is already paired with Android OS!
        if (app.secureStore.whoopMac.isBlank()) {
            runCatching {
                adapter.bondedDevices.orEmpty()
                    .firstOrNull { it.name?.contains("WHOOP", ignoreCase = true) == true }
                    ?.let { dev ->
                        app.secureStore.whoopMac = dev.address
                        app.secureStore.whoopName = dev.name ?: "WHOOP 5.0 MG"
                    }
            }
        }
        if (app.secureStore.redmiMac.isBlank()) {
            runCatching {
                adapter.bondedDevices.orEmpty()
                    .firstOrNull { btDev ->
                        val n = btDev.name.orEmpty()
                        dev.takt.app.protocol.xiaomi.XiaomiUuids.isSupportedRedmiWatch(n) ||
                            n.contains("Redmi Watch", ignoreCase = true) ||
                            n.contains("Xiaomi Watch", ignoreCase = true)
                    }
                    ?.let { btDev ->
                        app.secureStore.redmiMac = btDev.address
                        app.secureStore.redmiName = btDev.name ?: "Redmi Watch 6 Lite"
                    }
            }
        }

        // Zero-click auto-bind if an Omron M7 Intelli IT is already bonded with Android OS
        if (app.secureStore.omronMac.isBlank()) {
            runCatching {
                adapter.bondedDevices.orEmpty()
                    .firstOrNull { dev.takt.app.protocol.omron.OmronBpProtocol.isLikelyOmronName(it.name.orEmpty()) }
                    ?.let { btDev ->
                        app.secureStore.omronMac = btDev.address
                        app.secureStore.omronName = btDev.name ?: "Omron M7 Intelli IT"
                    }
            }
        }

        val omronMac = app.secureStore.omronMac
        if (omronMac.isNotBlank()) {
            // Dual-layer zero-button 24/7 pickup for Omron M7 Intelli IT:
            //  1. Hardware Accept-List `autoConnect=true` GATT watcher (<300ms wake even with screen off!)
            //  2. OS PendingIntent scan fallback if Android ever killed the process
            app.omronScanner.startListening(adapter, omronMac, forceRefresh = forceScaleRefresh)
            if (app.secureStore.omronPaired) {
                app.omronClient.ensureBackgroundAutoConnect(
                    adapter = adapter,
                    macAddress = omronMac,
                    unlockKeyHex = app.secureStore.omronUnlockKeyHex,
                    userSlotFilter = app.secureStore.omronUserSlot
                )
            }
        }

        val whoopMac = app.secureStore.whoopMac
        val whoopState = app.whoopClient.status.value.state
        if (whoopMac.isNotBlank() &&
            (whoopState == dev.takt.app.protocol.whoop.WhoopBleClient.ConnectionState.DISCONNECTED ||
                whoopState == dev.takt.app.protocol.whoop.WhoopBleClient.ConnectionState.ERROR)
        ) {
            app.whoopClient.connect(adapter, whoopMac, autoConnect = !immediateDirect)
        } else if (immediateDirect && whoopState == dev.takt.app.protocol.whoop.WhoopBleClient.ConnectionState.CONNECTED) {
            scope.launch { app.whoopClient.triggerHistorySync() }
        }

        // Start zero-delay passive BLE broadcast listener + GATT auto-wake for Xiaomi Scale S400
        // (Do NOT force a 10s active GATT connect on sleeping S400 during generic ACTION_SYNC_NOW —
        //  S400 wakes automatically via PendingIntent/frameCounter or explicit user syncScaleGattNow().)
        val scaleKey = app.secureStore.scaleBindKeyHex
        val scaleTok = app.secureStore.scaleLoginTokenHex
        val scaleMac = app.secureStore.scaleMac
        if (scaleKey.length >= 32 || (scaleTok.length == 24 && scaleMac.isNotBlank())) {
            app.scaleScanner.startListening(
                adapter = adapter,
                macAddress = scaleMac,
                bindKeyHex = scaleKey,
                forceRefresh = forceScaleRefresh
            )
        }

        val redmiMac = app.secureStore.redmiMac
        val redmiKey = app.secureStore.redmiAuthKeyHex
        val redmiState = app.xiaomiClient.status.value.state
        if (redmiMac.isNotBlank() && redmiKey.length >= 32 &&
            (redmiState == dev.takt.app.protocol.xiaomi.XiaomiWatchClient.ConnectionState.DISCONNECTED ||
                redmiState == dev.takt.app.protocol.xiaomi.XiaomiWatchClient.ConnectionState.ERROR)
        ) {
            app.xiaomiClient.connectAndSync(
                adapter = adapter,
                macAddress = redmiMac,
                authKeyHex = redmiKey,
                preferBle = app.secureStore.redmiPreferBle,
                ackDeleteFromWatch = true
            )
        }
    }

    override fun onDestroy() {
        watchdogJob?.cancel()
        scope.cancel()
        if (btReceiverRegistered) {
            try { unregisterReceiver(btStateReceiver) } catch (_: Exception) {}
            btReceiverRegistered = false
        }
        // Keep OS-managed PendingIntent hardware scans armed across service restarts / app kill!
        val app = application as? TaktApplication
        app?.scaleScanner?.stopLiveCallbacksOnly()
        app?.omronScanner?.stopActiveSessionListening()
        // Keep hardware Accept-List (<300ms) Omron watcher alive across service restarts while Bluetooth is ON
        val btEnabled = runCatching {
            (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter?.isEnabled == true
        }.getOrDefault(false)
        if (!btEnabled) {
            app?.omronClient?.stopBackgroundWatcher()
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel(
            CHANNEL_SYNC,
            "Фоновая связь с датчиками",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Автоматическая синхронизация WHOOP 5 MG и Redmi Watch 6 Lite"
            setShowBadge(false)
        }
        nm.createNotificationChannel(ch)
    }

    private fun buildNotification(subtitle: String): Notification {
        val pi = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_SYNC)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("ТАКТ")
            .setContentText(subtitle)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(pi)
            .build()
    }
}
