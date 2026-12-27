package dev.takt.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import dev.takt.app.TaktApplication
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            val started = WearableSyncService.safeStart(context, WearableSyncService.ACTION_START)
            if (!started) {
                // On Android 15+, BOOT_COMPLETED FGS starts can be restricted — still re-arm Smart Alarm directly!
                val app = context.applicationContext as? TaktApplication ?: return
                val pending = goAsync()
                app.appScope.launch {
                    try {
                        val cfg = app.repository.getOrCreateSmartAlarm()
                        if (cfg.enabled) {
                            app.smartAlarmEngine.arm(cfg)
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (e: Exception) {
                        Log.w("TaktBootReceiver", "Failed to re-arm Smart Alarm on $action: ${e.message}")
                    } finally {
                        pending.finish()
                    }
                }
            }
        }
    }
}
