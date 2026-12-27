package dev.takt.app.scenarios

import dev.takt.app.compute.AlgorithmParams
import dev.takt.app.compute.BaselineHistory
import dev.takt.app.compute.CorrelationEngine
import dev.takt.app.compute.CorrelationEngine.DayFactorTag
import dev.takt.app.compute.CorrelationEngine.DayMetricPoint
import dev.takt.app.compute.EvidenceTier
import dev.takt.app.compute.OneHzSample
import dev.takt.app.compute.SleepStageEngine
import dev.takt.app.compute.extract.MaxHrPeakEvent
import dev.takt.app.compute.pipeline.DailyRecomputePipeline
import dev.takt.app.compute.sleep.PersonalStagePrior
import dev.takt.app.compute.strain.PhysiologicalCycleSegmenter
import dev.takt.app.compute.strain.WhoopWearSite
import dev.takt.app.data.db.DailySummaryEntity
import dev.takt.app.data.db.WorkoutEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/**
 * End-to-End Pipeline, Hourly Incremental Streaming, Seam & Adversarial Edge-Case Suite.
 *
 * Explicitly seals every structural blind spot identified by independent adversarial review:
 *  1. Executes the REAL production `DailyRecomputePipeline` (not mocks!) across hourly BLE batches
 *     and proves exact `incremental == fullWindow` equivalence across midnight cycle-closing (CRITICAL-1).
 *  2. Tests the live seam `PhysiologicalCycleSegmenter -> SleepStageEngine -> HsmmSleepDecoder`
 *     with WHOOP Gen5 `STILL (1)` premature firmware cutoffs and unlabeled streams (HIGH-1).
 *  3. Tests integer-quantized `mad == 0` ties in `CorrelationEngine` across multi-stratum & single-stratum
 *     pools (HIGH-2).
 *  4. Tests `NO_NIGHT_DAY` + 35m afternoon nap under incremental lookback (HIGH-3), 3h afternoon nap +
 *     short 2h45m next night (MEDIUM-2), watch `hrZonesSecCsv` preservation, saturated-night graceful
 *     degradation, and cross-sensor `MaxHrPeakEvent` retraction (MEDIUM-3).
 */
class EndToEndPipelineStreamingTest {

    private val zone: ZoneId = ZoneId.of("Europe/Moscow")

    private fun epoch(y: Int, m: Int, d: Int, h: Int, min: Int): Long =
        LocalDate.of(y, m, d).atTime(h, min).atZone(zone).toEpochSecond()

    /**
     * Simulates exact Room DB `replaceWhoop1HzSummariesInRange` semantics in memory so hourly
     * incremental sync tests mirror real phone persistence 1:1.
     */
    private fun applyRoomReplace(
        db: MutableMap<String, DailySummaryEntity>,
        res: DailyRecomputePipeline.RecomputeResult
    ) {
        if (res.builtSummaries.isEmpty()) return
        val from = res.replaceFrom ?: return
        val to = res.replaceTo ?: return
        val toRemove = db.values
            .filter { it.sourceKind == "WHOOP_1HZ" && it.dateIso in from..to }
            .map { it.dateIso }
        toRemove.forEach { db.remove(it) }
        res.builtSummaries.forEach { db[it.dateIso] = it }
    }

    // ============================================================================================
    // 1. CRITICAL-1: HOURLY STREAMING INCREMENTAL SYNC == FULL WINDOW ACROSS NIGHT CLOSING
    // ============================================================================================

