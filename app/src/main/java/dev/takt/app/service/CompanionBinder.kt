package dev.takt.app.service

import android.annotation.SuppressLint
import android.bluetooth.le.ScanFilter
import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.BluetoothDeviceFilter
import android.companion.BluetoothLeDeviceFilter
import android.companion.CompanionDeviceManager
import android.content.Context
import android.content.IntentSender
import android.os.Build
import java.util.concurrent.Executor

/**
 * Android CompanionDeviceManager binder:
 * Requests OS-level companion association for WHOOP 5.0 MG / Redmi Watch 6 Lite so Android
 * automatically wakes TaktCompanionDeviceService whenever the wearable re-enters range —
 * zero manual refresh or background killing after a run.
 */
object CompanionBinder {

    @SuppressLint("MissingPermission")
    fun requestPresenceAssociation(
        context: Context,
        macAddress: String,
        isBleOnly: Boolean,
        onIntentSenderReady: (IntentSender) -> Unit,
        onAlreadyAssociated: () -> Unit,
        onUnsupportedOrFailed: () -> Unit
    ) {
        val cdm = context.getSystemService(Context.COMPANION_DEVICE_SERVICE) as? CompanionDeviceManager
        if (cdm == null) {
            onUnsupportedOrFailed()
            return
        }

        val normalizedMac = macAddress.trim().uppercase()
        if (isAlreadyAssociated(cdm, normalizedMac)) {
            startObservingIfSupported(cdm, normalizedMac)
            onAlreadyAssociated()
            return
        }

        val requestBuilder = AssociationRequest.Builder().setSingleDevice(true)
        if (isBleOnly) {
            // Match exact BLE peripheral by MAC address (fallback to unfiltered only if MAC is invalid)
            runCatching {
                val scanFilter = ScanFilter.Builder()
                    .setDeviceAddress(normalizedMac)
                    .build()
                BluetoothLeDeviceFilter.Builder()
                    .setScanFilter(scanFilter)
                    .build()
            }.onSuccess { filter ->
                requestBuilder.addDeviceFilter(filter)
            }.onFailure {
                requestBuilder.addDeviceFilter(BluetoothLeDeviceFilter.Builder().build())
            }
        } else {
            runCatching {
                BluetoothDeviceFilter.Builder()
                    .setAddress(normalizedMac)
                    .build()
            }.onSuccess { filter ->
                requestBuilder.addDeviceFilter(filter)
            }.onFailure {
                requestBuilder.addDeviceFilter(BluetoothDeviceFilter.Builder().build())
            }
        }
        val request = requestBuilder.build()

        val callback = object : CompanionDeviceManager.Callback() {
            @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
            override fun onDeviceFound(chooserLauncher: IntentSender) {
                onIntentSenderReady(chooserLauncher)
            }

            override fun onAssociationPending(intentSender: IntentSender) {
                onIntentSenderReady(intentSender)
            }

            override fun onAssociationCreated(associationInfo: AssociationInfo) {
                startObservingIfSupported(cdm, normalizedMac)
                onAlreadyAssociated()
            }

            override fun onFailure(error: CharSequence?) {
                onUnsupportedOrFailed()
            }
        }

        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val mainExecutor: Executor = context.mainExecutor
                cdm.associate(request, mainExecutor, callback)
            } else {
                @Suppress("DEPRECATION")
                cdm.associate(request, callback, null)
            }
        }.onFailure {
            onUnsupportedOrFailed()
        }
    }

    @SuppressLint("MissingPermission")
    fun startObservingIfSupported(cdm: CompanionDeviceManager, macAddress: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                @Suppress("DEPRECATION")
                cdm.startObservingDevicePresence(macAddress.trim().uppercase())
            }
        }
    }

    fun startObservingByContext(context: Context, macAddress: String) {
        val cdm = context.getSystemService(Context.COMPANION_DEVICE_SERVICE) as? CompanionDeviceManager ?: return
        startObservingIfSupported(cdm, macAddress)
    }

    private fun isAlreadyAssociated(cdm: CompanionDeviceManager, macUpper: String): Boolean {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                cdm.myAssociations.any { info ->
                    info.deviceMacAddress?.toString()?.uppercase() == macUpper
                }
            } else {
                @Suppress("DEPRECATION")
                cdm.associations.any { it.uppercase() == macUpper }
            }
        }.getOrDefault(false)
    }
}
