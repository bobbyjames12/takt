package dev.takt.app.scenarios

import dev.takt.app.compute.AlgorithmParams
import dev.takt.app.compute.BaselineHistory
import dev.takt.app.compute.HrvAndStressEngine
import dev.takt.app.compute.OneHzSample
import dev.takt.app.compute.SleepStage
import dev.takt.app.compute.SleepStageEngine
import dev.takt.app.compute.baseline.PersonalBaselineEngine
import dev.takt.app.compute.signal.BeatQualityFilter
import dev.takt.app.compute.signal.ExtractionMode
import dev.takt.app.compute.sleep.CircadianAndSleepQualityEngine
import dev.takt.app.compute.sleep.HsmmSleepDecoder
import dev.takt.app.compute.sleep.PersonalStagePrior
import dev.takt.app.compute.sleep.SleepFeatureExtractor
import dev.takt.app.compute.strain.PhysiologicalCycleSegmenter
import dev.takt.app.compute.strain.WhoopWearSite
import dev.takt.app.data.db.DailySummaryEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/**
 * Sleep v3 real-world verification scenarios:
 *  1. Multimodal 1 Hz feature extraction: Penzel DFA α1, HF respiratory entropy, minute-to-minute
 *     respiratory frequency jitter, 15-min distal skin temp warming/cooling slope, and PPG log-variance.
 *  2. Personal chronotype & SWS architecture learning from the bundled 141-night real WHOOP archive.
 *  3. Chronotype-aware circadian evaluation (0% penalty for a consistent owl at 02:15, honest penalty at 05:30).
 *  4. Ultradian cycle period estimation (105-min cycle) + 2-pass regularized Viterbi-EM without stage flip.
 *  5. Duration-conditioned SWS preservation boost on short (<5h) nights.
 *  6. Physiological sleep boundary refiner recovering premature WHOOP firmware cutoffs while honoring
 *     manual wake overrides and never absorbing active waking periods.
 */
class SleepV3PersonalizationScenariosTest {

    private val moscowZone: ZoneId = ZoneId.of("Europe/Moscow")

    @Test
    fun sleepFeatureExtractor_separatesDeepAndRemViaDfaAlpha1HfEntropyRespJitterTempSlopeAndPpgLogVar() {
        val t0 = LocalDate.of(2026, 12, 20).atTime(2, 0).atZone(moscowZone).toEpochSecond()
        val totalSec = 24 * 60 // 12 min Deep + 12 min REM
        val rng = Random(4207L)

        // Generate synthetic beat stream:
        //  - 0..720s (Deep): metronomic 0.25 Hz RSA (narrowband HF, low DFA α1, zero freq drift)
        //  - 720..1440s (REM): strong LF AR(1) sympathetic drift + erratic shifting breath freq (0.17..0.36 Hz)
        val beats = ArrayList<HrvAndStressEngine.TimedBeat>()
        var curMs = t0 * 1000L
        val endMs = (t0 + totalSec) * 1000L
        var arLf = 0.0
        var deepBg = 0.0
        var phase = 0.0
        while (curMs < endMs) {
            val secFromStart = (curMs - t0 * 1000L) / 1000.0
            val rrMs = if (secFromStart < 720.0) {
                // Deep sleep: clean 0.25 Hz respiratory sinus arrhythmia + mild vagal jitter (Penzel α1 ~0.45–0.75)
                deepBg = 0.55 * deepBg + rng.nextDouble(-6.0, 6.0)
                val rsa = 38.0 * sin(2.0 * PI * 0.25 * secFromStart)
                (1060.0 + rsa + deepBg + rng.nextDouble(-8.0, 8.0)).coerceIn(850.0, 1300.0)
            } else {
                // REM sleep: strong correlated LF sympathetic drift (Penzel α1 ~1.15–1.35) + irregular multi-frequency HF
                arLf = 0.96 * arLf + rng.nextDouble(-22.0, 22.0)
                val remBlock = ((secFromStart - 720.0) / 60.0).toInt()
                val fBreath = when (remBlock % 4) {
                    0 -> 0.18
                    1 -> 0.34
                    2 -> 0.21
                    else -> 0.31
                }
                phase += 2.0 * PI * fBreath * 0.92
                val irregularBreath = 14.0 * sin(phase) + 10.0 * sin(phase * 1.43 + 0.7) + rng.nextDouble(-10.0, 10.0)
                (920.0 + arLf + irregularBreath).coerceIn(680.0, 1200.0)
            }
            curMs += rrMs.roundToInt().toLong()
            if (curMs <= endMs) {
                beats.add(HrvAndStressEngine.TimedBeat(timeMs = curMs, rrMs = rrMs))
            }
        }

        // Pack 1 Hz samples with warming distal skin temp (+0.8 °C/hr) during Deep and cooling (-0.8 °C/hr) during REM
        val samples = List(totalSec) { s ->
            val isDeep = s < 720
            val tempC = if (isDeep) {
                34.20f + (s / 3600f) * 0.80f
            } else {
                34.36f - ((s - 720) / 3600f) * 0.80f
            }
            OneHzSample(
                epochSec = t0 + s,
                hrBpm = if (isDeep) 56 else 65,
                rrMs = emptyList(),
                motionG = if (isDeep) 0.008f else 0.015f,
                coarseAsleep = true,
                coarseSleepState = 2,
                skinTempC = tempC,
                signalQualityLogVar = if (isDeep) -1.2f else 1.4f
            )
        }

        val features = SleepFeatureExtractor.extract(
            sortedSamples = samples,
            allBeats = beats,
            wearProfile = WhoopWearSite.RIGHT_WRIST.profile()
        )
        assertEquals("Expected 48 30s epochs for 24-min stream", 48, features.size)

        // Compare interior Deep epochs (idx 6..18) vs interior REM epochs (idx 30..42) to avoid transition overlap
        val deepEps = features.subList(6, 18)
        val remEps = features.subList(30, 42)

        val deepDfa = deepEps.mapNotNull { it.dfaAlpha1.takeIf(Double::isFinite) }.average()
        val remDfa = remEps.mapNotNull { it.dfaAlpha1.takeIf(Double::isFinite) }.average()
        assertTrue("Deep DFA α1 ($deepDfa) must be clearly lower than REM DFA α1 ($remDfa)", deepDfa + 0.20 < remDfa)
        assertTrue("REM DFA α1 ($remDfa) should exceed 1.0", remDfa > 1.0)

        val deepHfEnt = deepEps.mapNotNull { it.hfEntropy.takeIf(Double::isFinite) }.average()
        val remHfEnt = remEps.mapNotNull { it.hfEntropy.takeIf(Double::isFinite) }.average()
        assertTrue("Metronomic Deep HF entropy ($deepHfEnt) must be much lower than irregular REM ($remHfEnt)", deepHfEnt + 0.15 < remHfEnt)

        val deepJitter = deepEps.mapNotNull { it.respFreqJitterHz.takeIf(Double::isFinite) }.average()
        val remJitter = remEps.mapNotNull { it.respFreqJitterHz.takeIf(Double::isFinite) }.average()
        assertTrue("Deep breathing freq jitter ($deepJitter Hz) must be lower than REM ($remJitter Hz)", deepJitter + 0.015 < remJitter)

        val deepTempSlope = deepEps.mapNotNull { it.skinTempSlopeCPerHr.takeIf(Double::isFinite) }.average()
        val remTempSlope = remEps.mapNotNull { it.skinTempSlopeCPerHr.takeIf(Double::isFinite) }.average()
        assertTrue("Deep distal temp slope ($deepTempSlope °C/hr) must be positive warming", deepTempSlope > 0.30)
        assertTrue("REM distal temp slope ($remTempSlope °C/hr) must be negative cooling", remTempSlope < -0.30)

        val deepPpgLv = deepEps.mapNotNull { it.ppgLogVar.takeIf(Double::isFinite) }.average()
        val remPpgLv = remEps.mapNotNull { it.ppgLogVar.takeIf(Double::isFinite) }.average()
        assertTrue("Deep ppgLogVar ($deepPpgLv) must sit below REM ppgLogVar ($remPpgLv)", deepPpgLv < -0.5 && remPpgLv > 0.5)
    }

