package dev.takt.app.scenarios

import dev.takt.app.compute.AlgorithmParams
import dev.takt.app.compute.BaselineHistory
import dev.takt.app.compute.HrvAndStressEngine
import dev.takt.app.compute.RecoveryStatus
import dev.takt.app.compute.SleepStageEngine
import dev.takt.app.compute.baseline.PersonalBaselineEngine
import dev.takt.app.compute.recovery.RecoveryEngine
import dev.takt.app.compute.sleep.CircadianAndSleepQualityEngine
import dev.takt.app.compute.sleep.PersonalStagePrior
import dev.takt.app.compute.strain.SignalConditioner
import dev.takt.app.compute.strain.StrainCalibration
import dev.takt.app.compute.strain.StrainEngine
import dev.takt.app.compute.strain.WhoopWearSite
import dev.takt.app.scenarios.RealisticTelemetryFixtures
import dev.takt.app.scenarios.RealisticTelemetryFixtures.NightConfig
import dev.takt.app.scenarios.RealisticTelemetryFixtures.WakingBlock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Permanent Pillar-1 Algorithm Verification Gate:
 * Sweeps the ENTIRE physiological parameter matrix (durations, signal quality regimes, chronotypes,
 * waking intensities, and daytime stress states) and enforces hard physiological corridors on EVERY cell.
 *
 * Designed specifically to catch error-cancellation & distribution-drift bugs (like Deep over-calling
 * on 3h nights, sudden cliffs in Recovery vs sleep duration, or Strain non-monotonicity) BEFORE
 * any APK ever reaches a real device.
 */
class AlgorithmCalibrationMatrixTest {

    private val zone: ZoneId = ZoneId.of("Europe/Moscow")

