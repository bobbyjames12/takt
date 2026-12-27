package dev.takt.app.protocol.whoop

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.util.Log
import dev.takt.app.protocol.whoop.WhoopFraming.BandProfile
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Rock-solid native Android BLE GATT client for WHOOP 5.0 MG (Gen5 `fd4b`).
 *
 * Key reliability guarantees:
 *  - Serialized GATT command queue (zero dropped Android GATT writes)
 *  - Auto-reconnect (`autoConnect = true`) with proper `gatt.close()` cleanup on dead links
 *  - Safe batch offload: persists v18 samples to DB BEFORE sending HISTORY_END ACK (`0x17`)
 *    and refuses to ACK any burst where `reassembler.lostFrames` incremented
 *  - Live 0x28 HR/RR stream & instant Maverick haptic trigger (`0x13`) for Light-sleep Smart Alarm
 */
@SuppressLint("MissingPermission")
class WhoopBleClient(
    private val context: Context,
    private val onHistoryBatch: suspend (List<WhoopDecoders.Gen5HistorySample>) -> Boolean,
    private val onHistoryComplete: suspend () -> Unit = {}
) {
    companion object {
        private const val TAG = "TaktWhoopBle"
    }

    enum class ConnectionState { DISCONNECTED, CONNECTING, HANDSHAKING, SYNCING, CONNECTED, ERROR }

    data class Status(
        val state: ConnectionState = ConnectionState.DISCONNECTED,
        val model: String = "WHOOP 5.0 MG",
        val macAddress: String? = null,
        val serial: String? = null,
        val firmware: String? = null,
        val batteryPct: Int? = null,
        val charging: Boolean = false,
        val onWrist: Boolean = true,
        val pagesBehind: Long? = null,
        val syncedBatches: Int = 0,
        val syncedSamples: Long = 0L,
        val syncProgressPct: Int? = null,
        val lastSyncedRecordEpochSec: Long? = null,
        val lastSyncEpochMs: Long? = null,
        val errorMessage: String? = null
    )

    data class LiveHrSnapshot(
        val liveHr: Int? = null,
        val liveRrMs: Int? = null,
        val onWrist: Boolean? = null
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gattMutex = Mutex()
    private val ackMutex = Mutex()
    private val profile = BandProfile.GEN5
    private val gattProfile = profile.gatt()

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()

    private val _liveHrState = MutableStateFlow(LiveHrSnapshot())
    val liveHrState: StateFlow<LiveHrSnapshot> = _liveHrState.asStateFlow()

    private val _liveHrEvents = MutableSharedFlow<WhoopDecoders.RealtimeHr>(extraBufferCapacity = 64)
    val liveHrEvents: SharedFlow<WhoopDecoders.RealtimeHr> = _liveHrEvents.asSharedFlow()

    private val _liveImuEvents = MutableSharedFlow<WhoopDecoders.RealtimeImu>(extraBufferCapacity = 32)
    val liveImuEvents: SharedFlow<WhoopDecoders.RealtimeImu> = _liveImuEvents.asSharedFlow()

    private val _strapEvents = MutableSharedFlow<WhoopDecoders.EventInfo>(extraBufferCapacity = 32)
    val strapEvents: SharedFlow<WhoopDecoders.EventInfo> = _strapEvents.asSharedFlow()

    private val realtimeHrReasons = java.util.Collections.synchronizedSet(HashSet<String>())
    @Volatile
    private var realtimeHrEnabledOnBand: Boolean = false
    private val realtimeImuReasons = java.util.Collections.synchronizedSet(HashSet<String>())
    @Volatile
    private var realtimeImuEnabledOnBand: Boolean = false
    /** Desired on-band backup alarm state `(slotId to deadlineEpochMsOrNull)` reconciled on every BLE reconnect. */
    @Volatile
    private var desiredOnBandAlarm: Pair<Int, Long?>? = null

    @Volatile private var gatt: BluetoothGatt? = null
    @Volatile private var cmdToChar: BluetoothGattCharacteristic? = null
    private val txSeq = AtomicInteger(1)

    private val dataLock = Any()
    private val cmdReassembler = WhoopFraming.Reassembler(profile)
    private val eventReassembler = WhoopFraming.Reassembler(profile)
    private val dataReassembler = WhoopFraming.Reassembler(profile)

    @Volatile private var writeSignal: CompletableDeferred<Boolean>? = null
    @Volatile private var descriptorSignal: CompletableDeferred<Boolean>? = null
    @Volatile private var helloSignal: CompletableDeferred<WhoopDecoders.Gen5HelloInfo?>? = null

    private val currentBatch = mutableListOf<WhoopDecoders.Gen5HistorySample>()
    private var batchLostFramesBaseline = 0
    private var batchResyncsBaseline = 0
    private var burstHistFrames = 0
    private var syncStartEpochSec: Long? = null
    private var rangeNewestSec: Long? = null
    private var syncStartedWallMs: Long = 0L
    private var cmdSupportsNoResponse: Boolean = false
    private var loggedLiveHrOnce: Boolean = false
    @Volatile
    private var lastDataRxMs: Long = 0L
    private var sessionInitJob: Job? = null
    private var syncWatchdogJob: Job? = null
    private var syncWakeLock: PowerManager.WakeLock? = null

    private fun acquireSyncWakeLock() {
        runCatching {
            if (syncWakeLock == null) {
                val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
                syncWakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "takt:whoop_sync")?.apply {
                    setReferenceCounted(false)
                }
            }
            syncWakeLock?.acquire(120_000L)
        }
    }

    private fun releaseSyncWakeLock() {
        runCatching {
            if (syncWakeLock?.isHeld == true) syncWakeLock?.release()
        }
    }

    private fun resetReassemblersAndBatch() {
        synchronized(dataLock) {
            cmdReassembler.reset()
            eventReassembler.reset()
            dataReassembler.reset()
            currentBatch.clear()
            batchLostFramesBaseline = 0
            batchResyncsBaseline = 0
            burstHistFrames = 0
        }
    }

    fun connect(adapter: BluetoothAdapter, macAddress: String, autoConnect: Boolean = true) {
        val device = try {
            adapter.getRemoteDevice(macAddress)
        } catch (e: Exception) {
            _status.value = _status.value.copy(
                state = ConnectionState.ERROR,
                errorMessage = "Некорректный MAC-адрес WHOOP"
            )
            return
        }

        disconnect()
        _status.value = _status.value.copy(
            state = ConnectionState.CONNECTING,
            macAddress = macAddress,
            errorMessage = null
        )

        val connectSetupStarted = AtomicBoolean(false)
        val servicesDiscoveryStarted = AtomicBoolean(false)
        val sessionInitStarted = AtomicBoolean(false)

        val callback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                if (gatt !== g) {
                    if (newState == BluetoothProfile.STATE_DISCONNECTED) runCatching { g.close() }
                    return
                }
                Log.i(TAG, "onConnectionStateChange status=$status newState=$newState")
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    if (!connectSetupStarted.compareAndSet(false, true)) return
                    servicesDiscoveryStarted.set(false)
                    sessionInitStarted.set(false)
                    _status.value = _status.value.copy(state = ConnectionState.HANDSHAKING, errorMessage = null)
                    g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        runCatching {
                            g.setPreferredPhy(
                                BluetoothDevice.PHY_LE_2M_MASK,
                                BluetoothDevice.PHY_LE_2M_MASK,
                                BluetoothDevice.PHY_OPTION_NO_PREFERRED
                            )
                        }
                    }
                    if (!g.requestMtu(512)) {
                        if (servicesDiscoveryStarted.compareAndSet(false, true)) {
                            g.discoverServices()
                        }
                    }
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    Log.i(TAG, "WHOOP disconnected (status=$status)")
                    connectSetupStarted.set(false)
                    servicesDiscoveryStarted.set(false)
                    sessionInitStarted.set(false)
                    sessionInitJob?.cancel()
                    sessionInitJob = null
                    syncWatchdogJob?.cancel()
                    syncWatchdogJob = null
                    cmdToChar = null
                    releaseSyncWakeLock()
                    resetReassemblersAndBatch()
                    writeSignal?.complete(false)
                    descriptorSignal?.complete(false)
                    helloSignal?.complete(null)
                    realtimeHrEnabledOnBand = false
                    _liveHrState.value = LiveHrSnapshot()
                    val hadError = status != BluetoothGatt.GATT_SUCCESS && status != 19 && status != 8
                    _status.value = _status.value.copy(
                        state = ConnectionState.DISCONNECTED,
                        errorMessage = if (hadError) "Разрыв BLE (код $status), переподключение…" else null
                    )
                    if (!autoConnect || status == 133) {
                        runCatching { g.close() }
                        if (gatt === g) gatt = null
                    }
                }
            }

            override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
                if (gatt !== g) return
                Log.i(TAG, "onMtuChanged mtu=$mtu status=$status")
                if (servicesDiscoveryStarted.compareAndSet(false, true)) {
                    g.discoverServices()
                }
            }

            override fun onPhyUpdate(g: BluetoothGatt, txPhy: Int, rxPhy: Int, status: Int) {
                if (gatt !== g) return
                Log.i(TAG, "onPhyUpdate txPhy=$txPhy rxPhy=$rxPhy status=$status (2=2M_PHY)")
            }

            override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                if (gatt !== g) return
                Log.i(TAG, "onServicesDiscovered status=$status count=${g.services.size}")
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    _status.value = _status.value.copy(state = ConnectionState.ERROR, errorMessage = "Ошибка GATT services ($status)")
                    return
                }
                if (!sessionInitStarted.compareAndSet(false, true)) return
                sessionInitJob?.cancel()
                sessionInitJob = scope.launch { initializeSession(g) }
            }

            override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
                if (gatt !== g) return
                descriptorSignal?.complete(status == BluetoothGatt.GATT_SUCCESS)
            }

            override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
                if (gatt !== g) return
                writeSignal?.complete(status == BluetoothGatt.GATT_SUCCESS)
            }

            override fun onCharacteristicChanged(
                g: BluetoothGatt,
                c: BluetoothGattCharacteristic,
                value: ByteArray
            ) {
                if (gatt !== g) return
                dispatchNotify(c.uuid, value)
            }

            @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
            override fun onCharacteristicChanged(
                g: BluetoothGatt,
                c: BluetoothGattCharacteristic
            ) {
                if (gatt !== g) return
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                    val value = c.value ?: return
                    dispatchNotify(c.uuid, value)
                }
            }
        }

        gatt = device.connectGatt(context, autoConnect, callback, BluetoothDevice.TRANSPORT_LE)
    }

    private fun dispatchNotify(uuid: java.util.UUID, value: ByteArray) {
        when (uuid) {
            gattProfile.cmdFrom -> handleCmdFromBytes(value)
            gattProfile.events -> handleEventBytes(value)
            gattProfile.data -> handleDataBytes(value)
        }
    }

    fun disconnect() {
        sessionInitJob?.cancel()
        sessionInitJob = null
        syncWatchdogJob?.cancel()
        syncWatchdogJob = null
        releaseSyncWakeLock()
        val old = gatt
        gatt = null
        cmdToChar = null
        writeSignal?.complete(false)
        descriptorSignal?.complete(false)
        helloSignal?.complete(null)
        try { old?.disconnect() } catch (_: Exception) {}
        try { old?.close() } catch (_: Exception) {}
        resetReassemblersAndBatch()
        realtimeHrEnabledOnBand = false
        realtimeImuEnabledOnBand = false
        _liveHrState.value = LiveHrSnapshot()
        _status.value = _status.value.copy(state = ConnectionState.DISCONNECTED)
    }

    private suspend fun initializeSession(g: BluetoothGatt) {
        if (gatt !== g || _status.value.state != ConnectionState.HANDSHAKING) return
        val svc = g.getService(gattProfile.service) ?: run {
            _status.value = _status.value.copy(
                state = ConnectionState.ERROR,
                errorMessage = "GATT сервис WHOOP Gen5 (fd4b) не найден"
            )
            return
        }
        cmdToChar = svc.getCharacteristic(gattProfile.cmdTo)
        val cmdFrom = svc.getCharacteristic(gattProfile.cmdFrom)
        val events = svc.getCharacteristic(gattProfile.events)
        val data = svc.getCharacteristic(gattProfile.data)
        if (cmdToChar == null || cmdFrom == null || events == null || data == null) return
        val cmdProps = cmdToChar!!.properties
        cmdSupportsNoResponse = (cmdProps and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
        loggedLiveHrOnce = false
        Log.i(TAG, "cmdTo properties=0x${cmdProps.toString(16)} writeNoResp=$cmdSupportsNoResponse")

        // Subscribe sequentially (Android BLE drops parallel descriptor writes)
        enableNotify(g, cmdFrom)
        enableNotify(g, events)
        enableNotify(g, data)
        if (gatt !== g || cmdToChar == null || _status.value.state != ConnectionState.HANDSHAKING) return

        // Canonical Gen5 CLIENT_HELLO (handles PENDING=2 before final OK=1)
        txSeq.set(1)
        helloSignal = CompletableDeferred()
        writeFrame(WhoopCommands.gen5ClientHello(nextSeq()))
        val hello = withTimeoutOrNull(6_000) { helloSignal?.await() }
        if (gatt !== g || cmdToChar == null || _status.value.state != ConnectionState.HANDSHAKING) return
        if (hello != null) {
            val serialSafe = if (dev.takt.app.BuildConfig.DEBUG) hello.serial else "***"
            Log.i(TAG, "HELLO OK: model=${hello.modelLabel} fw=${hello.firmwareVersion} bat=${hello.batteryPct}% serial=$serialSafe ts=${hello.tsSeconds} wrist=${hello.wristOn}")
            _status.value = _status.value.copy(
                model = hello.modelLabel,
                serial = hello.serial.ifBlank { _status.value.serial },
                firmware = hello.firmwareVersion,
                batteryPct = hello.batteryPct?.toInt() ?: _status.value.batteryPct,
                charging = hello.charging,
                onWrist = hello.wristOn
            )
            // If RTC drifted > 120s or unset (1970), sync wall-clock RTC immediately
            val nowSec = System.currentTimeMillis() / 1000L
            if (hello.tsSeconds < 1_700_000_000L || kotlin.math.abs(nowSec - hello.tsSeconds) > 120) {
                Log.i(TAG, "Syncing WHOOP RTC clock to $nowSec (was ${hello.tsSeconds})")
                writeFrame(WhoopCommands.cmdSetClock(nextSeq(), System.currentTimeMillis(), profile))
                delay(120)
            }
        } else {
            Log.w(TAG, "HELLO timed out or failed — requesting battery & continuing to sync")
        }

        if (gatt !== g || cmdToChar == null || _status.value.state != ConnectionState.HANDSHAKING) return
        if (_status.value.batteryPct == null) {
            writeFrame(WhoopCommands.cmdGetBattery(nextSeq(), profile))
            delay(80)
        }

        // Restore demanded live HR & IMU streams + desired on-band backup alarm across BLE reconnects
        if (realtimeHrReasons.isNotEmpty()) {
            setRealtimeHrStream(true)
            delay(80)
        }
        if (realtimeImuReasons.isNotEmpty()) {
            setRealtimeImuStream(true)
            delay(80)
        }
        desiredOnBandAlarm?.let { (slotId, deadlineMs) ->
            if (deadlineMs != null && deadlineMs > System.currentTimeMillis()) {
                writeFrame(WhoopCommands.cmdSetAlarmGen5(nextSeq(), deadlineMs, slotId))
            } else {
                writeFrame(WhoopCommands.cmdDisableAlarmGen5(nextSeq(), slotId))
            }
            delay(80)
        }

        if (gatt !== g || cmdToChar == null || _status.value.state != ConnectionState.HANDSHAKING) return
        // Start automatic high-priority historical flash drain
        triggerHistorySync()
    }

    suspend fun triggerHistorySync() {
        val g = gatt ?: return
        if (cmdToChar == null) return
        val curState = _status.value.state
        if (curState != ConnectionState.HANDSHAKING && curState != ConnectionState.CONNECTED) return
        Log.i(TAG, "Starting high-priority WHOOP history sync")
        acquireSyncWakeLock()
        g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
        lastDataRxMs = System.currentTimeMillis()
        syncStartedWallMs = lastDataRxMs
        syncStartEpochSec = null
        _status.value = _status.value.copy(
            state = ConnectionState.SYNCING,
            syncedBatches = 0,
            syncedSamples = 0L,
            syncProgressPct = 0
        )
        synchronized(dataLock) {
            currentBatch.clear()
            batchLostFramesBaseline = dataReassembler.lostFrames
            batchResyncsBaseline = dataReassembler.resyncs
            burstHistFrames = 0
        }
        writeFrame(WhoopCommands.cmdGetDataRange(nextSeq(), profile))
        delay(80)
        if (gatt !== g || _status.value.state != ConnectionState.SYNCING) return
        writeFrame(WhoopCommands.cmdSendHistorical(nextSeq(), profile))

        // Stall watchdog: never stay wedged in SYNCING if link drops a metadata marker
        syncWatchdogJob?.cancel()
        syncWatchdogJob = scope.launch {
            while (isActive && gatt === g && _status.value.state == ConnectionState.SYNCING) {
                delay(4_000L)
                if (gatt !== g || _status.value.state != ConnectionState.SYNCING) break
                if (System.currentTimeMillis() - lastDataRxMs > 18_000L) {
                    Log.w(TAG, "WHOOP history sync idle for 18s — returning to CONNECTED state")
                    releaseSyncWakeLock()
                    g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_BALANCED)
                    val got = _status.value.syncedSamples
                    _status.value = _status.value.copy(state = ConnectionState.CONNECTED)
                    if (got > 0L) onHistoryComplete()
                    break
                }
            }
        }
    }

    /** Ref-counted / reason-flagged live 1Hz HR demand ("ui", "alarm", "workout") */
    fun setRealtimeHrDemand(reason: String, needed: Boolean) {
        if (needed) {
            realtimeHrReasons.add(reason)
        } else {
            realtimeHrReasons.remove(reason)
        }
        val want = realtimeHrReasons.isNotEmpty()
        val st = _status.value.state
        if ((st == ConnectionState.CONNECTED || st == ConnectionState.SYNCING) && want != realtimeHrEnabledOnBand) {
            scope.launch { setRealtimeHrStream(want) }
        }
    }

    /** Enable/disable live 1Hz HR + RR streaming (used on demand by UI & Light-sleep Smart Alarm window) */
    suspend fun setRealtimeHrStream(enable: Boolean) {
        writeFrame(WhoopCommands.cmdToggleRealtimeHr(nextSeq(), enable, profile))
        realtimeHrEnabledOnBand = enable
    }

    /** Ref-counted / reason-flagged live IMU demand (e.g. "alarm") restored automatically across BLE reconnects */
    fun setRealtimeImuDemand(reason: String, needed: Boolean) {
        if (needed) {
            realtimeImuReasons.add(reason)
        } else {
            realtimeImuReasons.remove(reason)
        }
        val want = realtimeImuReasons.isNotEmpty()
        val st = _status.value.state
        if ((st == ConnectionState.CONNECTED || st == ConnectionState.SYNCING) && want != realtimeImuEnabledOnBand) {
            scope.launch { setRealtimeImuStream(want) }
        }
    }

    /** Enable/disable live IMU accelerometer stream (0x33) during SmartAlarm wake window */
    suspend fun setRealtimeImuStream(enable: Boolean) {
        if (gatt == null || cmdToChar == null) return
        writeFrame(WhoopCommands.cmdToggleImu(nextSeq(), enable, profile))
        realtimeImuEnabledOnBand = enable
    }

    /** Fire immediate finite WHOOP 5.0 MG haptic motor buzz (Maverick opcode 0x13, safely clamped to 1..6) */
    suspend fun buzzMaverick(loopCount: Int = 3) {
        writeFrame(WhoopCommands.cmdBuzzGen5Maverick(nextSeq(), loopCount))
    }

    suspend fun stopHaptics() {
        writeFrame(WhoopCommands.cmdStopHaptics(nextSeq(), profile))
    }

    /** Arm on-band hardware fail-safe alarm at wake-window deadline (Gen5 slot 1); reconciled on reconnect if offline. */
    suspend fun armOnBandBackupAlarm(deadlineEpochMs: Long, slotId: Int = 1) {
        desiredOnBandAlarm = slotId to deadlineEpochMs
        if (gatt != null && cmdToChar != null) {
            writeFrame(WhoopCommands.cmdSetAlarmGen5(nextSeq(), deadlineEpochMs, slotId))
        }
    }

    suspend fun cancelOnBandAlarm(slotId: Int? = 1) {
        desiredOnBandAlarm = (slotId ?: 1) to null
        if (gatt != null && cmdToChar != null) {
            writeFrame(WhoopCommands.cmdDisableAlarmGen5(nextSeq(), slotId))
        }
    }

    /** Trigger WHOOP 5.0 MG Lead-I ECG session (Labrador R16/R17) */
    suspend fun startEcgReading(leftWrist: Boolean = true) {
        val seq = nextSeq()
        val frames = WhoopCommands.cmdLabradorStartSequence(seq, leftWrist)
        if (frames.size > 1) txSeq.addAndGet(frames.size - 1)
        for (f in frames) {
            writeFrame(f)
            delay(100)
        }
    }

    suspend fun stopEcgReading() {
        val seq = nextSeq()
        val frames = WhoopCommands.cmdLabradorStopSequence(seq)
        if (frames.size > 1) txSeq.addAndGet(frames.size - 1)
        for (f in frames) {
            writeFrame(f)
            delay(100)
        }
    }

    private fun handleCmdFromBytes(bytes: ByteArray) {
        val frames = synchronized(dataLock) { cmdReassembler.feed(bytes) }
        for (frame in frames) {
            if (!frame.decodable) continue
            if (frame.packetType != WhoopCommands.PKT_COMMAND_RESPONSE) continue
            val status = WhoopDecoders.parseCommandResponseStatus(frame.inner)
            if (frame.opcode != WhoopCommands.CMD_HISTORICAL_RESULT || status != 1) {
                Log.i(TAG, "cmdFrom op=0x${frame.opcode.toString(16)} status=$status len=${frame.inner.size}")
            }
            when (frame.opcode) {
                WhoopCommands.CMD_GET_HELLO_GEN5 -> {
                    when (status) {
                        2 -> Log.d(TAG, "HELLO pending (status=2) — awaiting final OK reply")
                        1 -> helloSignal?.complete(WhoopDecoders.parseGen5HelloFromFrame(frame.inner))
                        else -> helloSignal?.complete(null)
                    }
                }
                WhoopCommands.CMD_GET_BATTERY -> {
                    WhoopDecoders.parseGen5BatteryResponse(frame.inner)?.let { pct ->
                        Log.i(TAG, "Battery reply: $pct%")
                        _status.value = _status.value.copy(batteryPct = pct)
                    }
                }
                WhoopCommands.CMD_GET_DATA_RANGE -> {
                    WhoopDecoders.parseGen5DataRangeResponse(frame.inner)?.let { dr ->
                        syncStartEpochSec = dr.trimEpochSec ?: dr.oldestEpochSec
                        rangeNewestSec = dr.newestEpochSec
                        Log.i(TAG, "DataRange pagesBehind=${dr.pagesBehind} used=${dr.usedRecords} trimTs=${dr.trimEpochSec} newest=${dr.newestEpochSec}")
                        _status.value = _status.value.copy(pagesBehind = dr.pagesBehind)
                    }
                }
            }
        }
    }

    private fun handleEventBytes(bytes: ByteArray) {
        val frames = synchronized(dataLock) { eventReassembler.feed(bytes) }
        for (frame in frames) {
            if (!frame.decodable) continue
            val evt = WhoopDecoders.parseEvent(frame.inner) ?: continue
            Log.d(TAG, "Event id=${evt.eventId} bat=${evt.batteryPct} chg=${evt.charging} wrist=${evt.onWrist} pagesBehind=${evt.pagesBehind}")
            _status.value = _status.value.copy(
                batteryPct = evt.batteryPct?.toInt() ?: _status.value.batteryPct,
                charging = evt.charging ?: _status.value.charging,
                onWrist = evt.onWrist ?: _status.value.onWrist,
                pagesBehind = evt.pagesBehind ?: _status.value.pagesBehind
            )
            _strapEvents.tryEmit(evt)
            // Telegram-style push catch-up: the instant WHOOP reports new unread pages, drain them!
            if ((evt.pagesBehind ?: 0L) > 0L && _status.value.state == ConnectionState.CONNECTED) {
                scope.launch { triggerHistorySync() }
            }
        }
    }

    private fun handleDataBytes(bytes: ByteArray) {
        val frames = synchronized(dataLock) { dataReassembler.feed(bytes) }
        for (frame in frames) {
            if (!frame.decodable) continue
            when (frame.packetType) {
                WhoopCommands.PKT_REALTIME_DATA -> {
                    WhoopDecoders.parseRealtimeHr(frame.inner)?.let { rt ->
                        val offWristPacket = rt.wearing == false && rt.hrBpm == 0
                        if (!loggedLiveHrOnce && !offWristPacket) {
                            loggedLiveHrOnce = true
                            Log.i(TAG, "Live 1Hz HR active: ${rt.hrBpm} bpm rr=${rt.rrMs} wearing=${rt.wearing}")
                        }
                        val prevLive = _liveHrState.value
                        _liveHrState.value = if (offWristPacket) {
                            LiveHrSnapshot(liveHr = null, liveRrMs = null, onWrist = false)
                        } else {
                            LiveHrSnapshot(
                                liveHr = rt.hrBpm.takeIf { it in 25..240 },
                                liveRrMs = rt.rrMs.lastOrNull() ?: prevLive.liveRrMs,
                                onWrist = rt.wearing ?: prevLive.onWrist
                            )
                        }
                        if (rt.wearing != null && rt.wearing != _status.value.onWrist) {
                            _status.value = _status.value.copy(onWrist = rt.wearing)
                        }
                        _liveHrEvents.tryEmit(rt)
                    }
                }
                WhoopCommands.PKT_REALTIME_IMU -> {
                    WhoopDecoders.parseRealtimeImu(frame.inner)?.let { imu ->
                        _liveImuEvents.tryEmit(imu)
                    }
                }
                WhoopCommands.PKT_HISTORICAL_DATA -> {
                    lastDataRxMs = System.currentTimeMillis()
                    val sample = WhoopDecoders.parseGen5V18(frame.inner)
                    if (sample != null && syncStartEpochSec == null) syncStartEpochSec = sample.unixSec
                    synchronized(dataLock) {
                        burstHistFrames++
                        if (sample != null) currentBatch.add(sample)
                    }
                }
                WhoopCommands.PKT_METADATA -> {
                    lastDataRxMs = System.currentTimeMillis()
                    when (val meta = WhoopDecoders.parseSyncMeta(frame.inner)) {
                        is WhoopDecoders.SyncMetaEvent.HistoryEnd -> {
                            val snapshot: List<WhoopDecoders.Gen5HistorySample>
                            val cleanBurst: Boolean
                            val lostTotal: Int
                            val receivedFrames: Int
                            synchronized(dataLock) {
                                snapshot = currentBatch.toList()
                                currentBatch.clear()
                                receivedFrames = burstHistFrames
                                burstHistFrames = 0
                                // Note: On WHOOP 5.0 MG Gen5, meta.expectedPacketCount includes non-0x2F
                                // diagnostic/auxiliary frames (+24 per burst vs 0x2F v18 records), so framing
                                // integrity is strictly gated on zero lostFrames and zero resyncs (CRC + header).
                                val noLost = dataReassembler.lostFrames == batchLostFramesBaseline
                                val noResync = dataReassembler.resyncs == batchResyncsBaseline
                                cleanBurst = noLost && noResync
                                batchLostFramesBaseline = dataReassembler.lostFrames
                                batchResyncsBaseline = dataReassembler.resyncs
                                lostTotal = dataReassembler.lostFrames
                            }
                            scope.launch {
                                ackMutex.withLock {
                                    val persisted = if (cleanBurst) onHistoryBatch(snapshot) else false
                                    if (cleanBurst && persisted) {
                                        val curStatus = _status.value
                                        val nextBatches = curStatus.syncedBatches + 1
                                        val nextSamples = curStatus.syncedSamples + snapshot.size
                                        val newestInBatch = snapshot.lastOrNull()?.unixSec
                                        val startTs = syncStartEpochSec
                                        val endTs = rangeNewestSec ?: (System.currentTimeMillis() / 1000L)
                                        val pct = if (startTs != null && newestInBatch != null && endTs > startTs) {
                                            (((newestInBatch - startTs).toDouble() / (endTs - startTs).toDouble()) * 100.0)
                                                .toInt().coerceIn(0, 99)
                                        } else curStatus.syncProgressPct
                                        _status.value = curStatus.copy(
                                            syncedBatches = nextBatches,
                                            syncedSamples = nextSamples,
                                            syncProgressPct = pct,
                                            lastSyncedRecordEpochSec = newestInBatch ?: curStatus.lastSyncedRecordEpochSec
                                        )
                                        if (nextBatches <= 3 || nextBatches % 50 == 0) {
                                            val elapsedSec = ((System.currentTimeMillis() - syncStartedWallMs) / 1000.0).coerceAtLeast(0.1)
                                            val rate = (nextSamples / elapsedSec).toInt()
                                            Log.i(TAG, "HistoryEnd #$nextBatches batch=${snapshot.size} rx=$receivedFrames exp=${meta.expectedPacketCount} total=$nextSamples rate=${rate}/s lastTs=$newestInBatch pct=$pct% clean=true lost=$lostTotal")
                                        }
                                        writeFrame(WhoopCommands.buildHistoryResultOk(nextSeq(), meta.token8, profile), preferNoResponse = cmdSupportsNoResponse)
                                    } else {
                                        Log.w(TAG, "HistoryEnd NACK batch=${snapshot.size} rx=$receivedFrames exp=${meta.expectedPacketCount} clean=$cleanBurst persisted=$persisted lost=$lostTotal")
                                        // Never trim flash if a notification dropped, resynced, or DB write failed!
                                        writeFrame(WhoopCommands.buildHistoryResultFail(nextSeq(), profile))
                                    }
                                }
                            }
                        }
                        is WhoopDecoders.SyncMetaEvent.HistoryComplete -> {
                            syncWatchdogJob?.cancel()
                            syncWatchdogJob = null
                            releaseSyncWakeLock()
                            val totalSynced = _status.value.syncedSamples
                            Log.i(TAG, "HistoryComplete! Total synced=$totalSynced samples across ${_status.value.syncedBatches} batches. Dropping to BALANCED + live HR")
                            gatt?.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_BALANCED)
                            _status.value = _status.value.copy(
                                state = ConnectionState.CONNECTED,
                                lastSyncEpochMs = System.currentTimeMillis(),
                                pagesBehind = 0L,
                                syncProgressPct = 100
                            )
                            scope.launch {
                                if (realtimeHrReasons.isNotEmpty()) {
                                    setRealtimeHrStream(true)
                                } else if (realtimeHrEnabledOnBand) {
                                    setRealtimeHrStream(false)
                                }
                                if (realtimeImuReasons.isNotEmpty()) {
                                    setRealtimeImuStream(true)
                                } else if (realtimeImuEnabledOnBand) {
                                    setRealtimeImuStream(false)
                                }
                                if (totalSynced > 0L) {
                                    onHistoryComplete()
                                }
                            }
                        }
                        else -> Unit
                    }
                }
            }
        }
    }

    private suspend fun enableNotify(g: BluetoothGatt, ch: BluetoothGattCharacteristic) = gattMutex.withLock {
        g.setCharacteristicNotification(ch, true)
        val cccd = ch.getDescriptor(WhoopGattProfile.CCCD) ?: return@withLock
        repeat(2) { attempt ->
            val sig = CompletableDeferred<Boolean>()
            descriptorSignal = sig
            val dispatched = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                @Suppress("DEPRECATION")
                g.writeDescriptor(cccd)
            }
            if (dispatched) {
                withTimeoutOrNull(4_000) { sig.await() }
                return@withLock
            }
            if (attempt == 0) delay(120L)
        }
    }

    private suspend fun writeFrame(frame: ByteArray, preferNoResponse: Boolean = false) = gattMutex.withLock {
        val g = gatt ?: return@withLock
        val ch = cmdToChar ?: return@withLock
        val writeType = if (preferNoResponse) {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        }
        repeat(2) { attempt ->
            val sig = CompletableDeferred<Boolean>()
            writeSignal = sig
            val dispatched = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeCharacteristic(ch, frame, writeType) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                ch.value = frame
                @Suppress("DEPRECATION")
                ch.writeType = writeType
                @Suppress("DEPRECATION")
                g.writeCharacteristic(ch)
            }
            if (dispatched) {
                withTimeoutOrNull(4_000) { sig.await() }
                return@withLock
            }
            if (attempt == 0) delay(80L)
        }
    }

    private fun nextSeq(): Int = txSeq.getAndUpdate { (it + 1) and 0xFF }
}
