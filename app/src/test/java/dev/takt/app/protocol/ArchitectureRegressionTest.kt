package dev.takt.app.protocol

import dev.takt.app.alarm.SmartAlarmScheduler
import dev.takt.app.compute.BloodPressureAnalyzer
import dev.takt.app.protocol.xiaomi.XiaomiScaleS400GattClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch

/**
 * Pure JVM regression suite covering shared BLE logging concurrency, clinical BP triple-session
 * flag preservation, Xiaomi S400 CSV parser boundaries, and SmartAlarmScheduler window edge cases.
 */
class ArchitectureRegressionTest {

    @Test
    fun bleDiagLoggerRotatesCleanlyUnderConcurrentWrites() {
        val tempFile = File.createTempFile("takt_ble_diag_", ".log")
        try {
            val threadCount = 8
            val linesPerThread = 50
            val startGate = CountDownLatch(1)
            val errors = CopyOnWriteArrayList<Throwable>()

            val workers = List(threadCount) { threadIdx ->
                Thread {
                    try {
                        startGate.await()
                        for (seq in 0 until linesPerThread) {
                            BleDiagLogger.appendToFile(
                                file = tempFile,
                                line = "thread=$threadIdx seq=$seq payload=deadbeef01234567",
                                maxBytes = 1024L,
                                keepLines = 20
                            )
                        }
                    } catch (t: Throwable) {
                        errors.add(t)
                    }
                }.apply { start() }
            }

            startGate.countDown()
            workers.forEach { worker ->
                worker.join(10_000L)
                assertFalse("Worker thread timed out", worker.isAlive)
            }

            assertTrue("Expected zero exceptions under concurrent writes, got: $errors", errors.isEmpty())
            assertTrue("Diagnostic log file must exist", tempFile.exists())
            assertTrue("Final file size must be non-empty", tempFile.length() > 0L)
            assertTrue(
                "Final file size must stay bounded <= 4096 bytes, got ${tempFile.length()}",
                tempFile.length() <= 4096L
            )

            val lines = tempFile.readLines(Charsets.UTF_8)
            assertTrue("Expected at least 20 rotated lines, got ${lines.size}", lines.size >= 20)
            val intactLineRegex = Regex("^\\d{2}:\\d{2}:\\d{2} thread=[0-7] seq=\\d{1,2} payload=deadbeef01234567$")
            lines.forEachIndexed { idx, line ->
                assertTrue("Corrupted or interleaved line #$idx: '$line'", intactLineRegex.matches(line))
            }
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun omronTripleSessionAnalyzerPreservesCuffLooseAndAfibFlags() {
        // Case 1: ESH 2023 drops cuffWrapLoose=true sub-reading #1 BEFORE averaging, using the 2 clean
        // sub-readings (132/82 + 130/80 -> 131/81) while preserving both anyCuffLoose and anyAfib flags.
        val eval = BloodPressureAnalyzer.evaluateTripleSession(
            listOf(
                BloodPressureAnalyzer.SingleBpInput(
                    sysMmHg = 148,
                    diaMmHg = 92,
                    pulseBpm = 78,
                    epochSec = 1_798_000_000L,
                    cuffWrapLoose = true,
                    afibDetected = false
                ),
                BloodPressureAnalyzer.SingleBpInput(
                    sysMmHg = 132,
                    diaMmHg = 82,
                    pulseBpm = 68,
                    epochSec = 1_798_000_060L,
                    cuffWrapLoose = false,
                    afibDetected = true
                ),
                BloodPressureAnalyzer.SingleBpInput(
                    sysMmHg = 130,
                    diaMmHg = 80,
                    pulseBpm = 66,
                    epochSec = 1_798_000_120L,
                    cuffWrapLoose = false,
                    afibDetected = false
                )
            )
        )

        assertEquals(BloodPressureAnalyzer.TripleMethod.TWO_READINGS_MEAN, eval.method)
        assertEquals(131, eval.finalSys)
        assertEquals(81, eval.finalDia)
        assertEquals(67, eval.finalPulse)
        assertEquals(1, eval.excludedArtifactSubReadings)
        assertFalse(eval.isArtifactCompromised)
        assertTrue("anyCuffLoose must be preserved even when reading #1 is excluded", eval.anyCuffLoose)
        assertTrue("anyAfib must be preserved across triple session", eval.anyAfib)
        assertFalse(eval.anyIhb)
        assertFalse(eval.anyMovement)
        assertEquals(3, eval.readings.size)

        // Case 2: clean alerting reaction (no cuff/motion artifacts) with afibDetected=true on dropped #1
        val evalAlerting = BloodPressureAnalyzer.evaluateTripleSession(
            listOf(
                BloodPressureAnalyzer.SingleBpInput(
                    sysMmHg = 150,
                    diaMmHg = 94,
                    pulseBpm = 80,
                    epochSec = 1_798_001_000L,
                    afibDetected = true
                ),
                BloodPressureAnalyzer.SingleBpInput(
                    sysMmHg = 136,
                    diaMmHg = 84,
                    pulseBpm = 70,
                    epochSec = 1_798_001_060L
                ),
                BloodPressureAnalyzer.SingleBpInput(
                    sysMmHg = 134,
                    diaMmHg = 82,
                    pulseBpm = 70,
                    epochSec = 1_798_001_120L
                )
            )
        )

        assertEquals(BloodPressureAnalyzer.TripleMethod.LAST_TWO_ALERTING_FILTERED, evalAlerting.method)
        assertEquals(135, evalAlerting.finalSys)
        assertEquals(83, evalAlerting.finalDia)
        assertEquals(15, evalAlerting.discardedFirstDeltaSys)
        assertEquals(0, evalAlerting.excludedArtifactSubReadings)
        assertTrue("anyAfib must be preserved even when reading #1 is filtered", evalAlerting.anyAfib)
        assertFalse(evalAlerting.anyCuffLoose)
    }

    @Test
    fun s400OnlineAndOfflineParsersHandleValidAndMalformedCsv() {
        // Valid 34-field offline CSV record (indices: [4]=weight*10, [5]=hr, [7]=epochSec, [31]=z50*10, [32]=z250*10)
        val validOffline = "10,1234567,1,1,812,67,0,1790000100,185,612,594,34,6,175,300,245,700,0,0,0,0,1740,4,38,82,753,43,150,600,435,128,4985,4312,0"
        // Out-of-range weights (<5.0 kg and >250.0 kg) must be rejected cleanly
        val tooLightOffline = "11,1234567,1,1,20,67,0,1790000200,185,612,594,34,6,175,300,245,700,0,0,0,0,1740,4,38,82,753,43,150,600,435,128,4985,4312,0"
        val tooHeavyOffline = "12,1234567,1,1,3500,67,0,1790000300,185,612,594,34,6,175,300,245,700,0,0,0,0,1740,4,38,82,753,43,150,600,435,128,4985,4312,0"
        val corruptOffline = "corrupt,csv,row,with,NaN,values"

        val mixedBatch = listOf(validOffline, tooLightOffline, tooHeavyOffline, corruptOffline, "").joinToString("_")
        val offlineRecs = XiaomiScaleS400GattClient.parseOfflineRecords(mixedBatch)

        assertEquals(1, offlineRecs.size)
        val off = offlineRecs.single()
        assertEquals(81.2, off.weightKg, 0.01)
        assertEquals(67, off.heartRateBpm)
        assertEquals(1_790_000_100L, off.epochSec)
        assertEquals(498.5, off.impedance50kOhm!!, 0.01)
        assertEquals(431.2, off.impedance250kOhm!!, 0.01)

        // Purely malformed offline payloads must return emptyList without throwing
        assertTrue(XiaomiScaleS400GattClient.parseOfflineRecords("").isEmpty())
        assertTrue(XiaomiScaleS400GattClient.parseOfflineRecords("___,,,___").isEmpty())
        assertTrue(XiaomiScaleS400GattClient.parseOfflineRecords((1..35).joinToString(",") { "bad$it" }).isEmpty())

        // Valid 32-field live siid=8 online final CSV (indices: [3]=weight*10, [4]=hr, [30]=z50*10, [31]=z250*10)
        val validOnline = "0,0,1,846,71,0,1790000200,215,630,582,36,7,110,412,254,749,0,0,0,0,1810,0,30,85,717,43,221,704,553,101,4620,4015"
        val on = XiaomiScaleS400GattClient.parseOnlineFinalRecord(validOnline)
        assertNotNull(on)
        assertEquals(84.6, on!!.weightKg, 0.01)
        assertEquals(71, on.heartRateBpm)
        assertEquals(462.0, on.impedance50kOhm!!, 0.01)
        assertEquals(401.5, on.impedance250kOhm!!, 0.01)

        // Out-of-range online weights and corrupt CSV must return null without throwing
        val tooLightOnline = "0,0,1,30,71,0,1790000200,215,630,582,36,7,110,412,254,749,0,0,0,0,1810,0,30,85,717,43,221,704,553,101,4620,4015"
        val tooHeavyOnline = "0,0,1,2800,71,0,1790000200,215,630,582,36,7,110,412,254,749,0,0,0,0,1810,0,30,85,717,43,221,704,553,101,4620,4015"
        assertNull(XiaomiScaleS400GattClient.parseOnlineFinalRecord(tooLightOnline))
        assertNull(XiaomiScaleS400GattClient.parseOnlineFinalRecord(tooHeavyOnline))
        assertNull(XiaomiScaleS400GattClient.parseOnlineFinalRecord(""))
        assertNull(XiaomiScaleS400GattClient.parseOnlineFinalRecord("1,2,3"))
        assertNull(XiaomiScaleS400GattClient.parseOnlineFinalRecord("a,b,c,not_a_weight,e,f,g,h,i,j"))
        assertNull(XiaomiScaleS400GattClient.parseOnlineFinalRecord(",,,,,,,,,"))
    }

    @Test
    fun smartAlarmSchedulerEdgeCases() {
        val dec24 = LocalDate.of(2026, 12, 24)

        // (a) Daytime window already passed today -> schedules tomorrow
        val (passedStart, passedEnd) = SmartAlarmScheduler.computeNextWindow(
            startTime = LocalTime.of(6, 30),
            endTime = LocalTime.of(7, 0),
            now = LocalDateTime.of(dec24, LocalTime.of(9, 15)),
            skipActiveWindow = false
        )
        assertEquals(LocalDateTime.of(dec24.plusDays(1), LocalTime.of(6, 30)), passedStart)
        assertEquals(LocalDateTime.of(dec24.plusDays(1), LocalTime.of(7, 0)), passedEnd)

        // (b) Midnight-crossing window 23:30-00:30 evaluated at 00:10 -> cleanly ordered future 60-minute window
        val nowAfterMidnight = LocalDateTime.of(dec24, LocalTime.of(0, 10))
        val (midnightStart, midnightEnd) = SmartAlarmScheduler.computeNextWindow(
            startTime = LocalTime.of(23, 30),
            endTime = LocalTime.of(0, 30),
            now = nowAfterMidnight,
            skipActiveWindow = false
        )
        assertEquals(LocalTime.of(23, 30), midnightStart.toLocalTime())
        assertEquals(LocalTime.of(0, 30), midnightEnd.toLocalTime())
        assertEquals(midnightStart.toLocalDate().plusDays(1), midnightEnd.toLocalDate())
        assertTrue("Midnight-crossing end must be after start", midnightEnd.isAfter(midnightStart))
        assertEquals(60L, Duration.between(midnightStart, midnightEnd).toMinutes())
        assertTrue("Hard deadline must lie in the future", midnightEnd.isAfter(nowAfterMidnight))

        // (c) skipActiveWindow = true during active window -> skips to next day (while false keeps today)
        val nowInsideWindow = LocalDateTime.of(dec24, LocalTime.of(7, 12))
        val (activeStart, activeEnd) = SmartAlarmScheduler.computeNextWindow(
            startTime = LocalTime.of(7, 0),
            endTime = LocalTime.of(7, 30),
            now = nowInsideWindow,
            skipActiveWindow = false
        )
        assertEquals(LocalDateTime.of(dec24, LocalTime.of(7, 0)), activeStart)
        assertEquals(LocalDateTime.of(dec24, LocalTime.of(7, 30)), activeEnd)

        val (skippedStart, skippedEnd) = SmartAlarmScheduler.computeNextWindow(
            startTime = LocalTime.of(7, 0),
            endTime = LocalTime.of(7, 30),
            now = nowInsideWindow,
            skipActiveWindow = true
        )
        assertEquals(LocalDateTime.of(dec24.plusDays(1), LocalTime.of(7, 0)), skippedStart)
        assertEquals(LocalDateTime.of(dec24.plusDays(1), LocalTime.of(7, 30)), skippedEnd)
    }
}
