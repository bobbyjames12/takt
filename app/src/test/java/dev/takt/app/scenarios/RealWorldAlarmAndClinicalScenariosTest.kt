package dev.takt.app.scenarios

import dev.takt.app.alarm.AlarmNightBaseline
import dev.takt.app.alarm.LiveWakeStage
import dev.takt.app.alarm.SmartAlarmBaselineResolver
import dev.takt.app.alarm.SmartAlarmScheduler
import dev.takt.app.alarm.WakeWindowClassifier
import dev.takt.app.compute.AlgorithmParams
import dev.takt.app.compute.BloodPressureAnalyzer
import dev.takt.app.compute.CorrelationEngine
import dev.takt.app.compute.EvidenceTier
import dev.takt.app.compute.strain.WhoopWearSite
import dev.takt.app.data.db.BloodPressureEntity
import dev.takt.app.data.db.SmartAlarmEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/**
 * End-to-end real-world Smart Alarm, Correlation Engine, and Clinical HBPM scenario tests:
 *  - [WakeWindowClassifier] (4-min warm-up, Deep & REM suppression, post-REM Light wake, 45s awake safety, off-wrist)
 *  - [SmartAlarmBaselineResolver.resolvePure] (Priority 1 fever TONIGHT_DB, Priority 2 WHOOP_1HZ_14D, Priority 3 FALLBACK)
 *  - [SmartAlarmScheduler.computeWindowEndEpochSec] (daytime + midnight-crossing before & after 00:00)
 *  - [CorrelationEngine] (minSamples=5, noise->PRELIMINARY, 20-placebo BH-FDR, Theil-Sen strain confounding, engine stratification, Welch p-value)
 *  - [BloodPressureAnalyzer] (cuff-loose/movement exclusion, 7d HBPM context/artifact gating + safety preservation, slot-balanced anxiety cluster, fresh vs continuous Day-1, diagnostic readiness)
 */
class RealWorldAlarmAndClinicalScenariosTest {

    // ============================================================================================
    // 1. SMART ALARM SCENARIOS
    // ============================================================================================

    @Test
    fun wakeWindowClassifier_holdsDuring4MinWarmupThenWakesOnConfirmedLightSleep() {
        val t0 = RealisticTelemetryFixtures.DEFAULT_DAY_START_SEC - 1800L
        val baseline = AlarmNightBaseline(quietHrBpm = 56.0, quietHrvMs = 64.0, source = "TONIGHT_DB")
        val classifier = WakeWindowClassifier(
            baseline = baseline,
            wearProfile = WhoopWearSite.RIGHT_WRIST.profile(),
            sensitivity = 1.0f,
            windowDeadlineEpochSec = t0 + 1800L
        )

        var triggeredAtSec: Int? = null
        var triggerStage: LiveWakeStage? = null
        var triggerReason: String? = null

        // Feed 360 s of steady Light sleep (HR ~61 = +5 bpm, gentle hrStd ~1.4, RMSSD ~60 ms ~0.94x baseline, quiet motion)
        val rng = Random(5101L)
        var tBeatMs = t0 * 1000L
        for (s in 0 until 360) {
            val ep = t0 + s
            val hr = (61.0 + 1.8 * sin(2.0 * PI * s / 35.0) + (rng.nextDouble() - 0.5) * 0.6).roundToInt()
            val rrList = ArrayList<Int>(2)
            while (tBeatMs < (ep + 1) * 1000L) {
                val meanRr = 60_000.0 / hr
                val rr = (meanRr + 56.0 * sin(2.0 * PI * 0.24 * (tBeatMs - t0 * 1000L) / 1000.0)).roundToInt()
                rrList.add(rr)
                tBeatMs += rr.toLong()
            }
            classifier.onImuSample(ep, 0.015f)
            val decision = classifier.onHrSample(ep, hr, rrList, wearing = true)

            if (s < 240) {
                assertFalse("Must NOT trigger Light sleep during 4-minute warm-up (sec=$s)", decision.shouldTrigger)
                assertEquals(LiveWakeStage.WARMING_UP, decision.stage)
            } else if (decision.shouldTrigger && triggeredAtSec == null) {
                triggeredAtSec = s
                triggerStage = decision.stage
                triggerReason = decision.reasonRu
            }
        }

        assertNotNull("Confirmed steady Light sleep after 4-min warm-up must trigger wake", triggeredAtSec)
        assertTrue("Trigger should occur after >= 240 s warm-up + confirmation ticks, got ${triggeredAtSec}s", triggeredAtSec!! in 255..330)
        assertEquals(LiveWakeStage.LIGHT, triggerStage)
        assertNotNull(triggerReason)
    }

