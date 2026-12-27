package dev.takt.app.scenarios

import dev.takt.app.compute.AlgorithmParams
import dev.takt.app.compute.BaselineHistory
import dev.takt.app.compute.HrvAndStressEngine
import dev.takt.app.compute.OneHzSample
import dev.takt.app.compute.RecoveryStatus
import dev.takt.app.compute.SleepStage
import dev.takt.app.compute.SleepStageEngine
import dev.takt.app.compute.baseline.PersonalBaselineEngine
import dev.takt.app.compute.core.MeasurementQuality
import dev.takt.app.compute.core.MetricSource
import dev.takt.app.compute.extract.MaxHrEstimator
import dev.takt.app.compute.extract.MaxHrPeakEvent
import dev.takt.app.compute.extract.MaxHrSource
import dev.takt.app.compute.recovery.AutonomicTrendAnalyzer
import dev.takt.app.compute.recovery.NocturnalAutonomicAnalyzer
import dev.takt.app.compute.recovery.RecoveryEngine
import dev.takt.app.compute.signal.BeatQualityFilter
import dev.takt.app.compute.signal.ExtractionMode
import dev.takt.app.compute.sleep.PersonalStagePrior
import dev.takt.app.compute.strain.SignalConditioner
import dev.takt.app.compute.strain.TrainingLoadBalancer
import dev.takt.app.compute.strain.WhoopWearSite
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import kotlin.math.abs

/**
 * End-to-end real-world physiology scenario tests for ТАКТ Phase 1–3 architecture:
 *  - [BeatQualityFilter] (sub-60 bpm bradycardia, ectopics, 1-s dropped-epoch non-bridging, saturation/motion)
 *  - [NocturnalAutonomicAnalyzer] + [SleepStageEngine] + HSMM decoupling & quality contracts
 *  - [MaxHrEstimator] (1×/2× cadence-lock rejection, multi-session & dual-sensor confirmation, decay, beta blockers)
 *  - [PersonalBaselineEngine] + [RecoveryEngine] + [AutonomicTrendAnalyzer] + [TrainingLoadBalancer]
 *  - [HrvAndStressEngine.computeDaytimeStressSeries] & SpO2 dense/sparse night analysis
 *  - Real 141-night bundled WHOOP GDPR export validation
 */
class RealWorldPhysiologyScenariosTest {

    // ============================================================================================
    // 1. BEAT QUALITY FILTER SCENARIOS
    // ============================================================================================

    @Test
    fun beatQualityFilter_sub60BpmBradycardiaPreservesContiguousClockAndRmssd() {
        val night = RealisticTelemetryFixtures.generateNight1Hz(
            baselineRhrBpm = 44.0,
            baselineRmssdMs = 86.0,
            respiratoryRateBpm = 13.5,
            sleepLatencyMin = 15,
            totalDurationMin = 450,
            wearSite = WhoopWearSite.LEFT_WRIST,
            seed = 1101L
        )
        // Confirm fixture truly models sub-60 bpm empty-RR seconds (>20% empty)
        val asleepSamples = night.samples.filter { it.coarseAsleep }
        val emptyRrFrac = asleepSamples.count { it.rrMs.isEmpty() }.toDouble() / asleepSamples.size
        assertTrue(
            "44 bpm athletic sleep must legitimately contain >20% empty-RR seconds, got ${(emptyRrFrac * 100).toInt()}%",
            emptyRrFrac > 0.20
        )

        val stream = BeatQualityFilter.extract(
            samples = asleepSamples,
            wearProfile = WhoopWearSite.LEFT_WRIST.profile(),
            mode = ExtractionMode.NOCTURNAL
        )
        assertTrue("Clean bradycardia stream should keep artifactFraction < 0.08, got ${stream.artifactFraction}", stream.artifactFraction < 0.08)

        val (rmssd, pairs) = BeatQualityFilter.computeContiguousRmssd(stream.beats, minPairs = 500)
        assertNotNull("Sub-60 bpm bradycardia must yield contiguous RMSSD", rmssd)
        assertTrue("Expected >12,000 contiguous beat pairs across 7h athletic night, got $pairs", pairs > 12_000)
        assertTrue(
            "Athletic bradycardia RMSSD should reflect ~65..115 ms physiological range, got $rmssd",
            rmssd!! in 65.0..115.0
        )
    }

    @Test
    fun beatQualityFilter_rejectsPvcEctopicsAndOpticalArtifactsWithoutInflatingRmssd() {
        val cleanNight = RealisticTelemetryFixtures.generateNight1Hz(
            baselineRhrBpm = 58.0,
            baselineRmssdMs = 58.0,
            ectopicBurstCount = 0,
            opticalSaturationBlocks = 0,
            motionBurstCount = 0,
            seed = 1102L
        )
        val noisyNight = RealisticTelemetryFixtures.generateNight1Hz(
            baselineRhrBpm = 58.0,
            baselineRmssdMs = 58.0,
            ectopicBurstCount = 36,
            opticalSaturationBlocks = 6,
            motionBurstCount = 6,
            seed = 1102L
        )
        val profile = WhoopWearSite.RIGHT_WRIST.profile()
        val cleanStream = BeatQualityFilter.extract(cleanNight.samples.filter { it.coarseAsleep }, profile, ExtractionMode.NOCTURNAL)
        val noisyStream = BeatQualityFilter.extract(noisyNight.samples.filter { it.coarseAsleep }, profile, ExtractionMode.NOCTURNAL)

        assertTrue(
            "Noisy night must reject ectopic/sensor artifacts (rejectedArtifact=${noisyStream.rejectedArtifactBeats}, rejectedSensor=${noisyStream.rejectedSensorBeats})",
            noisyStream.rejectedArtifactBeats + noisyStream.rejectedSensorBeats >= 40
        )
        assertTrue("Noisy artifactFraction (${noisyStream.artifactFraction}) must exceed clean (${cleanStream.artifactFraction})", noisyStream.artifactFraction > cleanStream.artifactFraction)

        val (cleanRmssd, _) = BeatQualityFilter.computeContiguousRmssd(cleanStream.beats, minPairs = 500)
        val (noisyRmssd, _) = BeatQualityFilter.computeContiguousRmssd(noisyStream.beats, minPairs = 500)
        assertNotNull(cleanRmssd)
        assertNotNull(noisyRmssd)
        val relErr = abs(noisyRmssd!! - cleanRmssd!!) / cleanRmssd
        assertTrue(
            "Ectopic bursts & saturation must not inflate RMSSD (clean=$cleanRmssd, noisy=$noisyRmssd, relErr=$relErr)",
            relErr <= 0.14
        )
    }

    @Test
    fun beatQualityFilter_neverBridgesAcrossDroppedOneSecondMotionOrSaturationSpike() {
        val t0 = RealisticTelemetryFixtures.DEFAULT_NIGHT_START_SEC
        val samples = ArrayList<OneHzSample>(400)
        // Build clean 1000 ms beats separated every 20 seconds by a 1-second optical/motion dropout
        // across which RR shifts sharply by +200 ms (900 -> 1100 -> 900). If a filter ever bridged
        // across the dropped second, RMSSD would spike above 40 ms instead of staying ~5 ms!
        var levelRr = 920
        for (s in 0 until 400) {
            val isDrop = s > 0 && s % 20 == 0
            if (isDrop) {
                levelRr = if (levelRr == 920) 1120 else 920
                val isSat = (s / 20) % 2 == 0
                samples.add(
                    OneHzSample(
                        epochSec = t0 + s,
                        hrBpm = if (isSat) 0 else 85,
                        rrMs = listOf(if (isSat) 0 else 705),
                        motionG = if (isSat) 0.01f else 0.35f,
                        opticalSaturated = isSat,
                        coarseAsleep = true
                    )
                )
            } else {
                val rr = levelRr + if (s % 2 == 0) 3 else -3
                samples.add(
                    OneHzSample(
                        epochSec = t0 + s,
                        hrBpm = (60_000.0 / rr).toInt(),
                        rrMs = listOf(rr),
                        motionG = 0.008f,
                        coarseAsleep = true
                    )
                )
            }
        }

        val stream = BeatQualityFilter.extract(samples, WhoopWearSite.RIGHT_WRIST.profile(), ExtractionMode.NOCTURNAL)
        assertTrue("All 19 dropped seconds must count as sensor rejections", stream.rejectedSensorBeats >= 19)

        val (rmssd, pairs) = BeatQualityFilter.computeContiguousRmssd(stream.beats, minPairs = 100)
        assertNotNull(rmssd)
        assertTrue("Expected >300 valid contiguous pairs inside clean segments, got $pairs", pairs > 300)
        assertTrue(
            "RMSSD must stay ~6 ms and NEVER bridge the 200 ms jumps across dropped 1-s spikes (got $rmssd ms)",
            rmssd!! < 12.0
        )
    }

