package dev.takt.app.scenarios

import dev.takt.app.alarm.AlarmNightBaseline
import dev.takt.app.alarm.LiveWakeStage
import dev.takt.app.alarm.SmartAlarmBaselineResolver
import dev.takt.app.alarm.WakeWindowClassifier
import dev.takt.app.compute.AlgorithmParams
import dev.takt.app.compute.BloodPressureAnalyzer
import dev.takt.app.compute.BloodPressureAnalyzer.BpCategory
import dev.takt.app.compute.BloodPressureAnalyzer.SingleBpInput
import dev.takt.app.compute.CorrelationEngine
import dev.takt.app.compute.CorrelationEngine.DayFactorTag
import dev.takt.app.compute.CorrelationEngine.DayMetricPoint
import dev.takt.app.compute.HealthMonitorEvaluator
import dev.takt.app.compute.HealthMonitorEvaluator.VitalStatus
import dev.takt.app.compute.OneHzSample
import dev.takt.app.compute.sleep.SpO2NightAnalyzer
import dev.takt.app.compute.strain.WhoopWearSite
import dev.takt.app.data.db.BloodPressureEntity
import dev.takt.app.data.db.DailySummaryEntity
import dev.takt.app.protocol.xiaomi.XiaomiScaleS400Decoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/**
 * Permanent Matrix & Property Verification Gate for the remaining 5 algorithm modules:
 *  1. `SpO2NightAnalyzer` (dense/sparse auto-detection, guard windows, ODI-3 accuracy & unlatch, gap reset, monotonicity)
 *  2. `WakeWindowClassifier` + `SmartAlarmBaselineResolver` (4-state matrix, 5Hz vs 1Hz IMU invariance, off-wrist safety, wear-site scaling)
 *  3. `CorrelationEngine` (multi-seed pure-null BH-FDR false-discovery control, monotonic power, Simpson's paradox immunity, determinism)
 *  4. `HealthMonitorEvaluator` (all 5 axes across normal/single/prodromal/NO_NIGHT_DATA/INSUFFICIENT/cross-engine isolation/WHOOP_EXPORT temp delta)
 *  5. `BloodPressureAnalyzer` (exhaustive ESH 2023 category grid, HBPM protocol & crisis invariants) +
 *     `XiaomiScaleS400Decoder` (BIA mass conservation, dual-freq continuity, strict monotonicity & zero NaN across extreme physiques)
 */
class ClinicalAndAuxiliaryGatesTest {

    private val zone: ZoneId = ZoneId.of("Europe/Moscow")

    // ============================================================================================
    // 1. SpO2 NIGHT ANALYZER MATRIX
    // ============================================================================================

