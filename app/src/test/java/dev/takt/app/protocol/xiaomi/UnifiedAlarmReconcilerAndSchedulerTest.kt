package dev.takt.app.protocol.xiaomi

import dev.takt.app.alarm.SmartAlarmScheduler
import dev.takt.app.data.db.UnifiedAlarmEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime

class UnifiedAlarmReconcilerAndSchedulerTest {

    @Test
    fun `normalizeRepeat collapses 7-day weekly to daily and empty weekly to once`() {
        assertEquals(0 to 0, WatchAlarmReconciler.normalizeRepeat(0, 0x7F))
        assertEquals(1 to 0, WatchAlarmReconciler.normalizeRepeat(1, 0x1F))
        assertEquals(1 to 0, WatchAlarmReconciler.normalizeRepeat(5, 0x7F))
        assertEquals(0 to 0, WatchAlarmReconciler.normalizeRepeat(5, 0))
        assertEquals(5 to 0x1F, WatchAlarmReconciler.normalizeRepeat(5, 0x1F))

        assertEquals("Один раз", WatchAlarmReconciler.formatRepeatRu(0, 0))
        assertEquals("Ежедневно", WatchAlarmReconciler.formatRepeatRu(5, 0x7F))
        assertEquals("Пн–Пт", WatchAlarmReconciler.formatRepeatRu(5, 0x1F))
        assertEquals("Выходные", WatchAlarmReconciler.formatRepeatRu(5, 0x60))
        assertEquals("Пн, Ср", WatchAlarmReconciler.formatRepeatRu(5, (1 shl 0) or (1 shl 2)))
    }

    @Test
    fun `watch-created alarms map smart=1 to smartEnabled=true and smart=2 to normal`() {
        val watchSnapshot = listOf(
            XiaomiWireProto.WatchAlarm(id = 10, hour = 7, minute = 30, repeatMode = 1, repeatFlags = 0, enabled = true, smart = 1),
            XiaomiWireProto.WatchAlarm(id = 11, hour = 9, minute = 0, repeatMode = 5, repeatFlags = 0x60, enabled = true, smart = 2)
        )

        val plan = WatchAlarmReconciler.reconcile(
            localAlarms = emptyList(),
            watchAlarms = watchSnapshot,
            inFlightCreateAlarmIds = emptySet(),
            nowMs = 1_700_000_000_000L
        )

        assertEquals(2, plan.toInsert.size)
        val smart = plan.toInsert.first { it.watchAlarmId == 10 }
        val normal = plan.toInsert.first { it.watchAlarmId == 11 }
        assertTrue(smart.smartEnabled)
        assertEquals(30, smart.smartWindowMin)
        assertEquals(1, smart.watchSmartCode())

        assertFalse(normal.smartEnabled)
        assertEquals(2, normal.watchSmartCode())
        assertEquals(5, normal.repeatMode)
        assertEquals(0x60, normal.repeatFlags)
        assertTrue(plan.watchCreates.isEmpty())
        assertTrue(plan.watchEdits.isEmpty())
    }

    @Test
    fun `watch-side toggle off and edit mirror into app without ping-pong`() {
        val local = UnifiedAlarmEntity(
            id = 42L,
            hour = 7,
            minute = 30,
            enabled = true,
            repeatMode = 1,
            repeatFlags = 0,
            smartEnabled = true,
            watchAlarmId = 3,
            dirtyForWatch = false
        )
        val watchEdited = listOf(
            XiaomiWireProto.WatchAlarm(id = 3, hour = 8, minute = 15, repeatMode = 5, repeatFlags = 0x1F, enabled = false, smart = 2)
        )

        val plan = WatchAlarmReconciler.reconcile(
            localAlarms = listOf(local),
            watchAlarms = watchEdited,
            inFlightCreateAlarmIds = emptySet(),
            nowMs = 1_700_000_000_000L
        )

        assertEquals(setOf(42L), plan.disabledOnWatchLocalIds)
        assertEquals(1, plan.toUpdate.size)
        val updated = plan.toUpdate.single()
        assertEquals(8, updated.hour)
        assertEquals(15, updated.minute)
        assertEquals(5, updated.repeatMode)
        assertEquals(0x1F, updated.repeatFlags)
        assertFalse(updated.enabled)
        assertFalse(updated.smartEnabled)
        assertFalse(updated.dirtyForWatch)
        assertTrue(plan.watchEdits.isEmpty())

        // Second pass with updated state is a complete no-op
        val noop = WatchAlarmReconciler.reconcile(
            localAlarms = listOf(updated),
            watchAlarms = watchEdited,
            inFlightCreateAlarmIds = emptySet(),
            nowMs = 1_700_000_000_000L
        )
        assertTrue(noop.toInsert.isEmpty())
        assertTrue(noop.toUpdate.isEmpty())
        assertTrue(noop.toHardDeleteIds.isEmpty())
        assertTrue(noop.watchCreates.isEmpty())
        assertTrue(noop.watchEdits.isEmpty())
        assertTrue(noop.watchDeleteIds.isEmpty())
    }