    @Test
    fun sleepV3CalibrationMatrix_allDurationsAndSignalRegimesStayInPhysiologicalCorridors() {
        val params = AlgorithmParams(baseSleepNeedMin = 480, wearSite = WhoopWearSite.RIGHT_WRIST)
        val bundle = RealisticTelemetryFixtures.loadBundledWhoopExport(params)
        val userRealPrior = PersonalBaselineEngine.computePersonalStagePrior(
            history = bundle.dailySummaries.sortedBy { it.dateIso },
            zoneId = zone
        )
        val emptyBase = BaselineHistory(emptyList(), emptyList(), emptyList(), emptyList())

        data class SleepCell(
            val label: String,
            val config: NightConfig,
            val prior: PersonalStagePrior,
            val deepPctRange: IntRange,
            val lightMinPct: Int,
            val remPctRange: IntRange,
            val maxConfidence: Double = 1.0,
            val minConfidence: Double = 0.0
        )

        val matrix = listOf(
            // Duration sweep with user's REAL 27.5%-Deep personal prior (2.5h, 3h, 4h, 6h, 8h, 9.5h)
            SleepCell("2.5h_realPrior", NightConfig(totalDurationMin = 160, sleepLatencyMin = 10, baselineRhrBpm = 62.0, baselineRmssdMs = 36.0, seed = 101L), userRealPrior, 12..48, 32, 0..32, minConfidence = 0.50),
            SleepCell("3.0h_realPrior", NightConfig(totalDurationMin = 190, sleepLatencyMin = 10, baselineRhrBpm = 62.0, baselineRmssdMs = 36.0, seed = 102L), userRealPrior, 15..48, 35, 0..30, minConfidence = 0.50),
            SleepCell("4.0h_realPrior", NightConfig(totalDurationMin = 250, sleepLatencyMin = 10, baselineRhrBpm = 62.0, baselineRmssdMs = 36.0, seed = 103L), userRealPrior, 14..46, 35, 4..32, minConfidence = 0.55),
            SleepCell("6.0h_realPrior", NightConfig(totalDurationMin = 370, sleepLatencyMin = 12, baselineRhrBpm = 62.0, baselineRmssdMs = 36.0, seed = 104L), userRealPrior, 14..40, 35, 10..34, minConfidence = 0.60),
            SleepCell("8.0h_realPrior", NightConfig(totalDurationMin = 490, sleepLatencyMin = 12, baselineRhrBpm = 62.0, baselineRmssdMs = 36.0, seed = 105L), userRealPrior, 14..38, 35, 14..34, minConfidence = 0.60),
            SleepCell("9.5h_realPrior", NightConfig(totalDurationMin = 580, sleepLatencyMin = 12, baselineRhrBpm = 62.0, baselineRmssdMs = 36.0, seed = 106L), userRealPrior, 12..36, 35, 15..36, minConfidence = 0.60),

            // Same 3h & 8h with default population prior
            SleepCell("3.0h_popPrior", NightConfig(totalDurationMin = 190, sleepLatencyMin = 10, baselineRhrBpm = 58.0, baselineRmssdMs = 55.0, seed = 107L), PersonalStagePrior(), 10..44, 35, 0..30, minConfidence = 0.50),
            SleepCell("8.0h_popPrior", NightConfig(totalDurationMin = 490, sleepLatencyMin = 12, baselineRhrBpm = 58.0, baselineRmssdMs = 55.0, seed = 108L), PersonalStagePrior(), 12..35, 35, 14..34, minConfidence = 0.60),

            // Adversarial signal regimes (alcohol suppresses early-night autonomic Deep -> 0..38%, 45m WASO, ectopics + saturation, missing RR)
            SleepCell("8.0h_alcohol", NightConfig(totalDurationMin = 480, sleepLatencyMin = 10, baselineRhrBpm = 62.0, baselineRmssdMs = 36.0, eveningAlcoholOrLateMeal = true, seed = 109L), userRealPrior, 0..38, 35, 10..34, minConfidence = 0.55),
            SleepCell("8.0h_waso45m", NightConfig(totalDurationMin = 480, sleepLatencyMin = 12, baselineRhrBpm = 60.0, baselineRmssdMs = 45.0, midNightAwakeningMin = 45, seed = 110L), userRealPrior, 12..38, 35, 10..34, minConfidence = 0.55),
            SleepCell("8.0h_noisyRR", NightConfig(totalDurationMin = 480, sleepLatencyMin = 12, baselineRhrBpm = 60.0, baselineRmssdMs = 45.0, ectopicBurstCount = 8, opticalSaturationBlocks = 4, motionBurstCount = 6, seed = 111L), userRealPrior, 12..38, 35, 12..34, minConfidence = 0.50),
            SleepCell("8.0h_noRR", NightConfig(totalDurationMin = 480, sleepLatencyMin = 12, baselineRhrBpm = 60.0, baselineRmssdMs = 45.0, includeRr = false, seed = 112L), userRealPrior, 10..36, 35, 10..36, maxConfidence = 0.50),
            SleepCell("3.0h_noRR", NightConfig(totalDurationMin = 190, sleepLatencyMin = 10, baselineRhrBpm = 62.0, baselineRmssdMs = 36.0, includeRr = false, seed = 113L), userRealPrior, 0..45, 35, 0..35, maxConfidence = 0.50)
        )

        var remPct3h = 0
        var remPct8h = 0
        println("=== SLEEP V3 CALIBRATION MATRIX ===")
        for (cell in matrix) {
            val night = RealisticTelemetryFixtures.generateNight1Hz(cell.config)
            val a = SleepStageEngine.analyzeNight(
                samples = night.samples,
                baseline = emptyBase,
                params = params,
                zoneId = zone,
                personalStagePrior = cell.prior
            )!!
            val expectedTib = (night.samples.size / 30.0 * 0.5).roundToInt()
            assertEquals("[${cell.label}] Hamilton minute conservation failed", expectedTib, a.awakeMin + a.lightMin + a.deepMin + a.remMin)

            val tot = a.totalSleepMin.coerceAtLeast(1)
            val deepPct = (a.deepMin * 100.0 / tot).roundToInt()
            val lightPct = (a.lightMin * 100.0 / tot).roundToInt()
            val remPct = (a.remMin * 100.0 / tot).roundToInt()

            if (cell.label == "3.0h_realPrior") remPct3h = remPct
            if (cell.label == "8.0h_realPrior") remPct8h = remPct

            println(
                "  %-15s | sleep=%3dm eff=%2d%% | deep=%3dm(%2d%%) light=%3dm(%2d%%) rem=%3dm(%2d%%) awake=%2dm | conf=%.2f"
                    .format(cell.label, a.totalSleepMin, a.efficiencyPct, a.deepMin, deepPct, a.lightMin, lightPct, a.remMin, remPct, a.awakeMin, a.stageConfidence0To1)
            )

            assertTrue("[${cell.label}] Deep%=$deepPct% out of corridor ${cell.deepPctRange}", deepPct in cell.deepPctRange)
            assertTrue("[${cell.label}] Light%=$lightPct% below minimum ${cell.lightMinPct}%", lightPct >= cell.lightMinPct)
            assertTrue("[${cell.label}] REM%=$remPct% out of corridor ${cell.remPctRange}", remPct in cell.remPctRange)
            assertTrue("[${cell.label}] stageConfidence=${a.stageConfidence0To1} out of [${cell.minConfidence}..${cell.maxConfidence}]", a.stageConfidence0To1 in cell.minConfidence..cell.maxConfidence)
        }
        assertTrue("REM share must grow on 8h ($remPct8h%) vs 3h ($remPct3h%) per ultradian biology", remPct8h > remPct3h)
    }

