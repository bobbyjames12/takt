package dev.takt.app.compute

import dev.takt.app.compute.recovery.NocturnalAutonomicAnalyzer
import dev.takt.app.compute.signal.BeatQualityFilter
import dev.takt.app.compute.signal.ExtractionMode
import dev.takt.app.compute.sleep.CircadianAndSleepQualityEngine
import dev.takt.app.compute.sleep.HsmmSleepDecoder
import dev.takt.app.compute.sleep.PersonalStagePrior
import dev.takt.app.compute.sleep.PureRrSleepNetEngine
import dev.takt.app.compute.sleep.SpO2NightAnalyzer
import dev.takt.app.compute.sleep.SleepFeatureExtractor
import dev.takt.app.compute.strain.WhoopWearSite
import java.time.Instant
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Sleep v2 facade orchestrating:
 *  - [SleepFeatureExtractor]: 30s multimodal features (HR, RMSSD, wear-site motion, CRC RSA SNR,
 *    spectral HFnu, Poincare SD1/SD2, nocturnal distal skin temperature delta).
 *  - [HsmmSleepDecoder]: Explicit-Duration Hidden Semi-Markov Viterbi with 90-min ultradian prior
 *    + SOL / WASO / awakenings extraction.
 *  - [CircadianAndSleepQualityEngine]: adaptive personal sleep need + strict circadian SRI/phase
 *    alignment + composite Sleep Score.
 *  - [NocturnalAutonomicAnalyzer]: SWS / second-half anchored morning HRV + nocturnal HR Dip %.
 */
object SleepStageEngine {