    @Test
    fun `watch-side delete hard-deletes linked local row instead of resurrecting`() {
        val linked = UnifiedAlarmEntity(id = 7L, hour = 6, minute = 45, watchAlarmId = 99)
        val plan = WatchAlarmReconciler.reconcile(
            localAlarms = listOf(linked),
            watchAlarms = emptyList(),
            inFlightCreateAlarmIds = emptySet(),
            nowMs = 1_700_000_000_000L
        )
        assertEquals(listOf(7L), plan.toHardDeleteIds)
        assertTrue(plan.watchCreates.isEmpty())
        assertTrue(plan.watchDeleteIds.isEmpty())
    }

    @Test
    fun `app-side create deduplicates in-flight IDs and links once echoed by watch`() {
        val localNew = UnifiedAlarmEntity(
            id = 5L,
            hour = 7,
            minute = 0,
            enabled = true,
            repeatMode = 1,
            repeatFlags = 0,
            smartEnabled = true,
            watchAlarmId = null,
            dirtyForWatch = true
        )

        // Initial pass emits watch create
        val pass1 = WatchAlarmReconciler.reconcile(
            localAlarms = listOf(localNew),
            watchAlarms = emptyList(),
            inFlightCreateAlarmIds = emptySet(),
            nowMs = 1_700_000_000_000L
        )
        assertEquals(listOf(5L), pass1.watchCreates.map { it.id })

        // While in-flight, does NOT emit a second create
        val passInFlight = WatchAlarmReconciler.reconcile(
            localAlarms = listOf(localNew),
            watchAlarms = emptyList(),
            inFlightCreateAlarmIds = setOf(5L),
            nowMs = 1_700_000_000_000L
        )
        assertTrue(passInFlight.watchCreates.isEmpty())

        // Watch echoes newly created alarm with watch ID 12 -> links cleanly
        val watchEcho = listOf(
            XiaomiWireProto.WatchAlarm(id = 12, hour = 7, minute = 0, repeatMode = 1, repeatFlags = 0, enabled = true, smart = 1)
        )
        val passLink = WatchAlarmReconciler.reconcile(
            localAlarms = listOf(localNew),
            watchAlarms = watchEcho,
            inFlightCreateAlarmIds = setOf(5L),
            nowMs = 1_700_000_000_000L
        )
        assertTrue(passLink.toInsert.isEmpty())
        assertTrue(passLink.watchCreates.isEmpty())
        assertEquals(1, passLink.toUpdate.size)
        assertEquals(12, passLink.toUpdate.single().watchAlarmId)
        assertFalse(passLink.toUpdate.single().dirtyForWatch)
    }

    @Test
    fun `two-phase app-side delete waits for watch confirmation before hard delete`() {
        val pendingDel = UnifiedAlarmEntity(
            id = 9L,
            hour = 8,
            minute = 0,
            watchAlarmId = 4,
            pendingDelete = true
        )
        val watchStillHasIt = listOf(
            XiaomiWireProto.WatchAlarm(id = 4, hour = 8, minute = 0, repeatMode = 1, repeatFlags = 0, enabled = true, smart = 1)
        )

        val pass1 = WatchAlarmReconciler.reconcile(
            localAlarms = listOf(pendingDel),
            watchAlarms = watchStillHasIt,
            inFlightCreateAlarmIds = emptySet(),
            nowMs = 1_700_000_000_000L
        )
        assertEquals(listOf(4), pass1.watchDeleteIds)
        assertTrue(pass1.toHardDeleteIds.isEmpty())
        assertTrue(pass1.toInsert.isEmpty())

        // Next snapshot after watch deleted it -> hard delete locally
        val pass2 = WatchAlarmReconciler.reconcile(
            localAlarms = listOf(pendingDel),
            watchAlarms = emptyList(),
            inFlightCreateAlarmIds = emptySet(),
            nowMs = 1_700_000_010_000L
        )
        assertTrue(pass2.watchDeleteIds.isEmpty())
        assertEquals(listOf(9L), pass2.toHardDeleteIds)
    }

