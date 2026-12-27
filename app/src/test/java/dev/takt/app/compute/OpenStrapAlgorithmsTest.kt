package dev.takt.app.compute

import dev.takt.app.ai.JournalAiService
import dev.takt.app.data.db.WorkoutEntity
import dev.takt.app.protocol.whoop.WhoopCommands
import dev.takt.app.protocol.whoop.WhoopDecoders
import dev.takt.app.protocol.xiaomi.XiaomiWorkoutParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

class OpenStrapAlgorithmsTest {

    @Test
    fun recoveryStrainAndBaevskyStressProducePhysiologicalRanges() {
        val baseline = BaselineHistory(
            hrvValues = listOf(62.0, 65.0, 60.0, 68.0, 64.0, 63.0, 66.0),
            rhrValues = listOf(53.0, 52.0, 54.0, 51.0, 53.0, 52.0, 53.0),
            respValues = listOf(14.5, 14.2, 14.8, 14.4, 14.3),
            skinTempValues = listOf(33.2, 33.3, 33.1, 33.4, 33.2)
        )
        val params = AlgorithmParams()
        val highRec = RecoveryAndStrainEngine.computeRecovery(
            hrvMs = 78.0,
            rhrBpm = 49.0,
            respBpm = 14.1,
            skinTempC = 33.2,
            baseline = baseline,
            params = params,
            sleepPerformancePct = 95,
            sleepTotalMin = 480
        )
        val lowRec = RecoveryAndStrainEngine.computeRecovery(
            hrvMs = 45.0,
            rhrBpm = 60.0,
            respBpm = 16.5,
            skinTempC = 34.4,
            baseline = baseline,
            params = params,
            sleepPerformancePct = 65,
            sleepTotalMin = 330
        )
        assertTrue("Expected high recovery > 70, got ${highRec.scorePct}", highRec.scorePct > 70)
        assertTrue("Expected low recovery < 40, got ${lowRec.scorePct}", lowRec.scorePct < 40)

        // Recalibrated Strain: sedentary day (maxHr=121, mostly ~73 bpm) stays low (WHOOP ~4..7)
        val sedentaryHr = List(680) { 71.0 } + List(30) { 98.0 } + List(10) { 121.0 }
        val sedentary = RecoveryAndStrainEngine.computeDailyStrain(sedentaryHr, restingHrBpm = 60.0, params = params)
        assertTrue("Expected sedentary strain in 0.5..7.0, got ${sedentary.score0To21}", sedentary.score0To21 in 0.5..7.0)

        // 38-min run @ 153 bpm + normal day -> WHOOP ~11.0..15.5
        val runHr = List(38) { 153.0 } + List(500) { 72.0 }
        val runStrain = RecoveryAndStrainEngine.computeDailyStrain(runHr, restingHrBpm = 60.0, params = params)
        assertTrue("Expected run strain in 11.0..15.5, got ${runStrain.score0To21}", runStrain.score0To21 in 11.0..15.5)

        // Female Banister pre-factor (0.86) must not be 25% lower than male on equal HRR
        val maleRun = RecoveryAndStrainEngine.computeDailyStrain(List(40) { 155.0 }, 55.0, params.copy(isFemale = false)).trimpAboveQuiet
        val femaleRun = RecoveryAndStrainEngine.computeDailyStrain(List(40) { 155.0 }, 55.0, params.copy(isFemale = true)).trimpAboveQuiet
        assertTrue("Female TRIMP should be close to male (got f=$femaleRun vs m=$maleRun)", femaleRun > maleRun * 0.85)

        // Katch-McArdle + Keytel daily energy for M / 24 / 187cm / 92.4kg
        assertTrue("Expected realistic daily kcal 2000..3100, got ${runStrain.energyKcal}", runStrain.energyKcal in 2000..3100)

        // Baevsky Stress calibration
        val calmScore = HrvAndStressEngine.stressScoreFromSi(25.0)!!
        val stressedScore = HrvAndStressEngine.stressScoreFromSi(320.0)!!
        assertTrue(calmScore in 20.0..45.0)
        assertTrue(stressedScore > 80.0)
    }

    @Test
    fun linearTrimpEwmaAndInProgressGuardPreventFalseAcwrSwings() {
        val params = AlgorithmParams()
        // Round-trip inverse check
        val t = RecoveryAndStrainEngine.strain21ToLinearTrimp(13.4)
        assertEquals(13.4, RecoveryAndStrainEngine.trimpToStrain21(t), 0.05)

        // Morning incomplete day (strain ~0.4) must NOT drop ACWR below yesterday's balanced state
        // and must NOT pollute quietHrrMeasured (prevents 28-day drift toward lower floor)
        val morning = RecoveryAndStrainEngine.computeDailyStrain(
            wakingMinuteHr = List(360) { 68.0 },
            restingHrBpm = 56.0,
            params = params,
            prevCtl = 7.8,
            prevAtl = 8.0,
            isDayInProgress = true
        )
        assertTrue("In-progress morning must not collapse ACWR to underload, got ${morning.acwrRatio}", morning.acwrRatio!! >= 0.95)
        assertEquals("In-progress day must not record quietHrrMeasured", null, morning.quietHrrMeasured)

        val completedQuiet = RecoveryAndStrainEngine.computeDailyStrain(
            wakingMinuteHr = List(360) { 68.0 },
            restingHrBpm = 56.0,
            params = params,
            prevCtl = 7.8,
            prevAtl = 8.0,
            isDayInProgress = false
        )
        assertNotNull("Completed quiet day with >=300 calm min should measure quietHrr", completedQuiet.quietHrrMeasured)
        assertTrue("quietHrrMeasured must respect aligned >=0.10 floor, got ${completedQuiet.quietHrrMeasured}", completedQuiet.quietHrrMeasured!! >= 0.10)

        // Multi-day gap decay (gapDays = 4) must drop ATL/ACWR cleanly; calibration-relative soft cap bounds 20.9 load
        val afterGap = RecoveryAndStrainEngine.computeDailyStrain(
            wakingMinuteHr = List(120) { 68.0 },
            restingHrBpm = 56.0,
            params = params,
            prevCtl = 10.0,
            prevAtl = 12.0,
            gapDays = 4,
            isDayInProgress = false
        )
        assertTrue("4-day gap must decay ATL sharply below 10.0, got ${afterGap.atlLoad}", afterGap.atlLoad!! < 10.0)
        val capLoad = RecoveryAndStrainEngine.strain21ToLinearTrimp(19.8)
        assertTrue(
            "Soft saturation cap must bound extreme 20.9 strain load <= L(19.8) ($capLoad)",
            RecoveryAndStrainEngine.ewmaInputTrimp(RecoveryAndStrainEngine.strain21ToLinearTrimp(20.9)) <= capLoad
        )

        // Non-divisor workout cadence: 45 samples * 40s = 30 min @ 155 bpm must yield ~9.5..15.5 Strain
        val run40s = RecoveryAndStrainEngine.computeWorkoutStrain(
            hrSamples = List(45) { 155 },
            durationSec = 1800,
            fallbackAvgHr = 155,
            restingHrBpm = 58.0,
            params = params,
            secondsPerSample = 40
        )
        assertTrue("40s-cadence 30m run must yield 9.5..15.5 Strain, got $run40s", run40s in 9.5..15.5)

        // Hard/easy polarization lowers target after a hard day (>= 13.0)
        val easyDayTarget = RecoveryAndStrainEngine.computeAdaptiveStrainTarget(75, 8.0, 1.0, "FITNESS", "DAILY", yesterdayStrain = 5.0)
        val postHardTarget = RecoveryAndStrainEngine.computeAdaptiveStrainTarget(75, 8.0, 1.0, "FITNESS", "DAILY", yesterdayStrain = 14.5)
        assertTrue("Post-hard day must shift target lower (${postHardTarget.second} < ${easyDayTarget.second})", postHardTarget.second < easyDayTarget.second)
    }