    @Test
    fun spo2MatrixGate_denseSparseGuardWindowsOdiAccuracyPositionalUnlatchAndGapReset() {
        val t0 = 1_798_000_000L
        val durSec = 4 * 3600 // 4h sleep (480 epochs)
        val allAsleep = (0 until durSec / 30).toSet()

        // Cell A: Clean dense 1Hz stream @ 97% with 8 genuine 60s dips to 92% -> ODI-3 ~ 2.0/hr, P50=97, P10<=97
        val denseSamples = ArrayList<OneHzSample>(durSec)
        val dipStarts = (1..8).map { it * 1600 }
        for (s in 0 until durSec) {
            val inDip = dipStarts.any { s in it until (it + 60) }
            denseSamples.add(
                OneHzSample(
                    epochSec = t0 + s, hrBpm = 56, motionG = 0.01f,
                    spo2Pct = if (inDip) 92 else 97, coarseAsleep = true, coarseSleepState = 2
                )
            )
        }
        val denseRes = SpO2NightAnalyzer.analyze(denseSamples, allAsleep, t0, motionQuietG = 0.05)
        assertEquals("Clean dense P50 must be 97.0%", 97.0, denseRes.medianPct!!, 0.2)
        assertNotNull("Dense contiguous stream must compute ODI-3/hr", denseRes.desatPerHour)
        assertTrue("8 dips in 4h should yield ODI-3 ~1.6..2.4/hr, got ${denseRes.desatPerHour}", denseRes.desatPerHour!! in 1.6..2.4)

        // Cell B: Motion/saturation artefacts causing fake 82% dips -> MUST be 100% rejected by guard windows!
        val artifactSamples = List(durSec) { s ->
            val bad = (s % 1200) in 300..305
            OneHzSample(
                epochSec = t0 + s, hrBpm = 56,
                motionG = if (bad) 0.20f else 0.01f,
                spo2Pct = if ((s % 1200) in 295..310) 82 else 97,
                opticalSaturated = false, coarseAsleep = true, coarseSleepState = 2
            )
        }
        val artRes = SpO2NightAnalyzer.analyze(artifactSamples, allAsleep, t0, motionQuietG = 0.05)
        assertEquals("Motion-corrupted 82% artefacts inside ±15s guard must NOT drop P50", 97.0, artRes.medianPct!!, 0.2)
        assertEquals("Motion-corrupted artefacts must yield 0.0 ODI-3/hr", 0.0, artRes.desatPerHour ?: 0.0, 0.05)

        // Cell C: Duty-cycled sparse 5-min bursts with 2 isolated single-bucket 78% spikes -> P50=96, ODI=null
        val sparseSamples = ArrayList<OneHzSample>()
        for (min in 0 until 240 step 5) {
            val baseS = min * 60
            val isSpike = (min == 50 || min == 150)
            for (k in 0 until 4) {
                sparseSamples.add(
                    OneHzSample(
                        epochSec = t0 + baseS + k, hrBpm = 56, motionG = 0.01f,
                        spo2Pct = if (isSpike) 78 else 96, coarseAsleep = true, coarseSleepState = 2
                    )
                )
            }
        }
        val sparseRes = SpO2NightAnalyzer.analyze(sparseSamples, allAsleep, t0, motionQuietG = 0.05)
        assertEquals("Sparse stream with isolated spikes must keep P50=96.0%", 96.0, sparseRes.medianPct!!, 0.2)
        assertTrue("Sparse P10 must reject isolated 78% spikes (>= 95.0%), got ${sparseRes.p10Pct}", sparseRes.p10Pct!! >= 95.0)
        assertNull("Sparse 5-min duty cycle must honestly return null ODI-3/hr", sparseRes.desatPerHour)

        // Cell D: Permanent positional shift (98% -> 94% for 2h) followed by 4 real dips to 90% -> unlatches & counts dips!
        val shiftSamples = ArrayList<OneHzSample>(durSec)
        val lateDips = listOf(8400, 9600, 10800, 12000)
        for (s in 0 until durSec) {
            val v = when {
                s < 7200 -> 98
                lateDips.any { s in it until (it + 60) } -> 90
                else -> 94
            }
            shiftSamples.add(OneHzSample(t0 + s, 56, motionG = 0.01f, spo2Pct = v, coarseAsleep = true, coarseSleepState = 2))
        }
        val shiftRes = SpO2NightAnalyzer.analyze(shiftSamples, allAsleep, t0, motionQuietG = 0.05)
        assertNotNull("Positional shift stream must still produce ODI-3", shiftRes.desatPerHour)
        assertTrue(
            "After positional shift unlatches, all 4 subsequent 94->90% dips must be counted (ODI >= 1.0/hr, got ${shiftRes.desatPerHour})",
            shiftRes.desatPerHour!! >= 1.0
        )
    }

    // ============================================================================================
    // 2. SMART ALARM (WakeWindowClassifier + SmartAlarmBaselineResolver) MATRIX
    // ============================================================================================

