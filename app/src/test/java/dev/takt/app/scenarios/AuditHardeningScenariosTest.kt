package dev.takt.app.scenarios

import dev.takt.app.alarm.AlarmNightBaseline
import dev.takt.app.alarm.LiveWakeStage
import dev.takt.app.alarm.WakeWindowClassifier
import dev.takt.app.compute.AlgorithmParams
import dev.takt.app.compute.HealthMonitorEvaluator
import dev.takt.app.compute.OneHzSample
import dev.takt.app.compute.RecoveryAndStrainEngine
import dev.takt.app.compute.sleep.SpO2NightAnalyzer
import dev.takt.app.compute.strain.CalibrationSource
import dev.takt.app.compute.strain.DfaAlpha1Analyzer
import dev.takt.app.compute.strain.MechanicalLoadAnalyzer
import dev.takt.app.compute.strain.PersonalStrainCalibrator
import dev.takt.app.compute.strain.PhysiologicalCycleSegmenter
import dev.takt.app.compute.strain.PostWorkoutHrrAnalyzer
import dev.takt.app.compute.strain.SignalConditioner
import dev.takt.app.compute.strain.StrainCalibration
import dev.takt.app.compute.strain.StrainEngine
import dev.takt.app.compute.strain.TrainingLoadBalancer
import dev.takt.app.compute.strain.WhoopWearSite
import dev.takt.app.compute.strain.WorkoutFusionResolver
import dev.takt.app.data.WhoopExportImporter
import dev.takt.app.data.db.DailySummaryEntity
import dev.takt.app.data.db.DayNoteEntity
import dev.takt.app.data.db.WorkoutEntity
import dev.takt.app.protocol.omron.OmronBpProtocol
import dev.takt.app.protocol.whoop.WhoopCommands
import dev.takt.app.protocol.whoop.WhoopDecoders
import dev.takt.app.protocol.xiaomi.WatchNoteReconciler
import dev.takt.app.protocol.xiaomi.XiaomiScaleS400Decoder
import dev.takt.app.protocol.xiaomi.XiaomiWireProto
import dev.takt.app.protocol.xiaomi.XiaomiWorkoutParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Part 3 practical scenario verification suite covering every critical & medium audit-hardening fix:
 *  1. Idempotent DFA α1 -> `intensityK` calibration (`baseIntensityK` anchor)
 *  2. Duration-aware sRPE drift & non-cardio (`STRENGTH`) filtering
 *  3. `PhysiologicalCycleSegmenter` overnight charging gap closure + long daytime nap deduplication
 *  4. `DfaAlpha1Analyzer` missing-RR packet dropout rejection + isolated ectopic linear interpolation
 *  5. Neutral `NO_NIGHT_DATA` Strain/Load, independent `CTL`/`ATL` `isDayInProgress`, Foster Monotony walker guard
 *  6. `WorkoutFusionResolver` boundary & pause-trimming, `PostWorkoutHrrAnalyzer` active-jog/bridged gates,
 *     `MechanicalLoadAnalyzer` off-wrist zeroing, `RecoveryAndStrainEngine` Week-1 runner & agePrior MaxHR
 *  7. `SpO2NightAnalyzer` ODI-3 positional shift unlatch & mid-night gap reset
 *  8. `HealthMonitorEvaluator` cross-engine SpO2 isolation, `NO_NIGHT_DATA` outlook, `INSUFFICIENT` RHR gating
 *  9. `WakeWindowClassifier` 5 Hz -> 1 Hz IMU collapsing + `WhoopDecoders` off-wrist & full ring `pagesBehind`
 * 10. S400 dual-freq BIA continuity/mass conservation, Omron SFLOAT/padded EEPROM/truncated frame,
 *     Xiaomi splits/swim HR run, `WatchNoteReconciler` two-phase delete & watch edits, `WhoopExportImporter` open cycle
 */
class AuditHardeningScenariosTest {

    // ============================================================================================
    // 1. IDEMPOTENT DFA α1 -> intensityK CALIBRATION
    // ============================================================================================

    @Test
    fun dfaIntensityKRefinement_isStrictlyIdempotentAcross10RepeatedCalls() {
        val initial = StrainCalibration.DEFAULT // intensityK = 3.60, baseIntensityK = null
        val estimate = DfaAlpha1Analyzer.ThresholdEstimate(
            lt1HrBpm = 138,
            lt2HrBpm = 160, // HRR = (160 - 55) / (195 - 55) = 0.75 (0.05 below 0.80 anchor -> steeper k)
            confidence0To1 = 0.85,
            cleanWindowCount = 24
        )

        val first = PersonalStrainCalibrator.refineWithDfaThresholds(
            current = initial,
            estimate = estimate,
            steadyRhrBpm = 55.0,
            maxHrBpm = 195
        )
        assertEquals("Pre-DFA baseIntensityK must lock to initial 3.60", 3.60, first.baseIntensityK!!, 1e-6)
        assertTrue(
            "Call #1 should gently refine intensityK upward (~3.69) within bounded shift, got ${first.intensityK}",
            first.intensityK in 3.65..3.75
        )

        var current = first
        for (iter in 2..10) {
            current = PersonalStrainCalibrator.refineWithDfaThresholds(
                current = current,
                estimate = estimate,
                steadyRhrBpm = 55.0,
                maxHrBpm = 195
            )
            assertEquals("Call #$iter must produce bit-for-bit identical intensityK (no ratchet!)", first.intensityK, current.intensityK, 1e-9)
            assertEquals("baseIntensityK must remain anchored at 3.60 on call #$iter", 3.60, current.baseIntensityK!!, 1e-9)
        }
        assertTrue("intensityK must NEVER ratchet toward MAX_INTENSITY_K (4.30)", current.intensityK < 3.85)

        // Low-confidence estimate (< 0.70) must be a no-op
        val lowConf = PersonalStrainCalibrator.refineWithDfaThresholds(
            current = initial,
            estimate = estimate.copy(confidence0To1 = 0.60),
            steadyRhrBpm = 55.0,
            maxHrBpm = 195
        )
        assertEquals(initial, lowConf)
    }

    // ============================================================================================
    // 2. DURATION-AWARE sRPE DRIFT & NON-CARDIO FILTERING
    // ============================================================================================