    @Test
    fun workoutStrainAccountsForRedmi5sSamplingAndRunningImpactFlagsOverload() {
        val params = AlgorithmParams()
        // 30-min run recorded every 5s -> 360 samples @ 155 bpm
        val samples5s = List(360) { 155 }
        val strain = RecoveryAndStrainEngine.computeWorkoutStrain(
            hrSamples = samples5s,
            durationSec = 1800,
            fallbackAvgHr = 155,
            restingHrBpm = 58.0,
            params = params,
            secondsPerSample = 5
        )
        assertTrue("30m 5s-sampled run must yield ~10..15 Strain (NOT ~2!), got $strain", strain in 9.5..15.5)

        // 6 consecutive running days trigger orthopedic tendon warning
        val sixRuns = (0..5).map { d ->
            dev.takt.app.data.db.WorkoutEntity(
                startTimeSec = 1_700_000_000L + d * 86400L,
                endTimeSec = 1_700_001_800L + d * 86400L,
                dateIso = "2026-12-${15 + d}",
                sportKind = "OUTDOOR_RUN",
                sportTitleRu = "Бег",
                sourceDevice = "Redmi Watch 6 Lite",
                durationSec = 1800,
                distanceMeters = 5000,
                calories = 400,
                avgPaceSecPerKm = 360,
                bestPaceSecPerKm = 340,
                avgHr = 152,
                maxHr = 170,
                avgCadenceSpm = 172,
                avgStrideCm = 105,
                strainImpact = 11.5
            )
        }
        val impact = RecoveryAndStrainEngine.computeRunningImpactSummary(sixRuns, "2026-12-20")
        assertEquals(6, impact.consecutiveRunDays)
        assertNotNull(impact.warningRu)
    }

    @Test
    fun correlationEngineEliminatesSimpsonsParadoxAcrossEngines() {
        // Export era: HRV=29, RHR=67; Live 1Hz era: HRV=56, RHR=56
        // Tagging "bad_food" strictly in Live 1Hz era with ZERO actual harm MUST NOT claim "+27 ms HRV"!
        val metrics = mapOf(
            "2026-12-01" to CorrelationEngine.DayMetricPoint("2026-12-01", 60.0, 29.0, 67.0, 100.0, 90.0, "WHOOP_EXPORT"),
            "2026-12-02" to CorrelationEngine.DayMetricPoint("2026-12-02", 60.0, 29.0, 67.0, 100.0, 90.0, "WHOOP_EXPORT"),
            "2026-12-03" to CorrelationEngine.DayMetricPoint("2026-12-03", 60.0, 29.0, 67.0, 100.0, 90.0, "WHOOP_EXPORT"),
            "2026-12-18" to CorrelationEngine.DayMetricPoint("2026-12-18", 63.0, 56.0, 56.0, 100.0, 90.0, "WHOOP_1HZ"),
            "2026-12-19" to CorrelationEngine.DayMetricPoint("2026-12-19", 63.0, 56.0, 56.0, 100.0, 90.0, "WHOOP_1HZ"),
            "2026-12-20" to CorrelationEngine.DayMetricPoint("2026-12-20", 63.0, 56.0, 56.0, 100.0, 90.0, "WHOOP_1HZ"),
            "2026-12-21" to CorrelationEngine.DayMetricPoint("2026-12-21", 63.0, 56.0, 56.0, 100.0, 90.0, "WHOOP_1HZ")
        )
        val tags = listOf(
            CorrelationEngine.DayFactorTag("2026-12-18", "bad_food", "Пицца", "Питание"),
            CorrelationEngine.DayFactorTag("2026-12-19", "bad_food", "Пицца", "Питание")
        )
        val impact = CorrelationEngine.computeImpacts(metrics, tags, minSamplesWith = 2).single()
        assertEquals(2, impact.sampleDaysWithout)
        assertEquals(0.0, impact.deltaHrvMs, 0.1)
        assertEquals(0.0, impact.deltaRhrBpm, 0.1)
        assertEquals(0.0, impact.deltaRecoveryPct, 0.1)
    }

    @Test
    fun spectralRsaRecoversTrueBreathingRateFrom1HzStream() {
        // Synthesize 6 minutes of 1Hz WHOOP packets modulated at 16.8 breaths/min (0.28 Hz)
        val freqHz = 16.8 / 60.0
        val samples = ArrayList<OneHzSample>()
        var tMs = 1_700_000_000_000L
        var lastBucket = tMs / 1000L
        val bucketRr = mutableListOf<Int>()
        for (i in 0 until 380) {
            val secFromStart = (tMs - 1_700_000_000_000L) / 1000.0
            val rr = (960.0 + 55.0 * sin(2.0 * PI * freqHz * secFromStart)).roundToInt()
            val bucket = tMs / 1000L
            if (bucket != lastBucket && bucketRr.isNotEmpty()) {
                samples.add(OneHzSample(lastBucket, 62, bucketRr.toList()))
                bucketRr.clear()
            }
            bucketRr.add(rr)
            lastBucket = bucket
            tMs += rr.toLong()
        }
        if (bucketRr.isNotEmpty()) samples.add(OneHzSample(lastBucket, 62, bucketRr.toList()))

        val beats = HrvAndStressEngine.extractCleanNn(samples)
        val rpm = HrvAndStressEngine.estimateRespiratoryRate(beats)
        assertNotNull("Spectral RSA must return non-null rpm", rpm)
        assertTrue("Expected RSA ~16.8 rpm (NOT quantized 15.0), got $rpm", rpm!! in 16.2..17.4)
    }

