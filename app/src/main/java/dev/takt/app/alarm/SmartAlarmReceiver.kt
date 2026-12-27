package dev.takt.app.alarm

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import dev.takt.app.TaktApplication
import dev.takt.app.service.WearableSyncService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class SmartAlarmReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_DISMISS_ALARM = "dev.takt.app.alarm.DISMISS"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action == ACTION_DISMISS_ALARM) {
            (context.applicationContext as? TaktApplication)?.smartAlarmEngine?.dismiss()
            return
        }
        if (action != SmartAlarmScheduler.ACTION_WINDOW_START &&
            action != SmartAlarmScheduler.ACTION_HARD_DEADLINE
        ) {
            return
        }

        val startedFgs = WearableSyncService.safeStart(context, action)
        if (!startedFgs) {
            // Never let Android 14/15 FGS start restrictions silently drop Smart Alarm wake windows or deadlines!
            val app = context.applicationContext as? TaktApplication ?: return
            val pending = goAsync()
            app.appScope.launch {
                try {
                    when (action) {
                        SmartAlarmScheduler.ACTION_HARD_DEADLINE -> {
                            val cfg = app.repository.getOrCreateSmartAlarm()
                            if (!cfg.enabled) return@launch
                            app.smartAlarmEngine.triggerHardDeadline(cfg) { reason ->
                                app.repository.markAlarmTriggered(reason)
                            }
                            delay(500L)
                        }
                        SmartAlarmScheduler.ACTION_WINDOW_START -> {
                            val cfg = app.repository.getOrCreateSmartAlarm()
                            if (!cfg.enabled) return@launch
                            val params = app.secureStore.getAlgorithmParams()
                            val baseline = SmartAlarmBaselineResolver.resolve(app.database.dao(), app.secureStore)
                            val deadlineSec = SmartAlarmScheduler.computeWindowEndEpochSec(cfg)
                            app.smartAlarmEngine.startWakeWindowMonitoring(
                                config = cfg,
                                baseline = baseline,
                                sensitivity = params.lightAlarmMotionSensitivity,
                                wearSite = params.wearSite,
                                windowDeadlineEpochSec = deadlineSec,
                                onTriggered = { reason -> app.repository.markAlarmTriggered(reason) }
                            )
                            delay(500L)
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    Log.e("TaktSmartAlarm", "Fallback alarm handling failed for $action: ${e.message}", e)
                } finally {
                    pending.finish()
                }
            }
        }
    }
}
