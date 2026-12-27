package dev.takt.app.compute.strain

import dev.takt.app.compute.AlgorithmParams
import dev.takt.app.compute.OneHzSample
import dev.takt.app.compute.SleepStageEngine
import dev.takt.app.data.WhoopExportImporter
import dev.takt.app.data.db.WorkoutEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs

/**
 * End-to-end verification suite for the clean 5-layer Strain architecture:
 *  - WearSiteProfile & SignalConditioner (right-wrist Hampel filter, saturation bridging, locomotor gating)
 *  - PhysiologicalCycleSegmenter (sleep-to-sleep cycles, no 3-min couch cutoff, no 06:00 cliff, true midnight isOpen)
 *  - WorkoutFusionResolver (single source of truth, idempotency, exact Redmi minute timestamps)
 *  - StrainEngine & PersonalStrainCalibrator (exact Weibull inverse, real user WHOOP export benchmark, sRPE advisor)
 */
class StrainArchitectureTest {

    @Test
    fun rightWristHampelRemovesTransientSpikesWhilePreservingSprintRamps() {
        val t0 = 1_798_000_000L
        val profile = WhoopWearSite.RIGHT_WRIST.profile()

        // 60 seconds sitting at desk (74 bpm) with a 2-second right-wrist PPG spike to 154 bpm at t=30..31
        val deskWithSpike = List(60) { i ->
            OneHzSample(
                epochSec = t0 + i,
                hrBpm = if (i in 30..31) 154 else 74,
                motionG = if (i in 30..31) 0.16f else 0.03f,
                activityClass = 0,
                stepCadence = 0
            )
        }
        val condDesk = SignalConditioner.condition(deskWithSpike, profile)
        val peakAfterFilter = condDesk.maxOf { it.hrBpm }
        assertTrue("Right-wrist 2s PPG spike must be filtered near 74 bpm, got $peakAfterFilter", peakAfterFilter <= 82.0)

        // Genuine sprint ramp (110 -> 170 bpm over 30s, then held at 170 for 30s) MUST NOT be clipped
        val sprintRamp = List(60) { i ->
            val hr = if (i < 30) 110 + i * 2 else 170
            OneHzSample(epochSec = t0 + i, hrBpm = hr, motionG = 0.85f, activityClass = 2, stepCadence = 175)
        }
        val condSprint = SignalConditioner.condition(sprintRamp, profile)
        val heldAvg = condSprint.takeLast(25).map { it.hrBpm }.average()
        assertTrue("Real sprint ramp peak must stay intact (~170 bpm), got $heldAvg", heldAvg in 168.0..172.0)
    }

    @Test
    fun saturationBridgingRecoversDropoutDuringRunWithoutBridgingOffWrist() {
        val t0 = 1_798_010_000L
        val profile = WhoopWearSite.RIGHT_WRIST.profile()

        // 30-min run @ 155 bpm with a 60-second opticalSaturated dropout in the middle
        val runWithSat = List(1800) { i ->
            val sat = i in 800 until 860
            OneHzSample(
                epochSec = t0 + i,
                hrBpm = if (sat) 0 else 155,
                motionG = 0.90f,
                opticalSaturated = sat,
                activityClass = 2,
                stepCadence = 172
            )
        }
        val condRun = SignalConditioner.condition(runWithSat, profile)
        assertEquals("All 1800 seconds must be recovered via saturation bridge", 1800, condRun.size)
        assertEquals(60, condRun.count { it.isBridged })

        val params = AlgorithmParams(maxHrBpm = 193, wearSite = WhoopWearSite.RIGHT_WRIST)
        val bridgedStrain = StrainEngine.computeWorkoutStrain1Hz(condRun.map { it.hrBpm }, 60.0, 193, params)
        val cleanStrain = StrainEngine.computeWorkoutStrain1Hz(List(1800) { 155.0 }, 60.0, 193, params)
        assertEquals(cleanStrain, bridgedStrain, 0.1)

        // 15-minute off-wrist gap (hr=0, motionless, not saturated) MUST NOT be bridged
        val offWrist = List(60) { i -> OneHzSample(t0 + i, 72, motionG = 0.02f) } +
            List(900) { i -> OneHzSample(t0 + 60 + i, 0, motionG = 0.0f) } +
            List(60) { i -> OneHzSample(t0 + 960 + i, 72, motionG = 0.02f) }
        val condOff = SignalConditioner.condition(offWrist, profile)
        assertEquals("Off-wrist 15m hole must not be bridged", 120, condOff.size)
    }