    @Test
    fun hourlyStreamingIncrementalSync_closesYesterdayCleanlyPreventsFakeNapAndMatchesFullWindow() {
        val params = AlgorithmParams(baseSleepNeedMin = 480, maxHrBpm = 195, wearSite = WhoopWearSite.RIGHT_WRIST)
        val rng = Random(9501L)

        // Build a continuous 3-day realistic 1Hz timeline:
        //  - Night 1 (Dec 24 23:30 .. Dec 25 06:30, 7h) -> wake date 2026-12-25
        //  - Day 1 waking (Dec 25 06:30 .. Dec 25 23:30, 17h: calm desk + 30m walk @ 14:00, NO nap!)
        //  - Night 2 (Dec 25 23:30 .. Dec 26 06:30, 7h) -> wake date 2026-12-26
        //  - Day 2 waking (Dec 26 06:30 .. Dec 26 12:30, 6h)
        val n1Start = epoch(2026, 12, 24, 23, 30)
        val n1 = RealisticTelemetryFixtures.generateNight1Hz(
            startEpochSec = n1Start, totalDurationMin = 420, sleepLatencyMin = 10,
            baselineRhrBpm = 58.0, baselineRmssdMs = 52.0, seed = 9511L
        )
        val d1WakeStart = n1.endEpochSec + 1L
        val d1Waking = RealisticTelemetryFixtures.generateWakingDay1Hz(
            startEpochSec = d1WakeStart,
            sleepRhrBpm = 58.0, sleepRmssdMs = 52.0, wearSite = WhoopWearSite.RIGHT_WRIST,
            blocks = listOf(
                RealisticTelemetryFixtures.WakingBlock.CalmDesk(durationMin = 450),
                RealisticTelemetryFixtures.WakingBlock.BriskCommuteWalk(durationMin = 30, targetHrBpm = 112),
                RealisticTelemetryFixtures.WakingBlock.CalmDesk(durationMin = 540)
            ),
            zoneId = zone, seed = 9512L
        )
        val n2Start = d1Waking.endEpochSec + 1L
        val n2 = RealisticTelemetryFixtures.generateNight1Hz(
            startEpochSec = n2Start, totalDurationMin = 420, sleepLatencyMin = 10,
            baselineRhrBpm = 57.0, baselineRmssdMs = 55.0, seed = 9513L
        )
        val d2WakeStart = n2.endEpochSec + 1L
        val d2Waking = RealisticTelemetryFixtures.generateWakingDay1Hz(
            startEpochSec = d2WakeStart,
            sleepRhrBpm = 57.0, sleepRmssdMs = 55.0, wearSite = WhoopWearSite.RIGHT_WRIST,
            blocks = listOf(RealisticTelemetryFixtures.WakingBlock.CalmDesk(durationMin = 360)),
            zoneId = zone, seed = 9514L
        )

        val fullStream = (n1.samples + d1Waking.samples + n2.samples + d2Waking.samples).sortedBy { it.epochSec }
        val minEpoch = fullStream.first().epochSec
        val finalEpoch = fullStream.last().epochSec

        // Replay in hourly BLE batches starting at Dec 25 08:15, explicitly hitting:
        //  - Dec 26 01:15 (1h45m into Night 2 sleep < 150m!)
        //  - Dec 26 02:15 (2h45m into Night 2 sleep >= 150m -> MUST close 2026-12-25!)
        //  - every hour through Dec 26 12:30
        val syncPoints = ArrayList<Long>()
        var cursor = epoch(2026, 12, 25, 8, 15)
        while (cursor < finalEpoch) {
            syncPoints.add(cursor)
            cursor += 3600L
        }
        syncPoints.add(finalEpoch)

        val incrementalDb = LinkedHashMap<String, DailySummaryEntity>()
        var prevSyncEpoch = minEpoch
        val critical0115 = epoch(2026, 12, 26, 1, 15)
        val critical0215 = epoch(2026, 12, 26, 2, 15)

        for (syncEnd in syncPoints) {
            val dirtyMin = if (incrementalDb.isEmpty()) minEpoch else prevSyncEpoch + 1L
            val isInc = incrementalDb.isNotEmpty()
            val maxDate = Instant.ofEpochSecond(syncEnd).atZone(zone).toLocalDate()
            val minDate = Instant.ofEpochSecond(minEpoch).atZone(zone).toLocalDate()
            val fullStart = if (minDate.isBefore(maxDate.minusDays(13))) maxDate.minusDays(13) else minDate
            val queryStart = DailyRecomputePipeline.computeQueryStartEpoch(minEpoch, syncEnd, isInc, dirtyMin)
            val windowSlice = fullStream.filter { it.epochSec in queryStart..syncEnd }

            val res = DailyRecomputePipeline.recompute(
                DailyRecomputePipeline.RecomputeRequest(
                    windowSamples = windowSlice,
                    existingReal = incrementalDb,
                    workoutsInWindow = emptyList(),
                    params = params,
                    effectiveMaxHr = 195,
                    agePriorBpm = 188,
                    initialMaxHrPeaks = emptyList(),
                    illnessDates = emptySet(),
                    causalHrr60ByEndSec = emptyMap(),
                    personalStagePrior = PersonalStagePrior(),
                    zone = zone,
                    maxDate = maxDate,
                    fullWindowStartDate = fullStart,
                    isIncremental = isInc,
                    dirtyMinEpochSec = dirtyMin,
                    hasAnyFullNightAnywhere = incrementalDb.values.any { it.sleepTotalMin >= 180 }
                )
            )
            applyRoomReplace(incrementalDb, res)

            // CRITICAL-1 checkpoint A (01:15, 1h45m into Night 2): ongoing main sleep must NOT become a fake 105m nap!
            if (syncEnd == critical0115) {
                val dec25 = incrementalDb["2026-12-25"]
                assertNotNull("2026-12-25 must exist at 01:15", dec25)
                assertEquals(
                    "Ongoing Night 2 sleep at live tail of open 2026-12-25 must NEVER be recorded as daytime napMin!",
                    0,
                    dec25!!.napMin
                )
            }
            // CRITICAL-1 checkpoint B (02:15, 2h45m into Night 2): 2026-12-25 MUST be rebuilt & closed immediately!
            if (syncEnd == critical0215) {
                val dec25 = incrementalDb["2026-12-25"]
                assertNotNull("2026-12-25 must still exist at 02:15", dec25)
                assertEquals("Closed 2026-12-25 must have 0 napMin", 0, dec25!!.napMin)
                assertNotNull("Closed 2026-12-25 MUST populate daytimeRestHrBpm once closed (not stuck open!)", dec25.daytimeRestHrBpm)
                assertNotNull("Closed 2026-12-25 MUST populate quietHrr once closed", dec25.quietHrr)
            }
            prevSyncEpoch = syncEnd
        }

        // Now run a clean single-shot forceFullWindow = true recompute on the EXACT same fullStream
        val fullMaxDate = Instant.ofEpochSecond(finalEpoch).atZone(zone).toLocalDate()
        val fullMinDate = Instant.ofEpochSecond(minEpoch).atZone(zone).toLocalDate()
        val fullRes = DailyRecomputePipeline.recompute(
            DailyRecomputePipeline.RecomputeRequest(
                windowSamples = fullStream,
                existingReal = emptyMap(),
                workoutsInWindow = emptyList(),
                params = params,
                effectiveMaxHr = 195,
                agePriorBpm = 188,
                initialMaxHrPeaks = emptyList(),
                illnessDates = emptySet(),
                causalHrr60ByEndSec = emptyMap(),
                personalStagePrior = PersonalStagePrior(),
                zone = zone,
                maxDate = fullMaxDate,
                fullWindowStartDate = fullMinDate,
                isIncremental = false,
                dirtyMinEpochSec = Long.MAX_VALUE,
                hasAnyFullNightAnywhere = false
            )
        )
        val fullDb = fullRes.builtSummaries.associateBy { it.dateIso }

        assertEquals("Incremental and full-window DB must contain identical dates", fullDb.keys, incrementalDb.keys)
        for (dateIso in fullDb.keys.sorted()) {
            val inc = incrementalDb[dateIso]!!
            val full = fullDb[dateIso]!!
            assertEquals("[$dateIso] sleepTotalMin mismatch (inc vs full)", full.sleepTotalMin, inc.sleepTotalMin)
            assertEquals("[$dateIso] deepMin mismatch (inc vs full)", full.deepMin, inc.deepMin)
            assertEquals("[$dateIso] remMin mismatch (inc vs full)", full.remMin, inc.remMin)
            assertEquals("[$dateIso] napMin mismatch (inc vs full)", full.napMin, inc.napMin)
            assertEquals("[$dateIso] sleepNeedMin mismatch (inc vs full)", full.sleepNeedMin, inc.sleepNeedMin)
            assertEquals("[$dateIso] sleepDebtMin mismatch (inc vs full)", full.sleepDebtMin, inc.sleepDebtMin)
            assertEquals("[$dateIso] recoveryPct mismatch (inc vs full)", full.recoveryPct, inc.recoveryPct)
            assertEquals("[$dateIso] strainScore mismatch (inc vs full)", full.strainScore, inc.strainScore, 0.05)
            assertEquals("[$dateIso] quietHrr mismatch (inc vs full)", full.quietHrr, inc.quietHrr)
            assertEquals("[$dateIso] daytimeRestHrBpm mismatch (inc vs full)", full.daytimeRestHrBpm, inc.daytimeRestHrBpm)
        }
        // Explicitly verify Day 2 did NOT lose -90m from sleepNeedMin
        val dec26 = incrementalDb["2026-12-26"]!!
        assertTrue("2026-12-26 sleepNeedMin (${dec26.sleepNeedMin}m) must NOT be slashed by a phantom nap!", dec26.sleepNeedMin >= 460)
    }