    @Test
    fun srpeDrift_isDurationAwareForShortHiitAndLongZone2AndIgnoresStrength() {
        val nowSec = 1_798_000_000L
        fun makeWorkout(dayOffset: Int, sportKind: String, durSec: Int, strain: Double, sRpe: Int): WorkoutEntity {
            val start = nowSec - dayOffset * 86_400L - durSec
            return WorkoutEntity(
                startTimeSec = start,
                endTimeSec = start + durSec,
                dateIso = LocalDate.of(2026, 12, 24).minusDays(dayOffset.toLong()).toString(),
                sportKind = sportKind,
                sportTitleRu = sportKind,
                sourceDevice = "Redmi + WHOOP",
                durationSec = durSec,
                distanceMeters = 0,
                calories = 300,
                avgPaceSecPerKm = null,
                bestPaceSecPerKm = null,
                avgHr = 155,
                maxHr = 180,
                avgCadenceSpm = null,
                avgStrideCm = null,
                strainImpact = strain,
                sRpe = sRpe
            )
        }

        // 1. 7 short 15-min maximal HIIT sessions (sRpe = 9, strain = 11.8): NO false recalibration!
        val shortHiits = (1..7).map { d -> makeWorkout(d, "HIIT", durSec = 15 * 60, strain = 11.8, sRpe = 9) }
        val hiitEval = PersonalStrainCalibrator.evaluateSrpeDrift(shortHiits, StrainCalibration.DEFAULT, nowSec)
        assertEquals(7, hiitEval.sampleCount)
        assertFalse(
            "15-min maximal HIIT (sRpe=9, strain=11.8) must NOT trigger false sRPE drift (delta=${hiitEval.medianDeltaStrain})",
            hiitEval.shouldSuggestRecalibration
        )

        // 2. 7 long 120-min easy Zone 2 runs (sRpe = 4, strain = 14.8): NO false recalibration!
        val longZone2 = (1..7).map { d -> makeWorkout(d, "OUTDOOR_RUN", durSec = 120 * 60, strain = 14.8, sRpe = 4) }
        val z2Eval = PersonalStrainCalibrator.evaluateSrpeDrift(longZone2, StrainCalibration.DEFAULT, nowSec)
        assertEquals(7, z2Eval.sampleCount)
        assertFalse(
            "120-min easy Zone 2 runs (sRpe=4, strain=14.8) must NOT trigger false sRPE drift (delta=${z2Eval.medianDeltaStrain})",
            z2Eval.shouldSuggestRecalibration
        )

        // 3. Pure STRENGTH sessions (high muscular RPE 9, low cardio strain 5.8) MUST be ignored completely!
        val strengthOnly = (1..8).map { d -> makeWorkout(d, "STRENGTH", durSec = 60 * 60, strain = 5.8, sRpe = 9) }
        val strEval = PersonalStrainCalibrator.evaluateSrpeDrift(strengthOnly, StrainCalibration.DEFAULT, nowSec)
        assertEquals("STRENGTH workouts must be excluded from cardio sRPE drift", 0, strEval.sampleCount)
        assertFalse(strEval.shouldSuggestRecalibration)
        assertNull(strEval.proposedCalibration)

        // 4. Genuine large mismatch on 7× 45-min hard cardio runs (sRpe = 8, strain = 10.0) DOES suggest recalibration
        val genuineDrift = (1..7).map { d -> makeWorkout(d, "OUTDOOR_RUN", durSec = 45 * 60, strain = 10.0, sRpe = 8) }
        val driftEval = PersonalStrainCalibrator.evaluateSrpeDrift(genuineDrift, StrainCalibration.DEFAULT, nowSec)
        assertTrue("Consistent large cardio drift must trigger suggestion", driftEval.shouldSuggestRecalibration)
        assertNotNull(driftEval.proposedCalibration)
        assertEquals(CalibrationSource.SRPE_REFINED, driftEval.proposedCalibration!!.source)
    }

    // ============================================================================================
    // 3. PHYSIOLOGICAL CYCLE SEGMENTER: OVERNIGHT CHARGING GAP + LONG DAYTIME NAP
    // ============================================================================================

    @Test
    fun cycleSegmenter_closesOvernightChargingGapAndDeduplicatesLongDaytimeNap() {
        val zone = RealisticTelemetryFixtures.DEFAULT_ZONE
        fun epoch(y: Int, m: Int, d: Int, h: Int, min: Int): Long =
            LocalDateTime.of(y, m, d, h, min).atZone(zone).toEpochSecond()

        fun makeBlock(startSec: Long, endSec: Long, asleep: Boolean, hr: Int): List<OneHzSample> {
            val out = ArrayList<OneHzSample>(((endSec - startSec) / 10L).toInt() + 1)
            // 1 Hz for sleep bouts (so asleepSampleCount reflects true seconds), 1 Hz for waking
            var t = startSec
            while (t < endSec) {
                out.add(
                    OneHzSample(
                        epochSec = t,
                        hrBpm = hr,
                        motionG = if (asleep) 0.01f else 0.05f,
                        coarseAsleep = asleep,
                        coarseSleepState = if (asleep) 2 else 0
                    )
                )
                t += 1L
            }
            return out
        }

        // Scenario A: 6.5h overnight strap-off charging gap (Day 1 23:00 -> Day 2 05:30) before Day 2 morning run
        val d1SleepStart = epoch(2026, 12, 15, 23, 0)
        val d1Wake = epoch(2026, 12, 16, 7, 0)
        val d1ChargingStart = epoch(2026, 12, 16, 23, 0)
        val d2PutBackOn = epoch(2026, 12, 17, 5, 30)
        val d2RunEnd = epoch(2026, 12, 17, 7, 0)

        val chargingStream = ArrayList<OneHzSample>()
        chargingStream.addAll(makeBlock(d1SleepStart, d1Wake, asleep = true, hr = 56))
        // Sparse 60s waking ticks during day 1 (still contiguous within waking window) + final 23:00 sample
        var t = d1Wake
        while (t <= d1ChargingStart) {
            chargingStream.add(OneHzSample(epochSec = t, hrBpm = 72, coarseAsleep = false, coarseSleepState = 0))
            t += 60L
        }
        // Gap of 6.5h (23:00 .. 05:30) -> Day 2 morning run at 165 bpm
        t = d2PutBackOn
        while (t <= d2RunEnd) {
            chargingStream.add(OneHzSample(epochSec = t, hrBpm = 165, coarseAsleep = false, coarseSleepState = 0))
            t += 60L
        }

        val chargingCycles = PhysiologicalCycleSegmenter.segment(chargingStream, zoneId = zone)
        assertEquals("Overnight charging gap without Day 2 sleep should keep 1 cleanly closed Day 1 cycle", 1, chargingCycles.size)
        val c1 = chargingCycles.first()
        assertEquals("2026-12-16", c1.dateIso)
        assertFalse("Day 1 MUST be closed by the 6.5h overnight charging gap (isOpen == false)", c1.isOpen)
        assertTrue(
            "Day 1 wakingEndSec (${c1.wakingEndSec}) must stop at/before 23:00 ($d1ChargingStart) so Day 2 run is excluded!",
            c1.wakingEndSec <= d1ChargingStart
        )

        // Scenario B: Long 3-hour daytime nap (10:30..13:30, >= 12h after Night 1 start 22:00..06:00) + Night 2 (23:00..07:00)
        val n1Start = epoch(2026, 12, 15, 22, 0)
        val n1End = epoch(2026, 12, 16, 6, 0)
        val napStart = epoch(2026, 12, 16, 10, 30) // 12.5h after 22:00!
        val napEnd = epoch(2026, 12, 16, 13, 30)   // 3h asleep >= 2.5h, same wake date 2026-12-16!
        val n2Start = epoch(2026, 12, 16, 23, 0)
        val n2End = epoch(2026, 12, 17, 7, 0)      // wake date 2026-12-17
        val d2End = epoch(2026, 12, 17, 9, 0)

        val napStream = ArrayList<OneHzSample>()
        napStream.addAll(makeBlock(n1Start, n1End, asleep = true, hr = 55))
        t = n1End
        while (t < napStart) {
            napStream.add(OneHzSample(t, 72, coarseAsleep = false))
            t += 60L
        }
        napStream.addAll(makeBlock(napStart, napEnd, asleep = true, hr = 58))
        t = napEnd
        while (t < n2Start) {
            napStream.add(OneHzSample(t, 74, coarseAsleep = false))
            t += 60L
        }
        napStream.addAll(makeBlock(n2Start, n2End, asleep = true, hr = 55))
        t = n2End
        while (t <= d2End) {
            napStream.add(OneHzSample(t, 70, coarseAsleep = false))
            t += 60L
        }

        val napCycles = PhysiologicalCycleSegmenter.segment(napStream, zoneId = zone)
        assertEquals("Long daytime nap on 2026-12-16 must deduplicate -> exactly 2 cycles, never shifting Night 2!", 2, napCycles.size)
        assertEquals("2026-12-16", napCycles[0].dateIso)
        assertEquals("2026-12-17", napCycles[1].dateIso)
        assertTrue("2026-12-16 must retain the 8h main sleep (~28800s), not the 3h nap", napCycles[0].asleepSampleCount >= 28_000)
        assertTrue("2026-12-17 live cycle should remain open", napCycles[1].isOpen)
    }

    // ============================================================================================
    // 4. DFA α1 MISSING-BEAT DROPOUT REJECTION & ECTOPIC INTERPOLATION
    // ============================================================================================

