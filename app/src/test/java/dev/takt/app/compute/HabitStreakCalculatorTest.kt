package dev.takt.app.compute

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class HabitStreakCalculatorTest {

    private val today = LocalDate.of(2026, 12, 24)

    @Test
    fun currentStreakCountsTodayAndConsecutiveDays() {
        val dates = setOf(
            "2026-12-24",
            "2026-12-23",
            "2026-12-22",
            "2026-12-20" // gap breaks streak
        )
        val p = HabitStreakCalculator.compute(dates, today)
        assertTrue(p.doneToday)
        assertEquals(3, p.currentStreak)
        assertEquals(3, p.bestStreak)
        assertEquals(4, p.doneLast30Days)
        assertEquals(13, p.rate30dPct)
    }

    @Test
    fun currentStreakStaysAliveFromYesterdayBeforeCheckingToday() {
        val dates = setOf(
            "2026-12-23",
            "2026-12-22",
            "2026-12-21"
        )
        val p = HabitStreakCalculator.compute(dates, today)
        assertFalse(p.doneToday)
        assertEquals(3, p.currentStreak)
        assertEquals(3, p.bestStreak)
    }

    @Test
    fun currentStreakBreaksWhenTodayAndYesterdayMissed() {
        val dates = setOf(
            "2026-12-22",
            "2026-12-21",
            "2026-12-20",
            "2026-12-19"
        )
        val p = HabitStreakCalculator.compute(dates, today)
        assertFalse(p.doneToday)
        assertEquals(0, p.currentStreak)
        assertEquals(4, p.bestStreak)
    }

    @Test
    fun bestStreakTracksOlderLongerRunAndWindowsEndToday() {
        val dates = (1..10).map { LocalDate.of(2026, 11, it).toString() }.toSet() +
            setOf("2026-12-24", "2026-12-23")
        val p = HabitStreakCalculator.compute(dates, today)
        assertEquals(2, p.currentStreak)
        assertEquals(10, p.bestStreak)
        assertEquals(2, p.doneLast30Days)
        assertEquals(7, p.last7Days.size)
        assertEquals(today.toString(), p.last7Days.last().dateIso)
        assertTrue(p.last7Days.last().isToday)
        assertEquals("Чт", p.last7Days.last().dayOfWeekShortRu)
        assertEquals(28, p.last28Days.size)
        assertEquals(today.toString(), p.last28Days.last().dateIso)
    }
}