    // ============================================================================================
    // 2. HIGH-1: REAL END-TO-END SEAM Segmenter(STILL=1) -> SleepStageEngine -> HsmmSleepDecoder
    // ============================================================================================

    @Test
    fun endToEndSeam_refinedStill1TailIsDecodedAsGenuineSleepNotAwakeAndUnlabeledStreamWorks() {
        val params = AlgorithmParams(baseSleepNeedMin = 480, wearSite = WhoopWearSite.RIGHT_WRIST)
        val t0 = epoch(2026, 12, 22, 1, 0)

        // Generate a realistic 5-hour night with RR + motion + skinTemp, then simulate WHOOP Gen5
        // prematurely dropping `coarseSleepState` from SLEEP(2) to STILL(1) for the FINAL 55 MINUTES
        // of genuine sleep, followed by 90 minutes of waking morning (UP=3, HR=77, motion=0.16g)!
        val baseNight = RealisticTelemetryFixtures.generateNight1Hz(
            startEpochSec = t0, totalDurationMin = 300, sleepLatencyMin = 10,
            baselineRhrBpm = 56.0, baselineRmssdMs = 54.0, includeRr = true, seed = 9601L
        )
        val cutoffSec = baseNight.endEpochSec - 55L * 60L
        val nightWithPrematureStill1 = baseNight.samples.map { s ->
            if (s.epochSec > cutoffSec && s.coarseAsleep) {
                s.copy(coarseAsleep = false, coarseSleepState = 1) // WHOOP Gen5 STILL (1)!
            } else s
        }
        val rng = Random(9602L)
        val morningAwake = List(90 * 60) { k ->
            OneHzSample(
                epochSec = baseNight.endEpochSec + 1L + k,
                hrBpm = 77 + rng.nextInt(-3, 4),
                motionG = 0.16f,
                coarseAsleep = false,
                coarseSleepState = 3, // UP (3)
                skinTempC = 33.8f
            )
        }
        val combined = nightWithPrematureStill1 + morningAwake

        // Seam step 1: PhysiologicalCycleSegmenter recovers the 55-min STILL(1) tail
        val cycles = PhysiologicalCycleSegmenter.segment(combined, zoneId = zone, wearProfile = params.wearSite.profile())
        assertEquals(1, cycles.size)
        val cyc = cycles.first()
        assertTrue(
            "Segmenter must recover >= 45m of premature STILL(1) cutoff (recovered ${(cyc.sleepEndSec - cutoffSec) / 60}m)",
            cyc.sleepEndSec - cutoffSec >= 45L * 60L
        )

        // Seam step 2: Pass THAT EXACT cycle's sleepSpan into SleepStageEngine.analyzeNight()!
        val sleepSpan = combined.filter { it.epochSec in cyc.sleepStartSec..cyc.sleepEndSec }
        val analysis = SleepStageEngine.analyzeNight(
            samples = sleepSpan,
            baseline = BaselineHistory(emptyList(), emptyList(), emptyList(), emptyList()),
            params = params,
            zoneId = zone
        )
        assertNotNull("End-to-end refined night must produce SleepAnalysis", analysis)
        assertTrue(
            "HIGH-1: HSMM MUST decode the recovered 55m STILL(1) tail as SLEEP (totalSleepMin >= 265m, got ${analysis!!.totalSleepMin}m, awake=${analysis.awakeMin}m)",
            analysis.totalSleepMin >= 265
        )
        assertTrue(
            "HIGH-1: Efficiency must stay realistic >= 88% (NOT crashed to ~76% by STILL(1)->AWAKE), got ${analysis.efficiencyPct}%",
            analysis.efficiencyPct >= 88
        )

        // Also verify completely unlabeled stream (coarseSleepState = 0 everywhere) decodes genuine sleep!
        val unlabeledNight = baseNight.samples.map { it.copy(coarseAsleep = false, coarseSleepState = 0) }
        val unlabeledAnalysis = SleepStageEngine.analyzeNight(
            samples = unlabeledNight,
            baseline = BaselineHistory(emptyList(), emptyList(), emptyList(), emptyList()),
            params = params,
            zoneId = zone
        )
        assertNotNull("Unlabeled stream must still analyze cleanly", unlabeledAnalysis)
        assertTrue(
            "Unlabeled stream must decode genuine sleep purely from physiology (>= 240m, got ${unlabeledAnalysis!!.totalSleepMin}m)",
            unlabeledAnalysis.totalSleepMin >= 240
        )
    }