    // ============================================================================================
    // 2. NOCTURNAL AUTONOMIC + SLEEP STAGE ENGINE + HSMM DECOUPLING SCENARIOS
    // ============================================================================================

    @Test
    fun nocturnalAutonomic_resistsEveningAlcoholAndLateMealEarlySuppression() {
        val cleanNight = RealisticTelemetryFixtures.generateNight1Hz(
            baselineRhrBpm = 56.0,
            baselineRmssdMs = 66.0,
            eveningAlcoholOrLateMeal = false,
            seed = 1201L
        )
        val alcoholNight = RealisticTelemetryFixtures.generateNight1Hz(
            baselineRhrBpm = 56.0,
            baselineRmssdMs = 66.0,
            eveningAlcoholOrLateMeal = true,
            seed = 1201L
        )
        val profile = WhoopWearSite.RIGHT_WRIST.profile()
        val cleanBeats = BeatQualityFilter.extract(cleanNight.samples, profile, ExtractionMode.NOCTURNAL)
        val alcBeats = BeatQualityFilter.extract(alcoholNight.samples, profile, ExtractionMode.NOCTURNAL)

        // Verify early 2.5h of alcohol night really is suppressed before checking settled summary
        val earlyCutoffMs = (alcoholNight.startEpochSec + 120 * 60L) * 1000L
        val (earlyAlcRmssd, _) = BeatQualityFilter.computeContiguousRmssd(
            alcBeats.beats.filter { it.timeMs < earlyCutoffMs },
            minPairs = 50
        )
        assertNotNull(earlyAlcRmssd)

        val cleanSummary = NocturnalAutonomicAnalyzer.analyze(cleanNight.samples, cleanBeats, profile)
        val alcSummary = NocturnalAutonomicAnalyzer.analyze(alcoholNight.samples, alcBeats, profile)

        assertEquals(MeasurementQuality.HIGH, cleanSummary.hrvRmssdMs.quality)
        assertEquals(MeasurementQuality.HIGH, alcSummary.hrvRmssdMs.quality)
        assertNotNull(alcSummary.hrvRmssdMs.value)
        assertNotNull(alcSummary.rhrBpm.value)

        assertTrue(
            "Settled-half weighted nocturnal HRV (${alcSummary.hrvRmssdMs.value}) must resist early alcohol suppression (early=$earlyAlcRmssd, clean=${cleanSummary.hrvRmssdMs.value})",
            alcSummary.hrvRmssdMs.value!! > earlyAlcRmssd!! + 8.0 &&
                abs(alcSummary.hrvRmssdMs.value!! - cleanSummary.hrvRmssdMs.value!!) <= 5.0
        )
        assertTrue(
            "Weighted P30 nocturnal RHR (${alcSummary.rhrBpm.value}) must stay near settled 56 bpm despite +10 bpm early alcohol spike",
            alcSummary.rhrBpm.value!! <= 60.5
        )
        assertNotNull("Alcohol night should register a clear nocturnal HR dip as HR settles", alcSummary.hrDip)
        assertTrue("Expected positive HR dip >= 8%, got ${alcSummary.hrDip!!.dipPct}%", alcSummary.hrDip!!.dipPct >= 8.0)
        assertTrue("Nadir should fall in the settled second half (>= 0.40), got ${alcSummary.hrDip!!.nadirProgress0To1}", alcSummary.hrDip!!.nadirProgress0To1 >= 0.40)
    }

    @Test
    fun sleepStageEngine_nocturnalAutonomicVitalsAreStrictlyInvariantToHsmmStagePriors() {
        val night = RealisticTelemetryFixtures.generateNight1Hz(
            baselineRhrBpm = 57.0,
            baselineRmssdMs = 64.0,
            respiratoryRateBpm = 14.5,
            spo2BasePct = 96.8,
            seed = 1202L
        )
        val params = AlgorithmParams(wearSite = WhoopWearSite.RIGHT_WRIST)

        val lowDeepPrior = SleepStageEngine.analyzeNight(
            samples = night.samples,
            baseline = BaselineHistory(),
            params = params,
            zoneId = RealisticTelemetryFixtures.DEFAULT_ZONE,
            personalStagePrior = PersonalStagePrior(deepLogBias = -0.25, remLogBias = 0.25)
        )
        val highDeepPrior = SleepStageEngine.analyzeNight(
            samples = night.samples,
            baseline = BaselineHistory(),
            params = params,
            zoneId = RealisticTelemetryFixtures.DEFAULT_ZONE,
            personalStagePrior = PersonalStagePrior(deepLogBias = 0.25, remLogBias = -0.25)
        )
        assertNotNull(lowDeepPrior)
        assertNotNull(highDeepPrior)

        // Stage-free Layer-2 contract: HRV, RHR, Resp, SkinTemp, SpO2, Quality MUST NOT shift by even 0.1!
        assertEquals("HRV must be bit-for-bit invariant to HSMM stage priors", lowDeepPrior!!.sleepHrvRmssdMs, highDeepPrior!!.sleepHrvRmssdMs)
        assertEquals("RHR must be bit-for-bit invariant to HSMM stage priors", lowDeepPrior.sleepRhrBpm, highDeepPrior.sleepRhrBpm)
        assertEquals("Resp rate must be invariant to HSMM stage priors", lowDeepPrior.respiratoryRateBpm, highDeepPrior.respiratoryRateBpm)
        assertEquals("Skin temp must be invariant to HSMM stage priors", lowDeepPrior.avgSkinTempC, highDeepPrior.avgSkinTempC)
        assertEquals("SpO2 must be invariant to HSMM stage priors", lowDeepPrior.avgSpo2Pct, highDeepPrior.avgSpo2Pct)
        assertEquals("HRV quality must be invariant", lowDeepPrior.hrvQuality, highDeepPrior.hrvQuality)
        assertEquals("HRV valid windows must be invariant", lowDeepPrior.hrvValidWindows, highDeepPrior.hrvValidWindows)
        assertEquals("RHR quality must be invariant", lowDeepPrior.rhrQuality, highDeepPrior.rhrQuality)

        // HSMM staging itself should respond directionally to the prior
        assertTrue(
            "Positive Deep prior (${highDeepPrior.deepMin}m) should produce >= Deep than negative prior (${lowDeepPrior.deepMin}m)",
            highDeepPrior.deepMin >= lowDeepPrior.deepMin
        )
    }

