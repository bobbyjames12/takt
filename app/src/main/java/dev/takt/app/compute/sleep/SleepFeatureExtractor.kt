package dev.takt.app.compute.sleep

import dev.takt.app.compute.HrvAndStressEngine
import dev.takt.app.compute.OneHzSample
import dev.takt.app.compute.strain.DfaAlpha1Analyzer
import dev.takt.app.compute.strain.WearSiteProfile
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Multimodal 30-second sleep feature extractor for wrist PPG + IMU + skin temperature (Sleep v3).
 *
 * Extracts peer-reviewed Deep (N3) vs REM vs Light/Awake discriminators directly from 1Hz WHOOP data:
 *  1. Cardiorespiratory Coupling (`rsaSnr`), `hfNu = HF / (LF + HF)`, HF spectral entropy (`hfEntropy`),
 *     and minute-to-minute breathing frequency irregularity (`respFreqJitterHz`).
 *  2. Short-term Detrended Fluctuation Analysis (`dfaAlpha1`, Penzel et al., IEEE TBME):
 *     Deep sleep exhibits low α1 (~0.65–0.85, pure parasympathetic RSA), while REM exhibits elevated
 *     α1 (~1.15–1.35, long-range sympathetic/phasic drift).
 *  3. Poincare `sd1Sd2Ratio` (short-term parasympathetic vs long-term sympathetic ratio).
 *  4. Distal skin temperature deviation (`skinTempDeltaC`) AND local 15-min warming/cooling slope
 *     (`skinTempSlopeCPerHr`) capturing onset vasodilation vs REM thermoregulatory suppression.
 *  5. Firmware PPG log-variance (`ppgLogVar`) capturing subtle optical micro-arousals even when the
 *     wrist accelerometer rests motionless on a pillow.
 */
object SleepFeatureExtractor {

    data class SleepEpochFeatures(
        val epochIndex: Int,
        val startSec: Long,
        val hr: Double,
        val hrStd: Double,
        val hrDiffMean: Double,
        val hrVol: Double,
        val rmssd: Double,
        val lnRmssd: Double,
        val motionP90: Double,
        val motionActiveFrac: Double,
        val coarseAsleepFrac: Double,
        val coarseAwakeFrac: Double,
        val skinTempC: Double,                  // 0.0 if absent
        val skinTempDeltaC: Double,             // NaN if absent or no night baseline
        val rsaSnr: Double,                     // NaN if insufficient beats
        val lnRsaSnr: Double,                   // NaN if insufficient beats
        val hfNu: Double,                       // 0..1, NaN if insufficient beats
        val sd1Sd2Ratio: Double,                // NaN if insufficient beats
        val dfaAlpha1: Double = Double.NaN,     // Penzel Deep (~0.75) vs REM (~1.25) fractal scaling
        val hfEntropy: Double = Double.NaN,     // 0..1: low = metronomic Deep, high = irregular REM breath
        val respPeakHz: Double = Double.NaN,    // dominant HF respiratory frequency (0.15..0.40 Hz)
        val respFreqJitterHz: Double = Double.NaN, // local 2.5-min std of respPeakHz (low Deep, high REM)
        val skinTempSlopeCPerHr: Double = Double.NaN, // local 15-min distal skin temp slope (°C/hr)
        val ppgLogVar: Double = Double.NaN      // firmware PPG signalQualityLogVar median
    )

    internal data class SpectralSummary(
        val rsaSnr: Double,
        val hfNu: Double,
        val hfEntropy: Double,
        val respPeakHz: Double
    )

    private const val FS = 4.0
    private const val STEP_MS = 250L
    private const val F_MIN = 0.04
    private const val F_STEP = 0.008
    private const val N_BINS = 46 // 0.040 .. 0.400 Hz inclusive
    private const val LF_MAX_BIN = 14 // 0.04 + 14*0.008 = 0.152 Hz
    private const val HF_MIN_BIN = 14 // 0.152 .. 0.400 Hz

    private val GOERTZEL_COEFF = DoubleArray(N_BINS) { k ->
        2.0 * cos(2.0 * PI * (F_MIN + k * F_STEP) / FS)
    }