    @Test
    fun personalBaseline_learnsUserNightOwlChronotypeAndHighDeepPriorsFromReal141NightExport() {
        val bundle = RealisticTelemetryFixtures.loadBundledWhoopExport(AlgorithmParams())
        val days = bundle.dailySummaries.sortedBy { it.dateIso }

        val prior = PersonalBaselineEngine.computePersonalStagePrior(
            history = days,
            zoneId = moscowZone
        )

        // User's real 141-night archive has ~27.5% Deep (well above 18% population)
        assertTrue(
            "Real archive (~27.5% Deep) must learn positive correlated-epoch deepLogBias >= 0.08, got ${prior.deepLogBias}",
            prior.deepLogBias >= 0.08
        )
        assertTrue(
            "shortNightDeepBoost must stay non-negative and bounded <= 0.08 (no double-counting exp(-h/2.5)), got ${prior.shortNightDeepBoost}",
            prior.shortNightDeepBoost in 0.0..0.08
        )
        assertNotNull("Real 141-night archive must learn personal chronotype anchor", prior.personalChronotypeBedNoonMin)
        val anchor = prior.personalChronotypeBedNoonMin!!
        assertTrue(
            "User's real owl chronotype anchor (noon-centered min) should sit in 01:30..03:30 (810..930), got $anchor",
            anchor in 810..930
        )

        // Evaluate a consistent 02:15 owl night with the learned chronotype anchor
        val priorOwlWindows = (1..10).map { d ->
            val s = LocalDate.of(2026, 12, d).atTime(2, 15).atZone(moscowZone).toEpochSecond()
            s to (s + 8L * 3600L)
        }
        val tonightStart = LocalDate.of(2026, 12, 11).atTime(2, 15).atZone(moscowZone).toEpochSecond()
        val evalWithPersonal = CircadianAndSleepQualityEngine.evaluateCircadian(
            sleepStartEpochSec = tonightStart,
            sleepEndEpochSec = tonightStart + 8L * 3600L,
            priorSleepWindows = priorOwlWindows,
            zoneId = moscowZone,
            personalChronotypeBedNoonMin = anchor
        )
        assertEquals(
            "Consistent 02:15 bedtime within learned owl chronotype must incur 0% circadian recovery penalty",
            0,
            evalWithPersonal.recoveryPenaltyPct
        )
        assertTrue("Consistent 02:15 owl circadian score must be >= 90%, got ${evalWithPersonal.circadianScorePct}", evalWithPersonal.circadianScorePct >= 90)
    }

    @Test
    fun circadianEngine_penalizesExtreme0530SolarShiftEvenForNightOwl() {
        val owlAnchor = 870 // 02:30 learned optimum
        val priorOwlWindows = (1..10).map { d ->
            val s = LocalDate.of(2026, 12, d).atTime(2, 15).atZone(moscowZone).toEpochSecond()
            s to (s + 8L * 3600L)
        }
        val chaoticStart = LocalDate.of(2026, 12, 11).atTime(5, 30).atZone(moscowZone).toEpochSecond()
        val eval = CircadianAndSleepQualityEngine.evaluateCircadian(
            sleepStartEpochSec = chaoticStart,
            sleepEndEpochSec = chaoticStart + 6L * 3600L,
            priorSleepWindows = priorOwlWindows,
            zoneId = moscowZone,
            personalChronotypeBedNoonMin = owlAnchor
        )
        assertTrue("05:30 bedtime must still flag latePhaseDelayMin >= 150, got ${eval.latePhaseDelayMin}", eval.latePhaseDelayMin >= 150)
        assertTrue("05:30 chaotic shift must incur explicit recoveryPenaltyPct >= 6%, got ${eval.recoveryPenaltyPct}", eval.recoveryPenaltyPct >= 6)
    }