    @Test
    fun wakeWindowClassifier_suppressesDeepAndRemThenTriggersOnPostRemLightTransition() {
        val t0 = RealisticTelemetryFixtures.DEFAULT_DAY_START_SEC - 1800L
        val baseline = AlarmNightBaseline(quietHrBpm = 58.0, quietHrvMs = 60.0, source = "TONIGHT_DB")
        val wearProfile = WhoopWearSite.RIGHT_WRIST.profile()
        val motionThr = wearProfile.smartAlarmMotionThresholdG.toFloat() // 0.065f
        val classifier = WakeWindowClassifier(
            baseline = baseline,
            wearProfile = wearProfile,
            sensitivity = 1.0f,
            windowDeadlineEpochSec = t0 + 1800L
        )

        val rng = Random(5102L)
        var tBeatMs = t0 * 1000L
        var sawDeep = false
        var sawRem = false
        var wokeStage: LiveWakeStage? = null
        var wokeReason: String? = null
        var wokeAtSec: Int? = null

        // Phase 1 (0..329s): Deep SWS (motionless, low stable HR 56, metronomic 0.25 Hz RSA -> RMSSD ~82 ms > 1.12x60)
        // Phase 2 (330..689s): REM (muscle atonia 0.006g, phasic HR swings + high diffMean, LF-dominant / depressed RMSSD ~35 ms)
        // Phase 3 (690..870s): Post-REM Light micro-arousal transition (motionFrac30 ~ 0.23, HR +5 bpm, Light pattern)
        for (s in 0 until 870) {
            val ep = t0 + s
            val phase = when {
                s < 330 -> 0 // DEEP
                s < 690 -> 1 // REM
                else -> 2    // POST-REM LIGHT MICRO-AROUSAL
            }

            val hr = when (phase) {
                0 -> 56 + if (s % 40 == 0) 1 else 0
                1 -> {
                    // Phasic irregular REM HR fluctuations (high hrDiffMean >= 2.0, hrStd >= 3.5)
                    val burst = if (s % 2 == 0) 3 else -2
                    val wave = (4.0 * sin(2.0 * PI * s / 22.0)).roundToInt()
                    (62 + burst + wave).coerceIn(55, 76)
                }
                else -> (63 + (1.5 * sin(2.0 * PI * s / 30.0)).roundToInt())
            }

            val motion = when (phase) {
                0 -> 0.006f
                1 -> 0.006f // REM muscle atonia!
                else -> if (s % 4 == 0) motionThr * 1.35f else 0.015f // 25% of 30s window above motionThr -> micro-arousal!
            }

            val rrList = ArrayList<Int>(2)
            while (tBeatMs < (ep + 1) * 1000L) {
                val relSec = (tBeatMs - t0 * 1000L) / 1000.0
                val meanRr = 60_000.0 / hr
                val rr = when (phase) {
                    0 -> (meanRr + 82.0 * sin(2.0 * PI * 0.25 * relSec)).roundToInt()
                    1 -> (meanRr + 55.0 * sin(2.0 * PI * 0.075 * relSec) + (rng.nextDouble() - 0.5) * 24.0).roundToInt()
                    else -> (meanRr + 52.0 * sin(2.0 * PI * 0.24 * relSec)).roundToInt()
                }.coerceIn(400, 1600)
                rrList.add(rr)
                tBeatMs += rr.toLong()
            }

            classifier.onImuSample(ep, motion)
            val d = classifier.onHrSample(ep, hr, rrList, wearing = true)

            when (phase) {
                0 -> {
                    assertFalse("MUST hard-suppress alarm during Deep sleep (sec=$s)", d.shouldTrigger)
                    if (d.stage == LiveWakeStage.DEEP) sawDeep = true
                }
                1 -> {
                    assertFalse("MUST hard-suppress alarm during REM sleep (sec=$s, stage=${d.stage})", d.shouldTrigger)
                    if (d.stage == LiveWakeStage.REM) sawRem = true
                }
                2 -> {
                    if (d.shouldTrigger && wokeAtSec == null) {
                        wokeAtSec = s
                        wokeStage = d.stage
                        wokeReason = d.reasonRu
                    }
                }
            }
        }

        assertTrue("Classifier must recognize Deep phase during SWS", sawDeep)
        assertTrue("Classifier must recognize REM phase during phasic atonic REM", sawRem)
        assertNotNull("Classifier must wake on post-REM Light micro-arousal transition", wokeAtSec)
        assertEquals(LiveWakeStage.LIGHT, wokeStage)
        assertTrue("Post-REM wake reason should note REM transition, got '$wokeReason'", wokeReason?.contains("REM") == true)
    }

    @Test
    fun wakeWindowClassifier_instantAwakeSafetyTriggersAt45sAndOffWristPausesEvaluation() {
        val t0 = RealisticTelemetryFixtures.DEFAULT_DAY_START_SEC - 1800L
        val baseline = AlarmNightBaseline(quietHrBpm = 56.0, quietHrvMs = 62.0, source = "TONIGHT_DB")
        val wearProfile = WhoopWearSite.RIGHT_WRIST.profile()

        // Part A: Instant Awake Safety at 45s (user gets up during warm-up -> strong movement + HR >= +10 bpm for 15/20s)
        val awakeClassifier = WakeWindowClassifier(baseline, wearProfile, sensitivity = 1.0f, windowDeadlineEpochSec = t0 + 1800L)
        var instantWakeSec: Int? = null
        var instantStage: LiveWakeStage? = null
        for (s in 0 until 60) {
            val ep = t0 + s
            val gettingUp = s >= 25
            val mot = if (gettingUp) (wearProfile.smartAlarmMotionThresholdG * 2.8).toFloat() else 0.01f
            val hr = if (gettingUp) 72 else 58
            awakeClassifier.onImuSample(ep, mot)
            val d = awakeClassifier.onHrSample(ep, hr, listOf((60_000.0 / hr).roundToInt()), wearing = true)
            if (d.shouldTrigger && instantWakeSec == null) {
                instantWakeSec = s
                instantStage = d.stage
            }
        }
        assertNotNull("Instant Awake Safety must trigger when user gets out of bed inside warm-up", instantWakeSec)
        assertTrue("Instant Awake Safety should fire ~39..50s (well before 240s warm-up), got ${instantWakeSec}s", instantWakeSec!! in 35..55)
        assertEquals(LiveWakeStage.AWAKE, instantStage)

        // Part B: Off-wrist pause (`wearing = false`) MUST never trigger even across 6 minutes of strong motion / HR
        val offWristClassifier = WakeWindowClassifier(baseline, wearProfile, sensitivity = 1.0f, windowDeadlineEpochSec = t0 + 1800L)
        for (s in 0 until 360) {
            val ep = t0 + s
            offWristClassifier.onImuSample(ep, 0.30f)
            val d = offWristClassifier.onHrSample(ep, 75, listOf(800), wearing = false)
            assertFalse("Off-wrist (wearing=false) must NEVER trigger alarm (sec=$s)", d.shouldTrigger)
        }
    }