    fun extract(
        sortedSamples: List<OneHzSample>,
        allBeats: List<HrvAndStressEngine.TimedBeat>,
        wearProfile: WearSiteProfile
    ): List<SleepEpochFeatures> {
        if (sortedSamples.isEmpty()) return emptyList()
        val t0 = sortedSamples.first().epochSec
        val grouped = sortedSamples.groupBy { ((it.epochSec - t0) / 30L).toInt() }
        val epochIndices = grouped.keys.sorted()
        if (epochIndices.isEmpty()) return emptyList()

        val motionActiveThreshold = wearProfile.sleepMotionActiveThresholdG
        val n = epochIndices.size

        // Precompute spectral CRC / HFnu / HF-entropy / respPeakHz / SD1:SD2 / DFA α1 on 60s stride
        val rsaSnrArr = DoubleArray(n) { Double.NaN }
        val hfNuArr = DoubleArray(n) { Double.NaN }
        val hfEntropyArr = DoubleArray(n) { Double.NaN }
        val respPeakHzArr = DoubleArray(n) { Double.NaN }
        val sd1Sd2Arr = DoubleArray(n) { Double.NaN }
        val dfaArr = DoubleArray(n) { Double.NaN }

        var specLo = 0
        var specHi = 0
        for (i in 0 until n) {
            val isEvalIdx = (i % 2 == 0) || (i == n - 1)
            if (!isEvalIdx) continue
            val startSec = t0 + epochIndices[i] * 30L
            val loMs = (startSec - 75L) * 1000L
            val hiMs = (startSec + 105L) * 1000L
            while (specLo < allBeats.size && allBeats[specLo].timeMs < loMs) specLo++
            if (specHi < specLo) specHi = specLo
            while (specHi < allBeats.size && allBeats[specHi].timeMs <= hiMs) specHi++
            if (specHi - specLo >= 45) {
                val sub = allBeats.subList(specLo, specHi)
                val spec = computeSpectralSummary(sub)
                if (spec != null) {
                    rsaSnrArr[i] = spec.rsaSnr
                    hfNuArr[i] = spec.hfNu
                    hfEntropyArr[i] = spec.hfEntropy
                    respPeakHzArr[i] = spec.respPeakHz
                }
                sd1Sd2Arr[i] = computeSd1Sd2(sub) ?: Double.NaN
                dfaArr[i] = computeNocturnalDfaAlpha1(sub) ?: Double.NaN
            }
        }
        // Fill intermediate odd epochs cleanly when both neighbors exist within 120s
        for (i in 1 until n - 1 step 2) {
            val dtPrev = (epochIndices[i] - epochIndices[i - 1])
            val dtNext = (epochIndices[i + 1] - epochIndices[i])
            if (dtPrev <= 2 && dtNext <= 2) {
                rsaSnrArr[i] = avgFinite(rsaSnrArr[i - 1], rsaSnrArr[i + 1])
                hfNuArr[i] = avgFinite(hfNuArr[i - 1], hfNuArr[i + 1])
                hfEntropyArr[i] = avgFinite(hfEntropyArr[i - 1], hfEntropyArr[i + 1])
                respPeakHzArr[i] = avgFinite(respPeakHzArr[i - 1], respPeakHzArr[i + 1])
                sd1Sd2Arr[i] = avgFinite(sd1Sd2Arr[i - 1], sd1Sd2Arr[i + 1])
                dfaArr[i] = avgFinite(dfaArr[i - 1], dfaArr[i + 1])
            }
        }

        // Compute rolling respiratory frequency irregularity (std of respPeakHz across +-4 epochs = 4.5 min)
        val respJitterArr = DoubleArray(n) { Double.NaN }
        val freqBuf = ArrayList<Double>(9)
        for (i in 0 until n) {
            freqBuf.clear()
            val lo = maxOf(0, i - 4)
            val hi = minOf(n - 1, i + 4)
            for (k in lo..hi) {
                // Only use independent stride-evaluated indices so interpolation never artificially lowers std
                if ((k % 2 == 0 || k == n - 1) && abs(epochIndices[k] - epochIndices[i]) <= 6) {
                    val f = respPeakHzArr[k]
                    if (f.isFinite()) freqBuf.add(f)
                }
            }
            if (freqBuf.size >= 3) {
                respJitterArr[i] = HrvAndStressEngine.stddev(freqBuf) ?: Double.NaN
            }
        }

        // First pass: extract raw per-epoch HR, RMSSD, motion, coarse state, skinTemp, and ppgLogVar
        var winLo = 0
        var winHi = 0
        val rawTemps = ArrayList<Double>(n)
        val tmpList = ArrayList<SleepEpochFeatures>(n)

        for (i in 0 until n) {
            val idx = epochIndices[i]
            val startSec = t0 + idx * 30L
            val chunk = grouped[idx].orEmpty()
            val cleanHrs = chunk.mapNotNull {
                if (!it.opticalSaturated) it.hrBpm.takeIf { h -> h in 30..200 }?.toDouble() else null
            }
            // Never fall back to optically saturated HR — leave NaN so HSMM assigns neutral missing emission
            val avgHr = if (cleanHrs.isNotEmpty()) cleanHrs.average() else Double.NaN
            val hrStd30 = HrvAndStressEngine.stddev(cleanHrs) ?: 0.0
            val hrDiffMean = if (cleanHrs.size >= 2) {
                var sum = 0.0
                for (k in 1 until cleanHrs.size) sum += abs(cleanHrs[k] - cleanHrs[k - 1])
                sum / (cleanHrs.size - 1)
            } else 0.0

            val loMs = (startSec - 75L) * 1000L
            val hiMs = (startSec + 105L) * 1000L
            while (winLo < allBeats.size && allBeats[winLo].timeMs < loMs) winLo++
            if (winHi < winLo) winHi = winLo
            while (winHi < allBeats.size && allBeats[winHi].timeMs <= hiMs) winHi++
            val winBeats = if (winHi - winLo >= 10) allBeats.subList(winLo, winHi) else emptyList()
            val rmssd = HrvAndStressEngine.computeRmssd(winBeats) ?: 0.0
            val lnRmssd = if (rmssd > 1.0) ln(rmssd) else Double.NaN

            val motions = chunk.mapNotNull { it.motionG?.toDouble() }.sorted()
            val motionP90 = if (motions.isNotEmpty()) {
                motions[((motions.size - 1) * 0.90).roundToInt()]
            } else -1.0
            val motionActiveFrac = if (motions.isNotEmpty()) {
                motions.count { it > motionActiveThreshold }.toDouble() / motions.size.toDouble()
            } else 0.0

            val coarseAsleepFrac = if (chunk.isNotEmpty()) {
                chunk.count { it.coarseSleepState == 2 || it.coarseAsleep }.toDouble() / chunk.size.toDouble()
            } else 0.0
            val coarseAwakeFrac = if (chunk.isNotEmpty()) {
                chunk.count { it.coarseSleepState == 0 || it.coarseSleepState == 3 }.toDouble() / chunk.size.toDouble()
            } else 0.0

            val temps = chunk.mapNotNull { it.skinTempC?.takeIf { t -> t in 30f..41f }?.toDouble() }
            val tempAvg = if (temps.isNotEmpty()) temps.average() else 0.0
            if (tempAvg >= 30.0 && coarseAsleepFrac > 0.5) rawTemps.add(tempAvg)

            val logVars = chunk.mapNotNull {
                if (!it.opticalSaturated) it.signalQualityLogVar?.takeIf { v -> v.isFinite() }?.toDouble() else null
            }
            val ppgLogVar = if (logVars.size >= 6) HrvAndStressEngine.median(logVars) else Double.NaN

            val rsa = rsaSnrArr[i]
            val lnRsa = if (rsa.isFinite() && rsa > 0.1) ln(rsa) else Double.NaN

            tmpList.add(
                SleepEpochFeatures(
                    epochIndex = idx,
                    startSec = startSec,
                    hr = avgHr,
                    hrStd = hrStd30,
                    hrDiffMean = hrDiffMean,
                    hrVol = hrDiffMean + 0.5 * hrStd30,
                    rmssd = rmssd,
                    lnRmssd = lnRmssd,
                    motionP90 = motionP90,
                    motionActiveFrac = motionActiveFrac,
                    coarseAsleepFrac = coarseAsleepFrac,
                    coarseAwakeFrac = coarseAwakeFrac,
                    skinTempC = tempAvg,
                    skinTempDeltaC = Double.NaN,
                    rsaSnr = rsa,
                    lnRsaSnr = lnRsa,
                    hfNu = hfNuArr[i],
                    sd1Sd2Ratio = sd1Sd2Arr[i],
                    dfaAlpha1 = dfaArr[i],
                    hfEntropy = hfEntropyArr[i],
                    respPeakHz = respPeakHzArr[i],
                    respFreqJitterHz = respJitterArr[i],
                    skinTempSlopeCPerHr = Double.NaN,
                    ppgLogVar = ppgLogVar
                )
            )
        }

        // Compute settled night median distal skin temperature AND local 15-min warming/cooling slope (°C/hr)
        val skinTempMed = if (rawTemps.size >= 16) HrvAndStressEngine.median(rawTemps) else Double.NaN
        return tmpList.mapIndexed { i, ep ->
            val delta = if (skinTempMed.isFinite() && ep.skinTempC >= 30.0) ep.skinTempC - skinTempMed else Double.NaN
            val slope = if (ep.skinTempC >= 30.0) computeLocalTempSlope(tmpList, i) else Double.NaN
            if (delta.isFinite() || slope.isFinite()) {
                ep.copy(skinTempDeltaC = delta, skinTempSlopeCPerHr = slope)
            } else ep
        }
    }

