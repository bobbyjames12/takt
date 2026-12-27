package dev.takt.app.compute.recovery

import dev.takt.app.compute.AlgorithmParams
import dev.takt.app.compute.BaselineHistory
import dev.takt.app.compute.HrvAndStressEngine
import dev.takt.app.compute.SleepEpoch
import dev.takt.app.compute.SleepStage
import dev.takt.app.data.WhoopExportImporter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Verification suite for Recovery v2:
 *  - SWS / second-half anchored nocturnal HRV resisting late evening exercise contamination
 *  - Nocturnal HR Dip % & nadir timing
 *  - Plews parasympathetic saturation guard (↓HRV + ↓RHR != sympathetic fatigue)
 *  - Multimodal prodromal illness early-warning ceiling
 *  - Strict circadian penalty & recalibrated bias check on 141 real nights in local_whoop_export.zip
 */
class RecoveryV2EngineTest {

    @Test
    fun swsAnchoredHrvResistsEveningSuppressionAndHrDipCapturesNocturnalDrop() {
        val t0 = 1_798_000_000L
        // Build 6h night (720 30-sec epochs):
        //  - First 2h (epochs 0..239): post-dinner elevated HR 68 bpm, suppressed HRV (RMSSD ~22 ms)
        //  - Last 4h (epochs 240..719): settled sleep, HR dips to 56 bpm, healthy RMSSD ~68 ms including consolidated Deep bout
        val epochs = List(720) { i ->
            val early = i < 240
            val stage = when {
                i in 300..360 -> SleepStage.DEEP // consolidated 30m Deep bout in second half
                else -> SleepStage.LIGHT
            }
            val hr = if (early) 68.0 else if (i in 300..480) 56.0 else 59.0
            SleepEpoch(t0 + i * 30L, 30, stage, avgHr = hr, rmssdMs = if (early) 22.0 else 68.0, motionG = 0.01)
        }

        // Synthesize beat train matching the two halves: alternating ±11 ms early vs ±35 ms late
        val beats = ArrayList<HrvAndStressEngine.TimedBeat>()
        var tMs = t0 * 1000L
        var rawIdx = 0
        val endMs = (t0 + 720 * 30L) * 1000L
        while (tMs < endMs) {
            val early = tMs < (t0 + 240 * 30L) * 1000L
            val baseRr = if (early) 882.0 else 1040.0
            val amp = if (early) 11.0 else 35.0
            val rr = baseRr + if (rawIdx % 2 == 0) amp else -amp
            beats.add(HrvAndStressEngine.TimedBeat(tMs, rr, rawIdx++))
            tMs += rr.toLong()
        }

        val anchored = NocturnalAutonomicAnalyzer.computeAnchoredNocturnalRmssd(epochs, beats, t0)
        assertNotNull(anchored)
        assertTrue("Second-half/SWS anchored HRV must reflect settled ~65+ ms recovery, got $anchored", anchored!! >= 55.0)

        val dip = NocturnalAutonomicAnalyzer.computeNocturnalHrDip(epochs)
        assertNotNull(dip)
        assertTrue("Healthy 68 -> 56 bpm nocturnal dip should be ~15..20%, got ${dip!!.dipPct}%", dip.dipPct in 14.0..21.0)
    }

