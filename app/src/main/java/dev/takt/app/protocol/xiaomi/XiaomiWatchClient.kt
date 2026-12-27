package dev.takt.app.protocol.xiaomi

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothSocket
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.CRC32

/**
 * Self-contained native Android client for Redmi Watch 6 Lite (and Redmi Watch 5/6 family).
 * Zero Gadgetbridge dependency.
 *
 * Dual-transport strategy:
 *  1. BT Classic RFCOMM SPP V2 (primary on Android HyperOS/Vela watches)
 *  2. BLE V2 (`0xFE95`, `0x005e`/`0x005f`) automatic fallback when watch advertises BLE-only
 *
 * Safety invariant: every downloaded raw workout `.bin` file is written to disk & parsed
 * BEFORE sending CMD_ACTIVITY_FETCH_ACK so workouts are never lost on a schema bump.
 */
@SuppressLint("MissingPermission")
class XiaomiWatchClient(
    private val context: Context,
    private val rawArchiveDir: File,
    private val onWorkoutBundleReady: suspend (WorkoutBundle) -> Unit,
    private val onWorkoutBatchComplete: suspend (Int) -> Unit = {},
    private val weatherProvider: (suspend (forceRefresh: Boolean) -> XiaomiWeatherFetcher.WatchWeatherSnapshot?)? = null
) {
    companion object {
        private const val TAG = "TaktXiaomiClient"
    }

    enum class ConnectionState { DISCONNECTED, CONNECTING, AUTHENTICATING, SYNCING, CONNECTED, ERROR }

    data class Status(
        val state: ConnectionState = ConnectionState.DISCONNECTED,
        val transport: String = "SPP V2",
        val deviceName: String = "Redmi Watch 6 Lite",
        val macAddress: String? = null,
        val batteryPct: Int? = null,
        val firmware: String? = null,
        val lastSyncEpochMs: Long? = null,
        val workoutsSyncedCount: Int = 0,
        val weatherSummary: String? = null,
        val lastWeatherSyncEpochMs: Long? = null,
        val errorMessage: String? = null
    )

    data class WorkoutBundle(
        val startTimestampSec: Long,
        val summary: XiaomiWorkoutParser.ParsedWorkoutSummary?,
        val gpsTrack: List<XiaomiWorkoutParser.GpsPoint>,
        val details: List<XiaomiWorkoutParser.DetailSecond>,
        val swimLaps: List<XiaomiWorkoutParser.SwimLap>
    )

    /** Bridges watch events back to native Android controllers (notifications, media, calls, GPS, contacts, calendar). */
    interface WatchBridgeCallbacks {
        fun onFindPhone(start: Boolean) {}
        fun onMusicRequested() {}
        fun onMediaButton(key: Int, volume: Int?) {}
        fun onDismissNotification(id: Int, pkg: String, key: String) {}
        fun onCallReject() {}
        fun onCallIgnore() {}
        fun onLookupContact(phoneNumber: String): String? = null
        fun onSilentModeFromWatch(silent: Boolean) {}
        fun onStartWorkoutGps(onFix: (tsSec: Long, lat: Double, lon: Double, alt: Double, speed: Float, bearing: Float) -> Unit): Boolean = false
        fun onStopWorkoutGps() {}
        suspend fun getCalendarEvents(): List<XiaomiWireProto.WatchCalendarEvent> = emptyList()
        suspend fun onWatchAlarmsReceived(alarms: List<XiaomiWireProto.WatchAlarm>) {}
        suspend fun onWatchRemindersReceived(reminders: List<XiaomiWireProto.WatchReminder>) {}
        fun getFavoriteContacts(): List<XiaomiWireProto.ContactEntry> = emptyList()
        fun getCameraRemoteEnabled(): Boolean = true
        fun getScreenOnOnNotif(): Boolean = true
        fun getDndSyncEnabled(): Boolean = true
        fun getCalendarSyncEnabled(): Boolean = true
        fun getContactsSyncEnabled(): Boolean = true
        fun getGpsAssistEnabled(): Boolean = true
        fun getUserHeightCm(): Int = 178
        fun getUserWeightKg(): Float = 75f
        fun getUserMaxHr(): Int = 192
        fun getStepGoal(): Int = 10000
        fun getCalorieGoal(): Int = 500
        fun getStandingGoal(): Int = 12
        fun isPhoneSilentMode(): Boolean = false
    }

    var callbacks: WatchBridgeCallbacks = object : WatchBridgeCallbacks {}

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writeMutex = Mutex()
    private val weatherPushMutex = Mutex()
    private val uploadMutex = Mutex()
    private val workoutSyncMutex = Mutex()
    private val chunkLock = Any()
    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()

    private val _watchfaces = MutableStateFlow<List<XiaomiWireProto.WatchfaceInfo>>(emptyList())
    val watchfaces: StateFlow<List<XiaomiWireProto.WatchfaceInfo>> = _watchfaces.asStateFlow()

    private val _watchAlarms = MutableStateFlow<List<XiaomiWireProto.WatchAlarm>>(emptyList())
    val watchAlarms: StateFlow<List<XiaomiWireProto.WatchAlarm>> = _watchAlarms.asStateFlow()

    private val _watchReminders = MutableStateFlow<List<XiaomiWireProto.WatchReminder>>(emptyList())
    val watchReminders: StateFlow<List<XiaomiWireProto.WatchReminder>> = _watchReminders.asStateFlow()

    private val _watchWorldClocks = MutableStateFlow<List<String>>(emptyList())
    val watchWorldClocks: StateFlow<List<String>> = _watchWorldClocks.asStateFlow()

    private val _uploadProgressPct = MutableStateFlow<Int?>(null)
    val uploadProgressPct: StateFlow<Int?> = _uploadProgressPct.asStateFlow()

    private val _uploadError = MutableStateFlow<String?>(null)
    val uploadError: StateFlow<String?> = _uploadError.asStateFlow()

    private val _runningGpsActive = MutableStateFlow(false)
    val runningGpsActive: StateFlow<Boolean> = _runningGpsActive.asStateFlow()

    private val _lastGnssRawHex = MutableStateFlow<String?>(null)
    val lastGnssRawHex: StateFlow<String?> = _lastGnssRawHex.asStateFlow()

    @Volatile
    private var activeSendRaw: (suspend (ByteArray) -> Unit)? = null

    @Volatile
    private var lastWeatherPushMs: Long = 0L

    @Volatile
    private var sessionReadyAtMs: Long = 0L

    private val pendingAckSeq = ConcurrentHashMap<Int, CompletableDeferred<Boolean>>()
    @Volatile private var watchfaceInstallSignal: CompletableDeferred<Int>? = null
    @Volatile private var dataUploadAckSignal: CompletableDeferred<XiaomiWireProto.DataUploadAck>? = null

    private var activeJob: Job? = null
    @Volatile private var sppSocket: BluetoothSocket? = null
    @Volatile private var gatt: BluetoothGatt? = null
    @Volatile private var bleTxChar: BluetoothGattCharacteristic? = null
    @Volatile private var bleWriteDeferred: CompletableDeferred<Boolean>? = null
    @Volatile private var bleMtu = 247

    private val parserV2 = XiaomiPacketV2.StreamParser()
    private val txSeq = AtomicInteger(0)
    @Volatile private var sessionKeys: XiaomiCrypto.SessionKeys? = null
    @Volatile private var phoneNonce: ByteArray? = null
    @Volatile private var encryptionReady = false
    @Volatile private var authDoneSignal: CompletableDeferred<Boolean>? = null
    @Volatile private var sessionConfigSignal: CompletableDeferred<Boolean>? = null
    @Volatile private var todayListSignal: CompletableDeferred<List<XiaomiWorkoutParser.ActivityFileId>>? = null
    @Volatile private var pastListSignal: CompletableDeferred<List<XiaomiWorkoutParser.ActivityFileId>>? = null
    @Volatile private var currentFileSignal: CompletableDeferred<ByteArray?>? = null

    private val activityChunkBuffer = ByteArrayOutputStream()
    private var expectedTotalChunks = 0
    private var expectedNextChunk = 1
    @Volatile private var lastChunkRxMs = 0L

    // Group SUMMARY / DETAILS / GPS_TRACK files by workout startTimestampSec
    private val pendingWorkouts = LinkedHashMap<Long, MutableList<ByteArray>>()

    /**
     * Connect & auto-sync silently in background (tries SPP V2 first on Android, falls back to BLE V2).
     */
    fun connectAndSync(
        adapter: BluetoothAdapter,
        macAddress: String,
        authKeyHex: String,
        preferBle: Boolean = false,
        ackDeleteFromWatch: Boolean = true
    ) {
        val previousJob = activeJob
        activeJob = scope.launch {
            previousJob?.cancelAndJoin()
            val authKey = try {
                XiaomiCrypto.parseAuthKeyHex(authKeyHex)
            } catch (e: Exception) {
                _status.value = _status.value.copy(
                    state = ConnectionState.ERROR,
                    macAddress = macAddress,
                    errorMessage = "Неверный формат authKey (нужно 32 hex-символа)"
                )
                return@launch
            }

            val device = try {
                adapter.getRemoteDevice(macAddress)
            } catch (e: Exception) {
                _status.value = _status.value.copy(
                    state = ConnectionState.ERROR,
                    errorMessage = "Некорректный MAC-адрес часов"
                )
                return@launch
            }

            resetSessionState()
            _status.value = _status.value.copy(
                state = ConnectionState.CONNECTING,
                deviceName = device.name ?: "Redmi Watch 6 Lite",
                macAddress = macAddress,
                errorMessage = null
            )

            val connected = if (preferBle) {
                connectViaBleV2(device, authKey, ackDeleteFromWatch) ||
                    connectViaSppV2(device, authKey, ackDeleteFromWatch)
            } else {
                connectViaSppV2(device, authKey, ackDeleteFromWatch) ||
                    connectViaBleV2(device, authKey, ackDeleteFromWatch)
            }

            if (isActive && _status.value.state != ConnectionState.ERROR) {
                _status.value = _status.value.copy(
                    state = ConnectionState.DISCONNECTED,
                    errorMessage = if (!connected) {
                        "Часы вне зоны Bluetooth — автоподключение ждёт возвращения"
                    } else null
                )
            }
        }
    }

    fun disconnect() {
        activeJob?.cancel()
        activeJob = null
        closeTransports()
        _status.value = _status.value.copy(state = ConnectionState.DISCONNECTED)
    }

    private suspend fun connectViaSppV2(
        device: BluetoothDevice,
        authKey: ByteArray,
        ackDelete: Boolean
    ): Boolean = withContext(Dispatchers.IO) {
        var socket: BluetoothSocket? = null
        try {
            _status.value = _status.value.copy(transport = "SPP V2")
            Log.i(TAG, "SPP V2 connecting to ${device.address} (${device.name ?: "unknown"})")
            val createdSocket = device.createRfcommSocketToServiceRecord(XiaomiUuids.SPP_UUID)
            socket = createdSocket
            // Assign BEFORE blocking connect() so disconnect() can immediately unblock RFCOMM connect
            sppSocket = createdSocket
            createdSocket.connect()
            Log.i(TAG, "SPP V2 RFCOMM socket connected")

            val input = createdSocket.inputStream
            val output = createdSocket.outputStream
            val sppAlive = AtomicBoolean(true)
            val keepaliveJobRef = AtomicReference<Job?>(null)
            val sessionScope = this

            val readerJob = launch {
                try {
                    val tmp = ByteArray(2048)
                    var firstChunk = true
                    while (isActive) {
                        val read = try { input.read(tmp) } catch (_: Exception) { -1 }
                        if (read <= 0) {
                            Log.i(TAG, "SPP V2 reader EOF/closed (read=$read)")
                            break
                        }
                        val chunk = tmp.copyOf(read)
                        if (firstChunk) {
                            firstChunk = false
                            val preview = chunk.take(16).joinToString("") { "%02X".format(it) }
                            Log.i(TAG, "SPP V2 probe reply len=${chunk.size} head=$preview")
                        }
                        handleInboundV2Bytes(chunk, authKey, sessionScope) { rawOut ->
                            writeMutex.withLock {
                                output.write(rawOut)
                                output.flush()
                            }
                        }
                    }
                } finally {
                    sppAlive.set(false)
                    runCatching { createdSocket.close() }
                    keepaliveJobRef.get()?.cancel()
                }
            }

            try {
                // Step 0: Send SPP V1 version probe -> HyperOS watches reply v2+ -> start V2 session
                output.write(XiaomiPacketV2.SPP_V1_VERSION_PROBE)
                output.flush()
                delay(250)

                val ok = runV2SessionAndSync(authKey, ackDelete, platformIosHint = false) { rawOut ->
                    writeMutex.withLock {
                        output.write(rawOut)
                        output.flush()
                    }
                }

                if (ok && sppAlive.get()) {
                    _status.value = _status.value.copy(
                        state = ConnectionState.CONNECTED,
                        lastSyncEpochMs = System.currentTimeMillis(),
                        errorMessage = null
                    )
                    val rawSender: suspend (ByteArray) -> Unit = { rawOut ->
                        writeMutex.withLock { output.write(rawOut); output.flush() }
                    }
                    val kJob = launch {
                        runKeepaliveLoop(
                            ackDelete = ackDelete,
                            isAlive = { sppAlive.get() && createdSocket.isConnected },
                            sendRaw = rawSender
                        )
                    }
                    keepaliveJobRef.set(kJob)
                    if (!sppAlive.get()) kJob.cancel()
                    kJob.join()
                }
                ok
            } finally {
                sppAlive.set(false)
                keepaliveJobRef.get()?.cancel()
                readerJob.cancel()
                runCatching { createdSocket.close() }
                closeTransports(expectedSocket = createdSocket)
            }
        } catch (e: CancellationException) {
            runCatching { socket?.close() }
            closeTransports(expectedSocket = socket)
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "SPP V2 connect failed: ${e.message}")
            runCatching { socket?.close() }
            closeTransports(expectedSocket = socket)
            false
        }
    }

    private suspend fun connectViaBleV2(
        device: BluetoothDevice,
        authKey: ByteArray,
        ackDelete: Boolean
    ): Boolean = withContext(Dispatchers.IO) {
        _status.value = _status.value.copy(transport = "BLE V2")
        val ready = CompletableDeferred<Boolean>()
        val bleAlive = AtomicBoolean(true)
        val mtuRequested = AtomicBoolean(false)
        val discoveryStarted = AtomicBoolean(false)
        val inboundChannel = Channel<ByteArray>(capacity = Channel.UNLIMITED)
        val keepaliveJobRef = AtomicReference<Job?>(null)

        val cb = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    if (mtuRequested.compareAndSet(false, true)) {
                        val started = runCatching { g.requestMtu(512) }.getOrDefault(false)
                        if (!started && discoveryStarted.compareAndSet(false, true)) {
                            g.discoverServices()
                        }
                    }
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                    bleAlive.set(false)
                    if (!ready.isCompleted) ready.complete(false)
                    bleWriteDeferred?.let { if (!it.isCompleted) it.complete(false) }
                    inboundChannel.close()
                    keepaliveJobRef.get()?.cancel()
                }
            }

            override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
                bleMtu = if (status == BluetoothGatt.GATT_SUCCESS) mtu else 247
                if (discoveryStarted.compareAndSet(false, true)) {
                    g.discoverServices()
                }
            }

            override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    if (!ready.isCompleted) ready.complete(false)
                    return
                }
                val svc = g.getService(XiaomiUuids.BLE_SERVICE)
                val rx = svc?.getCharacteristic(XiaomiUuids.BLE_V2_RX_NOTIFY)
                val tx = svc?.getCharacteristic(XiaomiUuids.BLE_V2_TX_WRITE)
                if (rx == null || tx == null) {
                    if (!ready.isCompleted) ready.complete(false)
                    return
                }
                bleTxChar = tx
                g.setCharacteristicNotification(rx, true)
                val cccd = rx.getDescriptor(XiaomiUuids.CCCD)
                if (cccd != null) {
                    val accepted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothStatusCodes.SUCCESS
                    } else {
                        @Suppress("DEPRECATION")
                        cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        @Suppress("DEPRECATION")
                        g.writeDescriptor(cccd)
                    }
                    if (!accepted && !ready.isCompleted) ready.complete(false)
                } else {
                    if (!ready.isCompleted) ready.complete(true)
                }
            }

            override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
                if (!ready.isCompleted) ready.complete(status == BluetoothGatt.GATT_SUCCESS)
            }

            override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
                bleWriteDeferred?.complete(status == BluetoothGatt.GATT_SUCCESS)
            }

            override fun onCharacteristicChanged(
                g: BluetoothGatt,
                c: BluetoothGattCharacteristic,
                value: ByteArray
            ) {
                if (c.uuid == XiaomiUuids.BLE_V2_RX_NOTIFY) {
                    inboundChannel.trySend(value.copyOf())
                }
            }

            @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
            override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU &&
                    c.uuid == XiaomiUuids.BLE_V2_RX_NOTIFY
                ) {
                    c.value?.let { inboundChannel.trySend(it.copyOf()) }
                }
            }
        }

        val g = runCatching {
            device.connectGatt(context, false, cb, BluetoothDevice.TRANSPORT_LE)
        }.getOrNull() ?: return@withContext false
        gatt = g

        // Single serialized consumer so parserV2 & activityChunkBuffer are never accessed concurrently
        val sessionScope = this
        val inboundJob = launch {
            for (pkt in inboundChannel) {
                handleInboundV2Bytes(pkt, authKey, sessionScope) { writeBleChunked(g, it) }
            }
        }

        try {
            val isReady = withTimeoutOrNull(12_000) { ready.await() } ?: false
            if (!isReady) return@withContext false

            val ok = runV2SessionAndSync(authKey, ackDelete, platformIosHint = true) { writeBleChunked(g, it) }
            if (ok && bleAlive.get()) {
                _status.value = _status.value.copy(
                    state = ConnectionState.CONNECTED,
                    lastSyncEpochMs = System.currentTimeMillis(),
                    errorMessage = null
                )
                val kJob = launch {
                    runKeepaliveLoop(ackDelete, isAlive = { bleAlive.get() }) { writeBleChunked(g, it) }
                }
                keepaliveJobRef.set(kJob)
                if (!bleAlive.get()) kJob.cancel()
                kJob.join()
            }
            ok
        } finally {
            bleAlive.set(false)
            keepaliveJobRef.get()?.cancel()
            inboundChannel.close()
            inboundJob.cancel()
            runCatching { g.disconnect() }
            runCatching { g.close() }
            closeTransports(expectedGatt = g)
        }
    }

    /**
     * Shared low-power keepalive loop for both SPP V2 and BLE V2.
     * Workouts still trigger immediately on SUBTYPE_WORKOUT_STATUS == 3;
     * fallback poll runs every 15 minutes and weather refreshes every 30 minutes.
     */
    private suspend fun runKeepaliveLoop(
        ackDelete: Boolean,
        isAlive: () -> Boolean,
        sendRaw: suspend (ByteArray) -> Unit
    ) {
        while (currentCoroutineContext().isActive && isAlive()) {
            delay(15 * 60_000L)
            if (!isAlive()) break
            try {
                sendEncryptedCommand(XiaomiWireProto.buildGetBattery(), sendRaw)
                sendEncryptedCommand(XiaomiWireProto.buildAlarmsGet(), sendRaw)
                pullNewWorkouts(ackDelete, sendRaw)
                if (System.currentTimeMillis() - lastWeatherPushMs >= 30 * 60_000L) {
                    pushWeatherToWatch(forceRefresh = false, sendRaw = sendRaw)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (err: Exception) {
                Log.w(TAG, "Keepalive error: ${err.message}")
                return
            }
        }
    }

    private suspend fun writeBleChunked(g: BluetoothGatt, frame: ByteArray) = writeMutex.withLock {
        val tx = bleTxChar ?: return@withLock
        val chunkSize = (bleMtu - 3).coerceIn(20, 244)
        var offset = 0
        while (offset < frame.size) {
            val end = minOf(offset + chunkSize, frame.size)
            val slice = frame.copyOfRange(offset, end)
            var sent = false
            for (attempt in 0 until 3) {
                val ack = CompletableDeferred<Boolean>()
                bleWriteDeferred = ack
                val accepted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    g.writeCharacteristic(tx, slice, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) == BluetoothStatusCodes.SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    tx.value = slice
                    @Suppress("DEPRECATION")
                    tx.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                    @Suppress("DEPRECATION")
                    g.writeCharacteristic(tx)
                }
                if (accepted) {
                    withTimeoutOrNull(1500) { ack.await() }
                    sent = true
                    break
                }
                delay(40L)
            }
            if (!sent) throw IllegalStateException("BLE V2 writeCharacteristic rejected")
            offset = end
        }
    }

    private suspend fun runV2SessionAndSync(
        authKey: ByteArray,
        ackDelete: Boolean,
        platformIosHint: Boolean,
        sendRaw: suspend (ByteArray) -> Unit
    ): Boolean {
        _status.value = _status.value.copy(state = ConnectionState.AUTHENTICATING)
        sessionConfigSignal = CompletableDeferred()
        // SESSION_CONFIG always uses seq=0 without advancing the DATA txSeq counter (Auth Step 1 must start at seq=0)
        sendRaw(XiaomiPacketV2.buildSessionConfigStart(seq = 0))
        val cfgAck = withTimeoutOrNull(4_000) { sessionConfigSignal?.await() } ?: false
        Log.i(TAG, "V2 SESSION_CONFIG ack=$cfgAck")

        // Auth Step 1: Send random 16B phone nonce
        val nonce = XiaomiCrypto.randomNonce16()
        phoneNonce = nonce
        authDoneSignal = CompletableDeferred()
        val step1Proto = XiaomiWireProto.buildAuthStep1(nonce)
        val step1Seq = nextSeq()
        Log.i(TAG, "V2 Auth Step 1 sent seq=$step1Seq len=${step1Proto.size}")
        sendRaw(
            XiaomiPacketV2.buildData(
                seq = step1Seq,
                channel = XiaomiPacketV2.CHANNEL_PROTOBUF,
                encrypted = false,
                body = step1Proto
            )
        )

        val authOk = withTimeoutOrNull(10_000) { authDoneSignal?.await() } ?: false
        Log.i(TAG, "V2 Auth finished ok=$authOk")
        if (!authOk) {
            _status.value = _status.value.copy(
                state = ConnectionState.ERROR,
                errorMessage = "Нет ответа авторизации Redmi Watch — проверьте, что Mi Fitness не занимает часы"
            )
            return false
        }

        // Post-auth init: time sync + device info + battery + weather + companion configs + pull workouts!
        activeSendRaw = sendRaw
        sessionReadyAtMs = System.currentTimeMillis()
        _status.value = _status.value.copy(state = ConnectionState.SYNCING)
        sendEncryptedCommand(XiaomiWireProto.buildSetClock(), sendRaw)
        delay(120)
        sendEncryptedCommand(XiaomiWireProto.buildGetDeviceInfo(), sendRaw)
        delay(120)
        sendEncryptedCommand(XiaomiWireProto.buildGetBattery(), sendRaw)
        delay(120)

        if (weatherProvider != null) {
            sendEncryptedCommand(XiaomiWireProto.buildWeatherPrefsCelsius(), sendRaw)
            delay(100)
            sendEncryptedCommand(XiaomiWireProto.buildWeatherGetLocations(), sendRaw)
            delay(100)
            pushWeatherToWatch(forceRefresh = false, sendRaw = sendRaw, minIntervalMs = 0L)
            delay(100)
        }

        // Companion state init (#1, #4, #5, #6, #7, #8, #10, #11)
        runCatching {
            sendEncryptedCommand(XiaomiWireProto.buildCameraRemoteSet(callbacks.getCameraRemoteEnabled()), sendRaw)
            delay(25)
            sendEncryptedCommand(XiaomiWireProto.buildScreenOnOnNotifications(callbacks.getScreenOnOnNotif()), sendRaw)
            delay(25)
            sendEncryptedCommand(XiaomiWireProto.buildDndSyncMiscSet(callbacks.getDndSyncEnabled()), sendRaw)
            delay(25)
            sendEncryptedCommand(XiaomiWireProto.buildWatchfaceListGet(), sendRaw)
            delay(25)
            sendEncryptedCommand(XiaomiWireProto.buildAlarmsGet(), sendRaw)
            delay(25)
            sendEncryptedCommand(XiaomiWireProto.buildRemindersGet(), sendRaw)
            delay(25)
            sendEncryptedCommand(XiaomiWireProto.buildWorldClocksGet(), sendRaw)
            delay(25)
            sendEncryptedCommand(
                XiaomiWireProto.buildUserInfoGoals(
                    heightCm = callbacks.getUserHeightCm(),
                    weightKg = callbacks.getUserWeightKg().coerceIn(30f, 220f),
                    maxHr = callbacks.getUserMaxHr(),
                    goalSteps = callbacks.getStepGoal(),
                    goalCalories = callbacks.getCalorieGoal(),
                    goalStanding = callbacks.getStandingGoal()
                ),
                sendRaw
            )
            delay(25)
            if (callbacks.getCalendarSyncEnabled()) {
                val events = callbacks.getCalendarEvents()
                sendEncryptedCommand(XiaomiWireProto.buildCalendarSync(events, disabled = false), sendRaw)
                delay(25)
            }
            if (callbacks.getContactsSyncEnabled()) {
                val contacts = callbacks.getFavoriteContacts()
                if (contacts.isNotEmpty()) {
                    sendEncryptedCommand(XiaomiWireProto.buildContactListSet(contacts), sendRaw)
                    delay(25)
                }
            }
        }

        pullNewWorkouts(ackDelete, sendRaw)
        return true
    }

    private suspend fun fetchActivityFileRaw(
        fileId: XiaomiWorkoutParser.ActivityFileId,
        sendRaw: suspend (ByteArray) -> Unit,
        maxAttempts: Int = 2,
        maxWaitMs: Long = 45_000L
    ): ByteArray? {
        for (attempt in 0 until maxAttempts) {
            val signal = CompletableDeferred<ByteArray?>()
            synchronized(chunkLock) {
                activityChunkBuffer.reset()
                expectedTotalChunks = 0
                expectedNextChunk = 1
                lastChunkRxMs = System.currentTimeMillis()
                currentFileSignal = signal
            }
            sendEncryptedCommand(XiaomiWireProto.buildActivityFetchRequest(fileId.raw7), sendRaw)

            // Inactivity-based wait (4s quiet -> timeout; max maxWaitMs per file)
            val fileDeadline = System.currentTimeMillis() + maxWaitMs
            var rawFile: ByteArray? = null
            while (!signal.isCompleted && System.currentTimeMillis() < fileDeadline) {
                val res = withTimeoutOrNull(1_000L) { signal.await() }
                if (res != null) {
                    rawFile = res
                    break
                }
                if (System.currentTimeMillis() - lastChunkRxMs >= 4_000L) break
            }
            if (rawFile == null && signal.isCompleted) {
                rawFile = withTimeoutOrNull(1L) { signal.await() }
            }
            val idMatches = rawFile != null &&
                rawFile.size >= 13 &&
                rawFile.copyOfRange(0, 7).contentEquals(fileId.raw7)
            if (idMatches && XiaomiWorkoutParser.verifyFileCrc32(rawFile!!)) {
                return rawFile
            }
            Log.w(
                TAG,
                "Activity file attempt=${attempt + 1} failed (idOk=$idMatches, len=${rawFile?.size}) " +
                    "t=${fileId.type} ts=${fileId.timestampSec} d=${fileId.detailType}"
            )
            if (attempt + 1 < maxAttempts) delay(250L)
        }
        return null
    }

    private suspend fun pullNewWorkouts(
        ackDelete: Boolean,
        sendRaw: suspend (ByteArray) -> Unit
    ) = workoutSyncMutex.withLock {
        pendingWorkouts.clear()
        val wakeLock = acquireSyncWakeLock("takt:redmi_sync", 120_000L)
        var fetchedSport = 0
        var skippedArchived = 0
        var ackedNonSport = 0
        val processedSportIds = HashSet<XiaomiWorkoutParser.ActivityFileId>()

        suspend fun processSportFile(fileId: XiaomiWorkoutParser.ActivityFileId) {
            if (!processedSportIds.add(fileId)) return
            val archived = archiveFileFor(fileId)
            if (archived.exists() && archived.length() > 12L) {
                skippedArchived++
                if (ackDelete) {
                    runCatching {
                        sendEncryptedCommand(XiaomiWireProto.buildActivityFetchAck(fileId.raw7), sendRaw)
                        delay(25L)
                    }
                }
                return
            }
            val validRaw = fetchActivityFileRaw(fileId, sendRaw, maxAttempts = 2, maxWaitMs = 45_000L)
            if (validRaw != null) {
                persistRawBin(fileId, validRaw)
                pendingWorkouts.getOrPut(fileId.timestampSec) { mutableListOf() }.add(validRaw)
                fetchedSport++
                if (ackDelete) {
                    sendEncryptedCommand(XiaomiWireProto.buildActivityFetchAck(fileId.raw7), sendRaw)
                    delay(25L)
                }
            }
        }

        suspend fun drainQueue(
            label: String,
            maxPages: Int,
            requestPage: suspend () -> List<XiaomiWorkoutParser.ActivityFileId>,
            ackNonSport: Boolean,
            onlyAckNonSportWhenFullPage: Boolean = false
        ) {
            var previousPageIds: Set<XiaomiWorkoutParser.ActivityFileId> = emptySet()
            var perFileAckMode = false
            var fetchBeforeAckMode = false

            for (page in 1..maxPages) {
                val pageIds = requestPage()
                if (pageIds.isEmpty()) break

                val pageSet = pageIds.toSet()
                val sportIds = pageIds.filter { it.isSport }.sorted()
                val nonSportIds = pageIds.filter { !it.isSport }

                if (pageSet == previousPageIds) {
                    when {
                        ackNonSport && !perFileAckMode && nonSportIds.size > 1 -> {
                            Log.i(TAG, "Watch $label queue did not advance on batch ACK (page=$page); switching to per-file ACK")
                            perFileAckMode = true
                        }
                        ackNonSport && !fetchBeforeAckMode && nonSportIds.isNotEmpty() -> {
                            Log.i(TAG, "Watch $label queue did not advance on direct ACK (page=$page); switching to fetch-then-ACK")
                            fetchBeforeAckMode = true
                        }
                        else -> {
                            Log.i(TAG, "Watch $label queue stopped advancing at page=$page (${pageIds.size} repeated IDs); stopping")
                            break
                        }
                    }
                }
                previousPageIds = pageSet

                for (fileId in sportIds) {
                    processSportFile(fileId)
                }

                // On TODAY, avoid futile ACK/retry loops on <10 live in-progress t=0 files
                if (onlyAckNonSportWhenFullPage && pageIds.size < 10) {
                    break
                }

                if (ackNonSport && nonSportIds.isNotEmpty()) {
                    if (!perFileAckMode && !fetchBeforeAckMode && nonSportIds.size > 1) {
                        val batchBytes = ByteArray(nonSportIds.size * 7)
                        nonSportIds.forEachIndexed { idx, id ->
                            System.arraycopy(id.raw7, 0, batchBytes, idx * 7, 7)
                        }
                        runCatching {
                            sendEncryptedCommand(XiaomiWireProto.buildActivityFetchAck(batchBytes), sendRaw)
                            ackedNonSport += nonSportIds.size
                            delay(40L)
                        }
                    } else {
                        for (fileId in nonSportIds) {
                            if (fetchBeforeAckMode) {
                                fetchActivityFileRaw(fileId, sendRaw, maxAttempts = 1, maxWaitMs = 6_000L)
                            }
                            runCatching {
                                sendEncryptedCommand(XiaomiWireProto.buildActivityFetchAck(fileId.raw7), sendRaw)
                                ackedNonSport++
                                delay(25L)
                            }
                        }
                    }
                }

                if (!ackNonSport) break
                delay(120L)
            }
        }

        try {
            // 1. Drain TODAY queue (only paginate/ACK t=0 when a full 10-item page is returned so live in-progress files cause 0 extra round-trips)
            drainQueue(
                label = "TODAY",
                maxPages = 200,
                requestPage = {
                    val d = CompletableDeferred<List<XiaomiWorkoutParser.ActivityFileId>>()
                    todayListSignal = d
                    sendEncryptedCommand(XiaomiWireProto.buildActivityFetchToday(forceFull = false), sendRaw)
                    val res = withTimeoutOrNull(5_000L) { d.await() }.orEmpty()
                    todayListSignal = null
                    res
                },
                ackNonSport = ackDelete,
                onlyAckNonSportWhenFullPage = true
            )

            // 2. Drain PAST queue (HyperOS caps each response at 10 oldest un-ACKed files; ACKing t=0 advances FIFO to t=1 workouts)
            drainQueue(
                label = "PAST",
                maxPages = 400,
                requestPage = {
                    val d = CompletableDeferred<List<XiaomiWorkoutParser.ActivityFileId>>()
                    pastListSignal = d
                    sendEncryptedCommand(XiaomiWireProto.buildActivityFetchPast(), sendRaw)
                    val res = withTimeoutOrNull(5_000L) { d.await() }.orEmpty()
                    pastListSignal = null
                    res
                },
                ackNonSport = ackDelete
            )

            if (pendingWorkouts.isEmpty()) {
                Log.i(TAG, "Workout sync: 0 new sport files (skippedArchived=$skippedArchived, ackedNonSport=$ackedNonSport)")
                return@withLock
            }

            var synced = 0
            for ((ts, freshFiles) in pendingWorkouts) {
                // Combine freshly downloaded files with any previously archived sibling files for the same workout
                val allFiles = freshFiles.toMutableList()
                val seenDetailTypes = freshFiles.mapNotNull { raw ->
                    runCatching { XiaomiWorkoutParser.ActivityFileId.parse(raw, 0).detailType }.getOrNull()
                }.toMutableSet()
                rawArchiveDir.listFiles { _, name ->
                    name.startsWith("xiaomi_${ts}_") && name.endsWith(".bin")
                }?.forEach { sib ->
                    val raw = runCatching { sib.readBytes() }.getOrNull() ?: return@forEach
                    val dt = runCatching { XiaomiWorkoutParser.ActivityFileId.parse(raw, 0).detailType }.getOrNull()
                    if (dt != null && seenDetailTypes.add(dt) && XiaomiWorkoutParser.verifyFileCrc32(raw)) {
                        allFiles.add(raw)
                    }
                }

                var summary: XiaomiWorkoutParser.ParsedWorkoutSummary? = null
                var gps: List<XiaomiWorkoutParser.GpsPoint> = emptyList()
                var details: List<XiaomiWorkoutParser.DetailSecond> = emptyList()
                var swimLaps: List<XiaomiWorkoutParser.SwimLap> = emptyList()

                for (raw in allFiles) {
                    val id = XiaomiWorkoutParser.ActivityFileId.parse(raw, 0)
                    when (id.detailType) {
                        XiaomiWorkoutParser.DETAIL_SUMMARY -> summary = XiaomiWorkoutParser.parseSummary(raw)
                        XiaomiWorkoutParser.DETAIL_GPS_TRACK -> gps = XiaomiWorkoutParser.parseGpsTrack(raw)
                        XiaomiWorkoutParser.DETAIL_DETAILS -> {
                            if (id.subtype == XiaomiWorkoutParser.SUBTYPE_POOL_SWIMMING) {
                                swimLaps = XiaomiWorkoutParser.parsePoolSwimLaps(raw)
                            } else {
                                details = XiaomiWorkoutParser.parseOutdoorDetails(raw)
                            }
                        }
                    }
                }
                if (summary != null || gps.isNotEmpty()) {
                    onWorkoutBundleReady(WorkoutBundle(ts, summary, gps, details, swimLaps))
                    synced++
                }
            }
            if (synced > 0) {
                onWorkoutBatchComplete(synced)
                _status.value = _status.value.copy(
                    workoutsSyncedCount = _status.value.workoutsSyncedCount + synced,
                    lastSyncEpochMs = System.currentTimeMillis()
                )
            }
            Log.i(
                TAG,
                "Workout sync complete: synced=$synced, fetchedSport=$fetchedSport, " +
                    "skippedArchived=$skippedArchived, ackedNonSport=$ackedNonSport"
            )
        } finally {
            todayListSignal = null
            pastListSignal = null
            runCatching { if (wakeLock?.isHeld == true) wakeLock.release() }
        }
    }

    private suspend fun handleInboundV2Bytes(
        bytes: ByteArray,
        authKey: ByteArray,
        sessionScope: CoroutineScope,
        sendRaw: suspend (ByteArray) -> Unit
    ) {
        val frames = parserV2.feed(bytes)
        for (frame in frames) {
            Log.i(TAG, "V2 RX type=${frame.packetType} seq=${frame.seq} len=${frame.payload.size} crcOk=${frame.crcOk}")
            if (!frame.crcOk) continue
            when (frame.packetType) {
                XiaomiPacketV2.TYPE_ACK -> {
                    pendingAckSeq.remove(frame.seq)?.complete(true)
                }
                XiaomiPacketV2.TYPE_SESSION_CONFIG -> {
                    sessionConfigSignal?.complete(true)
                }
                XiaomiPacketV2.TYPE_DATA -> {
                    sendRaw(XiaomiPacketV2.buildAck(frame.seq))
                    val rawBody = frame.dataBody
                    val body = if (frame.dataOpCode == XiaomiPacketV2.OP_SEND_ENCRYPTED) {
                        val keys = sessionKeys ?: continue
                        XiaomiCrypto.decryptV2(keys, rawBody)
                    } else rawBody

                    when (frame.dataChannel) {
                        XiaomiPacketV2.CHANNEL_PROTOBUF -> handleDecodedCommand(
                            XiaomiWireProto.decodeCommand(body),
                            authKey,
                            sessionScope,
                            sendRaw
                        )
                        XiaomiPacketV2.CHANNEL_ACTIVITY -> handleActivityChunk(body)
                    }
                }
            }
        }
    }

    private suspend fun handleDecodedCommand(
        cmd: XiaomiWireProto.DecodedCommand,
        authKey: ByteArray,
        sessionScope: CoroutineScope,
        sendRaw: suspend (ByteArray) -> Unit
    ) {
        Log.i(TAG, "V2 CMD type=${cmd.type} sub=${cmd.subtype} status=${cmd.status} bat=${cmd.batteryLevel} fw=${cmd.deviceFirmware}")
        when (cmd.type) {
            XiaomiWireProto.TYPE_AUTH -> {
                if (cmd.subtype == XiaomiWireProto.SUBTYPE_AUTH_NONCE) {
                    val pNonce = phoneNonce ?: return
                    val wNonce = cmd.deviceVerifyNonce ?: return
                    val wHmac = cmd.deviceVerifyHmac ?: return
                    val keys = XiaomiCrypto.deriveSessionKeys(authKey, pNonce, wNonce)
                    if (!XiaomiCrypto.verifyWatchHmac(keys, wNonce, pNonce, wHmac)) {
                        Log.w(TAG, "V2 Auth Step 2 watch HMAC mismatch")
                        authDoneSignal?.complete(false)
                        return
                    }
                    sessionKeys = keys
                    val confirmHmac = XiaomiCrypto.computePhoneConfirmHmac(keys, pNonce, wNonce)
                    val devProto = XiaomiWireProto.buildCompanionDevice(
                        platformType = 0, // Always Android (0) to unlock full watchface/mass capabilities
                        apiLevel = Build.VERSION.SDK_INT.toFloat(),
                        phoneModel = Build.MODEL,
                        region2 = Locale.getDefault().country.ifBlank { "RU" }.uppercase(Locale.US)
                    )
                    // Auth Step 3 CompanionDevice ALWAYS uses AES-128-CCM counter=0
                    val encDev = XiaomiCrypto.encryptCcm(keys.encryptionKey, keys.encryptionNonce, 0, devProto)
                    val step3 = XiaomiWireProto.buildAuthStep3(confirmHmac, encDev)
                    val step3Seq = nextSeq()
                    Log.i(TAG, "V2 Auth Step 3 sent seq=$step3Seq len=${step3.size}")
                    sendRaw(
                        XiaomiPacketV2.buildData(
                            seq = step3Seq,
                            channel = XiaomiPacketV2.CHANNEL_PROTOBUF,
                            encrypted = false,
                            body = step3
                        )
                    )
                } else if (cmd.subtype == XiaomiWireProto.SUBTYPE_AUTH_CONFIRM) {
                    if (cmd.authStep4Ok) {
                        encryptionReady = true
                        Log.i(TAG, "V2 Auth Step 4 OK — encrypted channel ready")
                        authDoneSignal?.complete(true)
                    } else {
                        Log.w(TAG, "V2 Auth Step 4 rejected by watch (status=${cmd.status})")
                        authDoneSignal?.complete(false)
                    }
                }
            }
            XiaomiWireProto.TYPE_SYSTEM -> {
                if (cmd.batteryLevel != null) {
                    _status.value = _status.value.copy(batteryPct = cmd.batteryLevel)
                }
                if (cmd.deviceFirmware != null || cmd.deviceModel != null) {
                    _status.value = _status.value.copy(
                        firmware = cmd.deviceFirmware ?: _status.value.firmware,
                        deviceName = cmd.deviceModel ?: _status.value.deviceName
                    )
                }
                when (cmd.subtype) {
                    XiaomiWireProto.SUBTYPE_FIND_PHONE -> {
                        val code = cmd.findPhoneCode ?: return
                        callbacks.onFindPhone(start = code == 0)
                    }
                    XiaomiWireProto.SUBTYPE_SILENT_GET -> {
                        sendEncryptedCommand(
                            XiaomiWireProto.buildPhoneSilentModeSet(callbacks.isPhoneSilentMode()),
                            sendRaw
                        )
                        Log.i(TAG, "V2 replied phone silent mode=${callbacks.isPhoneSilentMode()}")
                    }
                    XiaomiWireProto.SUBTYPE_SILENT_SET_FROM_WATCH -> {
                        cmd.silentModeFromWatch?.let { callbacks.onSilentModeFromWatch(it) }
                    }
                }
            }
            XiaomiWireProto.TYPE_WATCHFACE -> {
                when (cmd.subtype) {
                    XiaomiWireProto.SUBTYPE_WF_LIST -> {
                        _watchfaces.value = cmd.watchfaces
                        val summary = cmd.watchfaces.joinToString { "${it.id}(${it.name},act=${it.active},del=${it.canDelete})" }
                        Log.i(TAG, "V2 WATCHFACES count=${cmd.watchfaces.size} [$summary]")
                    }
                    XiaomiWireProto.SUBTYPE_WF_INSTALL -> {
                        Log.i(TAG, "V2 WF_INSTALL_RESP status=${cmd.watchfaceInstallStatus} rawHex=${cmd.rawPayloadHex}")
                        cmd.watchfaceInstallStatus?.let { watchfaceInstallSignal?.complete(it) }
                    }
                    XiaomiWireProto.SUBTYPE_WF_DELETE -> {
                        sendEncryptedCommand(XiaomiWireProto.buildWatchfaceListGet(), sendRaw)
                    }
                    else -> {
                        Log.i(TAG, "V2 WF_OTHER sub=${cmd.subtype} status=${cmd.watchfaceInstallStatus} rawHex=${cmd.rawPayloadHex}")
                    }
                }
            }
            XiaomiWireProto.TYPE_DATA_UPLOAD -> {
                if (cmd.subtype == XiaomiWireProto.SUBTYPE_UPLOAD_START) {
                    cmd.dataUploadAck?.let { dataUploadAckSignal?.complete(it) }
                }
            }
            XiaomiWireProto.TYPE_NOTIFICATION -> {
                when (cmd.subtype) {
                    XiaomiWireProto.SUBTYPE_NOTIF_DISMISS -> {
                        cmd.dismissTargets.forEach { callbacks.onDismissNotification(it.id, it.pkg, it.key) }
                    }
                    XiaomiWireProto.SUBTYPE_CALL_REJECT -> callbacks.onCallReject()
                    XiaomiWireProto.SUBTYPE_CALL_IGNORE -> callbacks.onCallIgnore()
                }
            }
            XiaomiWireProto.TYPE_MUSIC -> {
                when (cmd.subtype) {
                    XiaomiWireProto.SUBTYPE_MUSIC_GET -> callbacks.onMusicRequested()
                    XiaomiWireProto.SUBTYPE_MUSIC_BUTTON -> {
                        cmd.mediaKey?.let { callbacks.onMediaButton(it, cmd.mediaVolume) }
                    }
                }
            }
            XiaomiWireProto.TYPE_PHONEBOOK -> {
                if (cmd.subtype == XiaomiWireProto.SUBTYPE_CONTACT_GET) {
                    val number = cmd.requestedPhoneNumber.orEmpty()
                    if (number.isNotBlank()) {
                        val name = callbacks.onLookupContact(number) ?: number
                        sendEncryptedCommand(XiaomiWireProto.buildContactResponse(name, number), sendRaw)
                    }
                }
            }
            XiaomiWireProto.TYPE_SCHEDULE -> {
                when (cmd.subtype) {
                    XiaomiWireProto.SUBTYPE_ALARMS_GET -> {
                        _watchAlarms.value = cmd.alarms
                        Log.i(TAG, "V2 ALARMS count=${cmd.alarms.size}")
                        sessionScope.launch {
                            runCatching { callbacks.onWatchAlarmsReceived(cmd.alarms) }
                                .onFailure { Log.w(TAG, "Watch alarms reconcile failed: ${it.message}") }
                        }
                    }
                    XiaomiWireProto.SUBTYPE_REMINDERS_GET -> {
                        _watchReminders.value = cmd.reminders
                        Log.i(TAG, "V2 REMINDERS count=${cmd.reminders.size}")
                        sessionScope.launch {
                            runCatching { callbacks.onWatchRemindersReceived(cmd.reminders) }
                                .onFailure { Log.w(TAG, "Watch reminders reconcile failed: ${it.message}") }
                        }
                    }
                    XiaomiWireProto.SUBTYPE_WORLD_CLOCKS_GET -> {
                        _watchWorldClocks.value = cmd.worldClocks
                        Log.i(TAG, "V2 WORLD_CLOCKS count=${cmd.worldClocks.size}")
                    }
                    XiaomiWireProto.SUBTYPE_ALARM_CREATE,
                    XiaomiWireProto.SUBTYPE_ALARM_EDIT,
                    XiaomiWireProto.SUBTYPE_ALARM_DELETE -> {
                        sendEncryptedCommand(XiaomiWireProto.buildAlarmsGet(), sendRaw)
                    }
                    XiaomiWireProto.SUBTYPE_REMINDER_CREATE,
                    XiaomiWireProto.SUBTYPE_REMINDER_EDIT,
                    XiaomiWireProto.SUBTYPE_REMINDER_DELETE -> {
                        sendEncryptedCommand(XiaomiWireProto.buildRemindersGet(), sendRaw)
                    }
                }
            }
            XiaomiWireProto.TYPE_HEALTH -> {
                val parsedIds = cmd.activityFileIdsBytes?.let { rawIds ->
                    val parsed = XiaomiWorkoutParser.ActivityFileId.parseList(rawIds)
                    val summaryStr = parsed.joinToString(",") {
                        "t=${it.type}/s=0x${it.subtype.toString(16)}/d=${it.detailType}/v=${it.version}/ts=${it.timestampSec}"
                    }
                    Log.i(TAG, "V2 HEALTH sub=${cmd.subtype} fileIds=${parsed.size} (rawLen=${rawIds.size}): [$summaryStr]")
                    parsed
                } ?: run {
                    if (cmd.subtype == XiaomiWireProto.SUBTYPE_ACTIVITY_FETCH_TODAY ||
                        cmd.subtype == XiaomiWireProto.SUBTYPE_ACTIVITY_FETCH_PAST
                    ) {
                        Log.i(TAG, "V2 HEALTH sub=${cmd.subtype} fileIds=EMPTY rawHex=${cmd.rawPayloadHex}")
                    }
                    emptyList()
                }
                when (cmd.subtype) {
                    XiaomiWireProto.SUBTYPE_ACTIVITY_FETCH_TODAY -> todayListSignal?.complete(parsedIds)
                    XiaomiWireProto.SUBTYPE_ACTIVITY_FETCH_PAST -> pastListSignal?.complete(parsedIds)
                    XiaomiWireProto.SUBTYPE_WORKOUT_OPEN -> {
                        if (callbacks.getGpsAssistEnabled()) {
                            val fixNotified = AtomicBoolean(false)
                            val ok = callbacks.onStartWorkoutGps { tsSec, lat, lon, alt, speed, bearing ->
                                // Match Gadgetbridge: send WorkoutOpenReply(gpsAccuracy=2 HIGH) ONLY once real satellite GPS fix is acquired!
                                if (fixNotified.compareAndSet(false, true)) {
                                    sendCommandAsync(
                                        XiaomiWireProto.buildWorkoutOpenReply(code = 0, selectedVersion = 2, gpsAccuracy = 2)
                                    )
                                }
                                sendCommandAsync(XiaomiWireProto.buildWorkoutLocation(tsSec, lat, lon, alt, speed, bearing))
                            }
                            _runningGpsActive.value = ok
                            if (!ok) {
                                sendEncryptedCommand(
                                    XiaomiWireProto.buildWorkoutOpenReply(code = 0, selectedVersion = 2, gpsAccuracy = 0),
                                    sendRaw
                                )
                            }
                            Log.i(TAG, "V2 WORKOUT_OPEN sport=${cmd.workoutOpenSport} gpsAssist=$ok")
                        }
                    }
                    XiaomiWireProto.SUBTYPE_WORKOUT_STATUS,
                    XiaomiWireProto.SUBTYPE_WORKOUT_STATUS_V2 -> {
                        Log.i(TAG, "V2 WORKOUT_STATUS sub=${cmd.subtype} status=${cmd.workoutStatus} rawHex=${cmd.rawPayloadHex}")
                        if (cmd.workoutStatus == 3) { // finished
                            callbacks.onStopWorkoutGps()
                            _runningGpsActive.value = false
                            sessionScope.launch { pullNewWorkouts(ackDelete = true, sendRaw = sendRaw) }
                        }
                    }
                }
            }
            XiaomiWireProto.TYPE_WEATHER -> {
                Log.i(TAG, "V2 WEATHER sub=${cmd.subtype} status=${cmd.status}")
                if (cmd.subtype == XiaomiWireProto.SUBTYPE_WEATHER_REQUEST &&
                    (System.currentTimeMillis() - sessionReadyAtMs) > 10_000L
                ) {
                    sessionScope.launch {
                        pushWeatherToWatch(forceRefresh = true, sendRaw = sendRaw, minIntervalMs = 15_000L)
                    }
                }
            }
            XiaomiWireProto.TYPE_GNSS -> {
                Log.i(TAG, "V2 GNSS sub=${cmd.subtype} status=${cmd.status} rawHex=${cmd.rawPayloadHex}")
                _lastGnssRawHex.value = cmd.rawPayloadHex
            }
        }
    }

    private fun handleActivityChunk(chunk: ByteArray) {
        if (chunk.size < 4) return
        val bb = ByteBuffer.wrap(chunk, 0, 4).order(ByteOrder.LITTLE_ENDIAN)
        val total = bb.short.toInt() and 0xFFFF
        val num = bb.short.toInt() and 0xFFFF
        synchronized(chunkLock) {
            lastChunkRxMs = System.currentTimeMillis()
            if (num == 1) {
                activityChunkBuffer.reset()
                expectedTotalChunks = total
                expectedNextChunk = 1
            }
            if (num != expectedNextChunk) {
                Log.w(TAG, "Ignoring duplicate/out-of-order activity chunk num=$num expected=$expectedNextChunk total=$total")
                return
            }
            activityChunkBuffer.write(chunk, 4, chunk.size - 4)
            expectedNextChunk++
            if (expectedTotalChunks > 0 && expectedNextChunk > expectedTotalChunks) {
                currentFileSignal?.complete(activityChunkBuffer.toByteArray())
            }
        }
    }

    private fun acquireSyncWakeLock(tag: String, timeoutMs: Long): PowerManager.WakeLock? = runCatching {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, tag)?.apply {
            setReferenceCounted(false)
            acquire(timeoutMs)
        }
    }.getOrNull()

    private fun archiveFileFor(fileId: XiaomiWorkoutParser.ActivityFileId): File {
        val fname = "xiaomi_${fileId.timestampSec}_s${fileId.subtype}_d${fileId.detailType}_v${fileId.version}.bin"
        return File(rawArchiveDir, fname)
    }

    private suspend fun sendEncryptedCommand(protoBytes: ByteArray, sendRaw: suspend (ByteArray) -> Unit) {
        val keys = sessionKeys ?: return
        val enc = XiaomiCrypto.encryptV2(keys, protoBytes)
        sendRaw(
            XiaomiPacketV2.buildData(
                seq = nextSeq(),
                channel = XiaomiPacketV2.CHANNEL_PROTOBUF,
                encrypted = true,
                body = enc
            )
        )
    }

    private fun persistRawBin(fileId: XiaomiWorkoutParser.ActivityFileId, raw: ByteArray) {
        try {
            if (!rawArchiveDir.exists()) rawArchiveDir.mkdirs()
            archiveFileFor(fileId).writeBytes(raw)
        } catch (e: Exception) {
            Log.w(TAG, "Raw bin archive failed: ${e.message}")
        }
    }

    private fun nextSeq(): Int = txSeq.getAndIncrement() and 0xFF

    private fun sendCommandAsync(protoBytes: ByteArray) {
        val send = activeSendRaw ?: return
        if (!encryptionReady) return
        scope.launch {
            runCatching { sendEncryptedCommand(protoBytes, send) }
        }
    }

    // ── Public Watch Companion Controls (#1–#11) ─────────────────────────────

    fun sendNotification(
        id: Int,
        pkg: String,
        appName: String,
        title: String,
        body: String,
        key: String,
        isCall: Boolean,
        timestampMs: Long
    ) = sendCommandAsync(
        XiaomiWireProto.buildNotificationSend(id, pkg, appName, title, body, key, isCall, timestampMs)
    )

    fun dismissNotification(id: Int, pkg: String, key: String) =
        sendCommandAsync(XiaomiWireProto.buildNotificationDismiss(id, pkg, key))

    fun setScreenOnOnNotifications(enabled: Boolean) =
        sendCommandAsync(XiaomiWireProto.buildScreenOnOnNotifications(enabled))

    fun sendMusicInfo(state: Int, volume: Int, track: String, artist: String, positionSec: Int, durationSec: Int) =
        sendCommandAsync(XiaomiWireProto.buildMusicInfo(state, volume, track, artist, positionSec, durationSec))

    fun findWatch(start: Boolean) = sendCommandAsync(XiaomiWireProto.buildFindWatch(start))

    fun setCameraRemote(enabled: Boolean) = sendCommandAsync(XiaomiWireProto.buildCameraRemoteSet(enabled))

    fun setDnd(enabled: Boolean) = sendCommandAsync(XiaomiWireProto.buildDndSet(enabled))

    fun setDndSync(enabled: Boolean) = sendCommandAsync(XiaomiWireProto.buildDndSyncMiscSet(enabled))

    fun setPhoneSilent(silent: Boolean) = sendCommandAsync(XiaomiWireProto.buildPhoneSilentModeSet(silent))

    fun setSleepMode(enabled: Boolean, startH: Int, startM: Int, endH: Int, endM: Int) =
        sendCommandAsync(XiaomiWireProto.buildSleepModeSet(enabled, startH, startM, endH, endM))

    fun syncCalendar(events: List<XiaomiWireProto.WatchCalendarEvent>, disabled: Boolean = false) =
        sendCommandAsync(XiaomiWireProto.buildCalendarSync(events, disabled))

    fun syncContacts(contacts: List<XiaomiWireProto.ContactEntry>) =
        sendCommandAsync(XiaomiWireProto.buildContactListSet(contacts))

    fun requestWatchfaces() = sendCommandAsync(XiaomiWireProto.buildWatchfaceListGet())

    fun activateWatchface(id: String) = sendCommandAsync(XiaomiWireProto.buildWatchfaceSet(id))

    fun deleteWatchface(id: String) = sendCommandAsync(XiaomiWireProto.buildWatchfaceDelete(id))

    fun requestAlarms() = sendCommandAsync(XiaomiWireProto.buildAlarmsGet())

    fun createWatchAlarm(
        hour: Int,
        minute: Int,
        repeatMode: Int = 1,
        repeatFlags: Int = 0,
        enabled: Boolean = true,
        smart: Int = 2
    ) = sendCommandAsync(XiaomiWireProto.buildAlarmCreate(hour, minute, repeatMode, repeatFlags, enabled, smart))

    fun editWatchAlarm(alarm: XiaomiWireProto.WatchAlarm) =
        sendCommandAsync(XiaomiWireProto.buildAlarmEdit(alarm))

    fun toggleWatchAlarm(alarm: XiaomiWireProto.WatchAlarm, enabled: Boolean) =
        sendCommandAsync(XiaomiWireProto.buildAlarmEdit(alarm.copy(enabled = enabled)))

    fun deleteWatchAlarm(id: Int) = sendCommandAsync(XiaomiWireProto.buildAlarmDelete(listOf(id)))

    fun deleteWatchAlarms(ids: List<Int>) {
        if (ids.isNotEmpty()) sendCommandAsync(XiaomiWireProto.buildAlarmDelete(ids))
    }

    fun isConnected(): Boolean = encryptionReady && activeSendRaw != null

    fun requestReminders() = sendCommandAsync(XiaomiWireProto.buildRemindersGet())

    fun createWatchReminder(year: Int, month: Int, day: Int, hour: Int, minute: Int, title: String) =
        sendCommandAsync(XiaomiWireProto.buildReminderCreate(year, month, day, hour, minute, title))

    fun editWatchReminder(id: Int, year: Int, month: Int, day: Int, hour: Int, minute: Int, title: String) =
        sendCommandAsync(XiaomiWireProto.buildReminderEdit(id, year, month, day, hour, minute, title))

    fun deleteWatchReminder(id: Int) = sendCommandAsync(XiaomiWireProto.buildReminderDelete(listOf(id)))

    fun deleteWatchReminders(ids: List<Int>) {
        if (ids.isNotEmpty()) sendCommandAsync(XiaomiWireProto.buildReminderDelete(ids))
    }

    fun applyRemoteWatchSettings(
        raiseMode: Int,
        raiseStartH: Int,
        raiseStartM: Int,
        raiseEndH: Int,
        raiseEndM: Int,
        hrIntervalMin: Int,
        hrHighAlert: Int,
        hrLowAlert: Int,
        spo2Mode: Int,
        stressAllDay: Boolean,
        standingEnabled: Boolean,
        heightCm: Int,
        weightKg: Float = callbacks.getUserWeightKg(),
        maxHr: Int,
        stepGoal: Int,
        calorieGoal: Int,
        standingGoal: Int
    ) {
        val send = activeSendRaw ?: return
        if (!encryptionReady) return
        scope.launch {
            runCatching {
                sendEncryptedCommand(XiaomiWireProto.buildRaiseToWakeSet(raiseMode, raiseStartH, raiseStartM, raiseEndH, raiseEndM), send)
                delay(80)
                val hrDisabled = hrIntervalMin < 0
                sendEncryptedCommand(XiaomiWireProto.buildHeartRateConfigSet(hrDisabled, hrIntervalMin.coerceAtLeast(0), hrHighAlert, hrLowAlert), send)
                delay(80)
                sendEncryptedCommand(XiaomiWireProto.buildSpo2ConfigSet(spo2Mode, 90), send)
                delay(80)
                sendEncryptedCommand(XiaomiWireProto.buildStressConfigSet(stressAllDay, relaxReminder = false), send)
                delay(80)
                sendEncryptedCommand(XiaomiWireProto.buildStandingReminderSet(standingEnabled), send)
                delay(80)
                sendEncryptedCommand(XiaomiWireProto.buildUserInfoGoals(heightCm, weightKg.coerceIn(30f, 220f), maxHr, stepGoal, calorieGoal, standingGoal), send)
            }
        }
    }

    /**
     * Installs a `5A A5 34 12` (.bin / .face) watchface via DataUpload (type=16) over plaintext CHANNEL_DATA.
     */
    fun installWatchface(bytes: ByteArray) {
        val send = activeSendRaw ?: run {
            _uploadError.value = "Часы не подключены"
            return
        }
        if (!encryptionReady) {
            _uploadError.value = "Канал шифрования ещё не готов"
            return
        }
        scope.launch {
            uploadMutex.withLock {
                val wakeLock = acquireSyncWakeLock("takt:redmi_watchface", 120_000L)
                _uploadError.value = null
                _uploadProgressPct.value = 0
                val parsed = XiaomiWatchfaceBinaryParser.parse(bytes).getOrElse { err ->
                    runCatching { if (wakeLock?.isHeld == true) wakeLock.release() }
                    _uploadError.value = err.message ?: "Неверный файл циферблата"
                    _uploadProgressPct.value = null
                    return@withLock
                }

                try {
                    runCatching {
                    watchfaceInstallSignal = CompletableDeferred()
                    Log.i(TAG, "V2 WF_INSTALL_REQ id=${parsed.id} size=${bytes.size} transport=${_status.value.transport} ver=65536")
                    sendEncryptedCommand(XiaomiWireProto.buildWatchfaceInstallStart(parsed.id, bytes.size, versionCode = 65536L), send)
                    var wfStatus = withTimeoutOrNull(8_000) { watchfaceInstallSignal?.await() } ?: -1
                    if (wfStatus == 6) {
                        // Retry once without version_code (legacy Gadgetbridge PrepareInfo) in case firmware rejects field 3
                        watchfaceInstallSignal = CompletableDeferred()
                        Log.i(TAG, "V2 WF_INSTALL_RETRY id=${parsed.id} size=${bytes.size} ver=null")
                        sendEncryptedCommand(XiaomiWireProto.buildWatchfaceInstallStart(parsed.id, bytes.size, versionCode = null), send)
                        wfStatus = withTimeoutOrNull(8_000) { watchfaceInstallSignal?.await() } ?: -1
                    }
                    if (wfStatus != 0) {
                        error("Часы отклонили установку: ${XiaomiWireProto.prepareStatusName(wfStatus)} ($wfStatus)")
                    }

                    val md5 = MessageDigest.getInstance("MD5").digest(bytes)
                    dataUploadAckSignal = CompletableDeferred()
                    sendEncryptedCommand(XiaomiWireProto.buildDataUploadRequest(type = 16, md5 = md5, sizeBytes = bytes.size), send)
                    val ack = withTimeoutOrNull(8_000) { dataUploadAckSignal?.await() }
                        ?: error("Нет ответа DataUploadAck от часов")
                    if (ack.errno != 0) {
                        error("Ошибка старта загрузки (errno=${ack.errno})")
                    }

                    val resumePos = ack.resumePosition.coerceIn(0, bytes.size)
                    val bodyLen = 2 + 16 + 4 + (bytes.size - resumePos)
                    val buf1 = ByteBuffer.allocate(bodyLen).order(ByteOrder.LITTLE_ENDIAN).apply {
                        put(0x00)
                        put(16.toByte())
                        put(md5)
                        putInt(bytes.size)
                        put(bytes, resumePos, bytes.size - resumePos)
                    }.array()
                    val crc = CRC32().apply { update(buf1) }.value.toInt()
                    val fullPayload = ByteBuffer.allocate(buf1.size + 4).order(ByteOrder.LITTLE_ENDIAN).apply {
                        put(buf1)
                        putInt(crc)
                    }.array()

                    // MiWearPacket body = Channel(1) + Op(1) + totalParts(2) + partNum(2) + fragment
                    val partSize = (ack.chunkSize - 6).coerceIn(256, 4090)
                    val totalParts = ((fullPayload.size + partSize - 1) / partSize).coerceAtLeast(1)

                    for (partIdx in 0 until totalParts) {
                        val start = partIdx * partSize
                        val end = minOf(start + partSize, fullPayload.size)
                        val partNum = partIdx + 1
                        val chunk = ByteBuffer.allocate(4 + (end - start)).order(ByteOrder.LITTLE_ENDIAN).apply {
                            putShort(totalParts.toShort())
                            putShort(partNum.toShort())
                            put(fullPayload, start, end - start)
                        }.array()
                        val seq = nextSeq()
                        val ackWaiter = CompletableDeferred<Boolean>()
                        pendingAckSeq[seq] = ackWaiter
                        // CRITICAL: CHANNEL_DATA (2) MUST use encrypted = false (OP_SEND_PLAINTEXT)!
                        send(
                            XiaomiPacketV2.buildData(
                                seq = seq,
                                channel = XiaomiPacketV2.CHANNEL_DATA,
                                encrypted = false,
                                body = chunk
                            )
                        )
                        val acked = withTimeoutOrNull(4_000) { ackWaiter.await() } ?: false
                        pendingAckSeq.remove(seq)
                        if (!acked) error("Таймаут подтверждения части $partNum/$totalParts")
                        _uploadProgressPct.value = ((partNum * 100) / totalParts).coerceIn(1, 100)
                    }

                    delay(300)
                    sendEncryptedCommand(XiaomiWireProto.buildWatchfaceSet(parsed.id), send)
                    delay(200)
                    sendEncryptedCommand(XiaomiWireProto.buildWatchfaceListGet(), send)
                    _uploadProgressPct.value = null
                    Log.i(TAG, "V2 WATCHFACE installed: id=${parsed.id} name=${parsed.name} bytes=${bytes.size}")
                }.onFailure { err ->
                    _uploadError.value = err.message ?: "Ошибка установки циферблата"
                    _uploadProgressPct.value = null
                    Log.w(TAG, "V2 WATCHFACE install failed: ${err.message}")
                }
                } finally {
                    runCatching { if (wakeLock?.isHeld == true) wakeLock.release() }
                }
            }
        }
    }

    /** Re-parses and re-ingests all archived raw workout `.bin` bundles from disk (used after parser/sanitizer upgrades). */
    suspend fun reingestArchivedWorkouts(): Int = workoutSyncMutex.withLock {
        val files = rawArchiveDir.listFiles { _, name ->
            name.startsWith("xiaomi_") && name.endsWith(".bin")
        } ?: return@withLock 0
        val grouped = LinkedHashMap<Long, MutableList<ByteArray>>()
        for (f in files) {
            val raw = runCatching { f.readBytes() }.getOrNull() ?: continue
            if (!XiaomiWorkoutParser.verifyFileCrc32(raw)) continue
            val id = runCatching { XiaomiWorkoutParser.ActivityFileId.parse(raw, 0) }.getOrNull() ?: continue
            if (!id.isSport) continue
            grouped.getOrPut(id.timestampSec) { mutableListOf() }.add(raw)
        }
        var count = 0
        for ((ts, allFiles) in grouped) {
            var summary: XiaomiWorkoutParser.ParsedWorkoutSummary? = null
            var gps: List<XiaomiWorkoutParser.GpsPoint> = emptyList()
            var details: List<XiaomiWorkoutParser.DetailSecond> = emptyList()
            var swimLaps: List<XiaomiWorkoutParser.SwimLap> = emptyList()
            for (raw in allFiles) {
                val id = XiaomiWorkoutParser.ActivityFileId.parse(raw, 0)
                when (id.detailType) {
                    XiaomiWorkoutParser.DETAIL_SUMMARY -> summary = XiaomiWorkoutParser.parseSummary(raw)
                    XiaomiWorkoutParser.DETAIL_GPS_TRACK -> gps = XiaomiWorkoutParser.parseGpsTrack(raw)
                    XiaomiWorkoutParser.DETAIL_DETAILS -> {
                        if (id.subtype == XiaomiWorkoutParser.SUBTYPE_POOL_SWIMMING) {
                            swimLaps = XiaomiWorkoutParser.parsePoolSwimLaps(raw)
                        } else {
                            details = XiaomiWorkoutParser.parseOutdoorDetails(raw)
                        }
                    }
                }
            }
            if (summary != null || gps.isNotEmpty()) {
                onWorkoutBundleReady(WorkoutBundle(ts, summary, gps, details, swimLaps))
                count++
            }
        }
        if (count > 0) {
            onWorkoutBatchComplete(count)
            Log.i(TAG, "Re-ingested $count archived Redmi workouts from disk")
        }
        count
    }

    /** Manual or city-change weather push triggered from UI/ViewModel. */
    fun pushWeatherNow(forceRefresh: Boolean = true) {
        val send = activeSendRaw ?: return
        if (!encryptionReady) return
        scope.launch {
            pushWeatherToWatch(forceRefresh = forceRefresh, sendRaw = send, minIntervalMs = 0L)
        }
    }

    private suspend fun pushWeatherToWatch(
        forceRefresh: Boolean,
        sendRaw: suspend (ByteArray) -> Unit,
        minIntervalMs: Long = 10_000L
    ) = weatherPushMutex.withLock {
        val provider = weatherProvider ?: return@withLock
        if (!encryptionReady) return@withLock
        val now = System.currentTimeMillis()
        if (minIntervalMs > 0L && (now - lastWeatherPushMs) < minIntervalMs) {
            return@withLock
        }
        val snap = runCatching { provider.invoke(forceRefresh) }
            .onFailure { Log.w(TAG, "Weather provider failed: ${it.message}") }
            .getOrNull() ?: return@withLock

        runCatching {
            sendEncryptedCommand(XiaomiWireProto.buildWeatherAddLocation(snap.locationKey, snap.locationName), sendRaw)
            delay(100)
            sendEncryptedCommand(XiaomiWireProto.buildWeatherSetLocations(snap.locationKey, snap.locationName), sendRaw)
            delay(100)
            sendEncryptedCommand(XiaomiWireProto.buildWeatherCurrent(snap), sendRaw)
            delay(100)
            if (snap.daily.isNotEmpty()) {
                sendEncryptedCommand(XiaomiWireProto.buildWeatherDailyForecast(snap), sendRaw)
                delay(100)
            }
            if (snap.hourly.isNotEmpty()) {
                sendEncryptedCommand(XiaomiWireProto.buildWeatherHourlyForecast(snap), sendRaw)
            }
            val pushedAt = System.currentTimeMillis()
            lastWeatherPushMs = pushedAt
            val tempSign = if (snap.currentTempC > 0) "+" else ""
            _status.value = _status.value.copy(
                weatherSummary = "${snap.locationName} · $tempSign${snap.currentTempC}°C",
                lastWeatherSyncEpochMs = pushedAt
            )
            Log.i(
                TAG,
                "V2 WEATHER pushed: ${snap.locationName} $tempSign${snap.currentTempC}°C " +
                    "(daily=${snap.daily.size}, hourly=${snap.hourly.size})"
            )
        }.onFailure {
            Log.w(TAG, "V2 WEATHER send failed: ${it.message}")
        }
    }

    private fun resetSessionState() {
        parserV2.reset()
        txSeq.set(0)
        sessionKeys = null
        phoneNonce = null
        encryptionReady = false
        activeSendRaw = null
        lastWeatherPushMs = 0L
        sessionReadyAtMs = 0L
        pendingAckSeq.clear()
        pendingWorkouts.clear()
        todayListSignal = null
        pastListSignal = null
    }

    private fun closeTransports(
        expectedSocket: BluetoothSocket? = null,
        expectedGatt: BluetoothGatt? = null
    ) {
        val isFullDisconnect = expectedSocket == null && expectedGatt == null
        val ownsActiveSocket = expectedSocket != null && sppSocket === expectedSocket
        val ownsActiveGatt = expectedGatt != null && gatt === expectedGatt
        if (!isFullDisconnect && !ownsActiveSocket && !ownsActiveGatt) {
            return
        }
        activeSendRaw = null
        encryptionReady = false
        callbacks.onStopWorkoutGps()
        _runningGpsActive.value = false
        pendingAckSeq.values.forEach { it.complete(false) }
        pendingAckSeq.clear()
        if (isFullDisconnect || ownsActiveSocket) {
            try { sppSocket?.close() } catch (_: Exception) {}
            sppSocket = null
        }
        if (isFullDisconnect || ownsActiveGatt) {
            try { gatt?.close() } catch (_: Exception) {}
            gatt = null
            bleTxChar = null
        }
    }
}