    @Test
    fun motionAwareAutonomicGateBeatsWhoopOnDeskCoffeeWhileCreditingWalking() {
        val t0 = 1_798_020_000L
        val params = AlgorithmParams(maxHrBpm = 193, wearSite = WhoopWearSite.RIGHT_WRIST)
        val profile = params.wearSite.profile()

        // 16h completely stationary at desk with caffeine-elevated HR = 88 bpm + occasional right-wrist mouse flicks
        val deskCoffee = List(16 * 3600) { i ->
            val mouseFlick = (i % 45 == 0)
            OneHzSample(
                epochSec = t0 + i,
                hrBpm = 88,
                motionG = if (mouseFlick) 0.15f else 0.03f,
                activityClass = 0,
                stepCadence = 0
            )
        }
        val condDesk = SignalConditioner.condition(deskCoffee, profile)
        val deskStrain = StrainEngine.computeDailyStrain1Hz(
            conditionedWaking = condDesk,
            restingHrBpm = 60.0,
            params = params
        )
        assertTrue(
            "Stationary desk+caffeine day @ 88 bpm must stay calm (<= 6.0, not fake workout), got ${deskStrain.score0To21}",
            deskStrain.score0To21 in 3.5..6.0
        )
        assertTrue(
            "Stationary desk day must report high autonomic load share (>= 80%), got ${deskStrain.autonomicLoadSharePct}%",
            deskStrain.autonomicLoadSharePct >= 80
        )

        // Same HR/duration baseline PLUS 35m brisk walk @ 112 bpm (locomotor active) -> clear Strain rise!
        val walkDay = List(15 * 3600 + 25 * 60) { i ->
            OneHzSample(t0 + i, hrBpm = 74, motionG = 0.03f, activityClass = 0, stepCadence = 0)
        } + List(35 * 60) { i ->
            OneHzSample(t0 + 15 * 3600 + 25 * 60 + i, hrBpm = 112, motionG = 0.28f, activityClass = 1, stepCadence = 112)
        }
        val condWalk = SignalConditioner.condition(walkDay, profile)
        val walkStrain = StrainEngine.computeDailyStrain1Hz(
            conditionedWaking = condWalk,
            restingHrBpm = 60.0,
            params = params
        )
        assertTrue(
            "Walk day (35m @ 112 bpm) must score realistic WHOOP-like 5.5..8.5, got ${walkStrain.score0To21}",
            walkStrain.score0To21 in 5.5..8.5
        )
    }