    @Test
    fun dfaAlpha1_rejectsMissingRrDropoutSecondsAndInterpolatesIsolatedEctopics() {
        val t0 = RealisticTelemetryFixtures.DEFAULT_DAY_START_SEC
        val rng = Random(6101L)

        // Generate 150s of clean correlated running RR intervals @ ~155 bpm (meanRr = 387 ms)
        // AR(1) phi = 0.72 produces realistic exercise α1 around ~0.75..1.15
        val rawBeats = ArrayList<Pair<Long, Int>>()
        var tMs = t0 * 1000L + 50L
        val endMs = (t0 + 150L) * 1000L
        var arState = 0.0
        while (tMs < endMs) {
            arState = 0.72 * arState + rng.nextGaussianLocal(0.0, 5.5)
            val rr = (387.0 + arState).roundToInt().coerceIn(330, 450)
            rawBeats.add(tMs to rr)
            tMs += rr.toLong()
        }

        fun packTo1Hz(beats: List<Pair<Long, Int>>, dropOddSeconds: Boolean): List<OneHzSample> {
            val bySec = HashMap<Long, MutableList<Int>>()
            for ((bt, rr) in beats) {
                val sec = bt / 1000L
                bySec.getOrPut(sec) { ArrayList(4) }.add(rr)
            }
            return (0 until 150).map { s ->
                val ep = t0 + s
                val rrs = if (dropOddSeconds && s % 2 == 1) emptyList() else bySec[ep].orEmpty()
                OneHzSample(
                    epochSec = ep,
                    hrBpm = 155,
                    rrMs = rrs,
                    motionG = 0.45f,
                    activityClass = 2,
                    stepCadence = 172
                )
            }
        }

        // Case A: 50% empty rrMs seconds @ 155 bpm (zero bad beats!) -> MUST be strictly rejected!
        val droppedSamples = packTo1Hz(rawBeats, dropOddSeconds = true)
        val droppedWindows = DfaAlpha1Analyzer.extractCleanWindows(droppedSamples)
        assertTrue(
            "50% missing RR packets @ 155 bpm must NEVER pass DFA α1 with fake artifactFraction=0 (got ${droppedWindows.size} windows)",
            droppedWindows.isEmpty()
        )

        // Case B: Clean baseline vs 2 isolated PVC ectopics (< 1% of ~385 beats) -> accepted via linear interpolation!
        val cleanSamples = packTo1Hz(rawBeats, dropOddSeconds = false)
        val ectopicBeats = rawBeats.mapIndexed { idx, (bt, rr) ->
            when (idx) {
                90, 230 -> bt to (rr * 0.74).roundToInt() // -26% isolated PVC
                else -> bt to rr
            }
        }
        val ectopicSamples = packTo1Hz(ectopicBeats, dropOddSeconds = false)

        val cleanWins = DfaAlpha1Analyzer.extractCleanWindows(cleanSamples)
        val ectopicWins = DfaAlpha1Analyzer.extractCleanWindows(ectopicSamples)
        assertTrue("Clean running window must produce >= 1 DFA α1 window", cleanWins.isNotEmpty())
        assertTrue("2 isolated ectopics (<5%) must be accepted via interpolation", ectopicWins.isNotEmpty())
        assertTrue("Artifact fraction must stay < 5%, got ${ectopicWins.first().artifactFraction}", ectopicWins.first().artifactFraction < DfaAlpha1Analyzer.MAX_ARTIFACT_FRACTION)
        assertTrue(
            "Linear interpolation of 2 ectopics must preserve α1 closely (clean=${cleanWins.first().alpha1}, ectopic=${ectopicWins.first().alpha1})",
            abs(ectopicWins.first().alpha1 - cleanWins.first().alpha1) <= 0.15
        )
    }

    // ============================================================================================
    // 5. NEUTRAL NO_NIGHT_DATA STRAIN, INDEPENDENT IN-PROGRESS CTL/ATL, FOSTER MONOTONY WALKER
    // ============================================================================================

    @Test
    fun strainEngine_noNightDataNeutral_independentInProgressCtlAtl_andWalkerMonotonyZero() {
        val params = AlgorithmParams(restingHrFallbackBpm = 56.0, maxHrBpm = 192, maxHrAutoMode = false)
        val t0 = RealisticTelemetryFixtures.DEFAULT_DAY_START_SEC

        fun makeConditionedRun(durationMin: Int, hrBpm: Double): List<SignalConditioner.ConditionedSecond> =
            (0 until durationMin * 60).map { s ->
                SignalConditioner.ConditionedSecond(
                    epochSec = t0 + s,
                    hrBpm = hrBpm,
                    rawMotionG = 0.45,
                    normalizedMotionG = 0.35,
                    locomotorConfidence = 1.0,
                    isAsleep = false,
                    isBridged = false
                )
            }

        // 1. Neutral NO_NIGHT_DATA (recoveryScorePct = null): costMult = 1.0 & normal target (not bed-rest 3.0–5.5!)
        val noNightRun = makeConditionedRun(35, 152.0)
        val resNoNight = StrainEngine.computeDailyStrain1Hz(
            conditionedWaking = noNightRun,
            restingHrBpm = 56.0,
            params = params,
            recoveryScorePct = null,
            prevCtl = 10.0,
            prevAtl = 10.0
        )
        assertEquals(
            "NO_NIGHT_DATA (recoveryScorePct=null) must apply neutral costMult=1.0",
            resNoNight.score0To21,
            resNoNight.effectiveStrainCost!!,
            0.05
        )
        assertTrue(
            "NO_NIGHT_DATA target (${resNoNight.targetMin}..${resNoNight.targetMax}) must be neutral (~10..15), NOT bed-rest 3..5.5",
            resNoNight.targetMin >= 8.0 && resNoNight.targetMax >= 12.0
        )

        // 2a. isDayInProgress = true: light morning jog (scaledLoad ~75..95) with decayedCtl=150, decayedAtl=70
        //     -> ATL must rise above 70 while CTL stays protected at 150!
        val lightJog = makeConditionedRun(24, 145.0) // ~75..95 linear load
        val resLight = StrainEngine.computeDailyStrain1Hz(
            conditionedWaking = lightJog,
            restingHrBpm = 56.0,
            params = params,
            recoveryScorePct = 70, // costMult = 1.0
            isDayInProgress = true,
            prevCtlLoadRaw = 150.0,
            prevAtlLoadRaw = 70.0
        )
        assertTrue("Sanity check: light jog load (${resLight.trimpAboveQuiet}) should lie in (70, 150)", resLight.trimpAboveQuiet in 71.0..149.0)
        assertTrue("Light jog > decayedAtl (70) must raise ATL, got ${resLight.atlTrimpRaw}", resLight.atlTrimpRaw!! > 70.0)
        assertEquals("Light jog < decayedCtl (150) must NOT drag CTL down while day is in progress", 150.0, resLight.ctlTrimpRaw!!, 1e-6)

        // 2b. isDayInProgress = true: hard high-recovery workout (rec=90 -> costMult=0.93):
        //     scaledLoad ~110 (> decayedCtl=100) while effectiveLoad ~102 (<= decayedAtl=105)
        //     -> CTL must update UPWARD while ATL stays protected at 105!
        val hardHighRec = makeConditionedRun(24, 146.0)
        val resHard = StrainEngine.computeDailyStrain1Hz(
            conditionedWaking = hardHighRec,
            restingHrBpm = 56.0,
            params = params,
            recoveryScorePct = 90, // costMult = 0.93
            isDayInProgress = true,
            prevCtlLoadRaw = 100.0,
            prevAtlLoadRaw = 105.0
        )
        assertTrue(
            "Sanity check: scaledLoad (${resHard.trimpAboveQuiet}) > 100 and effectiveLoad (${resHard.trimpAboveQuiet * 0.93}) <= 105",
            resHard.trimpAboveQuiet > 100.0 && resHard.trimpAboveQuiet * 0.93 <= 105.0
        )
        assertTrue("Hard workout exceeding decayedCtl (100) must push CTL upward even when ATL stays protected", resHard.ctlTrimpRaw!! > 100.0)
        assertEquals("EffectiveLoad <= decayedAtl (105) must keep ATL protected at 105", 105.0, resHard.atlTrimpRaw!!, 1e-6)

        // 3. Foster Monotony: 7 identical everyday walking days (Strain 7.0) == 0.0; 7 identical hard days (Strain 13.0) > 2.0
        val walkLoads = List(7) { StrainEngine.strain21ToLinearLoad(7.0) }
        val hardLoads = List(7) { StrainEngine.strain21ToLinearLoad(13.0) }
        assertEquals("Everyday Strain 7.0 walker must yield monotony == 0.0 (not 5.0 overtraining!)", 0.0, TrainingLoadBalancer.computeMonotony7d(walkLoads)!!, 1e-6)
        assertTrue("7 identical hard Strain 13.0 training days must flag monotony > 2.0", TrainingLoadBalancer.computeMonotony7d(hardLoads)!! > 2.0)
    }

