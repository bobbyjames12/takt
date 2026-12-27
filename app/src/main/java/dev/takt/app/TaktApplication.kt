package dev.takt.app

import android.app.Application
import dev.takt.app.ai.AiClient
import dev.takt.app.ai.JournalAiService
import dev.takt.app.alarm.SmartAlarmEngine
import dev.takt.app.data.SecureStore
import dev.takt.app.data.TaktRepository
import dev.takt.app.data.db.TaktDatabase
import android.bluetooth.BluetoothManager
import android.content.Context
import android.media.AudioManager
import dev.takt.app.protocol.omron.OmronBpGattClient
import dev.takt.app.protocol.omron.OmronBpProtocol
import dev.takt.app.protocol.omron.OmronBpScanner
import dev.takt.app.protocol.whoop.WhoopBleClient
import dev.takt.app.protocol.xiaomi.XiaomiScaleS400GattClient
import dev.takt.app.protocol.xiaomi.XiaomiScaleS400Scanner
import dev.takt.app.protocol.xiaomi.XiaomiWatchClient
import dev.takt.app.protocol.xiaomi.XiaomiWeatherFetcher
import dev.takt.app.protocol.xiaomi.XiaomiWireProto
import dev.takt.app.service.WearableDiscoveryManager
import dev.takt.app.service.watch.TaktFindPhoneController
import dev.takt.app.service.watch.TaktNotificationListenerService
import dev.takt.app.service.watch.TaktPhoneDataSync
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

class TaktApplication : Application() {