    /**
     * Backward-compatible Pair wrapper returning `(rsaSnr, hfNu)`.
     */
    internal fun computeSpectralCrcAndHfNu(beats: List<HrvAndStressEngine.TimedBeat>): Pair<Double, Double>? {
        val s = computeSpectralSummary(beats) ?: return null
        return s.rsaSnr to s.hfNu
    }

    /**
     * Compute `(rsaSnr, hfNu, hfEntropy, respPeakHz)` on a 3-minute beat window using 4 Hz resampling +
     * linear detrend + Hann window + Goertzel power spectrum across LF (0.04..0.15 Hz) and HF (0.15..0.40 Hz).
     */
    internal fun computeSpectralSummary(beats: List<HrvAndStressEngine.TimedBeat>): SpectralSummary? {
        if (beats.size < 45) return null
        // Gap-tolerant 4Hz spectrum: tolerate up to 2 short gaps <= 8s (total missing <= 10% of span)
        val tStart = beats.first().timeMs
        val tEnd = beats.last().timeMs
        val spanMs = tEnd - tStart
        if (spanMs < 90_000L) return null
        var gapCount = 0
        var totalGapMs = 0L
        for (i in 1 until beats.size) {
            val dt = beats[i].timeMs - beats[i - 1].timeMs
            if (dt > 8000L) return null
            if (dt > 2500L) {
                gapCount++
                totalGapMs += dt
                if (gapCount > 2) return null
            }
        }
        if (totalGapMs > (spanMs * 0.10).toLong()) return null

        val nGrid = (spanMs / STEP_MS).toInt() + 1
        if (nGrid !in 320..900) return null

        val sig = DoubleArray(nGrid)
        var idx = 0
        var sumX = 0.0
        var sumY = 0.0
        var sumXX = 0.0
        var sumXY = 0.0
        for (g in 0 until nGrid) {
            val tg = tStart + g * STEP_MS
            while (idx + 1 < beats.size && beats[idx + 1].timeMs < tg) idx++
            val y = if (idx + 1 < beats.size && beats[idx + 1].timeMs > beats[idx].timeMs) {
                val a = beats[idx]
                val b = beats[idx + 1]
                val frac = (tg - a.timeMs).toDouble() / (b.timeMs - a.timeMs).toDouble()
                a.rrMs + frac * (b.rrMs - a.rrMs)
            } else {
                beats[idx].rrMs
            }
            sig[g] = y
            val x = g.toDouble()
            sumX += x
            sumY += y
            sumXX += x * x
            sumXY += x * y
        }

        val dn = nGrid.toDouble()
        val denom = dn * sumXX - sumX * sumX
        val slope = if (abs(denom) > 1e-9) (dn * sumXY - sumX * sumY) / denom else 0.0
        val intercept = (sumY - slope * sumX) / dn
        val invNm1 = 2.0 * PI / (nGrid - 1).coerceAtLeast(1)
        for (g in 0 until nGrid) {
            val w = 0.5 * (1.0 - cos(invNm1 * g))
            sig[g] = (sig[g] - (intercept + slope * g)) * w
        }

        var lfSum = 0.0
        var hfSum = 0.0
        var hfPeak = 0.0
        var hfPeakBin = -1
        val hfPowers = ArrayList<Double>(N_BINS - HF_MIN_BIN + 1)

        for (k in 0 until N_BINS) {
            val c = GOERTZEL_COEFF[k]
            var s1 = 0.0
            var s2 = 0.0
            for (g in 0 until nGrid) {
                val s0 = sig[g] + c * s1 - s2
                s2 = s1
                s1 = s0
            }
            val p = (s1 * s1 + s2 * s2 - c * s1 * s2).coerceAtLeast(0.0)
            if (k < LF_MAX_BIN) {
                lfSum += p
            } else {
                hfSum += p
                hfPowers.add(p)
                if (p > hfPeak) {
                    hfPeak = p
                    hfPeakBin = k
                }
            }
        }

        val total = lfSum + hfSum
        if (total <= 1e-9 || hfPowers.isEmpty()) return null
        val hfNu = (hfSum / total).coerceIn(0.0, 1.0)
        val hfMed = HrvAndStressEngine.median(hfPowers).coerceAtLeast(1e-9)
        val rsaSnr = (hfPeak / hfMed).coerceIn(0.5, 40.0)

        // Normalized Shannon spectral entropy across HF bins (0 = pure metronomic tone, 1 = flat white noise)
        val lnBins = ln(hfPowers.size.toDouble()).coerceAtLeast(1.0)
        var ent = 0.0
        if (hfSum > 1e-12) {
            for (p in hfPowers) {
                val prob = p / hfSum
                if (prob > 1e-12) ent -= prob * ln(prob)
            }
        }
        val hfEntropy = (ent / lnBins).coerceIn(0.0, 1.0)

        // Dominant HF respiratory frequency (with parabolic interpolation around peak bin when SNR is clear)
        val respPeakHz = if (hfPeakBin >= HF_MIN_BIN && rsaSnr >= 1.6) {
            val localIdx = hfPeakBin - HF_MIN_BIN
            val deltaBin = if (localIdx > 0 && localIdx < hfPowers.lastIndex) {
                val pL = hfPowers[localIdx - 1]
                val pC = hfPowers[localIdx]
                val pR = hfPowers[localIdx + 1]
                val d = pL - 2.0 * pC + pR
                if (abs(d) > 1e-12) (0.5 * (pL - pR) / d).coerceIn(-0.5, 0.5) else 0.0
            } else 0.0
            (F_MIN + (hfPeakBin + deltaBin) * F_STEP).coerceIn(0.15, 0.40)
        } else Double.NaN

        return SpectralSummary(
            rsaSnr = rsaSnr,
            hfNu = hfNu,
            hfEntropy = hfEntropy,
            respPeakHz = respPeakHz
        )
    }

