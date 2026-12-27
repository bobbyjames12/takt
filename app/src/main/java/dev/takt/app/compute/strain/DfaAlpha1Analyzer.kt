package dev.takt.app.compute.strain

import dev.takt.app.compute.HrvAndStressEngine
import dev.takt.app.compute.OneHzSample
import dev.takt.app.compute.signal.BeatFlag
import dev.takt.app.compute.signal.BeatQualityFilter
import dev.takt.app.compute.signal.ExtractionMode
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Strictly-gated short-term Detrended Fluctuation Analysis (DFA α1) estimator for personal
 * aerobic (LT1 ≈ 0.75) and anaerobic/lactate (LT2 ≈ 0.50) heart-rate thresholds (Rogers & Gronwald 2021-2024).
 *
 * Wrist optical PPG safety contract:
 *  - Every 2-minute window is HARD-REJECTED if optical saturation occurred, RR artifact rate >= 5%,
 *    valid clean beats < 120, or HR is non-stationary (SD > 12 bpm).
 *  - Threshold estimation requires >= 12 clean windows spanning >= 22 bpm with physically negative
 *    α1-vs-HR slope; noisy wrist runs cleanly yield zero windows and NEVER corrupt Strain.
 */
object DfaAlpha1Analyzer {

    const val MAX_ARTIFACT_FRACTION = 0.05
    private const val WINDOW_SEC = 120L
    private const val STRIDE_SEC = 60L
    private const val MIN_CLEAN_BEATS = 120
    private const val MAX_WINDOW_HR_SD = 12.0

    data class Alpha1Window(
        val startEpochSec: Long,
        val avgHrBpm: Double,
        val alpha1: Double,
        val artifactFraction: Double,
        val cleanBeatCount: Int
    )

    data class ThresholdEstimate(
        val lt1HrBpm: Int,
        val lt2HrBpm: Int,
        val confidence0To1: Double,
        val cleanWindowCount: Int
    )

    /** Extract strictly quality-gated 2-minute DFA α1 windows from raw 1Hz workout samples. */
    fun extractCleanWindows(workoutSamples: List<OneHzSample>): List<Alpha1Window> {
        if (workoutSamples.size < WINDOW_SEC) return emptyList()
        val sorted = workoutSamples.sortedBy { it.epochSec }
        val tMin = sorted.first().epochSec
        val tMax = sorted.last().epochSec
        if (tMax - tMin < WINDOW_SEC - 10L) return emptyList()

        val out = ArrayList<Alpha1Window>()
        var winStart = tMin
        var loIdx = 0
        while (winStart + WINDOW_SEC - 10L <= tMax) {
            val winEnd = winStart + WINDOW_SEC
            while (loIdx < sorted.size && sorted[loIdx].epochSec < winStart) loIdx++
            var hiIdx = loIdx
            while (hiIdx < sorted.size && sorted[hiIdx].epochSec < winEnd) hiIdx++

            if (hiIdx - loIdx >= 90) {
                evaluateWindow(sorted.subList(loIdx, hiIdx), winStart)?.let { out.add(it) }
            }
            winStart += STRIDE_SEC
        }
        return out
    }

    /**
     * Core exact DFA α1 computation over scales n in 4..16 beats (forward + reverse passes).
     * White noise -> ~0.50; 1/f pink noise -> ~1.00; random walk -> ~1.50.
     */
    fun computeAlpha1(rrMs: DoubleArray): Double? {
        val m = rrMs.size
        if (m < 64) return null

        var mean = 0.0
        for (v in rrMs) mean += v
        mean /= m.toDouble()

        // Integrated profile y[k] = sum_{i=0..k} (rr[i] - mean)
        val y = DoubleArray(m)
        var acc = 0.0
        for (i in 0 until m) {
            acc += rrMs[i] - mean
            y[i] = acc
        }

        val logN = DoubleArray(13) // n = 4..16
        val logF = DoubleArray(13)
        var validScales = 0

        for (n in 4..16) {
            val numBoxes = m / n
            if (numBoxes < 4) continue

            // Precompute OLS x constants for 0..(n-1)
            val dn = n.toDouble()
            val meanX = (n - 1) * 0.5
            var sumXX = 0.0
            for (j in 0 until n) {
                val dx = j - meanX
                sumXX += dx * dx
            }

            var sumSqErr = 0.0
            var totalPts = 0

            // Forward pass
            for (b in 0 until numBoxes) {
                sumSqErr += boxDetrendedSqErr(y, b * n, n, meanX, sumXX, dn)
                totalPts += n
            }
            // Reverse pass (uses trailing remainder beats so zero data is wasted)
            val revBase = m - numBoxes * n
            for (b in 0 until numBoxes) {
                sumSqErr += boxDetrendedSqErr(y, revBase + b * n, n, meanX, sumXX, dn)
                totalPts += n
            }

            val f = sqrt(sumSqErr / totalPts.toDouble())
            if (f > 1e-9 && f.isFinite()) {
                logN[validScales] = ln(dn)
                logF[validScales] = ln(f)
                validScales++
            }
        }
        if (validScales < 8) return null

        // Ordinary least squares slope of logF vs logN
        var mx = 0.0
        var my = 0.0
        for (i in 0 until validScales) { mx += logN[i]; my += logF[i] }
        mx /= validScales
        my /= validScales
        var num = 0.0
        var den = 0.0
        for (i in 0 until validScales) {
            val dx = logN[i] - mx
            num += dx * (logF[i] - my)
            den += dx * dx
        }
        if (den <= 1e-9) return null
        val slope = num / den
        return slope.takeIf { it.isFinite() && it in 0.05..1.85 }
    }

