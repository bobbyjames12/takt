package dev.takt.app.scenarios

import dev.takt.app.compute.AlgorithmParams
import dev.takt.app.compute.BaselineHistory
import dev.takt.app.compute.HrvAndStressEngine
import dev.takt.app.compute.OneHzSample
import dev.takt.app.compute.SleepStage
import dev.takt.app.compute.SleepStageEngine
import dev.takt.app.compute.baseline.PersonalBaselineEngine
import dev.takt.app.compute.core.MetricSource
import dev.takt.app.compute.recovery.AutonomicTrendAnalyzer
import dev.takt.app.compute.recovery.NocturnalAutonomicAnalyzer
import dev.takt.app.compute.recovery.RecoveryEngine
import dev.takt.app.compute.signal.BeatQualityFilter
import dev.takt.app.compute.signal.ExtractionMode
import dev.takt.app.compute.sleep.HsmmSleepDecoder
import dev.takt.app.compute.sleep.PersonalStagePrior
import dev.takt.app.compute.sleep.SleepFeatureExtractor
import dev.takt.app.compute.strain.DfaAlpha1Analyzer
import dev.takt.app.compute.strain.PersonalStrainCalibrator
import dev.takt.app.compute.strain.PhysiologicalCycleSegmenter
import dev.takt.app.compute.strain.SignalConditioner
import dev.takt.app.compute.strain.StrainCalibration
import dev.takt.app.compute.strain.StrainEngine
import dev.takt.app.compute.strain.WhoopWearSite
import dev.takt.app.compute.strain.WorkoutFusionResolver
import dev.takt.app.data.db.DailySummaryEntity
import dev.takt.app.scenarios.RealisticTelemetryFixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * Permanent Pillar-2 Algorithm Verification Gate:
 * Enforces mathematical & architectural LAWS that NO future algorithm change may violate:
 *  1. Strict Idempotency (`f(f(x)) == f(x)` across DFA intensityK, WorkoutFusion, pure-1Hz stage priors, HSMM decode).
 *  2. Strict Causality & Decoupling (zero future leakage in baselines; zero HSMM -> Autonomic/Recovery contamination).
 *  3. Adversarial Cycle-Segmentation Invariants (strict dateIso uniqueness, zero overlaps, NO_NIGHT_DAY persistence).
 *  4. Real 141-Night WHOOP Export A/B Scorecard & Regression Lock (Recovery MAE/bias, Sleep Need, Chronotype, Deep bias, Strain MAE).
 */
class AlgorithmInvariantsAndIdempotencyTest {

    private val zone: ZoneId = ZoneId.of("Europe/Moscow")