    @Test
    fun rmssdDoesNotBridgeAcrossRejectedEctopicBeat() {
        // Regular 1000ms beats with one huge ectopic outlier (1500ms) -> deleted rawIndex should break pair
        val beats = listOf(
            HrvAndStressEngine.TimedBeat(0L, 1000.0, rawIndex = 0),
            HrvAndStressEngine.TimedBeat(1000L, 1005.0, rawIndex = 1),
            HrvAndStressEngine.TimedBeat(3500L, 1000.0, rawIndex = 3), // rawIndex 2 removed!
            HrvAndStressEngine.TimedBeat(4500L, 1004.0, rawIndex = 4),
            HrvAndStressEngine.TimedBeat(5500L, 1000.0, rawIndex = 5),
            HrvAndStressEngine.TimedBeat(6500L, 1003.0, rawIndex = 6)
        )
        val rmssd = HrvAndStressEngine.computeRmssd(beats)
        assertNotNull(rmssd)
        assertTrue("Expected calm RMSSD < 10 ms, got $rmssd", rmssd!! < 10.0)
    }

    @Test
    fun recoveryShrinkagePreventsMadCollapseAndCapsAcuteSleepDeprivation() {
        val narrowHistory = BaselineHistory(
            hrvValues = listOf(78.9, 50.4, 55.3, 58.5),
            rhrValues = listOf(56.4, 56.4, 56.8, 57.8), // MAD=0.2 bpm!
            respValues = listOf(16.7, 16.8, 16.9, 16.8),
            skinTempValues = listOf(34.4, 34.4, 34.5, 34.4)
        )
        val rec = RecoveryAndStrainEngine.computeRecovery(
            hrvMs = 62.4,
            rhrBpm = 54.9,
            respBpm = 16.8,
            skinTempC = 34.59,
            baseline = narrowHistory,
            params = AlgorithmParams(),
            sleepPerformancePct = 40,
            sleepTotalMin = 219 // 3h 39m!
        )
        assertTrue("3h39m sleep with narrow MAD must NOT explode to 91% recovery, got ${rec.scorePct}", rec.scorePct in 35..72)

        // With strong HRV (71 vs 57) + low RHR (53 vs 56.5), 4h49m scores higher than 3h39m but still
        // strictly below an equivalent full 8h night (no artificial hard cap contradicting real WHOOP nights)
        val shortRec = RecoveryAndStrainEngine.computeRecovery(
            hrvMs = 71.1,
            rhrBpm = 53.3,
            respBpm = 16.6,
            skinTempC = 34.57,
            baseline = narrowHistory,
            params = AlgorithmParams(),
            sleepPerformancePct = 52,
            sleepTotalMin = 289
        )
        val fullRec = RecoveryAndStrainEngine.computeRecovery(
            hrvMs = 71.1,
            rhrBpm = 53.3,
            respBpm = 16.6,
            skinTempC = 34.57,
            baseline = narrowHistory,
            params = AlgorithmParams(),
            sleepPerformancePct = 95,
            sleepTotalMin = 480
        )
        assertTrue(
            "4h49m sleep (${shortRec.scorePct}%) must score strictly below an 8h night (${fullRec.scorePct}%) without MAD explosion",
            shortRec.scorePct < fullRec.scorePct && shortRec.scorePct <= 82
        )

        // 5h01m sleep must ramp smoothly from 4h49m (no cliff jump!)
        val borderlineRec = RecoveryAndStrainEngine.computeRecovery(
            hrvMs = 71.1,
            rhrBpm = 53.3,
            respBpm = 16.6,
            skinTempC = 34.57,
            baseline = narrowHistory,
            params = AlgorithmParams(),
            sleepPerformancePct = 55,
            sleepTotalMin = 301
        )
        assertTrue(
            "4h49m -> 5h01m transition must be smooth without a cliff jump (got ${shortRec.scorePct}% -> ${borderlineRec.scorePct}%)",
            (borderlineRec.scorePct - shortRec.scorePct) in 0..5
        )

        val severeRec = RecoveryAndStrainEngine.computeRecovery(
            hrvMs = 71.1,
            rhrBpm = 53.3,
            respBpm = 16.6,
            skinTempC = 34.57,
            baseline = narrowHistory,
            params = AlgorithmParams(),
            sleepPerformancePct = 24,
            sleepTotalMin = 120
        )
        assertTrue(
            "Sleep sufficiency must remain strictly monotonic (2h=${severeRec.scorePct}% < 4h49m=${shortRec.scorePct}% <= 5h01m=${borderlineRec.scorePct}% < 8h=${fullRec.scorePct}%)",
            severeRec.scorePct < shortRec.scorePct && shortRec.scorePct <= borderlineRec.scorePct && borderlineRec.scorePct < fullRec.scorePct
        )
    }

    @Test
    fun sleepDebtDecaysNaturallyAndAcwrOverloadReducesTarget() {
        val targetSafe = RecoveryAndStrainEngine.computeAdaptiveStrainTarget(80, ctl = 8.0, acwr = 1.0, primaryGoal = "FITNESS")
        val targetOverload = RecoveryAndStrainEngine.computeAdaptiveStrainTarget(80, ctl = 8.0, acwr = 1.6, primaryGoal = "FITNESS")
        assertTrue("ACWR overload should lower targetMax (${targetOverload.second} < ${targetSafe.second})", targetOverload.second < targetSafe.second)

        // Synthetic 8h 30m night after 120m debt must reduce debt substantially (NOT lock at 240!)
        val t0 = 1_700_000_000L
        val samples = List(510 * 60) { i ->
            val rr = 980 + ((i % 5) - 2) * 8
            OneHzSample(t0 + i, 56 + (i % 4), listOf(rr), motionG = 0.01f, coarseAsleep = true)
        }
        val analysis = SleepStageEngine.analyzeNight(
            samples = samples,
            baseline = BaselineHistory(),
            params = AlgorithmParams(baseSleepNeedMin = 510),
            priorSleepDebtMin = 120,
            dayStrainForNeed = 8.0
        )
        assertNotNull(analysis)
        assertTrue("Expected debt to decay below 120, got ${analysis!!.sleepDebtMin}", analysis.sleepDebtMin < 120)
    }

