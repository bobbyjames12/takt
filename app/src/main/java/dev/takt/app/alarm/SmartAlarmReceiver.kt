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
            action != SmartAlarmScheduler.ACTION_HARD_DEADLINE &&
            action != SmartAlarmScheduler.ACTION_RESTORE_WATCH_ALARM
        ) {
            return
        }

        val alarmId = intent.getLongExtra(SmartAlarmScheduler.EXTRA_ALARM_ID, -1L)
        val deadlineEpochSec = intent.getLongExtra(SmartAlarmScheduler.EXTRA_DEADLINE_EPOCH_SEC, -1L)

        val startedFgs = WearableSyncService.safeStart(
            context = context,
            action = action,
            alarmId = alarmId,
            deadlineEpochSec = deadlineEpochSec
        )
        if (!startedFgs) {
            // Never let Android 14/15 FGS start restrictions silently drop Smart Alarm wake windows or deadlines!
            val app = context.applicationContext as? TaktApplication ?: return
            val pending = goAsync()
            app.appScope.launch {
                try {
                    when (action) {
                        SmartAlarmScheduler.ACTION_RESTORE_WATCH_ALARM -> {
                            app.repository.restoreSuppressedWatchAlarms(app.xiaomiClient, app.smartAlarmEngine)
                        }
                        SmartAlarmScheduler.ACTION_HARD_DEADLINE -> {
                            val alarm = app.repository.resolveActiveUnifiedAlarm(alarmId) ?: return@launch
                            if (!alarm.enabled || alarm.pendingDelete) return@launch
                            app.smartAlarmEngine.triggerUnifiedHardDeadline(alarm) { reason ->
                                app.repository.markUnifiedAlarmTriggered(alarm.id, reason)
                            }
                            delay(500L)
                        }
                        SmartAlarmScheduler.ACTION_WINDOW_START -> {
                            val alarm = app.repository.resolveActiveUnifiedAlarm(alarmId) ?: return@launch
                            if (!alarm.enabled || alarm.pendingDelete || !alarm.smartEnabled) return@launch
                            val params = app.secureStore.getAlgorithmParams()
                            val baseline = SmartAlarmBaselineResolver.resolve(app.database.dao(), app.secureStore)
                            val resolvedDeadlineSec = deadlineEpochSec.takeIf { it > 0L }
                                ?: (System.currentTimeMillis() / 1000L + alarm.smartWindowMin.coerceIn(5, 60) * 60L)
                            app.smartAlarmEngine.startUnifiedWakeWindowMonitoring(
                                alarm = alarm,
                                baseline = baseline,
                                sensitivity = params.lightAlarmMotionSensitivity,
                                wearSite = params.wearSite,
                                windowDeadlineEpochSec = resolvedDeadlineSec,
                                onTriggered = { reason -> app.repository.markUnifiedAlarmTriggered(alarm.id, reason) }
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
