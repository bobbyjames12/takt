package dev.takt.app.service

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import androidx.compose.runtime.Immutable
import androidx.core.content.ContextCompat
import dev.takt.app.protocol.omron.OmronBpProtocol
import dev.takt.app.protocol.whoop.WhoopGattProfile
import dev.takt.app.protocol.xiaomi.XiaomiScaleS400Decoder
import dev.takt.app.protocol.xiaomi.XiaomiUuids
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

enum class WearableCategory { WHOOP, REDMI_WATCH, XIAOMI_SCALE, OMRON_BP, OTHER }

@Immutable
data class DiscoveredWearable(
    val name: String,
    val mac: String,
    val category: WearableCategory,
    val isBonded: Boolean,
    val rssiDbm: Int? = null
)

@Immutable
data class DiscoveryUiState(
    val permissionsGranted: Boolean = false,
    val bluetoothEnabled: Boolean = false,
    val isScanning: Boolean = false,
    val devices: List<DiscoveredWearable> = emptyList()
)

/**
 * Zero-friction Android Bluetooth discovery for already-paired wearables & nearby BLE devices.
 * Immediately reads BluetoothAdapter.bondedDevices (so paired WHOOP 5.0 MG & Redmi Watch 6 Lite
 * appear instantaneously for 1-tap connection without typing MAC addresses), then augments with
 * a short 10-second BLE scan to pick up advertising devices and live signal strength.
 */
