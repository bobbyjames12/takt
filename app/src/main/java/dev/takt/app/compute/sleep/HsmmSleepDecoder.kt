package dev.takt.app.compute.sleep

import dev.takt.app.compute.HrvAndStressEngine
import dev.takt.app.compute.SleepEpoch
import dev.takt.app.compute.SleepStage
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln

/**
 * Dirichlet-shrunk personal sleep architecture & chronotype priors learned from the user's
 * own multi-week history (WHOOP export or live 1Hz).
 */
data class PersonalStagePrior(
    val deepLogBias: Double = 0.0,                 // clamped [-0.18, +0.20] (correlated-epoch tempered)
    val remLogBias: Double = 0.0,                  // clamped [-0.18, +0.18]
    val shortNightDeepBoost: Double = 0.0,         // clamped [0.0, +0.08]: residual SWS rebound beyond homeostatic exp(-h/2.5)
    val ultradianCycleHours: Double? = null,       // optional personal cycle period (1.25..1.85 h)
    val personalChronotypeBedNoonMin: Int? = null  // learned optimal bedtime (noon-centered min, e.g. 870 = 02:30)
)

/**
 * Explicit-Duration Hidden Semi-Markov Model (HSMM) Viterbi sleep stage decoder (Sleep v3).
 *
 * Upgrades:
 *  1. Multimodal Sleep v3 emissions: circadian-detrended HR & ln(RMSSD), HR volatility, wear-site
 *     motion, CRC (`ln(rsaSnr)`), spectral `hfNu`, Poincare `sd1Sd2Ratio`, nocturnal `dfaAlpha1`
 *     (Penzel Deep vs REM fractal scaling), HF respiratory spectral entropy (`hfEntropy`) +
 *     breathing frequency irregularity (`respFreqJitterHz`), distal skin temperature delta + slope,
 *     and firmware PPG log-variance (`ppgLogVar`).
 *  2. Auto-estimated personal ultradian cycle period (75–115 min, shrunk toward 90 min).
 *  3. Duration-conditioned personal Deep/REM priors (`PersonalStagePrior`).
 *  4. Bayesian-regularized 2-pass Viterbi-EM adaptation on high-coverage nights with strict
 *     physiological monotonicity constraints (never swaps or collapses stages).
 */
object HsmmSleepDecoder {

    private const val MAD_TO_SIGMA = 1.4826
    private const val EMISSION_T_DF = 6.0
    private const val MAX_DWELL_EPOCHS = 90 // 45 minutes per explicit dwell block

    // Strictly shared per-feature likelihood weights across ALL 4 states so Student-t log-normalizers
    // cancel identically and adding/missing RR spectral features NEVER biases toward AWAKE or LIGHT.
    private const val W_CRC = 0.42
    private const val W_HFNU = 0.38
    private const val W_SD1SD2 = 0.25
    private const val W_DFA = 0.40
    private const val W_HFENT = 0.28
    private const val W_RESP_JITTER = 0.22

    // Non-self transition matrix P(cur | prev, cur != prev): AWAKE(0), LIGHT(1), DEEP(2), REM(3)
    private val OFF_DIAG_TRANS = arrayOf(
        doubleArrayOf(0.0, 0.88, 0.06, 0.06), // From AWAKE -> mostly LIGHT
        doubleArrayOf(0.14, 0.0, 0.44, 0.42), // From LIGHT -> DEEP / REM / AWAKE
        doubleArrayOf(0.05, 0.90, 0.0, 0.05), // From DEEP -> almost always LIGHT
        doubleArrayOf(0.10, 0.86, 0.04, 0.0)  // From REM -> LIGHT / brief AWAKE
    )

    private val LOG_OFF_DIAG = Array(4) { i ->
        DoubleArray(4) { j -> if (i == j) Double.NEGATIVE_INFINITY else ln(OFF_DIAG_TRANS[i][j]) }
    }
    private val NEUTRAL_OFF_DIAG_LOG = ln(1.0 / 3.0)

    private val LOG_DWELL: Array<DoubleArray> = arrayOf(
        buildLogNormalDwell(medianEpochs = 5.0, sigma = 1.05, minPenaltyEpochs = 0),
        buildLogNormalDwell(medianEpochs = 22.0, sigma = 0.72, minPenaltyEpochs = 1),
        buildLogNormalDwell(medianEpochs = 28.0, sigma = 0.65, minPenaltyEpochs = 4),
        buildLogNormalDwell(medianEpochs = 24.0, sigma = 0.65, minPenaltyEpochs = 4)
    )

    private val INIT_LOG_PRIOR = doubleArrayOf(ln(0.58), ln(0.37), ln(0.03), ln(0.02))

    data class DecodedNight(
        val epochs: List<SleepEpoch>,
        val sleepOnsetLatencyMin: Int,
        val wasoMin: Int,
        val awakeningsCount: Int,
        val stageConfidence0To1: Double = 1.0,
        val featureCoverage0To1: Double = 1.0,
        val estimatedCycleHours: Double = 1.5
    )

    private data class EmissionCenters(
        val muHrLight: Double = 0.0,
        val muHrDeep: Double = -0.80,
        val muHrRem: Double = 0.40,
        val muRmssdDeep: Double = 0.60,
        val muRmssdRem: Double = -0.45,
        val muVolDeep: Double = -0.70,
        val muVolRem: Double = 0.65,
        val muDfaDeep: Double = -0.65,
        val muDfaRem: Double = 0.65
    )

    private data class NightFeatureStats(
        val hrMed: Double,
        val hrStd: Double,
        val hrVolMed: Double,
        val hrVolStd: Double,
        val hasCrc: Boolean,
        val lnRsaMed: Double,
        val lnRsaStd: Double,
        val hasHfNu: Boolean,
        val hfNuMed: Double,
        val hfNuStd: Double,
        val hasSd1Sd2: Boolean,
        val sd1Sd2Med: Double,
        val sd1Sd2Std: Double,
        val hasDfa: Boolean,
        val dfaMed: Double,
        val dfaStd: Double,
        val hasHfEnt: Boolean,
        val hfEntMed: Double,
        val hfEntStd: Double,
        val hasRespJitter: Boolean,
        val respJitterMed: Double,
        val respJitterStd: Double,
        val hasPpgLogVar: Boolean,
        val ppgLogVarMed: Double,
        val ppgLogVarStd: Double,
        val motionBase: Double
    )

