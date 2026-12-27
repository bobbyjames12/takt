package dev.takt.app.protocol.omron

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
import dev.takt.app.service.OmronBeaconReceiver
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Hardware-filtered 24/7 OS-managed PendingIntent BLE listener for Omron M7 Intelli IT.
 *
 * Wakes TAKT automatically the instant the monitor finishes a measurement and starts advertising
 * transfer data — zero manual taps and zero Android 30-min scan-throttle issues.
 * Also supports a high-responsiveness active scan callback during in-app Triple Measurement (3×).
 */
@SuppressLint("MissingPermission")
class OmronBpScanner(
    private val context: Context,
    private val onOmronBeaconSeen: (mac: String, rssi: Int, urgent: Boolean) -> Unit
) {
    companion object {
        private const val TAG = "TaktOmronScan"
        private const val PENDING_INTENT_REQ = 4410
        private val BP_1810_PARCEL = ParcelUuid(OmronBpProtocol.SERVICE_BLOOD_PRESSURE)
        private val FE4A_PARCEL = ParcelUuid(OmronBpProtocol.SERVICE_OMRON_FE4A)
        private val LEGACY_PARCEL = ParcelUuid(OmronBpProtocol.SERVICE_OMRON_LEGACY)
    }

    enum class State { IDLE, LISTENING, SESSION_ACTIVE, ERROR }

    data class Status(
        val state: State = State.IDLE,
        val boundMac: String = "",
        val lastSeenEpochMs: Long? = null,
        val errorMessage: String? = null
    )

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()

    private var pendingIntentArmed: Boolean = false
    private var activeMacFilter: String = ""
    private var activeAdapter: BluetoothAdapter? = null
    private var sessionCallback: ScanCallback? = null

    @Synchronized
    fun startListening(adapter: BluetoothAdapter, macAddress: String, forceRefresh: Boolean = false) {
        val cleanMac = macAddress.trim().uppercase()
        if (cleanMac.isBlank()) {
            stopListening()
            return
        }
        if (!forceRefresh && pendingIntentArmed && activeMacFilter == cleanMac) return

        val scanner = adapter.bluetoothLeScanner ?: run {
            _status.value = _status.value.copy(state = State.ERROR, errorMessage = "BLE-сканер недоступен")
            return
        }
        activeAdapter = adapter
        activeMacFilter = cleanMac

        val filters = buildFilters(cleanMac)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
                .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
                .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
                .build()
            val code = runCatching {
                val pi = buildPendingIntent()
                scanner.stopScan(pi)
                scanner.startScan(filters, settings, pi)
            }.getOrElse { -1 }
            if (code == 0) {
                pendingIntentArmed = true
                _status.value = _status.value.copy(
                    state = if (sessionCallback != null) State.SESSION_ACTIVE else State.LISTENING,
                    boundMac = cleanMac,
                    errorMessage = null
                )
                Log.i(TAG, "Armed PendingIntent hardware scan for Omron M7 ($cleanMac)")
                return
            } else {
                pendingIntentArmed = false
                Log.w(TAG, "PendingIntent Omron scan failed code=$code")
                _status.value = _status.value.copy(
                    state = if (sessionCallback != null) State.SESSION_ACTIVE else State.ERROR,
                    boundMac = cleanMac,
                    errorMessage = "Не удалось запустить BLE-сканер Omron ($code)"
                )
                return
            }
        }
        _status.value = _status.value.copy(state = State.LISTENING, boundMac = cleanMac, errorMessage = null)
    }

    /** Open low-latency BLE scan while the user is actively inside the Triple Measurement (3×) wizard. */
    @Synchronized
    fun startActiveSessionListening(adapter: BluetoothAdapter, macAddress: String) {
        val cleanMac = macAddress.trim().uppercase()
        if (cleanMac.isBlank()) return
        stopActiveSessionListening()
        val scanner = adapter.bluetoothLeScanner ?: return
        activeAdapter = adapter
        activeMacFilter = cleanMac
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                processScanResult(result, cleanMac, urgent = true)
            }
            override fun onScanFailed(errorCode: Int) {
                sessionCallback = null
            }
        }
        sessionCallback = cb
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
            .build()
        runCatching {
            scanner.startScan(buildFilters(cleanMac), settings, cb)
            _status.value = _status.value.copy(state = State.SESSION_ACTIVE, boundMac = cleanMac)
        }.onFailure {
            sessionCallback = null
        }
    }

    @Synchronized
    fun stopActiveSessionListening() {
        val cb = sessionCallback ?: return
        sessionCallback = null
        runCatching { activeAdapter?.bluetoothLeScanner?.stopScan(cb) }
        _status.value = _status.value.copy(
            state = if (pendingIntentArmed) State.LISTENING else State.IDLE
        )
    }

    fun processExternalScanResult(result: ScanResult, boundMac: String) {
        processScanResult(result, boundMac.trim().uppercase(), urgent = false)
    }

    private fun processScanResult(result: ScanResult, boundMac: String, urgent: Boolean) {
        val devMac = result.device?.address?.uppercase() ?: return
        if (boundMac.isNotBlank() && devMac != boundMac) return
        _status.value = _status.value.copy(
            boundMac = devMac,
            lastSeenEpochMs = System.currentTimeMillis()
        )
        onOmronBeaconSeen(devMac, result.rssi, urgent)
    }

    @Synchronized
    fun stopListening() {
        stopActiveSessionListening()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching { activeAdapter?.bluetoothLeScanner?.stopScan(buildPendingIntent()) }
        }
        pendingIntentArmed = false
        activeMacFilter = ""
        _status.value = _status.value.copy(state = State.IDLE)
    }

    private fun buildFilters(cleanMac: String): List<ScanFilter> {
        if (cleanMac.isNotBlank()) {
            runCatching { ScanFilter.Builder().setDeviceAddress(cleanMac).build() }
                .getOrNull()
                ?.let { return listOf(it) }
        }
        return listOf(
            ScanFilter.Builder().setServiceUuid(BP_1810_PARCEL).build(),
            ScanFilter.Builder().setServiceUuid(FE4A_PARCEL).build(),
            ScanFilter.Builder().setServiceUuid(LEGACY_PARCEL).build()
        )
    }

    private fun buildPendingIntent(): PendingIntent {
        val intent = Intent(context, OmronBeaconReceiver::class.java).apply {
            action = OmronBeaconReceiver.ACTION_OMRON_BEACON
        }
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        return PendingIntent.getBroadcast(context, PENDING_INTENT_REQ, intent, flags)
    }
}