    @Test
    fun hsmmDecoder_estimates105MinUltradianCycleAndRunsRegularizedEmWithoutStageInversion() {
        // Synthesize a 7.5-hour (900 epochs) clean multimodal night with a genuine 105-min (210-epoch) cycle
        val t0 = LocalDate.of(2026, 12, 20).atTime(1, 0).atZone(moscowZone).toEpochSecond()
        val nEpochs = 900
        val cycleEpochs = 210.0 // 105 minutes = 1.75 hours
        val rng = Random(7711L)

        val features = List(nEpochs) { i ->
            val phase = (i % 210) / cycleEpochs
            val inDeep = i >= 16 && (
                (i < 500 && phase in 0.12..0.46) ||
                    (i >= 500 && phase in 0.15..0.28)
                )
            val inRem = i >= 140 && phase in 0.68..0.95
            val isAwakeStart = i < 16

            val hr = when {
                isAwakeStart -> 71.0 + rng.nextDouble(-1.5, 1.5)
                inDeep -> 53.0 + rng.nextDouble(-0.8, 0.8)
                inRem -> 63.0 + rng.nextDouble(-1.5, 1.5)
                else -> 58.0 + rng.nextDouble(-1.0, 1.0)
            }
            val rmssd = when {
                isAwakeStart -> 28.0
                inDeep -> 72.0 + rng.nextDouble(-4.0, 4.0)
                inRem -> 34.0 + rng.nextDouble(-3.0, 3.0)
                else -> 50.0 + rng.nextDouble(-3.0, 3.0)
            }
            val hrVol = when {
                isAwakeStart -> 2.8
                inDeep -> 0.55 + rng.nextDouble(-0.1, 0.1)
                inRem -> 2.25 + rng.nextDouble(-0.2, 0.2)
                else -> 1.15 + rng.nextDouble(-0.15, 0.15)
            }
            val hfNu = when {
                inDeep -> 0.78 + rng.nextDouble(-0.04, 0.04)
                inRem -> 0.28 + rng.nextDouble(-0.05, 0.05)
                else -> 0.52 + rng.nextDouble(-0.05, 0.05)
            }
            val rsaSnr = when {
                inDeep -> 4.2 + rng.nextDouble(-0.3, 0.3)
                inRem -> 1.1 + rng.nextDouble(-0.15, 0.15)
                else -> 2.2 + rng.nextDouble(-0.2, 0.2)
            }
            val dfa = when {
                inDeep -> 0.72 + rng.nextDouble(-0.04, 0.04)
                inRem -> 1.28 + rng.nextDouble(-0.05, 0.05)
                else -> 0.98 + rng.nextDouble(-0.04, 0.04)
            }
            val hfEnt = when {
                inDeep -> 0.54 + rng.nextDouble(-0.03, 0.03)
                inRem -> 0.88 + rng.nextDouble(-0.03, 0.03)
                else -> 0.72 + rng.nextDouble(-0.03, 0.03)
            }
            val respJitter = when {
                inDeep -> 0.008 + rng.nextDouble(0.0, 0.003)
                inRem -> 0.052 + rng.nextDouble(-0.006, 0.006)
                else -> 0.022 + rng.nextDouble(-0.004, 0.004)
            }

            SleepFeatureExtractor.SleepEpochFeatures(
                epochIndex = i,
                startSec = t0 + i * 30L,
                hr = hr,
                hrStd = hrVol * 0.6,
                hrDiffMean = hrVol * 0.7,
                hrVol = hrVol,
                rmssd = rmssd,
                lnRmssd = kotlin.math.ln(rmssd),
                motionP90 = if (isAwakeStart) 0.14 else 0.014,
                motionActiveFrac = if (isAwakeStart) 0.35 else 0.0,
                coarseAsleepFrac = if (isAwakeStart) 0.0 else 1.0,
                coarseAwakeFrac = if (isAwakeStart) 1.0 else 0.0,
                skinTempC = 34.5,
                skinTempDeltaC = if (isAwakeStart) -0.5 else 0.05,
                rsaSnr = rsaSnr,
                lnRsaSnr = kotlin.math.ln(rsaSnr),
                hfNu = hfNu,
                sd1Sd2Ratio = if (inDeep) 0.65 else if (inRem) 0.28 else 0.45,
                dfaAlpha1 = dfa,
                hfEntropy = hfEnt,
                respPeakHz = 0.24,
                respFreqJitterHz = respJitter,
                skinTempSlopeCPerHr = if (inDeep) 0.25 else 0.0,
                ppgLogVar = if (isAwakeStart) 1.5 else -0.4
            )
        }

        val decoded = HsmmSleepDecoder.decode(features)
        assertTrue(
            "Autocorrelation period estimator should shift upward toward 1.75h (got ${decoded.estimatedCycleHours}h)",
            decoded.estimatedCycleHours >= 1.58
        )
        assertTrue(
            "Multimodal full-feature night must yield high staging confidence >= 0.65 (got ${decoded.stageConfidence0To1})",
            decoded.stageConfidence0To1 >= 0.65
        )

        val deepIdx = decoded.epochs.indices.filter { decoded.epochs[it].stage == SleepStage.DEEP }
        val remIdx = decoded.epochs.indices.filter { decoded.epochs[it].stage == SleepStage.REM }
        assertTrue("Decoded night must detect substantial Deep sleep (>= 60 min), got ${deepIdx.size / 2}m", deepIdx.size >= 120)
        assertTrue("Decoded night must detect substantial REM sleep (>= 45 min), got ${remIdx.size / 2}m", remIdx.size >= 90)

        val meanDeepHr = deepIdx.map { features[it].hr }.average()
        val meanRemHr = remIdx.map { features[it].hr }.average()
        val meanDeepDfa = deepIdx.map { features[it].dfaAlpha1 }.average()
        val meanRemDfa = remIdx.map { features[it].dfaAlpha1 }.average()
        assertTrue("Pass-2 EM must preserve Deep HR ($meanDeepHr) < REM HR ($meanRemHr)", meanDeepHr + 4.0 < meanRemHr)
        assertTrue("Pass-2 EM must preserve Deep DFA ($meanDeepDfa) < REM DFA ($meanRemDfa)", meanDeepDfa + 0.25 < meanRemDfa)

        // Verify zero 1-epoch (30s) Deep/REM micro-islands
        var microIslands = 0
        var run = 1
        for (i in 1 until decoded.epochs.size) {
            if (decoded.epochs[i].stage == decoded.epochs[i - 1].stage) {
                run++
            } else {
                val prev = decoded.epochs[i - 1].stage
                if ((prev == SleepStage.DEEP || prev == SleepStage.REM) && run < 4) microIslands++
                run = 1
            }
        }
        assertEquals("HSMM explicit dwell must prevent <2-min Deep/REM micro-islands", 0, microIslands)
    }