    fun decode(
        features: List<SleepFeatureExtractor.SleepEpochFeatures>,
        personalPrior: PersonalStagePrior = PersonalStagePrior()
    ): DecodedNight {
        val n = features.size
        if (n == 0) return DecodedNight(emptyList(), 0, 0, 0, 0.0, 0.0)

        // 1. Robust calm-asleep night baselines
        val calmAsleep = features.filter { it.hr.isFinite() && it.hr > 30.0 && it.motionActiveFrac < 0.12 && it.coarseAsleepFrac > 0.5 }
        val calmEpochs = if (calmAsleep.size >= 12) calmAsleep else features.filter { it.hr.isFinite() && it.hr > 30.0 && it.motionActiveFrac < 0.12 }
        val refEpochs = if (calmEpochs.size >= 12) calmEpochs else features.filter { it.hr.isFinite() && it.hr > 30.0 }

        fun robustStats(vals: List<Double>, minStd: Double, fallbackMed: Double, fallbackStd: Double): Pair<Double, Double> {
            if (vals.isEmpty()) return fallbackMed to fallbackStd
            val med = HrvAndStressEngine.median(vals)
            val std = maxOf(
                minStd,
                (HrvAndStressEngine.mad(vals) * MAD_TO_SIGMA).takeIf { it > minStd * 0.1 }
                    ?: HrvAndStressEngine.stddev(vals)
                    ?: fallbackStd
            )
            return med to std
        }

        val (hrMedian, hrStdNight) = robustStats(refEpochs.map { it.hr }, 2.5, 60.0, 3.8)
        val (lnRmssdMed, lnRmssdStd) = robustStats(refEpochs.mapNotNull { it.lnRmssd.takeIf(Double::isFinite) }, 0.16, 3.6, 0.30)
        val (hrVolMed, hrVolStd) = robustStats(refEpochs.map { it.hrVol }, 0.40, 1.2, 0.80)

        val validLnRsa = refEpochs.mapNotNull { it.lnRsaSnr.takeIf(Double::isFinite) }
        val hasCrc = validLnRsa.size >= 16
        val (lnRsaMed, lnRsaStd) = if (hasCrc) robustStats(validLnRsa, 0.30, 0.0, 0.55) else (0.0 to 1.0)

        val validHfNu = refEpochs.mapNotNull { it.hfNu.takeIf(Double::isFinite) }
        val hasHfNu = validHfNu.size >= 16
        val (hfNuMed, hfNuStd) = if (hasHfNu) robustStats(validHfNu, 0.10, 0.5, 0.16) else (0.5 to 1.0)

        val validSd1Sd2 = refEpochs.mapNotNull { it.sd1Sd2Ratio.takeIf(Double::isFinite) }
        val hasSd1Sd2 = validSd1Sd2.size >= 16
        val (sd1Sd2Med, sd1Sd2Std) = if (hasSd1Sd2) robustStats(validSd1Sd2, 0.08, 0.45, 0.14) else (0.45 to 1.0)

        val validDfa = refEpochs.mapNotNull { it.dfaAlpha1.takeIf(Double::isFinite) }
        val hasDfa = validDfa.size >= 16
        val (dfaMed, dfaStd) = if (hasDfa) robustStats(validDfa, 0.12, 0.95, 0.20) else (0.95 to 1.0)

        val validHfEnt = refEpochs.mapNotNull { it.hfEntropy.takeIf(Double::isFinite) }
        val hasHfEnt = validHfEnt.size >= 16
        val (hfEntMed, hfEntStd) = if (hasHfEnt) robustStats(validHfEnt, 0.07, 0.72, 0.12) else (0.72 to 1.0)

        val validRespJitter = refEpochs.mapNotNull { it.respFreqJitterHz.takeIf(Double::isFinite) }
        val hasRespJitter = validRespJitter.size >= 16
        val (respJitterMed, respJitterStd) = if (hasRespJitter) robustStats(validRespJitter, 0.012, 0.025, 0.020) else (0.025 to 1.0)

        val validPpgLogVar = refEpochs.mapNotNull { it.ppgLogVar.takeIf(Double::isFinite) }
        val hasPpgLogVar = validPpgLogVar.size >= 16
        val (ppgLogVarMed, ppgLogVarStd) = if (hasPpgLogVar) robustStats(validPpgLogVar, 0.35, 0.0, 0.80) else (0.0 to 1.0)

        val calmMotions = calmEpochs.mapNotNull { it.motionP90.takeIf { m -> m >= 0.0 } }
        val coreStart = n / 4
        val coreEnd = maxOf(coreStart + 1, (n * 3) / 4)
        val coreMotions = if (calmMotions.size >= 12) calmMotions else features.subList(coreStart, coreEnd).mapNotNull { it.motionP90.takeIf { m -> m >= 0.0 } }
        val motionBase = if (coreMotions.isNotEmpty()) HrvAndStressEngine.median(coreMotions).coerceAtLeast(0.012) else 0.02

        val stats = NightFeatureStats(
            hrMed = hrMedian, hrStd = hrStdNight, hrVolMed = hrVolMed, hrVolStd = hrVolStd,
            hasCrc = hasCrc, lnRsaMed = lnRsaMed, lnRsaStd = lnRsaStd,
            hasHfNu = hasHfNu, hfNuMed = hfNuMed, hfNuStd = hfNuStd,
            hasSd1Sd2 = hasSd1Sd2, sd1Sd2Med = sd1Sd2Med, sd1Sd2Std = sd1Sd2Std,
            hasDfa = hasDfa, dfaMed = dfaMed, dfaStd = dfaStd,
            hasHfEnt = hasHfEnt, hfEntMed = hfEntMed, hfEntStd = hfEntStd,
            hasRespJitter = hasRespJitter, respJitterMed = respJitterMed, respJitterStd = respJitterStd,
            hasPpgLogVar = hasPpgLogVar, ppgLogVarMed = ppgLogVarMed, ppgLogVarStd = ppgLogVarStd,
            motionBase = motionBase
        )

        // 2. Sustained non-asleep detection & split-night circadian segment detrending
        // Auto-detect whether WHOOP firmware sleep labels exist; distinguish STILL (1) from true
        // WAKE/UP (0/3) so physiological sleep boundary refinement (STILL(1) -> asleep) is NEVER
        // overwritten back to AWAKE, and unlabeled streams rely purely on multimodal physiology!
        val hasFirmwareSleepLabels = features.any { it.coarseAsleepFrac >= 0.5 }
        val sustainedNonAsleep = BooleanArray(n)
        if (hasFirmwareSleepLabels) {
            var naRunStart = -1
            for (i in 0 until n) {
                val f = features[i]
                // Require genuine WAKE/UP firmware flag (NEVER STILL(1), where coarseAwakeFrac == 0.0!)
                // AND physiological corroboration (elevated HR, motion, or missing/saturated HR)
                val physCalmAsleep = f.hr.isFinite() &&
                    f.hr in 30.0..(hrMedian + 1.1 * hrStdNight) &&
                    f.motionActiveFrac <= 0.08
                val isFirmwareAwake = f.coarseAwakeFrac >= 0.5 && !physCalmAsleep
                if (isFirmwareAwake) {
                    if (naRunStart < 0) naRunStart = i
                } else {
                    if (naRunStart >= 0 && (i - naRunStart) >= 16) {
                        for (k in naRunStart until i) sustainedNonAsleep[k] = true
                    }
                    naRunStart = -1
                }
            }
            if (naRunStart >= 0 && (n - naRunStart) >= 16) {
                for (k in naRunStart until n) sustainedNonAsleep[k] = true
            }
        }

        val segId = IntArray(n)
        val segGapEpochs = HashMap<Int, Int>()
        val isHardGap = BooleanArray(n)
        var curSeg = 0
        var naGap = 0
        var bigGap = false
        var pendingGap = 0
        for (i in 0 until n) {
            val stepEpochs = if (i > 0) (features[i].epochIndex - features[i - 1].epochIndex).coerceAtLeast(1) else 1
            if (i > 0 && stepEpochs >= 6) isHardGap[i] = true
            val jumped = i > 0 && stepEpochs >= 120
            if (jumped) {
                curSeg++
                segGapEpochs[curSeg] = stepEpochs
                naGap = 0
                bigGap = false
                pendingGap = 0
            }
            if (sustainedNonAsleep[i]) {
                naGap += if (jumped) 1 else stepEpochs
                if (naGap >= 120) {
                    bigGap = true
                    pendingGap = naGap
                }
            } else {
                if (bigGap) {
                    curSeg++
                    segGapEpochs[curSeg] = pendingGap
                    bigGap = false
                    pendingGap = 0
                }
                naGap = 0
            }
            segId[i] = curSeg
        }

        val segCount = curSeg + 1
        val segHrTrends = Array(segCount) { s ->
            fitSegmentTrend(
                features = features, segId = segId, sustainedNonAsleep = sustainedNonAsleep,
                segment = s, minSlope = -0.012, maxSlope = 0.0, minSigma = 2.2,
                fallbackMed = hrMedian, fallbackSigma = hrStdNight
            ) { it.hr.takeIf { v -> v.isFinite() && v > 30.0 } }
        }
        val segLnRmssdTrends = Array(segCount) { s ->
            fitSegmentTrend(
                features = features, segId = segId, sustainedNonAsleep = sustainedNonAsleep,
                segment = s, minSlope = 0.0, maxSlope = 0.0015, minSigma = 0.16,
                fallbackMed = lnRmssdMed, fallbackSigma = lnRmssdStd
            ) { it.lnRmssd.takeIf(Double::isFinite) }
        }

        // Preliminary quiet-sleep onset index so long SOL never shifts ultradian Deep/REM phase
        var prelimOnsetIdx = 0
        var quietRun = 0
        for (i in 0 until n) {
            val f = features[i]
            val isQuietSleep = f.hr.isFinite() && f.hr > 30.0 && f.motionActiveFrac <= 0.12 &&
                !sustainedNonAsleep[i] && (!hasFirmwareSleepLabels || f.coarseAwakeFrac <= 0.5 || f.hr <= hrMedian + 1.0 * hrStdNight)
            if (isQuietSleep) {
                quietRun++
                if (quietRun >= 10) {
                    prelimOnsetIdx = i - 9
                    break
                }
            } else {
                quietRun = 0
            }
        }

        // Estimate personal ultradian cycle period (75–115 min, shrunk toward 90 min)
        val cycleHours = personalPrior.ultradianCycleHours?.coerceIn(1.25, 1.85)
            ?: estimateUltradianCycleHours(features, prelimOnsetIdx, segId, segHrTrends, stats)

        // Residual duration-conditioned SWS rebound on short nights (< 6.5h).
        // Homeostatic exp(-h/2.5) ALREADY naturally increases Deep% on 3–4h nights, so personal
        // biases are strictly epoch-tempered to prevent over-calling Deep on short nights!
        val approxSleepMin = (n - prelimOnsetIdx).coerceAtLeast(1) * 0.5
        val shortNightFrac = ((390.0 - approxSleepMin) / 150.0).coerceIn(0.0, 1.0)
        val effectiveDeepBias = (personalPrior.deepLogBias.coerceIn(-0.18, 0.20) +
            personalPrior.shortNightDeepBoost.coerceIn(0.0, 0.08) * shortNightFrac).coerceIn(-0.18, 0.24)
        val effectiveRemBias = personalPrior.remLogBias.coerceIn(-0.18, 0.18)

        // Precompute sleep-progress hours per epoch
        val progressHours = DoubleArray(n)
        var sleepProgressHours = 0.0
        var prevSeg = segId[0]
        var awakeRunEpochs = 0
        for (t in 0 until n) {
            if (t > 0) {
                if (segId[t] != prevSeg) {
                    val gapHours = (segGapEpochs[segId[t]] ?: 120) * 0.5 / 60.0
                    val rollbackHours = (gapHours * 0.65).coerceIn(0.8, 2.5)
                    sleepProgressHours = (sleepProgressHours - rollbackHours).coerceAtLeast(0.0)
                    prevSeg = segId[t]
                }
                awakeRunEpochs = if (sustainedNonAsleep[t - 1] || features[t - 1].coarseAwakeFrac > 0.6) awakeRunEpochs + 1 else 0
                if (t >= prelimOnsetIdx && awakeRunEpochs < 6) sleepProgressHours += 0.5 / 60.0
            }
            progressHours[t] = sleepProgressHours
        }

        val blockStartBound = IntArray(n)
        var curBound = 0
        for (i in 0 until n) {
            if (isHardGap[i]) curBound = i
            blockStartBound[i] = curBound
        }

        fun buildEmissions(centers: EmissionCenters): Pair<Array<DoubleArray>, Array<DoubleArray>> {
            val emitPrefix = Array(4) { DoubleArray(n + 1) }
            val emitMat = Array(n) { DoubleArray(4) }
            for (t in 0 until n) {
                val isSustNa = sustainedNonAsleep[t] && t >= 20
                val hrTrend = segHrTrends[segId[t]]
                val lnRmssdTrend = segLnRmssdTrends[segId[t]]
                for (s in 0..3) {
                    val e = emissionLogProb(
                        ep = features[t],
                        state = s,
                        hoursFromOnset = progressHours[t],
                        cycleHours = cycleHours,
                        hasFirmwareSleepLabels = hasFirmwareSleepLabels,
                        isSustainedNonAsleep = isSustNa,
                        isAnySustainedNonAsleep = sustainedNonAsleep[t],
                        hrTrend = hrTrend,
                        lnRmssdTrend = lnRmssdTrend,
                        stats = stats,
                        centers = centers,
                        deepLogBias = effectiveDeepBias,
                        remLogBias = effectiveRemBias
                    )
                    emitMat[t][s] = e
                    emitPrefix[s][t + 1] = emitPrefix[s][t] + e
                }
            }
            return emitMat to emitPrefix
        }

        // 3. Pass 1 Exact HSMM Viterbi
        val baseCenters = EmissionCenters()
        var (emitMat, emitPrefix) = buildEmissions(baseCenters)
        var statePath = runHsmmViterbi(n, features, isHardGap, blockStartBound, emitPrefix)

        // 4. Pass 2 Bayesian-Regularized Viterbi-EM Adaptation on high-coverage nights
        val adaptedCenters = adaptEmissionCentersEm(statePath, features, segId, segHrTrends, segLnRmssdTrends, stats, baseCenters)
        if (adaptedCenters != null) {
            val second = buildEmissions(adaptedCenters)
            emitMat = second.first
            emitPrefix = second.second
            statePath = runHsmmViterbi(n, features, isHardGap, blockStartBound, emitPrefix)
        }

        val epochs = List(n) { i ->
            SleepEpoch(
                epochStartSec = features[i].startSec,
                durationSec = 30,
                stage = SleepStage.entries[statePath[i]],
                avgHr = if (features[i].hr.isFinite()) features[i].hr else 0.0,
                rmssdMs = features[i].rmssd,
                motionG = features[i].motionP90.coerceAtLeast(0.0)
            )
        }

        // 5. True SOL, WASO, awakenings
        val onsetIdx = findSleepOnsetIndex(statePath)
        val lastSleepIdx = statePath.indexOfLast { it != 0 }.coerceAtLeast(onsetIdx)
        val solMin = (onsetIdx * 0.5).toInt().coerceIn(0, 120)

        var wasoEpochs = 0
        var awakenings = 0
        var awakeRun = 0
        for (i in onsetIdx..lastSleepIdx) {
            if (statePath[i] == 0) {
                wasoEpochs++
                awakeRun++
            } else {
                if (awakeRun >= 4) awakenings++
                awakeRun = 0
            }
        }
        val wasoMin = (wasoEpochs * 0.5).toInt().coerceAtLeast(0)

        // 6. Honest staging confidence: weighted multimodal feature coverage + normalized emission certainty
        var asleepCount = 0
        var covSum = 0.0
        var certaintySum = 0.0
        val ln4 = ln(4.0)
        for (i in 0 until n) {
            if (statePath[i] == 0) continue
            asleepCount++
            val f = features[i]
            var c = 0.0
            if (f.hr.isFinite() && f.hr > 30.0) c += 0.22
            if (f.lnRmssd.isFinite()) c += 0.23
            if (f.lnRsaSnr.isFinite() && f.hfNu.isFinite()) c += 0.25
            if (f.dfaAlpha1.isFinite()) c += 0.12
            if (f.motionP90 >= 0.0) c += 0.12
            if (f.skinTempDeltaC.isFinite()) c += 0.06
            covSum += c.coerceAtMost(1.0)

            val row = emitMat[i]
            val m = maxOf(row[0], maxOf(row[1], maxOf(row[2], row[3])))
            var z = 0.0
            val p = DoubleArray(4) { s -> exp((row[s] - m).coerceAtLeast(-40.0)).also { z += it } }
            var h = 0.0
            if (z > 0.0) {
                for (s in 0..3) {
                    val ps = p[s] / z
                    if (ps > 1e-12) h -= ps * ln(ps)
                }
            }
            certaintySum += (1.0 - h / ln4).coerceIn(0.0, 1.0)
        }
        val featureCoverage = if (asleepCount > 0) (covSum / asleepCount).coerceIn(0.0, 1.0) else 0.0
        val emissionMargin = if (asleepCount > 0) (certaintySum / asleepCount).coerceIn(0.0, 1.0) else 0.0
        val stageConfidence = (0.60 * featureCoverage + 0.40 * emissionMargin).coerceIn(0.0, 1.0)

        return DecodedNight(
            epochs = epochs,
            sleepOnsetLatencyMin = solMin,
            wasoMin = wasoMin,
            awakeningsCount = awakenings,
            stageConfidence0To1 = (stageConfidence * 100.0).toInt() / 100.0,
            featureCoverage0To1 = (featureCoverage * 100.0).toInt() / 100.0,
            estimatedCycleHours = (cycleHours * 100.0).toInt() / 100.0
        )
    }