    @Test
    fun smartAlarmBaselineResolver_respects3TierHierarchyAndAdaptsToFeverNight() {
        val params = AlgorithmParams(restingHrFallbackBpm = 58.0, wearSite = WhoopWearSite.RIGHT_WRIST)
        val healthyHistory = RealisticTelemetryFixtures.generateUserHistory(
            RealisticTelemetryFixtures.UserJourneyKind.HEALTHY_CONSISTENT
        ).dailySummaries // normal RHR ~57 bpm, HRV ~62 ms

        // Priority 1: Fever night tonight (+8 bpm RHR = 66 bpm, lower HRV 42 ms) stored in biometric_samples
        val feverNight = RealisticTelemetryFixtures.generateNight1Hz(
            totalDurationMin = 300,
            sleepLatencyMin = 15,
            baselineRhrBpm = 66.0,
            baselineRmssdMs = 42.0,
            skinTempC = 35.4,
            seed = 5103L
        )
        val p1 = SmartAlarmBaselineResolver.resolvePure(
            tonightRaw = feverNight.toBiometricEntities(),
            recentSummaries = healthyHistory,
            params = params
        )
        assertEquals("TONIGHT_DB", p1.source)
        assertTrue(
            "Priority 1 TONIGHT_DB must adapt to fever night RHR ~64..68 bpm (not stale 57 bpm!), got ${p1.quietHrBpm}",
            p1.quietHrBpm in 63.5..68.5
        )
        assertNotNull("Fever night with valid RR should resolve tonight's HRV", p1.quietHrvMs)
        assertTrue("Adapted fever HRV should sit ~32..52 ms, got ${p1.quietHrvMs}", p1.quietHrvMs!! in 32.0..52.0)

        // Confirm fever-adapted baseline prevents false instant awake on calm 67 bpm fever sleep with minor toss
        val feverClassifier = WakeWindowClassifier(p1, params.wearSite.profile())
        val t0 = RealisticTelemetryFixtures.DEFAULT_DAY_START_SEC
        for (s in 0 until 45) {
            feverClassifier.onImuSample(t0 + s, 0.20f)
            val d = feverClassifier.onHrSample(t0 + s, 68, listOf(882), wearing = true)
            assertFalse("Fever-adapted baseline (~66 bpm) must NOT false-trigger instant awake at 68 bpm", d.shouldTrigger)
        }

        // Priority 2: No tonight DB samples -> 14d WHOOP_1HZ median ONLY (ignores 120 WHOOP_EXPORT + NO_NIGHT_DATA 0.0 HRV!)
        val mixedHistory = RealisticTelemetryFixtures.generateUserHistory(
            RealisticTelemetryFixtures.UserJourneyKind.MIXED_EXPORT_AND_LIVE
        ).dailySummaries
        val coldDay1 = RealisticTelemetryFixtures.generateUserHistory(
            RealisticTelemetryFixtures.UserJourneyKind.COLD_START
        ).dailySummaries.first() // sleepTotalMin=0, hrv=0.0, recoveryStatus="NO_NIGHT_DATA"
        val p2 = SmartAlarmBaselineResolver.resolvePure(
            tonightRaw = emptyList(),
            recentSummaries = mixedHistory + coldDay1,
            params = params
        )
        assertEquals("WHOOP_1HZ_14D", p2.source)
        assertNotNull(p2.quietHrvMs)
        assertTrue(
            "Priority 2 must use WHOOP_1HZ median (~50..66 ms), NEVER WHOOP_EXPORT (~30 ms) or 0.0, got ${p2.quietHrvMs}",
            p2.quietHrvMs!! in 48.0..68.0
        )

        // Priority 3: Only WHOOP_EXPORT history (zero live WHOOP_1HZ nights) -> honest FALLBACK with quietHrvMs == null!
        val exportOnly = mixedHistory.filter { it.sourceKind == "WHOOP_EXPORT" }
        val p3 = SmartAlarmBaselineResolver.resolvePure(
            tonightRaw = emptyList(),
            recentSummaries = exportOnly,
            params = params
        )
        assertEquals("FALLBACK", p3.source)
        assertEquals(58.0, p3.quietHrBpm, 0.01)
        assertNull("Priority 3 FALLBACK must return quietHrvMs = null (never 0.0 or export HRV)", p3.quietHrvMs)
    }

    @Test
    fun smartAlarmScheduler_computeWindowEndEpochSecHandlesDaytimeAndMidnightCrossing() {
        val zone = ZoneOffset.UTC

        // Daytime window 07:00..07:30
        val morningCfg = SmartAlarmEntity(windowStartHour = 7, windowStartMinute = 0, windowEndHour = 7, windowEndMinute = 30)
        val beforeMorning = SmartAlarmScheduler.computeWindowEndEpochSec(morningCfg, LocalDateTime.of(2026, 12, 20, 6, 45), zone)
        val insideMorning = SmartAlarmScheduler.computeWindowEndEpochSec(morningCfg, LocalDateTime.of(2026, 12, 20, 7, 12), zone)
        val afterMorning = SmartAlarmScheduler.computeWindowEndEpochSec(morningCfg, LocalDateTime.of(2026, 12, 20, 7, 35), zone)

        assertEquals(LocalDateTime.of(2026, 12, 20, 7, 30).toEpochSecond(zone), beforeMorning)
        assertEquals(LocalDateTime.of(2026, 12, 20, 7, 30).toEpochSecond(zone), insideMorning)
        assertEquals(LocalDateTime.of(2026, 12, 21, 7, 30).toEpochSecond(zone), afterMorning)

        // Midnight-crossing window 23:45..00:15
        val midnightCfg = SmartAlarmEntity(windowStartHour = 23, windowStartMinute = 45, windowEndHour = 0, windowEndMinute = 15)
        val beforeMidnight = SmartAlarmScheduler.computeWindowEndEpochSec(midnightCfg, LocalDateTime.of(2026, 12, 20, 23, 50), zone)
        val afterMidnightInside = SmartAlarmScheduler.computeWindowEndEpochSec(midnightCfg, LocalDateTime.of(2026, 12, 21, 0, 5), zone)
        val afterMidnightPassed = SmartAlarmScheduler.computeWindowEndEpochSec(midnightCfg, LocalDateTime.of(2026, 12, 21, 0, 20), zone)

        val expectedDec21End = LocalDateTime.of(2026, 12, 21, 0, 15).toEpochSecond(zone)
        assertEquals("Before 00:00 inside 23:45..00:15 must resolve to 00:15 next morning", expectedDec21End, beforeMidnight)
        assertEquals("After 00:00 inside 23:45..00:15 must STILL resolve to 00:15 today (NOT tomorrow!)", expectedDec21End, afterMidnightInside)
        assertEquals(
            "After 00:15 passed must roll over to next night's 00:15",
            LocalDateTime.of(2026, 12, 22, 0, 15).toEpochSecond(zone),
            afterMidnightPassed
        )
    }