    // ============================================================================================
    // 3. HIGH-2: CORRELATION ENGINE INTEGER TIES (mad == 0) NEVER EXPLODE WEIGHT OR FABRICATE p=0
    // ============================================================================================

    @Test
    fun correlationEngine_integerTiesMadZeroNeverExplodeStratumWeightOrFabricateSignificance() {
        // Exact multi-stratum counterexample from adversarial audit:
        //  - Stratum 1 (WHOOP_EXPORT, n=80): true delta ~ -1.0%, realistic variance
        //  - Stratum 2 (WHOOP_1HZ, 5 with [70,70,70,50,85] vs 5 without [60,60,60,75,80]):
        //    BOTH arms have exact mad == 0, while true mean difference is only +2.0% noise!
        val metrics = HashMap<String, DayMetricPoint>()
        val tags = ArrayList<DayFactorTag>()
        val rng = Random(9701L)

        for (d in 0 until 80) {
            val iso = LocalDate.of(2026, 7, 1).plusDays(d.toLong()).toString()
            val hasTag = d % 2 == 0
            val rec = (66.0 + (if (hasTag) -1.0 else 0.0) + rng.nextDouble(-10.0, 10.0)).roundToInt().toDouble()
            metrics[iso] = DayMetricPoint(iso, rec, 42.0, 62.0, 100.0, 100.0, sourceKind = "WHOOP_EXPORT")
            if (hasTag) tags.add(DayFactorTag(iso, "tie_factor", "Тест совпадений", "Привычка"))
        }
        val liveWith = listOf(70.0, 70.0, 70.0, 50.0, 85.0)
        val liveWithout = listOf(60.0, 60.0, 60.0, 75.0, 80.0)
        for (i in 0 until 5) {
            val isoW = LocalDate.of(2026, 11, 1 + i * 2).toString()
            val isoWo = LocalDate.of(2026, 11, 2 + i * 2).toString()
            metrics[isoW] = DayMetricPoint(isoW, liveWith[i], 45.0, 61.0, 100.0, 100.0, sourceKind = "WHOOP_1HZ")
            metrics[isoWo] = DayMetricPoint(isoWo, liveWithout[i], 45.0, 61.0, 100.0, 100.0, sourceKind = "WHOOP_1HZ")
            tags.add(DayFactorTag(isoW, "tie_factor", "Тест совпадений", "Привычка"))
        }

        val multi = CorrelationEngine.computeImpacts(metrics, tags, minSamplesWith = 5).single()
        assertTrue(
            "HIGH-2: 10-day mad==0 stratum must NOT hijack 80-day export stratum (delta must stay in -6..+5%, got ${multi.deltaRecoveryPct}%)",
            multi.deltaRecoveryPct in -6.0..5.0
        )
        assertTrue("HIGH-2: Pure noise with mad==0 ties must NOT fabricate p < 0.15 (got p=${multi.pValue})", multi.pValue > 0.15)
        assertTrue("HIGH-2: Pure noise must NEVER be EvidenceTier.SIGNIFICANT (got ${multi.evidenceTier})", multi.evidenceTier != EvidenceTier.SIGNIFICANT)

        // Exact single-stratum counterexample: [56,56,56,56,57,58] vs [55,55,55,55,57,59] (true Welch p ≈ 0.53!)
        val singleMetrics = HashMap<String, DayMetricPoint>()
        val singleTags = ArrayList<DayFactorTag>()
        val sWith = listOf(56.0, 56.0, 56.0, 56.0, 57.0, 58.0)
        val sWithout = listOf(55.0, 55.0, 55.0, 55.0, 57.0, 59.0)
        for (i in 0 until 6) {
            val isoW = LocalDate.of(2026, 12, 1 + i * 2).toString()
            val isoWo = LocalDate.of(2026, 12, 2 + i * 2).toString()
            singleMetrics[isoW] = DayMetricPoint(isoW, sWith[i], 45.0, 60.0, 100.0, 100.0, sourceKind = "WHOOP_1HZ")
            singleMetrics[isoWo] = DayMetricPoint(isoWo, sWithout[i], 45.0, 60.0, 100.0, 100.0, sourceKind = "WHOOP_1HZ")
            singleTags.add(DayFactorTag(isoW, "single_tie", "Целые числа", "Привычка"))
        }
        val single = CorrelationEngine.computeImpacts(singleMetrics, singleTags, minSamplesWith = 5).single()
        assertTrue(
            "HIGH-2: Single-stratum integer tie group must preserve real variance (p > 0.20, NOT fabricated 0.0006; got ${single.pValue})",
            single.pValue > 0.20
        )
    }

