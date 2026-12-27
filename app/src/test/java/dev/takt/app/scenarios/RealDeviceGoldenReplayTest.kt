package dev.takt.app.scenarios

import dev.takt.app.compute.AlgorithmParams
import dev.takt.app.compute.BaselineHistory
import dev.takt.app.compute.OneHzSample
import dev.takt.app.compute.SleepStageEngine
import dev.takt.app.compute.baseline.PersonalBaselineEngine
import dev.takt.app.compute.extract.MaxHrEstimator
import dev.takt.app.compute.pipeline.DailyRecomputePipeline
import dev.takt.app.compute.sleep.PersonalStagePrior
import dev.takt.app.compute.strain.PhysiologicalCycleSegmenter
import dev.takt.app.compute.strain.WhoopWearSite
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.time.Instant
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Real-Device Production Pipeline Replay & Paired WHOOP Benchmark:
 * Replays real raw 1Hz WHOOP 5.0 MG telemetry pulled from the user's phone via
 * `./tools/pull_golden_1hz.sh` (`app/src/test/local_golden_1hz/real_1hz_window.csv`) through the
 * EXACT production `DailyRecomputePipeline.recompute(...)` with identical `null` field semantics
 * (missing `activityClass` / `stepCadence` stay `null`, never coerced to `0`), identical bundled
 * WHOOP export baselines, full-vs-incremental equivalence verification, paired WHOOP comparison,
 * and automatic slice/mask edge mutations.
 */
class RealDeviceGoldenReplayTest {

    private val zone: ZoneId = ZoneId.of("Europe/Moscow")

    private fun resolveGoldenCsv(): File? {
        val candidates = listOf(
            File("src/test/local_golden_1hz/real_1hz_window.csv"),
            File("app/src/test/local_golden_1hz/real_1hz_window.csv")
        )
        return candidates.firstOrNull { it.exists() && it.length() > 100L }
    }

    private fun loadReal1HzSamples(file: File): List<OneHzSample> {
        val out = ArrayList<OneHzSample>(65_536)
        file.bufferedReader().useLines { lines ->
            lines.drop(1).forEach { line ->
                if (line.isBlank()) return@forEach
                val parts = parseSimpleCsvLine(line)
                if (parts.size < 8) return@forEach
                val ep = parts[0].trim().toLongOrNull() ?: return@forEach
                val hr = parts[1].trim().toIntOrNull() ?: 0
                val rr = if (parts[2].isBlank()) emptyList() else parts[2].split(',').mapNotNull { it.trim().toIntOrNull() }
                val mot = parts[3].trim().takeIf { it.isNotEmpty() }?.toFloatOrNull()
                val temp = parts[4].trim().takeIf { it.isNotEmpty() }?.toFloatOrNull()
                val spo2 = parts[5].trim().takeIf { it.isNotEmpty() }?.toFloatOrNull()?.roundToInt()
                val coarse = parts[6].trim().toIntOrNull() ?: 0
                val sat = parts[7].trim() == "1" || parts[7].trim().equals("true", ignoreCase = true)
                // Preserve exact production nullability: blank CSV field -> null (NEVER coerce to 0!)
                val cad = parts.getOrNull(8)?.trim()?.takeIf { it.isNotEmpty() }?.toIntOrNull()
                val act = parts.getOrNull(9)?.trim()?.takeIf { it.isNotEmpty() }?.toIntOrNull()
                val sqLv = parts.getOrNull(10)?.trim()?.takeIf { it.isNotEmpty() }?.toFloatOrNull()
                out.add(
                    OneHzSample(
                        epochSec = ep,
                        hrBpm = hr,
                        rrMs = rr,
                        motionG = mot,
                        skinTempC = temp,
                        spo2Pct = spo2,
                        coarseAsleep = coarse == 2,
                        coarseSleepState = coarse,
                        opticalSaturated = sat,
                        stepCadence = cad,
                        activityClass = act,
                        signalQualityLogVar = sqLv
                    )
                )
            }
        }
        return out.sortedBy { it.epochSec }
    }

    private fun parseSimpleCsvLine(line: String): List<String> {
        val out = ArrayList<String>(12)
        val sb = StringBuilder()
        var inQuotes = false
        for (ch in line) {
            when {
                ch == '"' -> inQuotes = !inQuotes
                ch == ',' && !inQuotes -> {
                    out.add(sb.toString())
                    sb.setLength(0)
                }
                else -> sb.append(ch)
            }
        }
        out.add(sb.toString())
        return out
    }

