package dev.takt.app.protocol.xiaomi

import dev.takt.app.data.db.DayNoteEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchNoteReconcilerTest {

    private val today = "2026-12-24"

    @Test
    fun unlinkedFutureNotePushesOnReconnectAndPastNoteDoesNot() {
        val future = DayNoteEntity(id = 1, dateIso = "2026-12-24", hour = 14, minute = 0, text = "Купить кроссовки")
        val past = DayNoteEntity(id = 2, dateIso = "2026-12-20", hour = 9, minute = 0, text = "Старая заметка")

        val plan = WatchNoteReconciler.reconcile(
            localNotes = listOf(future, past),
            watchReminders = emptyList(),
            inFlightCreateNoteIds = emptySet(),
            todayIso = today
        )
        assertEquals(listOf(future), plan.watchCreates)
        assertTrue(plan.toInsert.isEmpty())
        assertTrue(plan.watchDeleteIds.isEmpty())
    }

    @Test
    fun linksUnlinkedNoteUsingTruncatedWatchTitleOver60Chars() {
        val longText = "Очень длинная заметка для проверки обрезки заголовка до шестидесяти символов и ещё немного текста"
        val note = DayNoteEntity(id = 3, dateIso = "2026-12-25", hour = 10, minute = 30, text = longText)
        val wr = XiaomiWireProto.WatchReminder(
            id = 42, year = 2026, month = 12, day = 25, hour = 10, minute = 30,
            title = WatchNoteReconciler.watchTitleFor(longText)
        )
        val plan = WatchNoteReconciler.reconcile(
            localNotes = listOf(note),
            watchReminders = listOf(wr),
            inFlightCreateNoteIds = emptySet(),
            todayIso = today
        )
        assertTrue(plan.watchCreates.isEmpty())
        assertTrue(plan.toInsert.isEmpty())
        assertEquals(1, plan.toUpdate.size)
        assertEquals(42, plan.toUpdate.first().watchReminderId)
    }

    @Test
    fun watchSideDeletionMarksLocalNoteCompletedWithoutLooping() {
        val linked = DayNoteEntity(
            id = 4, dateIso = "2026-12-24", hour = 12, minute = 0,
            text = "Позвонить врачу", completed = false, watchReminderId = 7
        )
        val plan = WatchNoteReconciler.reconcile(
            localNotes = listOf(linked),
            watchReminders = emptyList(),
            inFlightCreateNoteIds = emptySet(),
            todayIso = today
        )
        assertTrue(plan.watchCreates.isEmpty())
        assertEquals(1, plan.toUpdate.size)
        assertTrue(plan.toUpdate.first().completed)
        assertNull(plan.toUpdate.first().watchReminderId)
    }

    @Test
    fun pendingDeleteRemovesFromWatchThenHardDeletesOnceAbsent() {
        val note = DayNoteEntity(
            id = 5, dateIso = "2026-12-24", hour = 18, minute = 0,
            text = "Удалить меня", watchReminderId = 9, pendingDelete = true
        )
        val wr = XiaomiWireProto.WatchReminder(id = 9, year = 2026, month = 12, day = 24, hour = 18, minute = 0, title = "Удалить меня")

        val step1 = WatchNoteReconciler.reconcile(listOf(note), listOf(wr), emptySet(), today)
        assertEquals(listOf(9), step1.watchDeleteIds)
        assertTrue(step1.toInsert.isEmpty())
        assertTrue(step1.toHardDeleteIds.isEmpty())

        val step2 = WatchNoteReconciler.reconcile(listOf(note), emptyList(), emptySet(), today)
        assertEquals(listOf(5L), step2.toHardDeleteIds)
        assertTrue(step2.watchDeleteIds.isEmpty())
    }

    @Test
    fun dirtyEditSendsWatchEditAndClearsFlag() {
        val note = DayNoteEntity(
            id = 6, dateIso = "2026-12-25", hour = 15, minute = 15,
            text = "Новый текст", watchReminderId = 11, dirtyForWatch = true
        )
        val staleWr = XiaomiWireProto.WatchReminder(id = 11, year = 2026, month = 12, day = 25, hour = 14, minute = 0, title = "Старый текст")

        // Step 1: while watch still has stale data, emit watchEdit and keep dirtyForWatch until confirmed
        val step1 = WatchNoteReconciler.reconcile(listOf(note), listOf(staleWr), emptySet(), today)
        assertEquals(listOf(note), step1.watchEdits)
        assertTrue(step1.toUpdate.isEmpty())
        assertTrue(step1.toInsert.isEmpty())

        // Step 2: once watch snapshot reflects updated reminder, clear dirtyForWatch cleanly
        val updatedWr = XiaomiWireProto.WatchReminder(id = 11, year = 2026, month = 12, day = 25, hour = 15, minute = 15, title = "Новый текст")
        val step2 = WatchNoteReconciler.reconcile(listOf(note), listOf(updatedWr), emptySet(), today)
        assertTrue(step2.watchEdits.isEmpty())
        assertEquals(1, step2.toUpdate.size)
        assertEquals(false, step2.toUpdate.first().dirtyForWatch)
    }

    @Test
    fun importsWatchOriginatedReminderAndRespectsInFlightCreates() {
        val inFlight = DayNoteEntity(id = 7, dateIso = "2026-12-24", hour = 20, minute = 0, text = "В пути")
        val watchOnly = XiaomiWireProto.WatchReminder(id = 55, year = 2026, month = 12, day = 26, hour = 8, minute = 30, title = "С часов")

        val plan = WatchNoteReconciler.reconcile(
            localNotes = listOf(inFlight),
            watchReminders = listOf(watchOnly),
            inFlightCreateNoteIds = setOf(7L),
            todayIso = today
        )
        assertTrue(plan.watchCreates.isEmpty())
        assertEquals(1, plan.toInsert.size)
        assertEquals("С часов", plan.toInsert.first().text)
        assertEquals("2026-12-26", plan.toInsert.first().dateIso)
        assertEquals(55, plan.toInsert.first().watchReminderId)
    }
}