    // ============================================================================================
    // 6. WORKOUT FUSION, POST-WORKOUT HRR, MECHANICAL LOAD, RUNNING IMPACT & MAX HR
    // ============================================================================================

    @Test
    fun workoutFusionHrrMechanicalRunningImpactAndAgePriorMaxHr_auditHardening() {
        val params = AlgorithmParams(restingHrFallbackBpm = 56.0, maxHrBpm = 192, maxHrAutoMode = false)
        val base10am = LocalDateTime.of(2026, 12, 20, 10, 0, 0).atZone(ZoneOffset.UTC).toEpochSecond()

        // 6a. Unpaused 3-min interval straddling 4 clock minutes (10:00:40..10:03:39): MUST keep final 40-s 188 bpm sprint!
        val startStraddle = base10am + 40L
        val endStraddle = startStraddle + 179L
        val straddleCond = (0 until 180).map { s ->
            val hr = when {
                s < 20 -> 145.0   // min 10:00 (20s)
                s < 80 -> 155.0   // min 10:01 (60s)
                s < 140 -> 165.0  // min 10:02 (60s)
                else -> 188.0     // min 10:03 (40s sprint finish!)
            }
            SignalConditioner.ConditionedSecond(startStraddle + s, hr, 0.45, 0.35, 1.0, false, false)
        }
        val straddleRes = WorkoutFusionResolver.resolve(
            startSec = startStraddle,
            endSec = endStraddle,
            activeDurationSec = 180,
            existingCalories = 0,
            redmiAvgHr = 166,
            redmiMaxHr = 188,
            redmiMinuteHr = emptyMap(),
            conditionedWhoop = straddleCond,
            steadyRhrBpm = 56.0,
            effectiveMaxHrBpm = 192,
            params = params
        )
        assertEquals("Final 40-s 188 bpm sprint finish must be preserved", 188, straddleRes.maxHr)
        assertTrue("Unpaused 4-clock-minute straddle must NOT drop finish sprint (expected avgHr >= 163, got ${straddleRes.avgHr})", straddleRes.avgHr!! >= 163)

        // 6b. Paused workout: 30m running @ 165 bpm (loco=1.0) + 10m standing pause @ 115 bpm (loco=0.0)
        val pauseStart = base10am + 3600L
        val pauseEnd = pauseStart + 40 * 60L - 1L
        val pausedCond = (0 until 40 * 60).map { s ->
            val min = s / 60
            val inPause = min in 15..24
            SignalConditioner.ConditionedSecond(
                epochSec = pauseStart + s,
                hrBpm = if (inPause) 115.0 else 165.0,
                rawMotionG = if (inPause) 0.01 else 0.48,
                normalizedMotionG = if (inPause) 0.01 else 0.35,
                locomotorConfidence = if (inPause) 0.0 else 1.0,
                isAsleep = false,
                isBridged = false
            )
        }
        val pausedRes = WorkoutFusionResolver.resolve(
            startSec = pauseStart,
            endSec = pauseEnd,
            activeDurationSec = 30 * 60,
            existingCalories = 0,
            redmiAvgHr = 165,
            redmiMaxHr = 170,
            redmiMinuteHr = emptyMap(),
            conditionedWhoop = pausedCond,
            steadyRhrBpm = 56.0,
            effectiveMaxHrBpm = 192,
            params = params
        )
        assertTrue("Standing 115 bpm pause minutes (loco=0) must be dropped so avgHr stays >= 160 (got ${pausedRes.avgHr})", pausedRes.avgHr!! >= 160)

        // 6c. PostWorkoutHrrAnalyzer: reject active cooldown jog AND bridged saturation seconds
        val wEnd = base10am + 7200L
        val jogPost = (-20..135).map { dt ->
            SignalConditioner.ConditionedSecond(
                epochSec = wEnd + dt,
                hrBpm = if (dt <= 0) 175.0 else 175.0 - (dt.coerceAtMost(120) * 0.11), // 175 -> 162 slow jog drop
                rawMotionG = 0.70,
                normalizedMotionG = 0.55,
                locomotorConfidence = 1.0,
                isAsleep = false,
                isBridged = false
            )
        }
        assertNull("Active cooldown jog (loco=1.0, motion=0.7g) must be rejected (null)", PostWorkoutHrrAnalyzer.analyze(wEnd, jogPost, 56.0))

        val bridgedPost = (-20..135).map { dt ->
            SignalConditioner.ConditionedSecond(
                epochSec = wEnd + dt,
                hrBpm = if (dt <= 0) 175.0 else 140.0,
                rawMotionG = 0.01,
                normalizedMotionG = 0.01,
                locomotorConfidence = 0.0,
                isAsleep = false,
                isBridged = dt > 0 // bridged saturation dropout during recovery
            )
        }
        assertNull("Bridged saturation seconds must be excluded from PostWorkoutHrrAnalyzer", PostWorkoutHrrAnalyzer.analyze(wEnd, bridgedPost, 56.0))

        val cleanRestPost = (-20..135).map { dt ->
            val hr = when {
                dt <= 0 -> 175.0
                dt <= 60 -> 175.0 - (34.0 * dt / 60.0)
                else -> 141.0 - (18.0 * (dt - 60).coerceAtMost(60) / 60.0)
            }
            SignalConditioner.ConditionedSecond(wEnd + dt, hr, 0.015, 0.01, 0.0, false, false)
        }
        val cleanHrr = PostWorkoutHrrAnalyzer.analyze(wEnd, cleanRestPost, 56.0)
        assertNotNull(cleanHrr)
        assertEquals(34, cleanHrr!!.hrr60Bpm)
        assertEquals(52, cleanHrr.hrr120Bpm)

        // 6d. MechanicalLoadAnalyzer: off-wrist backpack/car motion (hr=0, opticalSaturated=false, motion=0.40g) == 0
        val backpackMotion = (0 until 1200).map { s ->
            OneHzSample(
                epochSec = base10am + s,
                hrBpm = 0,
                motionG = if (s % 2 == 0) 0.40f else 0.15f,
                opticalSaturated = false,
                activityClass = 2,
                stepCadence = 165
            )
        }
        val profile = WhoopWearSite.RIGHT_WRIST.profile()
        assertEquals("Off-wrist backpack motion must produce 0 workout mechanical load", 0, MechanicalLoadAnalyzer.computeWorkoutMechanicalLoad(backpackMotion, profile))
        assertEquals("Off-wrist backpack motion must produce 0 daily mechanical load", 0, MechanicalLoadAnalyzer.computeDailyMechanicalLoad(backpackMotion, profile))

        // 6e. RecoveryAndStrainEngine.computeRunningImpactSummary: Week 1 new runner & 15-min maximal time trial
        val asOf = LocalDate.of(2026, 12, 24)
        val week1Runs = listOf(4, 2, 0).map { offset ->
            val d = asOf.minusDays(offset.toLong())
            val st = d.atTime(8, 0).toEpochSecond(ZoneOffset.UTC)
            WorkoutEntity(
                startTimeSec = st, endTimeSec = st + 1500, dateIso = d.toString(),
                sportKind = "OUTDOOR_RUN", sportTitleRu = "Бег", sourceDevice = "Redmi + WHOOP",
                durationSec = 1500, distanceMeters = 4000, calories = 300,
                avgPaceSecPerKm = 375, bestPaceSecPerKm = 350, avgHr = 152, maxHr = 168,
                avgCadenceSpm = 172, avgStrideCm = 105, strainImpact = 10.5
            )
        }
        val week1Summary = RecoveryAndStrainEngine.computeRunningImpactSummary(week1Runs, asOf.toString())
        assertEquals(12.0, week1Summary.km7d, 0.05)
        assertNull("Week 1 runner with 0 prior weeks must have kmAcwr == null (no bogus +300% warning!)", week1Summary.kmAcwr)
        assertNull("Week 1 runner must have no spurious warning", week1Summary.warningRu)

        val timeTrial15m = listOf(
            WorkoutEntity(
                startTimeSec = asOf.atTime(9, 0).toEpochSecond(ZoneOffset.UTC),
                endTimeSec = asOf.atTime(9, 15).toEpochSecond(ZoneOffset.UTC),
                dateIso = asOf.toString(),
                sportKind = "OUTDOOR_RUN", sportTitleRu = "Бег", sourceDevice = "Redmi + WHOOP",
                durationSec = 900, distanceMeters = 3500, calories = 220,
                avgPaceSecPerKm = 257, bestPaceSecPerKm = 245, avgHr = 182, maxHr = 190,
                avgCadenceSpm = 184, avgStrideCm = 128, strainImpact = 9.5, sRpe = 9
            )
        )
        val ttSummary = RecoveryAndStrainEngine.computeRunningImpactSummary(timeTrial15m, asOf.toString())
        assertNull("15-min maximal time trial (sRpe=9, strain=9.5) must NOT trigger highRpeMismatch", ttSummary.warningRu)

        // 6f. RecoveryAndStrainEngine.effectiveMaxHrBpm: 55yo with stale default 193 returns Tanaka 170!
        val age55Params = AlgorithmParams(ageYears = 55, isFemale = false, maxHrAutoMode = true, maxHrBpm = 193)
        assertEquals(
            "55yo in auto mode with no confirmed peaks must resolve to Tanaka 170 bpm (NOT stale default 193!)",
            170,
            RecoveryAndStrainEngine.effectiveMaxHrBpm(age55Params, recentPeaks = emptyList())
        )
    }