    @Test
    fun hsmmDecoder_shortNightDeepBoostPreservesSwsShareOn4HourNight() {
        val night = RealisticTelemetryFixtures.generateNight1Hz(
            RealisticTelemetryFixtures.NightConfig(
                totalDurationMin = 240, // 4-hour short night
                sleepLatencyMin = 10,
                baselineRhrBpm = 60.0,
                baselineRmssdMs = 42.0,
                seed = 3109L
            )
        )
        val wearProfile = WhoopWearSite.RIGHT_WRIST.profile()
        val beats = BeatQualityFilter.extract(night.samples, wearProfile = wearProfile, mode = ExtractionMode.NOCTURNAL)
            .cleanBeats.map { HrvAndStressEngine.TimedBeat(it.timeMs, it.rrMs, it.rawIndex) }
        val features = SleepFeatureExtractor.extract(
            sortedSamples = night.samples,
            allBeats = beats,
            wearProfile = wearProfile
        )

        val defaultDecoded = HsmmSleepDecoder.decode(features, PersonalStagePrior())
        val boostedDecoded = HsmmSleepDecoder.decode(
            features,
            PersonalStagePrior(deepLogBias = 0.14, shortNightDeepBoost = 0.04)
        )

        val defaultDeep = defaultDecoded.epochs.count { it.stage == SleepStage.DEEP }
        val boostedDeep = boostedDecoded.epochs.count { it.stage == SleepStage.DEEP }
        val boostedAsleep = boostedDecoded.epochs.count { it.stage != SleepStage.AWAKE }.coerceAtLeast(1)
        val boostedDeepFrac = boostedDeep.toDouble() / boostedAsleep

        assertTrue(
            "Personalized high-SWS prior ($boostedDeep ep) should be >= default prior ($defaultDeep ep)",
            boostedDeep >= defaultDeep
        )
        assertTrue(
            "Boosted 4h short-night Deep share ($boostedDeepFrac) must remain physiologically bounded <= 0.48",
            boostedDeepFrac <= 0.48
        )
    }

    @Test
    fun cycleSegmenter_physiologicalBoundaryRefinerRecoversPrematureFirmwareCutoffAndRespectsManualOverride() {
        val t0 = LocalDate.of(2026, 12, 20).atTime(2, 0).atZone(moscowZone).toEpochSecond()
        val samples = ArrayList<OneHzSample>()
        val rng = Random(9921L)

        // 0..30m: Awake in bed before sleep (HR 78, motion 0.14g, coarse=0)
        for (s in 0 until 1800) {
            samples.add(
                OneHzSample(
                    epochSec = t0 + s,
                    hrBpm = 78 + rng.nextInt(-2, 3),
                    rrMs = emptyList(),
                    motionG = 0.14f,
                    coarseAsleep = false,
                    coarseSleepState = 0,
                    skinTempC = 34.0f
                )
            )
        }
        // 30m..240m (3.5h): WHOOP firmware marks coarseSleepState=2 (HR 56, motionless, warm 34.8°C)
        val firmwareEndSec = t0 + 240L * 60L - 1L
        for (s in 1800 until 240 * 60) {
            samples.add(
                OneHzSample(
                    epochSec = t0 + s,
                    hrBpm = 56 + rng.nextInt(-2, 3),
                    rrMs = emptyList(),
                    motionG = 0.010f,
                    coarseAsleep = true,
                    coarseSleepState = 2,
                    skinTempC = 34.8f
                )
            )
        }
        // 240m..295m (55 min): Premature firmware cutoff! coarseSleepState drops to STILL(1) while user is
        // genuinely still asleep (HR 57, motionless 0.011g, warm 34.75°C)
        val trueWakeSec = t0 + 295L * 60L
        for (s in 240 * 60 until 295 * 60) {
            samples.add(
                OneHzSample(
                    epochSec = t0 + s,
                    hrBpm = 57 + rng.nextInt(-2, 3),
                    rrMs = emptyList(),
                    motionG = 0.011f,
                    coarseAsleep = false,
                    coarseSleepState = 1,
                    skinTempC = 34.75f
                )
            )
        }
        // 295m..415m (2h): True waking morning (HR 77, active motion 0.16g, cooler wrist 33.9°C, coarse=3 UP)
        for (s in 295 * 60 until 415 * 60) {
            samples.add(
                OneHzSample(
                    epochSec = t0 + s,
                    hrBpm = 77 + rng.nextInt(-3, 4),
                    rrMs = emptyList(),
                    motionG = 0.16f,
                    coarseAsleep = false,
                    coarseSleepState = 3,
                    skinTempC = 33.9f
                )
            )
        }

        // 1. Without manual override: physiological refiner recovers the premature 55-min cutoff
        val cyclesRecovered = PhysiologicalCycleSegmenter.segment(
            samples = samples,
            zoneId = moscowZone
        )
        assertEquals("Should segment exactly 1 sleep cycle", 1, cyclesRecovered.size)
        val recoveredEnd = cyclesRecovered.first().sleepEndSec
        assertTrue(
            "Physiological refiner must recover >= 45 min past premature firmware cutoff (recovered ${(recoveredEnd - firmwareEndSec) / 60}m)",
            recoveredEnd - firmwareEndSec >= 45L * 60L
        )
        assertTrue(
            "Physiological refiner must stop cleanly before active waking morning (overshot by ${(recoveredEnd - trueWakeSec) / 60}m)",
            recoveredEnd <= trueWakeSec + 120L
        )

        // 2. With explicit manualSleepEndEpochSec at firmwareEndSec: user's override MUST win
        val cyclesManual = PhysiologicalCycleSegmenter.segment(
            samples = samples,
            zoneId = moscowZone,
            manualSleepEndDateIso = "2026-12-20",
            manualSleepEndEpochSec = firmwareEndSec
        )
        assertEquals("Should segment exactly 1 sleep cycle with manual override", 1, cyclesManual.size)
        assertTrue(
            "Manual wake override must cap boundary refinement (got end=${cyclesManual.first().sleepEndSec}, cap=$firmwareEndSec)",
            cyclesManual.first().sleepEndSec <= firmwareEndSec
        )
    }

    // ============================================================================================
    // 7–12. CLEAN-ARCHITECTURE AUDIT HARDENING REGRESSION SUITE
    // ============================================================================================