    @Test
    fun cycleSegmenterHandlesLateBedtimesEveningCouchStillnessAndAfterMidnightOpenDay() {
        val zone = ZoneId.of("Europe/Moscow")
        val d1 = LocalDate.of(2026, 12, 19)

        // Realistic shifted schedule matching user's WHOOP export:
        //  - Night 1 main sleep: Dec 19 05:45 .. 13:45 (8h asleep)
        //  - Evening couch stillness glitch (10 min coarseSleepState=2) at 20:15 .. 20:25
        //  - Evening run at 21:42 .. 22:20 (MUST remain inside Dec 19 cycle!)
        //  - Still awake at Dec 20 02:30 (past midnight! Cycle MUST still have isOpen = true!)
        val sleep1Start = d1.atTime(5, 45).atZone(zone).toEpochSecond()
        val sleep1End = d1.atTime(13, 45).atZone(zone).toEpochSecond()
        val couchStart = d1.atTime(20, 15).atZone(zone).toEpochSecond()
        val couchEnd = d1.atTime(20, 25).atZone(zone).toEpochSecond()
        val runStart = d1.atTime(21, 42).atZone(zone).toEpochSecond()
        val runEnd = d1.atTime(22, 20).atZone(zone).toEpochSecond()
        val now230am = d1.plusDays(1).atTime(2, 30).atZone(zone).toEpochSecond()

        val samples = ArrayList<OneHzSample>()
        var t = sleep1Start
        while (t <= now230am) {
            val asleep = (t in sleep1Start..sleep1End) || (t in couchStart..couchEnd)
            val hr = when {
                t in sleep1Start..sleep1End -> 58
                t in runStart..runEnd -> 158
                else -> 75
            }
            samples.add(OneHzSample(t, hr, coarseAsleep = asleep, coarseSleepState = if (asleep) 2 else 1))
            t += 1L
        }

        val cyclesOpen = PhysiologicalCycleSegmenter.segment(samples, zoneId = zone)
        assertEquals(1, cyclesOpen.size)
        val c1Open = cyclesOpen.single()
        assertEquals("2026-12-19", c1Open.dateIso)
        assertTrue("Active physiological day past midnight (02:30) MUST stay open!", c1Open.isOpen)
        assertTrue("Evening run at 21:42 must be inside waking window (not cut off by 20:15 couch stillness!)", runEnd <= c1Open.wakingEndSec)
        assertEquals(now230am, c1Open.wakingEndSec)

        // Now add staying awake until 06:40 + a pre-sleep morning run at 06:05..06:30 + Night 2 sleep 06:40..13:45
        val preSleepRunEnd = d1.plusDays(1).atTime(6, 30).atZone(zone).toEpochSecond()
        val sleep2Start = d1.plusDays(1).atTime(6, 40).atZone(zone).toEpochSecond()
        val sleep2End = d1.plusDays(1).atTime(13, 45).atZone(zone).toEpochSecond()
        t = now230am + 1L
        while (t <= sleep2End + 3600L) {
            val asleep = t in sleep2Start..sleep2End
            samples.add(OneHzSample(t, if (asleep) 58 else 82, coarseAsleep = asleep, coarseSleepState = if (asleep) 2 else 1))
            t += 1L
        }

        val cyclesClosed = PhysiologicalCycleSegmenter.segment(samples, zoneId = zone)
        assertEquals(2, cyclesClosed.size)
        assertFalse("Completed cycle 1 must now have isOpen = false", cyclesClosed[0].isOpen)
        assertTrue("Pre-sleep 06:05-06:30 run must NOT be cut off by a hardcoded 06:00 ceiling!", preSleepRunEnd <= cyclesClosed[0].wakingEndSec)
        assertEquals("2026-12-20", cyclesClosed[1].dateIso)
        assertTrue("Cycle 2 must now be open", cyclesClosed[1].isOpen)
    }