    // ============================================================================================
    // 7. SpO2 ODI-3 POSITIONAL SHIFT UNLATCH & MID-NIGHT GAP RESET
    // ============================================================================================

    @Test
    fun spo2NightAnalyzer_unlatchesPositionalShiftAndResetsBaselineAcrossAwakeningGap() {
        val t0 = RealisticTelemetryFixtures.DEFAULT_NIGHT_START_SEC

        // Scenario A: 4h night starting at 99%, shifting down to 96% plateau at min 20,
        // with 6 genuine 60-second transient dips (96% -> 91% -> 96%) during hours 2..4
        val totalSecA = 240 * 60
        val dipCentersMin = listOf(60, 88, 116, 144, 172, 200)
        val samplesA = ArrayList<OneHzSample>(totalSecA)
        for (s in 0 until totalSecA) {
            val min = s / 60
            val inDip = dipCentersMin.any { c -> s in (c * 60)..(c * 60 + 59) }
            val spo2 = when {
                min < 20 -> 99
                inDip -> 91
                else -> 96
            }
            samplesA.add(OneHzSample(t0 + s, hrBpm = 56, motionG = 0.008f, spo2Pct = spo2, coarseAsleep = true))
        }
        val allBucketsA = (0 until totalSecA / 30).toSet()
        val resA = SpO2NightAnalyzer.analyze(samplesA, allBucketsA, t0, motionQuietG = 0.058)
        assertNotNull(resA.desatPerHour)
        assertTrue(
            "Positional 99%->96% shift must unlatch after 3 min so all 6 genuine 96%->91% dips are detected (>= 1.4/hr, got ${resA.desatPerHour})",
            resA.desatPerHour!! >= 1.4
        )

        // Scenario B: Mid-night 1-hour awakening gap between 99% (min 0..40) and steady 95% (min 100..160)
        val totalSecB = 160 * 60
        val samplesB = ArrayList<OneHzSample>(totalSecB)
        val asleepBucketsB = HashSet<Int>()
        for (s in 0 until totalSecB) {
            val min = s / 60
            val asleep = min < 40 || min >= 100
            if (asleep) asleepBucketsB.add(s / 30)
            val spo2 = when {
                min < 40 -> 99
                min >= 100 -> 95
                else -> null
            }
            samplesB.add(
                OneHzSample(
                    epochSec = t0 + s,
                    hrBpm = if (asleep) 56 else 74,
                    motionG = if (asleep) 0.008f else 0.14f,
                    spo2Pct = spo2,
                    coarseAsleep = asleep
                )
            )
        }
        val resB = SpO2NightAnalyzer.analyze(samplesB, asleepBucketsB, t0, motionQuietG = 0.058)
        assertNotNull(resB.desatPerHour)
        assertEquals(
            "1-hour awakening gap must reset ODI baseline so steady post-wake 95% triggers 0.0 events/hr",
            0.0,
            resB.desatPerHour!!,
            1e-6
        )
    }

    // ============================================================================================
    // 8. HEALTH MONITOR EVALUATOR: CLEAN BASELINES, NO_NIGHT_DATA & INSUFFICIENT RHR
    // ============================================================================================

    @Test
    fun healthMonitorEvaluator_isolatesSpo2Engine_handlesNoNightData_andGatesInsufficientRhr() {
        val baseDate = LocalDate.of(2026, 12, 24)
        val healthy = RealisticTelemetryFixtures.generateUserHistory(
            RealisticTelemetryFixtures.UserJourneyKind.HEALTHY_CONSISTENT,
            endDate = baseDate.minusDays(1)
        ).dailySummaries

        // 8a. Mixed WHOOP_EXPORT (SpO2 98.0%) + 3 WHOOP_1HZ nights (SpO2 95.5%): today's WHOOP_1HZ 95.3% MUST be IN_RANGE!
        val exportHighSpo2 = healthy.take(20).map { it.copy(sourceKind = "WHOOP_EXPORT", spo2Pct = 98.0) }
        val liveRecent3 = healthy.takeLast(3).map { it.copy(sourceKind = "WHOOP_1HZ", spo2Pct = 95.5) }
        val todayLive = healthy.last().copy(
            dateIso = baseDate.toString(),
            sourceKind = "WHOOP_1HZ",
            spo2Pct = 95.3,
            recoveryStatus = "READY",
            hrvQuality = "HIGH",
            rhrQuality = "HIGH"
        )
        val repSpo2 = HealthMonitorEvaluator.evaluate(todayLive, exportHighSpo2 + liveRecent3)
        val spo2Vital = repSpo2.vitals.first { it.key == "spo2" }
        assertEquals(
            "WHOOP_EXPORT 98% SpO2 must NEVER contaminate WHOOP_1HZ 95.3% into BELOW_RANGE",
            HealthMonitorEvaluator.VitalStatus.IN_RANGE,
            spo2Vital.status
        )

        // 8b. NO_NIGHT_DATA day (hrv=0, rhr=0, recoveryPct=0, recoveryStatus="NO_NIGHT_DATA"):
        //     NO "-100%" / "-55" deltas, NO "Низкое восстановление (0%)"!
        val noNightDay = todayLive.copy(
            recoveryPct = 0,
            recoveryStatus = "NO_NIGHT_DATA",
            hrvRmssdMs = 0.0,
            rhrBpm = 0.0,
            respiratoryRateBpm = null,
            skinTempDeltaC = null,
            spo2Pct = null,
            sleepTotalMin = 0,
            hrvQuality = "INSUFFICIENT",
            rhrQuality = "INSUFFICIENT"
        )
        val repNoNight = HealthMonitorEvaluator.evaluate(noNightDay, healthy)
        val hrvNoNight = repNoNight.vitals.first { it.key == "hrv" }
        val rhrNoNight = repNoNight.vitals.first { it.key == "rhr" }
        assertEquals(HealthMonitorEvaluator.VitalStatus.NO_DATA, hrvNoNight.status)
        assertNull("NO_NIGHT_DATA HRV must have deltaText == null (not '-100%')", hrvNoNight.deltaText)
        assertEquals(HealthMonitorEvaluator.VitalStatus.NO_DATA, rhrNoNight.status)
        assertNull("NO_NIGHT_DATA RHR must have deltaText == null (not '-55')", rhrNoNight.deltaText)
        assertEquals(0, repNoNight.measuredCount)
        assertTrue(
            "NO_NIGHT_DATA outlook must honestly say 'Нет данных ночного сна', got '${repNoNight.dailyOutlookRu}'",
            repNoNight.dailyOutlookRu.contains("Нет данных ночного сна")
        )
        assertFalse(repNoNight.dailyOutlookRu.contains("Низкое восстановление"))

        // 8c. INSUFFICIENT quality RHR (rhrBpm = 59.0, rhrQuality = "INSUFFICIENT") -> NO_DATA, not IN_RANGE!
        val insRhrDay = todayLive.copy(rhrBpm = 59.0, rhrQuality = "INSUFFICIENT")
        val repInsRhr = HealthMonitorEvaluator.evaluate(insRhrDay, healthy)
        val rhrVital = repInsRhr.vitals.first { it.key == "rhr" }
        assertEquals(HealthMonitorEvaluator.VitalStatus.NO_DATA, rhrVital.status)
        assertEquals("—", rhrVital.valueText)
        assertNull(rhrVital.deltaText)
    }