    fun analyzeNight(
        samples: List<OneHzSample>,
        baseline: BaselineHistory,
        params: AlgorithmParams,
        priorSleepDebtMin: Int = 0,
        dayStrainForNeed: Double = 8.0,
        napCreditMin: Int = 0,
        gapDays: Int = 1,
        priorSleepWindows: List<Pair<Long, Long>> = emptyList(),
        zoneId: ZoneId = ZoneId.systemDefault(),
        personalStagePrior: PersonalStagePrior = PersonalStagePrior()
    ): SleepAnalysis? {
        if (samples.size < 300) return null
        val sorted = samples.sortedBy { it.epochSec }
        val t0 = sorted.first().epochSec
        val tEnd = sorted.last().epochSec
        val wearProfile = params.wearSite.profile()

        // 1. Single-pass adaptive NN cleaning via BeatQualityFilter (Lipponen & Tarvainen 2019)
        val beatStream = BeatQualityFilter.extract(sorted, wearProfile = wearProfile, mode = ExtractionMode.NOCTURNAL)
        val allBeats = beatStream.cleanBeats.map { HrvAndStressEngine.TimedBeat(it.timeMs, it.rrMs, it.rawIndex) }

        // 2. Parallel Layer-2 branch (A): Stage-free Nocturnal Autonomic Extraction (ZERO HSMM dependency!)
        val autonomic = NocturnalAutonomicAnalyzer.analyze(
            sortedSamples = sorted,
            beatStream = beatStream,
            wearProfile = wearProfile
        )

        // 3. Parallel Layer-2 branch (B): Stage-free SpO2 over signal-only quiet-sleep mask
        val spo2 = SpO2NightAnalyzer.analyze(
            sorted = sorted,
            asleepEpochBuckets = autonomic.quietAsleepEpochBuckets,
            t0 = t0,
            motionQuietG = wearProfile.sleepMotionActiveThresholdG
        )

        // 4. Parallel Layer-2 branch (C): Multimodal 30s features + HSMM sleep staging (UI / sleep tab only)
        val features = SleepFeatureExtractor.extract(
            sortedSamples = sorted,
            allBeats = allBeats,
            wearProfile = wearProfile
        )
        if (features.size < 4) return null
        val validHrCount = features.count { it.hr.isFinite() && it.hr > 30.0 }
        if (validHrCount < 4) return null

        // Primary end-to-end 4-class Pure-RR Neural Network (TaktRrSleepNet v2, 238 PSG nights, 24M-weighted);
        // falls back cleanly to HsmmSleepDecoder only when RR coverage is insufficient (< 35% or < 15 min).
        val decoded = PureRrSleepNetEngine.decodeNightOrNull(sorted, features)
            ?: HsmmSleepDecoder.decode(features, personalPrior = personalStagePrior)
        val decodedEpochs = decoded.epochs
        val n = decodedEpochs.size
        if (n < 4) return null

        // Hamilton largest-remainder apportionment guarantees awake + light + deep + rem == (n * 0.5).roundToInt()
        val rawCounts = intArrayOf(
            decodedEpochs.count { it.stage == SleepStage.AWAKE },
            decodedEpochs.count { it.stage == SleepStage.LIGHT },
            decodedEpochs.count { it.stage == SleepStage.DEEP },
            decodedEpochs.count { it.stage == SleepStage.REM }
        )
        val totalInBedMin = maxOf(1, (n * 0.5).roundToInt())
        val stageMins = IntArray(4) { rawCounts[it] / 2 }
        var remMinToAssign = totalInBedMin - stageMins.sum()
        for (idx in intArrayOf(1, 2, 3, 0)) {
            if (remMinToAssign > 0 && rawCounts[idx] % 2 == 1) {
                stageMins[idx]++
                remMinToAssign--
            }
        }
        val awakeMin = stageMins[0]
        val lightMin = stageMins[1]
        val deepMin = stageMins[2]
        val remMin = stageMins[3]
        val totalSleepMin = lightMin + deepMin + remMin
        val timeInBedMin = maxOf(1, totalSleepMin + awakeMin)
        val efficiencyPct = ((totalSleepMin * 100.0) / timeInBedMin).roundToInt().coerceIn(0, 100)

        // 3. Adaptive personal sleep need + faster-decaying sleep debt (0.72^gapDays, cap 150m)
        val effectiveBaseNeed = (params.learnedSleepNeedMin ?: params.baseSleepNeedMin).coerceIn(390, 570)
        val strainExtraMin = (((dayStrainForNeed - 8.0).coerceAtLeast(0.0)) * 3.5).roundToInt().coerceAtMost(45)
        val effectiveNapCredit = napCreditMin.coerceIn(0, 90)
        val nightBaseTarget = (effectiveBaseNeed + strainExtraMin - effectiveNapCredit).coerceIn(360, 570)
        val carriedDebt = (priorSleepDebtMin * 0.72.pow(gapDays.coerceIn(1, 7))).roundToInt().coerceIn(0, 150)
        val sleepNeedMin = (nightBaseTarget + (carriedDebt * 0.25).roundToInt()).coerceIn(390, 600)
        val newDebtMin = if (totalSleepMin < 120) {
            carriedDebt
        } else {
            (carriedDebt + (nightBaseTarget - totalSleepMin)).coerceIn(0, 150)
        }

        // 4. Strict circadian regularity (respecting personal learned chronotype!) & composite Sleep Quality score
        val circadian = CircadianAndSleepQualityEngine.evaluateCircadian(
            sleepStartEpochSec = t0,
            sleepEndEpochSec = tEnd,
            priorSleepWindows = priorSleepWindows,
            zoneId = zoneId,
            personalChronotypeBedNoonMin = personalStagePrior.personalChronotypeBedNoonMin
        )
        val quality = CircadianAndSleepQualityEngine.evaluateQuality(
            totalSleepMin = totalSleepMin,
            sleepNeedMin = sleepNeedMin,
            deepMin = deepMin,
            remMin = remMin,
            efficiencyPct = efficiencyPct,
            wasoMin = decoded.wasoMin,
            circadian = circadian,
            stageConfidence0To1 = decoded.stageConfidence0To1
        )

        // 5. Consume stage-free nocturnal autonomic outputs (never reads HSMM Deep/REM!)
        val avgTemp = autonomic.skinTempC.value
        val tempDelta = if (avgTemp != null && baseline.skinTempValues.size >= 5) {
            avgTemp - HrvAndStressEngine.median(baseline.skinTempValues)
        } else null
        val avgSpo2 = spo2.medianPct

        return SleepAnalysis(
            startEpochSec = t0,
            endEpochSec = tEnd,
            totalSleepMin = totalSleepMin,
            awakeMin = awakeMin,
            lightMin = lightMin,
            deepMin = deepMin,
            remMin = remMin,
            efficiencyPct = efficiencyPct,
            sleepPerformancePct = quality.compositePerformancePct,
            sleepNeedMin = sleepNeedMin,
            sleepDebtMin = newDebtMin,
            sleepRhrBpm = autonomic.rhrBpm.value,
            sleepHrvRmssdMs = autonomic.hrvRmssdMs.value,
            sdnnIndexMs = autonomic.sdnnIndexMs.value,
            respiratoryRateBpm = autonomic.respiratoryRateBpm.value,
            avgSkinTempC = avgTemp,
            skinTempDeltaC = tempDelta,
            avgSpo2Pct = avgSpo2,
            epochs = decodedEpochs,
            napMin = effectiveNapCredit,
            sleepOnsetLatencyMin = decoded.sleepOnsetLatencyMin,
            wasoMin = decoded.wasoMin,
            awakeningsCount = decoded.awakeningsCount,
            restorativePct = quality.restorativePct,
            sleepSriPct = circadian.sriPct,
            circadianScorePct = circadian.circadianScorePct,
            circadianRecoveryPenaltyPct = circadian.recoveryPenaltyPct,
            circadianNoteRu = circadian.noteRu,
            hrDipPct = autonomic.hrDip?.dipPct,
            hrNadirProgress0To1 = autonomic.hrDip?.nadirProgress0To1,
            spo2LowPct = spo2.p10Pct,
            spo2DesatPerHour = spo2.desatPerHour,
            spo2ValidMin = spo2.validMin,
            hrvQuality = autonomic.hrvRmssdMs.quality,
            hrvValidWindows = autonomic.hrvRmssdMs.coverage.validWindows,
            rhrQuality = autonomic.rhrBpm.quality,
            stageConfidence0To1 = decoded.stageConfidence0To1
        )
    }