    /**
     * Aggregate clean DFA α1 windows across workouts via robust Theil-Sen regression to estimate
     * personal LT1 (α1 = 0.75) and LT2 (α1 = 0.50) heart rates.
     */
    fun estimateThresholds(
        windows: List<Alpha1Window>,
        restingHrBpm: Double,
        maxHrBpm: Int
    ): ThresholdEstimate? {
        val clean = windows.filter {
            it.artifactFraction < MAX_ARTIFACT_FRACTION &&
                it.cleanBeatCount >= MIN_CLEAN_BEATS &&
                it.alpha1 in 0.25..1.45 &&
                it.avgHrBpm in (restingHrBpm + 25.0)..maxHrBpm.toDouble()
        }
        if (clean.size < 12) return null

        val minHr = clean.minOf { it.avgHrBpm }
        val maxObsHr = clean.maxOf { it.avgHrBpm }
        val hrRange = maxObsHr - minHr
        if (hrRange < 22.0) return null

        // Robust Theil-Sen median slope of alpha1 vs HR (resists outlier windows)
        val slopes = ArrayList<Double>()
        for (i in clean.indices) {
            for (j in (i + 1) until clean.size) {
                val dHr = clean[j].avgHrBpm - clean[i].avgHrBpm
                if (abs(dHr) >= 5.0) {
                    slopes.add((clean[j].alpha1 - clean[i].alpha1) / dHr)
                }
            }
        }
        if (slopes.size < 10) return null
        val slope = HrvAndStressEngine.median(slopes)
        // Physiologically, DFA α1 MUST decline as exercise HR rises
        if (slope >= -0.003 || slope < -0.04) return null

        val intercepts = clean.map { it.alpha1 - slope * it.avgHrBpm }
        val intercept = HrvAndStressEngine.median(intercepts)

        val rawLt1 = ((0.75 - intercept) / slope).roundToInt()
        val rawLt2 = ((0.50 - intercept) / slope).roundToInt()

        val span = (maxHrBpm - restingHrBpm).coerceAtLeast(40.0)
        val lt1Min = (restingHrBpm + 0.45 * span).roundToInt()
        val lt1Max = (restingHrBpm + 0.85 * span).roundToInt()
        val lt2Max = (maxHrBpm - 4).coerceAtLeast(lt1Min + 10)
        if (rawLt1 !in lt1Min..lt1Max) return null
        if (rawLt2 !in (rawLt1 + 6)..lt2Max) return null

        // Compute goodness-of-fit R² for honest confidence score
        val meanA = clean.map { it.alpha1 }.average()
        var ssTot = 0.0
        var ssRes = 0.0
        for (w in clean) {
            val pred = intercept + slope * w.avgHrBpm
            ssRes += (w.alpha1 - pred) * (w.alpha1 - pred)
            ssTot += (w.alpha1 - meanA) * (w.alpha1 - meanA)
        }
        val r2 = if (ssTot > 1e-6) (1.0 - ssRes / ssTot).coerceIn(0.0, 1.0) else 0.0
        val countFactor = ((clean.size - 10.0) / 25.0).coerceIn(0.2, 1.0)
        val spanFactor = ((hrRange - 18.0) / 32.0).coerceIn(0.3, 1.0)
        val confidence = ((0.45 * r2 + 0.35 * countFactor + 0.20 * spanFactor) * 100.0).roundToInt() / 100.0

        return ThresholdEstimate(
            lt1HrBpm = rawLt1,
            lt2HrBpm = rawLt2,
            confidence0To1 = confidence.coerceIn(0.0, 1.0),
            cleanWindowCount = clean.size
        )
    }