    @Test
    fun hsmmDecoder_symmetricLikelihoodPreventsFalseAwakeInflationAndHandlesBleGapsInCycleEstimation() {
        val t0 = LocalDate.of(2026, 12, 21).atTime(1, 0).atZone(moscowZone).toEpochSecond()
        val totalEpochSpan = 920 // 7.67 hours on true time grid
        val rng = Random(5102L)

        // Drop a 20-minute (40-epoch) BLE gap at epochs 380..419 to verify gap-immune epochIndex autocorrelation
        val features = ArrayList<SleepFeatureExtractor.SleepEpochFeatures>()
        for (i in 0 until totalEpochSpan) {
            if (i in 380 until 420) continue
            val phase = (i % 210) / 210.0 // 105-min cycle
            val isSol = i < 14
            val inDeep = !isSol && ((i < 520 && phase in 0.12..0.44) || (i >= 520 && phase in 0.14..0.28))
            val inRem = !isSol && i >= 130 && phase in 0.68..0.94

            val hr = when {
                isSol -> 72.0 + rng.nextDouble(-1.5, 1.5)
                inDeep -> 53.0 + rng.nextDouble(-0.9, 0.9)
                inRem -> 62.5 + rng.nextDouble(-1.4, 1.4)
                else -> 58.0 + rng.nextDouble(-1.0, 1.0)
            }
            val rmssd = when {
                isSol -> 26.0
                inDeep -> 74.0 + rng.nextDouble(-4.0, 4.0)
                inRem -> 35.0 + rng.nextDouble(-3.0, 3.0)
                else -> 52.0 + rng.nextDouble(-3.0, 3.0)
            }
            val hrVol = when {
                isSol -> 2.7
                inDeep -> 0.55 + rng.nextDouble(-0.1, 0.1)
                inRem -> 2.15 + rng.nextDouble(-0.2, 0.2)
                else -> 1.15 + rng.nextDouble(-0.15, 0.15)
            }
            val hfNu = when {
                isSol -> 0.25
                inDeep -> 0.78 + rng.nextDouble(-0.04, 0.04)
                inRem -> 0.28 + rng.nextDouble(-0.04, 0.04)
                else -> 0.52 + rng.nextDouble(-0.04, 0.04)
            }
            val rsaSnr = when {
                isSol -> 1.0
                inDeep -> 4.1 + rng.nextDouble(-0.3, 0.3)
                inRem -> 1.1 + rng.nextDouble(-0.15, 0.15)
                else -> 2.2 + rng.nextDouble(-0.2, 0.2)
            }
            val dfa = when {
                isSol -> 1.25
                inDeep -> 0.72 + rng.nextDouble(-0.04, 0.04)
                inRem -> 1.26 + rng.nextDouble(-0.04, 0.04)
                else -> 0.98 + rng.nextDouble(-0.04, 0.04)
            }
            val hfEnt = when {
                isSol -> 0.88
                inDeep -> 0.54 + rng.nextDouble(-0.03, 0.03)
                inRem -> 0.86 + rng.nextDouble(-0.03, 0.03)
                else -> 0.72 + rng.nextDouble(-0.03, 0.03)
            }
            val respJitter = when {
                isSol -> 0.045
                inDeep -> 0.008 + rng.nextDouble(0.0, 0.003)
                inRem -> 0.050 + rng.nextDouble(-0.005, 0.005)
                else -> 0.022 + rng.nextDouble(-0.003, 0.003)
            }

            features.add(
                SleepFeatureExtractor.SleepEpochFeatures(
                    epochIndex = i,
                    startSec = t0 + i * 30L,
                    hr = hr,
                    hrStd = hrVol * 0.6,
                    hrDiffMean = hrVol * 0.7,
                    hrVol = hrVol,
                    rmssd = rmssd,
                    lnRmssd = kotlin.math.ln(rmssd),
                    motionP90 = if (isSol) 0.15 else 0.015,
                    motionActiveFrac = if (isSol) 0.35 else 0.0,
                    coarseAsleepFrac = if (isSol) 0.0 else 1.0,
                    coarseAwakeFrac = if (isSol) 1.0 else 0.0,
                    skinTempC = 34.5,
                    skinTempDeltaC = if (isSol) -0.45 else 0.05,
                    rsaSnr = rsaSnr,
                    lnRsaSnr = kotlin.math.ln(rsaSnr),
                    hfNu = hfNu,
                    sd1Sd2Ratio = if (inDeep) 0.65 else if (inRem) 0.28 else 0.45,
                    dfaAlpha1 = dfa,
                    hfEntropy = hfEnt,
                    respPeakHz = 0.24,
                    respFreqJitterHz = respJitter,
                    skinTempSlopeCPerHr = if (inDeep) 0.25 else 0.0,
                    ppgLogVar = if (isSol) 1.4 else -0.4
                )
            )
        }

        val decoded = HsmmSleepDecoder.decode(features)
        val awakeCount = decoded.epochs.count { it.stage == SleepStage.AWAKE }
        val deepCount = decoded.epochs.count { it.stage == SleepStage.DEEP }
        val remCount = decoded.epochs.count { it.stage == SleepStage.REM }
        val asleepCount = (decoded.epochs.size - awakeCount).coerceAtLeast(1)

        assertTrue(
            "Symmetric 4-state RR weights must prevent false WASO inflation on clean RR night (got waso=${decoded.wasoMin}m)",
            decoded.wasoMin <= 15
        )
        assertTrue(
            "Deep share (${deepCount.toDouble() / asleepCount}) must remain well-represented (>= 0.18), not starved by LIGHT",
            deepCount.toDouble() / asleepCount >= 0.18
        )
        assertTrue(
            "REM share (${remCount.toDouble() / asleepCount}) must remain well-represented (>= 0.16), not starved by LIGHT",
            remCount.toDouble() / asleepCount >= 0.16
        )
        assertTrue(
            "True epochIndex autocorrelation must STILL detect ~105-min cycle across a 20-min BLE gap (got ${decoded.estimatedCycleHours}h)",
            decoded.estimatedCycleHours >= 1.58
        )
    }