    // ============================================================================================
    // 2. CORRELATION ENGINE CLINICAL & STATISTICAL RIGOR SCENARIOS
    // ============================================================================================

    @Test
    fun correlationEngine_rejectsTinyN3NoiseAndKeepsPureRandomNoisePreliminary() {
        val journey = RealisticTelemetryFixtures.generateUserHistory(
            RealisticTelemetryFixtures.UserJourneyKind.HEALTHY_CONSISTENT
        )
        val metrics = journey.toCorrelationMetrics()
        val dates = metrics.keys.sorted()

        val tags = ArrayList<CorrelationEngine.DayFactorTag>()
        // Tiny habit logged only 3 times -> must be rejected by default minSamplesWith = 5
        for (i in 0 until 3) {
            tags.add(CorrelationEngine.DayFactorTag(dates[i], "tiny_n3", "Редкий фактор", "Привычка"))
        }
        // Balanced random zero-effect habit logged on 12 deterministic days
        val rng = Random(5201L)
        for (d in dates) {
            if (rng.nextDouble() < 0.42) {
                tags.add(CorrelationEngine.DayFactorTag(d, "pure_noise", "Шум", "Привычка"))
            }
        }

        val impacts = CorrelationEngine.computeImpacts(metrics, tags)
        assertNull("Default minSamplesWith=5 must reject n=3 tiny habit", impacts.firstOrNull { it.factorKey == "tiny_n3" })

        val noise = impacts.firstOrNull { it.factorKey == "pure_noise" }
        assertNotNull(noise)
        assertEquals("Pure noise habit must remain PRELIMINARY", EvidenceTier.PRELIMINARY, noise!!.evidenceTier)
        assertTrue(
            "Pure noise 95% CI [${noise.recoveryCi95Low}, ${noise.recoveryCi95High}] should include 0",
            noise.recoveryCi95Low <= 0.0 && noise.recoveryCi95High >= 0.0
        )
    }