    @Test
    fun lightSleepSmartAlarmDetectorDistinguishesLightFromDeepTrough() {
        val deepHr = List(30) { 51 + (it % 2) }
        val deepRr = List(20) { if (it % 2 == 0) 1140 else 1245 }
        assertFalse(
            SleepStageEngine.isOptimalLightSleepWakeMoment(
                recentHrBpm = deepHr,
                recentRrMs = deepRr,
                recentMotionG = List(15) { 0.005f },
                personalRhrBpm = 51.0,
                personalHrvMs = 65.0
            )
        )

        val lightHr = List(30) { 56 + (it % 4) }
        val lightRr = List(20) { if (it % 2 == 0) 1010 else 1065 }
        assertTrue(
            SleepStageEngine.isOptimalLightSleepWakeMoment(
                recentHrBpm = lightHr,
                recentRrMs = lightRr,
                recentMotionG = List(15) { 0.02f },
                personalRhrBpm = 51.0,
                personalHrvMs = 65.0
            )
        )
    }

    @Test
    fun correlationEngineQuantifiesLateMealPenaltyAndMagnesiumBoost() {
        val metrics = mapOf(
            "2026-12-10" to CorrelationEngine.DayMetricPoint("2026-12-10", 58.0, 55.0, 56.0, 75.0, 88.0),
            "2026-12-11" to CorrelationEngine.DayMetricPoint("2026-12-11", 84.0, 76.0, 50.0, 118.0, 115.0),
            "2026-12-12" to CorrelationEngine.DayMetricPoint("2026-12-12", 60.0, 58.0, 55.0, 80.0, 90.0),
            "2026-12-13" to CorrelationEngine.DayMetricPoint("2026-12-13", 86.0, 78.0, 49.0, 122.0, 120.0)
        )
        val tags = listOf(
            CorrelationEngine.DayFactorTag("2026-12-10", "late_meal", "Поздняя еда", "Питание"),
            CorrelationEngine.DayFactorTag("2026-12-12", "late_meal", "Поздняя еда", "Питание"),
            CorrelationEngine.DayFactorTag("2026-12-11", "magnesium", "Магний", "Восстановление"),
            CorrelationEngine.DayFactorTag("2026-12-13", "magnesium", "Магний", "Восстановление")
        )
        val impacts = CorrelationEngine.computeImpacts(metrics, tags, minSamplesWith = 2)
        val lateMeal = impacts.firstOrNull { it.factorKey == "late_meal" }
        val magnesium = impacts.firstOrNull { it.factorKey == "magnesium" }
        assertNotNull(lateMeal)
        assertNotNull(magnesium)
        assertTrue(lateMeal!!.deltaRecoveryPct < -20.0)
        assertTrue(magnesium!!.deltaRecoveryPct > 20.0)
    }

    @Test
    fun v11WinsorizedMeanResistsOutlierAndConfidenceRanksHighSampleHigher() {
        // 10-day consistent factor vs 2-day factor with an extreme outlier
        val metrics = linkedMapOf<String, CorrelationEngine.DayMetricPoint>()
        val tags = mutableListOf<CorrelationEngine.DayFactorTag>()
        for (d in 1..20) {
            val ds = "2026-11-${d.toString().padStart(2, '0')}"
            val isWith10 = d <= 10
            val rec = when {
                d == 11 -> 1.0 // extreme low outlier in without-set!
                isWith10 -> 78.0
                else -> 64.0
            }
            metrics[ds] = CorrelationEngine.DayMetricPoint(ds, rec, if (isWith10) 60.0 else 50.0, 58.0, 100.0, 90.0)
            if (isWith10) tags.add(CorrelationEngine.DayFactorTag(ds, "steady_good", "Регулярный фактор", "Сон"))
            if (d in 19..20) tags.add(CorrelationEngine.DayFactorTag(ds, "noisy_two", "Шумный фактор", "Питание"))
        }
        val impacts = CorrelationEngine.computeImpacts(metrics, tags, minSamplesWith = 2)
        assertEquals("steady_good", impacts.first().factorKey)
        val steady = impacts.first { it.factorKey == "steady_good" }
        // MAD == 0 tied groups must fall back to median (NOT raw average), keeping delta at exact +14.0
        assertTrue("Expected outlier-resistant delta in 13.5..14.5, got ${steady.deltaRecoveryPct}", steady.deltaRecoveryPct in 13.5..14.5)
        assertTrue("10-day factor confidence must exceed 2-day confidence", steady.confidence0To1 > impacts.first { it.factorKey == "noisy_two" }.confidence0To1)
    }

    @Test
    fun v11HamiltonStageMinutesConserveTotalAndRawTrimpCarriesCleanly() {
        val t0 = 1_700_000_000L
        // 601 epochs = 300.5 min -> rounds to 301 min exact
        val samples = List(601 * 30) { i ->
            val rr = 980 + ((i % 7) - 3) * 10
            OneHzSample(t0 + i, 58 + (i % 5), listOf(rr), motionG = 0.01f, coarseAsleep = true)
        }
        val analysis = SleepStageEngine.analyzeNight(samples, BaselineHistory(), AlgorithmParams())
        assertNotNull(analysis)
        val a = analysis!!
        val expectedTib = Math.round(a.epochs.size * 0.5).toInt()
        assertEquals("Hamilton apportionment must conserve total in-bed minutes", expectedTib, a.awakeMin + a.lightMin + a.deepMin + a.remMin)

        // Raw TRIMP carryover matches single-day TRIMP without double tanh attenuation on high ATL seam
        val params = AlgorithmParams()
        val seam = RecoveryAndStrainEngine.computeDailyStrain(
            wakingMinuteHr = List(120) { 68.0 },
            restingHrBpm = 58.0,
            params = params,
            prevCtl = 10.0,
            prevAtl = 15.0,
            isDayInProgress = true
        )
        assertNotNull(seam.ctlTrimpRaw)
        assertNotNull(seam.atlTrimpRaw)
        val expectedAtlLinear = RecoveryAndStrainEngine.strain21ToLinearTrimp(15.0)
        assertEquals("Seam fallback must not double-tanh prevAtl=15.0", expectedAtlLinear, seam.atlTrimpRaw!!, 0.5)

        // 38m run @ 153 bpm + 900 calm waking minutes (74 bpm) stays realistic (~2400..2950 kcal)
        val runKcal = RecoveryAndStrainEngine.computeDailyEnergyKcal(
            wakingMinuteHr = List(38) { 153.0 } + List(900) { 74.0 },
            restingHrBpm = 60.0,
            maxHrBpm = 193.0,
            params = params.copy(leanBodyMassKg = 69.1)
        )
        assertTrue("Expected realistic run-day kcal 2400..2950, got $runKcal", runKcal in 2400..2950)
    }