    @Test
    fun `early Light-sleep wake pauses repeating watch alarm until deadline then auto-restores`() {
        val tWake = 1_700_000_000_000L
        val suppressedUntil = tWake + 20 * 60_000L

        val localSuppressed = UnifiedAlarmEntity(
            id = 15L,
            hour = 7,
            minute = 30,
            enabled = true,
            repeatMode = 1,
            repeatFlags = 0,
            smartEnabled = true,
            watchAlarmId = 2,
            dirtyForWatch = true,
            suppressedUntilEpochMs = suppressedUntil
        )
        val watchEnabled = listOf(
            XiaomiWireProto.WatchAlarm(id = 2, hour = 7, minute = 30, repeatMode = 1, repeatFlags = 0, enabled = true, smart = 1)
        )

        // Step 1: during suppression window, push enabled=false to watch so it won't double-ring at 07:30
        val step1 = WatchAlarmReconciler.reconcile(
            localAlarms = listOf(localSuppressed),
            watchAlarms = watchEnabled,
            inFlightCreateAlarmIds = emptySet(),
            nowMs = tWake + 1_000L
        )
        assertEquals(1, step1.watchEdits.size)
        assertFalse(step1.watchEdits.single().watchAlarm.enabled)

        // Step 2: watch echoes enabled=false while still suppressed -> clear dirtyForWatch, keep local.enabled=true & suppression
        val watchPaused = listOf(
            XiaomiWireProto.WatchAlarm(id = 2, hour = 7, minute = 30, repeatMode = 1, repeatFlags = 0, enabled = false, smart = 1)
        )
        val step2 = WatchAlarmReconciler.reconcile(
            localAlarms = listOf(localSuppressed),
            watchAlarms = watchPaused,
            inFlightCreateAlarmIds = emptySet(),
            nowMs = tWake + 5_000L
        )
        assertTrue(step2.watchEdits.isEmpty())
        assertEquals(1, step2.toUpdate.size)
        val pausedLocal = step2.toUpdate.single()
        assertTrue(pausedLocal.enabled)
        assertFalse(pausedLocal.dirtyForWatch)
        assertEquals(suppressedUntil, pausedLocal.suppressedUntilEpochMs)

        // Step 3: after deadline passes, reconciler pushes enabled=true back to watch and clears suppressedUntilEpochMs
        val step3 = WatchAlarmReconciler.reconcile(
            localAlarms = listOf(pausedLocal),
            watchAlarms = watchPaused,
            inFlightCreateAlarmIds = emptySet(),
            nowMs = suppressedUntil + 2_000L
        )
        assertEquals(1, step3.watchEdits.size)
        assertTrue(step3.watchEdits.single().watchAlarm.enabled)
        assertEquals(1, step3.toUpdate.size)
        val restoringLocal = step3.toUpdate.single()
        assertTrue(restoringLocal.dirtyForWatch)
        assertEquals(0L, restoringLocal.suppressedUntilEpochMs)

        // Step 4: watch echoes enabled=true -> completely converged
        val step4 = WatchAlarmReconciler.reconcile(
            localAlarms = listOf(restoringLocal),
            watchAlarms = watchEnabled,
            inFlightCreateAlarmIds = emptySet(),
            nowMs = suppressedUntil + 5_000L
        )
        assertTrue(step4.watchEdits.isEmpty())
        assertEquals(1, step4.toUpdate.size)
        assertFalse(step4.toUpdate.single().dirtyForWatch)
        assertEquals(0L, step4.toUpdate.single().suppressedUntilEpochMs)
    }