    @Test
    fun correlationEngine_fdrBlocks20PlacebosTheilSenDecounfoundsMagnesiumAndDetectsAlcohol() {
        val journey = RealisticTelemetryFixtures.generateUserHistory(
            RealisticTelemetryFixtures.UserJourneyKind.HABIT_DIARY_CONFOUNDED_AND_FDR
        )
        val tags = journey.toCorrelationTags()

        // 1. Naive run WITHOUT priorDayStrain: strain-confounded Magnesium looks artificially negative
        val naiveImpacts = CorrelationEngine.computeImpacts(
            metricsByDate = journey.toCorrelationMetrics(includePriorDayStrain = false),
            factorTags = tags
        )
        val naiveMag = naiveImpacts.firstOrNull { it.factorKey == "magnesium" }
        assertNotNull(naiveMag)
        assertTrue(
            "Sanity check: without strain adjustment, Magnesium should show strong confounding bias (<= -4.5%), got ${naiveMag!!.deltaRecoveryPct}%",
            naiveMag.deltaRecoveryPct <= -4.5
        )

        // 2. Pure-null 20-placebo BH-FDR verification: across 20 pure-null random placebos with
        //    independent Gaussian recovery, BH-FDR must hold 0 SIGNIFICANT false discoveries (suppressing
        //    any raw p < 0.05 flukes via q = p * m / rank).
        val nullRng = Random(5209L)
        val dates90 = journey.dailySummaries.map { it.dateIso }
        val pureNullMetrics = dates90.associate { d ->
            val u1 = nullRng.nextDouble().coerceAtLeast(1e-12)
            val u2 = nullRng.nextDouble()
            val z = kotlin.math.sqrt(-2.0 * kotlin.math.ln(u1)) * kotlin.math.cos(2.0 * PI * u2)
            d to CorrelationEngine.DayMetricPoint(
                dateIso = d,
                recoveryPct = 68.0 + 7.5 * z,
                hrvMs = 60.0 + 6.0 * z,
                rhrBpm = 58.0 - 1.5 * z,
                deepMin = 90.0,
                remMin = 105.0,
                sourceKind = "WHOOP_1HZ"
            )
        }
        val pureNullTags = ArrayList<CorrelationEngine.DayFactorTag>()
        for (p in 1..20) {
            val prob = 0.22 + (p % 5) * 0.05
            for (d in dates90) {
                if (nullRng.nextDouble() < prob) {
                    pureNullTags.add(CorrelationEngine.DayFactorTag(d, "null_placebo_$p", "Плацебо $p", "Привычка"))
                }
            }
        }
        val pureNullImpacts = CorrelationEngine.computeImpacts(pureNullMetrics, pureNullTags)
        assertEquals("All 20 pure-null placebos should be evaluated", 20, pureNullImpacts.size)
        val pureNullFalseSig = pureNullImpacts.filter { it.evidenceTier == EvidenceTier.SIGNIFICANT }
        assertEquals(
            "Pure-null 20-placebo BH-FDR must yield 0 SIGNIFICANT false discoveries (got ${pureNullFalseSig.map { it.factorKey }})",
            0,
            pureNullFalseSig.size
        )

        // 3. Full Journey F WITH priorDayStrain: Theil-Sen residualization + BH-FDR across 23 factors
        val adjustedImpacts = CorrelationEngine.computeImpacts(
            metricsByDate = journey.toCorrelationMetrics(includePriorDayStrain = true),
            factorTags = tags
        )

        // Verify empirical FDR across 10 independent Journey F seeds (200 null placebos + 20 true positives):
        // BH-FDR at q < 0.10 dramatically suppresses raw p < 0.05 placebos while achieving 100% recall on true effects!
        var totalPlaceboSig = 0
        var totalPlaceboRawP05 = 0
        var totalTrueSig = 0
        for (s in 0L until 10L) {
            val jSeed = RealisticTelemetryFixtures.generateUserHistory(
                RealisticTelemetryFixtures.UserJourneyKind.HABIT_DIARY_CONFOUNDED_AND_FDR,
                seed = 7100L + s * 29L
            )
            val res = CorrelationEngine.computeImpacts(jSeed.toCorrelationMetrics(true), jSeed.toCorrelationTags())
            for (f in res) {
                if (f.factorKey.startsWith("placebo_")) {
                    if (f.pValue < 0.05) totalPlaceboRawP05++
                    if (f.evidenceTier == EvidenceTier.SIGNIFICANT) totalPlaceboSig++
                } else if (f.factorKey == "alcohol" || f.factorKey == "early_bedtime") {
                    if (f.evidenceTier == EvidenceTier.SIGNIFICANT) totalTrueSig++
                }
            }
        }
        assertEquals("Alcohol & early_bedtime must be SIGNIFICANT on 10/10 seeds (20/20 true detections)", 20, totalTrueSig)
        val falsePlaceboRate = totalPlaceboSig / 200.0
        assertTrue(
            "BH-FDR must cut null placebo false-SIGNIFICANT rate to <= 3% and <= half of raw p<0.05 (falseSig=$totalPlaceboSig/200, rawP<0.05=$totalPlaceboRawP05/200)",
            falsePlaceboRate <= 0.03 && totalPlaceboSig * 2 <= maxOf(4, totalPlaceboRawP05)
        )

        // Genuine harmful Alcohol (-14% Recovery) survives BH-FDR strongly as SIGNIFICANT
        val alcohol = adjustedImpacts.firstOrNull { it.factorKey == "alcohol" }
        assertNotNull(alcohol)
        assertEquals(EvidenceTier.SIGNIFICANT, alcohol!!.evidenceTier)
        assertTrue("Alcohol qValueFdr (${alcohol.qValueFdr}) must be < 0.05", alcohol.qValueFdr < 0.05)
        assertTrue("Alcohol deltaRecoveryPct (${alcohol.deltaRecoveryPct}%) should reflect ~-14% harm", alcohol.deltaRecoveryPct in -19.0..-9.0)
        assertTrue("Alcohol 95% CI upper bound (${alcohol.recoveryCi95High}) must exclude 0", alcohol.recoveryCi95High < 0.0)
        assertTrue("Alcohol Hedges' g (${alcohol.hedgesG}) must show large negative effect", alcohol.hedgesG <= -0.8)

        // Genuine beneficial Early Bedtime (+8% Recovery) survives BH-FDR as SIGNIFICANT
        val earlyBed = adjustedImpacts.firstOrNull { it.factorKey == "early_bedtime" }
        assertNotNull(earlyBed)
        assertEquals(EvidenceTier.SIGNIFICANT, earlyBed!!.evidenceTier)
        assertTrue("Early bedtime deltaRecoveryPct (${earlyBed.deltaRecoveryPct}%) should be ~+8%", earlyBed.deltaRecoveryPct in 4.0..12.5)
        assertTrue("Early bedtime 95% CI lower bound (${earlyBed.recoveryCi95Low}) must exclude 0", earlyBed.recoveryCi95Low > 0.0)

        // Confounded Magnesium: Theil-Sen residualization removes strain bias & emits confounderNoteRu!
        val adjMag = adjustedImpacts.firstOrNull { it.factorKey == "magnesium" }
        assertNotNull(adjMag)
        assertTrue(
            "Theil-Sen residualization must move Magnesium closer to true ~0..+0.5% (naive=${naiveMag.deltaRecoveryPct}%, adj=${adjMag!!.deltaRecoveryPct}%)",
            abs(adjMag.deltaRecoveryPct) < abs(naiveMag.deltaRecoveryPct) - 2.5 && adjMag.deltaRecoveryPct in -3.5..4.0
        )
        assertFalse(
            "Confounded Magnesium must NEVER be flagged as a SIGNIFICANT negative factor",
            adjMag.evidenceTier == EvidenceTier.SIGNIFICANT && adjMag.deltaRecoveryPct < 0.0
        )
        assertNotNull("Magnesium must surface a Russian strain confounder note", adjMag.confounderNoteRu)
        assertTrue(
            "Confounder note should mention strain adjustment, got '${adjMag.confounderNoteRu}'",
            adjMag.confounderNoteRu!!.contains("Нагрузка") && adjMag.confounderNoteRu!!.contains("учтено")
        )
    }

