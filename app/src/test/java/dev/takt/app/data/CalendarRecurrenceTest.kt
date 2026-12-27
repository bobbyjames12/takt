package dev.takt.app.data

import dev.takt.app.data.db.CalendarTaskEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class CalendarRecurrenceTest {

    private val fasting = CalendarTaskEntity(
        id = 1,
        dateIso = "2026-12-26", // Saturday
        title = "Голодание",
        startMinuteOfDay = null,
        repeatWeekday = 6
    )

    @Test
    fun weeklySeriesOccursOnlyOnSaturdaysFromStart() {
        val occ = CalendarRecurrence.expand(listOf(fasting), LocalDate.parse("2026-12-20"), LocalDate.parse("2027-01-17"))
        assertEquals(listOf("2026-12-26", "2027-01-02", "2027-01-09", "2027-01-16"), occ.map { it.dateIso })
    }

    @Test
    fun completionAndExclusionArePerOccurrence() {
        val t = fasting.copy(
            completedDatesCsv = CalendarRecurrence.withDate("", "2027-01-02", true),
            excludedDatesCsv = "2027-01-09"
        )
        val occ = CalendarRecurrence.expand(listOf(t), LocalDate.parse("2026-12-26"), LocalDate.parse("2027-01-16"))
        assertEquals(listOf("2026-12-26", "2027-01-02", "2027-01-16"), occ.map { it.dateIso })
        assertTrue(occ.first { it.dateIso == "2027-01-02" }.completed)
        assertFalse(occ.first { it.dateIso == "2026-12-26" }.completed)
    }

    @Test
    fun oneOffTaskKeepsLegacyBehaviour() {
        val t = CalendarTaskEntity(id = 2, dateIso = "2026-12-28", title = "x", completed = true)
        val occ = CalendarRecurrence.expand(listOf(t), LocalDate.parse("2026-12-21"), LocalDate.parse("2027-01-04"))
        assertEquals(1, occ.size)
        assertTrue(occ.single().completed)
    }
}