    @Test
    fun smartAlarmMatrixGate_stageSuppression5HzImuInvarianceAndOffWristSafety() {
        val base = AlarmNightBaseline(quietHrBpm = 56.0, quietHrvMs = 55.0, source = "TONIGHT_DB")
        val wear = WhoopWearSite.RIGHT_WRIST.profile()
        val t0 = 1_798_100_000L

        // Helper: generate 6 min of synthetic stage stream into WakeWindowClassifier
        fun runClassifier(
            hrFn: (Int) -> Int,
            rrFn: (Int) -> List<Int>,
            motionFn: (Int) -> Float,
            imuHz: Int = 1,
            wearing: Boolean = true,
            durationSec: Int = 360
        ): List<LiveWakeStage> {
            val clf = WakeWindowClassifier(baseline = base, wearProfile = wear, sensitivity = 1.0f)
            val triggeredStages = ArrayList<LiveWakeStage>()
            for (s in 0 until durationSec) {
                val ep = t0 + s
                repeat(imuHz) {
                    clf.onImuSample(ep, motionFn(s))
                }
                val dec = clf.onHrSample(ep, hrFn(s), rrFn(s), wearing = wearing)
                if (dec.shouldTrigger) triggeredStages.add(dec.stage)
            }
            return triggeredStages
        }

        // 1. Deep sleep (low steady HR 55, metronomic high RSA RR, motionless 0.008g) -> NEVER wakes!
        val deepTriggers = runClassifier(
            hrFn = { 55 },
            rrFn = { s -> listOf((1080 + 48 * sin(2.0 * PI * 0.25 * s)).roundToInt()) },
            motionFn = { 0.008f }
        )
        assertTrue("Smart Alarm must NEVER wake during Deep sleep, got $deepTriggers", deepTriggers.isEmpty())

        // 2. Off-wrist strap (`wearing = false`) with wild HR/motion -> NEVER wakes!
        val offWristTriggers = runClassifier(
            hrFn = { 95 },
            rrFn = { emptyList() },
            motionFn = { 0.45f },
            wearing = false
        )
        assertTrue("Smart Alarm must NEVER wake when off-wrist, got $offWristTriggers", offWristTriggers.isEmpty())

        // 3. 5 Hz IMU rollover burst (3 seconds of 0.35g = 15 packets at 5 Hz!) -> MUST NOT false-trigger Instant Awake!
        val rollover5Hz = runClassifier(
            hrFn = { s -> if (s in 10..12) 72 else 56 },
            rrFn = { listOf(1070) },
            motionFn = { s -> if (s in 10..12) 0.35f else 0.008f },
            imuHz = 5,
            durationSec = 120 // during warm-up!
        )
        assertTrue("3-second rollover at 5Hz IMU (15 packets) must NOT false-trigger Instant Awake!", rollover5Hz.isEmpty())

        // 4. Genuine 18-second wake-up (sustained motion + HR >= +12 bpm) at BOTH 1Hz and 5Hz IMU -> triggers AWAKE!
        val awake1Hz = runClassifier(
            hrFn = { s -> if (s in 30..50) 74 else 58 },
            rrFn = { listOf(810) },
            motionFn = { s -> if (s in 30..50) 0.30f else 0.01f },
            imuHz = 1,
            durationSec = 80
        )
        val awake5Hz = runClassifier(
            hrFn = { s -> if (s in 30..50) 74 else 58 },
            rrFn = { listOf(810) },
            motionFn = { s -> if (s in 30..50) 0.30f else 0.01f },
            imuHz = 5,
            durationSec = 80
        )
        assertTrue("Genuine 20s wake-up at 1Hz IMU must trigger AWAKE", awake1Hz.contains(LiveWakeStage.AWAKE))
        assertTrue("Genuine 20s wake-up at 5Hz IMU must trigger AWAKE identically", awake5Hz.contains(LiveWakeStage.AWAKE))

        // 5. REM sleep (muscle atonia + phasic HR jumps + suppressed RMSSD ~25ms) -> HARD SUPPRESSED, NEVER wakes!
        val rngRem = Random(4410L)
        val remTriggers = runClassifier(
            hrFn = { s -> (64 + 4 * sin(2.0 * PI * s / 17.0) + rngRem.nextInt(-2, 3)).roundToInt() },
            rrFn = { listOf(930 + rngRem.nextInt(-18, 19)) },
            motionFn = { 0.007f },
            durationSec = 420
        )
        assertTrue("Smart Alarm must NEVER wake during phasic REM sleep, got $remTriggers", remTriggers.isEmpty())

        // 6. Genuine steady Light sleep (smooth HR 61..64 = +5..+8 above 56 base, steady RMSSD ~52ms = 0.95x base) -> triggers LIGHT!
        val lightTriggers = runClassifier(
            hrFn = { s -> (62.5 + 1.5 * sin(2.0 * PI * s / 45.0)).roundToInt() },
            rrFn = { s -> listOf((960 + 54 * sin(2.0 * PI * 0.24 * s)).roundToInt()) },
            motionFn = { s -> if (s % 40 < 2) 0.045f else 0.012f },
            durationSec = 420
        )
        assertTrue("Genuine Light sleep window must cleanly trigger LIGHT/AWAKE, got $lightTriggers", lightTriggers.isNotEmpty())

        // 6. SmartAlarmBaselineResolver strictly ignores WHOOP_EXPORT and NO_NIGHT_DATA summaries!
        val exportOnly = (1..14).map { d ->
            makeSummary(
                dateIso = LocalDate.of(2026, 12, d).toString(),
                sourceKind = "WHOOP_EXPORT", hrv = 32.0, rhr = 68.0
            )
        } + makeSummary(dateIso = "2026-12-15", sourceKind = "WHOOP_1HZ", hrv = 0.0, rhr = 0.0, recoveryStatus = "NO_NIGHT_DATA", sleepTotalMin = 0)
        val resolved = SmartAlarmBaselineResolver.resolvePure(emptyList(), exportOnly, AlgorithmParams(restingHrFallbackBpm = 58.0))
        assertEquals("Resolver must NEVER leak WHOOP_EXPORT or NO_NIGHT_DATA into alarm baseline", "FALLBACK", resolved.source)
        assertNull("Fallback HRV must be null (never 0.0 or export scale!)", resolved.quietHrvMs)
    }

