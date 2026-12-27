package dev.takt.app.protocol.omron

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager
import android.util.Log
import dev.takt.app.protocol.BleDiagLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Native Android BLE GATT client for Omron M7 Intelli IT (`HEM-7361T` and `HEM-7380T1`).
 *
 * Zero-button 24/7 hands-free architecture:
 *  - Parks a hardware-level `connectGatt(autoConnect = true)` watcher inside Android's BLE controller
 *    Accept List (0% CPU/battery while monitor sleeps).
 *  - The millisecond the Omron M7 finishes a single or built-in 3× (AFib) measurement and turns on its
 *    post-measurement BLE broadcast — even with the phone locked in your pocket — the controller connects
 *    in <300 ms, unlocks EEPROM, pulls all new readings, syncs the monitor clock, disconnects, and re-parks.
 *  - Supports HEM-7361T (`ecbe3980-...`), HEM-7380T1 (`0xFE4A`), and standard SIG `0x1810` (`0x2A35`).
 */
@SuppressLint("MissingPermission")
class OmronBpGattClient(
    private val context: Context,
    private val getLastSlot: (userSlot: Int) -> Int = { -1 },
    private val setLastSlot: (userSlot: Int, slot: Int) -> Unit = { _, _ -> },
    private val onRecordsReceived: suspend (records: List<OmronBpProtocol.RawBpRecord>, modelName: String?) -> Int
) {
    enum class State { IDLE, CONNECTING, PAIRING, SYNCING, CONNECTED, ERROR }

    data class Status(
        val state: State = State.IDLE,
        val boundMac: String = "",
        val modelName: String = "Omron M7 Intelli IT",
        val batteryPct: Int? = null,
        val lastSyncEpochMs: Long? = null,
        val lastSyncedCount: Int = 0,
        val lastMessage: String? = null,
        val lastError: String? = null
    )

    companion object {
        private const val TAG = "TaktOmronBp"
        private const val DEFAULT_UNLOCK_KEY_HEX = "deadbeaf12341234deadbeaf12341234"
        private const val REARM_AFTER_SYNC_MS = 20_000L
        private const val REARM_AFTER_DISCONNECT_MS = 5_000L
    }

    private class GattSessionBridge {
        val connectedSignal = CompletableDeferred<Boolean>()
        val servicesSignal = CompletableDeferred<Boolean>()
        val discoveryTriggered = AtomicBoolean(false)
        val linkDisconnected = AtomicBoolean(false)
        @Volatile var descriptorSignal: CompletableDeferred<Boolean>? = null
        @Volatile var writeSignal: CompletableDeferred<Boolean>? = null
        @Volatile var readSignal: CompletableDeferred<ByteArray?>? = null
        private val queues = mutableMapOf<UUID, Channel<ByteArray>>()
        val standard2a35Records = mutableListOf<OmronBpProtocol.RawBpRecord>()

        fun queueFor(u: UUID): Channel<ByteArray> = synchronized(queues) {
            queues.getOrPut(u) { Channel(capacity = Channel.UNLIMITED) }
        }

        fun abortAllOnDisconnect() {
            linkDisconnected.set(true)
            if (!connectedSignal.isCompleted) connectedSignal.complete(false)
            if (!servicesSignal.isCompleted) servicesSignal.complete(false)
            descriptorSignal?.let { if (!it.isCompleted) it.complete(false) }
            writeSignal?.let { if (!it.isCompleted) it.complete(false) }
            readSignal?.let { if (!it.isCompleted) it.complete(null) }
            synchronized(queues) {
                queues.values.forEach { ch -> runCatching { ch.close() } }
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val syncMutex = Mutex()
    private val syncInFlight = AtomicBoolean(false)
    private val watcherLock = Any()
    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()

    @Volatile private var lastAttemptMs: Long = 0L
    @Volatile private var lastSuccessMs: Long = 0L
    @Volatile private var activeSyncJob: Job? = null

    suspend fun awaitActiveSync(timeoutMs: Long = 8_000L) {
        val job = activeSyncJob ?: return
        withTimeoutOrNull(timeoutMs) { job.join() }
    }

    // Hardware Accept-List background auto-connect state
    @Volatile private var watcherEnabled: Boolean = false
    @Volatile private var watcherAdapter: BluetoothAdapter? = null
    @Volatile private var watcherMac: String = ""
    @Volatile private var watcherKeyHex: String = DEFAULT_UNLOCK_KEY_HEX
    @Volatile private var watcherUserSlot: Int = 1
    @Volatile private var watcherGatt: BluetoothGatt? = null
    private var rearmJob: Job? = null

    /**
     * Park an OS hardware `autoConnect = true` GATT listener for the paired Omron M7.
     * Fires within <300ms whenever the monitor finishes a measurement (even when screen is off).
     */
    fun ensureBackgroundAutoConnect(
        adapter: BluetoothAdapter,
        macAddress: String,
        unlockKeyHex: String,
        userSlotFilter: Int = 1
    ) {
        val cleanMac = macAddress.trim().uppercase()
        if (cleanMac.isBlank() || !adapter.isEnabled) return
        synchronized(watcherLock) {
            val changed = watcherMac != cleanMac
            watcherAdapter = adapter
            watcherMac = cleanMac
            watcherKeyHex = unlockKeyHex.ifBlank { DEFAULT_UNLOCK_KEY_HEX }
            watcherUserSlot = userSlotFilter
            watcherEnabled = true
            if (changed) {
                closeWatcherGattLocked()
            }
            if (watcherGatt == null && !syncMutex.isLocked && !syncInFlight.get() && rearmJob?.isActive != true) {
                parkWatcherLocked()
            }
        }
    }

    fun stopBackgroundWatcher() {
        synchronized(watcherLock) {
            watcherEnabled = false
            rearmJob?.cancel()
            rearmJob = null
            closeWatcherGattLocked()
        }
    }

    private fun pauseWatcherForDirectSync() {
        synchronized(watcherLock) {
            rearmJob?.cancel()
            rearmJob = null
            closeWatcherGattLocked()
        }
    }

    private fun scheduleWatcherRearm(delayMs: Long) {
        synchronized(watcherLock) {
            if (!watcherEnabled) return
            rearmJob?.cancel()
            rearmJob = scope.launch {
                delay(delayMs)
                synchronized(watcherLock) {
                    if (watcherEnabled && watcherGatt == null && !syncMutex.isLocked && !syncInFlight.get()) {
                        parkWatcherLocked()
                    }
                }
            }
        }
    }

    private fun closeWatcherGattLocked() {
        val g = watcherGatt
        watcherGatt = null
        if (g != null) {
            runCatching { g.disconnect() }
            runCatching { g.close() }
        }
    }

    private fun parkWatcherLocked() {
        val adapter = watcherAdapter ?: return
        val mac = watcherMac
        if (!adapter.isEnabled || mac.isBlank()) return
        val device = runCatching { adapter.getRemoteDevice(mac) }.getOrNull() ?: return

        val bridge = GattSessionBridge()
        val claimed = AtomicBoolean(false)

        val cb = buildGattCallback(
            bridge = bridge,
            onAutoConnected = { connectedGatt ->
                if (!claimed.compareAndSet(false, true)) return@buildGattCallback
                synchronized(watcherLock) {
                    if (watcherGatt === connectedGatt) watcherGatt = null
                }
                if (!syncInFlight.compareAndSet(false, true)) {
                    appendDiag("AUTO_WAKE skipped (sync already in flight) mac=$mac")
                    runCatching { connectedGatt.disconnect() }
                    runCatching { connectedGatt.close() }
                    scheduleWatcherRearm(REARM_AFTER_DISCONNECT_MS)
                    return@buildGattCallback
                }
                appendDiag("AUTO_WAKE connected mac=$mac")
                activeSyncJob = scope.launch {
                    val saved = try {
                        runProtocolLocked(
                            gattToUse = connectedGatt,
                            bridge = bridge,
                            macAddress = mac,
                            unlockKeyHex = watcherKeyHex,
                            pairMode = false,
                            userSlotFilter = watcherUserSlot,
                            syncTime = true,
                            readAllHistory = false
                        )
                    } finally {
                        syncInFlight.set(false)
                    }
                    scheduleWatcherRearm(if (saved >= 0) REARM_AFTER_SYNC_MS else REARM_AFTER_DISCONNECT_MS)
                }
            },
            onIdleDisconnected = { deadGatt ->
                if (claimed.get()) return@buildGattCallback
                synchronized(watcherLock) {
                    if (watcherGatt === deadGatt) {
                        watcherGatt = null
                        runCatching { deadGatt.close() }
                    }
                }
                scheduleWatcherRearm(REARM_AFTER_DISCONNECT_MS)
            }
        )

        watcherGatt = runCatching {
            device.connectGatt(context, /* autoConnect = */ true, cb, BluetoothDevice.TRANSPORT_LE)
        }.getOrNull()
        if (watcherGatt != null) {
            appendDiag("PARKED autoConnect=true mac=$mac")
        }
    }

    fun triggerSyncIfReady(
        adapter: BluetoothAdapter,
        macAddress: String,
        unlockKeyHex: String,
        userSlotFilter: Int = 1,
        urgent: Boolean = false,
        force: Boolean = false
    ) {
        val cleanMac = macAddress.trim().uppercase()
        if (cleanMac.isBlank()) return
        val now = System.currentTimeMillis()
        if (syncMutex.isLocked || syncInFlight.get()) return
        val successGuardMs = when {
            force -> 0L
            urgent -> 8_000L
            else -> 15_000L
        }
        if (now - lastSuccessMs < successGuardMs) return
        val minGap = when {
            force -> 2_000L
            urgent -> 6_000L
            else -> 12_000L
        }
        if (now - lastAttemptMs < minGap) return
        lastAttemptMs = now
        activeSyncJob = scope.launch {
            syncNow(
                adapter = adapter,
                macAddress = cleanMac,
                unlockKeyHex = unlockKeyHex.ifBlank { DEFAULT_UNLOCK_KEY_HEX },
                pairMode = false,
                userSlotFilter = userSlotFilter,
                syncTime = true,
                // Urgent active beacons still use incremental cursor instead of looping 100-slot dumps!
                readAllHistory = force
            )
        }
    }

    /**
     * Pair with Omron M7 Intelli IT (monitor in blinking `-P-` pairing mode) and immediately pull stored readings.
     */
    fun pairAndSyncAsync(
        adapter: BluetoothAdapter,
        macAddress: String,
        unlockKeyHex: String,
        userSlotFilter: Int = 1,
        onPairedModel: (modelName: String, unlockKeyHex: String) -> Unit = { _, _ -> }
    ) {
        val cleanMac = macAddress.trim().uppercase()
        if (cleanMac.isBlank()) return
        scope.launch {
            val keyHex = unlockKeyHex.takeIf { it.length == 32 } ?: DEFAULT_UNLOCK_KEY_HEX
            val res = syncNow(
                adapter = adapter,
                macAddress = cleanMac,
                unlockKeyHex = keyHex,
                pairMode = true,
                userSlotFilter = userSlotFilter,
                syncTime = true,
                readAllHistory = true
            )
            if (res >= 0) {
                onPairedModel(_status.value.modelName, keyHex)
                ensureBackgroundAutoConnect(adapter, cleanMac, keyHex, userSlotFilter)
            }
        }
    }

    /**
     * Direct foreground BLE GATT sync (used for manual sync, pairing, or PendingIntent fallback).
     */
    suspend fun syncNow(
        adapter: BluetoothAdapter,
        macAddress: String,
        unlockKeyHex: String = DEFAULT_UNLOCK_KEY_HEX,
        pairMode: Boolean = false,
        userSlotFilter: Int = 1,
        syncTime: Boolean = true,
        readAllHistory: Boolean = false
    ): Int {
        if (!syncInFlight.compareAndSet(false, true)) {
            if (!pairMode) {
                appendDiag("syncNow skipped: another Omron sync is already in flight")
                return -1
            }
            val waitDeadline = System.currentTimeMillis() + 6_000L
            while (!syncInFlight.compareAndSet(false, true)) {
                if (System.currentTimeMillis() >= waitDeadline) {
                    _status.value = _status.value.copy(state = State.ERROR, lastError = "Идёт другая синхронизация Omron — повторите")
                    return -1
                }
                delay(150L)
            }
        }

        var gatt: BluetoothGatt? = null
        var handedOffToProtocol = false
        var res = -1
        try {
            pauseWatcherForDirectSync()
            val cleanMac = macAddress.trim().uppercase()
            val device = runCatching { adapter.getRemoteDevice(cleanMac) }.getOrNull() ?: run {
                _status.value = _status.value.copy(state = State.ERROR, lastError = "Неверный MAC-адрес тонометра")
                return -1
            }
            if (pairMode && device.bondState != BluetoothDevice.BOND_BONDED) {
                awaitOsBonding(device)
            }

            val bridge = GattSessionBridge()
            val cb = buildGattCallback(bridge = bridge)
            gatt = runCatching {
                device.connectGatt(context, /* autoConnect = */ false, cb, BluetoothDevice.TRANSPORT_LE)
            }.getOrNull() ?: run {
                _status.value = _status.value.copy(state = State.ERROR, lastError = "Не удалось открыть BLE-соединение")
                return -1
            }

            handedOffToProtocol = true
            res = runProtocolLocked(
                gattToUse = gatt,
                bridge = bridge,
                macAddress = cleanMac,
                unlockKeyHex = unlockKeyHex,
                pairMode = pairMode,
                userSlotFilter = userSlotFilter,
                syncTime = syncTime,
                readAllHistory = readAllHistory
            )
            return res
        } finally {
            if (!handedOffToProtocol && gatt != null) {
                runCatching { gatt.disconnect() }
                runCatching { gatt.close() }
            }
            syncInFlight.set(false)
            scheduleWatcherRearm(if (res >= 0) REARM_AFTER_SYNC_MS else REARM_AFTER_DISCONNECT_MS)
        }
    }

    private fun buildGattCallback(
        bridge: GattSessionBridge,
        onAutoConnected: ((BluetoothGatt) -> Unit)? = null,
        onIdleDisconnected: ((BluetoothGatt) -> Unit)? = null
    ): BluetoothGattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            appendDiag("connState status=$status newState=$newState")
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                runCatching { g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH) }
                bridge.connectedSignal.complete(true)
                if (bridge.discoveryTriggered.compareAndSet(false, true)) {
                    g.discoverServices()
                }
                onAutoConnected?.invoke(g)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                bridge.abortAllOnDisconnect()
                onIdleDisconnected?.invoke(g)
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            appendDiag("servicesDiscovered status=$status count=${g.services.size}")
            if (!bridge.servicesSignal.isCompleted) {
                bridge.servicesSignal.complete(status == BluetoothGatt.GATT_SUCCESS)
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            bridge.descriptorSignal?.complete(status == BluetoothGatt.GATT_SUCCESS)
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            bridge.writeSignal?.complete(status == BluetoothGatt.GATT_SUCCESS)
        }

        override fun onCharacteristicRead(
            g: BluetoothGatt,
            c: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int
        ) {
            bridge.readSignal?.complete(if (status == BluetoothGatt.GATT_SUCCESS) value.copyOf() else null)
        }

        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                bridge.readSignal?.complete(if (status == BluetoothGatt.GATT_SUCCESS) c.value?.copyOf() else null)
            }
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            c: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            handleIncomingChar(c.uuid, value)
        }

        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                c.value?.let { handleIncomingChar(c.uuid, it) }
            }
        }

        private fun handleIncomingChar(uuid: UUID, raw: ByteArray) {
            if (uuid == OmronBpProtocol.CHAR_BP_MEASUREMENT) {
                appendDiag("RX 2A35 len=${raw.size} hex=${raw.toHex()}")
                OmronBpProtocol.parseStandard2a35(raw)?.let { rec ->
                    synchronized(bridge.standard2a35Records) { bridge.standard2a35Records.add(rec) }
                }
            }
            bridge.queueFor(uuid).trySend(raw.copyOf())
        }
    }

    private suspend fun runProtocolLocked(
        gattToUse: BluetoothGatt,
        bridge: GattSessionBridge,
        macAddress: String,
        unlockKeyHex: String,
        pairMode: Boolean,
        userSlotFilter: Int,
        syncTime: Boolean,
        readAllHistory: Boolean
    ): Int = syncMutex.withLock {
        val cleanMac = macAddress.trim().uppercase()
        val keyBytes = parseHexBytes(unlockKeyHex)?.takeIf { it.size == 16 }
            ?: parseHexBytes(DEFAULT_UNLOCK_KEY_HEX)!!

        _status.value = _status.value.copy(
            state = if (pairMode) State.PAIRING else State.CONNECTING,
            boundMac = cleanMac,
            lastError = null,
            lastMessage = if (pairMode) "Сопряжение с Omron M7…" else "Подключение к Omron M7…"
        )
        appendDiag("START mac=$cleanMac pairMode=$pairMode userFilter=$userSlotFilter")

        val wakeLock = runCatching {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "takt:omron_m7_gatt")?.apply {
                setReferenceCounted(false)
                acquire(35_000L)
            }
        }.getOrNull()

        try {
            if (withTimeoutOrNull(12_000L) { bridge.connectedSignal.await() } != true) {
                throw IllegalStateException(
                    if (pairMode) "Тонометр не ответил. Удерживайте кнопку Bluetooth 3–5 сек до мигающей «P»"
                    else "Тонометр спит — сделайте замер, данные придут сами"
                )
            }
            if (withTimeoutOrNull(10_000L) { bridge.servicesSignal.await() } != true) {
                throw IllegalStateException("Не удалось прочитать GATT-сервисы Omron")
            }

            val gattSummary = gattToUse.services.joinToString("; ") { s ->
                val su = s.uuid.toString().substring(0, 8)
                val chars = s.characteristics.joinToString(",") { c ->
                    "${c.uuid.toString().substring(0, 8)}(p=${c.properties})"
                }
                "$su[$chars]"
            }
            appendDiag("GATT TREE: $gattSummary")

            val writeMutex = Mutex()

            suspend fun readChar(ch: BluetoothGattCharacteristic?): ByteArray? = writeMutex.withLock {
                if (ch == null || bridge.linkDisconnected.get()) return@withLock null
                repeat(2) { attempt ->
                    if (bridge.linkDisconnected.get()) return@withLock null
                    val sig = CompletableDeferred<ByteArray?>()
                    bridge.readSignal = sig
                    val ok = gattToUse.readCharacteristic(ch)
                    if (ok) return@withLock withTimeoutOrNull(3_000L) { sig.await() }
                    if (attempt == 0) delay(50L)
                }
                null
            }

            suspend fun setCccd(ch: BluetoothGattCharacteristic?, enable: Boolean): Boolean = writeMutex.withLock {
                if (ch == null || bridge.linkDisconnected.get()) return@withLock false
                gattToUse.setCharacteristicNotification(ch, enable)
                val cccd = ch.getDescriptor(OmronBpProtocol.CCCD) ?: return@withLock true
                val props = ch.properties
                val value = when {
                    !enable -> BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
                    (props and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0 &&
                        (props and BluetoothGattCharacteristic.PROPERTY_NOTIFY) == 0 ->
                        BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                    (props and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0 ->
                        BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    else -> BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                }
                repeat(3) { attempt ->
                    if (bridge.linkDisconnected.get()) return@withLock false
                    val sig = CompletableDeferred<Boolean>()
                    bridge.descriptorSignal = sig
                    val accepted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        gattToUse.writeDescriptor(cccd, value) == BluetoothStatusCodes.SUCCESS
                    } else {
                        @Suppress("DEPRECATION")
                        cccd.value = value
                        @Suppress("DEPRECATION")
                        gattToUse.writeDescriptor(cccd)
                    }
                    if (accepted) {
                        return@withLock withTimeoutOrNull(4_000L) { sig.await() } == true
                    }
                    if (attempt < 2) delay(60L)
                }
                false
            }

            suspend fun writeChar(
                ch: BluetoothGattCharacteristic,
                data: ByteArray,
                forceWithResponse: Boolean = false
            ): Boolean = writeMutex.withLock {
                if (bridge.linkDisconnected.get()) return@withLock false
                val noResp = !forceWithResponse &&
                    (ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0 &&
                    (ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE) == 0
                val writeType = if (noResp) {
                    BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                } else {
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                }
                repeat(3) { attempt ->
                    if (bridge.linkDisconnected.get()) return@withLock false
                    val sig = CompletableDeferred<Boolean>()
                    bridge.writeSignal = sig
                    val accepted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        gattToUse.writeCharacteristic(ch, data, writeType) == BluetoothStatusCodes.SUCCESS
                    } else {
                        @Suppress("DEPRECATION")
                        ch.value = data
                        @Suppress("DEPRECATION")
                        ch.writeType = writeType
                        @Suppress("DEPRECATION")
                        gattToUse.writeCharacteristic(ch)
                    }
                    if (accepted) {
                        return@withLock withTimeoutOrNull(4_000L) { sig.await() } == true
                    }
                    if (attempt < 2) delay(60L)
                }
                false
            }

            // Read Device Info Model Number & Battery Level
            var detectedModel: String? = null
            gattToUse.getService(OmronBpProtocol.SERVICE_DEVICE_INFO)
                ?.getCharacteristic(OmronBpProtocol.CHAR_MODEL_NUMBER)
                ?.let { readChar(it) }
                ?.let { raw ->
                    val m = String(raw, Charsets.UTF_8).trim().trimEnd('\u0000')
                    if (m.isNotBlank()) detectedModel = m
                }
            var batteryPct: Int? = null
            gattToUse.getService(OmronBpProtocol.SERVICE_BATTERY)
                ?.getCharacteristic(OmronBpProtocol.CHAR_BATTERY_LEVEL)
                ?.let { readChar(it) }
                ?.firstOrNull()
                ?.let { b ->
                    val pct = b.toInt() and 0xFF
                    if (pct in 1..100) batteryPct = pct
                }

            if (syncTime) {
                gattToUse.getService(OmronBpProtocol.SERVICE_CURRENT_TIME)
                    ?.getCharacteristic(OmronBpProtocol.CHAR_CURRENT_TIME)
                    ?.let { ctChar ->
                        if ((ctChar.properties and (BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0) {
                            runCatching { writeChar(ctChar, OmronBpProtocol.buildCurrentTime2a2b()) }
                        }
                    }
            }

            val svcFe4a = gattToUse.getService(OmronBpProtocol.SERVICE_OMRON_FE4A)
            val svcLegacy = gattToUse.getService(OmronBpProtocol.SERVICE_OMRON_LEGACY)
            val svcStdBp = gattToUse.getService(OmronBpProtocol.SERVICE_BLOOD_PRESSURE)

            val profile: OmronBpProtocol.OmronHardwareProfile? = when {
                svcFe4a != null -> OmronBpProtocol.OmronHardwareProfile.HEM_7380T
                svcLegacy != null -> OmronBpProtocol.OmronHardwareProfile.HEM_7361T
                else -> null
            }
            val modelLabel = when {
                detectedModel?.contains("M7 Intelli IT", ignoreCase = true) == true -> "Omron M7 Intelli IT"
                !detectedModel.isNullOrBlank() -> "Omron ${detectedModel!!.trimEnd('(').trim()}"
                profile != null -> profile.modelLabel
                else -> "Omron M7 Intelli IT"
            }

            _status.value = _status.value.copy(
                state = State.SYNCING,
                modelName = modelLabel,
                batteryPct = batteryPct ?: _status.value.batteryPct,
                lastMessage = "Чтение измерений ($modelLabel)…"
            )
            appendDiag("Detected profile=${profile?.name ?: "STD_1810"} model='$modelLabel' battery=$batteryPct")

            val collectedRecords = mutableListOf<OmronBpProtocol.RawBpRecord>()
            val pendingSlotUpdates = mutableMapOf<Int, Int>()

            if (profile != null) {
                val omronSvc = if (profile == OmronBpProtocol.OmronHardwareProfile.HEM_7380T) svcFe4a!! else svcLegacy!!
                val rxChars = profile.rxChannels.mapNotNull { omronSvc.getCharacteristic(it) }
                val txChars = profile.txChannels.mapNotNull { omronSvc.getCharacteristic(it) }
                val unlockChar = omronSvc.getCharacteristic(OmronBpProtocol.CHAR_OMRON_UNLOCK)

                if (rxChars.isNotEmpty() && txChars.isNotEmpty()) {
                    if (profile.requiresUnlock && unlockChar != null) {
                        if (pairMode && profile.supportsPairingKey) {
                            setCccd(rxChars[0], true)
                            setCccd(unlockChar, true)
                            var enteredProg = false
                            val enterProgCmd = ByteArray(17).apply { this[0] = 0x02 }
                            repeat(8) { attempt ->
                                if (enteredProg) return@repeat
                                writeChar(unlockChar, enterProgCmd, forceWithResponse = true)
                                val resp = withTimeoutOrNull(2_000L) { bridge.queueFor(unlockChar.uuid).receiveCatching().getOrNull() }
                                appendDiag("pair enter attempt=${attempt + 1} resp=${resp?.toHex()}")
                                if (resp != null && resp.size >= 2 && resp[0] == 0x82.toByte() && resp[1] == 0x00.toByte()) {
                                    enteredProg = true
                                } else {
                                    delay(900L)
                                }
                            }
                            if (!enteredProg) {
                                throw IllegalStateException("Тонометр не в режиме сопряжения «P». Зажмите Bluetooth 3–5 сек до мигающей «P»")
                            }
                            val progCmd = byteArrayOf(0x00) + keyBytes
                            writeChar(unlockChar, progCmd, forceWithResponse = true)
                            val progResp = withTimeoutOrNull(4_000L) { bridge.queueFor(unlockChar.uuid).receiveCatching().getOrNull() }
                            appendDiag("pair program key resp=${progResp?.toHex()}")
                            if (progResp == null || progResp.size < 2 || progResp[0] != 0x80.toByte() || progResp[1] != 0x00.toByte()) {
                                throw IllegalStateException("Не удалось записать ключ сопряжения Omron (${progResp?.toHex()})")
                            }
                            setCccd(unlockChar, false)
                            setCccd(rxChars[0], false)
                            delay(250L)
                        }

                        setCccd(unlockChar, true)
                        writeChar(unlockChar, byteArrayOf(0x01) + keyBytes, forceWithResponse = true)
                        val unlockResp = withTimeoutOrNull(4_000L) { bridge.queueFor(unlockChar.uuid).receiveCatching().getOrNull() }
                        appendDiag("unlock resp=${unlockResp?.toHex()}")
                        setCccd(unlockChar, false)
                        if (unlockResp == null || unlockResp.size < 2 || unlockResp[0] != 0x81.toByte() || unlockResp[1] != 0x00.toByte()) {
                            throw IllegalStateException("Ключ Omron не принят — повторите сопряжение «P» в Настройках")
                        }
                    }

                    for (rx in rxChars) setCccd(rx, true)

                    suspend fun sendAndReceiveFrame(cmd: ByteArray): OmronBpProtocol.ParsedOmronFrame {
                        val width = if (txChars.size == 1) cmd.size else 16
                        repeat(4) { retry ->
                            if (bridge.linkDisconnected.get()) {
                                throw IllegalStateException("Тонометр отключился во время передачи")
                            }
                            for (rx in rxChars) {
                                while (bridge.queueFor(rx.uuid).tryReceive().isSuccess) { /* drain */ }
                            }
                            var off = 0
                            var chIdx = 0
                            while (off < cmd.size && chIdx < txChars.size) {
                                val end = minOf(off + width, cmd.size)
                                val chunk = cmd.copyOfRange(off, end)
                                writeChar(txChars[chIdx], chunk, forceWithResponse = txChars.size > 1)
                                off = end
                                chIdx++
                            }

                            val first = withTimeoutOrNull(3_000L) { bridge.queueFor(rxChars[0].uuid).receiveCatching().getOrNull() }
                            if (bridge.linkDisconnected.get()) {
                                throw IllegalStateException("Тонометр отключился во время передачи")
                            }
                            if (first != null && first.isNotEmpty()) {
                                val assembled = if (rxChars.size == 1) {
                                    first
                                } else {
                                    val pktLen = first[0].toInt() and 0xFF
                                    val needed = ((pktLen + 15) / 16).coerceIn(1, rxChars.size)
                                    val out = ByteArrayOutputStream()
                                    out.write(first)
                                    var allGot = true
                                    for (idx in 1 until needed) {
                                        val next = withTimeoutOrNull(2_500L) { bridge.queueFor(rxChars[idx].uuid).receiveCatching().getOrNull() }
                                        if (next == null) {
                                            allGot = false
                                            break
                                        }
                                        out.write(next)
                                    }
                                    if (!allGot) null else out.toByteArray()
                                }
                                if (assembled != null) {
                                    val parsed = OmronBpProtocol.parseOmronRxFrame(assembled)
                                    if (parsed != null) return parsed
                                }
                            }
                            appendDiag("RX retry=${retry + 1} cmd=${cmd.toHex()}")
                            delay(250L)
                        }
                        throw IllegalStateException("Таймаут ответа EEPROM Omron")
                    }

                    suspend fun readEepromRange(startAddr: Int, totalBytes: Int, blockSize: Int): ByteArray {
                        val out = ByteArrayOutputStream(totalBytes)
                        var addr = startAddr
                        var left = totalBytes
                        while (left > 0) {
                            val chunk = minOf(left, blockSize)
                            val frame = sendAndReceiveFrame(OmronBpProtocol.buildReadEepromPacket(addr, chunk))
                            if (frame.packetTypeHex != "8100" || frame.eepromAddress != addr) {
                                throw IllegalStateException("Ошибка чтения EEPROM 0x${addr.toString(16)}: ${frame.packetTypeHex}")
                            }
                            out.write(frame.payload)
                            addr += chunk
                            left -= chunk
                        }
                        return out.toByteArray()
                    }

                    val startFrame = sendAndReceiveFrame(OmronBpProtocol.CMD_START_TRANSMISSION)
                    if (startFrame.packetTypeHex != "8000") {
                        throw IllegalStateException("Omron отклонил старт чтения (${startFrame.packetTypeHex})")
                    }

                    try {
                        var cachedUnread: ByteArray? = null
                        var cachedTime: ByteArray? = null
                        val settingsRead = profile.settingsReadAddress
                        if (settingsRead != null) {
                            profile.unreadSlice?.let { sl ->
                                val len = sl.last - sl.first + 1
                                cachedUnread = readEepromRange(settingsRead + sl.first, len, len)
                            }
                            if (syncTime) {
                                profile.timeSyncSlice?.let { sl ->
                                    val len = sl.last - sl.first + 1
                                    cachedTime = readEepromRange(settingsRead + sl.first, len, len)
                                }
                            }
                        }

                        val unreadPointers = cachedUnread?.let {
                            OmronBpProtocol.parseHem7361UnreadPointers(it, profile.userStartAddresses.size)
                        }
                        val usersToRead = when (userSlotFilter) {
                            1 -> listOf(0)
                            2 -> listOf(1)
                            else -> profile.userStartAddresses.indices.toList()
                        }

                        for (uIdx in usersToRead) {
                            if (uIdx >= profile.userStartAddresses.size) continue
                            val startAddr = profile.userStartAddresses[uIdx]
                            val maxRecs = profile.perUserMaxRecords[uIdx]
                            val recSize = profile.recordByteSize
                            val ranges = if (!readAllHistory && unreadPointers != null && uIdx < unreadPointers.size) {
                                val (lastSlot, unreadCount) = unreadPointers[uIdx]
                                val prevSavedSlot = getLastSlot(uIdx + 1)
                                pendingSlotUpdates[uIdx + 1] = lastSlot
                                val localDelta = if (prevSavedSlot in 0..maxRecs && lastSlot in 0..maxRecs) {
                                    ((lastSlot - prevSavedSlot) % maxRecs + maxRecs) % maxRecs
                                } else -1
                                appendDiag("User ${uIdx + 1}: lastSlot=$lastSlot prevSaved=$prevSavedSlot delta=$localDelta unread=$unreadCount")
                                // Prefer local ring-buffer delta whenever prevSavedSlot is known so the optimization
                                // stays fast (<0.1s) forever even after the monitor's uncleared unreadCount exceeds 20!
                                when {
                                    prevSavedSlot < 0 || localDelta > 20 ->
                                        listOf(OmronBpProtocol.EepromReadRange(startAddr, maxRecs * recSize))
                                    localDelta in 1..20 ->
                                        OmronBpProtocol.calcRingBufferReadRanges(
                                            startAddr, maxRecs, recSize,
                                            maxOf(localDelta + 2, 4).coerceAtMost(maxRecs),
                                            lastSlot
                                        )
                                    unreadCount in 1..20 ->
                                        OmronBpProtocol.calcRingBufferReadRanges(
                                            startAddr, maxRecs, recSize,
                                            maxOf(unreadCount, 4).coerceAtMost(maxRecs),
                                            lastSlot
                                        )
                                    else ->
                                        // Fast tail verification (4 newest slots = 64B = <50ms) instead of 1600B full dump
                                        OmronBpProtocol.calcRingBufferReadRanges(
                                            startAddr, maxRecs, recSize,
                                            4.coerceAtMost(maxRecs),
                                            lastSlot
                                        )
                                }
                            } else {
                                unreadPointers?.getOrNull(uIdx)?.let { (lastSlot, _) ->
                                    pendingSlotUpdates[uIdx + 1] = lastSlot
                                }
                                listOf(OmronBpProtocol.EepromReadRange(startAddr, maxRecs * recSize))
                            }

                            val rawUserBytes = ByteArrayOutputStream()
                            for (rng in ranges) {
                                rawUserBytes.write(readEepromRange(rng.address, rng.size, profile.transmissionBlockSize))
                            }
                            val allBytes = rawUserBytes.toByteArray()
                            var pos = 0
                            while (pos + recSize <= allBytes.size) {
                                val slotBytes = allBytes.copyOfRange(pos, pos + recSize)
                                OmronBpProtocol.parseEepromRecord16(
                                    recordBytes = slotBytes,
                                    userSlot = uIdx + 1,
                                    sourceLabel = modelLabel
                                )?.let { collectedRecords.add(it) }
                                pos += recSize
                            }
                        }

                        val settingsWrite = profile.settingsWriteAddress
                        val timeSlice = profile.timeSyncSlice
                        val existingTime = cachedTime
                        if (syncTime && settingsWrite != null && timeSlice != null && existingTime != null && existingTime.size >= 16) {
                            runCatching {
                                val newTimeBytes = OmronBpProtocol.buildHem7361TimeSyncBytes(existingTime)
                                val writePkt = OmronBpProtocol.buildWriteEepromPacket(
                                    address = settingsWrite + timeSlice.first,
                                    data = newTimeBytes
                                )
                                sendAndReceiveFrame(writePkt)
                                appendDiag("Synced Omron monitor clock successfully")
                            }.onFailure { err ->
                                appendDiag("Clock sync warning: ${err.message}")
                            }
                        }
                    } finally {
                        runCatching { sendAndReceiveFrame(OmronBpProtocol.CMD_END_TRANSMISSION) }
                        for (rx in rxChars) runCatching { setCccd(rx, false) }
                    }
                }
            }

            if (collectedRecords.isEmpty() && svcStdBp != null) {
                val bpChar = svcStdBp.getCharacteristic(OmronBpProtocol.CHAR_BP_MEASUREMENT)
                if (bpChar != null) {
                    appendDiag("Subscribing to standard 0x2A35 indications…")
                    setCccd(bpChar, true)
                    val waitEnd = System.currentTimeMillis() + 6_000L
                    var lastRxMs = System.currentTimeMillis()
                    while (System.currentTimeMillis() < waitEnd && !bridge.linkDisconnected.get()) {
                        val pkt = withTimeoutOrNull(1_500L) {
                            bridge.queueFor(OmronBpProtocol.CHAR_BP_MEASUREMENT).receiveCatching().getOrNull()
                        }
                        if (pkt != null) {
                            lastRxMs = System.currentTimeMillis()
                        } else if (bridge.linkDisconnected.get() || (bridge.standard2a35Records.isNotEmpty() && System.currentTimeMillis() - lastRxMs >= 1_400L)) {
                            break
                        }
                    }
                    runCatching { setCccd(bpChar, false) }
                }
            }

            val merged = buildList {
                addAll(collectedRecords)
                synchronized(bridge.standard2a35Records) { addAll(bridge.standard2a35Records) }
            }.filter { rec ->
                userSlotFilter == 0 || rec.userSlot == userSlotFilter
            }

            val newlySaved = if (merged.isNotEmpty()) {
                onRecordsReceived(merged, modelLabel)
            } else 0

            // Persist local ring-buffer cursors ONLY after Room ingestion succeeded
            pendingSlotUpdates.forEach { (userSlot, slot) -> setLastSlot(userSlot, slot) }

            val msg = when {
                pairMode && newlySaved > 0 -> "Сопряжено · загружено $newlySaved замеров"
                pairMode -> "Omron M7 сопряжён · время синхронизировано"
                newlySaved > 0 -> "Загружено новых замеров: $newlySaved"
                merged.isNotEmpty() -> "Все замеры актуальны (${merged.size} в памяти)"
                else -> "Подключено · новых замеров нет"
            }
            lastSuccessMs = System.currentTimeMillis()
            _status.value = _status.value.copy(
                state = State.CONNECTED,
                modelName = modelLabel,
                batteryPct = batteryPct ?: _status.value.batteryPct,
                lastSyncEpochMs = lastSuccessMs,
                lastSyncedCount = newlySaved,
                lastMessage = msg,
                lastError = null
            )
            appendDiag("DONE totalRead=${merged.size} newlySaved=$newlySaved msg=$msg")
            newlySaved
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val errMsg = e.message ?: "Ошибка связи с Omron"
            Log.w(TAG, "Omron GATT sync error: $errMsg")
            appendDiag("ERROR: $errMsg")
            _status.value = _status.value.copy(
                state = State.ERROR,
                lastError = errMsg,
                lastMessage = null
            )
            -1
        } finally {
            runCatching { gattToUse.disconnect() }
            runCatching { gattToUse.close() }
            runCatching { if (wakeLock?.isHeld == true) wakeLock.release() }
        }
    }

    private suspend fun awaitOsBonding(device: BluetoothDevice): Boolean {
        if (device.bondState == BluetoothDevice.BOND_BONDED) return true
        val done = CompletableDeferred<Boolean>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                if (intent.action != BluetoothDevice.ACTION_BOND_STATE_CHANGED) return
                val dev = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                }
                if (dev?.address?.equals(device.address, ignoreCase = true) != true) return
                val state = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR)
                if (state == BluetoothDevice.BOND_BONDED) done.complete(true)
                else if (state == BluetoothDevice.BOND_NONE) done.complete(false)
            }
        }
        val filter = IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            context.registerReceiver(receiver, filter)
        }
        return try {
            device.createBond()
            withTimeoutOrNull(20_000L) { done.await() } == true
        } finally {
            runCatching { context.unregisterReceiver(receiver) }
        }
    }

    private fun parseHexBytes(hex: String): ByteArray? {
        val clean = hex.trim().replace(":", "").replace(" ", "")
        if (clean.isEmpty() || clean.length % 2 != 0) return null
        return runCatching {
            ByteArray(clean.length / 2) { i -> clean.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        }.getOrNull()
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    private fun appendDiag(line: String) {
        BleDiagLogger.append(context, "omron_diag.log", line)
    }
}