    private fun runHsmmViterbi(
        n: Int,
        features: List<SleepFeatureExtractor.SleepEpochFeatures>,
        isHardGap: BooleanArray,
        blockStartBound: IntArray,
        emitPrefix: Array<DoubleArray>
    ): IntArray {
        val dp = Array(n + 1) { DoubleArray(4) { Double.NEGATIVE_INFINITY } }
        val backState = Array(n + 1) { IntArray(4) { -1 } }
        val backDur = Array(n + 1) { IntArray(4) { 1 } }

        for (tEnd in 1..n) {
            val minStart = maxOf(blockStartBound[tEnd - 1], tEnd - MAX_DWELL_EPOCHS)
            val maxD = tEnd - minStart
            for (s in 0..3) {
                var bestScore = Double.NEGATIVE_INFINITY
                var bestPrev = -1
                var bestD = 1
                val prefixS = emitPrefix[s]
                val dwellS = LOG_DWELL[s]

                for (d in 1..maxD) {
                    val tStart = tEnd - d
                    val segEmit = prefixS[tEnd] - prefixS[tStart]
                    val dwellScore = dwellS[d]

                    if (tStart == 0) {
                        val cand = INIT_LOG_PRIOR[s] + dwellScore + segEmit
                        if (cand > bestScore) {
                            bestScore = cand
                            bestPrev = -1
                            bestD = d
                        }
                    } else {
                        val gapEpochs = (features[tStart].epochIndex - features[tStart - 1].epochIndex).coerceAtLeast(1)
                        val relaxAlpha = if (gapEpochs > 1) ((gapEpochs - 1).toDouble() / 10.0).coerceIn(0.0, 0.9) else 0.0
                        val allowSameState = isHardGap[tStart] || d == MAX_DWELL_EPOCHS
                        for (prev in 0..3) {
                            if (prev == s && !allowSameState) continue
                            val prevVal = dp[tStart][prev]
                            if (prevVal == Double.NEGATIVE_INFINITY) continue
                            val trans = if (prev == s) {
                                if (isHardGap[tStart]) NEUTRAL_OFF_DIAG_LOG else -0.35
                            } else {
                                (1.0 - relaxAlpha) * LOG_OFF_DIAG[prev][s] + relaxAlpha * NEUTRAL_OFF_DIAG_LOG
                            }
                            val cand = prevVal + trans + dwellScore + segEmit
                            if (cand > bestScore) {
                                bestScore = cand
                                bestPrev = prev
                                bestD = d
                            }
                        }
                    }
                }
                dp[tEnd][s] = bestScore
                backState[tEnd][s] = bestPrev
                backDur[tEnd][s] = bestD
            }
        }

        val statePath = IntArray(n)
        var curEnd = n
        var curState = (0..3).maxByOrNull { dp[n][it] } ?: 1
        while (curEnd > 0) {
            val d = backDur[curEnd][curState].coerceIn(1, curEnd)
            val prev = backState[curEnd][curState]
            val start = curEnd - d
            for (k in start until curEnd) statePath[k] = curState
            curEnd = start
            curState = if (prev >= 0) prev else 1
        }
        return statePath
    }