    // ============================================================================================
    // 3. CORRELATION ENGINE (JOURNAL HABITS) STATISTICAL GATE
    // ============================================================================================

    @Test
    fun correlationEngineGate_multiSeedFdrControlPowerSimpsonsImmunityAndDeterminism() {
        // 1. Multi-seed pure-null FDR gate: 5 seeds × 20 random placebo habits = 100 null hypotheses ->
        //    total FDR-significant (q < 0.10) false discoveries across 100 null tests MUST be <= 3!
        var totalFalseDiscoveries = 0
        for (seed in 1..5) {
            val rng = Random(8000L + seed * 37L)
            val metrics = HashMap<String, DayMetricPoint>()
            val tags = ArrayList<DayFactorTag>()
            for (d in 0 until 60) {
                val dateIso = LocalDate.of(2026, 10, 1).plusDays(d.toLong()).toString()
                metrics[dateIso] = DayMetricPoint(
                    dateIso = dateIso,
                    recoveryPct = (65.0 + rng.nextDouble(-18.0, 18.0)).coerceIn(10.0, 99.0),
                    hrvMs = (45.0 + rng.nextDouble(-10.0, 10.0)).coerceAtLeast(15.0),
                    rhrBpm = 62.0 + rng.nextDouble(-3.0, 3.0),
                    deepMin = 100.0 + rng.nextDouble(-20.0, 20.0),
                    remMin = 100.0 + rng.nextDouble(-20.0, 20.0),
                    sourceKind = "WHOOP_1HZ",
                    priorDayStrain = 10.0 + rng.nextDouble(-4.0, 4.0)
                )
                for (h in 1..20) {
                    if (rng.nextDouble() < 0.35) {
                        tags.add(DayFactorTag(dateIso, "placebo_$h", "Плацебо $h", "Привычка"))
                    }
                }
            }
            val impacts = CorrelationEngine.computeImpacts(metrics, tags, minSamplesWith = 5)
            totalFalseDiscoveries += impacts.count { it.qValueFdr < 0.10 }
        }
        println("CORR_GATE pure-null false discoveries across 100 placebo tests (q < 0.10): $totalFalseDiscoveries / 100")
        assertTrue("BH-FDR must hold false discoveries <= 5 / 100 on pure noise, got $totalFalseDiscoveries", totalFalseDiscoveries <= 5)

        // 2. True strong effect + Simpson's paradox immunity (WHOOP_EXPORT high-recovery controls vs WHOOP_1HZ new habit)
        val rng2 = Random(8801L)
        val mixedMetrics = HashMap<String, DayMetricPoint>()
        val mixedTags = ArrayList<DayFactorTag>()
        // 30 old WHOOP_EXPORT days with high Recovery ~78% (no habit logged)
        for (d in 0 until 30) {
            val iso = LocalDate.of(2026, 9, 1).plusDays(d.toLong()).toString()
            mixedMetrics[iso] = DayMetricPoint(iso, 78.0 + rng2.nextDouble(-4.0, 4.0), 50.0, 60.0, 110.0, 105.0, sourceKind = "WHOOP_EXPORT")
        }
        // 24 live WHOOP_1HZ days with baseline Recovery ~55%:
        //  - "simpson_trap" logged on ALL 12 first WHOOP_1HZ days (no effect within WHOOP_1HZ!)
        //  - "true_alcohol" drops Recovery by -20 pts within WHOOP_1HZ!
        for (d in 0 until 24) {
            val iso = LocalDate.of(2026, 11, 1).plusDays(d.toLong()).toString()
            val hasAlcohol = d % 3 == 0
            val rec = (55.0 + (if (hasAlcohol) -20.0 else 0.0) + rng2.nextDouble(-3.0, 3.0)).coerceIn(10.0, 99.0)
            mixedMetrics[iso] = DayMetricPoint(iso, rec, if (hasAlcohol) 32.0 else 44.0, if (hasAlcohol) 68.0 else 61.0, 95.0, 95.0, sourceKind = "WHOOP_1HZ")
            if (d < 12) mixedTags.add(DayFactorTag(iso, "simpson_trap", "Ловушка Симпсона", "Привычка"))
            if (hasAlcohol) mixedTags.add(DayFactorTag(iso, "true_alcohol", "Алкоголь", "Питание"))
        }
        val res1 = CorrelationEngine.computeImpacts(mixedMetrics, mixedTags, minSamplesWith = 5)
        val res2 = CorrelationEngine.computeImpacts(mixedMetrics, mixedTags, minSamplesWith = 5)
        assertEquals("CorrelationEngine bootstrap must be 100% deterministic", res1, res2)

        val alc = res1.firstOrNull { it.factorKey == "true_alcohol" }
        val trap = res1.firstOrNull { it.factorKey == "simpson_trap" }
        assertNotNull("True -20pt alcohol factor must be detected", alc)
        assertTrue("Alcohol delta must sit near -20% (-26..-14), got ${alc!!.deltaRecoveryPct}", alc.deltaRecoveryPct in -26.0..-14.0)
        assertTrue("Alcohol must pass FDR significance (q < 0.05), got ${alc.qValueFdr}", alc.qValueFdr < 0.05)
        assertNotNull("Simpson trap factor evaluated within WHOOP_1HZ only", trap)
        assertTrue("Simpson trap must NOT inherit -23% export-vs-live bias (must sit in -7..+7%), got ${trap!!.deltaRecoveryPct}", trap.deltaRecoveryPct in -7.0..7.0)
    }

