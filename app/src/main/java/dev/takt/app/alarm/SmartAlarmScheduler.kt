package dev.takt.app.alarm

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import dev.takt.app.data.db.SmartAlarmEntity
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

/**
 * Schedules exact Android AlarmManager wakeups for:
 *  1. Wake-window start (wakes WearableSyncService to stream WHOOP live HR/RR for Light-sleep detection)
 *  2. Hard-deadline fallback (guaranteed wake-up even if BLE dropped or user stayed in Deep sleep)
 */
object SmartAlarmScheduler {
    const val ACTION_WINDOW_START = "dev.takt.app.alarm.WINDOW_START"
    const val ACTION_HARD_DEADLINE = "dev.takt.app.alarm.HARD_DEADLINE"
    private const val REQ_WINDOW = 4101
    private const val REQ_DEADLINE = 4102

    /**
     * Pure window calculation handling midnight-crossing ranges (e.g. 23:45–00:15) and post-dismissal
     * next-day rollover without skipping tonight or re-firing today's already-finished window.
     */
    fun computeNextWindow(
        startTime: LocalTime,
        endTime: LocalTime,
        now: LocalDateTime = LocalDateTime.now(),
        skipActiveWindow: Boolean = false
    ): Pair<LocalDateTime, LocalDateTime> {
        val today = now.toLocalDate()
        var startDateTime = LocalDateTime.of(today, startTime)
        var endDateTime = if (endTime.isBefore(startTime)) {
            LocalDateTime.of(today.plusDays(1), endTime)
        } else {
            LocalDateTime.of(today, endTime)
        }
        val alreadyPassed = endDateTime.isBefore(now.plusMinutes(1))
        val insideOrNearCurrent = skipActiveWindow && !now.isBefore(startDateTime.minusMinutes(5))
        if (alreadyPassed || insideOrNearCurrent) {
            startDateTime = startDateTime.plusDays(1)
            endDateTime = endDateTime.plusDays(1)
        }
        return startDateTime to endDateTime
    }

    /**
     * Resolves the hard-deadline epoch second for the currently active (or immediately upcoming)
     * wake window, including midnight-crossing windows observed after 00:00.
     */
    fun computeWindowEndEpochSec(
        config: SmartAlarmEntity,
        now: LocalDateTime = LocalDateTime.now(),
        zone: ZoneId = ZoneId.systemDefault()
    ): Long {
        val startTime = LocalTime.of(config.windowStartHour, config.windowStartMinute)
        val endTime = LocalTime.of(config.windowEndHour, config.windowEndMinute)
        if (endTime.isBefore(startTime) && !now.toLocalTime().isAfter(endTime)) {
            val todayEnd = LocalDateTime.of(now.toLocalDate(), endTime)
            if (todayEnd.isAfter(now)) {
                return todayEnd.atZone(zone).toEpochSecond()
            }
        }
        val (_, endDateTime) = computeNextWindow(startTime, endTime, now, skipActiveWindow = false)
        return endDateTime.atZone(zone).toEpochSecond()
    }

    fun schedule(
        context: Context,
        config: SmartAlarmEntity,
        skipActiveWindow: Boolean = false
    ): Pair<Long, Long>? {
        cancel(context)
        if (!config.enabled) return null

        val now = LocalDateTime.now()
        val zone = ZoneId.systemDefault()
        val startTime = LocalTime.of(config.windowStartHour, config.windowStartMinute)
        val endTime = LocalTime.of(config.windowEndHour, config.windowEndMinute)
        val (startDateTime, endDateTime) = computeNextWindow(startTime, endTime, now, skipActiveWindow)

        val nowMs = System.currentTimeMillis()
        val startEpochMs = maxOf(startDateTime.atZone(zone).toInstant().toEpochMilli(), nowMs + 1_000L)
        val endEpochMs = endDateTime.atZone(zone).toInstant().toEpochMilli()

        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        setExact(am, startEpochMs, pendingIntent(context, ACTION_WINDOW_START, REQ_WINDOW))
        setExact(am, endEpochMs, pendingIntent(context, ACTION_HARD_DEADLINE, REQ_DEADLINE))
        return startEpochMs to endEpochMs
    }

    fun cancel(context: Context) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        am.cancel(pendingIntent(context, ACTION_WINDOW_START, REQ_WINDOW))
        am.cancel(pendingIntent(context, ACTION_HARD_DEADLINE, REQ_DEADLINE))
    }

    private fun setExact(am: AlarmManager, triggerAtMs: Long, pi: PendingIntent) {
        val canExact = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            am.canScheduleExactAlarms()
        } else true

        if (canExact) {
            val info = AlarmManager.AlarmClockInfo(triggerAtMs, pi)
            am.setAlarmClock(info, pi)
        } else {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi)
        }
    }

    private fun pendingIntent(context: Context, action: String, reqCode: Int): PendingIntent {
        val intent = Intent(context, SmartAlarmReceiver::class.java).setAction(action)
        return PendingIntent.getBroadcast(
            context,
            reqCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}