    @Test
    fun dualDeviceFusionRequiresHalfCoverageAndDetectsWhoopWorkout() {
        val params = AlgorithmParams(maxHrBpm = 193, weightKg = 92.4, heightCm = 187, ageYears = 24)
        val t0 = 1_797_700_000L

        // < 50% WHOOP coverage (100 samples over 1800s) MUST keep Redmi HR
        val partialWhoop = List(100) { i -> OneHzSample(t0 + i, 165) }
        val keptRedmi = RecoveryAndStrainEngine.fuseDualDeviceHeartRate(
            redmiAvgHr = 152,
            redmiMaxHr = 171,
            whoopSamplesInWindow = partialWhoop,
            durationSec = 1800
        )
        assertEquals(Triple(152, 171, "Redmi Watch 6 Lite"), keptRedmi)

        // >= 50% WHOOP coverage (1200 samples @ 155 bpm over 1800s) fuses cleanly
        val richWhoop = List(1200) { i -> OneHzSample(t0 + i, 155) }
        val fused = RecoveryAndStrainEngine.fuseDualDeviceHeartRate(
            redmiAvgHr = 152,
            redmiMaxHr = 171,
            whoopSamplesInWindow = richWhoop,
            durationSec = 1800
        )
        assertEquals(Triple(155, 171, "Redmi + WHOOP"), fused)

        // 8-hour waking day with a 30-minute run (hr=155, motionG=0.95f) -> detects 1 OUTDOOR_RUN
        val runDay = List(8 * 3600) { i ->
            val inRun = i in (3 * 3600) until (3 * 3600 + 1800)
            OneHzSample(
                epochSec = t0 + i,
                hrBpm = if (inRun) 155 else 72,
                motionG = if (inRun) 0.95f else 0.08f,
                coarseAsleep = false,
                coarseSleepState = 1
            )
        }
        val detected = RecoveryAndStrainEngine.detectWhoopWorkouts(runDay, restingHrBpm = 60.0, params = params)
        assertEquals(1, detected.size)
        val w = detected.single()
        assertEquals("OUTDOOR_RUN", w.sportKind)
        assertTrue("Expected run strain 9.5..15.5, got ${w.strainImpact}", w.strainImpact in 9.5..15.5)
        assertTrue("Expected run kcal 250..650, got ${w.calories}", w.calories in 250..650)

        // 8-hour sedentary day (hr=72, motionG=0.08f) -> zero false positives
        val sedentaryDay = List(8 * 3600) { i ->
            OneHzSample(epochSec = t0 + i, hrBpm = 72, motionG = 0.08f, coarseAsleep = false, coarseSleepState = 1)
        }
        assertTrue(
            "Sedentary day must yield zero auto-workouts",
            RecoveryAndStrainEngine.detectWhoopWorkouts(sedentaryDay, restingHrBpm = 60.0, params = params).isEmpty()
        )
    }

    @Test
    fun sleepStageEngineHandlesCircadianDriftAndConservesMinutes() {
        val t0 = 1_700_000_000L
        val totalSec = 330 * 60 // 5h 30m
        val samples = List(totalSec) { i ->
            val progress = i.toDouble() / totalSec
            val hr = (66.0 - 8.0 * progress + 1.5 * sin(i / 45.0)).roundToInt()
            val rr = (60_000.0 / hr + ((i % 7) - 3) * 10.0).roundToInt()
            OneHzSample(t0 + i, hr, listOf(rr), motionG = 0.01f, coarseAsleep = true, coarseSleepState = 2)
        }
        val analysis = SleepStageEngine.analyzeNight(samples, BaselineHistory(), AlgorithmParams())
        assertNotNull(analysis)
        val a = analysis!!
        val expectedTib = Math.round(a.epochs.size * 0.5).toInt()
        assertEquals(expectedTib, a.awakeMin + a.lightMin + a.deepMin + a.remMin)
        val remPct = (a.remMin * 100.0) / maxOf(1, a.totalSleepMin)
        val lightPct = (a.lightMin * 100.0) / maxOf(1, a.totalSleepMin)
        assertTrue("Expected non-inflated REM (<32%), got $remPct%", remPct < 32.0)
        assertTrue("Expected realistic Light (>=35%), got $lightPct%", lightPct >= 35.0)
    }

    @Test
    fun dualDeviceCoverageScalingSaturationFilterAndSaunaGuard() {
        val params = AlgorithmParams(maxHrBpm = 193, weightKg = 92.4, heightCm = 187, ageYears = 24)
        val t0 = 1_797_700_000L

        // Optical-saturated spike (215 bpm) must NEVER inflate avgHr or maxHr during fusion
        val noisyWhoop = List(1200) { i ->
            OneHzSample(t0 + i, hrBpm = if (i == 50) 215 else 155, opticalSaturated = (i == 50))
        }
        val fused = RecoveryAndStrainEngine.fuseDualDeviceHeartRate(152, 171, noisyWhoop, durationSec = 1800)
        assertEquals(Triple(155, 171, "Redmi + WHOOP"), fused)

        // 60% WHOOP coverage (36 observed min of a 60-min run @ 155 bpm) scales to full-duration Strain & exact 3600s zones
        val partialRunSamples = List(36 * 60) { i -> OneHzSample(t0 + i, 155) }
        val scaledStrain = RecoveryAndStrainEngine.computeWorkoutStrainFromSamples(
            samples = partialRunSamples,
            durationSec = 3600,
            fallbackAvgHr = 155,
            restingHrBpm = 60.0,
            params = params
        )
        assertTrue("60%-coverage 60m run must yield full-duration Strain >= 12.0, got $scaledStrain", scaledStrain >= 12.0)
        val scaledZones = RecoveryAndStrainEngine.computeKarvonenZonesScaled(
            hrSamples = partialRunSamples.map { it.hrBpm },
            totalDurationSec = 3600,
            restingHrBpm = 60.0,
            maxHrBpm = 193
        )
        assertEquals(3600, scaledZones.sum())

        // Anti-sauna/tachycardia guard: 25m low-motion HR=128 (HRR ~0.51) must NOT trigger fake workout
        val saunaDay = List(4 * 3600) { i ->
            val inSauna = i in 3600 until (3600 + 1500)
            OneHzSample(t0 + i, if (inSauna) 128 else 72, motionG = if (inSauna) 0.03f else 0.02f, coarseSleepState = 1)
        }
        assertTrue(
            "Low-motion sauna/tachycardia (HRR ~0.51) must yield zero auto-workouts",
            RecoveryAndStrainEngine.detectWhoopWorkouts(saunaDay, 60.0, params).isEmpty()
        )

        // Stationary high-effort cycling/cardio: 25m low-motion HR=148 (HRR ~0.66) MUST still be detected
        val bikeDay = List(4 * 3600) { i ->
            val onBike = i in 3600 until (3600 + 1500)
            OneHzSample(t0 + i, if (onBike) 148 else 72, motionG = if (onBike) 0.04f else 0.02f, coarseSleepState = 1)
        }
        val bikeDetected = RecoveryAndStrainEngine.detectWhoopWorkouts(bikeDay, 60.0, params)
        assertEquals(1, bikeDetected.size)
        assertEquals("Кардио (WHOOP)", bikeDetected.single().sportTitleRu)
    }