    /**
     * Detect qualifying daytime naps from waking 1Hz samples using awake-only median HR & asleep density.
     * When [isCycleOpen] is true, ignores any trailing sleep episode ending within 20 min of the live
     * stream tail so the ongoing onset of tonight's main sleep (< 150 min so far) is NEVER misclassified
     * as a daytime nap during hourly background syncs!
     */
    fun detectDaytimeNaps(
        wakingSamples: List<OneHzSample>,
        awakeMedianHr: Double,
        isCycleOpen: Boolean = false
    ): Int {
        val asleepOnly = wakingSamples.filter { it.coarseAsleep || it.coarseSleepState == 2 }
        if (asleepOnly.size < 600) return 0
        val liveTailCutoffSec = if (isCycleOpen && wakingSamples.isNotEmpty()) {
            wakingSamples.maxOf { it.epochSec } - 1200L
        } else {
            Long.MAX_VALUE
        }
        var totalNapSec = 0L
        var epStart = asleepOnly.first().epochSec
        var epEnd = epStart
        var hrSum = 0.0
        var hrCount = 0
        var asleepCount = 1

        fun flushEpisode() {
            if (isCycleOpen && epEnd >= liveTailCutoffSec) return
            val dur = epEnd - epStart
            if (dur >= 1200L && asleepCount >= (dur * 0.50).toInt() && hrCount >= 30) {
                val avgHr = hrSum / hrCount
                if (awakeMedianHr <= 0.0 || avgHr <= awakeMedianHr - 4.0) {
                    totalNapSec += minOf(dur, asleepCount.toLong())
                }
            }
        }

        val first = asleepOnly.first()
        if (!first.opticalSaturated && first.hrBpm in 35..140) { hrSum += first.hrBpm; hrCount++ }

        for (i in 1 until asleepOnly.size) {
            val s = asleepOnly[i]
            if (s.epochSec - epEnd > 600L) {
                flushEpisode()
                epStart = s.epochSec
                hrSum = 0.0
                hrCount = 0
                asleepCount = 1
            } else {
                asleepCount++
            }
            epEnd = s.epochSec
            if (!s.opticalSaturated && s.hrBpm in 35..140) { hrSum += s.hrBpm; hrCount++ }
        }
        flushEpisode()
        return (totalNapSec / 60L).toInt().coerceIn(0, 180)
    }

    data class SleepRegularityResult(
        val sriPct: Int,
        val bedtimeStdMin: Int,
        val wakeStdMin: Int,
        val nightsUsed: Int
    )

