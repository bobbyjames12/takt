package dev.takt.app.data

import dev.takt.app.compute.AlgorithmParams
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class WhoopExportImporterTest {

    @Test
    fun parsesOfficialWhoopExportZipIncludingOngoingBlankCycleAndMaxHr() {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            fun put(name: String, body: String) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(body.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
            put(
                "physiological_cycles.csv",
                """
                Cycle start time,Cycle end time,Cycle timezone,Recovery score %,Resting heart rate (bpm),Heart rate variability (ms),Skin temp (celsius),Blood oxygen %,Day Strain,Energy burned (cal),Max HR (bpm),Average HR (bpm),Sleep onset,Wake onset,Sleep performance %,Respiratory rate (rpm),Asleep duration (min),In bed duration (min),Light sleep duration (min),Deep (SWS) duration (min),REM duration (min),Awake duration (min),Sleep need (min),Sleep debt (min),Sleep efficiency %,Sleep consistency %
                2026-12-19 05:47:53,2026-12-20 06:35:41,UTC+03:00,98,60,50,34.37,94.88,13.4,2668,170,74,2026-12-19 05:47:53,2026-12-19 13:43:42,76,16.7,450,475,204,116,130,25,470,0,95,21
                2026-12-20 06:35:41,,UTC+03:00,94,60,59,34.40,96.13,,,,,2026-12-20 06:35:41,2026-12-20 13:47:10,75,16.9,379,431,188,108,83,52,506,12,96,43
                """.trimIndent()
            )
            put(
                "sleeps.csv",
                """
                Cycle start time,Cycle end time,Cycle timezone,Sleep onset,Wake onset,Sleep performance %,Respiratory rate (rpm),Asleep duration (min),In bed duration (min),Light sleep duration (min),Deep (SWS) duration (min),REM duration (min),Awake duration (min),Sleep need (min),Sleep debt (min),Sleep efficiency %,Sleep consistency %,Nap
                2026-12-19 05:47:53,2026-12-20 06:35:41,UTC+03:00,2026-12-19 16:00:00,2026-12-19 16:40:00,20,16.5,35,40,20,10,5,5,470,0,90,,true
                """.trimIndent()
            )
            put(
                "workouts.csv",
                """
                Cycle start time,Cycle end time,Cycle timezone,Workout start time,Workout end time,Duration (min),Activity name,Activity Strain,Energy burned (cal),Max HR (bpm),Average HR (bpm),HR Zone 1 %,HR Zone 2 %,HR Zone 3 %,HR Zone 4 %,HR Zone 5 %,GPS enabled
                2026-12-19 05:47:53,2026-12-20 06:35:41,UTC+03:00,2026-12-19 21:42:46,2026-12-19 22:20:46,38,Running,13.2,498.0,182,153,4,26,29,40,0,false
                """.trimIndent()
            )
            put(
                "journal_entries.csv",
                """
                Cycle start time,Cycle end time,Cycle timezone,Question text,Answered yes,Notes
                2026-12-19 05:47:53,2026-12-20 06:35:41,UTC+03:00,Consumed caffeine?,true,2 cups
                2026-12-19 05:47:53,2026-12-20 06:35:41,UTC+03:00,Hydrated sufficiently?,false,
                """.trimIndent()
            )
        }

        val bundle = WhoopExportImporter.parseZip(ByteArrayInputStream(baos.toByteArray()), AlgorithmParams())
        assertEquals(2, bundle.dailySummaries.size)
        val dec19 = bundle.dailySummaries.first { it.dateIso == "2026-12-19" }
        assertEquals("WHOOP_EXPORT", dec19.sourceKind)
        assertEquals(35, dec19.napMin)
        assertEquals(2668, dec19.energyKcal)
        assertEquals(16.7, dec19.respiratoryRateBpm!!, 0.01)

        assertEquals(1, bundle.workouts.size)
        assertEquals(182, bundle.observedMaxHr)
        assertEquals("OUTDOOR_RUN", bundle.workouts.single().sportKind)

        assertEquals(1, bundle.journalEntries.size)
        assertEquals(1, bundle.journalFactors.size)
        assertTrue(bundle.journalFactors.single().factorKey == "high_caffeine")
    }

    @Test
    fun keysByWakeOnsetSoTwoSameDateSleepStartsNeverDropADay() {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            fun put(name: String, body: String) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(body.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
            put(
                "physiological_cycles.csv",
                """
                Cycle start time,Cycle end time,Cycle timezone,Recovery score %,Resting heart rate (bpm),Heart rate variability (ms),Skin temp (celsius),Blood oxygen %,Day Strain,Energy burned (cal),Max HR (bpm),Average HR (bpm),Sleep onset,Wake onset,Sleep performance %,Respiratory rate (rpm),Asleep duration (min),In bed duration (min),Light sleep duration (min),Deep (SWS) duration (min),REM duration (min),Awake duration (min),Sleep need (min),Sleep debt (min),Sleep efficiency %,Sleep consistency %
                2026-12-09 02:00:00,2026-12-09 23:30:00,UTC+03:00,70,65,30,34.4,97,6.0,2200,150,75,2026-12-09 02:00:00,2026-12-09 09:00:00,80,16.5,400,420,200,100,100,20,470,0,95,50
                2026-12-09 23:30:00,2026-12-10 23:00:00,UTC+03:00,82,62,38,34.5,97,11.0,2600,172,78,2026-12-09 23:30:00,2026-12-10 07:30:00,90,16.6,460,480,230,110,120,20,470,0,96,60
                """.trimIndent()
            )
            put(
                "sleeps.csv",
                """
                Cycle start time,Cycle end time,Cycle timezone,Sleep onset,Wake onset,Sleep performance %,Respiratory rate (rpm),Asleep duration (min),In bed duration (min),Light sleep duration (min),Deep (SWS) duration (min),REM duration (min),Awake duration (min),Sleep need (min),Sleep debt (min),Sleep efficiency %,Sleep consistency %,Nap
                2026-12-09 23:30:00,2026-12-10 23:00:00,UTC+03:00,2026-12-10 15:00:00,2026-12-10 15:40:00,20,16.5,32,40,20,7,5,8,470,0,80,,true
                """.trimIndent()
            )
        }
        val bundle = WhoopExportImporter.parseZip(ByteArrayInputStream(baos.toByteArray()), AlgorithmParams())
        assertEquals(2, bundle.dailySummaries.size)
        val dec9 = bundle.dailySummaries.first { it.dateIso == "2026-12-09" }
        val dec10 = bundle.dailySummaries.first { it.dateIso == "2026-12-10" }
        assertEquals(0, dec9.napMin)
        assertEquals(32, dec10.napMin)
    }

    @Test
    fun multiDayGapDecaysEwmaAndAttributesJournalStrictlyNextDay() {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            fun put(name: String, body: String) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(body.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
            put(
                "physiological_cycles.csv",
                """
                Cycle start time,Cycle end time,Cycle timezone,Recovery score %,Resting heart rate (bpm),Heart rate variability (ms),Skin temp (celsius),Blood oxygen %,Day Strain,Energy burned (cal),Max HR (bpm),Average HR (bpm),Sleep onset,Wake onset,Sleep performance %,Respiratory rate (rpm),Asleep duration (min),In bed duration (min),Light sleep duration (min),Deep (SWS) duration (min),REM duration (min),Awake duration (min),Sleep need (min),Sleep debt (min),Sleep efficiency %,Sleep consistency %
                2026-12-01 01:00:00,2026-12-02 01:00:00,UTC+03:00,75,60,40,34.4,97,15.0,2900,175,80,2026-12-01 01:00:00,2026-12-01 08:30:00,88,16.5,430,450,210,110,110,20,470,0,96,60
                2026-12-04 01:00:00,2026-12-05 01:00:00,UTC+03:00,80,59,45,34.4,97,0.0,2100,120,65,2026-12-04 01:00:00,2026-12-04 08:30:00,90,16.5,450,470,220,115,115,20,470,0,96,65
                """.trimIndent()
            )
            put(
                "journal_entries.csv",
                """
                Cycle start time,Cycle end time,Cycle timezone,Question text,Answered yes,Notes
                2026-12-01 01:00:00,2026-12-02 01:00:00,UTC+03:00,Consumed caffeine?,true,1 cup
                """.trimIndent()
            )
        }
        val bundle = WhoopExportImporter.parseZip(ByteArrayInputStream(baos.toByteArray()), AlgorithmParams())
        val d1 = bundle.dailySummaries.first { it.dateIso == "2026-12-01" }
        val d4 = bundle.dailySummaries.first { it.dateIso == "2026-12-04" }
        assertTrue("3-day gap + 0.0 strain must decay ATL sharply (got ${d4.atlLoad} vs ${d1.atlLoad})", d4.atlLoad!! < d1.atlLoad!! - 2.0)
        assertEquals("2026-12-02", bundle.journalFactors.single().affectsMorningDateIso)
    }
}
