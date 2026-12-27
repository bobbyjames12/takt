package dev.takt.app.compute

import dev.takt.app.data.db.DailySummaryEntity
import dev.takt.app.ui.components.HrZonesMeta
import dev.takt.app.ui.components.TaktFormatters
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HealthMonitorAndZonesTest {

    private fun sampleDay(
        date: String,
        hrv: Double = 70.0,
        rhr: Double = 51.0,
        resp: Double = 14.4,
        tempDelta: Double = 0.1,
        spo2: Double = 98.0,
        rec: Int = 80,
        sourceKind: String = "WHOOP_1HZ"
    ) = DailySummaryEntity(
        dateIso = date,
        recoveryPct = rec,
        recoveryLabelRu = "Высокое",
        hrvRmssdMs = hrv,
        hrvDeltaPct = 0,
        rhrBpm = rhr,
        strainScore = 13.0,
        strainTargetMin = 12.0,
        strainTargetMax = 15.5,
        stressScore0To3 = 1.1,
        stressLevelRu = "Умеренный",
        sleepTotalMin = 462,
        sleepNeedMin = 465,
        sleepDebtMin = 3,
        sleepEfficiencyPct = 92,
        sleepPerformancePct = 99,
        awakeMin = 18,
        lightMin = 240,
        deepMin = 110,
        remMin = 112,
        respiratoryRateBpm = resp,
        skinTempC = 33.4,
        skinTempDeltaC = tempDelta,
        spo2Pct = spo2,
        sleepStartEpochSec = 0L,
        sleepEndEpochSec = 0L,
        sourceKind = sourceKind
    )

    @Test
    fun `health monitor reports zero measured when day is null`() {
        val report = HealthMonitorEvaluator.evaluate(null, emptyList())
        assertEquals(0, report.measuredCount)
        assertEquals(0, report.inRangeCount)
        assertEquals(5, report.vitals.size)
    }

    @Test
    fun `health monitor flags out-of-range SpO2, skin temp, and HRV drop honestly`() {
        val baseline = listOf(
            sampleDay("2026-12-16", hrv = 74.0, rhr = 50.0),
            sampleDay("2026-12-17", hrv = 72.0, rhr = 51.0),
            sampleDay("2026-12-18", hrv = 75.0, rhr = 50.0),
            sampleDay("2026-12-19", hrv = 73.0, rhr = 51.0)
        )
        val sickDay = sampleDay(
            date = "2026-12-20",
            hrv = 48.0,      // >12% drop below 73.5 median -> BELOW_RANGE
            rhr = 59.0,      // +8.5 bpm above 50.5 median -> ABOVE_RANGE
            resp = 14.5,     // IN_RANGE
            tempDelta = 1.4, // > +0.6 C -> ABOVE_RANGE
            spo2 = 91.0,     // < 95% -> BELOW_RANGE
            rec = 28
        )
        val report = HealthMonitorEvaluator.evaluate(sickDay, listOf(sickDay) + baseline)
        assertEquals(5, report.measuredCount)
        assertEquals(1, report.inRangeCount) // ONLY respiratory rate in range!
        assertTrue(report.dailyOutlookRu.contains("1/5"))
    }

    @Test
    fun `health monitor isolates WHOOP_1HZ baselines from WHOOP_EXPORT rows`() {
        val exportHistory = listOf(
            sampleDay("2026-12-10", hrv = 34.0, rhr = 64.0, sourceKind = "WHOOP_EXPORT"),
            sampleDay("2026-12-11", hrv = 35.0, rhr = 63.0, sourceKind = "WHOOP_EXPORT"),
            sampleDay("2026-12-12", hrv = 33.0, rhr = 65.0, sourceKind = "WHOOP_EXPORT"),
            sampleDay("2026-12-13", hrv = 36.0, rhr = 62.0, sourceKind = "WHOOP_EXPORT")
        )
        val liveDay = sampleDay("2026-12-20", hrv = 55.0, rhr = 56.0, sourceKind = "WHOOP_1HZ")
        val report = HealthMonitorEvaluator.evaluate(liveDay, listOf(liveDay) + exportHistory)
        // Only 0 same-engine peers -> no fake +60% HRV delta or -8 bpm RHR delta!
        val hrvCell = report.vitals.first { it.key == "hrv" }
        val rhrCell = report.vitals.first { it.key == "rhr" }
        assertEquals(null, hrvCell.deltaText)
        assertEquals(null, rhrCell.deltaText)
    }

    @Test
    fun `hr zone percentages always sum to exactly 100 when non-empty`() {
        val zones = intArrayOf(180, 540, 1080, 585, 90)
        val pcts = HrZonesMeta.percentagesSumTo100(zones)
        assertEquals(100, pcts.sum())

        val empty = HrZonesMeta.percentagesSumTo100(intArrayOf(0, 0, 0, 0, 0))
        assertEquals(0, empty.sum())
    }

    @Test
    fun `sleep duration formats clearly as hours and minutes not clock time`() {
        assertEquals("7ч 42м", TaktFormatters.durationHm(462))
        assertEquals("8ч", TaktFormatters.durationHm(480))
        assertEquals("45м", TaktFormatters.durationHm(45))
    }

    @Test
    fun `spo2 rounding matches status so 95 percent display is never below range`() {
        val ok = HealthMonitorEvaluator.evaluate(sampleDay("2026-12-20", spo2 = 94.8), emptyList())
        val low = HealthMonitorEvaluator.evaluate(sampleDay("2026-12-20", spo2 = 94.0), emptyList())
        assertEquals(HealthMonitorEvaluator.VitalStatus.IN_RANGE, ok.vitals.first { it.key == "spo2" }.status)
        assertEquals(HealthMonitorEvaluator.VitalStatus.BELOW_RANGE, low.vitals.first { it.key == "spo2" }.status)
    }
}