    @Test
    fun `scheduler picks earliest weekday occurrence and honors Mon=bit0 through Sun=bit6`() {
        // 2026-12-25 is a Friday
        val fridayEvening = LocalDateTime.of(2026, 12, 25, 22, 0)
        assertTrue(
            SmartAlarmScheduler.matchesDayOfWeek(
                UnifiedAlarmEntity(repeatMode = 5, repeatFlags = 0x1F), // Mon-Fri
                LocalDate.of(2026, 12, 25) // Friday
            )
        )
        assertFalse(
            SmartAlarmScheduler.matchesDayOfWeek(
                UnifiedAlarmEntity(repeatMode = 5, repeatFlags = 0x1F), // Mon-Fri
                LocalDate.of(2026, 12, 26) // Saturday
            )
        )

        val weekdayAlarm = UnifiedAlarmEntity(id = 1L, hour = 7, minute = 0, enabled = true, repeatMode = 5, repeatFlags = 0x1F, smartEnabled = true, smartWindowMin = 30)
        val weekendAlarm = UnifiedAlarmEntity(id = 2L, hour = 9, minute = 30, enabled = true, repeatMode = 5, repeatFlags = 0x60, smartEnabled = false)
        val disabledAlarm = UnifiedAlarmEntity(id = 3L, hour = 6, minute = 0, enabled = false, repeatMode = 1)
        val deletingAlarm = UnifiedAlarmEntity(id = 4L, hour = 6, minute = 15, enabled = true, repeatMode = 1, pendingDelete = true)

        val next = SmartAlarmScheduler.computeNextOccurrence(
            alarms = listOf(weekdayAlarm, weekendAlarm, disabledAlarm, deletingAlarm),
            now = fridayEvening
        )
        assertNotNull(next)
        // Saturday 09:30 comes before Monday 07:00; normal alarm has windowStart == deadline
        assertEquals(2L, next!!.alarm.id)
        assertEquals(LocalDateTime.of(2026, 12, 26, 9, 30), next.deadline)
        assertEquals(next.deadline, next.windowStart)

        // Only weekday alarm enabled on Friday night -> schedules Monday Dec 28 at 06:30..07:00
        val nextMon = SmartAlarmScheduler.computeNextOccurrence(
            alarms = listOf(weekdayAlarm),
            now = fridayEvening
        )
        assertNotNull(nextMon)
        assertEquals(LocalDateTime.of(2026, 12, 28, 6, 30), nextMon!!.windowStart)
        assertEquals(LocalDateTime.of(2026, 12, 28, 7, 0), nextMon.deadline)
    }

    @Test
    fun `scheduler handles midnight-crossing smart window and post-dismissal skip rollover`() {
        val midnightAlarm = UnifiedAlarmEntity(
            id = 10L,
            hour = 0,
            minute = 10,
            enabled = true,
            repeatMode = 1,
            smartEnabled = true,
            smartWindowMin = 30
        )
        assertEquals(23 to 40, midnightAlarm.windowStartHourMinute())

        val lateEvening = LocalDateTime.of(2026, 12, 27, 23, 0)
        val occ = SmartAlarmScheduler.computeNextOccurrence(listOf(midnightAlarm), now = lateEvening)
        assertNotNull(occ)
        assertEquals(LocalDateTime.of(2026, 12, 27, 23, 40), occ!!.windowStart)
        assertEquals(LocalDateTime.of(2026, 12, 28, 0, 10), occ.deadline)

        // Early wake & dismiss at 07:10 inside 07:00..07:30 daily window -> skips today, rolls to tomorrow
        val morningAlarm = UnifiedAlarmEntity(
            id = 20L,
            hour = 7,
            minute = 30,
            enabled = true,
            repeatMode = 1,
            smartEnabled = true,
            smartWindowMin = 30
        )
        val dismissedAt = LocalDateTime.of(2026, 12, 27, 7, 10)
        val rolled = SmartAlarmScheduler.computeNextOccurrence(
            alarms = listOf(morningAlarm),
            now = dismissedAt,
            skipAlarmIds = setOf(20L)
        )
        assertNotNull(rolled)
        assertEquals(LocalDateTime.of(2026, 12, 28, 7, 0), rolled!!.windowStart)
        assertEquals(LocalDateTime.of(2026, 12, 28, 7, 30), rolled.deadline)

        // No enabled alarms returns null
        assertNull(SmartAlarmScheduler.computeNextOccurrence(emptyList(), now = dismissedAt))
    }
}