    /**
     * Bayesian-regularized Viterbi-EM personal center refinement (0.28 empirical + 0.72 physiological prior)
     * with strict monotonicity invariants (`DEEP < LIGHT < REM` on HR, HR volatility, and DFA α1)
     * so personal cardiac amplitudes refine boundaries without ever risking stage inversion.
     */
    private fun adaptEmissionCentersEm(
        path: IntArray,
        features: List<SleepFeatureExtractor.SleepEpochFeatures>,
        segId: IntArray,
        segHrTrends: Array<LinearTrend>,
        segLnRmssdTrends: Array<LinearTrend>,
        stats: NightFeatureStats,
        prior: EmissionCenters
    ): EmissionCenters? {
        val deepHr = ArrayList<Double>(); val lightHr = ArrayList<Double>(); val remHr = ArrayList<Double>()
        val deepRmssd = ArrayList<Double>(); val remRmssd = ArrayList<Double>()
        val deepVol = ArrayList<Double>(); val remVol = ArrayList<Double>()
        val deepDfa = ArrayList<Double>(); val remDfa = ArrayList<Double>()
        var asleepWithRr = 0
        var asleepTotal = 0

        for (i in path.indices) {
            val s = path[i]
            if (s == 0) continue
            asleepTotal++
            val ep = features[i]
            if (!ep.hr.isFinite() || ep.hr <= 30.0) continue
            if (ep.lnRmssd.isFinite()) asleepWithRr++
            val hrT = segHrTrends[segId[i]]
            val rmT = segLnRmssdTrends[segId[i]]
            val hrZ = ((ep.hr - (hrT.slope * ep.epochIndex + hrT.intercept)) / hrT.sigma).coerceIn(-3.5, 3.5)
            val rmZ = if (ep.lnRmssd.isFinite()) ((ep.lnRmssd - (rmT.slope * ep.epochIndex + rmT.intercept)) / rmT.sigma).coerceIn(-3.5, 3.5) else Double.NaN
            val volZ = ((ep.hrVol - stats.hrVolMed) / stats.hrVolStd).coerceIn(-3.5, 3.5)
            val dfaZ = if (stats.hasDfa && ep.dfaAlpha1.isFinite()) ((ep.dfaAlpha1 - stats.dfaMed) / stats.dfaStd).coerceIn(-3.0, 3.0) else Double.NaN

            when (s) {
                1 -> lightHr.add(hrZ)
                2 -> {
                    deepHr.add(hrZ); deepVol.add(volZ)
                    if (rmZ.isFinite()) deepRmssd.add(rmZ)
                    if (dfaZ.isFinite()) deepDfa.add(dfaZ)
                }
                3 -> {
                    remHr.add(hrZ); remVol.add(volZ)
                    if (rmZ.isFinite()) remRmssd.add(rmZ)
                    if (dfaZ.isFinite()) remDfa.add(dfaZ)
                }
            }
        }

        // Require >= 4.5h (>= 3 full ultradian cycles) and non-extreme Pass-1 stage balance before adapting centers
        // so short 3h nights with minimal late-night REM never pull Deep centers toward the night median!
        if (asleepTotal < 540 || asleepWithRr.toDouble() / asleepTotal < 0.65) return null
        if (deepHr.size < 40 || remHr.size < 40 || lightHr.size < 60) return null
        val pass1DeepFrac = deepHr.size.toDouble() / asleepTotal
        if (pass1DeepFrac !in 0.08..0.42) return null

        val alpha = 0.25
        fun blend(emp: List<Double>, p: Double, lo: Double, hi: Double): Double {
            if (emp.size < 24) return p
            return ((1.0 - alpha) * p + alpha * HrvAndStressEngine.median(emp)).coerceIn(lo, hi)
        }

        return EmissionCenters(
            muHrLight = blend(lightHr, prior.muHrLight, -0.15, 0.15),
            muHrDeep = blend(deepHr, prior.muHrDeep, -1.20, -0.50),
            muHrRem = blend(remHr, prior.muHrRem, 0.20, 0.85),
            muRmssdDeep = blend(deepRmssd, prior.muRmssdDeep, 0.30, 0.95),
            muRmssdRem = blend(remRmssd, prior.muRmssdRem, -0.85, -0.20),
            muVolDeep = blend(deepVol, prior.muVolDeep, -1.05, -0.40),
            muVolRem = blend(remVol, prior.muVolRem, 0.35, 1.00),
            muDfaDeep = blend(deepDfa, prior.muDfaDeep, -1.05, -0.35),
            muDfaRem = blend(remDfa, prior.muDfaRem, 0.35, 1.00)
        )
    }