    @Test
    fun workoutFusionResolverIsIdempotentAndPreservesRedmiExactDuration() {
        val params = AlgorithmParams(maxHrBpm = 193, wearSite = WhoopWearSite.RIGHT_WRIST)
        val t0 = 1_798_100_000L // aligned to minute boundary
        val startSec = (t0 / 60L) * 60L
        val durSec = 1800 // 30 min run
        val endSec = startSec + durSec

        // Redmi-only path: 30 exact per-minute entries -> even if raw watch cadence was non-integer (1.44s),
        // exact timestamped minute map preserves full 30-min Strain (~12.5..14.0)!
        val redmiMinMap = (0 until 30).associate { m -> (startSec / 60L + m) to 155.0 }
        val redmiOnly = WorkoutFusionResolver.resolve(
            startSec = startSec,
            endSec = endSec,
            activeDurationSec = durSec,
            existingCalories = 0,
            redmiAvgHr = 155,
            redmiMaxHr = 172,
            redmiMinuteHr = redmiMinMap,
            conditionedWhoop = emptyList(),
            steadyRhrBpm = 60.0,
            effectiveMaxHrBpm = 193,
            params = params
        )
        assertEquals("Redmi Watch 6 Lite", redmiOnly.sourceDevice)
        assertTrue("30m Redmi-only run @ 155 bpm must yield 11.5..14.5 Strain, got ${redmiOnly.strainImpact}", redmiOnly.strainImpact in 11.5..14.5)

        // Partial WHOOP (60% = first 18 min) + Redmi minute backfill (remaining 12 min) -> exact idempotency across Step A recompute!
        val whoop60 = List(18 * 60) { i ->
            SignalConditioner.ConditionedSecond(startSec + i, 156.0, 0.9, 0.62, 1.0, isAsleep = false, isBridged = false)
        }
        val firstPass = WorkoutFusionResolver.resolve(
            startSec = startSec,
            endSec = endSec,
            activeDurationSec = durSec,
            existingCalories = 0,
            redmiAvgHr = 155,
            redmiMaxHr = 172,
            redmiMinuteHr = redmiMinMap,
            conditionedWhoop = whoop60,
            steadyRhrBpm = 60.0,
            effectiveMaxHrBpm = 193,
            params = params
        )
        val secondPass = WorkoutFusionResolver.resolve(
            startSec = startSec,
            endSec = endSec,
            activeDurationSec = durSec,
            existingCalories = firstPass.calories,
            redmiAvgHr = firstPass.avgHr,
            redmiMaxHr = firstPass.maxHr,
            redmiMinuteHr = redmiMinMap,
            conditionedWhoop = whoop60,
            steadyRhrBpm = 60.0,
            effectiveMaxHrBpm = 193,
            params = params,
            previousSourceDevice = firstPass.sourceDevice
        )
        assertEquals("Redmi + WHOOP", firstPass.sourceDevice)
        assertEquals("Step A recompute must be 100% identical to ingestRedmiWorkout", firstPass, secondPass)
    }

    @Test
    fun weibullInverseIsExactAndCalibratorFitsRealBundledWhoopExportAccurately() {
        val customCal = StrainCalibration(capacityC = 185.0, concavityP = 0.62, intensityK = 3.55)
        for (s in listOf(0.5, 4.2, 8.7, 13.4, 15.7, 18.3, 20.5)) {
            val load = StrainEngine.strain21ToLinearLoad(s, customCal)
            val back = StrainEngine.linearLoadToStrain21(load, customCal)
            assertEquals("Weibull inverse must be exact for S=$s", s, back, 1e-6)
        }

        // Benchmark directly against the real bundled WHOOP export asset (100 workouts, 142 days)
        val zipFile = listOf(
            File("src/main/assets/local_whoop_export.zip"),
            File("app/src/main/assets/local_whoop_export.zip")
        ).firstOrNull { it.exists() }
        assertNotNull("Expected bundled local_whoop_export.zip for calibration regression", zipFile)

        val bundle = zipFile!!.inputStream().use { stream ->
            WhoopExportImporter.parseZip(stream, AlgorithmParams())
        }
        val cal = bundle.calibratedStrain
        assertNotNull("WHOOP export importer must produce personal StrainCalibration", cal)
        assertEquals(CalibrationSource.WHOOP_EXPORT_FIT, cal!!.source)
        assertTrue("Expected >= 80 anchor workouts, got ${cal.sampleCount}", cal.sampleCount >= 80)

        // Verify Running & Walking accuracy against real WHOOP Activity Strain
        val runs = bundle.workouts.filter { it.sportKind == "OUTDOOR_RUN" && it.avgHr != null && it.strainImpact > 0 }
        val walks = bundle.workouts.filter { it.sportKind == "WALKING" && it.avgHr != null && it.strainImpact > 0 }
        val steadyRhr = 64.0
        val maxHr = 193
        val calParams = AlgorithmParams(maxHrBpm = maxHr, strainCalibration = cal)

        fun workoutZonePred(w: WorkoutEntity): Double {
            val zSec = w.hrZonesSecCsv.split(',').mapNotNull { it.trim().toDoubleOrNull() }
            val zFracs = if (zSec.size == 5 && w.durationSec > 0) {
                DoubleArray(5) { idx -> (zSec[idx] / w.durationSec.toDouble()).coerceIn(0.0, 1.0) }
                    .takeIf { it.sum() >= 0.05 }
            } else null
            val anchor = PersonalStrainCalibrator.WorkoutCalibrationAnchor(
                durationMin = w.durationSec / 60.0,
                avgHrBpm = w.avgHr!!.toDouble(),
                observedStrain = w.strainImpact,
                isHighIntensity = w.sportKind == "OUTDOOR_RUN" || w.strainImpact >= 9.0,
                zoneFractions = zFracs
            )
            val load = PersonalStrainCalibrator.anchorLinearLoad(anchor, steadyRhr, maxHr.toDouble(), false, cal)
            return StrainEngine.linearLoadToStrain21(load, cal)
        }
        val runErrors = runs.map { w -> abs(workoutZonePred(w) - w.strainImpact) }
        val walkErrors = walks.map { w -> abs(workoutZonePred(w) - w.strainImpact) }
        val runMae = runErrors.average()
        val walkMae = walkErrors.average()

        assertTrue("Calibrated Running MAE must be < 0.75 (was 2.36!), got $runMae", runMae < 0.75)
        assertTrue("Calibrated Walking MAE must be < 0.90 (was 4.02!), got $walkMae", walkMae < 0.90)
    }