    @Test
    fun correlationEngine_engineStratificationIsolatesLiveHabitFromWhoopExportControls() {
        val mixed = RealisticTelemetryFixtures.generateUserHistory(
            RealisticTelemetryFixtures.UserJourneyKind.MIXED_EXPORT_AND_LIVE
        )
        val metrics = mixed.toCorrelationMetrics()
        val liveDates = mixed.dailySummaries.filter { it.sourceKind == "WHOOP_1HZ" }.map { it.dateIso }
        assertEquals(10, liveDates.size)

        // Add a brand-new habit logged on 6 of the 10 WHOOP_1HZ days (0 days during the 120-day WHOOP_EXPORT era)
        val liveOnlyTags = liveDates.take(6).map { d ->
            CorrelationEngine.DayFactorTag(d, "new_live_habit", "Новая привычка", "Восстановление")
        }
        val allTags = mixed.toCorrelationTags() + liveOnlyTags

        // 1. With default minSamplesWithout = 5: new_live_habit only has 4 WHOOP_1HZ controls (must NOT borrow 120 export controls!)
        val strictImpacts = CorrelationEngine.computeImpacts(metrics, allTags)
        assertNull(
            "Live-only habit with only 4 WHOOP_1HZ controls must NOT borrow 120 WHOOP_EXPORT days to pass minSamplesWithout=5",
            strictImpacts.firstOrNull { it.factorKey == "new_live_habit" }
        )

        // 2. With minSamplesWithout = 4: evaluates strictly inside WHOOP_1HZ stratum (4 controls, NOT 124!)
        val relaxedImpacts = CorrelationEngine.computeImpacts(metrics, allTags, minSamplesWith = 5, minSamplesWithout = 4)
        val liveHabit = relaxedImpacts.firstOrNull { it.factorKey == "new_live_habit" }
        assertNotNull(liveHabit)
        assertEquals("Control count must come strictly from the 4 WHOOP_1HZ non-habit days", 4, liveHabit!!.sampleDaysWithout)
        assertTrue("Zero-effect live habit HRV delta must stay near 0 (not +28 ms vs export!), got ${liveHabit.deltaHrvMs}", abs(liveHabit.deltaHrvMs) <= 8.0)

        // 3. Cross-era Simpson's paradox probe ("sauna": 10% export, 80% live, 0 true effect) stays near 0 ms HRV!
        val sauna = strictImpacts.firstOrNull { it.factorKey == "sauna" }
        assertNotNull(sauna)
        assertTrue(
            "Engine-stratified pooling must eliminate Simpson's paradox on Sauna HRV (got ${sauna!!.deltaHrvMs} ms)",
            abs(sauna.deltaHrvMs) <= 5.0
        )
    }

    @Test
    fun correlationEngine_exactWelchPValueAndBenjaminiHochbergQuantiles() {
        // Known exact two-sided Student-t critical values
        assertEquals(0.05, CorrelationEngine.twoSidedWelchPValue(2.2281389, 10.0), 0.001)
        assertEquals(0.05, CorrelationEngine.twoSidedWelchPValue(2.0859634, 20.0), 0.001)
        assertEquals(0.01, CorrelationEngine.twoSidedWelchPValue(2.7499957, 30.0), 0.001)
        assertEquals(0.05, CorrelationEngine.twoSidedWelchPValue(1.9839715, 100.0), 0.001)
        assertEquals(0.05, CorrelationEngine.twoSidedWelchPValue(12.7062047, 1.0), 0.001)

        // Exact Benjamini-Hochberg step-up q-values
        val q = CorrelationEngine.benjaminiHochberg(listOf(0.001, 0.02, 0.04, 0.50))
        assertEquals(0.004, q[0], 1e-6)
        assertEquals(0.04, q[1], 1e-6)
        assertEquals(0.04 * 4.0 / 3.0, q[2], 1e-6)
        assertEquals(0.50, q[3], 1e-6)
    }

    // ============================================================================================
    // 3. BLOOD PRESSURE ANALYZER (ESH 2023 / ESC 2024 HBPM) SCENARIOS
    // ============================================================================================

    @Test
    fun bpAnalyzer_excludesCuffLooseAndMovementBeforeTripleAveragingAndFlagsAllCompromised() {
        // Middle reading has cuffWrapLoose (+30 mmHg spike) -> dropped before averaging #1 & #3
        val midLooseEval = BloodPressureAnalyzer.evaluateTripleSession(
            RealisticTelemetryFixtures.cuffLooseMiddleReadingTriple()
        )
        assertFalse(midLooseEval.isArtifactCompromised)
        assertEquals(1, midLooseEval.excludedArtifactSubReadings)
        assertTrue(midLooseEval.anyCuffLoose)
        assertEquals(BloodPressureAnalyzer.TripleMethod.TWO_READINGS_MEAN, midLooseEval.method)
        assertEquals(126, midLooseEval.finalSys)
        assertEquals(80, midLooseEval.finalDia)

        // First reading has cuffWrapLoose -> dropped cleanly before averaging #2 & #3
        val firstLooseEval = BloodPressureAnalyzer.evaluateTripleSession(
            RealisticTelemetryFixtures.cuffLooseFirstReadingTriple()
        )
        assertFalse(firstLooseEval.isArtifactCompromised)
        assertEquals(1, firstLooseEval.excludedArtifactSubReadings)
        assertEquals(126, firstLooseEval.finalSys)
        assertEquals(80, firstLooseEval.finalDia)

        // All 3 readings compromised (loose cuff / body movement) -> isArtifactCompromised = true!
        val allBad = listOf(
            BloodPressureAnalyzer.SingleBpInput(156, 98, 72, cuffWrapLoose = true),
            BloodPressureAnalyzer.SingleBpInput(148, 94, 70, bodyMovement = true),
            BloodPressureAnalyzer.SingleBpInput(152, 96, 71, cuffWrapLoose = true)
        )
        val allBadEval = BloodPressureAnalyzer.evaluateTripleSession(allBad)
        assertTrue("All-artifact triple must set isArtifactCompromised = true", allBadEval.isArtifactCompromised)
        assertEquals(0, allBadEval.excludedArtifactSubReadings)
        assertTrue(allBadEval.anyCuffLoose && allBadEval.anyMovement)

        // Clean alerting triple (#1 +15 mmHg above tight #2 & #3) -> LAST_TWO_ALERTING_FILTERED
        val alertingEval = BloodPressureAnalyzer.evaluateTripleSession(
            listOf(
                BloodPressureAnalyzer.SingleBpInput(142, 88, 74),
                BloodPressureAnalyzer.SingleBpInput(127, 80, 67),
                BloodPressureAnalyzer.SingleBpInput(125, 79, 66)
            )
        )
        assertFalse(alertingEval.isArtifactCompromised)
        assertEquals(BloodPressureAnalyzer.TripleMethod.LAST_TWO_ALERTING_FILTERED, alertingEval.method)
        assertEquals(126, alertingEval.finalSys)
        assertEquals(80, alertingEval.finalDia)
    }