    /**
     * Autocorrelation scan of detrended parasympathetic wave (`hfNu` or `-hrZ`) over lags 75..115 min
     * on a true time-indexed epoch grid (`epochIndex - onsetEpochIndex`) so BLE gaps never distort period.
     */
    private fun estimateUltradianCycleHours(
        features: List<SleepFeatureExtractor.SleepEpochFeatures>,
        onsetIdx: Int,
        segId: IntArray,
        segHrTrends: Array<LinearTrend>,
        stats: NightFeatureStats
    ): Double {
        if (onsetIdx >= features.lastIndex) return 1.5
        val onsetEpoch = features[onsetIdx].epochIndex
        val endEpoch = features.last().epochIndex
        val gridLen = endEpoch - onsetEpoch + 1
        if (gridLen < 540 || gridLen > 2400) return 1.5 // need >= 4.5h (>= 3 cycles) and <= 20h span
        val sig = DoubleArray(gridLen) { Double.NaN }
        var validCount = 0
        for (idx in onsetIdx until features.size) {
            val f = features[idx]
            val rel = f.epochIndex - onsetEpoch
            if (rel !in 0 until gridLen) continue
            val v = when {
                stats.hasHfNu && f.hfNu.isFinite() -> (f.hfNu - stats.hfNuMed) / stats.hfNuStd
                f.hr.isFinite() && f.hr > 30.0 -> {
                    val tr = segHrTrends[segId[idx]]
                    -((f.hr - (tr.slope * f.epochIndex + tr.intercept)) / tr.sigma)
                }
                else -> Double.NaN
            }
            if (v.isFinite()) {
                sig[rel] = v.coerceIn(-3.0, 3.0)
                validCount++
            }
        }
        if (validCount < 360) return 1.5

        var bestLag = 180 // 90 min in 30s epochs
        var bestCorr = 0.08 // require positive periodic correlation above noise floor
        for (lag in 150..230 step 10) {
            var sumXY = 0.0; var sumXX = 0.0; var sumYY = 0.0; var cnt = 0
            for (k in 0 until (gridLen - lag)) {
                val a = sig[k]; val b = sig[k + lag]
                if (a.isFinite() && b.isFinite()) {
                    sumXY += a * b; sumXX += a * a; sumYY += b * b; cnt++
                }
            }
            if (cnt >= 160 && sumXX > 1e-6 && sumYY > 1e-6) {
                val r = sumXY / kotlin.math.sqrt(sumXX * sumYY)
                if (r > bestCorr) {
                    bestCorr = r
                    bestLag = lag
                }
            }
        }
        val obsHours = bestLag * 0.5 / 60.0
        val weight = ((bestCorr - 0.08) / 0.35).coerceIn(0.0, 0.55)
        return ((1.0 - weight) * 1.5 + weight * obsHours).coerceIn(1.25, 1.85)
    }