    @Test
    fun idempotencyGate_allIterativeAndRecomputedPipelinesConvergeInOnePass() {
        // 1. DFA intensityK refinement: 10 repeated calls produce bit-for-bit identical result
        val dfaEst = DfaAlpha1Analyzer.ThresholdEstimate(
            lt1HrBpm = 140,
            lt2HrBpm = 164,
            confidence0To1 = 0.88,
            cleanWindowCount = 20
        )
        val cal1 = PersonalStrainCalibrator.refineWithDfaThresholds(StrainCalibration.DEFAULT, dfaEst, 56.0, 195)
        var calCur = cal1
        repeat(9) {
            calCur = PersonalStrainCalibrator.refineWithDfaThresholds(calCur, dfaEst, 56.0, 195)
            assertEquals("DFA refinement must be strictly idempotent", cal1.intensityK, calCur.intensityK, 1e-12)
            assertEquals("baseIntensityK anchor must never drift", cal1.baseIntensityK, calCur.baseIntensityK)
        }

        // 2. WorkoutFusionResolver with immutable redmiMinMap (simulating TaktRepository Step A recompute):
        //    Even if a legacy row had a stale 204 bpm optical spike in `w.maxHr`, Step A passes immutable
        //    `redmiMinMap` stats instead of fused `w.maxHr`, so recompute immediately heals & stays idempotent!
        val params = AlgorithmParams(maxHrBpm = 193, wearSite = WhoopWearSite.RIGHT_WRIST)
        val startSec = 1_798_200_000L - (1_798_200_000L % 60L)
        val durSec = 1800
        val endSec = startSec + durSec
        val redmiMinMap = (0 until 30).associate { m -> (startSec / 60L + m) to 154.0 }
        val whoopClean = List(durSec) { s ->
            SignalConditioner.ConditionedSecond(startSec + s, 158.0, 0.9, 0.65, 1.0, isAsleep = false, isBridged = false)
        }
        val redmiAvgFromMap = redmiMinMap.values.average().roundToInt()
        val redmiMaxFromMap = redmiMinMap.values.maxOrNull()!!.roundToInt()

        val healedPass1 = WorkoutFusionResolver.resolve(
            startSec = startSec, endSec = endSec, activeDurationSec = durSec,
            existingCalories = 320,
            redmiAvgHr = redmiAvgFromMap,
            redmiMaxHr = redmiMaxFromMap,
            redmiMinuteHr = redmiMinMap,
            conditionedWhoop = whoopClean,
            steadyRhrBpm = 58.0, effectiveMaxHrBpm = 193, params = params,
            previousSourceDevice = "Redmi + WHOOP"
        )
        assertTrue("Recompute with immutable redmiMinMap must heal to true max ~158 (never latch stale spike)", healedPass1.maxHr!! <= 160)
        val healedPass2 = WorkoutFusionResolver.resolve(
            startSec = startSec, endSec = endSec, activeDurationSec = durSec,
            existingCalories = healedPass1.calories,
            redmiAvgHr = redmiAvgFromMap,
            redmiMaxHr = redmiMaxFromMap,
            redmiMinuteHr = redmiMinMap,
            conditionedWhoop = whoopClean,
            steadyRhrBpm = 58.0, effectiveMaxHrBpm = 193, params = params,
            previousSourceDevice = healedPass1.sourceDevice
        )
        assertEquals("WorkoutFusion Step A must be strictly idempotent across recomputes", healedPass1, healedPass2)

        // 3. Pure WHOOP_1HZ PersonalStagePrior across 5 simulated feedback generations: zero drift!
        var history = (1..28).map { d ->
            val date = LocalDate.of(2026, 11, 1).plusDays(d.toLong())
            val s = date.atTime(2, 0).atZone(zone).toEpochSecond()
            DailySummaryEntity(
                dateIso = date.toString(), recoveryPct = 74, recoveryLabelRu = "Высокое",
                hrvRmssdMs = 45.0, hrvDeltaPct = 0, rhrBpm = 60.0,
                strainScore = 10.0, strainTargetMin = 8.0, strainTargetMax = 14.0,
                stressScore0To3 = 0.8, stressLevelRu = "Низкий",
                sleepTotalMin = 460, sleepNeedMin = 470, sleepDebtMin = 0,
                sleepEfficiencyPct = 95, sleepPerformancePct = 92,
                awakeMin = 20, lightMin = 200, deepMin = 155, remMin = 105,
                respiratoryRateBpm = 14.5, skinTempC = 34.4, skinTempDeltaC = 0.0, spo2Pct = 97.0,
                sleepStartEpochSec = s, sleepEndEpochSec = s + 8L * 3600L,
                hypnogramJson = "[]", stressSeriesCsv = "", isDemo = false,
                sourceKind = "WHOOP_1HZ", recoveryStatus = "READY", sleepStageConfidence = 0.88
            )
        }
        repeat(5) { gen ->
            val prior = PersonalBaselineEngine.computePersonalStagePrior(history, zoneId = zone)
            assertEquals("Gen $gen: pure WHOOP_1HZ deepLogBias must remain 0.0 (no self-reinforcement)", 0.0, prior.deepLogBias, 1e-12)
            assertEquals("Gen $gen: pure WHOOP_1HZ remLogBias must remain 0.0", 0.0, prior.remLogBias, 1e-12)
            assertEquals("Gen $gen: pure WHOOP_1HZ shortNightDeepBoost must remain 0.0", 0.0, prior.shortNightDeepBoost, 1e-12)
            history = history.map { it.copy(deepMin = it.deepMin + 1) } // even if Deep rose, bias stays 0.0
        }

        // 4. HSMM deterministic bit-for-bit reproducibility
        val night = RealisticTelemetryFixtures.generateNight1Hz(totalDurationMin = 360, seed = 9101L)
        val wear = WhoopWearSite.RIGHT_WRIST.profile()
        val beats = BeatQualityFilter.extract(night.samples, wearProfile = wear, mode = ExtractionMode.NOCTURNAL)
            .cleanBeats.map { HrvAndStressEngine.TimedBeat(it.timeMs, it.rrMs, it.rawIndex) }
        val feats = SleepFeatureExtractor.extract(night.samples, beats, wear)
        val dec1 = HsmmSleepDecoder.decode(feats, PersonalStagePrior(deepLogBias = 0.12))
        val dec2 = HsmmSleepDecoder.decode(feats, PersonalStagePrior(deepLogBias = 0.12))
        assertEquals("HSMM decode must be 100% deterministic", dec1, dec2)
    }