    @Test
    fun bpAnalyzer_hbpm7DayExcludesNoiseAndArtifactsWhilePreservingCrisisAndAfibAlerts() {
        val noisyWeek = RealisticTelemetryFixtures.generateHbpmNoisyRealisticWeek()

        // Add an all-compromised morning session + a SYMPTOMS reading with AFib detected
        val extraDay = noisyWeek.endDate.minusDays(2)
        val compromisedSummary = BloodPressureEntity(
            epochSec = extraDay.atTime(9, 10).atZone(noisyWeek.zoneId).toEpochSecond(),
            dateIso = extraDay.toString(),
            sysMmHg = 172,
            diaMmHg = 104,
            pulseBpm = 80,
            sessionId = "all_bad_session",
            isSessionSummary = true,
            cuffWrapLoose = true,
            isArtifactCompromised = true,
            contextTag = "MORNING"
        )
        val afibSymptomsRow = BloodPressureEntity(
            epochSec = extraDay.atTime(16, 15).atZone(noisyWeek.zoneId).toEpochSecond(),
            dateIso = extraDay.toString(),
            sysMmHg = 160,
            diaMmHg = 96,
            pulseBpm = 108,
            irregularHeartbeat = true,
            afibDetected = true,
            contextTag = "SYMPTOMS"
        )

        val report = BloodPressureAnalyzer.evaluateHbpm7DayReport(
            allRows = noisyWeek.allRows + compromisedSummary + afibSymptomsRow,
            today = noisyWeek.endDate,
            zoneId = noisyWeek.zoneId
        )

        // Non-protocol contexts (DAY, POST_WORKOUT, SYMPTOMS, crisis SYMPTOMS, afib SYMPTOMS) excluded from baseline mean
        assertTrue("Expected >= 5 non-protocol readings excluded, got ${report.excludedContextCount}", report.excludedContextCount >= 5)
        assertEquals("All-compromised summary row must be excluded as artifact", 1, report.excludedArtifactCount)

        // Baseline clinical mean remains clean (~124..131), completely uncontaminated by 156/94, 164/98, 172/104, 186/114!
        assertNotNull(report.meanSys)
        assertTrue("Clean baseline HBPM meanSys (${report.meanSys}) must stay near ~124..131 mmHg", report.meanSys!! in 122..131)

        // Safety alerts preserved across ALL readings (including SYMPTOMS context!)
        assertTrue("Crisis reading >= 180/110 must trigger hasRecentCrisis", report.hasRecentCrisis)
        assertEquals("Recent crisis must elevate report category to CRISIS", BloodPressureAnalyzer.BpCategory.CRISIS, report.category)
        assertTrue("AFib count must be preserved even from SYMPTOMS context", report.afibCount >= 1)
        assertTrue("IHB count must be preserved", report.ihbCount >= 1)
    }

    @Test
    fun bpAnalyzer_slotBalancedWeightingPrevents4ReadingAnxiousMorningFromDominatingWeek() {
        val endDate = LocalDate.of(2026, 12, 24)
        val zone = ZoneOffset.UTC

        // Build clean 7-day baseline (Day 1..7) WITHOUT anxiety cluster first
        val baseWeek = RealisticTelemetryFixtures.generateHbpmWeek(
            RealisticTelemetryFixtures.HbpmConfig(
                endDate = endDate,
                totalDays = 7,
                baseMorningSys = 128,
                baseMorningDia = 80,
                baseEveningSys = 122,
                baseEveningDia = 76,
                day1ElevationSys = 0,
                day1ElevationDia = 0,
                includeAlertingReading1 = false,
                includeAnxietyClusterMorning = false,
                seed = 5301L
            )
        )
        val anxDayIso = endDate.minusDays(1).toString() // Day 6 of 7
        val withoutDay6Morning = baseWeek.allRows.filterNot { it.dateIso == anxDayIso && it.contextTag == "MORNING" }

        // Variant A: 1 anxious morning reading on Day 6 at 144/90
        val singleAnxRow = BloodPressureEntity(
            epochSec = endDate.minusDays(1).atTime(8, 10).atZone(zone).toEpochSecond(),
            dateIso = anxDayIso,
            sysMmHg = 144,
            diaMmHg = 90,
            pulseBpm = 82,
            contextTag = "MORNING"
        )
        // Variant B: 4 rapid anxious morning readings on Day 6 averaging the exact same 144/90 (152/95, 147/92, 141/89, 136/86)
        val clusterAnxRows = listOf(
            Triple(10, 152, 95),
            Triple(16, 147, 92),
            Triple(23, 141, 89),
            Triple(31, 136, 86)
        ).map { (min, s, d) ->
            BloodPressureEntity(
                epochSec = endDate.minusDays(1).atTime(8, min).atZone(zone).toEpochSecond(),
                dateIso = anxDayIso,
                sysMmHg = s,
                diaMmHg = d,
                pulseBpm = 82,
                contextTag = "MORNING"
            )
        }

        val repSingle = BloodPressureAnalyzer.evaluateHbpm7DayReport(withoutDay6Morning + singleAnxRow, today = endDate, zoneId = zone)
        val repCluster = BloodPressureAnalyzer.evaluateHbpm7DayReport(withoutDay6Morning + clusterAnxRows, today = endDate, zoneId = zone)

        assertEquals("4 panic repeats on one morning must get exact same 1-slot weight as 1 reading (morningMeanSys)", repSingle.morningMeanSys, repCluster.morningMeanSys)
        assertEquals("4 panic repeats must yield identical morningMeanDia", repSingle.morningMeanDia, repCluster.morningMeanDia)
        assertEquals("4 panic repeats must yield identical overall meanSys", repSingle.meanSys, repCluster.meanSys)
        assertEquals("4 panic repeats must yield identical overall meanDia", repSingle.meanDia, repCluster.meanDia)
    }