    // ============================================================================================
    // 4. HIGH-3 + MEDIUM-2 + MEDIUM-3: NAP ON NO_NIGHT_DAY, SHORT NIGHT SURVIVAL & REPOSITORY EDGE CASES
    // ============================================================================================

    @Test
    fun high3Medium2Medium3_noNightDayNapPreservesMorningRunShortNightSurvivesAndWatchZonesRetained() {
        val params = AlgorithmParams(maxHrBpm = 195, wearSite = WhoopWearSite.RIGHT_WRIST)
        val rng = Random(9801L)

        // Scenario A (HIGH-3): Day 1 sleep Dec 24 22:00..Dec 25 06:30, strap off Dec 25 23:00..Dec 26 05:30,
        // Day 2 (NO_NIGHT_DAY): morning 10km run 08:00..08:50 + 35-min afternoon nap 14:00..14:35 + evening desk 14:35..20:00!
        val d1Sleep = RealisticTelemetryFixtures.generateNight1Hz(
            startEpochSec = epoch(2026, 12, 24, 22, 0), totalDurationMin = 510, sleepLatencyMin = 10, seed = 9811L
        )
        val d1Day = RealisticTelemetryFixtures.generateWakingDay1Hz(
            startEpochSec = d1Sleep.endEpochSec + 1L,
            blocks = listOf(RealisticTelemetryFixtures.WakingBlock.CalmDesk(durationMin = 990)), // until ~23:00 Dec 25
            zoneId = zone, seed = 9812L
        )
        val d2Day = RealisticTelemetryFixtures.generateWakingDay1Hz(
            startEpochSec = epoch(2026, 12, 26, 5, 30),
            blocks = listOf(
                RealisticTelemetryFixtures.WakingBlock.CalmDesk(durationMin = 150), // 05:30..08:00
                RealisticTelemetryFixtures.WakingBlock.OutdoorRun(durationMin = 50, startHrBpm = 132, peakHrBpm = 180), // 08:00..08:50
                RealisticTelemetryFixtures.WakingBlock.CalmDesk(durationMin = 310), // 08:50..14:00
                RealisticTelemetryFixtures.WakingBlock.DaytimeNap(durationMin = 35), // 14:00..14:35!
                RealisticTelemetryFixtures.WakingBlock.CalmDesk(durationMin = 325)  // 14:35..20:00
            ),
            zoneId = zone, seed = 9813L
        )
        val fullNoNightStream = (d1Sleep.samples + d1Day.samples + d2Day.samples).sortedBy { it.epochSec }
        val maxEp = fullNoNightStream.last().epochSec
        val dirtyMin2000 = epoch(2026, 12, 26, 19, 0)
        val incStart = DailyRecomputePipeline.computeQueryStartEpoch(fullNoNightStream.first().epochSec, maxEp, true, dirtyMin2000)

        val incRes = DailyRecomputePipeline.recompute(
            DailyRecomputePipeline.RecomputeRequest(
                windowSamples = fullNoNightStream.filter { it.epochSec in incStart..maxEp },
                existingReal = emptyMap(),
                workoutsInWindow = emptyList(),
                params = params, effectiveMaxHr = 195, agePriorBpm = 188,
                initialMaxHrPeaks = emptyList(), illnessDates = emptySet(), causalHrr60ByEndSec = emptyMap(),
                personalStagePrior = PersonalStagePrior(), zone = zone,
                maxDate = LocalDate.of(2026, 12, 26), fullWindowStartDate = LocalDate.of(2026, 12, 24),
                isIncremental = true, dirtyMinEpochSec = dirtyMin2000, hasAnyFullNightAnywhere = true
            )
        )
        val dec26 = incRes.builtSummaries.firstOrNull { it.dateIso == "2026-12-26" }
        assertNotNull("2026-12-26 must be built", dec26)
        assertEquals("HIGH-3: 35-min afternoon nap MUST NOT become a SLEEP_CYCLE -> must stay NO_NIGHT_DATA", "NO_NIGHT_DATA", dec26!!.recoveryStatus)
        assertTrue("HIGH-3: Morning 50-min run Strain MUST NOT be erased by afternoon nap (got ${dec26.strainScore})", dec26.strainScore >= 11.0)

        // Scenario B (MEDIUM-2): Night 1 (8h, wake Dec 20) + 3h afternoon nap (13:00..16:00 Dec 20) +
        // short Night 2 (2h 45m, Dec 20 23:30..Dec 21 02:15, wake Dec 21)!
        fun block(from: Long, to: Long, step: Long, asleep: Boolean, hr: Int): List<OneHzSample> {
            val out = ArrayList<OneHzSample>()
            var s = from
            while (s <= to) {
                out.add(OneHzSample(s, hr + rng.nextInt(-1, 2), motionG = if (asleep) 0.01f else 0.09f, coarseAsleep = asleep, coarseSleepState = if (asleep) 2 else 0))
                s += step
            }
            return out
        }
        val med2Stream = (
            block(epoch(2026, 12, 19, 23, 0), epoch(2026, 12, 20, 7, 0), 1L, true, 55) +
                block(epoch(2026, 12, 20, 7, 1), epoch(2026, 12, 20, 12, 59), 30L, false, 75) +
                block(epoch(2026, 12, 20, 13, 0), epoch(2026, 12, 20, 16, 0), 1L, true, 58) + // 3h nap!
                block(epoch(2026, 12, 20, 16, 1), epoch(2026, 12, 20, 23, 29), 30L, false, 76) +
                block(epoch(2026, 12, 20, 23, 30), epoch(2026, 12, 21, 2, 15), 1L, true, 56) + // 2h 45m Night 2!
                block(epoch(2026, 12, 21, 2, 16), epoch(2026, 12, 21, 9, 0), 30L, false, 74)
            )
        val med2Cycles = PhysiologicalCycleSegmenter.segment(med2Stream, zoneId = zone)
        assertEquals("MEDIUM-2: 3h afternoon nap must NOT delete short 2h45m Night 2 -> both Dec 20 & Dec 21 must exist!", listOf("2026-12-20", "2026-12-21"), med2Cycles.map { it.dateIso })

        // Scenario C (MEDIUM-3a/b/c): Watch hrZones preservation + saturated-night graceful degradation + MaxHR peak retraction
        val satNightStart = epoch(2026, 12, 27, 1, 0)
        val satNight = List(6 * 3600) { k ->
            OneHzSample(satNightStart + k, hrBpm = 0, motionG = 0.01f, coarseAsleep = true, coarseSleepState = 2, opticalSaturated = true)
        }
        val satDayStart = satNightStart + 6 * 3600L
        val satDay = RealisticTelemetryFixtures.generateWakingDay1Hz(
            startEpochSec = satDayStart,
            blocks = listOf(
                RealisticTelemetryFixtures.WakingBlock.CalmDesk(durationMin = 120),
                RealisticTelemetryFixtures.WakingBlock.BriskCommuteWalk(durationMin = 30, targetHrBpm = 115)
            ),
            zoneId = zone, seed = 9819L
        )
        // Workout 1 (MEDIUM-3a): Redmi Watch summary zones without WHOOP coverage & empty redmiMinuteHrJson
        val watchOnlyWorkout = WorkoutEntity(
            id = 42L,
            startTimeSec = satDayStart + 300L,
            endTimeSec = satDayStart + 2100L,
            dateIso = "2026-12-27",
            sportKind = "OUTDOOR_RUN",
            sportTitleRu = "Бег",
            sourceDevice = "Redmi Watch 6 Lite",
            durationSec = 1800,
            distanceMeters = 5000,
            calories = 350,
            avgPaceSecPerKm = null,
            bestPaceSecPerKm = null,
            avgHr = 150,
            maxHr = 168,
            avgCadenceSpm = null,
            avgStrideCm = null,
            strainImpact = 11.0,
            hrZonesSecCsv = "100,400,700,500,100",
            redmiMinuteHrJson = ""
        )
        // Workout 2 (MEDIUM-3c): Redmi Watch minute HR (162 bpm) disproving an earlier WHOOP-only 198 bpm peak on Dec 27
        val w2Start = satDayStart + 7200L
        val watchDisproveJson = (0 until 20).joinToString(",", "{", "}") { m -> "\"${w2Start / 60L + m}\":162.0" }
        val watchConfirmWorkout = WorkoutEntity(
            id = 43L,
            startTimeSec = w2Start,
            endTimeSec = w2Start + 1200L,
            dateIso = "2026-12-27",
            sportKind = "OUTDOOR_RUN",
            sportTitleRu = "Бег",
            sourceDevice = "Redmi Watch 6 Lite",
            durationSec = 1200,
            distanceMeters = 3500,
            calories = 240,
            avgPaceSecPerKm = null,
            bestPaceSecPerKm = null,
            avgHr = 162,
            maxHr = 166,
            avgCadenceSpm = null,
            avgStrideCm = null,
            strainImpact = 9.0,
            hrZonesSecCsv = "0,0,600,600,0",
            redmiMinuteHrJson = watchDisproveJson
        )
        val stalePeak = listOf(MaxHrPeakEvent(dateIso = "2026-12-27", epochSec = w2Start + 300L, sustained20sBpm = 198, dualSensorConfirmed = false))
        // Strip WHOOP samples during Workout 1 so Workout 1 takes Redmi-only path
        val satStream = (satNight + satDay.samples.filterNot { it.epochSec in watchOnlyWorkout.startTimeSec..watchOnlyWorkout.endTimeSec })
            .sortedBy { it.epochSec }

        val med3Res = DailyRecomputePipeline.recompute(
            DailyRecomputePipeline.RecomputeRequest(
                windowSamples = satStream,
                existingReal = emptyMap(),
                workoutsInWindow = listOf(watchOnlyWorkout, watchConfirmWorkout),
                params = params, effectiveMaxHr = 195, agePriorBpm = 188,
                initialMaxHrPeaks = stalePeak, illnessDates = emptySet(), causalHrr60ByEndSec = emptyMap(),
                personalStagePrior = PersonalStagePrior(), zone = zone,
                maxDate = LocalDate.of(2026, 12, 27), fullWindowStartDate = LocalDate.of(2026, 12, 27),
                isIncremental = false, dirtyMinEpochSec = Long.MAX_VALUE, hasAnyFullNightAnywhere = true
            )
        )

        val dec27 = med3Res.builtSummaries.firstOrNull { it.dateIso == "2026-12-27" }
        assertNotNull("MEDIUM-3b: Fully saturated sleep night MUST degrade to NO_NIGHT_DATA instead of dropping the waking day!", dec27)
        assertEquals("NO_NIGHT_DATA", dec27!!.recoveryStatus)
        assertTrue("MEDIUM-3b: Waking Strain must be preserved when sleep is optically saturated (got ${dec27.strainScore})", dec27.strainScore >= 5.0)

        val updatedW1 = med3Res.updatedWorkouts.firstOrNull { it.id == 42L } ?: watchOnlyWorkout
        assertEquals("MEDIUM-3a: Watch summary hrZonesSecCsv must NOT be clobbered when redmiMinuteHrJson is empty", "100,400,700,500,100", updatedW1.hrZonesSecCsv)

        assertTrue(
            "MEDIUM-3c: Unconfirmed WHOOP-only 198 bpm peak on Dec 27 MUST be retracted when Redmi Watch HR disproves it! Got ${med3Res.updatedMaxHrPeaks}",
            med3Res.updatedMaxHrPeaks.none { it.dateIso == "2026-12-27" && it.sustained20sBpm == 198 }
        )
    }

