package dev.takt.app.service

import android.companion.AssociationInfo
import android.companion.CompanionDeviceService
import android.os.Build
import androidx.annotation.RequiresApi

/**
 * Android CompanionDeviceService (API 31+):
 * The Android OS automatically wakes ТАКТ the moment Redmi Watch 6 Lite or WHOOP 5.0 MG
 * comes back into Bluetooth range after a run or swim — zero manual refresh required.
 */
@RequiresApi(Build.VERSION_CODES.S)
class TaktCompanionDeviceService : CompanionDeviceService() {

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onDeviceAppeared(address: String) {
        triggerSilentSync()
    }

    override fun onDeviceAppeared(associationInfo: AssociationInfo) {
        triggerSilentSync()
    }

    private fun triggerSilentSync() {
        WearableSyncService.safeStart(this, WearableSyncService.ACTION_DEVICE_APPEARED)
    }
}