    @Test
    fun sleepGapAwareSegmentationAndNapDensityGuard() {
        val t0 = 1_700_000_000L
        // 6h night with a 90-min missing-packet hole (180 missing epochs) in the middle
        val firstBout = List(135 * 60) { i ->
            val hr = 62 - (i / 1800)
            OneHzSample(t0 + i, hr, listOf((60_000 / hr)), motionG = 0.01f, coarseAsleep = true, coarseSleepState = 2)
        }
        val secondBout = List(135 * 60) { i ->
            val hr = 59 + (i / 2700)
            OneHzSample(t0 + (225 * 60) + i, hr, listOf((60_000 / hr)), motionG = 0.01f, coarseAsleep = true, coarseSleepState = 2)
        }
        val analysis = SleepStageEngine.analyzeNight(firstBout + secondBout, BaselineHistory(), AlgorithmParams())
        assertNotNull(analysis)
        val a = analysis!!
        val expectedTib = Math.round(a.epochs.size * 0.5).toInt()
        assertEquals(expectedTib, a.awakeMin + a.lightMin + a.deepMin + a.remMin)

        // Sparse 25m wall-clock span with only 200 asleep seconds (low density) must be rejected (0m nap)
        val sparseSpan = (0 until 100).map { i ->
            OneHzSample(t0 + i, 56, coarseAsleep = true, coarseSleepState = 2)
        } + (0 until 100).map { i ->
            OneHzSample(t0 + 1400 + i, 56, coarseAsleep = true, coarseSleepState = 2)
        } + (0 until 500).map { i ->
            OneHzSample(t0 + 5000 + i, 56, coarseAsleep = true, coarseSleepState = 2)
        }
        assertEquals(0, SleepStageEngine.detectDaytimeNaps(sparseSpan, awakeMedianHr = 70.0))

        // Dense 25m nap (1401 asleep seconds inside 1500s wall span) credits actual asleep seconds (1401 / 60 = 23m)
        val denseNap = (0 until 1400).map { i ->
            OneHzSample(t0 + i, 56, coarseAsleep = true, coarseSleepState = 2)
        } + listOf(OneHzSample(t0 + 1499, 56, coarseAsleep = true, coarseSleepState = 2))
        val napMin = SleepStageEngine.detectDaytimeNaps(denseNap, awakeMedianHr = 70.0)
        assertEquals("Expected actual asleep nap = 23m (1401s / 60)", 23, napMin)
    }

    @Test
    fun stepARedmiMaxHrIdempotencyAndStepBBackToBackAutoWorkouts() {
        val params = AlgorithmParams(maxHrBpm = 193, weightKg = 92.4, heightCm = 187, ageYears = 24)
        val t0 = 1_797_700_000L

        // D2-A idempotency: Redmi peak maxHr=184 fused with WHOOP 155..170 MUST stay 184 across Step A recompute
        val whoopWin = List(1800) { i -> OneHzSample(t0 + i, hrBpm = if (i == 900) 170 else 155) }
        val firstFuse = RecoveryAndStrainEngine.fuseDualDeviceHeartRate(152, 184, whoopWin, durationSec = 1800)
        assertEquals(Triple(155, 184, "Redmi + WHOOP"), firstFuse)
        val secondFuse = RecoveryAndStrainEngine.fuseDualDeviceHeartRate(firstFuse.first, firstFuse.second, whoopWin, durationSec = 1800)
        assertEquals(Triple(155, 184, "Redmi + WHOOP"), secondFuse)

        // D5-A back-to-back WHOOP-only sessions 10 min apart MUST NOT collide or overwrite each other
        fun autoRow(id: Long, start: Long, end: Long, src: String = RecoveryAndStrainEngine.SOURCE_WHOOP_AUTO) =
            dev.takt.app.data.db.WorkoutEntity(
                id = id, startTimeSec = start, endTimeSec = end, dateIso = "2026-12-20",
                sportKind = "OTHER", sportTitleRu = "Кардио (WHOOP)", sourceDevice = src,
                durationSec = (end - start).toInt(), distanceMeters = 0, calories = 150,
                avgPaceSecPerKm = null, bestPaceSecPerKm = null, avgHr = 148, maxHr = 162,
                avgCadenceSpm = null, avgStrideCm = null, strainImpact = 8.0
            )

        val dw1Row = autoRow(50L, t0, t0 + 900L)
        val secondDecision = RecoveryAndStrainEngine.resolveWhoopAutoOverlap(
            detectedStartSec = t0 + 1500L, // 10 min after dw1 ended (inside ±15m, outside ±3m!)
            detectedEndSec = t0 + 2400L,
            overlapsWithin15Min = listOf(dw1Row),
            alreadyKeptAutoIds = setOf(50L)
        )
        assertFalse(secondDecision.skip)
        assertEquals(0L, secondDecision.reuseId)
        assertTrue(secondDecision.deleteIds.isEmpty())

        // Split auto fragments inside ±3m merge cleanly (reuse first, delete second)
        val mergeDecision = RecoveryAndStrainEngine.resolveWhoopAutoOverlap(
            detectedStartSec = t0,
            detectedEndSec = t0 + 1800L,
            overlapsWithin15Min = listOf(autoRow(60L, t0, t0 + 700L), autoRow(61L, t0 + 800L, t0 + 1700L)),
            alreadyKeptAutoIds = emptySet()
        )
        assertFalse(mergeDecision.skip)
        assertEquals(60L, mergeDecision.reuseId)
        assertEquals(listOf(61L), mergeDecision.deleteIds)

        // Any overlapping Redmi workout forces skip
        val skipDecision = RecoveryAndStrainEngine.resolveWhoopAutoOverlap(
            detectedStartSec = t0,
            detectedEndSec = t0 + 1800L,
            overlapsWithin15Min = listOf(autoRow(70L, t0 + 60L, t0 + 1740L, src = "Redmi Watch 6 Lite")),
            alreadyKeptAutoIds = emptySet()
        )
        assertTrue(skipDecision.skip)

        // Pause-trimming & edge-second guard: 30m @ 155 bpm + 10m pause @ 75 bpm + 1s edge sample keeps full active Strain
        val runPlusPause = List(30 * 60) { i -> OneHzSample(t0 + i, 155) } +
            List(10 * 60) { i -> OneHzSample(t0 + 1800 + i, 75) } +
            listOf(OneHzSample(t0 + 2400, 180))
        val pureRunStrain = RecoveryAndStrainEngine.computeWorkoutStrainFromSamples(
            List(30 * 60) { i -> OneHzSample(t0 + i, 155) }, 1800, 155, 60.0, params
        )
        val trimmedStrain = RecoveryAndStrainEngine.computeWorkoutStrainFromSamples(
            runPlusPause, 1800, 155, 60.0, params
        )
        assertEquals(pureRunStrain, trimmedStrain, 0.25)

        // Two 10m asleep bouts separated by a 9m awake gap (29m wall-clock, 20m actual sleep) must credit <= 21m
        val twoShortNaps = (0 until 600).map { i -> OneHzSample(t0 + i, 56, coarseAsleep = true, coarseSleepState = 2) } +
            (0 until 600).map { i -> OneHzSample(t0 + 1140 + i, 56, coarseAsleep = true, coarseSleepState = 2) }
        val actualNapMin = SleepStageEngine.detectDaytimeNaps(twoShortNaps, awakeMedianHr = 70.0)
        assertTrue("Expected actual asleep nap <= 21m (not 29m wall-clock), got $actualNapMin", actualNapMin in 19..21)
    }