    private fun findSleepOnsetIndex(statePath: IntArray): Int {
        var asleepRun = 0
        for (i in statePath.indices) {
            if (statePath[i] != 0) {
                asleepRun++
                if (asleepRun >= 10) return i - 9
            } else {
                asleepRun = 0
            }
        }
        return statePath.indexOfFirst { it != 0 }.coerceAtLeast(0)
    }

    private fun emissionLogProb(
        ep: SleepFeatureExtractor.SleepEpochFeatures,
        state: Int,
        hoursFromOnset: Double,
        cycleHours: Double,
        hasFirmwareSleepLabels: Boolean,
        isSustainedNonAsleep: Boolean,
        isAnySustainedNonAsleep: Boolean,
        hrTrend: LinearTrend,
        lnRmssdTrend: LinearTrend,
        stats: NightFeatureStats,
        centers: EmissionCenters,
        deepLogBias: Double,
        remLogBias: Double
    ): Double {
        if (!ep.hr.isFinite() || ep.hr <= 30.0) {
            return if (state == 0 && (isAnySustainedNonAsleep || ep.coarseAwakeFrac > 0.6)) -0.4 else -3.0
        }

        val hrZRaw = ((ep.hr - stats.hrMed) / stats.hrStd).coerceIn(-3.5, 3.5)
        val hrZ = ((ep.hr - (hrTrend.slope * ep.epochIndex + hrTrend.intercept)) / hrTrend.sigma).coerceIn(-3.5, 3.5)
        val lnRmssdZ = if (ep.lnRmssd.isFinite()) {
            ((ep.lnRmssd - (lnRmssdTrend.slope * ep.epochIndex + lnRmssdTrend.intercept)) / lnRmssdTrend.sigma).coerceIn(-3.5, 3.5)
        } else null
        val hrVolZ = ((ep.hrVol - stats.hrVolMed) / stats.hrVolStd).coerceIn(-3.5, 3.5)
        val crcZ = if (stats.hasCrc && ep.lnRsaSnr.isFinite()) ((ep.lnRsaSnr - stats.lnRsaMed) / stats.lnRsaStd).coerceIn(-3.0, 3.0) else null
        val hfNuZ = if (stats.hasHfNu && ep.hfNu.isFinite()) ((ep.hfNu - stats.hfNuMed) / stats.hfNuStd).coerceIn(-3.0, 3.0) else null
        val sd1Sd2Z = if (stats.hasSd1Sd2 && ep.sd1Sd2Ratio.isFinite()) ((ep.sd1Sd2Ratio - stats.sd1Sd2Med) / stats.sd1Sd2Std).coerceIn(-3.0, 3.0) else null
        val dfaZ = if (stats.hasDfa && ep.dfaAlpha1.isFinite()) ((ep.dfaAlpha1 - stats.dfaMed) / stats.dfaStd).coerceIn(-3.0, 3.0) else null
        val hfEntZ = if (stats.hasHfEnt && ep.hfEntropy.isFinite()) ((ep.hfEntropy - stats.hfEntMed) / stats.hfEntStd).coerceIn(-3.0, 3.0) else null
        val respJitterZ = if (stats.hasRespJitter && ep.respFreqJitterHz.isFinite()) ((ep.respFreqJitterHz - stats.respJitterMed) / stats.respJitterStd).coerceIn(-3.0, 3.0) else null
        val ppgLogVarZ = if (stats.hasPpgLogVar && ep.ppgLogVar.isFinite()) ((ep.ppgLogVar - stats.ppgLogVarMed) / stats.ppgLogVarStd).coerceIn(-3.0, 3.0) else null

        val tempDelta = ep.skinTempDeltaC.takeIf(Double::isFinite)
        val tempSlope = ep.skinTempSlopeCPerHr.takeIf(Double::isFinite)

        val hasMotion = ep.motionP90 >= 0.0
        val motionRatio = if (hasMotion) ep.motionP90 / stats.motionBase else 1.0

        val coarseAwakeBias = when {
            !hasFirmwareSleepLabels -> 0.0
            isSustainedNonAsleep -> 2.6
            ep.coarseAwakeFrac > 0.6 -> 0.55
            ep.coarseAsleepFrac > 0.7 -> -0.95
            else -> 0.0
        }

        val ultradianCos = cos(2.0 * PI * hoursFromOnset / cycleHours)

        return when (state) {
            0 -> { // AWAKE: sympathetic/irregular breathing with broad variance; shares EXACT same W_* weights as sleep states
                var score = studentTLog(hrZRaw, 1.85, 1.1) +
                    studentTLog(hrVolZ, 0.75, 1.35) +
                    coarseAwakeBias
                if (lnRmssdZ != null) score += studentTLog(lnRmssdZ, -0.65, 1.2)
                if (crcZ != null) score += W_CRC * studentTLog(crcZ, -0.35, 1.35)
                if (hfNuZ != null) score += W_HFNU * studentTLog(hfNuZ, -0.40, 1.35)
                if (sd1Sd2Z != null) score += W_SD1SD2 * studentTLog(sd1Sd2Z, -0.35, 1.35)
                if (dfaZ != null) score += W_DFA * studentTLog(dfaZ, 0.35, 1.35)
                if (hfEntZ != null) score += W_HFENT * studentTLog(hfEntZ, 0.35, 1.35)
                if (respJitterZ != null) score += W_RESP_JITTER * studentTLog(respJitterZ, 0.35, 1.35)
                if (hasMotion) {
                    val stillMax = if (isSustainedNonAsleep) 0.3 else 1.8
                    val actFracRamp = ((ep.motionActiveFrac - 0.04) / 0.12).coerceIn(0.0, 1.0)
                    val actRatioRamp = ((motionRatio - 1.2) / 1.4).coerceIn(0.0, 1.0)
                    val activityBlend = maxOf(actFracRamp, actRatioRamp)
                    score -= stillMax * (1.0 - activityBlend)
                    score += ((ep.motionActiveFrac - 0.25).coerceAtLeast(0.0) * 6.0).coerceAtMost(1.8)
                    score += ((motionRatio - 3.5).coerceAtLeast(0.0) * 0.45).coerceAtMost(1.2)
                }
                if (tempDelta != null && tempDelta < -0.35) {
                    score += ((-0.35 - tempDelta) * 0.60).coerceAtMost(0.55)
                }
                if (tempSlope != null && tempSlope < -0.50) {
                    score += ((-0.50 - tempSlope) * 0.35).coerceAtMost(0.35)
                }
                if (ppgLogVarZ != null && ppgLogVarZ > 1.0) {
                    score += ((ppgLogVarZ - 1.0) * 0.25).coerceAtMost(0.45)
                }
                score
            }
            1 -> { // LIGHT (N1/N2): matched scale sigmas with DEEP/REM so zero free -ln(sigma) bias leaks into DEEP!
                var score = studentTLog(hrZ, centers.muHrLight, 1.00) +
                    studentTLog(hrVolZ, 0.0, 1.05)
                if (lnRmssdZ != null) score += studentTLog(lnRmssdZ, 0.0, 1.10)
                if (crcZ != null) score += W_CRC * studentTLog(crcZ, 0.0, 1.05)
                if (hfNuZ != null) score += W_HFNU * studentTLog(hfNuZ, 0.0, 1.05)
                if (sd1Sd2Z != null) score += W_SD1SD2 * studentTLog(sd1Sd2Z, 0.0, 1.10)
                if (dfaZ != null) score += W_DFA * studentTLog(dfaZ, 0.0, 1.05)
                if (hfEntZ != null) score += W_HFENT * studentTLog(hfEntZ, 0.0, 1.05)
                if (respJitterZ != null) score += W_RESP_JITTER * studentTLog(respJitterZ, 0.0, 1.10)
                if (hasMotion) {
                    score -= ((ep.motionActiveFrac - 0.35).coerceAtLeast(0.0) * 4.0).coerceAtMost(1.2)
                }
                score
            }
            2 -> { // DEEP (SWS / N3): must earn state via genuine Deep physiology (negative base log-odds vs LIGHT + homeostatic wave)
                var score = studentTLog(hrZ, centers.muHrDeep, 1.00) +
                    studentTLog(hrVolZ, centers.muVolDeep, 1.05)
                if (lnRmssdZ != null) score += studentTLog(lnRmssdZ, centers.muRmssdDeep, 1.10)
                if (crcZ != null) score += W_CRC * studentTLog(crcZ, 0.65, 1.05)
                if (hfNuZ != null) score += W_HFNU * studentTLog(hfNuZ, 0.60, 1.05)
                if (sd1Sd2Z != null) score += W_SD1SD2 * studentTLog(sd1Sd2Z, 0.55, 1.10)
                if (dfaZ != null) score += W_DFA * studentTLog(dfaZ, centers.muDfaDeep, 1.05)
                if (hfEntZ != null) score += W_HFENT * studentTLog(hfEntZ, -0.60, 1.05)
                if (respJitterZ != null) score += W_RESP_JITTER * studentTLog(respJitterZ, -0.55, 1.10)
                if (hasMotion) {
                    score -= ((ep.motionActiveFrac - 0.10).coerceAtLeast(0.0) * 12.0).coerceAtMost(2.5)
                    score -= ((motionRatio - 2.3).coerceAtLeast(0.0) * 0.85).coerceAtMost(2.0)
                }
                if (ppgLogVarZ != null && ppgLogVarZ > 1.1) {
                    score -= ((ppgLogVarZ - 1.1) * 0.22).coerceAtMost(0.35)
                }
                if (tempDelta != null && tempDelta < -0.40) {
                    score -= ((-0.40 - tempDelta) * 0.50).coerceAtMost(0.45)
                }
                if (tempSlope != null && tempSlope > 0.15 && (tempDelta == null || tempDelta >= -0.15)) {
                    score += ((tempSlope - 0.15) * 0.22).coerceAtMost(0.24)
                }
                score += -0.16 + 0.32 * exp(-hoursFromOnset / 2.5) + 0.10 * ultradianCos + deepLogBias
                score
            }
            else -> { // REM: higher HR vol + collapsed RSA + high DFA α1 + irregular breath + delayed ultradian rise
                var score = studentTLog(hrZ, centers.muHrRem, 1.00) +
                    studentTLog(hrVolZ, centers.muVolRem, 1.05)
                if (lnRmssdZ != null) score += studentTLog(lnRmssdZ, centers.muRmssdRem, 1.10)
                if (crcZ != null) score += W_CRC * studentTLog(crcZ, -0.55, 1.05)
                if (hfNuZ != null) score += W_HFNU * studentTLog(hfNuZ, -0.60, 1.05)
                if (sd1Sd2Z != null) score += W_SD1SD2 * studentTLog(sd1Sd2Z, -0.55, 1.10)
                if (dfaZ != null) score += W_DFA * studentTLog(dfaZ, centers.muDfaRem, 1.05)
                if (hfEntZ != null) score += W_HFENT * studentTLog(hfEntZ, 0.60, 1.05)
                if (respJitterZ != null) score += W_RESP_JITTER * studentTLog(respJitterZ, 0.55, 1.10)
                if (hasMotion) {
                    score -= ((ep.motionActiveFrac - 0.08).coerceAtLeast(0.0) * 10.0).coerceAtMost(2.2)
                    score -= ((motionRatio - 2.5).coerceAtLeast(0.0) * 0.75).coerceAtMost(1.8)
                }
                val hEff = (hoursFromOnset - 0.5).coerceAtLeast(0.0)
                score += -0.34 + 0.32 * (hEff / 5.5).coerceIn(0.0, 1.0) - 0.12 * ultradianCos + remLogBias
                if (hoursFromOnset < 0.85) score -= 0.75 * (1.0 - hoursFromOnset / 0.85)
                score
            }
        }
    }