    @Test
    fun causalityAndDecouplingGate_zeroFutureLeakageAndZeroHsmmAutonomicContamination() {
        val params = AlgorithmParams(wearSite = WhoopWearSite.RIGHT_WRIST)
        val bundle = RealisticTelemetryFixtures.loadBundledWhoopExport(params)
        val days = bundle.dailySummaries.sortedBy { it.dateIso }
        val splitIdx = 60
        val asOf = LocalDate.parse(days[splitIdx].dateIso)

        // 1. Adding 80 future days MUST produce bit-for-bit identical baseline for `asOf`
        val pastOnly = days.subList(0, splitIdx)
        val basePastOnly = PersonalBaselineEngine.buildAutonomicBaseline(pastOnly, asOfDate = asOf, source = MetricSource.WHOOP_EXPORT)
        val baseWithFuture = PersonalBaselineEngine.buildAutonomicBaseline(days, asOfDate = asOf, source = MetricSource.WHOOP_EXPORT)
        assertEquals("Future nights must NEVER leak into HRV baseline", basePastOnly.hrv28d, baseWithFuture.hrv28d)
        assertEquals("Future nights must NEVER leak into RHR baseline", basePastOnly.rhr28d, baseWithFuture.rhr28d)
        assertEquals("Future nights must NEVER leak into Resp baseline", basePastOnly.resp28d, baseWithFuture.resp28d)
        assertEquals("Future nights must NEVER leak into Temp baseline", basePastOnly.skinTemp28d, baseWithFuture.skinTemp28d)

        // 2. Extreme HSMM stage-prior perturbation (-0.18 vs +0.20) MUST produce bit-for-bit identical
        //    Nocturnal HRV, RHR, Resp, SkinTemp, SpO2, and HR Dip (strict Layer-2 decoupling!)
        val night = RealisticTelemetryFixtures.generateNight1Hz(totalDurationMin = 450, seed = 9202L)
        val emptyBase = BaselineHistory(emptyList(), emptyList(), emptyList(), emptyList())
        val lowDeepAnalysis = SleepStageEngine.analyzeNight(
            samples = night.samples, baseline = emptyBase, params = params, zoneId = zone,
            personalStagePrior = PersonalStagePrior(deepLogBias = -0.18, remLogBias = 0.18)
        )!!
        val highDeepAnalysis = SleepStageEngine.analyzeNight(
            samples = night.samples, baseline = emptyBase, params = params, zoneId = zone,
            personalStagePrior = PersonalStagePrior(deepLogBias = 0.20, remLogBias = -0.18)
        )!!
        assertEquals("HSMM stages must NEVER alter Nocturnal HRV", lowDeepAnalysis.sleepHrvRmssdMs, highDeepAnalysis.sleepHrvRmssdMs)
        assertEquals("HSMM stages must NEVER alter Nocturnal RHR", lowDeepAnalysis.sleepRhrBpm, highDeepAnalysis.sleepRhrBpm)
        assertEquals("HSMM stages must NEVER alter Respiratory Rate", lowDeepAnalysis.respiratoryRateBpm, highDeepAnalysis.respiratoryRateBpm)
        assertEquals("HSMM stages must NEVER alter Skin Temp", lowDeepAnalysis.avgSkinTempC, highDeepAnalysis.avgSkinTempC)
        assertEquals("HSMM stages must NEVER alter SpO2", lowDeepAnalysis.avgSpo2Pct, highDeepAnalysis.avgSpo2Pct)
        assertEquals("HSMM stages must NEVER alter HR Dip %", lowDeepAnalysis.hrDipPct, highDeepAnalysis.hrDipPct)
    }