    @Test
    fun srpeDriftAdvisorDetectsConsistentMismatchAndRightWristRaisesSmartAlarmThreshold() {
        val nowSec = 1_798_500_000L
        // 7 runs where user rated sRPE=8 (expected ~15.2) but computed Strain was ~11.5 -> suggests tuning
        val hardPerceived = List(7) { i ->
            WorkoutEntity(
                id = i + 1L,
                startTimeSec = nowSec - (i + 1) * 86_400L,
                endTimeSec = nowSec - (i + 1) * 86_400L + 1800L,
                dateIso = "2026-12-${15 + i}",
                sportKind = "OUTDOOR_RUN",
                sportTitleRu = "Бег",
                sourceDevice = "Redmi + WHOOP",
                durationSec = 1800,
                distanceMeters = 5000,
                calories = 400,
                avgPaceSecPerKm = 360,
                bestPaceSecPerKm = 340,
                avgHr = 152,
                maxHr = 170,
                avgCadenceSpm = 172,
                avgStrideCm = 105,
                strainImpact = 11.5,
                sRpe = 8
            )
        }
        val drift = PersonalStrainCalibrator.evaluateSrpeDrift(hardPerceived, StrainCalibration.DEFAULT, nowSec)
        assertTrue("Consistent +3.7 sRPE drift across 7 runs should suggest recalibration", drift.shouldSuggestRecalibration)
        assertNotNull(drift.proposedCalibration)
        assertTrue(
            "Positive sRPE drift should conservatively lower capacityC (got ${drift.proposedCalibration!!.capacityC})",
            drift.proposedCalibration!!.capacityC < StrainCalibration.DEFAULT_CAPACITY_C
        )

        // Right-wrist Smart Alarm threshold tolerates mild 0.05g dominant-hand twitch during deep trough
        val deepHr = List(30) { 53 }
        val deepRr = List(20) { if (it % 2 == 0) 1100 else 1180 }
        val mildTwitch = List(15) { 0.052f }
        assertTrue(
            "On LEFT_WRIST 0.052g exceeds 0.045g threshold",
            SleepStageEngine.isOptimalLightSleepWakeMoment(deepHr, deepRr, mildTwitch, 51.0, 65.0, wearSite = WhoopWearSite.LEFT_WRIST)
        )
        assertFalse(
            "On RIGHT_WRIST 0.052g stays below 0.065g dominant-wrist threshold during deep trough",
            SleepStageEngine.isOptimalLightSleepWakeMoment(deepHr, deepRr, mildTwitch, 51.0, 65.0, wearSite = WhoopWearSite.RIGHT_WRIST)
        )
    }
}