    @Test
    fun partialCoverageScalesWorkoutCaloriesAndHandlesRedmiGpsOnlyBranch() {
        val params = AlgorithmParams(maxHrBpm = 193, weightKg = 92.4, heightCm = 187, ageYears = 24)
        val t0 = 1_797_700_000L

        // "Redmi GPS + WHOOP HR" branch idempotency (redmiAvgHr = null, redmiMaxHr = null)
        val whoopWin = List(1800) { i -> OneHzSample(t0 + i, hrBpm = if (i == 900) 170 else 155) }
        val gpsOnly1 = RecoveryAndStrainEngine.fuseDualDeviceHeartRate(null, null, whoopWin, durationSec = 1800)
        assertEquals(Triple(155, 170, "Redmi GPS + WHOOP HR"), gpsOnly1)
        val gpsOnly2 = RecoveryAndStrainEngine.fuseDualDeviceHeartRate(null, null, whoopWin, durationSec = 1800)
        assertEquals(gpsOnly1, gpsOnly2)

        // 60% WHOOP coverage (36 observed min of a 60-min run @ 155 bpm) scales net calories to full 60 min
        val partialRun = List(36 * 60) { i -> OneHzSample(t0 + i, 155) }
        val fullRun = List(60 * 60) { i -> OneHzSample(t0 + i, 155) }
        val scaledMins = RecoveryAndStrainEngine.buildWorkoutMinuteSeries(partialRun, 3600, 155, 60.0, params)
        val fullMins = RecoveryAndStrainEngine.buildWorkoutMinuteSeries(fullRun, 3600, 155, 60.0, params)
        assertEquals(60, scaledMins.size)
        val scaledKcal = RecoveryAndStrainEngine.computeWorkoutNetKcal(scaledMins, params)
        val fullKcal = RecoveryAndStrainEngine.computeWorkoutNetKcal(fullMins, params)
        assertTrue("Expected full-duration net kcal >= 650, got $scaledKcal", scaledKcal >= 650)
        assertEquals(fullKcal.toDouble(), scaledKcal.toDouble(), 5.0)
    }

    @Test
    fun sleepRegularityIndexStableVsChaoticAndCrossMidnight() {
        val zone = ZoneId.of("Europe/Moscow")
        val base = LocalDate.of(2026, 12, 10)

        // 5 identical nights 23:30 -> 08:00 => SRI == 100, std == 0
        val stable = (0L until 5L).map { d ->
            val s = base.plusDays(d).atTime(23, 30).atZone(zone).toEpochSecond()
            val e = base.plusDays(d + 1).atTime(8, 0).atZone(zone).toEpochSecond()
            s to e
        }
        val stableRes = SleepStageEngine.computeSleepRegularityIndex(stable, zone)
        assertNotNull(stableRes)
        assertEquals(100, stableRes!!.sriPct)
        assertEquals(0, stableRes.bedtimeStdMin)

        // Cross-midnight alternation: 23:45 vs 00:15 => bedtimeStdMin <= 20
        val cross = (0L until 4L).map { d ->
            val s = if (d % 2L == 0L) {
                base.plusDays(d).atTime(23, 45).atZone(zone).toEpochSecond()
            } else {
                base.plusDays(d + 1).atTime(0, 15).atZone(zone).toEpochSecond()
            }
            val e = base.plusDays(d + 1).atTime(8, 0).atZone(zone).toEpochSecond()
            s to e
        }
        val crossRes = SleepStageEngine.computeSleepRegularityIndex(cross, zone)
        assertNotNull(crossRes)
        assertTrue("Expected cross-midnight bedtime std <= 20m, got ${crossRes!!.bedtimeStdMin}", crossRes.bedtimeStdMin <= 20)

        // Chaotic shifting schedule => SRI < 60
        val chaoticStarts = listOf(22 to 0, 4 to 30, 21 to 0, 5 to 0, 23 to 0)
        val chaotic = chaoticStarts.mapIndexed { idx, (h, m) ->
            val d = idx.toLong()
            val startDay = if (h < 12) base.plusDays(d + 1) else base.plusDays(d)
            val s = startDay.atTime(h, m).atZone(zone).toEpochSecond()
            s to (s + 8 * 3600L)
        }
        val chaoticRes = SleepStageEngine.computeSleepRegularityIndex(chaotic, zone)
        assertNotNull(chaoticRes)
        assertTrue("Expected chaotic SRI < 60, got ${chaoticRes!!.sriPct}", chaoticRes.sriPct < 60)
    }