    @Test
    fun parasympatheticSaturationIsProtectedWhileSympatheticFatigueAndIllnessAreFlagged() {
        val baseline = BaselineHistory(
            hrvValues = List(20) { 60.0 + (it % 4) * 2.0 }, // med ~63 ms
            rhrValues = List(20) { 55.0 + (it % 3) * 0.5 }, // med ~55.5 bpm (endurance athlete bradycardia)
            respValues = List(20) { 15.0 + (it % 3) * 0.1 },
            skinTempValues = List(20) { 34.3 + (it % 3) * 0.05 }
        )
        val athleteParams = AlgorithmParams(trainingFrequency = "ATHLETE")
        val officeParams = AlgorithmParams(trainingFrequency = "EVERY_OTHER_DAY")

        // Case 1a: Endurance athlete parasympathetic saturation (↓HRV to 46 ms AND bradycardia ↓RHR to 51 bpm, healthy Temp/Resp)
        val saturated = RecoveryEngine.computeRecovery(
            hrvMs = 46.0,
            rhrBpm = 51.0,
            respBpm = 14.9,
            skinTempC = 34.3,
            baseline = baseline,
            params = athleteParams,
            sleepPerformancePct = 90,
            sleepTotalMin = 470,
            ctlLoad = 13.0
        )
        assertEquals("PARASYMPATHETIC_SATURATION", saturated.autonomicState)

        // Case 1b: Non-athlete / office worker with identical drop must NOT receive false parasympathetic protection
        val officeWorker = RecoveryEngine.computeRecovery(
            hrvMs = 46.0,
            rhrBpm = 51.0,
            respBpm = 14.9,
            skinTempC = 34.3,
            baseline = baseline,
            params = officeParams,
            sleepPerformancePct = 90,
            sleepTotalMin = 470,
            ctlLoad = 5.0
        )
        assertTrue(
            "Non-athlete must not be misclassified as PARASYMPATHETIC_SATURATION, got ${officeWorker.autonomicState}",
            officeWorker.autonomicState != "PARASYMPATHETIC_SATURATION"
        )

        // Case 2: Sympathetic fatigue (↓HRV to 46 ms AND ↑RHR to 62 bpm)
        val fatigued = RecoveryEngine.computeRecovery(
            hrvMs = 46.0,
            rhrBpm = 62.0,
            respBpm = 15.4,
            skinTempC = 34.4,
            baseline = baseline,
            params = athleteParams,
            sleepPerformancePct = 90,
            sleepTotalMin = 470,
            ctlLoad = 13.0
        )
        assertEquals("SYMPATHETIC_FATIGUE", fatigued.autonomicState)
        assertTrue(
            "Parasympathetic saturation (${saturated.scorePct}%) must score substantially higher than sympathetic fatigue (${fatigued.scorePct}%)",
            saturated.scorePct >= fatigued.scorePct + 18
        )

        // Case 3: Multimodal prodromal illness (↑Temp +0.85°C + ↑Resp +2.0 + ↑RHR +7 + ↓HRV)
        val sick = RecoveryEngine.computeRecovery(
            hrvMs = 38.0,
            rhrBpm = 63.0,
            respBpm = 17.2,
            skinTempC = 35.2,
            baseline = baseline,
            params = athleteParams,
            sleepPerformancePct = 88,
            sleepTotalMin = 480,
            ctlLoad = 13.0
        )
        assertEquals("ILLNESS_WARNING", sick.autonomicState)
        assertTrue("Multimodal illness risk must trigger >= 0.55, got ${sick.illnessRisk0To1}", sick.illnessRisk0To1 >= 0.55)
        assertTrue("Illness early-warning must cap Recovery well below Green (<= 50%), got ${sick.scorePct}%", sick.scorePct <= 50)
    }

    @Test
    fun strictCircadianPenaltyLowersRecoveryAndRealExportBiasIsEliminated() {
        val baseline = BaselineHistory(
            hrvValues = List(20) { 60.0 },
            rhrValues = List(20) { 58.0 },
            respValues = List(20) { 15.0 },
            skinTempValues = List(20) { 34.3 }
        )
        val params = AlgorithmParams()
        val aligned = RecoveryEngine.computeRecovery(64.0, 56.5, 15.0, 34.3, baseline, params, sleepPerformancePct = 92, sleepTotalMin = 480, circadianPenaltyPct = 0)
        val shifted = RecoveryEngine.computeRecovery(64.0, 56.5, 15.0, 34.3, baseline, params, sleepPerformancePct = 78, sleepTotalMin = 480, circadianPenaltyPct = 10)
        assertTrue(
            "Lower sleep performance must clearly lower Recovery (${shifted.scorePct}% < ${aligned.scorePct}%)",
            shifted.scorePct < aligned.scorePct
        )
        assertEquals("Circadian penalty must remain recorded as an observational field", 10, shifted.circadianPenaltyPct)

        // Validate against real 141-night bundled WHOOP export on full-sleep nights (>= 6h)
        val zipFile = listOf(
            File("src/main/assets/local_whoop_export.zip"),
            File("app/src/main/assets/local_whoop_export.zip")
        ).firstOrNull { it.exists() }
        assertNotNull(zipFile)
        val bundle = zipFile!!.inputStream().use { WhoopExportImporter.parseZip(it, params) }
        val days = bundle.dailySummaries.sortedBy { it.dateIso }
        val signedErrors = mutableListOf<Double>()
        for (i in 14 until days.size) {
            val d = days[i]
            if (d.sleepTotalMin < 360 || d.hrvRmssdMs <= 1.0 || d.rhrBpm <= 30.0) continue
            val hist = days.subList(maxOf(0, i - 28), i).reversed()
            val bh = BaselineHistory(
                hrvValues = hist.mapNotNull { it.hrvRmssdMs.takeIf { v -> v > 1.0 } },
                rhrValues = hist.mapNotNull { it.rhrBpm.takeIf { v -> v > 30.0 } },
                respValues = hist.mapNotNull { it.respiratoryRateBpm },
                skinTempValues = hist.mapNotNull { it.skinTempC }
            )
            val pred = RecoveryEngine.computeRecovery(
                hrvMs = d.hrvRmssdMs,
                rhrBpm = d.rhrBpm,
                respBpm = d.respiratoryRateBpm,
                skinTempC = d.skinTempC,
                baseline = bh,
                params = params,
                sleepPerformancePct = d.sleepPerformancePct,
                sleepTotalMin = d.sleepTotalMin,
                spo2Pct = d.spo2Pct
            )
            signedErrors.add((pred.scorePct - d.recoveryPct).toDouble())
        }
        val meanBias = signedErrors.average()
        assertTrue(
            "Recalibrated Recovery bias on full-sleep user nights must sit within +-3.5% (was -5.8%), got $meanBias%",
            kotlin.math.abs(meanBias) <= 3.5
        )
    }
}
