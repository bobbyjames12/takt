package dev.takt.app.protocol.xiaomi

import dev.takt.app.data.db.DayNoteEntity
import java.time.LocalDate

/**
 * Pure JVM two-way reconciler between local Room DayNoteEntity rows and
 * Redmi Watch 6 Lite reminders (Xiaomi Schedule service, CMD 17).
 *
 * Guarantees loop-free, offline-safe convergence:
 * - Completed or deleted local notes delete their counterpart on the watch.
 * - Active notes missing from the watch (after initial link) are marked completed locally
 *   instead of being resurrected on the watch.
 * - Unlinked active notes dated today or later push to the watch; in-flight creates are skipped.
 * - Unclaimed reminders on the watch import locally as active notes.
 */
object WatchNoteReconciler {

    const val MAX_WATCH_TITLE_LEN = 60

    fun watchTitleFor(text: String): String =
        text.trim().replace('\n', ' ').take(MAX_WATCH_TITLE_LEN)

    data class ReconcilePlan(
        val toInsert: List<DayNoteEntity>,
        val toUpdate: List<DayNoteEntity>,
        val toHardDeleteIds: List<Long>,
        val watchCreates: List<DayNoteEntity>,
        val watchEdits: List<DayNoteEntity>,
        val watchDeleteIds: List<Int>
    )

    fun reconcile(
        localNotes: List<DayNoteEntity>,
        watchReminders: List<XiaomiWireProto.WatchReminder>,
        inFlightCreateNoteIds: Set<Long>,
        todayIso: String
    ): ReconcilePlan {
        val watchById = watchReminders.associateBy { it.id }
        val claimedWatchIds = mutableSetOf<Int>()

        val toInsert = mutableListOf<DayNoteEntity>()
        val toUpdate = mutableListOf<DayNoteEntity>()
        val toHardDeleteIds = mutableListOf<Long>()
        val watchCreates = mutableListOf<DayNoteEntity>()
        val watchEdits = mutableListOf<DayNoteEntity>()
        val watchDeleteIds = mutableListOf<Int>()

        // Pass 1: pendingDelete and completed notes
        for (note in localNotes) {
            if (note.pendingDelete) {
                val wid = note.watchReminderId
                if (wid != null && wid in watchById) {
                    watchDeleteIds.add(wid)
                    claimedWatchIds.add(wid)
                } else {
                    toHardDeleteIds.add(note.id)
                }
            } else if (note.completed) {
                val wid = note.watchReminderId
                if (wid != null) {
                    if (wid in watchById) {
                        // Two-phase deletion: keep watchReminderId until confirmed gone from watch snapshot
                        // so a dropped BLE command never resurrects a duplicate active note!
                        watchDeleteIds.add(wid)
                        claimedWatchIds.add(wid)
                    } else {
                        toUpdate.add(note.copy(watchReminderId = null, dirtyForWatch = false))
                    }
                }
            }
        }

        // Pass 2: active notes already linked to a watch reminder ID
        for (note in localNotes) {
            if (note.pendingDelete || note.completed) continue
            val wid = note.watchReminderId ?: continue
            val wr = watchById[wid]
            if (wr != null) {
                claimedWatchIds.add(wid)
                val wrDate = runCatching { LocalDate.of(wr.year, wr.month, wr.day).toString() }.getOrNull()
                val expectedTitle = watchTitleFor(note.text)
                val matchesWatch = wrDate == note.dateIso &&
                    wr.hour == note.hour &&
                    wr.minute == note.minute &&
                    wr.title.trim() == expectedTitle
                if (note.dirtyForWatch) {
                    if (matchesWatch) {
                        toUpdate.add(note.copy(dirtyForWatch = false))
                    } else {
                        // Keep dirtyForWatch = true until confirmed reflected on watch
                        watchEdits.add(note)
                    }
                } else if (!matchesWatch && wrDate != null && wr.title.trim().isNotEmpty()) {
                    // Watch-side edit on a clean linked reminder -> sync back locally
                    toUpdate.add(
                        note.copy(
                            dateIso = wrDate,
                            hour = wr.hour.coerceIn(0, 23),
                            minute = wr.minute.coerceIn(0, 59),
                            text = wr.title.trim()
                        )
                    )
                }
            } else {
                // Disappeared from watch -> completed/deleted on the watch itself
                toUpdate.add(note.copy(completed = true, watchReminderId = null, dirtyForWatch = false))
            }
        }

        // Pass 3: active unlinked notes (match against unclaimed watch reminders, else push if today+)
        for (note in localNotes) {
            if (note.pendingDelete || note.completed || note.watchReminderId != null) continue
            val expectedTitle = watchTitleFor(note.text)
            val match = watchReminders.firstOrNull { wr ->
                if (wr.id in claimedWatchIds) return@firstOrNull false
                val wrDate = runCatching { LocalDate.of(wr.year, wr.month, wr.day).toString() }.getOrNull()
                wrDate == note.dateIso &&
                    wr.hour == note.hour &&
                    wr.minute == note.minute &&
                    wr.title.trim() == expectedTitle
            }
            if (match != null) {
                claimedWatchIds.add(match.id)
                toUpdate.add(note.copy(watchReminderId = match.id, dirtyForWatch = false))
            } else if (note.dateIso >= todayIso && note.id !in inFlightCreateNoteIds) {
                watchCreates.add(note)
            }
        }

        // Pass 4: import remaining unclaimed watch reminders
        for (wr in watchReminders) {
            if (wr.id in claimedWatchIds) continue
            val date = runCatching { LocalDate.of(wr.year, wr.month, wr.day) }.getOrNull() ?: continue
            val title = wr.title.trim()
            if (title.isEmpty()) continue
            toInsert.add(
                DayNoteEntity(
                    dateIso = date.toString(),
                    hour = wr.hour.coerceIn(0, 23),
                    minute = wr.minute.coerceIn(0, 59),
                    text = title,
                    completed = false,
                    watchReminderId = wr.id,
                    dirtyForWatch = false,
                    pendingDelete = false
                )
            )
        }

        return ReconcilePlan(
            toInsert = toInsert,
            toUpdate = toUpdate,
            toHardDeleteIds = toHardDeleteIds,
            watchCreates = watchCreates,
            watchEdits = watchEdits,
            watchDeleteIds = watchDeleteIds
        )
    }
}