    // ============================================================================================
    // 9. WAKE WINDOW CLASSIFIER 5 HZ IMU COLLAPSING + WHOOP DECODERS OFF-WRIST & FULL RING
    // ============================================================================================

    @Test
    fun wakeWindowClassifierImuCollapsing_andWhoopDecodersOffWristAndFullRing() {
        val t0 = RealisticTelemetryFixtures.DEFAULT_DAY_START_SEC
        val baseline = AlarmNightBaseline(quietHrBpm = 56.0, quietHrvMs = 62.0, source = "TONIGHT_DB")
        val classifier = WakeWindowClassifier(baseline, WhoopWearSite.RIGHT_WRIST.profile())

        // Prime 15 quiet seconds with elevated HR (+12) so HR condition is ready, motion is still quiet
        for (s in 0 until 15) {
            classifier.onImuSample(t0 + s, 0.01f)
            val d = classifier.onHrSample(t0 + s, hrBpm = 68, rrMs = listOf(882), wearing = true)
            assertFalse(d.shouldTrigger)
        }

        // Now send 5 IMU packets/sec for ONLY 3 seconds (15 total packets at motionG=0.40f!) -> MUST NOT trigger!
        for (s in 15 until 18) {
            repeat(5) { classifier.onImuSample(t0 + s, 0.40f) }
            val d = classifier.onHrSample(t0 + s, hrBpm = 68, rrMs = listOf(882), wearing = true)
            assertFalse(
                "3 seconds of 5 Hz IMU (15 packets collapsed to 3 distinct seconds) must NOT false-trigger Instant Awake Safety!",
                d.shouldTrigger
            )
        }

        // Continue for 12 more distinct seconds (total 15 distinct seconds of strong movement + HR >= +10) -> MUST trigger!
        var triggeredAt: Int? = null
        for (s in 18 until 32) {
            repeat(5) { classifier.onImuSample(t0 + s, 0.40f) }
            val d = classifier.onHrSample(t0 + s, hrBpm = 68, rrMs = listOf(882), wearing = true)
            if (d.shouldTrigger && triggeredAt == null) {
                triggeredAt = s
                assertEquals(LiveWakeStage.AWAKE, d.stage)
            }
        }
        assertEquals("Instant Awake Safety must fire right on the 15th distinct active second (s=29)", 29, triggeredAt)

        // WhoopDecoders.parseRealtimeHr preserves explicit off-wrist hr=0, wearing=false
        val rtOffWrist = ByteArray(19)
        rtOffWrist[0] = WhoopCommands.PKT_REALTIME_DATA.toByte()
        ByteBuffer.wrap(rtOffWrist).order(ByteOrder.LITTLE_ENDIAN).putInt(2, 1_798_000_000)
        rtOffWrist[8] = 0 // hr = 0
        rtOffWrist[18] = 0 // wearing = false
        val parsedRt = WhoopDecoders.parseRealtimeHr(rtOffWrist)
        assertNotNull("Explicit off-wrist packet (hr=0, wearing=false) must NOT be discarded as null", parsedRt)
        assertEquals(0, parsedRt!!.hrBpm)
        assertEquals(false, parsedRt.wearing)
        assertTrue(parsedRt.rrMs.isEmpty())

        // WhoopDecoders.DataRangeInfo.pagesBehind: full wrapped ring returns totalPages (NOT 0!)
        val fullRing = WhoopDecoders.DataRangeInfo(
            writtenPage = 128L,
            trimPage = 128L,
            wrapCount = 4L,
            totalPages = 512L,
            usedRecords = 180_000L,
            freeRecords = 0L,
            oldestEpochSec = 1_797_000_000L,
            trimEpochSec = 1_797_000_000L,
            newestEpochSec = 1_798_000_000L
        )
        assertEquals(512L, fullRing.pagesBehind)

        val emptyCaughtUp = fullRing.copy(usedRecords = 0L, freeRecords = 180_000L)
        assertEquals(0L, emptyCaughtUp.pagesBehind)
    }

    // ============================================================================================
    // 10. S400 BIA, OMRON SFLOAT/EEPROM/FRAME, XIAOMI SPLITS/SWIM, RECONCILER, WHOOP IMPORTER
    // ============================================================================================

    @Test
    fun xiaomiScaleS400_dualFreqContinuityAndMassConservationAndZeroWeightSafe() {
        // 1. Pkt1 (Z50=480), Pkt2 (Z250=410), and Pkt1+2 (480, 410) stay within <= 0.5% body fat!
        val pkt1 = XiaomiScaleS400Decoder.computeBodyComposition(82.0, 180, 30, false, 480.0, null)
        val pkt2 = XiaomiScaleS400Decoder.computeBodyComposition(82.0, 180, 30, false, null, 410.0)
        val both = XiaomiScaleS400Decoder.computeBodyComposition(82.0, 180, 30, false, 480.0, 410.0)
        val fats = listOf(pkt1.bodyFatPct!!, pkt2.bodyFatPct!!, both.bodyFatPct!!)
        val spread = fats.max() - fats.min()
        assertTrue(
            "Pkt1 (${pkt1.bodyFatPct}%), Pkt2 (${pkt2.bodyFatPct}%), and Pkt1+2 (${both.bodyFatPct}%) must stay within <= 0.5% (spread=$spread%)",
            spread <= 0.5
        )

        // 2. Mass conservation (muscle + bone == LBM) for lean tall athlete (195 cm, 72 kg)
        val leanAthlete = XiaomiScaleS400Decoder.computeBodyComposition(72.0, 195, 25, false, 440.0, 380.0)
        assertEquals(
            "Lean athlete mass conservation muscle + bone == LBM",
            leanAthlete.leanBodyMassKg!!,
            leanAthlete.muscleMassKg!! + leanAthlete.boneMassKg!!,
            0.15
        )

        // 3. Mass conservation for low weight (7 kg child/pet) without clamping crash
        val lowWeight = XiaomiScaleS400Decoder.computeBodyComposition(7.0, 115, 4, false, 520.0, 450.0)
        assertEquals(
            "Low-weight mass conservation muscle + bone == LBM",
            lowWeight.leanBodyMassKg!!,
            lowWeight.muscleMassKg!! + lowWeight.boneMassKg!!,
            0.15
        )

        // 4. Zero weight must not throw
        val zero = XiaomiScaleS400Decoder.computeBodyComposition(0.0, 180, 30, false, 480.0, 410.0)
        assertEquals(0.0, zero.bmi, 1e-6)
        assertNull(zero.bodyFatPct)
    }