    @Test
    fun nocturnalAutonomic_sparseAndCorruptedNightsEmitHonestLowAndInsufficientQuality() {
        val profile = WhoopWearSite.RIGHT_WRIST.profile()
        val t0 = RealisticTelemetryFixtures.DEFAULT_NIGHT_START_SEC

        // Case A: Heavily corrupted night (80% optical saturation) -> INSUFFICIENT
        val corrupted = RealisticTelemetryFixtures.generateNight1Hz(
            totalDurationMin = 240,
            seed = 1203L
        ).samples.mapIndexed { idx, s ->
            if (idx % 5 != 0) s.copy(opticalSaturated = true, hrBpm = 0, rrMs = emptyList()) else s
        }
        val corruptBeats = BeatQualityFilter.extract(corrupted, profile, ExtractionMode.NOCTURNAL)
        val corruptSummary = NocturnalAutonomicAnalyzer.analyze(corrupted, corruptBeats, profile)
        assertEquals(MeasurementQuality.INSUFFICIENT, corruptSummary.hrvRmssdMs.quality)
        assertNull(corruptSummary.hrvRmssdMs.value)
        assertFalse(corruptSummary.hrvRmssdMs.isUsableForScoring)
        assertFalse(corruptSummary.hrvRmssdMs.isUsableForBaseline)

        // Case B: Sparse night — 22 minutes of clean quiet sleep embedded in 3h of noisy tossing -> 4 valid 5-min windows -> LOW
        val cleanBase = RealisticTelemetryFixtures.generateNight1Hz(
            startEpochSec = t0,
            sleepLatencyMin = 0,
            totalDurationMin = 180,
            baselineRhrBpm = 58.0,
            baselineRmssdMs = 60.0,
            seed = 1204L
        ).samples
        val sparse = cleanBase.mapIndexed { idx, s ->
            val inCleanWindow = idx in (30 * 60) until (52 * 60) // 22 clean minutes (~4 strict 5-min windows)
            if (inCleanWindow) s else s.copy(motionG = 0.25f, rrMs = emptyList())
        }
        val sparseBeats = BeatQualityFilter.extract(sparse, profile, ExtractionMode.NOCTURNAL)
        val sparseSummary = NocturnalAutonomicAnalyzer.analyze(sparse, sparseBeats, profile)
        assertEquals(
            "~4 valid 5-min windows should classify as LOW quality (got windows=${sparseSummary.hrvRmssdMs.coverage.validWindows})",
            MeasurementQuality.LOW,
            sparseSummary.hrvRmssdMs.quality
        )
        assertTrue(sparseSummary.hrvRmssdMs.isUsableForScoring)
        assertFalse("LOW quality night must NEVER enter personal baseline", sparseSummary.hrvRmssdMs.isUsableForBaseline)
    }

    @Test
    fun sleepStageEngine_hsmmConfidenceHighWithRrAndDropsHonestlyWithoutRr() {
        val withRrNight = RealisticTelemetryFixtures.generateNight1Hz(
            baselineRhrBpm = 58.0,
            baselineRmssdMs = 64.0,
            respiratoryRateBpm = 14.5,
            includeRr = true,
            seed = 1205L
        )
        val noRrNight = RealisticTelemetryFixtures.generateNight1Hz(
            baselineRhrBpm = 58.0,
            baselineRmssdMs = 64.0,
            respiratoryRateBpm = 14.5,
            includeRr = false,
            seed = 1205L
        )
        val params = AlgorithmParams()
        val withRr = SleepStageEngine.analyzeNight(withRrNight.samples, BaselineHistory(), params, zoneId = RealisticTelemetryFixtures.DEFAULT_ZONE)
        val noRr = SleepStageEngine.analyzeNight(noRrNight.samples, BaselineHistory(), params, zoneId = RealisticTelemetryFixtures.DEFAULT_ZONE)

        assertNotNull(withRr)
        assertNotNull(noRr)

        assertEquals(MeasurementQuality.HIGH, withRr!!.hrvQuality)
        assertTrue("Full RR night should have high staging confidence (>=0.65), got ${withRr.stageConfidence0To1}", withRr.stageConfidence0To1 >= 0.65)
        assertNotNull("Full RR night should extract respiratory rate", withRr.respiratoryRateBpm)
        assertTrue(
            "Extracted resp rate (${withRr.respiratoryRateBpm}) should match configured 14.5 rpm ±1.2",
            abs(withRr.respiratoryRateBpm!! - 14.5) <= 1.2
        )

        assertEquals(MeasurementQuality.INSUFFICIENT, noRr!!.hrvQuality)
        assertNull("Without RR, HRV must be null (no fabrication)", noRr.sleepHrvRmssdMs)
        assertNotNull("Without RR, RHR from 1 Hz HR must remain valid", noRr.sleepRhrBpm)
        assertTrue(
            "Without RR, stageConfidence (${noRr.stageConfidence0To1}) must drop substantially below withRr (${withRr.stageConfidence0To1})",
            noRr.stageConfidence0To1 <= withRr.stageConfidence0To1 - 0.15 && noRr.stageConfidence0To1 <= 0.60
        )

        // Hamilton minute conservation holds in both modes
        val expectedTib = Math.round(noRr.epochs.size * 0.5).toInt()
        assertEquals(expectedTib, noRr.awakeMin + noRr.lightMin + noRr.deepMin + noRr.remMin)
    }

    @Test
    fun sleepStageEngine_saturatedBlockDoesNotAttractFakeDeepAndLongSolPreservesFirstDeepCycle() {
        // Part A: Inject a 20-minute optical saturation blackout during late REM/Light period
        val baseNight = RealisticTelemetryFixtures.generateNight1Hz(
            sleepLatencyMin = 15,
            totalDurationMin = 480,
            baselineRhrBpm = 58.0,
            baselineRmssdMs = 62.0,
            seed = 1206L
        )
        val blackoutStartSec = 340 * 60 // min 340..360 (late night, Light/REM window)
        val blackoutEndSec = 360 * 60
        val withBlackout = baseNight.samples.mapIndexed { idx, s ->
            if (idx in blackoutStartSec until blackoutEndSec) {
                s.copy(hrBpm = 0, rrMs = emptyList(), opticalSaturated = true, motionG = 0.006f)
            } else s
        }
        val blackoutAnalysis = SleepStageEngine.analyzeNight(
            samples = withBlackout,
            baseline = BaselineHistory(),
            params = AlgorithmParams(),
            zoneId = RealisticTelemetryFixtures.DEFAULT_ZONE
        )
        assertNotNull(blackoutAnalysis)
        val blackoutEpochRange = (blackoutStartSec / 30) until (blackoutEndSec / 30)
        val fakeDeepInBlackout = blackoutAnalysis!!.epochs
            .filterIndexed { i, _ -> i in blackoutEpochRange }
            .count { it.stage == SleepStage.DEEP }
        assertTrue(
            "20-min optical saturation blackout must NOT attract fake Deep sleep (got $fakeDeepInBlackout/40 Deep epochs)",
            fakeDeepInBlackout <= 4
        )

        // Part B: Long 48-minute Sleep Onset Latency + 25-minute mid-night split awakening
        val longSolNight = RealisticTelemetryFixtures.generateNight1Hz(
            sleepLatencyMin = 48,
            midNightAwakeningMin = 25,
            totalDurationMin = 520,
            baselineRhrBpm = 57.0,
            baselineRmssdMs = 65.0,
            seed = 1207L
        )
        val longSolAnalysis = SleepStageEngine.analyzeNight(
            samples = longSolNight.samples,
            baseline = BaselineHistory(),
            params = AlgorithmParams(),
            zoneId = RealisticTelemetryFixtures.DEFAULT_ZONE
        )
        assertNotNull(longSolAnalysis)
        val a = longSolAnalysis!!
        assertTrue("Long 48m SOL must be detected (>=36m), got ${a.sleepOnsetLatencyMin}m", a.sleepOnsetLatencyMin >= 36)
        assertTrue("Mid-night 25m awakening must register WASO >= 15m, got ${a.wasoMin}m", a.wasoMin >= 15)
        assertTrue("Mid-night awakening must register >= 1 awakening, got ${a.awakeningsCount}", a.awakeningsCount >= 1)
        assertTrue("Long SOL must NOT shift away the first consolidated Deep cycle (deepMin >= 45m), got ${a.deepMin}m", a.deepMin >= 45)
    }