    private fun buildLogNormalDwell(
        medianEpochs: Double,
        sigma: Double,
        minPenaltyEpochs: Int
    ): DoubleArray {
        val probs = DoubleArray(MAX_DWELL_EPOCHS + 1)
        val mu = ln(medianEpochs)
        var sum = 0.0
        for (d in 1..MAX_DWELL_EPOCHS) {
            val z = (ln(d.toDouble()) - mu) / sigma
            var p = exp(-0.5 * z * z) / (d.toDouble() * sigma)
            if (d <= minPenaltyEpochs) {
                p *= 0.22
            }
            probs[d] = p
            sum += p
        }
        val out = DoubleArray(MAX_DWELL_EPOCHS + 1)
        val safeSum = sum.coerceAtLeast(1e-12)
        for (d in 1..MAX_DWELL_EPOCHS) {
            out[d] = ln((probs[d] / safeSum).coerceAtLeast(1e-9))
        }
        return out
    }

    private data class LinearTrend(val slope: Double, val intercept: Double, val sigma: Double)

    private fun fitSegmentTrend(
        features: List<SleepFeatureExtractor.SleepEpochFeatures>,
        segId: IntArray,
        sustainedNonAsleep: BooleanArray,
        segment: Int,
        minSlope: Double,
        maxSlope: Double,
        minSigma: Double,
        fallbackMed: Double,
        fallbackSigma: Double,
        selector: (SleepFeatureExtractor.SleepEpochFeatures) -> Double?
    ): LinearTrend {
        val calmIdx = features.indices.filter { i ->
            segId[i] == segment && !sustainedNonAsleep[i] && features[i].hr.isFinite() && features[i].hr > 30.0 &&
                features[i].motionActiveFrac < 0.12 && features[i].coarseAsleepFrac > 0.5
        }
        val fitIdx = if (calmIdx.size >= 20) calmIdx else features.indices.filter { i ->
            segId[i] == segment && !sustainedNonAsleep[i] && features[i].hr.isFinite() && features[i].hr > 30.0
        }
        val pts = fitIdx.mapNotNull { i -> selector(features[i])?.let { features[i].epochIndex to it } }
        if (pts.size < 16) return LinearTrend(0.0, fallbackMed, fallbackSigma)
        val xs = pts.map { it.first }
        val ys = pts.map { it.second }
        val slope = linearRegressionSlope(xs, ys).coerceIn(minSlope, maxSlope)
        val intercept = HrvAndStressEngine.median(pts.indices.map { k -> ys[k] - slope * xs[k] })
        val residuals = pts.indices.map { k -> ys[k] - (slope * xs[k] + intercept) }
        val sigma = maxOf(
            minSigma,
            (HrvAndStressEngine.mad(residuals) * MAD_TO_SIGMA).takeIf { it > 0.02 }
                ?: HrvAndStressEngine.stddev(residuals)
                ?: fallbackSigma
        )
        return LinearTrend(slope, intercept, sigma)
    }

    private fun linearRegressionSlope(xs: List<Int>, ys: List<Double>): Double {
        if (xs.size < 12 || xs.size != ys.size) return 0.0
        val mx = xs.average()
        val my = ys.average()
        var num = 0.0
        var den = 0.0
        for (i in xs.indices) {
            val dx = xs[i] - mx
            num += dx * (ys[i] - my)
            den += dx * dx
        }
        return if (den > 1e-6) num / den else 0.0
    }

    private fun studentTLog(x: Double, mu: Double, sigma: Double): Double {
        val z = (x - mu) / sigma
        return -0.5 * (EMISSION_T_DF + 1.0) * ln(1.0 + (z * z) / EMISSION_T_DF) - ln(sigma)
    }
}
