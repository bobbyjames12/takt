package dev.takt.app.protocol.xiaomi

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.bluetooth.BluetoothAdapter
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.ParcelUuid
import android.util.Log
import dev.takt.app.protocol.BleDiagLogger
import dev.takt.app.service.ScaleBeaconReceiver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Zero-delay, zero-button passive BLE broadcast listener for Xiaomi Body Composition Scale S400 (MJTZC01YM).
 *
 * Uses a SINGLE OS-managed hardware-filtered `PendingIntent` BLE scan (`ScaleBeaconReceiver`) on
 * Android 8+ (API 26+):
 *  - Stays armed 24/7 in the Bluetooth controller hardware (never hits Android's 30-min scan
 *    throttle or 5-scans-in-30s `error=2` app-registration limit).
 *  - Survives app swipe-away, screen-off, and Doze, waking TAKT automatically the instant you
 *    step on/off the scale with zero button taps.
 *  - Falls back to a foreground `ScanCallback` ONLY on Android < 8 or if PendingIntent registration
 *    fails.
 */
@SuppressLint("MissingPermission")
class XiaomiScaleS400Scanner(
    private val context: Context,
    private val onScalePacket: suspend (mac: String, packet: XiaomiScaleS400Decoder.DecodedPacket) -> Unit,
    private val onScaleWakeBeacon: (mac: String, urgentWake: Boolean, frameCounter: Int) -> Unit = { _, _, _ -> },
    private val getLastFrameCounter: () -> Int = { -1 },
    private val setLastFrameCounter: (Int) -> Unit = {}
) {
    companion object {
        private const val TAG = "TaktScaleS400"
        private const val PENDING_INTENT_REQ = 4400
        private const val MAX_FALLBACK_RETRIES = 2
        private const val TURBO_COOLDOWN_MS = 60_000L
        private val FE95_PARCEL = ParcelUuid(XiaomiUuids.BLE_SERVICE)
        private val BODY_COMP_181B_PARCEL = ParcelUuid.fromString("0000181b-0000-1000-8000-00805f9b34fb")
    }

    enum class State { IDLE, LISTENING, ERROR }

    data class Status(
        val state: State = State.IDLE,
        val boundMac: String = "",
        val lastWeightKg: Double? = null,
        val lastReceivedEpochMs: Long? = null,
        val packetsDecoded: Int = 0,
        val beaconsSeen: Int = 0,
        val errorMessage: String? = null
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()

    private var pendingIntentArmed: Boolean = false
    private var activeCallback: ScanCallback? = null
    private var fallbackRetryJob: Job? = null
    private var fallbackRetryCount: Int = 0
    private var turboCallback: ScanCallback? = null
    private var turboStopJob: Job? = null
    private var lastTurboStartMs: Long = 0L
    private var activeAdapter: BluetoothAdapter? = null
    private var activeMacFilter: String = ""
    private var activeBindKeyHex: String = ""
    private var scanStartedAtMs: Long = 0L

    // Deduplicate repeated advertisements of the same frameCounter + seqTs within 30s
    private var lastFrameSignature: String? = null
    private var lastFrameEpochMs: Long = 0L
    private var lastDiagKey: String = ""
    private var lastDiagMs: Long = 0L
    private var lastTurboRawHex: String = ""

    @Synchronized
    fun startListening(
        adapter: BluetoothAdapter,
        macAddress: String,
        bindKeyHex: String,
        forceRefresh: Boolean = false
    ) {
        val cleanKey = bindKeyHex.trim()
        val cleanMac = macAddress.trim().uppercase()
        if (cleanKey.length < 32 && cleanMac.isBlank()) {
            stopListening()
            return
        }

        // If our single OS-managed PendingIntent scan is already armed for this exact MAC + key,
        // do NOTHING — avoids stopScan/startScan churn on 60s watchdog ticks and prevents error=2!
        if (!forceRefresh &&
            pendingIntentArmed &&
            activeMacFilter == cleanMac &&
            activeBindKeyHex.equals(cleanKey, ignoreCase = true)
        ) {
            return
        }

        val needsFallbackRefresh = forceRefresh ||
            (scanStartedAtMs > 0L && System.currentTimeMillis() - scanStartedAtMs > 20 * 60_000L)
        if (!needsFallbackRefresh &&
            activeCallback != null &&
            activeMacFilter == cleanMac &&
            activeBindKeyHex.equals(cleanKey, ignoreCase = true)
        ) {
            return
        }

        fallbackRetryJob?.cancel()
        fallbackRetryJob = null
        stopLiveCallbackOnly()

        val scanner = adapter.bluetoothLeScanner ?: run {
            _status.value = _status.value.copy(state = State.ERROR, errorMessage = "BLE-сканер недоступен")
            return
        }

        activeAdapter = adapter
        activeMacFilter = cleanMac
        activeBindKeyHex = cleanKey
        scanStartedAtMs = System.currentTimeMillis()

        val filters = buildFilters(cleanMac)

        // 1. Primary path (Android 8+): SINGLE hardware-filtered PendingIntent scan (24/7, survives kill/Doze)
        //    Using SCAN_MODE_LOW_POWER keeps radio duty-cycle minimal 24/7 while the 50s TURBO LOW_LATENCY
        //    window fires automatically on wake to capture rapid weigh-in bursts with zero packet loss.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val piSettings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
                .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
                .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
                .build()
            val piResult = runCatching {
                val pi = buildPendingIntent()
                scanner.stopScan(pi)
                scanner.startScan(filters, piSettings, pi)
            }.getOrElse { err ->
                Log.w(TAG, "PendingIntent scale scan exception: ${err.message}")
                -1
            }
            if (piResult == 0) {
                pendingIntentArmed = true
                fallbackRetryCount = 0
                _status.value = _status.value.copy(
                    state = State.LISTENING,
                    boundMac = cleanMac,
                    errorMessage = null
                )
                Log.i(TAG, "Armed single PendingIntent hardware listener for Xiaomi Scale S400 (mac=${cleanMac.ifBlank { "ANY_S400" }})")
                return
            } else {
                pendingIntentArmed = false
                Log.w(TAG, "PendingIntent scale scan returned code=$piResult — falling back to ScanCallback")
            }
        }

        // 2. Fallback path (Android < 8 or PendingIntent registration rejected): bounded ScanCallback
        val liveSettings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_BALANCED)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
            .build()

        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                fallbackRetryCount = 0
                processResultInternal(result, activeMacFilter, activeBindKeyHex)
            }

            override fun onScanFailed(errorCode: Int) {
                activeCallback = null
                if (fallbackRetryCount < MAX_FALLBACK_RETRIES) {
                    fallbackRetryCount++
                    val backoffMs = fallbackRetryCount * 15_000L
                    Log.w(TAG, "S400 fallback BLE scan failed error=$errorCode — retry $fallbackRetryCount/$MAX_FALLBACK_RETRIES in ${backoffMs / 1000}s")
                    _status.value = _status.value.copy(
                        state = State.ERROR,
                        errorMessage = "Перезапуск BLE-сканера весов ($errorCode)…"
                    )
                    fallbackRetryJob?.cancel()
                    fallbackRetryJob = scope.launch {
                        delay(backoffMs)
                        activeAdapter?.let { adp ->
                            startListening(adp, activeMacFilter, activeBindKeyHex, forceRefresh = true)
                        }
                    }
                } else {
                    Log.w(TAG, "S400 fallback BLE scan failed error=$errorCode — retries exhausted, awaiting next watchdog cycle")
                    _status.value = _status.value.copy(
                        state = State.ERROR,
                        errorMessage = "BLE-сканер весов временно занят ($errorCode)"
                    )
                }
            }
        }

        activeCallback = cb
        runCatching {
            scanner.startScan(filters, liveSettings, cb)
            _status.value = _status.value.copy(
                state = State.LISTENING,
                boundMac = cleanMac,
                errorMessage = null
            )
            Log.i(TAG, "Started fallback Xiaomi Scale S400 ScanCallback listener (mac=${cleanMac.ifBlank { "ANY_S400" }})")
        }.onFailure { err ->
            activeCallback = null
            _status.value = _status.value.copy(
                state = State.ERROR,
                errorMessage = err.message ?: "Не удалось запустить прослушивание весов"
            )
        }
    }

    /**
     * Auto-Turbo-Boost: the instant the scale wakes up (e.g. sends MiBeacon 0x7201 on step-on),
     * open a 50-second `SCAN_MODE_LOW_LATENCY` (100% continuous, zero 4.6s blind gaps) window
     * so we NEVER miss short 2-second encrypted 0x6E16 weigh-in bursts on models that broadcast them.
     * Rate-limited with a 60s cooldown so it can never trip Android's BLE scan throttle.
     */
    @Synchronized
    private fun triggerTurboScanWindow(reason: String) {
        val adapter = activeAdapter ?: return
        val scanner = adapter.bluetoothLeScanner ?: return
        if (turboCallback != null) {
            // Extend existing turbo window by 50s
            turboStopJob?.cancel()
            turboStopJob = scope.launch {
                delay(50_000L)
                stopTurboCallbackOnly()
            }
            return
        }
        val nowMs = System.currentTimeMillis()
        if (nowMs - lastTurboStartMs < TURBO_COOLDOWN_MS) return
        lastTurboStartMs = nowMs

        val filters = buildFilters(activeMacFilter)
        val turboSettings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
            .build()

        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                processResultInternal(result, activeMacFilter, activeBindKeyHex, fromTurbo = true)
            }

            override fun onScanFailed(errorCode: Int) {
                // Non-fatal: primary PendingIntent scan remains armed 24/7
                Log.w(TAG, "S400 optional TURBO window failed error=$errorCode (PendingIntent still active)")
                turboCallback = null
                turboStopJob?.cancel()
                turboStopJob = null
            }
        }
        turboCallback = cb
        runCatching {
            scanner.startScan(filters, turboSettings, cb)
            val msg = "S400 TURBO LOW_LATENCY 50s armed ($reason)"
            Log.i(TAG, msg)
            appendDiagLine(msg)
        }.onFailure {
            turboCallback = null
        }

        turboStopJob?.cancel()
        turboStopJob = scope.launch {
            delay(50_000L)
            stopTurboCallbackOnly()
        }
    }

    @Synchronized
    private fun stopTurboCallbackOnly() {
        turboStopJob?.cancel()
        turboStopJob = null
        val cb = turboCallback ?: return
        turboCallback = null
        runCatching { activeAdapter?.bluetoothLeScanner?.stopScan(cb) }
        Log.i(TAG, "S400 TURBO window ended -> back to LOW_POWER")
    }

    /** Called by ScaleBeaconReceiver (PendingIntent) when OS wakes TAKT on a scale broadcast */
    fun processExternalScanResult(result: ScanResult, boundMac: String, bindKeyHex: String) {
        ensureExternalContext(boundMac, bindKeyHex)
        processResultInternal(result, boundMac.trim().uppercase(), bindKeyHex.trim(), fromTurbo = false)
    }

    /**
     * Suspend variant for BroadcastReceiver goAsync(): directly awaits passive Room ingestion before
     * `pending.finish()` so Android never freezes/kills the process mid-commit!
     */
    suspend fun processExternalScanResultSuspend(result: ScanResult, boundMac: String, bindKeyHex: String) {
        ensureExternalContext(boundMac, bindKeyHex)
        val decoded = parseResultInternal(result, boundMac.trim().uppercase(), bindKeyHex.trim(), fromTurbo = false)
        if (decoded != null) {
            onScalePacket(decoded.first, decoded.second)
        }
    }

    @Synchronized
    private fun ensureExternalContext(boundMac: String, bindKeyHex: String) {
        if (activeAdapter == null) {
            val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as? android.bluetooth.BluetoothManager
            activeAdapter = bm?.adapter
            activeMacFilter = boundMac.trim().uppercase()
            activeBindKeyHex = bindKeyHex.trim()
        }
    }

    private fun processResultInternal(
        result: ScanResult,
        macFilter: String,
        bindKeyHex: String,
        fromTurbo: Boolean = false
    ) {
        val decoded = parseResultInternal(result, macFilter, bindKeyHex, fromTurbo)
        if (decoded != null) {
            scope.launch { onScalePacket(decoded.first, decoded.second) }
        }
    }

    @Synchronized
    private fun parseResultInternal(
        result: ScanResult,
        macFilter: String,
        bindKeyHex: String,
        fromTurbo: Boolean = false
    ): Pair<String, XiaomiScaleS400Decoder.DecodedPacket>? {
        val devMac = result.device?.address?.uppercase() ?: return null
        val record = result.scanRecord ?: return null
        val matchesBoundMac = macFilter.isNotBlank() && devMac == macFilter

        // During a 50s turbo weigh-in window, log every distinct full BLE advertisement frame
        // from our bound scale so we never miss an unexpected service/manufacturer structure!
        if (fromTurbo && matchesBoundMac) {
            val rawAll = record.bytes?.joinToString("") { "%02x".format(it) }.orEmpty()
            if (rawAll.isNotEmpty() && rawAll != lastTurboRawHex) {
                lastTurboRawHex = rawAll
                val uuids = record.serviceData?.keys?.joinToString(",") { it.uuid.toString().substring(4, 8) }.orEmpty()
                appendDiagLine("S400 turboRaw uuids=[$uuids] len=${record.bytes?.size ?: 0} raw=$rawAll")
            }
        }

        // Collect all candidate Service Data payloads:
        //  1) 0x181B Body Composition Service (used by Xiaomi Scale S400 for 24B encrypted weigh-in packets!)
        //  2) 0xFE95 MiBeacon Service (used for idle beacons and MiBeacon v5 frames)
        //  3) Any other 24..26B service data entry + raw AD 0x16 (0x1B 0x18) fallback (matches openScale)
        val candidates = mutableListOf<Pair<String, ByteArray>>()
        record.getServiceData(BODY_COMP_181B_PARCEL)?.let { candidates.add("181b" to it) }
        record.getServiceData(FE95_PARCEL)?.let { candidates.add("fe95" to it) }
        record.serviceData?.forEach { (uuid, data) ->
            if (uuid != BODY_COMP_181B_PARCEL && uuid != FE95_PARCEL && data.size >= 16) {
                candidates.add(uuid.uuid.toString().substring(4, 8) to data)
            }
        }
        if (candidates.none { it.first == "181b" }) {
            extractRaw181bServiceData(record.bytes)?.let { candidates.add("raw181b" to it) }
        }
        if (candidates.isEmpty()) return null

        val nowMs = System.currentTimeMillis()
        for ((srcTag, svcData) in candidates) {
            val matchesKnownPid = XiaomiScaleS400Decoder.isS400ServiceData(svcData)
            if (!matchesKnownPid && !matchesBoundMac && srcTag != "181b" && srcTag != "raw181b") continue

            // Try MiBeacon v5 first, then openScale's direct 24B/26B S400Decryptor layout!
            var attempt = XiaomiScaleS400Decoder.decodeMiBeaconVerbose(svcData, devMac, bindKeyHex)
            if (attempt !is XiaomiScaleS400Decoder.DecodeAttempt.Ok && (svcData.size == 24 || svcData.size == 26)) {
                val alt = XiaomiScaleS400Decoder.decodeOpenScale24(svcData, devMac, bindKeyHex)
                if (alt is XiaomiScaleS400Decoder.DecodeAttempt.Ok || attempt !is XiaomiScaleS400Decoder.DecodeAttempt.Failed) {
                    attempt = alt
                }
            }

            when (attempt) {
                is XiaomiScaleS400Decoder.DecodeAttempt.Idle -> {
                    val fcByte = if (svcData.size >= 5) (svcData[4].toInt() and 0xFF) else -1
                    val prevFc = getLastFrameCounter()
                    // 1) Active encrypted wake object (e.g. 0x7201) -> instant GATT sync + turbo window
                    // 2) MiBeacon frameCounter increment on idle beacon (e.g. 0x05 -> 0x06) -> proves
                    //    a weigh-in just finished even if background scan slept through 0x7201 -> instant GATT sync!
                    // IMPORTANT: Do NOT commit setLastFrameCounter(fcByte) until GATT sync actually succeeds,
                    // otherwise an interrupted/frozen background sync would mark the weigh-in "seen" and never retry!
                    if (attempt.reason != "idle_no_object") {
                        triggerTurboScanWindow(attempt.reason)
                        onScaleWakeBeacon(devMac, true, fcByte)
                    } else if (matchesBoundMac) {
                        if (fcByte >= 0 && prevFc >= 0 && fcByte != prevFc) {
                            val wakeMsg = "S400 frameCounter 0x%02x -> 0x%02x (new weigh-in!) — triggering instant GATT sync".format(prevFc, fcByte)
                            Log.i(TAG, wakeMsg)
                            appendDiagLine(wakeMsg)
                            onScaleWakeBeacon(devMac, true, fcByte)
                        } else {
                            if (fcByte >= 0 && prevFc < 0) setLastFrameCounter(fcByte)
                            onScaleWakeBeacon(devMac, false, fcByte)
                        }
                    }
                    val diagKey = "idle:$srcTag:${attempt.productId}:${attempt.reason}"
                    if (diagKey != lastDiagKey || nowMs - lastDiagMs > 60_000L) {
                        lastDiagKey = diagKey
                        lastDiagMs = nowMs
                        val hex = svcData.joinToString("") { "%02x".format(it) }
                        val msg = "S400 beacon[$srcTag] mac=$devMac pid=0x${attempt.productId.toString(16)} fc=0x${attempt.frameCtrl.toString(16)} ${attempt.reason} len=${svcData.size} raw=$hex"
                        Log.i(TAG, msg)
                        appendDiagLine(msg)
                    }
                    _status.value = _status.value.copy(
                        state = State.LISTENING,
                        boundMac = devMac,
                        beaconsSeen = _status.value.beaconsSeen + 1
                    )
                }
                is XiaomiScaleS400Decoder.DecodeAttempt.Failed -> {
                    triggerTurboScanWindow(attempt.reason)
                    if (matchesBoundMac) {
                        val fcByte = if (svcData.size >= 5) (svcData[4].toInt() and 0xFF) else -1
                        onScaleWakeBeacon(devMac, true, fcByte)
                    }
                    val diagKey = "fail:$srcTag:${attempt.productId}:${attempt.reason}"
                    if (diagKey != lastDiagKey || nowMs - lastDiagMs > 5_000L) {
                        lastDiagKey = diagKey
                        lastDiagMs = nowMs
                        val hex = svcData.joinToString("") { "%02x".format(it) }
                        val msg = "S400 decode failed[$srcTag] mac=$devMac pid=0x${attempt.productId.toString(16)} fc=0x${attempt.frameCtrl.toString(16)} reason=${attempt.reason} len=${svcData.size} raw=$hex"
                        Log.w(TAG, msg)
                        appendDiagLine(msg)
                        if (attempt.reason.contains("tag_mismatch")) {
                            _status.value = _status.value.copy(
                                beaconsSeen = _status.value.beaconsSeen + 1,
                                errorMessage = "Весы видны (0x${attempt.productId.toString(16)}), но BindKey не подошёл"
                            )
                        }
                    }
                }
                is XiaomiScaleS400Decoder.DecodeAttempt.Ok -> {
                    // Keep turbo alive briefly after Packet 1 so Packet 2 (250 kHz) lands with 0 delay!
                    if (attempt.packet.weightKg != null && attempt.packet.impedanceHighOhm == null) {
                        triggerTurboScanWindow("await_pkt2_250khz")
                    }
                    val decoded = attempt.packet
                    val sig = "$devMac:${decoded.frameCounter}:${decoded.measurementSeq}:${decoded.weightKg}:${decoded.impedanceHighOhm}"
                    if (sig == lastFrameSignature && nowMs - lastFrameEpochMs < 30_000L) return null
                    lastFrameSignature = sig
                    lastFrameEpochMs = nowMs

                    val msg = "S400 DECODED[$srcTag]! mac=$devMac pid=0x${decoded.productId.toString(16)} weight=${decoded.weightKg} hr=${decoded.heartRateBpm} " +
                        "impLo=${decoded.impedanceLowOhm} impHi=${decoded.impedanceHighOhm} seq=${decoded.measurementSeq}"
                    Log.i(TAG, msg)
                    appendDiagLine(msg)
                    _status.value = _status.value.copy(
                        state = State.LISTENING,
                        boundMac = devMac,
                        lastWeightKg = decoded.weightKg ?: _status.value.lastWeightKg,
                        lastReceivedEpochMs = nowMs,
                        packetsDecoded = _status.value.packetsDecoded + 1,
                        beaconsSeen = _status.value.beaconsSeen + 1,
                        errorMessage = null
                    )
                    return devMac to decoded
                }
            }
        }
        return null
    }

    private fun extractRaw181bServiceData(rawBytes: ByteArray?): ByteArray? {
        if (rawBytes == null || rawBytes.size < 27) return null
        var i = 0
        while (i < rawBytes.size - 3) {
            val adLen = rawBytes[i].toInt() and 0xFF
            if (adLen == 0) break
            val adType = rawBytes[i + 1].toInt() and 0xFF
            if (adType == 0x16 && i + 3 < rawBytes.size &&
                rawBytes[i + 2] == 0x1B.toByte() && rawBytes[i + 3] == 0x18.toByte()
            ) {
                val dataStart = i + 4
                val dataEnd = minOf(i + 1 + adLen, rawBytes.size)
                if (dataEnd - dataStart >= 24) {
                    return rawBytes.copyOfRange(dataStart, dataEnd)
                }
            }
            i += adLen + 1
        }
        return null
    }

    private fun appendDiagLine(line: String) {
        BleDiagLogger.append(context, "scale_diag.log", line)
    }

    @Synchronized
    fun stopLiveCallbacksOnly() {
        fallbackRetryJob?.cancel()
        fallbackRetryJob = null
        stopLiveCallbackOnly()
        stopTurboCallbackOnly()
    }

    @Synchronized
    fun stopListening() {
        stopLiveCallbacksOnly()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching { activeAdapter?.bluetoothLeScanner?.stopScan(buildPendingIntent()) }
        }
        pendingIntentArmed = false
        fallbackRetryCount = 0
        scanStartedAtMs = 0L
        _status.value = _status.value.copy(state = State.IDLE)
    }

    private fun stopLiveCallbackOnly() {
        val cb = activeCallback ?: return
        activeCallback = null
        runCatching { activeAdapter?.bluetoothLeScanner?.stopScan(cb) }
    }

    private fun buildFilters(cleanMac: String): List<ScanFilter> {
        // When scale MAC is known, filter ONLY by DeviceAddress so Android's Bluetooth chip
        // passes BOTH 0x181B (24B encrypted weigh-in) AND 0xFE95 (MiBeacon) frames!
        if (cleanMac.isNotBlank()) {
            val byMac = runCatching {
                ScanFilter.Builder().setDeviceAddress(cleanMac).build()
            }.getOrNull()
            if (byMac != null) return listOf(byMac)
        }
        // Without a known MAC, arm hardware filters for BOTH 0x181B and 0xFE95!
        return listOf(
            ScanFilter.Builder().setServiceData(BODY_COMP_181B_PARCEL, byteArrayOf(), byteArrayOf()).build(),
            ScanFilter.Builder().setServiceData(FE95_PARCEL, byteArrayOf(), byteArrayOf()).build()
        )
    }

    private fun buildPendingIntent(): PendingIntent {
        val intent = Intent(context, ScaleBeaconReceiver::class.java).apply {
            action = ScaleBeaconReceiver.ACTION_SCALE_BEACON
        }
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        return PendingIntent.getBroadcast(context, PENDING_INTENT_REQ, intent, flags)
    }
}