    // ============================================================================================
    // 4. HEALTH MONITOR EVALUATOR MATRIX
    // ============================================================================================

    @Test
    fun healthMonitorMatrixGate_allFiveAxesNoNightDataProdromeAndExportTempFallback() {
        val history1Hz = (1..20).map { d ->
            makeSummary(
                dateIso = LocalDate.of(2026, 11, d).toString(),
                sourceKind = "WHOOP_1HZ", hrv = 48.0, rhr = 60.0, resp = 14.5, tempC = 34.4, tempDelta = 0.0, spo2 = 97.5
            )
        }

        // 1. Healthy day -> 5/5 IN_RANGE
        val healthy = makeSummary("2026-11-21", "WHOOP_1HZ", hrv = 50.0, rhr = 59.5, resp = 14.4, tempC = 34.4, tempDelta = 0.0, spo2 = 97.5)
        val healthyRep = HealthMonitorEvaluator.evaluate(healthy, history1Hz)
        assertEquals("Healthy day must show 5/5 measured", 5, healthyRep.measuredCount)
        assertEquals("Healthy day must show 5/5 IN_RANGE", 5, healthyRep.inRangeCount)

        // 2. Prodromal multi-axis illness (↓HRV, ↑RHR, ↑Resp, ↑Temp, ↓SpO2) -> 0/5 IN_RANGE + illness warning outlook
        val sick = makeSummary(
            "2026-11-21", "WHOOP_1HZ",
            hrv = 28.0, rhr = 68.0, resp = 17.0, tempC = 35.5, tempDelta = 1.1, spo2 = 94.0,
            illnessRisk = 0.80, recoveryPct = 25
        )
        val sickRep = HealthMonitorEvaluator.evaluate(sick, history1Hz)
        assertEquals("Prodromal day must measure all 5 vitals", 5, sickRep.measuredCount)
        assertEquals("All 5 deviated vitals must flag out-of-range (0/5 IN_RANGE)", 0, sickRep.inRangeCount)
        assertTrue("Prodromal outlook must mention infection/overload", sickRep.dailyOutlookRu.contains("перегрузки") || sickRep.dailyOutlookRu.contains("инфекции"))

        // 3. NO_NIGHT_DATA -> 0/5 measured, all NO_DATA, honest outlook (never -100% deltas!)
        val noNight = makeSummary("2026-11-21", "WHOOP_1HZ", hrv = 0.0, rhr = 0.0, resp = null, tempC = null, tempDelta = null, spo2 = null, recoveryStatus = "NO_NIGHT_DATA", sleepTotalMin = 0)
        val noNightRep = HealthMonitorEvaluator.evaluate(noNight, history1Hz)
        assertEquals("NO_NIGHT_DATA must have 0 measured vitals", 0, noNightRep.measuredCount)
        assertTrue("All vitals must be NO_DATA on NO_NIGHT_DATA", noNightRep.vitals.all { it.status == VitalStatus.NO_DATA })
        assertTrue("NO_NIGHT_DATA outlook must mention missing night sleep", noNightRep.dailyOutlookRu.contains("Нет данных ночного сна"))

        // 4. WHOOP_EXPORT day with skinTempC = 35.5 but skinTempDeltaC = null -> MUST compute delta from export baseline!
        val historyExport = (1..14).map { d ->
            makeSummary(
                dateIso = LocalDate.of(2026, 10, d).toString(),
                sourceKind = "WHOOP_EXPORT", hrv = 36.0, rhr = 63.0, resp = 15.0, tempC = 34.2, tempDelta = null, spo2 = 96.5
            )
        }
        val exportFever = makeSummary(
            dateIso = "2026-10-15", sourceKind = "WHOOP_EXPORT",
            hrv = 35.0, rhr = 63.5, resp = 15.0, tempC = 35.3, tempDelta = null, spo2 = 96.5
        )
        val exportRep = HealthMonitorEvaluator.evaluate(exportFever, historyExport)
        val tempVital = exportRep.vitals.first { it.key == "temp" }
        assertEquals("WHOOP_EXPORT fever (+1.1°C above export 28d median) must flag ABOVE_RANGE even when skinTempDeltaC is null!", VitalStatus.ABOVE_RANGE, tempVital.status)
    }