    @Test
    fun segmentationInvariantsGate_uniqueSortedNonOverlappingAcrossAdversarialSchedules() {
        val rng = Random(9303L)
        fun epoch(y: Int, m: Int, d: Int, h: Int, min: Int): Long =
            LocalDate.of(y, m, d).atTime(h, min).atZone(zone).toEpochSecond()

        fun block(from: Long, to: Long, step: Long, asleep: Boolean, hr: Int, motion: Float): List<OneHzSample> {
            val out = ArrayList<OneHzSample>()
            var t = from
            while (t <= to) {
                out.add(
                    OneHzSample(
                        epochSec = t,
                        hrBpm = hr + rng.nextInt(-1, 2),
                        motionG = motion,
                        coarseAsleep = asleep,
                        coarseSleepState = if (asleep) 2 else 0,
                        skinTempC = if (asleep) 34.7f else 33.8f
                    )
                )
                t += step
            }
            return out
        }

        // Build 4 adversarial multi-day timelines:
        //  (1) Night owl crossing midnight + 5h post-midnight charging gap + NO_NIGHT_DAY + next sleep
        //  (2) Split sleep (3h + 2h WASO + 3h) + 3h daytime nap + next night
        //  (3) Brand-new strap daytime-only (0 sleeps)
        //  (4) Early bird with refinement crossing midnight near Day 2
        val timelines = listOf(
            "OwlWithPostMidnightGapAndNoNightDay" to (
                block(epoch(2026, 12, 10, 2, 30), epoch(2026, 12, 10, 9, 30), 2L, true, 56, 0.01f) +
                    block(epoch(2026, 12, 10, 9, 31), epoch(2026, 12, 11, 0, 30), 30L, false, 75, 0.08f) +
                    // 5h gap 00:30..05:30 on Dec 11
                    block(epoch(2026, 12, 11, 5, 30), epoch(2026, 12, 11, 22, 0), 20L, false, 95, 0.09f) +
                    block(epoch(2026, 12, 12, 1, 30), epoch(2026, 12, 12, 8, 30), 2L, true, 55, 0.01f) +
                    block(epoch(2026, 12, 12, 8, 31), epoch(2026, 12, 12, 14, 0), 30L, false, 74, 0.08f)
                ),
            "SplitSleepPlusLongDaytimeNap" to (
                block(epoch(2026, 12, 10, 23, 0), epoch(2026, 12, 11, 2, 0), 2L, true, 55, 0.01f) +
                    block(epoch(2026, 12, 11, 2, 1), epoch(2026, 12, 11, 4, 0), 30L, false, 76, 0.12f) +
                    block(epoch(2026, 12, 11, 4, 1), epoch(2026, 12, 11, 7, 0), 2L, true, 54, 0.01f) +
                    block(epoch(2026, 12, 11, 7, 1), epoch(2026, 12, 11, 13, 0), 30L, false, 74, 0.08f) +
                    block(epoch(2026, 12, 11, 13, 1), epoch(2026, 12, 11, 16, 0), 2L, true, 58, 0.01f) +
                    block(epoch(2026, 12, 11, 16, 1), epoch(2026, 12, 11, 23, 30), 30L, false, 75, 0.08f) +
                    block(epoch(2026, 12, 11, 23, 31), epoch(2026, 12, 12, 7, 30), 2L, true, 55, 0.01f)
                ),
            "BrandNewStrapNoSleepYet" to (
                block(epoch(2026, 12, 15, 10, 0), epoch(2026, 12, 15, 18, 0), 10L, false, 82, 0.09f)
                ),
            "NearMidnightBoundaryRefinement" to (
                block(epoch(2026, 12, 13, 20, 0), epoch(2026, 12, 13, 23, 40), 1L, true, 55, 0.01f) +
                    block(epoch(2026, 12, 13, 23, 41), epoch(2026, 12, 14, 0, 30), 1L, false, 56, 0.01f) +
                    block(epoch(2026, 12, 14, 0, 31), epoch(2026, 12, 14, 15, 0), 30L, false, 78, 0.14f) +
                    block(epoch(2026, 12, 14, 15, 1), epoch(2026, 12, 14, 21, 0), 2L, true, 56, 0.01f)
                )
        )

        for ((name, stream) in timelines) {
            val sleepCycles = PhysiologicalCycleSegmenter.segment(
                samples = stream,
                zoneId = zone,
                wearProfile = WhoopWearSite.RIGHT_WRIST.profile()
            )
            val noNight = PhysiologicalCycleSegmenter.segmentUnownedNoNightDays(
                samples = stream,
                sleepCycles = sleepCycles,
                zoneId = zone,
                minSamplesPerDay = 300
            )
            val combined = (sleepCycles + noNight).sortedBy { it.dateIso }
            assertTrue("[$name] Combined cycles must not be empty", combined.isNotEmpty())

            // Invariant 1: strictly unique dateIso
            val dates = combined.map { it.dateIso }
            assertEquals("[$name] Duplicate dateIso detected: $dates", dates.size, dates.toSet().size)

            // Invariant 2: strictly sorted chronologically & non-overlapping waking windows
            for (i in 1 until combined.size) {
                val prev = combined[i - 1]
                val cur = combined[i]
                assertTrue("[$name] dateIso not strictly ascending: ${prev.dateIso} vs ${cur.dateIso}", prev.dateIso < cur.dateIso)
                val curStart = if (cur.kind == PhysiologicalCycleSegmenter.CycleKind.SLEEP_CYCLE) cur.sleepStartSec else cur.wakingStartSec
                assertTrue(
                    "[$name] Cycle overlap: ${prev.dateIso} wakingEnd=${prev.wakingEndSec} > ${cur.dateIso} start=$curStart",
                    prev.wakingEndSec <= curStart
                )
            }
        }
    }

