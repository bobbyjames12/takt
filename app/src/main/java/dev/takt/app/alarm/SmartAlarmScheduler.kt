package dev.takt.app.alarm

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import dev.takt.app.data.db.SmartAlarmEntity
import dev.takt.app.data.db.UnifiedAlarmEntity
import dev.takt.app.protocol.xiaomi.WatchAlarmReconciler
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

/**
 * Schedules exact Android AlarmManager wakeups for:
 *  1. Wake-window start (wakes WearableSyncService to stream WHOOP live HR/RR for AI Light-sleep detection)
 *  2. Hard-deadline fallback (guaranteed wake-up even if BLE dropped or user stayed in Deep/REM sleep)
 *  3. Post-deadline watch alarm restore (re-enables a repeating Redmi Watch alarm paused after early Light wake)
 */
object SmartAlarmScheduler {
    const val ACTION_WINDOW_START = "dev.takt.app.alarm.WINDOW_START"
    const val ACTION_HARD_DEADLINE = "dev.takt.app.alarm.HARD_DEADLINE"
    const val ACTION_RESTORE_WATCH_ALARM = "dev.takt.app.alarm.RESTORE_WATCH_ALARM"
    const val EXTRA_ALARM_ID = "extra_alarm_id"
    const val EXTRA_DEADLINE_EPOCH_SEC = "extra_deadline_epoch_sec"
    private const val REQ_WINDOW = 4101
    private const val REQ_DEADLINE = 4102
    private const val REQ_RESTORE_WATCH = 4105

    data class ScheduledOccurrence(
        val alarm: UnifiedAlarmEntity,
        val windowStart: LocalDateTime,
        val deadline: LocalDateTime
    )

    fun matchesDayOfWeek(alarm: UnifiedAlarmEntity, date: LocalDate): Boolean {
        val (mode, flags) = WatchAlarmReconciler.normalizeRepeat(alarm.repeatMode, alarm.repeatFlags)
        if (mode != 5) return true
        // DayOfWeek.MONDAY.value == 1 -> bit 0 (1), SUNDAY.value == 7 -> bit 6 (64)
        val bit = 1 shl (date.dayOfWeek.value - 1)
        return (flags and bit) != 0
    }

    /**
     * Pure multi-alarm scheduler: selects the earliest upcoming occurrence across all enabled
     * [UnifiedAlarmEntity] alarms (respecting once / daily / Mon–Sun bitmask, smart Light-sleep
     * windows, midnight crossings, and post-dismissal skip of the just-finished alarm).
     */
    fun computeNextOccurrence(
        alarms: List<UnifiedAlarmEntity>,
        now: LocalDateTime = LocalDateTime.now(),
        skipAlarmIds: Set<Long> = emptySet()
    ): ScheduledOccurrence? {
        val today = now.toLocalDate()
        var best: ScheduledOccurrence? = null

        for (alarm in alarms) {
            if (!alarm.enabled || alarm.pendingDelete) continue
            val winMin = if (alarm.smartEnabled) alarm.smartWindowMin.coerceIn(5, 60) else 0
            val alarmTime = LocalTime.of(alarm.hour.coerceIn(0, 23), alarm.minute.coerceIn(0, 59))
            val isSkipped = alarm.id in skipAlarmIds

            for (dayOffset in 0L..7L) {
                val candDate = today.plusDays(dayOffset)
                if (!matchesDayOfWeek(alarm, candDate)) continue
                val deadline = LocalDateTime.of(candDate, alarmTime)
                val windowStart = deadline.minusMinutes(winMin.toLong())

                // Already passed (allow 30s grace so an alarm set for current minute doesn't double-fire)
                if (!deadline.isAfter(now.plusSeconds(30))) continue
                // Skip the occurrence whose window we just woke/dismissed inside
                if (isSkipped && !now.isBefore(windowStart.minusMinutes(5)) && !deadline.isAfter(now.plusHours(12))) {
                    continue
                }

                val occ = ScheduledOccurrence(alarm = alarm, windowStart = windowStart, deadline = deadline)
                if (best == null ||
                    occ.deadline.isBefore(best.deadline) ||
                    (occ.deadline == best.deadline && occ.windowStart.isBefore(best.windowStart)) ||
                    (occ.deadline == best.deadline && occ.windowStart == best.windowStart && occ.alarm.id < best.alarm.id)
                ) {
                    best = occ
                }
                break
            }
        }
        return best
    }

    fun scheduleUnified(
        context: Context,
        alarms: List<UnifiedAlarmEntity>,
        skipAlarmIds: Set<Long> = emptySet(),
        now: LocalDateTime = LocalDateTime.now(),
        zone: ZoneId = ZoneId.systemDefault()
    ): ScheduledOccurrence? {
        cancel(context)
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

        // Always keep watch-restore wakeup armed if any repeating alarm is currently suppressed on the watch
        val nowMs = System.currentTimeMillis()
        val nextRestoreMs = alarms
            .filter { !it.pendingDelete && it.suppressedUntilEpochMs > 0L }
            .minOfOrNull { it.suppressedUntilEpochMs }
        if (nextRestoreMs != null) {
            val triggerRestoreMs = maxOf(nextRestoreMs + 1_000L, nowMs + 2_000L)
            setExact(am, triggerRestoreMs, pendingIntent(context, ACTION_RESTORE_WATCH_ALARM, REQ_RESTORE_WATCH))
        }

        val occ = computeNextOccurrence(alarms, now = now, skipAlarmIds = skipAlarmIds) ?: return null
        val deadlineMs = occ.deadline.atZone(zone).toInstant().toEpochMilli()
        val deadlineSec = deadlineMs / 1000L

        if (occ.alarm.smartEnabled && occ.windowStart.isBefore(occ.deadline)) {
            val startEpochMs = maxOf(occ.windowStart.atZone(zone).toInstant().toEpochMilli(), nowMs + 1_000L)
            if (startEpochMs < deadlineMs - 10_000L) {
                setExact(
                    am,
                    startEpochMs,
                    pendingIntent(context, ACTION_WINDOW_START, REQ_WINDOW, occ.alarm.id, deadlineSec)
                )
            }
        }
        setExact(
            am,
            deadlineMs,
            pendingIntent(context, ACTION_HARD_DEADLINE, REQ_DEADLINE, occ.alarm.id, deadlineSec)
        )
        return occ
    }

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
        am.cancel(pendingIntent(context, ACTION_RESTORE_WATCH_ALARM, REQ_RESTORE_WATCH))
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

    private fun pendingIntent(
        context: Context,
        action: String,
        reqCode: Int,
        alarmId: Long = -1L,
        deadlineEpochSec: Long = -1L
    ): PendingIntent {
        val intent = Intent(context, SmartAlarmReceiver::class.java).setAction(action).apply {
            if (alarmId > 0L) putExtra(EXTRA_ALARM_ID, alarmId)
            if (deadlineEpochSec > 0L) putExtra(EXTRA_DEADLINE_EPOCH_SEC, deadlineEpochSec)
        }
        return PendingIntent.getBroadcast(
            context,
            reqCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}