    @Test
    fun replayRealDevice1HzWindowAndAutomaticEdgeMutations() {
        val csvFile = resolveGoldenCsv()
        assumeTrue(
            "No local golden 1Hz dump found (run ./tools/pull_golden_1hz.sh with phone connected to enable real-device replay).",
            csvFile != null
        )

        val samples = loadReal1HzSamples(csvFile!!)
        assertTrue("Real 1Hz dump should contain >= 1000 samples", samples.size >= 1000)

        val baseParams = AlgorithmParams(wearSite = WhoopWearSite.RIGHT_WRIST)
        val bundle = runCatching { RealisticTelemetryFixtures.loadBundledWhoopExport(baseParams) }.getOrNull()
        val exportDays = bundle?.dailySummaries?.sortedBy { it.dateIso }.orEmpty()
        val exportByDate = exportDays.associateBy { it.dateIso }
        val params = if (bundle?.calibratedStrain != null) {
            baseParams.copy(strainCalibration = bundle.calibratedStrain)
        } else baseParams

        val realPrior = if (exportDays.isNotEmpty()) {
            PersonalBaselineEngine.computePersonalStagePrior(exportDays, zoneId = zone)
        } else PersonalStagePrior()

        val minEpoch = samples.first().epochSec
        val maxEpoch = samples.last().epochSec
        val minDate = Instant.ofEpochSecond(minEpoch).atZone(zone).toLocalDate()
        val maxDate = Instant.ofEpochSecond(maxEpoch).atZone(zone).toLocalDate()
        val fullStartDate = if (minDate.isBefore(maxDate.minusDays(13))) maxDate.minusDays(13) else minDate
        val agePrior = MaxHrEstimator.agePriorBpm(params.ageYears, params.isFemale)
        val effectiveMaxHr = MaxHrEstimator.resolve(params, emptyList(), maxDate).effectiveMaxHrBpm

        // 1. Run EXACT production DailyRecomputePipeline (full window)
        val fullResult = DailyRecomputePipeline.recompute(
            DailyRecomputePipeline.RecomputeRequest(
                windowSamples = samples,
                existingReal = exportByDate,
                workoutsInWindow = emptyList(),
                params = params,
                effectiveMaxHr = effectiveMaxHr,
                agePriorBpm = agePrior,
                initialMaxHrPeaks = emptyList(),
                illnessDates = emptySet(),
                causalHrr60ByEndSec = emptyMap(),
                personalStagePrior = realPrior,
                zone = zone,
                maxDate = maxDate,
                fullWindowStartDate = fullStartDate,
                isIncremental = false,
                dirtyMinEpochSec = Long.MAX_VALUE,
                hasAnyFullNightAnywhere = exportDays.any { it.sleepTotalMin >= 180 }
            )
        )

        val built = fullResult.builtSummaries.sortedBy { it.dateIso }
        val dates = built.map { it.dateIso }
        assertEquals("Real 1Hz production pipeline must emit strictly unique dateIso", dates.size, dates.toSet().size)
        assertTrue("Real 1Hz production pipeline must produce >= 3 cycles", built.size >= 3)

        val cycByDate = fullResult.segmentedCycles.associateBy { it.dateIso }
        for (d in built) {
            val cyc = cycByDate[d.dateIso]
            val wakingCount = cyc?.let { c -> samples.count { it.epochSec in c.wakingStartSec..c.wakingEndSec } } ?: 0
            if (d.sleepTotalMin >= 120) {
                val deepPct = (d.deepMin * 100.0 / d.sleepTotalMin).roundToInt()
                val remPct = (d.remMin * 100.0 / d.sleepTotalMin).roundToInt()
                val lightPct = (d.lightMin * 100.0 / d.sleepTotalMin).roundToInt()
                println(
                    "GOLDEN_1HZ ${d.dateIso} [SLEEP]: rec=${d.recoveryPct}%(${d.recoveryStatus}) " +
                        "total=${d.sleepTotalMin}m eff=${d.sleepEfficiencyPct}% " +
                        "deep=${d.deepMin}m(${deepPct}%) light=${d.lightMin}m(${lightPct}%) rem=${d.remMin}m(${remPct}%) awake=${d.awakeMin}m | " +
                        "hrv=${d.hrvRmssdMs.roundToInt()} rhr=${d.rhrBpm.roundToInt()} conf=${d.sleepStageConfidence} | " +
                        "strain=${d.strainScore} stress=${d.stressScore0To3}(${d.stressLevelRu})"
                )
                assertTrue("Real night ${d.dateIso} Recovery (${d.recoveryPct}%) must be in 1..99", d.recoveryPct in 1..99)
                assertTrue("Real night ${d.dateIso} Deep% ($deepPct%) must stay <= 55%", deepPct <= 55)
                assertTrue("Real night ${d.dateIso} Light% ($lightPct%) must stay >= 25%", lightPct >= 25)
            } else {
                println(
                    "GOLDEN_1HZ ${d.dateIso} [NO_NIGHT]: wakingSamples=$wakingCount strain=${d.strainScore} " +
                        "stress=${d.stressScore0To3}(${d.stressLevelRu})"
                )
            }
            if (wakingCount >= 4 * 3600) {
                assertTrue(
                    "Real waking day ${d.dateIso} (${wakingCount}s) must produce valid daytime stress (got ${d.stressScore0To3} / ${d.stressLevelRu})",
                    d.stressLevelRu != "Нет данных" && d.stressScore0To3 in 0.1..3.0
                )
            }

            // Paired official WHOOP comparison for overlapping dates
            val ref = exportByDate[d.dateIso]
            if (ref != null && ref.sleepTotalMin >= 120 && d.sleepTotalMin >= 120) {
                println(
                    "PAIRED_WHOOP ${d.dateIso}: " +
                        "Rec TAKT=${d.recoveryPct}% vs WHOOP=${ref.recoveryPct}% (err=${d.recoveryPct - ref.recoveryPct}) | " +
                        "Sleep TAKT=${d.sleepTotalMin}m vs WHOOP=${ref.sleepTotalMin}m | " +
                        "HRV TAKT=${d.hrvRmssdMs.roundToInt()} vs WHOOP=${ref.hrvRmssdMs.roundToInt()} | " +
                        "RHR TAKT=${d.rhrBpm.roundToInt()} vs WHOOP=${ref.rhrBpm.roundToInt()} | " +
                        "Strain TAKT=${d.strainScore} vs WHOOP=${ref.strainScore}"
                )
            }
        }

        // 2. Full vs Incremental equivalence on the REAL 1Hz device stream (last 6h arriving as incremental sync)
        val dirtyCutoff = maxEpoch - 6L * 3600L
        val incQueryStart = DailyRecomputePipeline.computeQueryStartEpoch(minEpoch, maxEpoch, isIncremental = true, dirtyMinEpochSec = dirtyCutoff)
        val incSamples = samples.filter { it.epochSec >= incQueryStart }
        val existingWithFull = exportByDate + built.associateBy { it.dateIso }
        val incResult = DailyRecomputePipeline.recompute(
            DailyRecomputePipeline.RecomputeRequest(
                windowSamples = incSamples,
                existingReal = existingWithFull,
                workoutsInWindow = emptyList(),
                params = params,
                effectiveMaxHr = effectiveMaxHr,
                agePriorBpm = agePrior,
                initialMaxHrPeaks = emptyList(),
                illnessDates = emptySet(),
                causalHrr60ByEndSec = emptyMap(),
                personalStagePrior = realPrior,
                zone = zone,
                maxDate = maxDate,
                fullWindowStartDate = fullStartDate,
                isIncremental = true,
                dirtyMinEpochSec = dirtyCutoff,
                hasAnyFullNightAnywhere = true
            )
        )
        val fullLatest = built.last()
        val incLatest = incResult.builtSummaries.firstOrNull { it.dateIso == fullLatest.dateIso }
        assertTrue("Incremental real-device recompute must include latest date ${fullLatest.dateIso}", incLatest != null)
        assertEquals("Full vs incremental Sleep total must match on ${fullLatest.dateIso}", fullLatest.sleepTotalMin, incLatest!!.sleepTotalMin)
        assertEquals("Full vs incremental Recovery must match on ${fullLatest.dateIso}", fullLatest.recoveryPct, incLatest.recoveryPct)
        assertTrue(
            "Full vs incremental Strain must match within 0.2 on ${fullLatest.dateIso} (${fullLatest.strainScore} vs ${incLatest.strainScore})",
            abs(fullLatest.strainScore - incLatest.strainScore) <= 0.2
        )

        // 3. Automatic slice/mask mutations on REAL 1Hz stream
        val wear = params.wearSite.profile()
        val emptyBase = BaselineHistory(emptyList(), emptyList(), emptyList(), emptyList())
        val latestSleep = fullResult.segmentedCycles.lastOrNull { it.kind == PhysiologicalCycleSegmenter.CycleKind.SLEEP_CYCLE }
        if (latestSleep != null) {
            val wakingOnly = samples.filter { it.epochSec in latestSleep.wakingStartSec..latestSleep.wakingEndSec }
            if (wakingOnly.size >= 600) {
                val mutatedNoNight = PhysiologicalCycleSegmenter.segmentUnownedNoNightDays(wakingOnly, emptyList(), zoneId = zone)
                assertTrue("Sleep-cutout mutation on real waking data must emit a NO_NIGHT_DAY", mutatedNoNight.isNotEmpty())
            }
            val latestSleepSpan = samples.filter { it.epochSec in latestSleep.sleepStartSec..latestSleep.sleepEndSec }
            if (latestSleepSpan.size >= 1800) {
                val noRrSpan = latestSleepSpan.map { it.copy(rrMs = emptyList()) }
                val noRrAnalysis = SleepStageEngine.analyzeNight(noRrSpan, emptyBase, params, zoneId = zone, personalStagePrior = realPrior)
                if (noRrAnalysis != null && noRrAnalysis.totalSleepMin >= 120) {
                    val deepPct = noRrAnalysis.deepMin * 100.0 / noRrAnalysis.totalSleepMin
                    assertTrue("RR-stripped real night must stay <= 50% Deep (got $deepPct%)", deepPct <= 50.0)
                    assertTrue("RR-stripped real night must flag low confidence (< 0.55), got ${noRrAnalysis.stageConfidence0To1}", noRrAnalysis.stageConfidence0To1 < 0.55)
                }
            }
        }
    }
}