    @Test
    fun nocturnalAutonomic_respectsWhoopCoarseSleepStateOrdinalsForQuietAwakeAndUpVsStill() {
        // Real WHOOP 5.0 MG firmware CoarseSleepState ordinals (WhoopDecoders.kt):
        //   0 = WAKE, 1 = STILL, 2 = SLEEP, 3 = UP
        // Real-world scenario: user sits quietly on couch / lies in bed scrolling phone for 90 min
        // with low wrist motion (0.012g) and coarseSleepState = 0 (WAKE) / 3 (UP), HR 72 bpm, HRV 28 ms,
        // then sleeps 5h in coarseSleepState = 2 (SLEEP) / 1 (STILL) at HR 55 bpm, HRV 68 ms.
        val t0 = RealisticTelemetryFixtures.DEFAULT_NIGHT_START_SEC
        val awakeCalmSamples = RealisticTelemetryFixtures.generateWakingDay1Hz(
            startEpochSec = t0,
            sleepRhrBpm = 55.0,
            sleepRmssdMs = 68.0,
            wearSite = WhoopWearSite.LEFT_WRIST,
            blocks = listOf(
                RealisticTelemetryFixtures.WakingBlock.StressfulMeeting(
                    durationMin = 90,
                    hrDeltaAboveCalmDesk = 12.0,
                    rsaCrushAmpMs = 14.0
                )
            ),
            seed = 1208L
        ).samples.mapIndexed { idx, s ->
            // Real WHOOP firmware emits 0 (WAKE) or 3 (UP) while quietly awake on couch/phone
            s.copy(
                motionG = 0.010f,
                coarseAsleep = false,
                coarseSleepState = if (idx < 45 * 60) 3 else 0
            )
        }

        val sleepStart = t0 + 90 * 60L
        val asleepNight = RealisticTelemetryFixtures.generateNight1Hz(
            startEpochSec = sleepStart,
            sleepLatencyMin = 0,
            totalDurationMin = 300,
            baselineRhrBpm = 55.0,
            baselineRmssdMs = 68.0,
            wearSite = WhoopWearSite.LEFT_WRIST,
            seed = 1209L
        ).samples.mapIndexed { idx, s ->
            // Include 25 min of real firmware STILL (ordinal 1) during quiet sleep transitions
            val st = if (idx in 0 until (25 * 60)) 1 else 2
            s.copy(coarseAsleep = st == 2, coarseSleepState = st)
        }

        val combined = awakeCalmSamples + asleepNight
        val profile = WhoopWearSite.LEFT_WRIST.profile()
        val beats = BeatQualityFilter.extract(combined, profile, ExtractionMode.NOCTURNAL)
        val summary = NocturnalAutonomicAnalyzer.analyze(combined, beats, profile)

        // None of the 90-min quiet WAKE(0)/UP(3) period (buckets 0..179) should be accepted as quiet SLEEP!
        val awakeBucketsLeaked = summary.quietAsleepEpochBuckets.count { it < 180 }
        assertEquals(
            "Quiet WAKE(0)/UP(3) periods before bed MUST NOT leak into quietAsleepEpochBuckets (leaked $awakeBucketsLeaked/180 buckets)",
            0,
            awakeBucketsLeaked
        )
        // Meanwhile quiet STILL(1) transition epochs (buckets 180..229) should NOT be treated as explicit AWAKE!
        val stillBucketsKept = summary.quietAsleepEpochBuckets.count { it in 180 until 230 }
        assertTrue(
            "Quiet STILL(1) sleep transition epochs should be retained (kept $stillBucketsKept/50)",
            stillBucketsKept >= 35
        )
    }

    // ============================================================================================
    // 3. MAX HR ESTIMATOR SCENARIOS
    // ============================================================================================

    @Test
    fun maxHrEstimator_rejects1xAnd2xOpticalCadenceLockOnOutdoorRun() {
        val agePrior = MaxHrEstimator.agePriorBpm(ageYears = 30, isFemale = false) // 187 bpm
        val profile = WhoopWearSite.RIGHT_WRIST.profile()

        // Run A: 2× harmonic cadence lock (optical 184 bpm @ stepCadence = 92) while true aerobic peak is 158 bpm
        val runDoubleLock = RealisticTelemetryFixtures.generateWakingDay1Hz(
            blocks = listOf(
                RealisticTelemetryFixtures.WakingBlock.CalmDesk(durationMin = 10),
                RealisticTelemetryFixtures.WakingBlock.OutdoorRun(
                    durationMin = 30,
                    startHrBpm = 115,
                    peakHrBpm = 158,
                    stepCadence = 172,
                    cadenceLockMode = RealisticTelemetryFixtures.CadenceLockMode.DOUBLE_CADENCE_184_AT_92
                )
            ),
            seed = 1301L
        )
        val condA = SignalConditioner.condition(runDoubleLock.samples, profile)
        // With Redmi Watch cross-check: 184 bpm optical lock MUST be rejected; peak must stay near true <= 162 bpm
        val peakAWithRedmi = MaxHrEstimator.extractCandidatePeak(
            rawSamples = runDoubleLock.samples,
            conditioned = condA,
            agePriorBpm = agePrior,
            redmiMinuteHr = runDoubleLock.workouts.first().redmiMinuteHr,
            dateIso = "2026-12-16"
        )
        assertTrue(
            "With Redmi cross-check, 184 bpm @ cadence 92 lock MUST be rejected (got ${peakAWithRedmi?.sustained20sBpm})",
            peakAWithRedmi == null || peakAWithRedmi.sustained20sBpm <= 164
        )
        // Even WITHOUT Redmi Watch (WHOOP-only!), sustained 2× cadence lock at 184 bpm @ cadence 92 must NOT pass as real 184 peak!
        val peakAWhoopOnly = MaxHrEstimator.extractCandidatePeak(
            rawSamples = runDoubleLock.samples,
            conditioned = condA,
            agePriorBpm = agePrior,
            redmiMinuteHr = emptyMap(),
            dateIso = "2026-12-16"
        )
        assertTrue(
            "WHOOP-only mode must also reject 184 bpm @ cadence 92 optical cadence lock (true peak=158, got ${peakAWhoopOnly?.sustained20sBpm})",
            peakAWhoopOnly == null || peakAWhoopOnly.sustained20sBpm <= 164
        )

        // Run B: 1× fundamental cadence lock (optical 176 bpm @ stepCadence = 176) while true peak is 154 bpm
        val run1xLock = RealisticTelemetryFixtures.generateWakingDay1Hz(
            blocks = listOf(
                RealisticTelemetryFixtures.WakingBlock.CalmDesk(durationMin = 10),
                RealisticTelemetryFixtures.WakingBlock.OutdoorRun(
                    durationMin = 30,
                    startHrBpm = 115,
                    peakHrBpm = 154,
                    stepCadence = 176,
                    cadenceLockMode = RealisticTelemetryFixtures.CadenceLockMode.ONE_TO_ONE_176_AT_176
                )
            ),
            seed = 1302L
        )
        val condB = SignalConditioner.condition(run1xLock.samples, profile)
        val peakBWithRedmi = MaxHrEstimator.extractCandidatePeak(
            rawSamples = run1xLock.samples,
            conditioned = condB,
            agePriorBpm = agePrior,
            redmiMinuteHr = run1xLock.workouts.first().redmiMinuteHr,
            dateIso = "2026-12-16"
        )
        assertTrue(
            "With Redmi cross-check, 176 bpm @ cadence 176 lock MUST be rejected (got ${peakBWithRedmi?.sustained20sBpm})",
            peakBWithRedmi == null || peakBWithRedmi.sustained20sBpm <= 160
        )
        val peakBWhoopOnly = MaxHrEstimator.extractCandidatePeak(
            rawSamples = run1xLock.samples,
            conditioned = condB,
            agePriorBpm = agePrior,
            redmiMinuteHr = emptyMap(),
            dateIso = "2026-12-16"
        )
        assertTrue(
            "WHOOP-only mode must also reject 176 bpm @ cadence 176 optical cadence lock (true peak=154, got ${peakBWhoopOnly?.sustained20sBpm})",
            peakBWhoopOnly == null || peakBWhoopOnly.sustained20sBpm <= 160
        )

        // Run C: Clean genuine hard outdoor run ramping to 194 bpm with matching Redmi Watch HR -> dual-sensor confirmed!
        val cleanHardRun = RealisticTelemetryFixtures.generateWakingDay1Hz(
            blocks = listOf(
                RealisticTelemetryFixtures.WakingBlock.CalmDesk(durationMin = 10),
                RealisticTelemetryFixtures.WakingBlock.OutdoorRun(
                    durationMin = 30,
                    startHrBpm = 125,
                    peakHrBpm = 194,
                    stepCadence = 178,
                    cadenceLockMode = RealisticTelemetryFixtures.CadenceLockMode.NONE
                )
            ),
            seed = 1303L
        )
        val condC = SignalConditioner.condition(cleanHardRun.samples, profile)
        val peakC = MaxHrEstimator.extractCandidatePeak(
            rawSamples = cleanHardRun.samples,
            conditioned = condC,
            agePriorBpm = agePrior,
            redmiMinuteHr = cleanHardRun.workouts.first().redmiMinuteHr,
            dateIso = "2026-12-16"
        )
        assertNotNull("Clean 194 bpm run must extract candidate peak", peakC)
        assertTrue("Clean hard run peak should be ~190..196, got ${peakC!!.sustained20sBpm}", peakC.sustained20sBpm in 190..196)
        assertTrue("Matching WHOOP + Redmi HR must flag dualSensorConfirmed = true", peakC.dualSensorConfirmed)
    }