    /**
     * Sleep Regularity Index (SRI, 0..100%) per Phillips et al. 2017 / Windred et al. 2024:
     * fraction of consecutive 24h minute-pairs sharing the same sleep/wake state, rescaled to 0..100.
     * Uses noon-centered coordinates so cross-midnight bedtimes (23:45 vs 00:15) have std ~15 min.
     */
    fun computeSleepRegularityIndex(
        sleepWindows: List<Pair<Long, Long>>,
        zoneId: ZoneId = ZoneId.systemDefault()
    ): SleepRegularityResult? {
        val valid = sleepWindows
            .filter { (start, end) -> end > start && (end - start) in 10_800L..57_600L }
            .sortedBy { it.first }
            .takeLast(14)
        if (valid.size < 3) return null

        val latestEnd = valid.last().second
        val recent = valid.filter { latestEnd - it.first <= 21L * 86_400L }
        if (recent.size < 3) return null

        // Build minute-resolution sleep occupancy AND observability masks over [firstStartMin..lastEndMin].
        // Consecutive sleeps separated by <= 28h form a contiguous observed span (even extreme 24–27h late
        // shifts remain observed and honestly penalized); multi-day off-wrist gaps (> 28h between sleeps)
        // stay unobserved so skipped nights NEVER tank SRI or inflate SRI via fake 24h awake==awake pairs.
        val firstStartMin = recent.first().first / 60L
        val lastEndMin = recent.last().second / 60L
        val spanMins = (lastEndMin - firstStartMin).toInt()
        if (spanMins !in 1440..35_000) return null

        val asleepMask = BooleanArray(spanMins)
        val observedMask = BooleanArray(spanMins)
        val bedNoonMins = ArrayList<Double>(recent.size)
        val wakeNoonMins = ArrayList<Double>(recent.size)
        var prevEndIdx = -1
        val maxConsecutiveWakeGapMin = 28 * 60

        for ((startSec, endSec) in recent) {
            val startZdt = Instant.ofEpochSecond(startSec).atZone(zoneId)
            val endZdt = Instant.ofEpochSecond(endSec).atZone(zoneId)
            val bedMinOfDay = startZdt.hour * 60 + startZdt.minute
            val wakeMinOfDay = endZdt.hour * 60 + endZdt.minute
            bedNoonMins.add(((bedMinOfDay - 720 + 1440) % 1440).toDouble())
            wakeNoonMins.add(((wakeMinOfDay - 720 + 1440) % 1440).toDouble())

            val sIdx = ((startSec / 60L) - firstStartMin).toInt().coerceIn(0, spanMins)
            val eIdx = ((endSec / 60L) - firstStartMin).toInt().coerceIn(sIdx, spanMins)
            for (k in sIdx until eIdx) {
                asleepMask[k] = true
                observedMask[k] = true
            }
            if (prevEndIdx in 0..sIdx && (sIdx - prevEndIdx) <= maxConsecutiveWakeGapMin) {
                for (k in prevEndIdx until sIdx) observedMask[k] = true
            }
            prevEndIdx = maxOf(prevEndIdx, eIdx)
        }

        var totalPairs = 0L
        var totalMatches = 0L
        for (i in 0 until (spanMins - 1440)) {
            if (observedMask[i] && observedMask[i + 1440]) {
                totalPairs++
                if (asleepMask[i] == asleepMask[i + 1440]) totalMatches++
            }
        }
        if (totalPairs < 1440L) return null

        val agreement = totalMatches.toDouble() / totalPairs.toDouble()
        val sriPct = (200.0 * (agreement - 0.5)).roundToInt().coerceIn(0, 100)
        val bedStd = HrvAndStressEngine.stddev(bedNoonMins)?.roundToInt() ?: 0
        val wakeStd = HrvAndStressEngine.stddev(wakeNoonMins)?.roundToInt() ?: 0
        return SleepRegularityResult(
            sriPct = sriPct,
            bedtimeStdMin = bedStd,
            wakeStdMin = wakeStd,
            nightsUsed = recent.size
        )
    }

    fun isOptimalLightSleepWakeMoment(
        recentHrBpm: List<Int>,
        recentRrMs: List<Int>,
        recentMotionG: List<Float>,
        personalRhrBpm: Double,
        personalHrvMs: Double,
        sensitivity: Float = 1.0f,
        wearSite: WhoopWearSite = WhoopWearSite.LEFT_WRIST
    ): Boolean {
        if (recentHrBpm.size < 15) return false
        val avgHr = recentHrBpm.average()
        val hrAboveRhr = avgHr - personalRhrBpm
        val hrStd = HrvAndStressEngine.stddev(recentHrBpm.map { it.toDouble() }) ?: 0.0

        val avgMotion = if (recentMotionG.isNotEmpty()) recentMotionG.average() else 0.0
        val motionThreshold = wearSite.profile().smartAlarmMotionThresholdG / sensitivity.coerceIn(0.5f, 2.0f)

        if (avgMotion >= motionThreshold && hrAboveRhr >= 2.0) return true

        val inLightHrBand = hrAboveRhr in 3.0..14.0 && hrStd in 0.8..7.0
        if (!inLightHrBand) return false

        val cleanRr = recentRrMs.filter { it in 300..2000 }
        if (cleanRr.size >= 10) {
            val sqDiffs = ArrayList<Double>(cleanRr.size)
            for (i in 1 until cleanRr.size) {
                val prev = cleanRr[i - 1].toDouble()
                val cur = cleanRr[i].toDouble()
                if (abs(cur - prev) / prev <= 0.20) {
                    val d = cur - prev
                    sqDiffs.add(d * d)
                }
            }
            if (sqDiffs.size >= 6) {
                val liveRmssd = sqrt(sqDiffs.average())
                if (liveRmssd > personalHrvMs * 1.25) return false
            }
        }
        return true
    }
}