    // ============================================================================================
    // 5. BUG-1 REGRESSION: 5-DAY (120h > 72h!) STREAMING WITH 48h OFF-WRIST BREAK NEVER WIPES NIGHT
    // ============================================================================================

    @Test
    fun fiveDayStreamingWith48hOffWristBreak_neverOverwritesCompletedNightWithPhantomNoNightData() {
        val params = AlgorithmParams(baseSleepNeedMin = 480, maxHrBpm = 195, wearSite = WhoopWearSite.RIGHT_WRIST)

        // Day 1 (Dec 20): Full real night Dec 19 23:00..Dec 20 07:00 + waking Dec 20 07:00..23:00
        val n1 = RealisticTelemetryFixtures.generateNight1Hz(
            startEpochSec = epoch(2026, 12, 19, 23, 0), totalDurationMin = 480, sleepLatencyMin = 10,
            baselineRhrBpm = 56.0, baselineRmssdMs = 58.0, seed = 9901L
        )
        val d1Waking = RealisticTelemetryFixtures.generateWakingDay1Hz(
            startEpochSec = n1.endEpochSec + 1L,
            blocks = listOf(RealisticTelemetryFixtures.WakingBlock.CalmDesk(durationMin = 960)), // 07:00..23:00 Dec 20
            zoneId = zone, seed = 9902L
        )
        // 48-hour off-wrist break: Dec 20 23:00 .. Dec 22 23:00 (ZERO samples!)
        // Day 4 (Dec 23): User puts strap back on and sleeps Dec 22 23:00..Dec 23 07:00 + waking Dec 23 07:00..09:30
        val n2 = RealisticTelemetryFixtures.generateNight1Hz(
            startEpochSec = epoch(2026, 12, 22, 23, 0), totalDurationMin = 480, sleepLatencyMin = 10,
            baselineRhrBpm = 57.0, baselineRmssdMs = 55.0, seed = 9903L
        )
        val d2Waking = RealisticTelemetryFixtures.generateWakingDay1Hz(
            startEpochSec = n2.endEpochSec + 1L,
            blocks = listOf(RealisticTelemetryFixtures.WakingBlock.CalmDesk(durationMin = 150)), // 07:00..09:30 Dec 23
            zoneId = zone, seed = 9904L
        )
        val fullStream = (n1.samples + d1Waking.samples + n2.samples + d2Waking.samples).sortedBy { it.epochSec }
        val minEpoch = fullStream.first().epochSec

        val db = LinkedHashMap<String, DailySummaryEntity>()
        fun runSync(syncEnd: Long, dirtyMin: Long, isInc: Boolean) {
            val maxDate = Instant.ofEpochSecond(syncEnd).atZone(zone).toLocalDate()
            val minDate = Instant.ofEpochSecond(minEpoch).atZone(zone).toLocalDate()
            val fullStart = if (minDate.isBefore(maxDate.minusDays(13))) maxDate.minusDays(13) else minDate
            val qStart = DailyRecomputePipeline.computeQueryStartEpoch(minEpoch, syncEnd, isInc, dirtyMin)
            val res = DailyRecomputePipeline.recompute(
                DailyRecomputePipeline.RecomputeRequest(
                    windowSamples = fullStream.filter { it.epochSec in qStart..syncEnd },
                    existingReal = db,
                    workoutsInWindow = emptyList(),
                    params = params, effectiveMaxHr = 195, agePriorBpm = 188,
                    initialMaxHrPeaks = emptyList(), illnessDates = emptySet(), causalHrr60ByEndSec = emptyMap(),
                    personalStagePrior = PersonalStagePrior(), zone = zone,
                    maxDate = maxDate, fullWindowStartDate = fullStart,
                    isIncremental = isInc, dirtyMinEpochSec = dirtyMin,
                    hasAnyFullNightAnywhere = db.values.any { it.sleepTotalMin >= 180 }
                )
            )
            applyRoomReplace(db, res)
        }

        // Sync 1 (Dec 20 23:00): saves real completed Dec 20 night (460m sleep, Recovery > 0)
        runSync(epoch(2026, 12, 20, 23, 0), minEpoch, isInc = false)
        val dec20Original = db["2026-12-20"]!!
        assertTrue("Dec 20 must initially be a real completed night (>= 420m)", dec20Original.sleepTotalMin >= 420)
        assertTrue("Dec 20 must have real Recovery > 0", dec20Original.recoveryPct > 0)

        // Sync 2 (Dec 23 07:30): user returns after 48h off-wrist break and syncs Dec 23 morning
        runSync(epoch(2026, 12, 23, 7, 30), epoch(2026, 12, 22, 23, 0), isInc = true)

        // Sync 3 (Dec 23 08:30, dirtyMin = Dec 23 07:31 -> queryStartEpoch = Dec 20 07:31!):
        // Exact BUG-1 trigger: Dec 20's sleep (23:00..07:00) is sliced off on the left while Dec 20 waking (07:31..23:00) remains!
        runSync(epoch(2026, 12, 23, 8, 30), epoch(2026, 12, 23, 7, 31), isInc = true)

        val dec20After = db["2026-12-20"]
        assertNotNull("BUG-1: Dec 20 must STILL exist in Room after 72h-window incremental sync!", dec20After)
        assertEquals("BUG-1: Dec 20 MUST NOT be overwritten into NO_NIGHT_DATA!", dec20Original.recoveryStatus, dec20After!!.recoveryStatus)
        assertEquals("BUG-1: Dec 20 sleepTotalMin must remain intact!", dec20Original.sleepTotalMin, dec20After.sleepTotalMin)
        assertEquals("BUG-1: Dec 20 recoveryPct must remain intact!", dec20Original.recoveryPct, dec20After.recoveryPct)
        assertNotNull("Dec 23 must also be saved cleanly", db["2026-12-23"])
    }