    @Test
    fun real141NightWhoopExportScorecardGate_locksRecoverySleepChronotypeAndStrainCalibration() {
        val params = AlgorithmParams(wearSite = WhoopWearSite.RIGHT_WRIST)
        val bundle = RealisticTelemetryFixtures.loadBundledWhoopExport(params)
        val days = bundle.dailySummaries.sortedBy { it.dateIso }
        assertTrue("Expected >= 130 real export days, got ${days.size}", days.size >= 130)

        // 1. Personal Sleep Prior + Chronotype + Sleep Need
        val prior = PersonalBaselineEngine.computePersonalStagePrior(days, zoneId = zone)
        val learnedNeed = PersonalBaselineEngine.learnNonCircularSleepNeedMin(days, params, preferredSource = MetricSource.WHOOP_EXPORT)!!
        val sleepWindows = days
            .filter { it.sleepTotalMin >= 180 && it.sleepStartEpochSec > 1_600_000_000L && it.sleepEndEpochSec > it.sleepStartEpochSec }
            .takeLast(14)
            .map { it.sleepStartEpochSec to it.sleepEndEpochSec }
        val sri = SleepStageEngine.computeSleepRegularityIndex(sleepWindows, zone)

        // 2. Rolling causal Recovery backtest across ALL real nights (INCLUDING <6h short nights — zero blind spots!)
        val absErrors = ArrayList<Double>()
        val signedErrors = ArrayList<Double>()
        val shortAbsErrors = ArrayList<Double>()
        val hold30AbsErrors = ArrayList<Double>()
        val hold30SignedErrors = ArrayList<Double>()
        val holdStartIdx = (days.size - 30).coerceAtLeast(14)
        var tierMatches = 0
        for (i in 14 until days.size) {
            val d = days[i]
            if (d.sleepTotalMin < 120 || d.hrvRmssdMs <= 1.0 || d.rhrBpm <= 30.0) continue
            val asOf = LocalDate.parse(d.dateIso)
            val base = PersonalBaselineEngine.buildAutonomicBaseline(days.subList(0, i), asOf, MetricSource.WHOOP_EXPORT)
            val pred = RecoveryEngine.computeRecovery(
                hrvMs = d.hrvRmssdMs,
                rhrBpm = d.rhrBpm,
                respBpm = d.respiratoryRateBpm,
                skinTempC = d.skinTempC,
                spo2Pct = d.spo2Pct,
                baseline = base.toBaselineHistory(),
                params = params,
                sleepPerformancePct = d.sleepPerformancePct,
                sleepTotalMin = d.sleepTotalMin,
                ctlLoad = d.ctlLoad
            )
            val err = pred.scorePct - d.recoveryPct
            signedErrors.add(err.toDouble())
            absErrors.add(abs(err.toDouble()))
            if (d.sleepTotalMin < 360) shortAbsErrors.add(abs(err.toDouble()))
            if (i >= holdStartIdx) {
                hold30AbsErrors.add(abs(err.toDouble()))
                hold30SignedErrors.add(err.toDouble())
            }
            val obsTier = when { d.recoveryPct >= 67 -> 2; d.recoveryPct >= 34 -> 1; else -> 0 }
            val predTier = when { pred.scorePct >= 67 -> 2; pred.scorePct >= 34 -> 1; else -> 0 }
            if (obsTier == predTier) tierMatches++
        }
        val recBias = signedErrors.average()
        val recMae = absErrors.average()
        val shortRecMae = shortAbsErrors.average()
        val hold30RecMae = hold30AbsErrors.average()
        val hold30RecBias = hold30SignedErrors.average()
        val tierAcc = tierMatches.toDouble() / signedErrors.size

        // 3. Strict time-split Strain calibration holdout (train on oldest workouts, evaluate Walk & Run on last 30!)
        val anchors = bundle.workouts.sortedBy { it.startTimeSec }.mapNotNull { w ->
            val hr = w.avgHr?.toDouble() ?: return@mapNotNull null
            val durMin = w.durationSec / 60.0
            if (durMin in 5.0..240.0 && hr in 75.0..220.0 && w.strainImpact > 0.5) {
                val zSec = w.hrZonesSecCsv.split(',').mapNotNull { it.trim().toDoubleOrNull() }
                val zFracs = if (zSec.size == 5 && w.durationSec > 0) {
                    DoubleArray(5) { idx -> (zSec[idx] / w.durationSec.toDouble()).coerceIn(0.0, 1.0) }
                        .takeIf { it.sum() >= 0.05 }
                } else null
                PersonalStrainCalibrator.WorkoutCalibrationAnchor(
                    durationMin = durMin,
                    avgHrBpm = hr,
                    observedStrain = w.strainImpact,
                    isHighIntensity = w.sportKind == "OUTDOOR_RUN" || w.sportKind == "OUTDOOR_CYCLING" || w.strainImpact >= 9.0,
                    zoneFractions = zFracs
                )
            } else null
        }
        val steadyRhr = HrvAndStressEngine.median(days.filter { it.rhrBpm > 35.0 }.map { it.rhrBpm })
        val calMaxHr = bundle.observedMaxHr ?: params.maxHrBpm
        val splitIdx = (anchors.size - 30).coerceAtLeast(10)
        val trainAnchors = anchors.take(splitIdx)
        val holdAnchors = anchors.drop(splitIdx)
        val fittedCal = PersonalStrainCalibrator.fitFromWhoopWorkouts(trainAnchors, steadyRhr, calMaxHr, params.isFemale)
        fun evalAnchorErr(a: PersonalStrainCalibrator.WorkoutCalibrationAnchor): Double {
            val load = PersonalStrainCalibrator.anchorLinearLoad(a, steadyRhr, calMaxHr.toDouble(), params.isFemale, fittedCal)
            return abs(StrainEngine.linearLoadToStrain21(load, fittedCal) - a.observedStrain)
        }
        val holdStrainAllMae = holdAnchors.map(::evalAnchorErr).average()
        val holdWalkErrs = holdAnchors.filterNot { it.isHighIntensity }.map(::evalAnchorErr)
        val holdRunErrs = holdAnchors.filter { it.isHighIntensity }.map(::evalAnchorErr)
        val holdWalkMae = if (holdWalkErrs.isNotEmpty()) holdWalkErrs.average() else 0.0
        val holdRunMae = if (holdRunErrs.isNotEmpty()) holdRunErrs.average() else 0.0

        // 4. Autonomic trend check on latest day via RecoveryEngine (which runs AutonomicTrendAnalyzer.evaluate)
        val latestDay = days.last()
        val latestBase = PersonalBaselineEngine.buildAutonomicBaseline(days.dropLast(1), LocalDate.parse(latestDay.dateIso), MetricSource.WHOOP_EXPORT)
        val latestRec = RecoveryEngine.computeRecovery(
            hrvMs = latestDay.hrvRmssdMs.takeIf { it > 1.0 },
            rhrBpm = latestDay.rhrBpm.takeIf { it > 30.0 },
            respBpm = latestDay.respiratoryRateBpm,
            skinTempC = latestDay.skinTempC,
            spo2Pct = latestDay.spo2Pct,
            baseline = latestBase.toBaselineHistory(),
            params = params,
            sleepTotalMin = latestDay.sleepTotalMin,
            ctlLoad = latestDay.ctlLoad
        )

        println(
            "EXPORT_SCORECARD(n=${signedErrors.size}, <6h=${shortAbsErrors.size}): " +
                "recALL_MAE=${"%.2f".format(recMae)}% bias=${"%+.2f".format(recBias)}% " +
                "rec<6h_MAE=${"%.2f".format(shortRecMae)}% recHOLD30_MAE=${"%.2f".format(hold30RecMae)}%(${"%+.2f".format(hold30RecBias)}%) " +
                "tierAcc=${"%.1f".format(tierAcc * 100)}% | sleepNeed=${learnedNeed}m chronotype=${prior.personalChronotypeBedNoonMin}m " +
                "deepBias=${"%.3f".format(prior.deepLogBias)} sri=${sri?.sriPct}% | " +
                "strainCal=(C=${"%.1f".format(fittedCal.capacityC)},P=${"%.2f".format(fittedCal.concavityP)},K=${"%.2f".format(fittedCal.intensityK)}) " +
                "strainHOLD30_MAE=${"%.2f".format(holdStrainAllMae)}(walk=${"%.2f".format(holdWalkMae)},run=${"%.2f".format(holdRunMae)}) | " +
                "trend=${latestRec.autonomicState}"
        )

        assertTrue("All-nights Recovery signed bias must sit in -3.5..+3.5%, got $recBias%", recBias in -3.5..3.5)
        assertTrue("All-nights Recovery MAE must stay <= 8.5%, got $recMae%", recMae <= 8.5)
        assertTrue("Short-night (<6h) Recovery MAE must stay <= 9.8%, got $shortRecMae%", shortRecMae <= 9.8)
        assertTrue("Holdout-30 Recovery MAE must stay <= 8.0%, got $hold30RecMae%", hold30RecMae <= 8.0)
        assertTrue("Recovery Green/Yellow/Red tier agreement must be >= 76%, got ${tierAcc * 100}%", tierAcc >= 0.76)
        assertTrue("Learned personal sleep need must sit in 440..520m, got ${learnedNeed}m", learnedNeed in 440..520)
        assertTrue("Personal chronotype must sit in 01:30..03:30 (810..930), got ${prior.personalChronotypeBedNoonMin}", prior.personalChronotypeBedNoonMin in 810..930)
        assertTrue("Personal deepLogBias must sit in 0.08..0.20, got ${prior.deepLogBias}", prior.deepLogBias in 0.08..0.20)
        assertTrue("Holdout-30 workout Strain MAE must stay <= 0.85, got $holdStrainAllMae", holdStrainAllMae <= 0.85)
        assertTrue("Holdout-30 Walk Strain MAE must stay <= 0.85, got $holdWalkMae", holdWalkMae <= 0.85)
        assertTrue("Holdout-30 Run Strain MAE must stay <= 0.85, got $holdRunMae", holdRunMae <= 0.85)
        assertNotNull("AutonomicTrendAnalyzer must evaluate on latest day of real archive", latestRec.autonomicState)
    }
}