    @Test
    fun omronBpProtocol_sfloat16ValidAndSentinels_paddedCrisisEeprom_andTruncatedFrame() {
        // 1. Valid high-precision kPa / mmHg SFLOAT16 values must decode (NOT return null!)
        val kpaBytes = byteArrayOf(0xFE.toByte(), 0xE7.toByte()) // 0xE7FE: mantissa=2046, exp=-2 -> 20.46 kPa (~153.5 mmHg)
        val kpa = OmronBpProtocol.decodeSfloat16(kpaBytes, 0)
        assertNotNull("0xE7FE (20.46 kPa) is valid SFLOAT and must NOT be confused with 0x07FE (+INF)", kpa)
        assertEquals(20.46, kpa!!, 1e-6)
        assertEquals(153, (kpa * 7.5006168).roundToInt())

        val highMmHgBytes = byteArrayOf(0xFF.toByte(), 0xF7.toByte()) // 0xF7FF: mantissa=2047, exp=-1 -> 204.7 mmHg
        val highMmHg = OmronBpProtocol.decodeSfloat16(highMmHgBytes, 0)
        assertNotNull("0xF7FF (204.7 mmHg) is valid SFLOAT and must NOT be confused with 0x07FF (NaN)", highMmHg)
        assertEquals(204.7, highMmHg!!, 1e-6)

        // True IEEE 11073 sentinels (exponent nibble == 0) MUST return null
        assertNull(OmronBpProtocol.decodeSfloat16(byteArrayOf(0xFF.toByte(), 0x07), 0)) // 0x07FF NaN
        assertNull(OmronBpProtocol.decodeSfloat16(byteArrayOf(0x01, 0x08), 0))          // 0x0801 RFU
        assertNull(OmronBpProtocol.decodeSfloat16(byteArrayOf(0xFE.toByte(), 0x07), 0)) // 0x07FE +INF
        assertNull(OmronBpProtocol.decodeSfloat16(byteArrayOf(0x00, 0x08), 0))          // 0x0800 NRes

        // 2. Padded 20-byte EEPROM buffer with genuine hypertensive crisis sys = 265 mmHg
        val raw16 = packOmronEeprom16(sys = 265, dia = 142, bpm = 96, year = 2026, month = 12, day = 24, hour = 9, minute = 15, second = 30)
        val padded20 = raw16 + byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte())
        val crisisRec = OmronBpProtocol.parseEepromRecord16(padded20, userSlot = 1, zoneId = ZoneOffset.UTC)
        assertNotNull("20-byte padded buffer with sys=265 mmHg crisis must decode cleanly", crisisRec)
        assertEquals(265, crisisRec!!.sysMmHg)
        assertEquals(142, crisisRec.diaMmHg)
        assertEquals(96, crisisRec.pulseBpm)

