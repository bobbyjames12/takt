package dev.takt.app.service

import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanResult
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.util.Log
import dev.takt.app.TaktApplication
import kotlinx.coroutines.launch

/**
 * Hardware-filtered OS-managed BLE PendingIntent receiver for Omron M7 Intelli IT.
 * Automatically wakes TAKT and downloads blood pressure readings the instant the cuff finishes!
 */
class OmronBeaconReceiver : BroadcastReceiver() {
    companion object {
        private const val TAG = "TaktOmronBp"
        const val ACTION_OMRON_BEACON = "dev.takt.app.action.OMRON_BEACON"
    }

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent == null) return
        val results: List<ScanResult> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableArrayListExtra(BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT, ScanResult::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableArrayListExtra(BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT)
        }.orEmpty()
        if (results.isEmpty()) return

        val app = context.applicationContext as? TaktApplication ?: return
        val boundMac = app.secureStore.omronMac
        if (boundMac.isBlank()) return

        val receiverStartMs = SystemClock.elapsedRealtime()
        val pending = goAsync()
        app.appScope.launch {
            try {
                val fgsStarted = WearableSyncService.safeStart(context, WearableSyncService.ACTION_DEVICE_APPEARED)
                for (r in results) {
                    app.omronScanner.processExternalScanResult(r, boundMac)
                }
                if (!fgsStarted) {
                    val remainingMs = (7_000L - (SystemClock.elapsedRealtime() - receiverStartMs)).coerceAtLeast(0L)
                    if (remainingMs > 200L) {
                        app.omronClient.awaitActiveSync(remainingMs)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "PendingIntent Omron wake error: ${e.message}")
            } finally {
                pending.finish()
            }
        }
    }
}