    // ============================================================================================
    // 6. BUG-2 REGRESSION: LYING CALMLY IN BED WITH PHONE (WAKE=0) IS NEVER SWALLOWED INTO SLEEP
    // ============================================================================================

    @Test
    fun lyingCalmlyInBedScrollingPhoneWake0_neverSwallowedByBoundaryRefinerBeforeOrAfterSleep() {
        val params = AlgorithmParams(baseSleepNeedMin = 480, wearSite = WhoopWearSite.RIGHT_WRIST)
        val rng = Random(9951L)

        // Realistic real-world night:
        //  - 23:00..00:00 (60m): Lying calmly in bed scrolling phone under warm blanket (+6 bpm, 0.02g, 34.6°C, WAKE=0)
        //  - 00:00..07:00 (7h):  Genuine sleep (HR 57, 0.01g, 34.7°C, SLEEP=2)
        //  - 07:00..08:00 (60m): Lying calmly in bed scrolling phone after waking (+6 bpm, 0.02g, 34.6°C, WAKE=0)
        val prePhoneStart = epoch(2026, 12, 21, 23, 0)
        val sleepStart = epoch(2026, 12, 22, 0, 0)
        val sleepEnd = epoch(2026, 12, 22, 7, 0)
        val postPhoneEnd = epoch(2026, 12, 22, 8, 0)

        val stream = ArrayList<OneHzSample>()
        var t = prePhoneStart
        while (t <= postPhoneEnd) {
            val isSleep = t in sleepStart..sleepEnd
            stream.add(
                OneHzSample(
                    epochSec = t,
                    hrBpm = if (isSleep) 57 + rng.nextInt(-2, 3) else 63 + rng.nextInt(-2, 3),
                    motionG = if (isSleep) 0.010f else 0.022f,
                    coarseAsleep = isSleep,
                    coarseSleepState = if (isSleep) 2 else 0, // Explicit WAKE(0) while scrolling phone!
                    skinTempC = if (isSleep) 34.7f else 34.6f
                )
            )
            t++
        }

        val cycles = PhysiologicalCycleSegmenter.segment(stream, zoneId = zone, wearProfile = params.wearSite.profile())
        assertEquals(1, cycles.size)
        val cyc = cycles.first()
        // Allow only the standard 10-min SETTLE_LEAD_IN_SEC before sleepStart — NEVER swallowing the 60m WAKE(0) phone scrolling!
        assertTrue(
            "BUG-2: 60m pre-sleep phone scrolling (WAKE=0) must NOT be swallowed (sleepStart drifted by ${(sleepStart - cyc.sleepStartSec) / 60}m)",
            sleepStart - cyc.sleepStartSec <= 12L * 60L
        )
        assertTrue(
            "BUG-2: 60m post-wake phone scrolling (WAKE=0) must NOT be swallowed (sleepEnd drifted by ${(cyc.sleepEndSec - sleepEnd) / 60}m)",
            cyc.sleepEndSec - sleepEnd <= 2L * 60L
        )
    }
}