class WearableDiscoveryManager(private val context: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _state = MutableStateFlow(DiscoveryUiState())
    val state: StateFlow<DiscoveryUiState> = _state.asStateFlow()

    private val seenByMac = LinkedHashMap<String, DiscoveredWearable>()
    private var scanTimeoutJob: Job? = null
    private var activeCallback: ScanCallback? = null

    fun hasBluetoothPermissions(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }
    }

    @SuppressLint("MissingPermission")
    fun refreshBondedDevices() {
        val granted = hasBluetoothPermissions()
        val btMgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = btMgr?.adapter
        val enabled = adapter?.isEnabled == true

        if (!granted || !enabled) {
            _state.value = _state.value.copy(
                permissionsGranted = granted,
                bluetoothEnabled = enabled
            )
            return
        }
        val activeAdapter = adapter ?: return

        runCatching {
            val bonded = activeAdapter.bondedDevices.orEmpty()
            for (dev in bonded) {
                val mac = dev.address?.uppercase() ?: continue
                val name = dev.name?.takeIf { it.isNotBlank() } ?: "Устройство $mac"
                val cat = classify(name, emptyList())
                val prev = seenByMac[mac]
                seenByMac[mac] = DiscoveredWearable(
                    name = name,
                    mac = mac,
                    category = cat,
                    isBonded = true,
                    rssiDbm = prev?.rssiDbm
                )
            }
        }
        publishState(granted = true, enabled = true, scanning = activeCallback != null)
    }

    @SuppressLint("MissingPermission")
    fun startScan(durationMs: Long = 10_000L) {
        refreshBondedDevices()
        val granted = hasBluetoothPermissions()
        val btMgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = btMgr?.adapter
        if (!granted || adapter == null || !adapter.isEnabled) return

        stopScan()
        val scanner = adapter.bluetoothLeScanner ?: return
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val dev = result.device ?: return
                val mac = dev.address?.uppercase() ?: return
                val serviceUuids = result.scanRecord?.serviceUuids.orEmpty()
                val fe95Data = result.scanRecord?.getServiceData(XIAOMI_FE95_SERVICE)
                val rawName = result.scanRecord?.deviceName
                    ?: runCatching { dev.name }.getOrNull()
                    ?: ""
                val cat = classify(rawName, serviceUuids, fe95Data)
                // Only surface unnamed devices if they advertise WHOOP, S400, or Xiaomi service UUIDs
                if (rawName.isBlank() && cat == WearableCategory.OTHER) return

                val displayName = rawName.ifBlank {
                    when (cat) {
                        WearableCategory.WHOOP -> "WHOOP 5.0 MG"
                        WearableCategory.REDMI_WATCH -> "Redmi / Xiaomi Watch"
                        WearableCategory.XIAOMI_SCALE -> "Xiaomi Scale S400"
                        WearableCategory.OMRON_BP -> "Omron M7 Intelli IT"
                        WearableCategory.OTHER -> mac
                    }
                }
                val prev = seenByMac[mac]
                seenByMac[mac] = DiscoveredWearable(
                    name = if (prev != null && prev.name.isNotBlank() && rawName.isBlank()) prev.name else displayName,
                    mac = mac,
                    category = if (cat != WearableCategory.OTHER) cat else (prev?.category ?: WearableCategory.OTHER),
                    isBonded = prev?.isBonded == true,
                    rssiDbm = result.rssi
                )
                publishState(granted = true, enabled = true, scanning = true)
            }

            override fun onScanFailed(errorCode: Int) {
                stopScan()
            }
        }
        activeCallback = cb
        publishState(granted = true, enabled = true, scanning = true)

        runCatching {
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build()
            scanner.startScan(null, settings, cb)
        }.onFailure {
            stopScan()
            return
        }

        scanTimeoutJob?.cancel()
        scanTimeoutJob = scope.launch {
            delay(durationMs)
            stopScan()
        }
    }

    @SuppressLint("MissingPermission")
    fun stopScan() {
        scanTimeoutJob?.cancel()
        scanTimeoutJob = null
        val cb = activeCallback ?: return
        activeCallback = null
        val btMgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        if (hasBluetoothPermissions()) {
            runCatching { btMgr?.adapter?.bluetoothLeScanner?.stopScan(cb) }
        }
        publishState(
            granted = hasBluetoothPermissions(),
            enabled = btMgr?.adapter?.isEnabled == true,
            scanning = false
        )
    }

    private fun publishState(granted: Boolean, enabled: Boolean, scanning: Boolean) {
        val sorted = seenByMac.values.sortedWith(
            compareBy<DiscoveredWearable> { it.category.ordinal }
                .thenByDescending { it.isBonded }
                .thenByDescending { it.rssiDbm ?: Int.MIN_VALUE }
                .thenBy { it.name.lowercase() }
        )
        _state.value = DiscoveryUiState(
            permissionsGranted = granted,
            bluetoothEnabled = enabled,
            isScanning = scanning,
            devices = sorted
        )
    }

    companion object {
        private val WHOOP_GEN5_PARCEL = ParcelUuid(WhoopGattProfile.GEN5.service)
        private val WHOOP_GEN4_PARCEL = ParcelUuid(WhoopGattProfile.GEN4.service)
        private val XIAOMI_FE95_SERVICE = ParcelUuid(XiaomiUuids.BLE_SERVICE)
        private val OMRON_1810_PARCEL = ParcelUuid(OmronBpProtocol.SERVICE_BLOOD_PRESSURE)
        private val OMRON_FE4A_PARCEL = ParcelUuid(OmronBpProtocol.SERVICE_OMRON_FE4A)
        private val OMRON_LEGACY_PARCEL = ParcelUuid(OmronBpProtocol.SERVICE_OMRON_LEGACY)

        fun classify(
            name: String,
            serviceUuids: List<ParcelUuid>,
            fe95ServiceData: ByteArray? = null
        ): WearableCategory {
            val lower = name.lowercase()
            if (lower.contains("whoop") ||
                serviceUuids.any { it == WHOOP_GEN5_PARCEL || it == WHOOP_GEN4_PARCEL }
            ) {
                return WearableCategory.WHOOP
            }
            if (OmronBpProtocol.isLikelyOmronName(name) ||
                serviceUuids.any { it == OMRON_1810_PARCEL || it == OMRON_FE4A_PARCEL || it == OMRON_LEGACY_PARCEL }
            ) {
                return WearableCategory.OMRON_BP
            }
            if ((fe95ServiceData != null && XiaomiScaleS400Decoder.isS400ServiceData(fe95ServiceData)) ||
                lower.contains("scale") ||
                lower.contains("s400") ||
                lower.contains("mjtzc") ||
                lower.contains("yunmai")
            ) {
                return WearableCategory.XIAOMI_SCALE
            }
            if (XiaomiUuids.isSupportedRedmiWatch(name) ||
                lower.contains("redmi") ||
                lower.contains("xiaomi") ||
                lower.contains("mi watch") ||
                lower.contains("mi band") ||
                lower.contains("watch 6") ||
                serviceUuids.any { it == XIAOMI_FE95_SERVICE }
            ) {
                return WearableCategory.REDMI_WATCH
            }
            return WearableCategory.OTHER
        }
    }
}
