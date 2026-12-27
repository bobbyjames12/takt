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
 * Hardware-filtered OS-managed BLE scan PendingIntent receiver for Xiaomi Scale S400.
 *
 * Unlike regular ScanCallback scans (which Android throttles after 30 min and stops if the app
 * process is killed), this PendingIntent scan stays armed in the Bluetooth controller hardware
 * 24/7 — waking TAKT automatically the instant you step off the scale, with zero button taps!
 */
class ScaleBeaconReceiver : BroadcastReceiver() {
    companion object {
        private const val TAG = "TaktScaleS400"
        const val ACTION_SCALE_BEACON = "dev.takt.app.action.SCALE_BEACON"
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
        val key = app.secureStore.scaleBindKeyHex
        val tok = app.secureStore.scaleLoginTokenHex
        if (key.length < 32 && tok.length != 24) return
        val boundMac = app.secureStore.scaleMac

        val receiverStartMs = SystemClock.elapsedRealtime()
        val pending = goAsync()
        app.appScope.launch {
            try {
                // Best-effort service promotion (never throws on Android 14/15 FGS background restrictions)
                val fgsStarted = WearableSyncService.safeStart(context, WearableSyncService.ACTION_DEVICE_APPEARED)
                // Directly await passive packet Room commits BEFORE pending.finish() so Cached Apps Freezer
                // cannot kill the write mid-flight!
                for (r in results) {
                    app.scaleScanner.processExternalScanResultSuspend(r, boundMac, key)
                }
                // Only hold broadcast wake lock for GATT when FGS couldn't start, strictly bounded to <7s wall-clock
                // from onReceive entry so Android's 10s Broadcast ANR watchdog is never tripped.
                if (!fgsStarted) {
                    val remainingMs = (7_000L - (SystemClock.elapsedRealtime() - receiverStartMs)).coerceAtLeast(0L)
                    if (remainingMs > 200L) {
                        app.scaleGattClient.awaitActiveSync(remainingMs)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "PendingIntent scale decode error: ${e.message}")
            } finally {
                pending.finish()
            }
        }
    }
}