    @Test
    fun maxHrEstimator_requiresTwoDayConfirmationOrDualSensorDecaysAfter180dAndProtectsBetaBlockers() {
        val params = AlgorithmParams(ageYears = 30, isFemale = false, maxHrAutoMode = true, maxHrBpm = 190)
        val asOf = LocalDate.of(2026, 12, 24)
        val prior = MaxHrEstimator.agePriorBpm(30, false) // 187

        // 1. Single unconfirmed spike of 205 bpm MUST NOT raise auto Max HR above agePrior
        val singleSpike = listOf(
            MaxHrPeakEvent("2026-12-20", 1_797_700_000L, sustained20sBpm = 205, dualSensorConfirmed = false)
        )
        val estSingle = MaxHrEstimator.resolve(params, singleSpike, asOf)
        assertEquals(prior, estSingle.effectiveMaxHrBpm)
        assertEquals(MaxHrSource.AGE_PRIOR, estSingle.source)

        // 2. Adding a 2nd distinct day at 198 bpm confirms via 2nd-order statistic (198, NOT the unrepeated 205 spike!)
        val twoDays = MaxHrEstimator.mergePeak(
            existing = singleSpike,
            candidate = MaxHrPeakEvent("2026-12-22", 1_797_870_000L, sustained20sBpm = 198, dualSensorConfirmed = false),
            asOfDate = asOf
        )
        val estTwo = MaxHrEstimator.resolve(params, twoDays, asOf)
        assertEquals(198, estTwo.effectiveMaxHrBpm)
        assertEquals(MaxHrSource.MULTI_SESSION_CONFIRMED, estTwo.source)
        assertEquals(2, estTwo.confirmedDaysCount)

        // 3. Single dual-sensor WHOOP+Redmi confirmed event at 201 bpm confirms immediately
        val dualOnly = listOf(
            MaxHrPeakEvent("2026-12-23", 1_797_950_000L, sustained20sBpm = 201, dualSensorConfirmed = true)
        )
        val estDual = MaxHrEstimator.resolve(params, dualOnly, asOf)
        assertEquals(201, estDual.effectiveMaxHrBpm)
        assertEquals(MaxHrSource.DUAL_SENSOR_CONFIRMED, estDual.source)

        // 4. Stale peak decay: 2 confirmed peaks at 203 bpm decay past 90d grace and revert to agePrior past 180d
        val confirmed203 = listOf(
            MaxHrPeakEvent("2026-06-01", 1_780_272_000L, sustained20sBpm = 203, dualSensorConfirmed = false),
            MaxHrPeakEvent("2026-06-05", 1_780_617_600L, sustained20sBpm = 203, dualSensorConfirmed = false)
        )
        val withinGrace = MaxHrEstimator.resolve(params, confirmed203, LocalDate.of(2026, 8, 1)) // ~57d old
        val midDecay = MaxHrEstimator.resolve(params, confirmed203, LocalDate.of(2026, 11, 15)) // ~163d old (73d past grace)
        val expired = MaxHrEstimator.resolve(params, confirmed203, LocalDate.of(2026, 12, 24)) // >180d old
        assertEquals(203, withinGrace.effectiveMaxHrBpm)
        assertTrue(
            "Peak at 163d should gently decay between agePrior ($prior) and 203, got ${midDecay.effectiveMaxHrBpm}",
            midDecay.effectiveMaxHrBpm in (prior + 1)..201
        )
        assertEquals("Peaks >180d old must expire back to agePrior", prior, expired.effectiveMaxHrBpm)
        assertEquals(MaxHrSource.AGE_PRIOR, expired.source)

        // 5. Beta-blocker user manual 130 bpm override MUST be strictly preserved even with maxHrAutoMode = true
        val betaParams = AlgorithmParams(
            ageYears = 52,
            maxHrBpm = 130,
            maxHrAutoMode = true,
            usesBetaBlockers = true
        )
        val estBeta = MaxHrEstimator.resolve(betaParams, dualOnly, asOf)
        assertEquals(130, estBeta.effectiveMaxHrBpm)
        assertEquals(MaxHrSource.BETA_BLOCKER_MANUAL, estBeta.source)
    }

    // ============================================================================================
    // 4. PERSONAL BASELINE + RECOVERY + AUTONOMIC TREND + LOAD BALANCER SCENARIOS
    // ============================================================================================

    @Test
    fun recoveryEngine_coldStartHandlesNoNightDataCalibratingAndReadyCleanly() {
        val cold = RealisticTelemetryFixtures.generateUserHistory(RealisticTelemetryFixtures.UserJourneyKind.COLD_START)
        val days = cold.dailySummaries

        // Day 1: sleep-less unboxing day -> NO_NIGHT_DATA (NEVER fake 67%!)
        val day1 = days[0]
        val recDay1 = RecoveryEngine.computeRecovery(
            hrvMs = day1.hrvRmssdMs,
            rhrBpm = day1.rhrBpm,
            respBpm = day1.respiratoryRateBpm,
            skinTempC = day1.skinTempC,
            baseline = BaselineHistory(),
            params = cold.params,
            sleepTotalMin = day1.sleepTotalMin
        )
        assertEquals(RecoveryStatus.NO_NIGHT_DATA, recDay1.status)
        assertNull(recDay1.scorePctOrNull)
        assertEquals(0, recDay1.scorePct)

        // Sub-120m short nap/sleep even with valid HR/HRV -> NO_NIGHT_DATA
        val recShortSleep = RecoveryEngine.computeRecovery(
            hrvMs = 60.0,
            rhrBpm = 58.0,
            respBpm = 15.0,
            skinTempC = 34.4,
            baseline = BaselineHistory(),
            params = cold.params,
            sleepTotalMin = 95
        )
        assertEquals(RecoveryStatus.NO_NIGHT_DATA, recShortSleep.status)
        assertNull(recShortSleep.scorePctOrNull)

        // Day 8 (6 prior valid nights: days 2..7; Day 1 excluded by buildAutonomicBaseline) -> CALIBRATING
        val day8 = days[7]
        val base8 = PersonalBaselineEngine.buildAutonomicBaseline(
            priorSummaries = days.subList(0, 7),
            asOfDate = LocalDate.parse(day8.dateIso),
            source = MetricSource.WHOOP_1HZ
        )
        assertEquals("Sleep-less Day 1 must be excluded from baseline count", 6, base8.validBaselineNightsCount)
        val recDay8 = RecoveryEngine.computeRecovery(
            hrvMs = day8.hrvRmssdMs,
            rhrBpm = day8.rhrBpm,
            respBpm = day8.respiratoryRateBpm,
            skinTempC = day8.skinTempC,
            baseline = base8.toBaselineHistory(),
            params = cold.params,
            sleepTotalMin = day8.sleepTotalMin,
            sleepNeedMin = day8.sleepNeedMin,
            wasoMin = day8.sleepWasoMin
        )
        assertEquals(RecoveryStatus.CALIBRATING, recDay8.status)
        assertTrue(recDay8.isCalibrating)
        assertNotNull(recDay8.scorePctOrNull)

        // Day 25 (23 prior valid nights >= 14) -> READY
        val day25 = days[24]
        val base25 = PersonalBaselineEngine.buildAutonomicBaseline(
            priorSummaries = days.subList(0, 24),
            asOfDate = LocalDate.parse(day25.dateIso),
            source = MetricSource.WHOOP_1HZ
        )
        assertTrue(base25.validBaselineNightsCount >= 14)
        val recDay25 = RecoveryEngine.computeRecovery(
            hrvMs = day25.hrvRmssdMs,
            rhrBpm = day25.rhrBpm,
            respBpm = day25.respiratoryRateBpm,
            skinTempC = day25.skinTempC,
            baseline = base25.toBaselineHistory(),
            params = cold.params,
            sleepTotalMin = day25.sleepTotalMin,
            sleepNeedMin = day25.sleepNeedMin,
            wasoMin = day25.sleepWasoMin
        )
        assertEquals(RecoveryStatus.READY, recDay25.status)
        assertFalse(recDay25.isCalibrating)
    }