    /**
     * Nocturnal short-term DFA α1 (Penzel et al., IEEE TBME): requires >= 72 clean beats with no gap > 4 s
     * so missing-data holes never bias α1 toward white noise.
     */
    internal fun computeNocturnalDfaAlpha1(beats: List<HrvAndStressEngine.TimedBeat>): Double? {
        if (beats.size < 72) return null
        val spanMs = beats.last().timeMs - beats.first().timeMs
        if (spanMs < 90_000L) return null
        var gapMs = 0L
        for (i in 1 until beats.size) {
            val dt = beats[i].timeMs - beats[i - 1].timeMs
            if (dt > 4000L) return null
            if (dt > 2400L) gapMs += dt
        }
        if (gapMs > (spanMs * 0.08).toLong()) return null
        val arr = DoubleArray(beats.size) { beats[it].rrMs }
        return DfaAlpha1Analyzer.computeAlpha1(arr)
    }

    /** Local OLS skin temperature slope (°C/hr) across +-15 epochs (+-7.5 min). */
    private fun computeLocalTempSlope(list: List<SleepEpochFeatures>, centerIdx: Int): Double {
        val lo = maxOf(0, centerIdx - 15)
        val hi = minOf(list.lastIndex, centerIdx + 15)
        val centerEpoch = list[centerIdx].epochIndex
        var cnt = 0
        var sx = 0.0
        var sy = 0.0
        var sxx = 0.0
        var sxy = 0.0
        for (k in lo..hi) {
            val ep = list[k]
            if (ep.skinTempC < 30.0) continue
            val dtEp = ep.epochIndex - centerEpoch
            if (abs(dtEp) > 18) continue
            val xHours = dtEp * 0.5 / 60.0
            val y = ep.skinTempC
            cnt++
            sx += xHours
            sy += y
            sxx += xHours * xHours
            sxy += xHours * y
        }
        if (cnt < 8) return Double.NaN
        val den = cnt * sxx - sx * sx
        if (den <= 1e-6) return Double.NaN
        return ((cnt * sxy - sx * sy) / den).coerceIn(-3.0, 3.0)
    }

    private fun computeSd1Sd2(beats: List<HrvAndStressEngine.TimedBeat>): Double? {
        if (beats.size < 20) return null
        val rmssd = HrvAndStressEngine.computeRmssd(beats) ?: return null
        val sdnn = HrvAndStressEngine.stddev(beats.map { it.rrMs }) ?: return null
        val sd1 = rmssd / sqrt(2.0)
        val sd2Sq = (2.0 * sdnn * sdnn - sd1 * sd1).coerceAtLeast(1.0)
        val sd2 = sqrt(sd2Sq)
        return (sd1 / sd2).coerceIn(0.05, 2.5)
    }

    private fun avgFinite(a: Double, b: Double): Double = when {
        a.isFinite() && b.isFinite() -> 0.5 * (a + b)
        a.isFinite() -> a
        b.isFinite() -> b
        else -> Double.NaN
    }
}
