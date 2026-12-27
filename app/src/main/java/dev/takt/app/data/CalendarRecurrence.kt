package dev.takt.app.data

import dev.takt.app.data.db.CalendarTaskEntity
import java.time.LocalDate

/** A concrete day-instance of a calendar task (one-off or one occurrence of a weekly series). */
data class TaskOccurrence(
    val task: CalendarTaskEntity,
    val dateIso: String,
    val completed: Boolean
) {
    val isRecurring: Boolean get() = task.repeatWeekday != null
}

/** Weekly recurrence expansion for [CalendarTaskEntity]. */
object CalendarRecurrence {

    fun csvSet(csv: String): Set<String> =
        csv.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()

    fun withDate(csv: String, dateIso: String, present: Boolean): String {
        val set = csvSet(csv).toMutableSet()
        if (present) set += dateIso else set -= dateIso
        return set.sorted().joinToString(",")
    }

    fun occursOn(task: CalendarTaskEntity, date: LocalDate): Boolean {
        val weekday = task.repeatWeekday
        val iso = date.toString()
        if (weekday == null) return task.dateIso == iso
        if (iso < task.dateIso) return false
        if (date.dayOfWeek.value != weekday) return false
        return iso !in csvSet(task.excludedDatesCsv)
    }

    fun isCompletedOn(task: CalendarTaskEntity, dateIso: String): Boolean =
        if (task.repeatWeekday == null) task.completed else dateIso in csvSet(task.completedDatesCsv)

    /** All occurrences in [from]..[to] inclusive, ordered by date then time. */
    fun expand(tasks: List<CalendarTaskEntity>, from: LocalDate, to: LocalDate): List<TaskOccurrence> {
        if (to.isBefore(from)) return emptyList()
        val out = ArrayList<TaskOccurrence>()
        var d = from
        while (!d.isAfter(to)) {
            val iso = d.toString()
            tasks.forEach { t ->
                if (occursOn(t, d)) out += TaskOccurrence(t, iso, isCompletedOn(t, iso))
            }
            d = d.plusDays(1)
        }
        return out.sortedWith(
            compareBy<TaskOccurrence>({ it.dateIso }, { it.task.startMinuteOfDay ?: -1 }, { it.task.id })
        )
    }

    fun onDate(tasks: List<CalendarTaskEntity>, date: LocalDate): List<TaskOccurrence> = expand(tasks, date, date)
}