    @Test
    fun personalBaseline_strictlyIsolatesWhoopExportFromLive1HzAndPreventsFakeTrendAcross20DayVacation() {
        // Journey C: 120d WHOOP_EXPORT (HRV ~30 ms) + 10d WHOOP_1HZ (HRV ~58 ms)
        val mixed = RealisticTelemetryFixtures.generateUserHistory(RealisticTelemetryFixtures.UserJourneyKind.MIXED_EXPORT_AND_LIVE)
        val lastLive = mixed.dailySummaries.last()
        val liveBaseline = PersonalBaselineEngine.buildAutonomicBaseline(
            priorSummaries = mixed.dailySummaries.dropLast(1),
            asOfDate = LocalDate.parse(lastLive.dateIso),
            source = MetricSource.WHOOP_1HZ
        )
        assertEquals("Must include ONLY the 9 prior WHOOP_1HZ nights, never WHOOP_EXPORT", 9, liveBaseline.hrv28d.size)
        val medHrv = HrvAndStressEngine.median(liveBaseline.hrv28d.map { it.value })
        assertTrue("Isolated WHOOP_1HZ HRV baseline must sit near ~58 ms (NOT ~30 ms export), got $medHrv", medHrv in 45.0..70.0)

        // Scoring a normal 58 ms live night must yield calibrated ~60..80%, NOT 98% from 30 ms export contamination!
        val recLive = RecoveryEngine.computeRecovery(
            hrvMs = 58.0,
            rhrBpm = 58.0,
            respBpm = 15.0,
            skinTempC = 34.4,
            baseline = liveBaseline.toBaselineHistory(),
            params = mixed.params,
            sleepTotalMin = 470,
            sleepNeedMin = 480,
            wasoMin = 15
        )
        assertEquals(RecoveryStatus.CALIBRATING, recLive.status)
        assertTrue("Normal live night vs live baseline must not inflate to 95%+ (got ${recLive.scorePct}%)", recLive.scorePct in 55..80)

        // Journey E: 21d baseline -> 3d illness prodrome -> 20-day strap-off vacation -> 5d return
        val illnessJourney = RealisticTelemetryFixtures.generateUserHistory(
            RealisticTelemetryFixtures.UserJourneyKind.ILLNESS_PRODROME_AND_VACATION_GAP
        )
        val days = illnessJourney.dailySummaries
        val illnessDay3Idx = 23 // 3rd prodrome day (Temp +0.65C, Resp +1.9, RHR +6.2, HRV -32%)
        val sickDay = days[illnessDay3Idx]
        val preSickBaseline = PersonalBaselineEngine.buildAutonomicBaseline(
            priorSummaries = days.subList(0, 21), // clean 21d pre-illness baseline
            asOfDate = LocalDate.parse(sickDay.dateIso),
            source = MetricSource.WHOOP_1HZ
        )
        val recSick = RecoveryEngine.computeRecovery(
            hrvMs = sickDay.hrvRmssdMs,
            rhrBpm = sickDay.rhrBpm,
            respBpm = sickDay.respiratoryRateBpm,
            skinTempC = sickDay.skinTempC,
            spo2Pct = sickDay.spo2Pct,
            baseline = preSickBaseline.toBaselineHistory(),
            params = illnessJourney.params,
            sleepTotalMin = sickDay.sleepTotalMin,
            sleepNeedMin = sickDay.sleepNeedMin
        )
        assertEquals("ILLNESS_WARNING", recSick.autonomicState)
        assertTrue("Prodromal illness risk must be >= 0.55, got ${recSick.illnessRisk0To1}", recSick.illnessRisk0To1 >= 0.55)
        assertTrue("Illness ceiling must keep Recovery strictly below Green (<= 55%), got ${recSick.scorePct}%", recSick.scorePct <= 55)

        // First return night after the 20-day strap-off vacation gap (index 24)
        val firstReturn = days[24]
        val illnessDates = illnessJourney.journalEntries.filter { it.isIllness }.map { it.dateIso }.toSet()
        val returnBaseline = PersonalBaselineEngine.buildAutonomicBaseline(
            priorSummaries = days.subList(0, 24),
            asOfDate = LocalDate.parse(firstReturn.dateIso),
            source = MetricSource.WHOOP_1HZ,
            illnessDates = illnessDates
        )
        val returnTrend = AutonomicTrendAnalyzer.evaluate(
            hrvMs = firstReturn.hrvRmssdMs,
            rhrBpm = firstReturn.rhrBpm,
            respBpm = firstReturn.respiratoryRateBpm,
            skinTempC = firstReturn.skinTempC,
            spo2Pct = firstReturn.spo2Pct,
            hrvZ = 0.1,
            rhrZ = 0.1,
            respZ = 0.0,
            skinTempZ = 0.0,
            baseline = returnBaseline.toBaselineHistory(),
            params = illnessJourney.params
        )
        assertNull(
            "After a 20-day vacation gap, calendar-windowed 7d rolling HRV MUST be null (never stitch 21d-old nights!)",
            returnTrend.hrv7dRollingMs
        )
        assertNull(
            "After a 20-day vacation gap, prior 7d swcZ MUST be null",
            returnTrend.swcZ
        )
    }

    @Test
    fun personalBaseline_nonCircularSleepNeedIsStrictlyIdempotent() {
        val healthy = RealisticTelemetryFixtures.generateUserHistory(RealisticTelemetryFixtures.UserJourneyKind.HEALTHY_CONSISTENT)
        val needOriginal = PersonalBaselineEngine.learnNonCircularSleepNeedMin(
            history = healthy.dailySummaries,
            params = healthy.params,
            preferredSource = MetricSource.WHOOP_1HZ
        )
        assertNotNull("Healthy 30-day history must learn personal sleep need", needOriginal)
        assertTrue("Learned sleep need should sit near ~460..515m, got $needOriginal", needOriginal!! in 455..520)

        // Perturb recoveryPct & sleepNeedMin dramatically while leaving raw HRV, RHR, sleepTotalMin untouched
        val perturbed = healthy.dailySummaries.map {
            it.copy(recoveryPct = 15, sleepNeedMin = 600, sleepPerformancePct = 40)
        }
        val needAfterPerturb = PersonalBaselineEngine.learnNonCircularSleepNeedMin(
            history = perturbed,
            params = healthy.params,
            preferredSource = MetricSource.WHOOP_1HZ
        )
        assertEquals(
            "Non-circular sleep need MUST be strictly invariant to recoveryPct / sleepNeedMin feedback!",
            needOriginal,
            needAfterPerturb
        )
    }