    @Test
    fun bpAnalyzer_fresh4DayEpisodeAppliesDay1ExclusionWhileContinuous14DayTrackingDoesNot() {
        // Fresh 4-day episode (no prior readings in preceding 3 days, Day 1 elevated +14/+8)
        val fresh4 = RealisticTelemetryFixtures.generateHbpmFresh4DayEpisode()
        val repFresh = BloodPressureAnalyzer.evaluateHbpm7DayReport(
            allRows = fresh4.allRows,
            today = fresh4.endDate,
            zoneId = fresh4.zoneId
        )
        assertTrue("Fresh 4-day episode MUST apply ESH Day-1 exclusion", repFresh.day1ExcludedApplied)
        assertTrue("Fresh 4-day episode with 3 effective full days must be diagnostic-ready", repFresh.isDiagnosticReady)
        assertEquals(repFresh.day1ExcludedMeanSys, repFresh.meanSys)
        assertEquals(repFresh.day1ExcludedMeanDia, repFresh.meanDia)
        assertTrue("Excluded Day-1 meanSys (${repFresh.meanSys}) should sit around 125..129", repFresh.meanSys!! in 124..130)

        // Continuous 14-day tracking (prior 3 days before rolling 7-day window already have eligible HBPM!)
        val cont14 = RealisticTelemetryFixtures.generateHbpmContinuous14DayTracking()
        val repCont = BloodPressureAnalyzer.evaluateHbpm7DayReport(
            allRows = cont14.allRows,
            today = cont14.endDate,
            zoneId = cont14.zoneId
        )
        assertFalse("Continuous daily tracking MUST NOT drop Day 1 of the sliding 7-day window", repCont.day1ExcludedApplied)
        assertTrue(repCont.isDiagnosticReady)
        assertNotNull(repCont.morningEveningDiffMmHg)
        assertEquals(
            "morningEveningDiffMmHg must equal morningMeanSys - eveningMeanSys",
            repCont.morningMeanSys!! - repCont.eveningMeanSys!!,
            repCont.morningEveningDiffMmHg!!
        )
        assertTrue("Morning (~127) vs Evening (~121) diff should be positive (~+4..+8)", repCont.morningEveningDiffMmHg!! in 3..9)
    }

    @Test
    fun bpAnalyzer_diagnosticReadinessRequires3Days6SessionsAndBothMorningEveningSlots() {
        val endDate = LocalDate.of(2026, 12, 24)
        val zone = ZoneOffset.UTC

        // Case A: Only 2 days (4 sessions) -> NOT diagnostic ready
        val twoDays = RealisticTelemetryFixtures.generateHbpmWeek(
            RealisticTelemetryFixtures.HbpmConfig(endDate = endDate, totalDays = 2, day1ElevationSys = 0, day1ElevationDia = 0)
        )
        val rep2d = BloodPressureAnalyzer.evaluateHbpm7DayReport(twoDays.allRows, today = endDate, zoneId = zone)
        assertFalse("2 days / 4 sessions must NOT be diagnostic-ready", rep2d.isDiagnosticReady)
        assertNull("Non-diagnostic report without crisis must keep diagnostic category null", rep2d.category)
        assertNotNull("Non-diagnostic report should still expose provisionalCategory", rep2d.provisionalCategory)

        // Case B: 4 days of MORNING-ONLY readings (0 evenings) -> NOT diagnostic ready
        val morningOnly = RealisticTelemetryFixtures.generateHbpmWeek(
            RealisticTelemetryFixtures.HbpmConfig(endDate = endDate, totalDays = 4, day1ElevationSys = 0, day1ElevationDia = 0)
        ).allRows.filter { it.contextTag == "MORNING" }
        val repMorningOnly = BloodPressureAnalyzer.evaluateHbpm7DayReport(morningOnly, today = endDate, zoneId = zone)
        assertFalse("Morning-only readings (0 evenings) must NOT be diagnostic-ready", repMorningOnly.isDiagnosticReady)
        assertNull(repMorningOnly.category)
        assertNotNull(repMorningOnly.provisionalCategory)

        // Case C: 3 full days (3 mornings + 3 evenings = 6 eligible sessions) -> DIAGNOSTIC READY!
        val threeFullDays = RealisticTelemetryFixtures.generateHbpmWeek(
            RealisticTelemetryFixtures.HbpmConfig(endDate = endDate, totalDays = 3, day1ElevationSys = 0, day1ElevationDia = 0)
        )
        val rep3d = BloodPressureAnalyzer.evaluateHbpm7DayReport(threeFullDays.allRows, today = endDate, zoneId = zone)
        assertTrue("3 complete days (6 sessions, 3M + 3E) must pass diagnostic readiness gate", rep3d.isDiagnosticReady)
        assertEquals(rep3d.provisionalCategory, rep3d.category)
    }
}
