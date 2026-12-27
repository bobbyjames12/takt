package dev.takt.app.compute

import java.time.DayOfWeek
import java.time.LocalDate
import kotlin.math.roundToInt

/**
 * Pure JVM calculator for habit streaks, 30-day completion rate,
 * and 7-day / 28-day progress dot matrices.
 */
object HabitStreakCalculator {

    data class DayDot(
        val dateIso: String,
        val dayOfWeekShortRu: String,
        val dayOfMonth: Int,
        val completed: Boolean,
        val isToday: Boolean
    )

    data class HabitProgress(
        val currentStreak: Int,
        val bestStreak: Int,
        val doneToday: Boolean,
        val doneLast30Days: Int,
        val rate30dPct: Int,
        val last7Days: List<DayDot>,
        val last28Days: List<DayDot>
    )

    fun compute(
        completedDateIsos: Set<String>,
        today: LocalDate = LocalDate.now()
    ): HabitProgress {
        val dates = completedDateIsos
            .mapNotNull { iso -> runCatching { LocalDate.parse(iso) }.getOrNull() }
            .toSet()

        val doneToday = today in dates

        // Keep streak alive during the day before checking off today.
        val currentStreak = run {
            var cursor = when {
                doneToday -> today
                today.minusDays(1) in dates -> today.minusDays(1)
                else -> return@run 0
            }
            var count = 0
            while (cursor in dates) {
                count++
                cursor = cursor.minusDays(1)
            }
            count
        }

        val sorted = dates.sorted()
        var bestStreak = 0
        var run = 0
        var prev: LocalDate? = null
        for (d in sorted) {
            run = if (prev != null && prev.plusDays(1) == d) run + 1 else 1
            if (run > bestStreak) bestStreak = run
            prev = d
        }

        val cutoff30 = today.minusDays(29)
        val doneLast30Days = dates.count { !it.isBefore(cutoff30) && !it.isAfter(today) }
        val rate30dPct = ((doneLast30Days * 100.0) / 30.0).roundToInt().coerceIn(0, 100)

        fun buildWindow(days: Int): List<DayDot> = (days - 1 downTo 0).map { offset ->
            val d = today.minusDays(offset.toLong())
            DayDot(
                dateIso = d.toString(),
                dayOfWeekShortRu = weekdayShortRu(d.dayOfWeek),
                dayOfMonth = d.dayOfMonth,
                completed = d in dates,
                isToday = offset == 0
            )
        }

        return HabitProgress(
            currentStreak = currentStreak,
            bestStreak = bestStreak,
            doneToday = doneToday,
            doneLast30Days = doneLast30Days,
            rate30dPct = rate30dPct,
            last7Days = buildWindow(7),
            last28Days = buildWindow(28)
        )
    }

    fun weekdayShortRu(dow: DayOfWeek): String = when (dow) {
        DayOfWeek.MONDAY -> "Пн"
        DayOfWeek.TUESDAY -> "Вт"
        DayOfWeek.WEDNESDAY -> "Ср"
        DayOfWeek.THURSDAY -> "Чт"
        DayOfWeek.FRIDAY -> "Пт"
        DayOfWeek.SATURDAY -> "Сб"
        DayOfWeek.SUNDAY -> "Вс"
    }
}