    @Test
    fun recoveryAndLoad_athleteSaturationProtectedVsOfficeWorkerAndZeroCircadianTripleCounting() {
        val (athlete, office) = RealisticTelemetryFixtures.generateAthleteVsOfficePair()

        // 1. Endurance athlete entering true parasympathetic saturation (ATHLETE, CTL ~14, RHR ~45, HRV ~63, clean temp/resp)
        val athLast = athlete.dailySummaries.last()
        val athBase = PersonalBaselineEngine.buildAutonomicBaseline(
            priorSummaries = athlete.dailySummaries.take(28),
            asOfDate = LocalDate.parse(athLast.dateIso),
            source = MetricSource.WHOOP_1HZ
        )
        val athRec = RecoveryEngine.computeRecovery(
            hrvMs = athLast.hrvRmssdMs,
            rhrBpm = athLast.rhrBpm,
            respBpm = athLast.respiratoryRateBpm,
            skinTempC = athLast.skinTempC,
            spo2Pct = athLast.spo2Pct,
            baseline = athBase.toBaselineHistory(),
            params = athlete.params,
            sleepTotalMin = athLast.sleepTotalMin,
            sleepNeedMin = athLast.sleepNeedMin,
            wasoMin = athLast.sleepWasoMin,
            ctlLoad = athLast.ctlLoad
        )
        assertEquals("PARASYMPATHETIC_SATURATION", athRec.autonomicState)
        assertTrue("Protected athletic saturation should remain ready (>=60%), got ${athRec.scorePct}%", athRec.scorePct >= 60)

        // Same physiological numbers on a beta-blocker patient MUST NOT trigger parasympathetic saturation!
        val athBetaRec = RecoveryEngine.computeRecovery(
            hrvMs = athLast.hrvRmssdMs,
            rhrBpm = athLast.rhrBpm,
            respBpm = athLast.respiratoryRateBpm,
            skinTempC = athLast.skinTempC,
            spo2Pct = athLast.spo2Pct,
            baseline = athBase.toBaselineHistory(),
            params = athlete.params.copy(usesBetaBlockers = true),
            sleepTotalMin = athLast.sleepTotalMin,
            sleepNeedMin = athLast.sleepNeedMin,
            wasoMin = athLast.sleepWasoMin,
            ctlLoad = athLast.ctlLoad
        )
        assertTrue(
            "Beta-blocker users must NEVER be labeled PARASYMPATHETIC_SATURATION",
            athBetaRec.autonomicState != "PARASYMPATHETIC_SATURATION"
        )

        // 2. Office worker with real sympathetic fatigue / illness (EVERY_OTHER_DAY, RHR 68.5, HRV 37.5)
        val offDay2 = office.dailySummaries[29] // 2nd fatigue day (HRV 37.5, RHR 68.5)
        val offBase = PersonalBaselineEngine.buildAutonomicBaseline(
            priorSummaries = office.dailySummaries.take(28),
            asOfDate = LocalDate.parse(offDay2.dateIso),
            source = MetricSource.WHOOP_1HZ
        )
        val offRec = RecoveryEngine.computeRecovery(
            hrvMs = offDay2.hrvRmssdMs,
            rhrBpm = offDay2.rhrBpm,
            respBpm = offDay2.respiratoryRateBpm,
            skinTempC = offDay2.skinTempC,
            spo2Pct = offDay2.spo2Pct,
            baseline = offBase.toBaselineHistory(),
            params = office.params,
            sleepTotalMin = offDay2.sleepTotalMin,
            sleepNeedMin = offDay2.sleepNeedMin,
            wasoMin = offDay2.sleepWasoMin,
            ctlLoad = offDay2.ctlLoad
        )
        assertTrue(
            "Fatigued office worker must be flagged SYMPATHETIC_FATIGUE or ILLNESS_WARNING, got ${offRec.autonomicState}",
            offRec.autonomicState == "SYMPATHETIC_FATIGUE" || offRec.autonomicState == "ILLNESS_WARNING"
        )
        assertTrue(
            "Athlete saturation (${athRec.scorePct}%) must score far higher than fatigued office worker (${offRec.scorePct}%)",
            athRec.scorePct >= offRec.scorePct + 20
        )

        // Even if office worker had a freak ↓HRV + ↓RHR night (58 vs 62 bpm), 5-criteria gate blocks saturation
        val offFreakLowRhr = RecoveryEngine.computeRecovery(
            hrvMs = 38.0,
            rhrBpm = 58.0,
            respBpm = 15.1,
            skinTempC = 34.35,
            baseline = offBase.toBaselineHistory(),
            params = office.params,
            sleepTotalMin = 460,
            sleepNeedMin = 480,
            ctlLoad = 7.5
        )
        assertTrue(
            "Non-athletic office worker with RHR 58 bpm must NEVER trigger PARASYMPATHETIC_SATURATION",
            offFreakLowRhr.autonomicState != "PARASYMPATHETIC_SATURATION"
        )

        // 3. Zero circadian triple-counting: TrainingLoadBalancer cost multiplier ignores circadianPenaltyPct,
        //    and RecoveryEngine applies circadianPenaltyPct strictly ONCE (sleepSufficiencyZ unaffected).
        val costNoCirc = TrainingLoadBalancer.computeCostMultiplier(recoveryScorePct = 58, circadianPenaltyPct = 0, illnessRisk0To1 = 0.0)
        val costWithCirc = TrainingLoadBalancer.computeCostMultiplier(recoveryScorePct = 58, circadianPenaltyPct = 12, illnessRisk0To1 = 0.0)
        assertEquals("Circadian penalty must NOT be re-added inside TrainingLoadBalancer.computeCostMultiplier", costNoCirc, costWithCirc, 1e-9)

        val recAligned = RecoveryEngine.computeRecovery(
            hrvMs = 62.0, rhrBpm = 58.0, respBpm = 15.0, skinTempC = 34.35,
            baseline = offBase.toBaselineHistory(), params = office.params,
            sleepTotalMin = 480, sleepNeedMin = 480, wasoMin = 10, circadianPenaltyPct = 0
        )
        val recShifted = RecoveryEngine.computeRecovery(
            hrvMs = 62.0, rhrBpm = 58.0, respBpm = 15.0, skinTempC = 34.35,
            baseline = offBase.toBaselineHistory(), params = office.params,
            sleepTotalMin = 480, sleepNeedMin = 480, wasoMin = 10, circadianPenaltyPct = 10
        )
        assertEquals("Orthogonal sleepSufficiencyZ must not depend on circadianPenaltyPct", recAligned.sleepSufficiencyZ, recShifted.sleepSufficiencyZ)
        assertEquals("Circadian shift is observational and must not distort core 4-signal Recovery%", recAligned.scorePct, recShifted.scorePct)
        assertEquals("Circadian penalty must remain persisted on RecoveryResult", 10, recShifted.circadianPenaltyPct)
    }

    @Test
    fun bundledRealWhoopExport_endToEndBaselineStagePriorSleepNeedAndRecoveryBias() {
        val params = AlgorithmParams()
        val bundle = RealisticTelemetryFixtures.loadBundledWhoopExport(params)
        val days = bundle.dailySummaries.sortedBy { it.dateIso }

        assertTrue("Bundled WHOOP export must contain >= 100 real nights, got ${days.size}", days.size >= 100)
        assertTrue("Bundled WHOOP export must contain workouts, got ${bundle.workouts.size}", bundle.workouts.isNotEmpty())

        // Personal stage prior from real 141-night archive (Sleep v3 correlated-epoch tempered bounds)
        val stagePrior = PersonalBaselineEngine.computePersonalStagePrior(days)
        assertTrue("deepLogBias must stay bounded in [-0.18, 0.20], got ${stagePrior.deepLogBias}", stagePrior.deepLogBias in -0.18..0.20)
        assertTrue("remLogBias must stay bounded in [-0.18, 0.18], got ${stagePrior.remLogBias}", stagePrior.remLogBias in -0.18..0.18)
        assertTrue("shortNightDeepBoost must stay bounded in [0.0, 0.08], got ${stagePrior.shortNightDeepBoost}", stagePrior.shortNightDeepBoost in 0.0..0.08)

        // Non-circular personal sleep need from real archive
        val learnedNeed = PersonalBaselineEngine.learnNonCircularSleepNeedMin(days, params, preferredSource = MetricSource.WHOOP_EXPORT)
        assertNotNull("Bundled export must yield a non-circular learned sleep need", learnedNeed)
        assertTrue("Learned sleep need on real export should sit in 420..540m, got $learnedNeed", learnedNeed!! in 420..540)

        // Rolling Recovery backtest over all full-sleep nights via PersonalBaselineEngine
        val signedErrors = ArrayList<Double>()
        for (i in 14 until days.size) {
            val d = days[i]
            if (d.sleepTotalMin < 360 || d.hrvRmssdMs <= 1.0 || d.rhrBpm <= 30.0) continue
            val asOf = LocalDate.parse(d.dateIso)
            val baseline = PersonalBaselineEngine.buildAutonomicBaseline(
                priorSummaries = days.subList(0, i),
                asOfDate = asOf,
                source = MetricSource.WHOOP_EXPORT
            )
            val pred = RecoveryEngine.computeRecovery(
                hrvMs = d.hrvRmssdMs,
                rhrBpm = d.rhrBpm,
                respBpm = d.respiratoryRateBpm,
                skinTempC = d.skinTempC,
                spo2Pct = d.spo2Pct,
                baseline = baseline.toBaselineHistory(),
                params = params,
                sleepPerformancePct = d.sleepPerformancePct,
                sleepTotalMin = d.sleepTotalMin,
                ctlLoad = d.ctlLoad
            )
            assertTrue("Score must be finite 1..99", pred.scorePct in 1..99)
            signedErrors.add((pred.scorePct - d.recoveryPct).toDouble())
        }
        assertTrue("Expected >= 70 full-sleep nights in backtest, got ${signedErrors.size}", signedErrors.size >= 70)
        val meanBias = signedErrors.average()
        assertTrue(
            "Mean signed Recovery bias on real 141-night export must sit within ±4.0% (got $meanBias%)",
            abs(meanBias) <= 4.0
        )
    }