    @Test
    fun recoveryAndCircadianMatrix_smoothDurationCurveAndChronotypeFairness() {
        val params = AlgorithmParams(baseSleepNeedMin = 480)
        val steadyBase = BaselineHistory(
            hrvValues = List(21) { 45.0 + (it % 3) * 2.0 },
            rhrValues = List(21) { 61.0 + (it % 3) * 0.5 },
            respValues = List(14) { 14.4 },
            skinTempValues = List(14) { 34.4 }
        )

        // 1. Sleep duration sweep 90m..540m: NO_NIGHT_DATA strictly < 120m, then smooth monotonic rise with NO > 20pt cliff!
        val under2h = RecoveryEngine.computeRecovery(
            hrvMs = 46.0, rhrBpm = 61.0, respBpm = 14.4, skinTempC = 34.4,
            baseline = steadyBase, params = params, sleepTotalMin = 95, sleepNeedMin = 480
        )
        assertEquals("< 120m sleep must yield NO_NIGHT_DATA", RecoveryStatus.NO_NIGHT_DATA, under2h.status)

        // 15-minute grid sweep across 120..540m: strictly monotonic & C∞ smooth (zero > 9pt step jumps!)
        var prevScore = -1
        println("=== RECOVERY DURATION CURVE ===")
        for (dur in 120..540 step 15) {
            val res = RecoveryEngine.computeRecovery(
                hrvMs = 47.0, rhrBpm = 61.0, respBpm = 14.4, skinTempC = 34.4,
                baseline = steadyBase, params = params, sleepTotalMin = dur, sleepNeedMin = 480, wasoMin = 15
            )
            assertEquals("Valid duration ${dur}m must not be NO_NIGHT_DATA", RecoveryStatus.READY, res.status)
            if (dur % 60 == 0) {
                println("  sleep=%3dm -> recovery=%2d%% (%s)".format(dur, res.scorePct, res.stateLabelRu))
            }
            if (prevScore >= 0) {
                assertTrue("Recovery must be monotonically non-decreasing across duration ($dur: ${res.scorePct} vs prev $prevScore)", res.scorePct >= prevScore)
                assertTrue("Recovery must be C-infinity smooth without > 9pt jump per 15m ($dur: +${res.scorePct - prevScore})", res.scorePct - prevScore <= 9)
            }
            prevScore = res.scorePct
        }

        // 2. Chronotype bedtime matrix across 21:00..05:00 (Early Bird 22:00 vs Night Owl 02:30)
        val earlyWindows = (1..10).map { d ->
            val s = LocalDate.of(2026, 12, d).atTime(22, 0).atZone(zone).toEpochSecond()
            s to (s + 8L * 3600L)
        }
        val owlWindows = (1..10).map { d ->
            val s = LocalDate.of(2026, 12, d).atTime(2, 15).atZone(zone).toEpochSecond()
            s to (s + 8L * 3600L)
        }
        val earlyAt2315 = CircadianAndSleepQualityEngine.evaluateCircadian(
            sleepStartEpochSec = LocalDate.of(2026, 12, 11).atTime(23, 15).atZone(zone).toEpochSecond(),
            sleepEndEpochSec = LocalDate.of(2026, 12, 12).atTime(7, 15).atZone(zone).toEpochSecond(),
            priorSleepWindows = earlyWindows, zoneId = zone, personalChronotypeBedNoonMin = 600
        )
        val owlAt0215 = CircadianAndSleepQualityEngine.evaluateCircadian(
            sleepStartEpochSec = LocalDate.of(2026, 12, 11).atTime(2, 15).atZone(zone).toEpochSecond(),
            sleepEndEpochSec = LocalDate.of(2026, 12, 11).atTime(10, 15).atZone(zone).toEpochSecond(),
            priorSleepWindows = owlWindows, zoneId = zone, personalChronotypeBedNoonMin = 870
        )
        val owlAt0530 = CircadianAndSleepQualityEngine.evaluateCircadian(
            sleepStartEpochSec = LocalDate.of(2026, 12, 11).atTime(5, 30).atZone(zone).toEpochSecond(),
            sleepEndEpochSec = LocalDate.of(2026, 12, 11).atTime(11, 30).atZone(zone).toEpochSecond(),
            priorSleepWindows = owlWindows, zoneId = zone, personalChronotypeBedNoonMin = 870
        )
        assertEquals("Early bird at 23:15 must have 0 dark-window delay", 0, earlyAt2315.latePhaseDelayMin)
        assertEquals("Night owl at 02:15 must have 0 recovery penalty", 0, owlAt0215.recoveryPenaltyPct)
        assertTrue("Night owl chaotic 05:30 shift must incur >= 6% recovery penalty", owlAt0530.recoveryPenaltyPct >= 6)
    }