        // 3. Truncated RX frame (declaredLen=24 > actual size=12) MUST be rejected!
        val truncated = ByteArray(12).apply { this[0] = 24 }
        assertNull("Truncated Omron RX frame (declaredLen > size) must return null", OmronBpProtocol.parseOmronRxFrame(truncated))
    }

    @Test
    fun xiaomiWorkoutParser_kmSplitsAvoidDoubleTriggerAndPoolSwimIgnoresTrailingMetadata() {
        val t0 = 1_798_000_000L

        // 1a. Both distanceDm (+1% fast: 34 dm/s -> 1020m in 300s) AND kmReached at s=299, 599:
        //     must produce EXACTLY 2 ~5:00/km splits, NEVER phantom 0:30/km micro-splits!
        val detailsBoth = (0 until 600).map { s ->
            XiaomiWorkoutParser.DetailSecond(
                timestampSec = t0 + s,
                hr = 158,
                steps = 3,
                distanceDm = 34, // 3.4 m/s -> hits 10,000 dm at s=294 BEFORE kmReached at s=299
                cadence = 176,
                paceSecPerKm = 300,
                kmReached = (s == 299 || s == 599)
            )
        }
        val (_, splitsBoth) = XiaomiWorkoutParser.mergeTrackAndComputeSplits(emptyList(), detailsBoth)
        assertEquals("Authoritative GPS kmReached must yield exactly 2 splits (no phantom micro-splits!)", 2, splitsBoth.size)
        for (sp in splitsBoth) {
            assertTrue("Split pace (${sp.paceSecPerKm} s/km) must be realistic ~5:00/km (270..330)", sp.paceSecPerKm in 270..330)
        }

        // 1b. kmReached present WITHOUT pedometer distanceDm (distanceDm = 0): must yield 300 s/km (5:00/km), NOT 50:00/km!
        val detailsNoDist = (0 until 600).map { s ->
            XiaomiWorkoutParser.DetailSecond(
                timestampSec = t0 + s, hr = 156, steps = 3, distanceDm = 0,
                cadence = 174, paceSecPerKm = 300, kmReached = (s == 299 || s == 599)
            )
        }
        val (_, splitsNoDist) = XiaomiWorkoutParser.mergeTrackAndComputeSplits(emptyList(), detailsNoDist)
        assertEquals(2, splitsNoDist.size)
        assertEquals(1000, splitsNoDist[0].distanceMeters)
        assertEquals("Missing distanceDm with kmReached must compute 300 s/km (5:00/km), not 3000 s/km!", 300, splitsNoDist[0].paceSecPerKm)

        // 2. parsePoolSwimLaps ignores trailing non-HR metadata bytes (e.g. 200, 195, 210) after valid HR run (142 bpm)
        val startTs = 1_798_000_000L
        val payload = ByteArrayOutputStream()
        // 7B ActivityFileId: ts(4), tz(1), ver=3(1), flags=(1<<7)|(0x09<<2)|0=0xA4(1)
        val idBuf = ByteBuffer.allocate(7).order(ByteOrder.LITTLE_ENDIAN)
        idBuf.putInt(startTs.toInt())
        idBuf.put(12)
        idBuf.put(3)
        idBuf.put(0xA4.toByte())
        payload.write(idBuf.array())
        // Bytes 7..14 (8B header padding)
        payload.write(ByteArray(8))
        // Bytes 15..18 (firstLapStartTs)
        payload.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(startTs.toInt()).array())
        // Byte 19 padding
        payload.write(0)
        // Offset 20: Lap 1 block
        payload.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt((startTs + 32L).toInt()).array()) // lapEnd
        payload.write(1)  // styleCode = 1 ("Кроль")
        payload.write(0)
        payload.write(0)
        payload.write(18) // strokes
        // 15 contiguous valid HR bytes @ 142 bpm
        repeat(15) { payload.write(142) }
        // Separator byte outside 60..220 ending the HR run
        payload.write(0)
        // Trailing non-HR metadata bytes inside 60..220 (must be IGNORED!)
        payload.write(byteArrayOf(205.toByte(), 210.toByte(), 215.toByte(), 0))

        val body = payload.toByteArray()
        val crc = CRC32().apply { update(body) }.value
        val fullFile = body + ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(crc.toInt()).array()

        val laps = XiaomiWorkoutParser.parsePoolSwimLaps(fullFile)
        assertEquals(1, laps.size)
        assertEquals("Кроль", laps[0].styleRu)
        assertEquals(32, laps[0].durationSec)
        assertEquals(18, laps[0].strokes)
        assertEquals("Pool swim avgHr must average ONLY first contiguous HR run (142), ignoring trailing 205/210/215 metadata!", 142, laps[0].avgHr)
    }

    @Test
    fun watchNoteReconciler_twoPhaseCompletedDeleteAndWatchSideEditSync() {
        val today = "2026-12-26"

        // 1. Completed note whose watchReminderId (42) is STILL on the watch:
        //    must emit watchDeleteIds=[42], keep watchReminderId (NOT clear in toUpdate), and NOT resurrect!
        val completedNote = DayNoteEntity(
            id = 10L, dateIso = today, hour = 9, minute = 0,
            text = "Принять витамин D", completed = true, watchReminderId = 42, dirtyForWatch = false
        )
        val stillOnWatch = listOf(XiaomiWireProto.WatchReminder(42, 2026, 12, 26, 9, 0, "Принять витамин D"))
        val phase1 = WatchNoteReconciler.reconcile(listOf(completedNote), stillOnWatch, emptySet(), today)
        assertEquals(listOf(42), phase1.watchDeleteIds)
        assertTrue("Must keep watchReminderId=42 until watch confirms deletion (two-phase)", phase1.toUpdate.isEmpty())
        assertTrue("Must NOT resurrect a duplicate note while deleting", phase1.toInsert.isEmpty())

        // Phase 2: once confirmed absent from watch snapshot, now clears watchReminderId = null
        val phase2 = WatchNoteReconciler.reconcile(listOf(completedNote), emptyList(), emptySet(), today)
        assertTrue(phase2.watchDeleteIds.isEmpty())
        assertEquals(1, phase2.toUpdate.size)
        assertNull(phase2.toUpdate.first().watchReminderId)

        // 2. Watch-side edit on clean linked active note (dirtyForWatch = false) -> syncs back locally!
        val cleanLinked = DayNoteEntity(
            id = 11L, dateIso = today, hour = 9, minute = 0,
            text = "Старое напоминание", completed = false, watchReminderId = 55, dirtyForWatch = false
        )
        val editedOnWatch = listOf(XiaomiWireProto.WatchReminder(55, 2026, 12, 26, 10, 45, "Новое с часов"))
        val editPlan = WatchNoteReconciler.reconcile(listOf(cleanLinked), editedOnWatch, emptySet(), today)
        assertTrue("Clean note edited on watch should not push stale local text back", editPlan.watchEdits.isEmpty())
        assertEquals(1, editPlan.toUpdate.size)
        val synced = editPlan.toUpdate.first()
        assertEquals("Новое с часов", synced.text)
        assertEquals(10, synced.hour)
        assertEquals(45, synced.minute)
    }

    @Test
    fun whoopExportImporter_openFinalCyclePreservesAtlCtl_parsesConsistency_andDedupesJournalFactors() {
        val cyclesCsv = """
            Cycle start time,Cycle end time,Cycle timezone,Recovery score %,Resting heart rate (bpm),Heart rate variability (ms),Skin temp (celsius),Blood oxygen %,Day Strain,Energy burned (cal),Max HR (bpm),Average HR (bpm),Sleep onset,Wake onset,Sleep performance %,Respiratory rate (rpm),Asleep duration (min),In bed duration (min),Light sleep duration (min),Deep (SWS) duration (min),REM duration (min),Awake duration (min),Sleep need (min),Sleep debt (min),Sleep efficiency %,Sleep consistency %
            2026-12-20 23:00:00,2026-12-21 23:00:00,UTC+00:00,72,56,42,34.3,97.0,14.0,2600,178,72,2026-12-20 23:10:00,2026-12-21 07:10:00,92,14.8,450,480,230,105,115,30,480,10,94,86
            2026-12-21 23:00:00,2026-12-22 23:00:00,UTC+00:00,75,55,44,34.4,97.2,14.2,2650,180,73,2026-12-21 23:10:00,2026-12-22 07:10:00,94,14.7,460,480,235,110,115,20,480,5,96,84
            2026-12-22 23:00:00,2026-12-23 23:00:00,UTC+00:00,70,56,40,34.3,96.8,14.5,2700,182,74,2026-12-22 23:10:00,2026-12-23 07:10:00,90,14.9,445,480,225,105,115,35,480,15,93,87
            2026-12-23 23:00:00,,UTC+00:00,78,54,46,34.3,97.1,,1200,140,65,2026-12-23 23:10:00,2026-12-24 07:10:00,95,14.6,465,480,240,110,115,15,480,0,97,88
        """.trimIndent()

        // Duplicate caffeine questions on the exact same cycle (both map to factorKey = "high_caffeine")
        val journalCsv = """
            Cycle start time,Cycle end time,Cycle timezone,Question text,Answered yes,Notes
            2026-12-21 23:00:00,2026-12-22 23:00:00,UTC+00:00,Had caffeine today?,true,Espresso
            2026-12-21 23:00:00,2026-12-22 23:00:00,UTC+00:00,Late afternoon caffeine?,true,Double shot
            2026-12-21 23:00:00,2026-12-22 23:00:00,UTC+00:00,Consumed alcohol?,true,Wine
        """.trimIndent()

        val zipBytes = buildZip(
            mapOf(
                "physiological_cycles.csv" to cyclesCsv,
                "journal_entries.csv" to journalCsv
            )
        )
        val bundle = WhoopExportImporter.parseZip(zipBytes.inputStream(), AlgorithmParams())
        assertEquals(4, bundle.dailySummaries.size)

        val day3 = bundle.dailySummaries[2]
        val openDay4 = bundle.dailySummaries[3]

        // 1. Open final cycle (blank Cycle end time & blank Day Strain) MUST preserve ATL/CTL (zero -25% crater!)
        assertEquals("Open final export cycle must preserve prior ATL without -25% collapse", day3.atlLoad, openDay4.atlLoad)
        assertEquals("Open final export cycle must preserve prior CTL", day3.ctlLoad, openDay4.ctlLoad)

        // 2. stressLevelRu must be honest "Нет данных" across imported cycles
        assertTrue(bundle.dailySummaries.all { it.stressLevelRu == "Нет данных" })

        // 3. Sleep consistency % parsed into sleepSriPct
        assertEquals(86, bundle.dailySummaries[0].sleepSriPct)
        assertEquals(88, openDay4.sleepSriPct)

        // 4. Duplicate factorKey ("high_caffeine") on the same day must be deduplicated to 1 entity
        val day2Factors = bundle.journalFactors.filter { it.entryDateIso == "2026-12-22" }
        assertEquals(
            "Duplicate caffeine questions on the same cycle must deduplicate to 1 'high_caffeine' factor",
            1,
            day2Factors.count { it.factorKey == "high_caffeine" }
        )
        assertEquals(1, day2Factors.count { it.factorKey == "alcohol" })
    }

    // ============================================================================================
    // INTERNAL TEST HELPERS
    // ============================================================================================

    private fun Random.nextGaussianLocal(mean: Double, sd: Double): Double {
        val u1 = nextDouble().coerceAtLeast(1e-12)
        val u2 = nextDouble()
        return mean + sd * sqrt(-2.0 * ln(u1)) * cos(2.0 * PI * u2)
    }

    private fun packOmronEeprom16(
        sys: Int,
        dia: Int,
        bpm: Int,
        year: Int,
        month: Int,
        day: Int,
        hour: Int,
        minute: Int,
        second: Int,
        mov: Int = 0,
        ihb: Int = 0
    ): ByteArray {
        var big = BigInteger.ZERO
        fun putBits(firstBit: Int, lastBit: Int, value: Int) {
            val shift = 128 - (lastBit + 1)
            big = big.or(BigInteger.valueOf(value.toLong()).shiftLeft(shift))
        }
        putBits(68, 73, minute)
        putBits(74, 79, second)
        putBits(80, 80, mov)
        putBits(81, 81, ihb)
        putBits(82, 85, month)
        putBits(86, 90, day)
        putBits(91, 95, hour)
        putBits(98, 103, year - 2000)
        putBits(104, 111, bpm)
        putBits(112, 119, dia)
        putBits(120, 127, sys - 25)
        return ByteArray(16) { i -> big.shiftRight(i * 8).and(BigInteger.valueOf(0xFF)).toByte() }
    }

    private fun buildZip(entries: Map<String, String>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            for ((name, content) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(content.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }
}
