package dev.takt.app.protocol

import dev.takt.app.protocol.xiaomi.XiaomiWireProto
import dev.takt.app.protocol.xiaomi.XiaomiWorkoutParser
import dev.takt.app.service.watch.TaktPhoneDataSync
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkoutGpsAndSpoofingTest {

    @Test
    fun `WorkoutGpsFilter rejects null island, poor accuracy, and stale cached fixes`() {
        val filter = TaktPhoneDataSync.WorkoutGpsFilter()
        val now = 1_798_150_000_000L

        assertFalse(filter.accept(TaktPhoneDataSync.WorkoutGpsFilter.Fix(now, 0.0, 0.0, 5f), now))
        assertFalse(filter.accept(TaktPhoneDataSync.WorkoutGpsFilter.Fix(now, 60.05, 30.45, 40f), now))
        assertFalse(filter.accept(TaktPhoneDataSync.WorkoutGpsFilter.Fix(now, 60.05, 30.45, 0f), now))
        assertFalse(filter.accept(TaktPhoneDataSync.WorkoutGpsFilter.Fix(now - 25_000L, 60.05, 30.45, 5f), now))
        assertTrue(filter.accept(TaktPhoneDataSync.WorkoutGpsFilter.Fix(now, 60.05, 30.45, 6f), now))
    }

    @Test
    fun `WorkoutGpsFilter blocks 33 m_s EW circular GNSS spoofer and never re-anchors to it`() {
        val filter = TaktPhoneDataSync.WorkoutGpsFilter()
        val baseMs = 1_798_145_235_000L
        // First fix accepted (no prior reference), then every 1s step jumps ~33m (~0.0003 deg lat)
        assertTrue(filter.accept(TaktPhoneDataSync.WorkoutGpsFilter.Fix(baseMs, 59.881344, 30.551041, 8f), baseMs))
        var acceptedSpoofed = 0
        for (i in 1..20) {
            val t = baseMs + i * 1_000L
            val lat = 59.881344 + i * 0.00030 // ~33.4m per second
            val lon = 30.551041 + i * 0.00010
            if (filter.accept(TaktPhoneDataSync.WorkoutGpsFilter.Fix(t, lat, lon, 8f), t)) {
                acceptedSpoofed++
            }
        }
        assertEquals("Spoofer 33 m/s points must all be rejected", 0, acceptedSpoofed)
    }

    @Test
    fun `WorkoutGpsFilter accepts normal running and re-anchors cleanly after exiting spoof zone`() {
        val filter = TaktPhoneDataSync.WorkoutGpsFilter()
        val baseMs = 1_798_150_000_000L

        // Anchor initially on a spoofed point 18km away
        assertTrue(filter.accept(TaktPhoneDataSync.WorkoutGpsFilter.Fix(baseMs, 59.885, 30.540, 8f), baseMs))

        // Now real GPS arrives (~59.93, 30.33) moving at ~3.3 m/s (0.00003 deg/s)
        // First 3 fixes build consistency, 4th re-anchors and subsequent running fixes pass!
        var acceptedReal = 0
        for (i in 1..10) {
            val t = baseMs + i * 1_000L
            val lat = 59.930000 + i * 0.000030 // ~3.3m/s
            if (filter.accept(TaktPhoneDataSync.WorkoutGpsFilter.Fix(t, lat, 30.330000, 6f), t)) {
                acceptedReal++
            }
        }
        assertTrue("Expected real running fixes to re-anchor and pass, got $acceptedReal", acceptedReal >= 6)
    }

    @Test
    fun `XiaomiWireProto encodes batch activity ACK with multiple 7-byte file IDs`() {
        val batch = ByteArray(14) { it.toByte() }
        val cmd = XiaomiWireProto.buildActivityFetchAck(batch)
        assertTrue(cmd.size > 14)
    }
}