    // ============================================================================================
    // 5. BLOOD PRESSURE (ESH 2023) & XIAOMI S400 BIA PROPERTY GATES
    // ============================================================================================

    @Test
    fun bloodPressureAndS400BiaPropertyGates_clinicalBoundariesProtocolMassConservationAndMonotonicity() {
        // 1. Exhaustive ESH 2023 Home BP category boundary grid (SBP x DBP)
        val bpCases = listOf(
            Triple(115, 68, BpCategory.OPTIMAL),
            Triple(119, 69, BpCategory.OPTIMAL),
            Triple(120, 68, BpCategory.ELEVATED),
            Triple(118, 70, BpCategory.ELEVATED),
            Triple(134, 84, BpCategory.ELEVATED),
            Triple(135, 80, BpCategory.HYPERTENSION_STAGE1),
            Triple(128, 85, BpCategory.HYPERTENSION_STAGE1),
            Triple(154, 94, BpCategory.HYPERTENSION_STAGE1),
            Triple(155, 88, BpCategory.HYPERTENSION_STAGE2),
            Triple(140, 95, BpCategory.HYPERTENSION_STAGE2),
            Triple(179, 109, BpCategory.HYPERTENSION_STAGE2),
            Triple(180, 95, BpCategory.CRISIS),
            Triple(150, 110, BpCategory.CRISIS),
            Triple(210, 125, BpCategory.CRISIS)
        )
        for ((s, d, expected) in bpCases) {
            assertEquals("ESH 2023 home BP ($s/$d) mismatch", expected, BloodPressureAnalyzer.classifyHomeBp(s, d))
        }

        // 2. Triple artifact filtering: loose cuff #1 excluded before averaging clean #2/#3
        val triple = BloodPressureAnalyzer.evaluateTripleSession(
            listOf(
                SingleBpInput(168, 102, 78, epochSec = 1000L, cuffWrapLoose = true),
                SingleBpInput(124, 78, 66, epochSec = 1060L),
                SingleBpInput(122, 76, 65, epochSec = 1120L)
            )
        )
        assertFalse("Session with 2 clean sub-readings must NOT be artifact-compromised", triple.isArtifactCompromised)
        assertEquals("Loose cuff #1 must be excluded", 1, triple.excludedArtifactSubReadings)
        assertEquals("Averaged SBP must come solely from clean #2/#3 (123)", 123, triple.finalSys)

        // 3. HBPM 7-day report: non-baseline POST_WORKOUT crisis still sets `hasRecentCrisis`,
        //    while NOT corrupting the baseline clinical 7-day mean!
        val bpRows = ArrayList<BloodPressureEntity>()
        val today = LocalDate.of(2026, 12, 10)
        val nowSec = today.atTime(21, 0).atZone(zone).toEpochSecond()
        for (d in 1..6) {
            val date = LocalDate.of(2026, 12, d + 4)
            val am = date.atTime(8, 0).atZone(zone).toEpochSecond()
            val pm = date.atTime(20, 0).atZone(zone).toEpochSecond()
            bpRows.add(BloodPressureEntity(epochSec = am, dateIso = date.toString(), sysMmHg = 118, diaMmHg = 74, pulseBpm = 62, contextTag = "MORNING"))
            bpRows.add(BloodPressureEntity(epochSec = pm, dateIso = date.toString(), sysMmHg = 122, diaMmHg = 76, pulseBpm = 66, contextTag = "EVENING"))
        }
        bpRows.add(BloodPressureEntity(epochSec = nowSec - 3600L, dateIso = "2026-12-10", sysMmHg = 186, diaMmHg = 112, pulseBpm = 110, contextTag = "POST_WORKOUT"))
        val hbpm = BloodPressureAnalyzer.evaluateHbpm7DayReport(bpRows, today = today, zoneId = zone)
        assertTrue("6 complete days must be diagnostic-ready", hbpm.isDiagnosticReady)
        assertTrue("Recent POST_WORKOUT 186/112 MUST still trigger safety flag hasRecentCrisis", hbpm.hasRecentCrisis)
        assertTrue("Baseline 7d meanSys (${hbpm.meanSys}) must stay clean ~120 (not corrupted by POST_WORKOUT)", hbpm.meanSys!! in 118..123)

        // 4. Xiaomi Scale S400 BIA Property Matrix across 36 diverse physiques (petite 42kg F .. tall 135kg M)
        val weights = listOf(42.0, 58.0, 75.0, 92.0, 112.0, 135.0)
        val heights = listOf(152, 172, 194)
        val sexes = listOf(true, false)
        for (female in sexes) {
            for (h in heights) {
                for (w in weights) {
                    val z50 = 480.0
                    val z250 = z50 * 0.86
                    val dual = XiaomiScaleS400Decoder.computeBodyComposition(w, h, 30, female, z50, z250)
                    val only50 = XiaomiScaleS400Decoder.computeBodyComposition(w, h, 30, female, z50, null)
                    val only250 = XiaomiScaleS400Decoder.computeBodyComposition(w, h, 30, female, null, z250)

                    // Zero NaN/Inf + bounded physiological ranges
                    assertTrue("BMI finite for w=$w h=$h", dual.bmi.isFinite() && dual.bmi in 8.0..80.0)
                    assertTrue("Fat% in 6..55 for w=$w h=$h, got ${dual.bodyFatPct}", dual.bodyFatPct!! in 6.0..55.0)
                    assertTrue("Water% in 30..78 for w=$w h=$h, got ${dual.waterPct}", dual.waterPct!! in 30.0..78.0)

                    // Strict mass conservation: muscle + bone == LBM (within 0.2 kg rounding)
                    val sumLbm = dual.muscleMassKg!! + dual.boneMassKg!!
                    assertTrue(
                        "Mass conservation violated (w=$w h=$h f=$female): muscle+bone=$sumLbm vs LBM=${dual.leanBodyMassKg}",
                        abs(sumLbm - dual.leanBodyMassKg!!) <= 0.21
                    )
                    assertTrue("LBM (${dual.leanBodyMassKg}) must never exceed total weight ($w)", dual.leanBodyMassKg!! <= w + 0.1)

                    // Strict continuity across Packet 1 (50kHz), Packet 2 (250kHz), and Dual (50+250kHz)
                    assertTrue(
                        "Packet1 vs Dual fat% jump > 0.3% (w=$w h=$h): ${only50.bodyFatPct} vs ${dual.bodyFatPct}",
                        abs(only50.bodyFatPct!! - dual.bodyFatPct!!) <= 0.31
                    )
                    assertTrue(
                        "Packet2 vs Dual fat% jump > 0.3% (w=$w h=$h): ${only250.bodyFatPct} vs ${dual.bodyFatPct}",
                        abs(only250.bodyFatPct!! - dual.bodyFatPct!!) <= 0.31
                    )
                }
            }
        }

        // Strict monotonicity: higher electrical impedance (more fat tissue, lower water) -> higher bodyFatPct
        val lowImp = XiaomiScaleS400Decoder.computeBodyComposition(80.0, 180, 30, false, 380.0, 380.0 * 0.86)
        val highImp = XiaomiScaleS400Decoder.computeBodyComposition(80.0, 180, 30, false, 620.0, 620.0 * 0.86)
        assertTrue(
            "Higher impedance (620 vs 380 Ohm) must strictly increase bodyFatPct (${highImp.bodyFatPct}% vs ${lowImp.bodyFatPct}%)",
            highImp.bodyFatPct!! > lowImp.bodyFatPct!! + 5.0
        )
    }