    @Test
    fun personalBaseline_pureWhoop1HzDoesNotSelfReinforceStageBiasesWhileStillLearningChronotype() {
        // 30 pure WHOOP_1HZ nights with 32% Deep and stable 02:15 bedtime (ZERO WHOOP_EXPORT rows)
        val liveOnlyHistory = (1..30).map { d ->
            val date = LocalDate.of(2026, 11, 1).plusDays(d.toLong())
            val startSec = date.atTime(2, 15).atZone(moscowZone).toEpochSecond()
            DailySummaryEntity(
                dateIso = date.toString(),
                recoveryPct = 75,
                recoveryLabelRu = "Высокое",
                hrvRmssdMs = 44.0 + (d % 5) * 3.0,
                hrvDeltaPct = 4,
                rhrBpm = 61.0 - (d % 3) * 0.5,
                strainScore = 10.0,
                strainTargetMin = 8.0,
                strainTargetMax = 14.0,
                stressScore0To3 = 0.8,
                stressLevelRu = "Низкий",
                sleepTotalMin = 460,
                sleepNeedMin = 470,
                sleepDebtMin = 0,
                sleepEfficiencyPct = 94,
                sleepPerformancePct = 92,
                awakeMin = 24,
                lightMin = 200,
                deepMin = 150, // 32.6% Deep from HSMM itself!
                remMin = 110,
                respiratoryRateBpm = 14.2,
                skinTempC = 34.4,
                skinTempDeltaC = 0.0,
                spo2Pct = 97.0,
                sleepStartEpochSec = startSec,
                sleepEndEpochSec = startSec + 8L * 3600L,
                hypnogramJson = "[]",
                stressSeriesCsv = "",
                isDemo = false,
                sourceKind = "WHOOP_1HZ",
                recoveryStatus = "READY",
                sleepStageConfidence = 0.85
            )
        }

        val prior = PersonalBaselineEngine.computePersonalStagePrior(liveOnlyHistory, zoneId = moscowZone)
        assertEquals("Pure WHOOP_1HZ must NEVER self-reinforce deepLogBias", 0.0, prior.deepLogBias, 1e-9)
        assertEquals("Pure WHOOP_1HZ must NEVER self-reinforce remLogBias", 0.0, prior.remLogBias, 1e-9)
        assertEquals("Pure WHOOP_1HZ must NEVER self-reinforce shortNightDeepBoost", 0.0, prior.shortNightDeepBoost, 1e-9)
        assertNotNull("Non-circular chronotype MUST still be learned from WHOOP_1HZ hrvZ/rhrZ", prior.personalChronotypeBedNoonMin)
        assertTrue(
            "Learned WHOOP_1HZ owl chronotype should sit around 01:15..02:30 (795..870), got ${prior.personalChronotypeBedNoonMin}",
            prior.personalChronotypeBedNoonMin!! in 780..880
        )
    }

    @Test
    fun circadianEngine_earlyBirdDoesNotGetDoublePenalizedAt2315() {
        val earlyChronotype = 600 // 22:00
        val priorEarlyWindows = (1..10).map { d ->
            val s = LocalDate.of(2026, 12, d).atTime(22, 0).atZone(moscowZone).toEpochSecond()
            s to (s + 8L * 3600L)
        }
        val fridayStart = LocalDate.of(2026, 12, 11).atTime(23, 15).atZone(moscowZone).toEpochSecond()
        val eval = CircadianAndSleepQualityEngine.evaluateCircadian(
            sleepStartEpochSec = fridayStart,
            sleepEndEpochSec = fridayStart + 8L * 3600L,
            priorSleepWindows = priorEarlyWindows,
            zoneId = moscowZone,
            personalChronotypeBedNoonMin = earlyChronotype
        )
        assertEquals(
            "23:15 is well inside biological dark window -> latePhaseDelayMin must be 0 (no double penalty!)",
            0,
            eval.latePhaseDelayMin
        )
        assertTrue("bedtimeShiftMin should still capture the 75m shift honestly, got ${eval.bedtimeShiftMin}", eval.bedtimeShiftMin in 65..85)
        assertTrue("Single shift penalty at 23:15 must remain mild (<= 1%), got ${eval.recoveryPenaltyPct}%", eval.recoveryPenaltyPct <= 1)
    }

    @Test
    fun sri_observabilityMaskIgnoresOffWristSkippedNightsWithoutDroppingOrInflating() {
        // Scenario A: 7 identical 01:00..09:00 nights with Day 4 skipped off-wrist -> SRI must stay >= 95%
        val regularWithSkip = listOf(1, 2, 3, 5, 6, 7).map { d ->
            val s = LocalDate.of(2026, 12, d).atTime(1, 0).atZone(moscowZone).toEpochSecond()
            s to (s + 8L * 3600L)
        }
        val regularSri = SleepStageEngine.computeSleepRegularityIndex(regularWithSkip, moscowZone)
        assertNotNull("Regular schedule with 1 skipped night must still compute SRI", regularSri)
        assertTrue(
            "Single off-wrist skip must NOT drop SRI on a rock-steady schedule (got ${regularSri!!.sriPct}%)",
            regularSri.sriPct >= 95
        )

        // Scenario B: Chaotic schedule (alternating 22:00 and 03:00) with a 3-day off-wrist gap in the middle ->
        // must NOT inflate SRI toward 100% via fake 24h awake==awake pairs inside the gap!
        val chaoticWith3DayGap = listOf(
            LocalDate.of(2026, 12, 1).atTime(22, 0),
            LocalDate.of(2026, 12, 3).atTime(3, 0),  // 21h awake -> observed consecutive!
            LocalDate.of(2026, 12, 3).atTime(22, 0), // 11h awake -> observed consecutive!
            // Days 4, 5, 6 missed off-wrist!
            LocalDate.of(2026, 12, 7).atTime(22, 0),
            LocalDate.of(2026, 12, 9).atTime(3, 0)
        ).map { ldt ->
            val s = ldt.atZone(moscowZone).toEpochSecond()
            s to (s + 8L * 3600L)
        }
        val chaoticSri = SleepStageEngine.computeSleepRegularityIndex(chaoticWith3DayGap, moscowZone)
        assertNotNull("Chaotic schedule with 3-day gap must still compute SRI across observed pairs", chaoticSri)
        assertTrue(
            "3-day off-wrist gap must NOT inflate chaotic SRI (got ${chaoticSri!!.sriPct}%)",
            chaoticSri.sriPct <= 60
        )
    }