    private fun evaluateWindow(chunk: List<OneHzSample>, startEpochSec: Long): Alpha1Window? {
        // Hard reject if ANY optical saturation occurred in the 2-min window
        if (chunk.any { it.opticalSaturated }) return null

        val hrs = chunk.mapNotNull { it.hrBpm.takeIf { h -> h in 50..225 }?.toDouble() }
        // Require >= 90% valid HR coverage (108 of 120 seconds) so missing seconds cannot slip past silently
        if (hrs.size < 108) return null
        val hrSd = HrvAndStressEngine.stddev(hrs) ?: return null
        if (hrSd > MAX_WINDOW_HR_SD) return null
        val avgHr = hrs.average()

        // Route beat extraction through Layer 0 BeatQualityFilter (single source of truth)
        val beatStream = BeatQualityFilter.extract(chunk, mode = ExtractionMode.WORKOUT)
        val beats = beatStream.beats
        if (beats.size < MIN_CLEAN_BEATS) return null

        // Check actual physiological beat completeness against expected beat count avgHr * (120 / 60):
        // missing RR packets (rrMs.isEmpty()) MUST count against the < 5% DFA artifact budget!
        val windowSpanSec = ((chunk.last().epochSec - chunk.first().epochSec) + 1L).coerceAtLeast(108L)
        val expectedBeats = (avgHr * (windowSpanSec / 60.0)).coerceAtLeast(MIN_CLEAN_BEATS.toDouble())

        // Reject any temporal gap > 2.5 s inside the beat series (missing-beat dropout destroys lag correlations)
        var cleanCount = 0
        var lastCleanTimeMs = Long.MIN_VALUE
        for (b in beats) {
            if (b.flag == BeatFlag.CLEAN) {
                if (lastCleanTimeMs != Long.MIN_VALUE && (b.timeMs - lastCleanTimeMs) > 2500L) {
                    return null
                }
                lastCleanTimeMs = b.timeMs
                cleanCount++
            }
        }
        if (cleanCount < MIN_CLEAN_BEATS) return null

        // Check that cumulative RR duration actually spans >= 92% of the window (catches silent subsampling!)
        val cleanDurationMs = beats.filter { it.flag == BeatFlag.CLEAN }.sumOf { it.rrMs }
        if (cleanDurationMs < windowSpanSec * 1000.0 * 0.90) return null

        val missingBeats = (expectedBeats - cleanCount).coerceAtLeast(0.0)
        val totalRejected = beatStream.rejectedSensorBeats + beatStream.rejectedArtifactBeats
        val denom = maxOf(expectedBeats, beatStream.totalRawBeats.toDouble()).coerceAtLeast(1.0)
        val artifactFraction = maxOf(
            totalRejected.toDouble() / denom,
            missingBeats / expectedBeats
        ).coerceIn(0.0, 1.0)
        if (artifactFraction >= MAX_ARTIFACT_FRACTION) return null

        // Linearly interpolate isolated rejected beats instead of deleting them so DFA beat-index phase stays exact
        val series = DoubleArray(beats.size)
        for (i in beats.indices) {
            if (beats[i].flag == BeatFlag.CLEAN) {
                series[i] = beats[i].rrMs
            } else {
                var prevIdx = i - 1
                while (prevIdx >= 0 && beats[prevIdx].flag != BeatFlag.CLEAN) prevIdx--
                var nextIdx = i + 1
                while (nextIdx < beats.size && beats[nextIdx].flag != BeatFlag.CLEAN) nextIdx++
                series[i] = when {
                    prevIdx >= 0 && nextIdx < beats.size -> {
                        val t = (i - prevIdx).toDouble() / (nextIdx - prevIdx).toDouble()
                        beats[prevIdx].rrMs + t * (beats[nextIdx].rrMs - beats[prevIdx].rrMs)
                    }
                    prevIdx >= 0 -> beats[prevIdx].rrMs
                    nextIdx < beats.size -> beats[nextIdx].rrMs
                    else -> 60_000.0 / avgHr
                }
            }
        }

        val alpha1 = computeAlpha1(series) ?: return null
        return Alpha1Window(
            startEpochSec = startEpochSec,
            avgHrBpm = (avgHr * 10.0).roundToInt() / 10.0,
            alpha1 = (alpha1 * 1000.0).roundToInt() / 1000.0,
            artifactFraction = (artifactFraction * 1000.0).roundToInt() / 1000.0,
            cleanBeatCount = cleanCount
        )
    }

    private fun boxDetrendedSqErr(
        y: DoubleArray,
        offset: Int,
        n: Int,
        meanX: Double,
        sumXX: Double,
        dn: Double
    ): Double {
        var meanY = 0.0
        for (j in 0 until n) meanY += y[offset + j]
        meanY /= dn
        var sumXY = 0.0
        for (j in 0 until n) {
            sumXY += (j - meanX) * (y[offset + j] - meanY)
        }
        val slope = sumXY / sumXX
        val intercept = meanY - slope * meanX
        var err = 0.0
        for (j in 0 until n) {
            val diff = y[offset + j] - (intercept + slope * j)
            err += diff * diff
        }
        return err
    }
}