    @Test
    fun strainAndDaytimeStressMatrix_monotonicLadderWeibullExactnessAndLocomotionMasking() {
        val params = AlgorithmParams(maxHrBpm = 195, wearSite = WhoopWearSite.RIGHT_WRIST)
        val wear = params.wearSite.profile()

        // 1. Exact Weibull invertibility sweep across 0.0..20.9
        for (cal in listOf(StrainCalibration.DEFAULT, StrainCalibration(165.0, 0.58, 3.35), StrainCalibration(260.0, 0.68, 4.05))) {
            var s = 0.0
            while (s <= 20.85) {
                val load = StrainEngine.strain21ToLinearLoad(s, cal)
                val back = StrainEngine.linearLoadToStrain21(load, cal)
                assertTrue("Weibull inverse drift > 1e-4 at s=$s: got $back", abs(back - s) < 1e-4)
                s += 0.5
            }
        }

        // 2. Monotonic Strain ladder across real waking activities
        val regimes = listOf(
            "Desk_2h" to listOf(WakingBlock.CalmDesk(durationMin = 120)),
            "Walk_30m" to listOf(WakingBlock.CalmDesk(durationMin = 90), WakingBlock.BriskCommuteWalk(durationMin = 30, targetHrBpm = 114)),
            "EasyRun_30m" to listOf(WakingBlock.CalmDesk(durationMin = 90), WakingBlock.OutdoorRun(durationMin = 30, startHrBpm = 125, peakHrBpm = 152)),
            "TempoRun_45m" to listOf(WakingBlock.CalmDesk(durationMin = 75), WakingBlock.OutdoorRun(durationMin = 45, startHrBpm = 135, peakHrBpm = 180)),
            "LongRun_75m" to listOf(WakingBlock.CalmDesk(durationMin = 45), WakingBlock.OutdoorRun(durationMin = 75, startHrBpm = 135, peakHrBpm = 182))
        )
        val scores = ArrayList<Pair<String, Double>>()
        println("=== STRAIN MONOTONIC LADDER ===")
        for ((idx, pair) in regimes.withIndex()) {
            val (label, blocks) = pair
            val day = RealisticTelemetryFixtures.generateWakingDay1Hz(
                sleepRhrBpm = 58.0, sleepRmssdMs = 55.0, wearSite = WhoopWearSite.RIGHT_WRIST,
                blocks = blocks, seed = 3001L + idx
            )
            val cond = SignalConditioner.condition(day.samples, wear)
            val wins = day.workouts.map { StrainEngine.WorkoutTimeWindow(it.startEpochSec, it.endEpochSec) }
            val strain = StrainEngine.computeDailyStrain1Hz(
                conditionedWaking = cond, restingHrBpm = 58.0, params = params,
                workoutWindows = wins, recoveryScorePct = 72
            )
            scores.add(label to strain.score0To21)
            println("  %-14s -> strain=%5.2f kcal=%4d".format(label, strain.score0To21, strain.energyKcal))
        }
        for (i in 1 until scores.size) {
            assertTrue(
                "Strain must rise monotonically: ${scores[i].first} (${scores[i].second}) > ${scores[i - 1].first} (${scores[i - 1].second})",
                scores[i].second > scores[i - 1].second
            )
        }
        assertTrue("2h calm desk must stay <= 3.0 Strain, got ${scores.first().second}", scores.first().second <= 3.0)
        assertTrue("75m hard run must reach >= 14.0 Strain, got ${scores.last().second}", scores.last().second >= 14.0)

        // 3. Daytime Stress Matrix: Calm Desk < Cognitive Stress, AND Walking/Running is cleanly masked (never fake 3.0 stress!)
        val stressDay = RealisticTelemetryFixtures.generateWakingDay1Hz(
            sleepRhrBpm = 58.0, sleepRmssdMs = 60.0, wearSite = WhoopWearSite.RIGHT_WRIST,
            blocks = listOf(
                WakingBlock.CalmDesk(durationMin = 90),
                WakingBlock.StressfulMeeting(durationMin = 45, hrDeltaAboveCalmDesk = 26.0),
                WakingBlock.CalmDesk(durationMin = 60),
                WakingBlock.OutdoorRun(durationMin = 45, startHrBpm = 135, peakHrBpm = 178),
                WakingBlock.CalmDesk(durationMin = 60)
            ),
            seed = 3101L
        )
        val condStress = SignalConditioner.condition(stressDay.samples, wear)
        val locoMap = condStress.associate { it.epochSec to it.locomotorConfidence }
        val wRanges = stressDay.workouts.map { it.range }
        val stressRes = HrvAndStressEngine.computeDaytimeStressSeries(
            wakingSamples = stressDay.samples,
            anchorEpochSec = stressDay.startEpochSec,
            nocturnalRhrBpm = 58.0,
            nocturnalHrvMs = 60.0,
            priorDaytimeRestHrs = listOf(69.0, 68.5, 70.0, 69.2, 68.8),
            priorDaytimeRestRmssds = listOf(48.0, 50.0, 47.0, 49.0, 51.0),
            quietMotionG = (wear.locomotorMotionFloorG * 0.65).toFloat(),
            locomotorByEpoch = locoMap,
            workoutRanges = wRanges
        )
        // Preserve exact clock-aligned 15-min slot positions (masked workout slots are empty strings "")
        val slots = stressRes.bucketsCsv.split(',').map { it.trim().toDoubleOrNull() }
        // Slots 0..5 (0..90m) = CalmDesk, 6..8 (90..135m) = StressfulMeeting, 13..15 (195..240m) = OutdoorRun
        val calmBuckets = slots.subList(0, minOf(6, slots.size)).filterNotNull()
        val meetingBuckets = slots.subList(6, minOf(9, slots.size)).filterNotNull()
        val runSlots = slots.subList(13, minOf(16, slots.size))
        assertTrue("Calm desk must yield valid low stress buckets (< 1.1), got $calmBuckets", calmBuckets.isNotEmpty() && calmBuckets.average() < 1.1)
        assertTrue("Cognitive stressful meeting must clearly exceed calm desk (> 1.4), got $meetingBuckets", meetingBuckets.isNotEmpty() && meetingBuckets.average() > 1.4)
        assertTrue("Running workout 15m slots must be empty/masked (null) so physical exercise NEVER inflates mental stress, got $runSlots", runSlots.all { it == null })
    }
}