    // ============================================================================================
    // 5. DAYTIME STRESS SERIES & NOCTURNAL SPO2 SCENARIOS
    // ============================================================================================

    @Test
    fun daytimeStressSeries_distinguishesCalmDeskStressfulMeetingRunNullGapAndShowerGap() {
        val wakingDay = RealisticTelemetryFixtures.generateWakingDay1Hz(
            sleepRhrBpm = 56.0,
            sleepRmssdMs = 66.0,
            wearSite = WhoopWearSite.RIGHT_WRIST,
            blocks = listOf(
                RealisticTelemetryFixtures.WakingBlock.CalmDesk(durationMin = 60),               // slots 0..3
                RealisticTelemetryFixtures.WakingBlock.StressfulMeeting(durationMin = 45, hrDeltaAboveCalmDesk = 26.0), // slots 4..6
                RealisticTelemetryFixtures.WakingBlock.OutdoorRun(durationMin = 45, peakHrBpm = 184), // slots 7..9
                RealisticTelemetryFixtures.WakingBlock.OffWristShowerGap(durationMin = 30, emitZeroSamples = false), // slots 10..11
                RealisticTelemetryFixtures.WakingBlock.CalmDesk(durationMin = 60)                // slots 12..15
            ),
            seed = 1501L
        )
        val profile = WhoopWearSite.RIGHT_WRIST.profile()
        val conditioned = SignalConditioner.condition(wakingDay.samples, profile)
        val locoMap = conditioned.associate { it.epochSec to it.locomotorConfidence }
        val quietMotionG = (profile.locomotorMotionFloorG * 0.65).toFloat()

        val series = HrvAndStressEngine.computeDaytimeStressSeries(
            wakingSamples = wakingDay.samples,
            anchorEpochSec = wakingDay.startEpochSec,
            nocturnalRhrBpm = 56.0,
            nocturnalHrvMs = 66.0,
            quietMotionG = quietMotionG,
            locomotorByEpoch = locoMap,
            workoutRanges = wakingDay.workouts.map { it.range }
        )
        assertNotNull(series.dayMeanScore)
        val slots = series.bucketsCsv.split(",")
        assertEquals("Must preserve exact 16 clock-aligned 15-min slots across run & shower gaps", 16, slots.size)

        val morningCalm = (0..3).mapNotNull { slots[it].toDoubleOrNull() }
        val meeting = (4..6).mapNotNull { slots[it].toDoubleOrNull() }
        val postShowerCalm = (12..15).mapNotNull { slots[it].toDoubleOrNull() }

        assertEquals("All 4 morning calm slots must be scored", 4, morningCalm.size)
        assertEquals("All 3 stressful meeting slots must be scored", 3, meeting.size)
        assertEquals("All 4 post-shower calm slots must be scored", 4, postShowerCalm.size)

        // Outdoor run (7..9) and off-wrist shower (10..11) MUST be empty slots (never fabricated 3.0 spikes!)
        for (s in 7..11) {
            assertEquals("Workout / shower slot $s must remain empty for exact clock alignment", "", slots[s])
        }

        assertTrue("Morning calm desk mean (${morningCalm.average()}) must be Low (<1.0)", morningCalm.average() < 1.0)
        assertTrue("Stressful meeting mean (${meeting.average()}) must be High (>=2.0)", meeting.average() >= 2.0)
        assertTrue("Post-shower calm desk mean (${postShowerCalm.average()}) must return to Low (<1.0)", postShowerCalm.average() < 1.0)
    }

    @Test
    fun spo2NightAnalyzer_capturesDenseOdi3DipsAndHandlesSparse5MinWithIsolatedArtifactRejection() {
        val params = AlgorithmParams(wearSite = WhoopWearSite.RIGHT_WRIST)

        // Scenario A: Dense 1 Hz SpO2 with 12 clean ODI-3 desaturation dips + saturation & motion artifacts
        val denseNight = RealisticTelemetryFixtures.generateNight1Hz(
            totalDurationMin = 480,
            spo2BasePct = 97.0,
            spo2Mode = RealisticTelemetryFixtures.Spo2Mode.DENSE_1HZ,
            spo2DesatDipCount = 12,
            opticalSaturationBlocks = 4,
            motionBurstCount = 4,
            seed = 1502L
        )
        val denseRes = SleepStageEngine.analyzeNight(
            samples = denseNight.samples,
            baseline = BaselineHistory(),
            params = params,
            zoneId = RealisticTelemetryFixtures.DEFAULT_ZONE
        )
        assertNotNull(denseRes)
        assertNotNull("Dense SpO2 must compute median", denseRes!!.avgSpo2Pct)
        assertTrue("Dense SpO2 median (${denseRes.avgSpo2Pct}) must ignore 79%/84% artifacts and stay near 96..98%", denseRes.avgSpo2Pct!! in 95.5..98.0)
        assertNotNull("Dense SpO2 must compute P10 low", denseRes.spo2LowPct)
        assertTrue("Dense SpO2 coverage must be >= 300 min, got ${denseRes.spo2ValidMin}", denseRes.spo2ValidMin >= 300)
        assertNotNull("Dense contiguous SpO2 must compute ODI-3 desatPerHour", denseRes.spo2DesatPerHour)
        assertTrue("12 desat dips over ~7.5h sleep should report ODI-3 >= 1.0/hr, got ${denseRes.spo2DesatPerHour}", denseRes.spo2DesatPerHour!! >= 1.0)

        // Scenario B: Sparse 5-min duty-cycled SpO2 + isolated -9% single-bucket artifact spike
        val sparseNight = RealisticTelemetryFixtures.generateNight1Hz(
            totalDurationMin = 480,
            spo2BasePct = 96.5,
            spo2Mode = RealisticTelemetryFixtures.Spo2Mode.SPARSE_5MIN,
            injectSparseSpo2Spike = true,
            seed = 1503L
        )
        val sparseRes = SleepStageEngine.analyzeNight(
            samples = sparseNight.samples,
            baseline = BaselineHistory(),
            params = params,
            zoneId = RealisticTelemetryFixtures.DEFAULT_ZONE
        )
        assertNotNull(sparseRes)
        assertNotNull("Sparse 5-min SpO2 must compute median", sparseRes!!.avgSpo2Pct)
        assertTrue("Sparse SpO2 median (${sparseRes.avgSpo2Pct}) should sit near 95.5..97.5%", sparseRes.avgSpo2Pct!! in 95.5..97.5)
        assertNotNull(sparseRes.spo2LowPct)
        assertTrue(
            "Isolated -9% sparse spike must be rejected so P10 (${sparseRes.spo2LowPct}) stays >= 94.5%",
            sparseRes.spo2LowPct!! >= 94.5
        )
        assertNull("Sparse 5-min duty-cycled SpO2 must NOT fabricate ODI-3 desatPerHour", sparseRes.spo2DesatPerHour)
        assertTrue("Sparse SpO2 validMin must be >= 20, got ${sparseRes.spo2ValidMin}", sparseRes.spo2ValidMin >= 20)
    }
}