    val appScope: CoroutineScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, throwable ->
            android.util.Log.e("TaktApp", "Uncaught background coroutine error", throwable)
        }
    )

    @Volatile
    private var latestKnownWeightKg: Float = 75f

    lateinit var database: TaktDatabase
        private set
    lateinit var secureStore: SecureStore
        private set
    lateinit var aiClient: AiClient
        private set
    lateinit var journalAiService: JournalAiService
        private set
    lateinit var repository: TaktRepository
        private set
    lateinit var whoopClient: WhoopBleClient
        private set
    lateinit var xiaomiClient: XiaomiWatchClient
        private set
    lateinit var weatherFetcher: XiaomiWeatherFetcher
        private set
    lateinit var findPhoneController: TaktFindPhoneController
        private set
    lateinit var phoneDataSync: TaktPhoneDataSync
        private set
    lateinit var smartAlarmEngine: SmartAlarmEngine
        private set
    lateinit var discoveryManager: WearableDiscoveryManager
        private set
    lateinit var scaleScanner: XiaomiScaleS400Scanner
        private set
    lateinit var scaleGattClient: XiaomiScaleS400GattClient
        private set
    lateinit var omronClient: OmronBpGattClient
        private set
    lateinit var omronScanner: OmronBpScanner
        private set

    override fun onCreate() {
        super.onCreate()
        database = TaktDatabase.getInstance(this)
        secureStore = SecureStore(this)
        latestKnownWeightKg = secureStore.getAlgorithmParams().weightKg.toFloat()
        aiClient = AiClient()
        journalAiService = JournalAiService(aiClient)
        repository = TaktRepository(database.dao(), secureStore, journalAiService)

        whoopClient = WhoopBleClient(
            context = this,
            onHistoryBatch = { samples -> repository.ingestWhoopHistoryBatch(samples) },
            onHistoryComplete = { repository.recomputeTodayFromWhoopRaw() }
        )

        weatherFetcher = XiaomiWeatherFetcher(this, secureStore)
        findPhoneController = TaktFindPhoneController(this)
        phoneDataSync = TaktPhoneDataSync(this)

        xiaomiClient = XiaomiWatchClient(
            context = this,
            rawArchiveDir = File(filesDir, "xiaomi_raw_bin"),
            onWorkoutBundleReady = { bundle -> repository.ingestRedmiWorkout(bundle, recomputeAfter = false) },
            onWorkoutBatchComplete = { count -> if (count > 0) repository.recomputeTodayFromWhoopRaw() },
            weatherProvider = { force -> weatherFetcher.fetchWeather(forceRefresh = force) }
        )
        xiaomiClient.callbacks = object : XiaomiWatchClient.WatchBridgeCallbacks {
            override fun onFindPhone(start: Boolean) {
                if (start) findPhoneController.startRinging() else findPhoneController.stopRinging()
            }
            override fun onMusicRequested() {
                TaktNotificationListenerService.instance?.pushCurrentMedia()
            }
            override fun onMediaButton(key: Int, volume: Int?) {
                TaktNotificationListenerService.instance?.handleMediaButton(key, volume)
            }
            override fun onDismissNotification(id: Int, pkg: String, key: String) {
                if (smartAlarmEngine.isWatchCallAlertRinging) {
                    smartAlarmEngine.dismiss()
                    return
                }
                TaktNotificationListenerService.instance?.dismissFromWatch(id, key)
            }
            override fun onCallReject() {
                if (smartAlarmEngine.isWatchCallAlertRinging) {
                    smartAlarmEngine.dismiss()
                    return
                }
                TaktNotificationListenerService.instance?.rejectIncomingCall()
            }
            override fun onCallIgnore() {
                if (smartAlarmEngine.isWatchCallAlertRinging) {
                    smartAlarmEngine.dismiss()
                    return
                }
                TaktNotificationListenerService.instance?.silenceIncomingCall()
            }
            override fun onLookupContact(phoneNumber: String): String? =
                phoneDataSync.lookupContactName(phoneNumber)
            override fun onSilentModeFromWatch(silent: Boolean) {
                if (secureStore.watchSilentSyncEnabled) {
                    TaktNotificationListenerService.instance?.applyPhoneSilentMode(silent)
                }
            }
            override fun onStartWorkoutGps(
                onFix: (tsSec: Long, lat: Double, lon: Double, alt: Double, speed: Float, bearing: Float) -> Unit
            ): Boolean = phoneDataSync.startWorkoutGps { loc ->
                onFix(
                    loc.time / 1000L,
                    loc.latitude,
                    loc.longitude,
                    loc.altitude,
                    loc.speed,
                    loc.bearing
                )
            }
            override fun onStopWorkoutGps() = phoneDataSync.stopWorkoutGps()
            override suspend fun getCalendarEvents() =
                repository.buildMergedWatchCalendarEvents(phoneDataSync.readUpcomingCalendarEvents())
            override suspend fun onWatchAlarmsReceived(alarms: List<XiaomiWireProto.WatchAlarm>) {
                repository.reconcileWatchAlarms(alarms, xiaomiClient, smartAlarmEngine)
            }
            override suspend fun onWatchRemindersReceived(reminders: List<XiaomiWireProto.WatchReminder>) {
                repository.reconcileWatchReminders(reminders, xiaomiClient)
            }
            override fun getFavoriteContacts() = phoneDataSync.readFavoriteContacts()
            override fun getCameraRemoteEnabled() = secureStore.watchCameraRemoteEnabled
            override fun getScreenOnOnNotif() = secureStore.watchScreenOnOnNotif
            override fun getDndSyncEnabled() = secureStore.watchDndSyncEnabled
            override fun getCalendarSyncEnabled() = secureStore.watchCalendarSyncEnabled
            override fun getContactsSyncEnabled() = secureStore.watchContactsSyncEnabled
            override fun getGpsAssistEnabled() = secureStore.watchGpsAssistEnabled
            override fun getUserHeightCm() = secureStore.userHeightCm
            override fun getUserWeightKg() = latestKnownWeightKg
            override fun getUserMaxHr() = secureStore.getResolvedEffectiveMaxHrBpm()
            override fun getStepGoal() = secureStore.watchStepGoal
            override fun getCalorieGoal() = secureStore.watchCalorieGoal
            override fun getStandingGoal() = secureStore.watchStandingGoal
            override fun isPhoneSilentMode(): Boolean {
                val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
                return am.ringerMode != AudioManager.RINGER_MODE_NORMAL
            }
        }

        smartAlarmEngine = SmartAlarmEngine(this, whoopClient, xiaomiClient).apply {
            onEarlyWakeSuppressWatch = { alarmId, deadlineMs ->
                repository.handleUnifiedAlarmEarlyWake(alarmId, deadlineMs, xiaomiClient, this)
            }
            onDismissedReArm = { dismissedId ->
                repository.handleUnifiedAlarmDismissed(dismissedId, xiaomiClient, this)
            }
        }
        discoveryManager = WearableDiscoveryManager(this)
        scaleGattClient = XiaomiScaleS400GattClient(
            context = this,
            onRtcOffsetMeasured = { off -> secureStore.scaleRtcOffsetSec = off }
        ) { records ->
            repository.ingestScaleS400OfflineRecords(records)
        }
        scaleScanner = XiaomiScaleS400Scanner(
            context = this,
            onScalePacket = { mac, pkt -> repository.ingestScaleS400Packet(mac, pkt) },
            onScaleWakeBeacon = { mac, urgent, fcByte ->
                val tok = secureStore.scaleLoginTokenHex
                if (tok.length == 24) {
                    val bm = getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
                    bm?.adapter?.let { adapter ->
                        scaleGattClient.triggerSyncIfReady(
                            adapter = adapter,
                            macAddress = mac,
                            loginTokenHex = tok,
                            urgentWake = urgent,
                            onSyncSucceeded = {
                                if (fcByte >= 0) secureStore.scaleLastFrameCounter = fcByte
                            }
                        )
                    }
                }
            },
            getLastFrameCounter = { secureStore.scaleLastFrameCounter },
            setLastFrameCounter = { fc -> secureStore.scaleLastFrameCounter = fc }
        )

        omronClient = OmronBpGattClient(
            context = this,
            getLastSlot = { slot -> secureStore.getOmronLastSlot(slot) },
            setLastSlot = { slot, idx -> secureStore.setOmronLastSlot(slot, idx) }
        ) { records, modelLabel ->
            repository.ingestOmronRecords(records, modelLabel)
        }
        omronScanner = OmronBpScanner(
            context = this,
            onOmronBeaconSeen = { mac, _, urgent ->
                val bm = getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
                bm?.adapter?.let { adapter ->
                    omronClient.triggerSyncIfReady(
                        adapter = adapter,
                        macAddress = mac,
                        unlockKeyHex = secureStore.omronUnlockKeyHex,
                        userSlotFilter = secureStore.omronUserSlot,
                        urgent = urgent,
                        force = false
                    )
                }
            }
        )

        appScope.launch {
            repository.latestBodyMeasurement.collect { body ->
                if (body != null && !body.isDemo && body.weightKg in 30.0..220.0) {
                    latestKnownWeightKg = body.weightKg.toFloat()
                }
            }
        }

        appScope.launch {
            // Run daily SQLite snapshot off the Main Thread so cold broadcast wakes never hit 10s ANR
            TaktDatabase.backupDatabaseFilesIfNeeded(this@TaktApplication)
            repository.ensureSeeded()
            runCatching {
                repository.restoreSuppressedWatchAlarms(xiaomiClient, smartAlarmEngine)
                smartAlarmEngine.armUnified(repository.getAllUnifiedAlarmsRaw())
            }
            if (!secureStore.whoopBundledImportV5Done) {
                runCatching {
                    assets.open("local_whoop_export.zip").use { stream ->
                        val res = repository.importWhoopExportZip(stream)
                        val calBit = res.calibratedStrain?.let { " cal=(C=${it.capacityC},p=${it.concavityP},k=${it.intensityK},mae=${it.fitMae})" }.orEmpty()
                        android.util.Log.i(
                            "TaktWhoopImport",
                            "Bundled WHOOP V5 import+calibration OK: days=${res.daysImported} workouts=${res.workoutsImported} journal=${res.journalEntriesImported} maxHr=${res.observedMaxHr}$calBit"
                        )
                        secureStore.whoopBundledImportV1Done = true
                        secureStore.whoopBundledImportV2Done = true
                        secureStore.whoopBundledImportV3Done = true
                        secureStore.whoopBundledImportV4Done = true
                        secureStore.whoopBundledImportV5Done = true
                    }
                }.onFailure { err ->
                    android.util.Log.w("TaktWhoopImport", "Bundled WHOOP V5 asset skipped: ${err.message}")
                    repository.recomputeTodayFromWhoopRaw(forceFullWindow = true)
                }
            } else {
                repository.recomputeTodayFromWhoopRaw()
            }
        }
    }
}