    @Test
    fun cycleSegmenter_refinesBeforeDedupRespectsCrossMidnightManualOverrideWearSiteAndNoNightDays() {
        val rng = Random(8412L)

        // A. Cross-midnight manual override + BICEP wear-site threshold check:
        //    Bout ends at 23:50 on Dec 19; next 40 min (23:50..00:30 Dec 20) have HR 57 and motionG = 0.045f
        //    (below wrist 0.060g, ABOVE bicep 0.028g!).
        val boutStart = LocalDate.of(2026, 12, 19).atTime(20, 30).atZone(moscowZone).toEpochSecond()
        val boutEnd = LocalDate.of(2026, 12, 19).atTime(23, 50).atZone(moscowZone).toEpochSecond()
        val manualCapCrossMidnight = LocalDate.of(2026, 12, 20).atTime(0, 10).atZone(moscowZone).toEpochSecond()
        val tailEnd = LocalDate.of(2026, 12, 20).atTime(0, 35).atZone(moscowZone).toEpochSecond()

        val crossMidnightSamples = ArrayList<OneHzSample>()
        var t = boutStart
        while (t <= tailEnd) {
            val isCore = t <= boutEnd
            crossMidnightSamples.add(
                OneHzSample(
                    epochSec = t,
                    hrBpm = if (isCore) 56 else 57,
                    motionG = if (isCore) 0.010f else 0.045f,
                    coarseAsleep = isCore,
                    coarseSleepState = if (isCore) 2 else 1,
                    skinTempC = 34.7f
                )
            )
            t++
        }

        // On BICEP (0.028g threshold), 0.045f motion is active -> must NOT extend into 23:50..00:35!
        val bicepCycles = PhysiologicalCycleSegmenter.segment(
            samples = crossMidnightSamples,
            zoneId = moscowZone,
            wearProfile = WhoopWearSite.BICEP.profile()
        )
        assertEquals(1, bicepCycles.size)
        assertTrue(
            "BICEP wearProfile (0.028g) must reject 0.045g adjacent motion from sleep extension",
            bicepCycles.first().sleepEndSec <= boutEnd + 60L
        )

        // On RIGHT_WRIST (0.060g threshold), WITH cross-midnight manual override at 00:10 Dec 20 (dateIso = 2026-12-20,
        // while raw bout ended on 2026-12-19 at 23:50!): refinement must stop strictly <= 00:10!
        val wristManualCrossMidnight = PhysiologicalCycleSegmenter.segment(
            samples = crossMidnightSamples,
            zoneId = moscowZone,
            manualSleepEndDateIso = "2026-12-20",
            manualSleepEndEpochSec = manualCapCrossMidnight,
            wearProfile = WhoopWearSite.RIGHT_WRIST.profile()
        )
        assertEquals(1, wristManualCrossMidnight.size)
        assertTrue(
            "Cross-midnight manual override at 00:10 must cap forward refinement (got ${wristManualCrossMidnight.first().sleepEndSec}, cap $manualCapCrossMidnight)",
            wristManualCrossMidnight.first().sleepEndSec <= manualCapCrossMidnight
        )

        // B. Post-midnight 5-hour overnight gap (00:30..05:30, same calendar date!) + NO_NIGHT_DAY preservation:
        //    Day 1: Sleep 02:00..09:00 Dec 16, awake until 00:30 Dec 17 -> strap off 00:30..05:30 (5h, startDay == endDay!)
        //    Day 2: Waking only 05:30..22:00 Dec 17 (no night sleep!)
        //    Day 3: Sleep 01:00..08:30 Dec 18, awake until 12:00 Dec 18
        val d1SleepStart = LocalDate.of(2026, 12, 16).atTime(2, 0).atZone(moscowZone).toEpochSecond()
        val d1SleepEnd = LocalDate.of(2026, 12, 16).atTime(9, 0).atZone(moscowZone).toEpochSecond()
        val d1Off = LocalDate.of(2026, 12, 17).atTime(0, 30).atZone(moscowZone).toEpochSecond()
        val d2On = LocalDate.of(2026, 12, 17).atTime(5, 30).atZone(moscowZone).toEpochSecond()
        val d2End = LocalDate.of(2026, 12, 17).atTime(22, 0).atZone(moscowZone).toEpochSecond()
        val d3SleepStart = LocalDate.of(2026, 12, 18).atTime(1, 0).atZone(moscowZone).toEpochSecond()
        val d3SleepEnd = LocalDate.of(2026, 12, 18).atTime(8, 30).atZone(moscowZone).toEpochSecond()
        val d3End = LocalDate.of(2026, 12, 18).atTime(12, 0).atZone(moscowZone).toEpochSecond()

        val multiDay = ArrayList<OneHzSample>()
        fun addRange(from: Long, to: Long, step: Long, asleep: Boolean, hr: Int) {
            var s = from
            while (s <= to) {
                multiDay.add(
                    OneHzSample(
                        epochSec = s,
                        hrBpm = hr + rng.nextInt(-1, 2),
                        motionG = if (asleep) 0.01f else 0.08f,
                        coarseAsleep = asleep,
                        coarseSleepState = if (asleep) 2 else 0
                    )
                )
                s += step
            }
        }
        addRange(d1SleepStart, d1SleepEnd, 1L, asleep = true, hr = 55)
        addRange(d1SleepEnd + 1L, d1Off, 30L, asleep = false, hr = 74)
        // 5-hour post-midnight gap 00:30..05:30 on Dec 17 (startDay == endDay!)
        addRange(d2On, d2End, 10L, asleep = false, hr = 110) // >= 600 samples on Dec 17!
        addRange(d3SleepStart, d3SleepEnd, 1L, asleep = true, hr = 56)
        addRange(d3SleepEnd + 1L, d3End, 30L, asleep = false, hr = 72)

        val sleepCycles = PhysiologicalCycleSegmenter.segment(multiDay, zoneId = moscowZone)
        assertEquals("Should segment 2 sleep cycles (Dec 16 & Dec 18)", 2, sleepCycles.size)
        assertEquals("2026-12-16", sleepCycles[0].dateIso)
        assertTrue(
            "5-hour post-midnight gap (00:30..05:30) MUST close Day 1 wakingEndSec <= 00:30 (got ${sleepCycles[0].wakingEndSec})",
            sleepCycles[0].wakingEndSec <= d1Off
        )
        assertFalse("Day 1 must be closed", sleepCycles[0].isOpen)
        assertEquals("2026-12-18", sleepCycles[1].dateIso)

        val noNightDays = PhysiologicalCycleSegmenter.segmentUnownedNoNightDays(multiDay, sleepCycles, zoneId = moscowZone)
        assertEquals("Dec 17 sleepless day MUST be preserved as a first-class NO_NIGHT_DAY!", 1, noNightDays.size)
        assertEquals("2026-12-17", noNightDays.first().dateIso)
        assertEquals(PhysiologicalCycleSegmenter.CycleKind.NO_NIGHT_DAY, noNightDays.first().kind)
        assertFalse("Past NO_NIGHT_DAY Dec 17 must be closed once Dec 18 arrives", noNightDays.first().isOpen)
        assertTrue("Dec 17 NO_NIGHT_DAY waking range must cover 05:30..22:00", noNightDays.first().wakingStartSec >= d2On && noNightDays.first().wakingEndSec <= d2End)

        // Verify uniqueness of combined dates
        val allDates = (sleepCycles + noNightDays).map { it.dateIso }
        assertEquals("Combined cycles must have strictly unique chronological dateIso", allDates.size, allDates.toSet().size)
    }