    @Test
    fun correlationEngineMasksIllnessDays() {
        val metrics = mapOf(
            "2026-12-18" to CorrelationEngine.DayMetricPoint("2026-12-18", 72.0, 62.0, 54.0, 80.0, 95.0),
            "2026-12-19" to CorrelationEngine.DayMetricPoint("2026-12-19", 74.0, 64.0, 53.0, 82.0, 96.0),
            "2026-12-20" to CorrelationEngine.DayMetricPoint("2026-12-20", 71.0, 61.0, 54.0, 78.0, 92.0),
            "2026-12-21" to CorrelationEngine.DayMetricPoint("2026-12-21", 70.0, 60.0, 55.0, 76.0, 90.0),
            "2026-12-22" to CorrelationEngine.DayMetricPoint("2026-12-22", 73.0, 63.0, 53.0, 81.0, 94.0),
            "2026-12-23" to CorrelationEngine.DayMetricPoint("2026-12-23", 19.0, 28.0, 68.0, 35.0, 40.0) // sick day!
        )
        val tags = listOf(
            CorrelationEngine.DayFactorTag("2026-12-19", "caffeine", "Кофе", "Кофеин"),
            CorrelationEngine.DayFactorTag("2026-12-20", "caffeine", "Кофе", "Кофеин"),
            CorrelationEngine.DayFactorTag("2026-12-23", "caffeine", "Кофе", "Кофеин")
        )
        val unmasked = CorrelationEngine.computeImpacts(metrics, tags, minSamplesWith = 2)
        assertTrue("Unmasked illness day should look negative or low", unmasked.first().deltaRecoveryPct <= 0.0)

        val masked = CorrelationEngine.computeImpacts(
            metricsByDate = metrics,
            factorTags = tags,
            minSamplesWith = 2,
            excludedMorningDates = setOf("2026-12-23")
        )
        assertTrue("Masked caffeine delta must no longer be dragged negative, got ${masked.first().deltaRecoveryPct}", masked.first().deltaRecoveryPct >= 0.0)
        assertEquals(2, masked.first().sampleDaysWith)
    }

    @Test
    fun runningImpactFlagsHeavyLegsAndHighRpeMismatch() {
        fun makeRun(id: Long, dateIso: String, sRpe: Int? = null, legsFeel: Int? = null, strain: Double = 8.5): WorkoutEntity =
            WorkoutEntity(
                id = id,
                startTimeSec = 1_797_700_000L + id * 86_400L,
                endTimeSec = 1_797_700_000L + id * 86_400L + 1800L,
                dateIso = dateIso,
                sportKind = "OUTDOOR_RUN",
                sportTitleRu = "Бег",
                sourceDevice = "Redmi Watch 6 Lite",
                durationSec = 1800,
                distanceMeters = 5000,
                calories = 400,
                avgPaceSecPerKm = 360,
                bestPaceSecPerKm = 320,
                avgHr = 148,
                maxHr = 165,
                avgCadenceSpm = 172,
                avgStrideCm = 98,
                strainImpact = strain,
                sRpe = sRpe,
                legsFeel = legsFeel
            )

        val heavyLegsSummary = RecoveryAndStrainEngine.computeRunningImpactSummary(
            workouts = listOf(makeRun(1, "2026-12-21", legsFeel = 2), makeRun(2, "2026-12-23", legsFeel = 1)),
            asOfDateIso = "2026-12-23"
        )
        assertNotNull(heavyLegsSummary.warningRu)
        assertTrue(heavyLegsSummary.warningRu!!.contains("Ноги/суставы"))

        val rpeMismatch = RecoveryAndStrainEngine.computeRunningImpactSummary(
            workouts = listOf(makeRun(1, "2026-12-22", sRpe = 9, legsFeel = 4, strain = 8.2)),
            asOfDateIso = "2026-12-23"
        )
        assertNotNull(rpeMismatch.warningRu)
        assertTrue(rpeMismatch.warningRu!!.contains("RPE"))
    }

    @Test
    fun elevationGainHysteresisFiltersGpsJitter() {
        val jitter = listOf(100f, 101.2f, 99.8f, 101.4f, 100.1f, 101.3f).mapIndexed { i, alt ->
            XiaomiWorkoutParser.GpsPoint(1_797_700_000L + i, 55.75, 37.61, alt, 3.0f, 5f)
        }
        assertEquals(0, XiaomiWorkoutParser.computeElevationGainMeters(jitter))

        val climb = listOf(100f, 100f, 102f, 105f, 108f, 112f, 116f, 116f, 114f, 111f, 111f, 115f, 120f).mapIndexed { i, alt ->
            XiaomiWorkoutParser.GpsPoint(1_797_700_000L + i, 55.75, 37.61, alt, 3.0f, 5f)
        }
        val gain = XiaomiWorkoutParser.computeElevationGainMeters(climb)
        assertNotNull(gain)
        assertTrue("Expected realistic climb 18..30m, got $gain", gain!! in 18..30)
    }

    @Test
    fun whoopRealtimeImuDecoderParsesDynamicMotion() {
        val inner = ByteArray(84)
        val bb = ByteBuffer.wrap(inner).order(ByteOrder.LITTLE_ENDIAN)
        bb.put(0, WhoopCommands.PKT_REALTIME_IMU.toByte())
        bb.putInt(4, 1_797_800_000)
        // First 5 samples at rest (1g = 4096), next 5 samples jump to ~1.5g (6144) on Z axis
        for (i in 0 until 10) {
            bb.putShort(24 + 2 * i, 0)
            bb.putShort(24 + 2 * (10 + i), 0)
            bb.putShort(24 + 2 * (20 + i), if (i < 5) 4096 else 6144)
        }
        val imu = WhoopDecoders.parseRealtimeImu(inner)
        assertNotNull(imu)
        assertEquals(1_797_800_000L, imu!!.tsEpoch)
        assertEquals(0.5f, imu.dynamicMotionG, 0.02f)
    }

    @Test
    fun offlineJournalParserExtractsTimingAndIllness() {
        val ai = JournalAiService()
        val res = ai.parseOfflineRussianFallback("выпил кофе в 18:30, температура 38")
        assertTrue("Expected illness flag true", res.isIllness)
        val caf = res.factors.firstOrNull { it.key == "caffeine_late" }
        assertNotNull("Expected caffeine_late factor, got ${res.factors}", caf)
        assertEquals("18:30", caf!!.timeOfDay)
        assertTrue(res.factors.any { it.key == "illness" })
    }
}