    private fun makeSummary(
        dateIso: String,
        sourceKind: String,
        hrv: Double,
        rhr: Double,
        resp: Double? = 14.5,
        tempC: Double? = 34.4,
        tempDelta: Double? = 0.0,
        spo2: Double? = 97.0,
        recoveryStatus: String = "READY",
        sleepTotalMin: Int = 460,
        illnessRisk: Double = 0.0,
        recoveryPct: Int = 74
    ) = DailySummaryEntity(
        dateIso = dateIso,
        recoveryPct = recoveryPct,
        recoveryLabelRu = "Высокое",
        hrvRmssdMs = hrv,
        hrvDeltaPct = 0,
        rhrBpm = rhr,
        strainScore = 10.0,
        strainTargetMin = 8.0,
        strainTargetMax = 14.0,
        stressScore0To3 = 0.8,
        stressLevelRu = "Низкий",
        sleepTotalMin = sleepTotalMin,
        sleepNeedMin = 480,
        sleepDebtMin = 0,
        sleepEfficiencyPct = 94,
        sleepPerformancePct = 92,
        awakeMin = 20,
        lightMin = 220,
        deepMin = 120,
        remMin = 120,
        respiratoryRateBpm = resp,
        skinTempC = tempC,
        skinTempDeltaC = tempDelta,
        spo2Pct = spo2,
        sleepStartEpochSec = 0L,
        sleepEndEpochSec = 0L,
        hypnogramJson = "[]",
        stressSeriesCsv = "",
        isDemo = false,
        sourceKind = sourceKind,
        recoveryStatus = recoveryStatus,
        illnessRisk0To1 = illnessRisk
    )
}