    @Test
    fun sleepStageEngine_short2h35mNightAccruesSleepDebtInsteadOfDecayingIt() {
        val shortNight = RealisticTelemetryFixtures.generateNight1Hz(
            RealisticTelemetryFixtures.NightConfig(
                totalDurationMin = 170, // ~2h 35m asleep after 12m SOL
                sleepLatencyMin = 12,
                baselineRhrBpm = 60.0,
                baselineRmssdMs = 45.0,
                seed = 6612L
            )
        )
        val analysis = SleepStageEngine.analyzeNight(
            samples = shortNight.samples,
            baseline = BaselineHistory(emptyList(), emptyList(), emptyList(), emptyList()),
            params = AlgorithmParams(baseSleepNeedMin = 480),
            priorSleepDebtMin = 40,
            dayStrainForNeed = 10.0,
            gapDays = 1,
            zoneId = moscowZone
        )
        assertNotNull("Valid 2h 35m night must return SleepAnalysis", analysis)
        assertTrue("Total sleep should sit in 120..179m, got ${analysis!!.totalSleepMin}m", analysis.totalSleepMin in 120..179)
        assertTrue(
            "Valid short 2h 35m night MUST increase sleepDebtMin above prior 40m (got ${analysis.sleepDebtMin}m)",
            analysis.sleepDebtMin > 40
        )
    }

    @Test
    fun hsmmDecoder_short3HourAndFull8HourNightsWithUserRealPriorNeverOverCallDeepSleep() {
        val params = AlgorithmParams(baseSleepNeedMin = 480, wearSite = WhoopWearSite.RIGHT_WRIST)
        val bundle = RealisticTelemetryFixtures.loadBundledWhoopExport(params)
        val realPrior = PersonalBaselineEngine.computePersonalStagePrior(
            history = bundle.dailySummaries.sortedBy { it.dateIso },
            zoneId = moscowZone
        )
        val emptyBase = BaselineHistory(emptyList(), emptyList(), emptyList(), emptyList())

        // 1. 3-hour night WITH full RR + user's real 27.5%-Deep personal prior:
        //    Deep MUST stay physiologically realistic (never 2 hours / 67% out of 3 hours!)
        val night3h = RealisticTelemetryFixtures.generateNight1Hz(
            RealisticTelemetryFixtures.NightConfig(
                totalDurationMin = 190, // ~3h asleep after 10m SOL
                sleepLatencyMin = 10,
                baselineRhrBpm = 62.0,
                baselineRmssdMs = 36.0,
                includeRr = true,
                seed = 7003L
            )
        )
        val a3h = SleepStageEngine.analyzeNight(
            samples = night3h.samples,
            baseline = emptyBase,
            params = params,
            zoneId = moscowZone,
            personalStagePrior = realPrior
        )!!
        val deepFrac3h = a3h.deepMin.toDouble() / a3h.totalSleepMin.coerceAtLeast(1)
        val lightFrac3h = a3h.lightMin.toDouble() / a3h.totalSleepMin.coerceAtLeast(1)
        assertTrue(
            "3h night with real prior must NEVER over-call Deep >= 50% (got ${a3h.deepMin}m / ${a3h.totalSleepMin}m = ${(deepFrac3h * 100).roundToInt()}%)",
            deepFrac3h in 0.15..0.48
        )
        assertTrue(
            "3h night must preserve substantial Light sleep >= 35% (got ${a3h.lightMin}m / ${a3h.totalSleepMin}m = ${(lightFrac3h * 100).roundToInt()}%)",
            lightFrac3h >= 0.35
        )

        // 2. 3-hour night WITHOUT RR (HR + motion only) + user's real personal prior:
        val night3hNoRr = RealisticTelemetryFixtures.generateNight1Hz(
            RealisticTelemetryFixtures.NightConfig(
                totalDurationMin = 190,
                sleepLatencyMin = 10,
                baselineRhrBpm = 62.0,
                baselineRmssdMs = 36.0,
                includeRr = false,
                seed = 7004L
            )
        )
        val a3hNoRr = SleepStageEngine.analyzeNight(
            samples = night3hNoRr.samples,
            baseline = emptyBase,
            params = params,
            zoneId = moscowZone,
            personalStagePrior = realPrior
        )!!
        val deepFrac3hNoRr = a3hNoRr.deepMin.toDouble() / a3hNoRr.totalSleepMin.coerceAtLeast(1)
        assertTrue(
            "3h no-RR night must NEVER over-call Deep >= 45% (got ${a3hNoRr.deepMin}m / ${a3hNoRr.totalSleepMin}m)",
            deepFrac3hNoRr <= 0.45
        )
        assertTrue(
            "3h no-RR night must honestly report low staging confidence (< 0.50), got ${a3hNoRr.stageConfidence0To1}",
            a3hNoRr.stageConfidence0To1 < 0.50
        )

        // 3. Full 8-hour night WITH user's real personal prior:
        val night8h = RealisticTelemetryFixtures.generateNight1Hz(
            RealisticTelemetryFixtures.NightConfig(
                totalDurationMin = 480,
                sleepLatencyMin = 12,
                baselineRhrBpm = 62.0,
                baselineRmssdMs = 36.0,
                includeRr = true,
                seed = 7008L
            )
        )
        val a8h = SleepStageEngine.analyzeNight(
            samples = night8h.samples,
            baseline = emptyBase,
            params = params,
            zoneId = moscowZone,
            personalStagePrior = realPrior
        )!!
        val deepFrac8h = a8h.deepMin.toDouble() / a8h.totalSleepMin.coerceAtLeast(1)
        val remFrac8h = a8h.remMin.toDouble() / a8h.totalSleepMin.coerceAtLeast(1)
        val lightFrac8h = a8h.lightMin.toDouble() / a8h.totalSleepMin.coerceAtLeast(1)
        assertTrue("8h night Deep fraction must sit in 0.14..0.38, got ${(deepFrac8h * 100).roundToInt()}%", deepFrac8h in 0.14..0.38)
        assertTrue("8h night REM fraction must sit in 0.12..0.34, got ${(remFrac8h * 100).roundToInt()}%", remFrac8h in 0.12..0.34)
        assertTrue("8h night Light fraction must sit in 0.35..0.68, got ${(lightFrac8h * 100).roundToInt()}%", lightFrac8h in 0.35..0.68)
    }
}
