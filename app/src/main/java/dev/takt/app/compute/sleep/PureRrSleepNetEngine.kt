package dev.takt.app.compute.sleep

import dev.takt.app.compute.OneHzSample
import dev.takt.app.compute.SleepEpoch
import dev.takt.app.compute.SleepStage
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure-Kotlin, zero-dependency float32 neural network engine for **TaktRrSleepNet v2 (24M Multi-Cohort)**.
 *
 * Trained end-to-end on 238 clinical & healthy PSG nights across 4 countries (212,440 30-second epochs;
 * 71.9% 4-class accuracy / κ=0.586 on unseen young males <=35, 77.4% / κ=0.671 on healthy controls).
 *
 * - Loads BN-folded weights from classpath resource `/takt_rr_sleep_nn_v2.bin` (~630 KB, 161,220 floats),
 *   so it runs identically on Android devices AND in JVM unit tests with zero native `.so` dependencies.
 * - Uses 16 domain-invariant cardio-respiratory RR features (zero accelerometer -> zero cross-device
 *   domain shift between clinical ECG PSG and optical WHOOP 5.0 MG RR intervals).
 * - Inference latency: ~15–25 ms for a full 8-hour night (960 epochs), ~5 ms for SmartAlarm wake window.
 */
object PureRrSleepNetEngine {

    const val NUM_FEATURES = 16
    const val HIDDEN = 64
    const val NUM_CLASSES = 4
    private const val RESOURCE_PATH = "/takt_rr_sleep_nn_v2.bin"

    private class Weights(
        val s1w: FloatArray, val s1b: FloatArray,   // (24, 16, 3), (24)
        val s2w: FloatArray, val s2b: FloatArray,   // (24, 16, 7), (24)
        val s3w: FloatArray, val s3b: FloatArray,   // (16, 16, 15), (16)
        val c2w: FloatArray, val c2b: FloatArray,   // (64, 64, 5), (64)
        val g0fWih: FloatArray, val g0fWhh: FloatArray, val g0fBih: FloatArray, val g0fBhh: FloatArray,
        val g0rWih: FloatArray, val g0rWhh: FloatArray, val g0rBih: FloatArray, val g0rBhh: FloatArray,
        val g1fWih: FloatArray, val g1fWhh: FloatArray, val g1fBih: FloatArray, val g1fBhh: FloatArray,
        val g1rWih: FloatArray, val g1rWhh: FloatArray, val g1rBih: FloatArray, val g1rBhh: FloatArray,
        val h0w: FloatArray, val h0b: FloatArray,   // (64, 128), (64)
        val h3w: FloatArray, val h3b: FloatArray    // (4, 64), (4)
    )

    private val weights: Weights? by lazy { loadWeights() }

    val isAvailable: Boolean get() = weights != null

    data class LiveStagePrediction(
        val stage: SleepStage,
        val probs: FloatArray, // [AWAKE, LIGHT, DEEP, REM]
        val confidence: Float
    )

    private fun loadWeights(): Weights? = runCatching {
        val stream = PureRrSleepNetEngine::class.java.getResourceAsStream(RESOURCE_PATH) ?: return null
        val bytes = stream.use { it.readBytes() }
        if (bytes.size < 20) return null
        if (bytes[0] != 'T'.code.toByte() || bytes[1] != 'R'.code.toByte() ||
            bytes[2] != 'S'.code.toByte() || bytes[3] != 'N'.code.toByte()
        ) return null

        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        bb.position(4)
        val ver = bb.int
        val inCh = bb.int
        val hid = bb.int
        val classes = bb.int
        if (ver != 1 || inCh != NUM_FEATURES || hid != HIDDEN || classes != NUM_CLASSES) return null

        fun readF(n: Int): FloatArray {
            val out = FloatArray(n)
            for (i in 0 until n) out[i] = bb.float
            return out
        }

        Weights(
            s1w = readF(24 * 16 * 3), s1b = readF(24),
            s2w = readF(24 * 16 * 7), s2b = readF(24),
            s3w = readF(16 * 16 * 15), s3b = readF(16),
            c2w = readF(64 * 64 * 5), c2b = readF(64),
            g0fWih = readF(192 * 64), g0fWhh = readF(192 * 64), g0fBih = readF(192), g0fBhh = readF(192),
            g0rWih = readF(192 * 64), g0rWhh = readF(192 * 64), g0rBih = readF(192), g0rBhh = readF(192),
            g1fWih = readF(192 * 128), g1fWhh = readF(192 * 64), g1fBih = readF(192), g1fBhh = readF(192),
            g1rWih = readF(192 * 128), g1rWhh = readF(192 * 64), g1rBih = readF(192), g1rBhh = readF(192),
            h0w = readF(64 * 128), h0b = readF(64),
            h3w = readF(4 * 64), h3b = readF(4)
        )
    }.getOrNull()

    /**
     * Exact forward pass matching PyTorch `TaktRrSleepNet` (`features: [T][16]` -> `logits: [T][4]`).
     */
    fun forwardLogits(features: Array<FloatArray>): Array<FloatArray>? {
        val w = weights ?: return null
        val tLen = features.size
        if (tLen == 0) return emptyArray()

        // Transpose input to channel-first (16, T) for cache-friendly Conv1d
        val xCh = Array(NUM_FEATURES) { c -> FloatArray(tLen) { t -> features[t][c] } }

        // Stem: Conv1d(k=3, 24) || Conv1d(k=7, 24) || Conv1d(k=15, 16) -> (64, T) + GELU
        val h1 = Array(64) { FloatArray(tLen) }
        conv1dInto(xCh, w.s1w, w.s1b, outCh = 24, inCh = 16, k = 3, dst = h1, dstOffset = 0, tLen = tLen)
        conv1dInto(xCh, w.s2w, w.s2b, outCh = 24, inCh = 16, k = 7, dst = h1, dstOffset = 24, tLen = tLen)
        conv1dInto(xCh, w.s3w, w.s3b, outCh = 16, inCh = 16, k = 15, dst = h1, dstOffset = 48, tLen = tLen)
        for (c in 0 until 64) {
            val row = h1[c]
            for (t in 0 until tLen) row[t] = gelu(row[t])
        }

        // Residual Conv2 (64 -> 64, k=5) + GELU + residual add -> time-first (T, 64)
        val c2Out = Array(64) { FloatArray(tLen) }
        conv1dInto(h1, w.c2w, w.c2b, outCh = 64, inCh = 64, k = 5, dst = c2Out, dstOffset = 0, tLen = tLen)
        val gruIn0 = Array(tLen) { t ->
            FloatArray(64) { c -> h1[c][t] + gelu(c2Out[c][t]) }
        }

        // 2-layer Bidirectional GRU
        val gruOut0 = runBiGruLayer(
            input = gruIn0, inDim = 64, hidden = 64,
            fWih = w.g0fWih, fWhh = w.g0fWhh, fBih = w.g0fBih, fBhh = w.g0fBhh,
            rWih = w.g0rWih, rWhh = w.g0rWhh, rBih = w.g0rBih, rBhh = w.g0rBhh
        )
        val gruOut1 = runBiGruLayer(
            input = gruOut0, inDim = 128, hidden = 64,
            fWih = w.g1fWih, fWhh = w.g1fWhh, fBih = w.g1fBih, fBhh = w.g1fBhh,
            rWih = w.g1rWih, rWhh = w.g1rWhh, rBih = w.g1rBih, rBhh = w.g1rBhh
        )

        // Head: Linear(128 -> 64) + GELU + Linear(64 -> 4)
        val logits = Array(tLen) { FloatArray(NUM_CLASSES) }
        val mid = FloatArray(64)
        for (t in 0 until tLen) {
            val g = gruOut1[t]
            for (o in 0 until 64) {
                var sum = w.h0b[o]
                val rowOff = o * 128
                for (i in 0 until 128) sum += w.h0w[rowOff + i] * g[i]
                mid[o] = gelu(sum)
            }
            val outRow = logits[t]
            for (o in 0 until NUM_CLASSES) {
                var sum = w.h3b[o]
                val rowOff = o * 64
                for (i in 0 until 64) sum += w.h3w[rowOff + i] * mid[i]
                outRow[o] = sum
            }
        }
        return logits
    }

    /**
     * End-to-end neural night sleep decoder returning [HsmmSleepDecoder.DecodedNight], or `null`
     * when night duration is out-of-distribution for the full-night PSG training cohort (< 3.5h,
     * where only 5/238 PSG nights existed) or RR coverage is insufficient (clean fallback to [HsmmSleepDecoder]).
     */
    fun decodeNightOrNull(
        sortedSamples: List<OneHzSample>,
        multimodalFeatures: List<SleepFeatureExtractor.SleepEpochFeatures>
    ): HsmmSleepDecoder.DecodedNight? {
        if (!isAvailable || sortedSamples.size < 12_600 || multimodalFeatures.size < 420) return null

        val t0 = sortedSamples.first().epochSec.toDouble()
        val tEnd = sortedSamples.last().epochSec.toDouble()
        val tGrid = ((tEnd - t0).toLong() / 30L).toInt() + 1
        if (tGrid < 420) return null

        val (rawBt, rawRr) = collectSampleRr(sortedSamples, t0)
        val (bt, rr) = cleanRrSeries(rawBt, rawRr)
        if (bt.size < 120) return null

        val extracted = extractRrEpochFeatures(bt, rr, t0, tGrid)
        val rrFeats = extracted.features
        val validEpochFrac = extracted.validEpochFrac
        val rrBeatCounts = extracted.validRrCounts
        // Require genuine RR coverage (>= 35% of 30s epochs); otherwise fall back cleanly to HSMM
        if (validEpochFrac < 0.35) return null

        val logits = forwardLogits(rrFeats) ?: return null
        val n = multimodalFeatures.size
        val validHrs = multimodalFeatures.mapNotNull { it.hr.takeIf { h -> h.isFinite() && h > 30.0 } }.toDoubleArray()
        val nightMedianHr = if (validHrs.isNotEmpty()) medianOf(validHrs) else 60.0
        val statePath = IntArray(n)
        var certaintySum = 0.0
        var asleepCount = 0
        val ln4 = ln(4.0)

        for (i in 0 until n) {
            val f = multimodalFeatures[i]
            val gridIdx = ((f.startSec - t0.toLong()) / 30L).toInt().coerceIn(0, tGrid - 1)
            val isSignalBlackout = (!f.hr.isFinite() || f.hr <= 30.0) || rrBeatCounts[gridIdx] < 4
            if (isSignalBlackout) {
                // Never hallucinate Deep/REM during optical saturation or RR dropouts
                statePath[i] = if (f.motionActiveFrac >= 0.25 || f.motionP90 >= 0.08) 0 else 1
                continue
            }
            val row = logits[gridIdx]
            // Physical actigraphy gate + Bayesian fusion on Wake logit ONLY (preserves 100% of NN Deep/REM/Light):
            // Pure-RR PSG NN has no accelerometer channel; sustained waking wrist motion + elevated HR is unmistakably Awake.
            val hasMotionSensor = f.motionP90 > 0.0
            val hrElevated = f.hr >= nightMedianHr + 6.0
            if (hasMotionSensor && f.motionActiveFrac >= 0.30 && f.motionP90 >= 0.08 && hrElevated && f.coarseAsleepFrac < 0.50) {
                statePath[i] = 0
                continue
            }
            val wakeMotionDelta = if (hasMotionSensor) {
                when {
                    f.motionActiveFrac >= 0.45 && f.motionP90 >= 0.06 -> 3.5f
                    f.motionActiveFrac >= 0.25 && f.motionP90 >= 0.05 -> 1.6f
                    // motionActiveFrac is already wear-site-normalized (0.040g left, 0.058g right, 0.028g bicep)
                    f.motionActiveFrac == 0.0 && f.hr <= nightMedianHr + 10.0 -> -1.5f
                    f.motionActiveFrac <= 0.04 && f.hr <= nightMedianHr + 5.0 -> -1.2f
                    else -> 0.0f
                }
            } else 0.0f
            val adj0 = row[0] + wakeMotionDelta
            var bestS = 0
            var bestV = adj0
            for (s in 1 until NUM_CLASSES) {
                if (row[s] > bestV) {
                    bestV = row[s]
                    bestS = s
                }
            }
            statePath[i] = bestS
            if (bestS != 0) {
                asleepCount++
                var z = 0.0
                val p = DoubleArray(4) { s ->
                    val lv = if (s == 0) adj0 else row[s]
                    exp((lv - bestV).toDouble().coerceAtLeast(-40.0)).also { z += it }
                }
                var h = 0.0
                if (z > 0.0) {
                    for (s in 0..3) {
                        val ps = p[s] / z
                        if (ps > 1e-12) h -= ps * ln(ps)
                    }
                }
                certaintySum += (1.0 - h / ln4).coerceIn(0.0, 1.0)
            }
        }

        // Remove isolated 30-second Deep/REM micro-islands (single-epoch AASM flicker suppression)
        for (i in 1 until n - 1) {
            val st = statePath[i]
            if ((st == 2 || st == 3) && statePath[i - 1] != st && statePath[i + 1] != st) {
                statePath[i] = if (statePath[i - 1] == statePath[i + 1]) statePath[i - 1] else 1
            }
        }

        // Guard: if neural net predicts < 4 asleep epochs, return null -> HSMM fallback
        if (asleepCount < 4) return null

        val epochs = List(n) { i ->
            val f = multimodalFeatures[i]
            SleepEpoch(
                epochStartSec = f.startSec,
                durationSec = 30,
                stage = SleepStage.entries[statePath[i]],
                avgHr = if (f.hr.isFinite()) f.hr else 0.0,
                rmssdMs = f.rmssd,
                motionG = f.motionP90.coerceAtLeast(0.0)
            )
        }

        // True SOL, WASO, awakenings from decoded hypnogram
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
        val emissionMargin = (certaintySum / asleepCount).coerceIn(0.0, 1.0)
        val stageConf = (0.55 * validEpochFrac + 0.45 * emissionMargin).coerceIn(0.0, 1.0)

        return HsmmSleepDecoder.DecodedNight(
            epochs = epochs,
            sleepOnsetLatencyMin = solMin,
            wasoMin = wasoMin,
            awakeningsCount = awakenings,
            stageConfidence0To1 = (stageConf * 100.0).toInt() / 100.0,
            featureCoverage0To1 = (validEpochFrac * 100.0).toInt() / 100.0,
            estimatedCycleHours = 1.50
        )
    }

    /**
     * Fast real-time stage prediction for SmartAlarm (~5 ms over trailing 2–6 hours of sleep RR).
     * Returns the softmax average over the last 3 epochs (90s) to resist single-epoch jitter,
     * or `null` if `< 45 min` of clean sleep RR context is available.
     */
    fun predictLatestWakeStage(sortedTailSamples: List<OneHzSample>): LiveStagePrediction? {
        if (!isAvailable || sortedTailSamples.size < 2700) return null // require >= 45m context for valid per-night z-norm
        val t0 = sortedTailSamples.first().epochSec.toDouble()
        val tEnd = sortedTailSamples.last().epochSec.toDouble()
        val tGrid = ((tEnd - t0).toLong() / 30L).toInt() + 1
        if (tGrid < 90) return null

        val (rawBt, rawRr) = collectSampleRr(sortedTailSamples, t0)
        val (bt, rr) = cleanRrSeries(rawBt, rawRr)
        if (bt.size < 400) return null

        val extracted = extractRrEpochFeatures(bt, rr, t0, tGrid)
        if (extracted.validEpochFrac < 0.40) return null

        val logits = forwardLogits(extracted.features) ?: return null
        val tailCount = min(3, tGrid)
        val avgProbs = FloatArray(NUM_CLASSES)
        for (k in 0 until tailCount) {
            val row = logits[tGrid - 1 - k]
            val m = max(max(row[0], row[1]), max(row[2], row[3]))
            var z = 0.0
            val p = DoubleArray(NUM_CLASSES) { s -> exp((row[s] - m).toDouble().coerceAtLeast(-40.0)).also { z += it } }
            for (s in 0 until NUM_CLASSES) avgProbs[s] += (p[s] / z).toFloat() / tailCount
        }
        var bestS = 0
        for (s in 1 until NUM_CLASSES) if (avgProbs[s] > avgProbs[bestS]) bestS = s
        return LiveStagePrediction(
            stage = SleepStage.entries[bestS],
            probs = avgProbs,
            confidence = avgProbs[bestS]
        )
    }

    // ── Exact 16-feature cardio-respiratory RR extractor (1:1 parity with Python train_rr_sleep_nn.py) ──

    private fun collectSampleRr(sorted: List<OneHzSample>, t0: Double): Pair<DoubleArray, DoubleArray> {
        val btList = ArrayList<Double>(sorted.size)
        val rrList = ArrayList<Double>(sorted.size)
        var curT = t0
        var prevEp = sorted.first().epochSec
        for (s in sorted) {
            if (s.opticalSaturated) continue
            val epD = s.epochSec.toDouble()
            // Tether beat cursor to wall-clock epochSec on gaps or drift > 1.8s (sub-60 bpm / dropped beats)
            if (s.epochSec - prevEp > 2L || abs(curT - epD) > 1.8) {
                curT = epD
            }
            for (v in s.rrMs) {
                if (v in 320..2000) {
                    btList.add(curT)
                    rrList.add(v.toDouble())
                    curT += v / 1000.0
                }
            }
            if (s.rrMs.isNotEmpty()) prevEp = s.epochSec
        }
        return DoubleArray(btList.size) { btList[it] } to DoubleArray(rrList.size) { rrList[it] }
    }

    private fun cleanRrSeries(bt: DoubleArray, rr: DoubleArray): Pair<DoubleArray, DoubleArray> {
        val n = rr.size
        if (n < 20) return DoubleArray(0) to DoubleArray(0)
        val keepBt = ArrayList<Double>(n)
        val keepRr = ArrayList<Double>(n)
        val win = DoubleArray(11)
        for (i in 0 until n) {
            val lo = max(0, i - 5)
            val hi = min(n, i + 6)
            val len = hi - lo
            for (k in 0 until len) win[k] = rr[lo + k]
            win.sort(0, len)
            val med = if (len % 2 == 1) win[len / 2] else 0.5 * (win[len / 2 - 1] + win[len / 2])
            if (abs(rr[i] - med) <= 0.22 * med) {
                keepBt.add(bt[i])
                keepRr.add(rr[i])
            }
        }
        return DoubleArray(keepBt.size) { keepBt[it] } to DoubleArray(keepRr.size) { keepRr[it] }
    }

    internal data class ExtractedRrFeatures(
        val features: Array<FloatArray>,
        val validEpochFrac: Double,
        val validRrCounts: IntArray
    )

    internal fun extractRrEpochFeatures(
        bt: DoubleArray,
        rr: DoubleArray,
        t0: Double,
        tLen: Int
    ): ExtractedRrFeatures {
        val validRrCounts = IntArray(tLen)
        if (bt.size < 60 || tLen < 30) {
            return ExtractedRrFeatures(Array(tLen) { FloatArray(NUM_FEATURES) }, 0.0, validRrCounts)
        }

        val hrLocal = DoubleArray(tLen) { Double.NaN }
        val hrStd30 = DoubleArray(tLen) { Double.NaN }
        val hrStd5m = DoubleArray(tLen) { Double.NaN }
        val lnRmssd30 = DoubleArray(tLen) { Double.NaN }
        val lnRmssd5m = DoubleArray(tLen) { Double.NaN }
        val lnSdnn5m = DoubleArray(tLen) { Double.NaN }
        val sd1Sd25m = DoubleArray(tLen) { Double.NaN }
        val pnn505m = DoubleArray(tLen) { Double.NaN }
        val hfNu5m = DoubleArray(tLen) { Double.NaN }
        val lnLfHf5m = DoubleArray(tLen) { Double.NaN }
        val rsaCoh5m = DoubleArray(tLen) { Double.NaN }

        // Uniform 4 Hz linearly resampled tachogram for Welch PSD
        val fsRr = 4.0
        val nGrid = (tLen * 30 * 4).coerceAtLeast(1)
        val rr4Hz = DoubleArray(nGrid)
        var bPtr = 0
        val lastIdx = bt.size - 1
        for (g in 0 until nGrid) {
            val tg = t0 + g / fsRr
            while (bPtr < lastIdx && bt[bPtr + 1] < tg) bPtr++
            rr4Hz[g] = when {
                tg <= bt[0] -> rr[0]
                tg >= bt[lastIdx] -> rr[lastIdx]
                else -> {
                    val dt = bt[bPtr + 1] - bt[bPtr]
                    if (dt > 1e-9) rr[bPtr] + (rr[bPtr + 1] - rr[bPtr]) * ((tg - bt[bPtr]) / dt) else rr[bPtr]
                }
            }
        }

        val hann256 = DoubleArray(256) { i -> 0.5 * (1.0 - cos(2.0 * PI * i / 256.0)) }
        val hannNorm = hann256.sumOf { it * it } * fsRr
        val fftRe = DoubleArray(256)
        val fftIm = DoubleArray(256)
        val psdAcc = DoubleArray(129)

        var validHrEpochs = 0
        for (i in 0 until tLen) {
            val eStart = t0 + i * 30.0
            val eEnd = eStart + 30.0
            val s0 = lowerBound(bt, eStart)
            val e0 = lowerBound(bt, eEnd)
            val cnt30 = e0 - s0
            validRrCounts[i] = cnt30
            if (cnt30 >= 8) {
                validHrEpochs++
                val h30 = DoubleArray(cnt30) { k -> 60_000.0 / rr[s0 + k] }
                hrLocal[i] = medianOf(h30)
                hrStd30[i] = ln(1.0 + stdPop(h30))
                var sq = 0.0
                var adj = 0
                for (k in s0 + 1 until e0) {
                    val dt = bt[k] - bt[k - 1]
                    val dr = rr[k] - rr[k - 1]
                    if (dt <= 2.2 && abs(dr) <= 250.0) {
                        sq += dr * dr
                        adj++
                    }
                }
                if (adj >= 6) {
                    lnRmssd30[i] = ln(max(3.0, sqrt(sq / adj)))
                }
            }

            // 5-min centered macro autonomic & spectral window
            val center = eStart + 15.0
            val s5 = lowerBound(bt, center - 150.0)
            val e5 = lowerBound(bt, center + 150.0)
            val cnt5 = e5 - s5
            if (cnt5 >= 40) {
                val h5 = DoubleArray(cnt5) { k -> 60_000.0 / rr[s5 + k] }
                val r5 = DoubleArray(cnt5) { k -> rr[s5 + k] }
                hrStd5m[i] = ln(1.0 + stdPop(h5))
                val sdnn = stdPop(r5)
                lnSdnn5m[i] = ln(max(5.0, sdnn))
                var sq = 0.0
                var adj = 0
                var gt50 = 0
                for (k in s5 + 1 until e5) {
                    val dt = bt[k] - bt[k - 1]
                    val dr = rr[k] - rr[k - 1]
                    if (dt <= 2.2 && abs(dr) <= 250.0) {
                        sq += dr * dr
                        if (abs(dr) > 50.0) gt50++
                        adj++
                    }
                }
                if (adj >= 25) {
                    val rm5 = sqrt(sq / adj)
                    lnRmssd5m[i] = ln(max(3.0, rm5))
                    val sd1 = rm5 / sqrt(2.0)
                    val sd2Sq = max(1e-3, 2.0 * sdnn * sdnn - 0.5 * rm5 * rm5)
                    sd1Sd25m[i] = ln(max(0.05, sd1 / sqrt(sd2Sq)))
                    pnn505m[i] = gt50.toDouble() / adj
                }

                // Welch PSD (nperseg=256, 50% overlap=128) on 4 Hz resampled 5-min slice
                val gC = ((center - t0) * fsRr).toInt()
                val g0 = max(0, gC - 600)
                val g1 = min(nGrid, gC + 600)
                val segLen = g1 - g0
                if (segLen >= 320) {
                    var segMean = 0.0
                    for (g in g0 until g1) segMean += rr4Hz[g]
                    segMean /= segLen

                    psdAcc.fill(0.0)
                    var nSegs = 0
                    var pos = g0
                    while (pos + 256 <= g1) {
                        var winMean = 0.0
                        for (k in 0 until 256) winMean += rr4Hz[pos + k] - segMean
                        winMean /= 256.0
                        for (k in 0 until 256) {
                            fftRe[k] = (rr4Hz[pos + k] - segMean - winMean) * hann256[k]
                            fftIm[k] = 0.0
                        }
                        fft256(fftRe, fftIm)
                        for (bin in 0..128) {
                            val mag2 = fftRe[bin] * fftRe[bin] + fftIm[bin] * fftIm[bin]
                            val scale = if (bin == 0 || bin == 128) 1.0 else 2.0
                            psdAcc[bin] += (scale * mag2) / hannNorm
                        }
                        nSegs++
                        pos += 128
                    }
                    if (nSegs > 0) {
                        val df = fsRr / 256.0 // 0.015625 Hz per bin
                        // LF: [0.04, 0.15) -> bins 3..9; HF: [0.15, 0.40] -> bins 10..25
                        var lf = 0.0
                        for (b in 3..8) lf += 0.5 * (psdAcc[b] + psdAcc[b + 1]) / nSegs * df
                        var hf = 0.0
                        var hfMax = 0.0
                        var hfSum = 0.0
                        var hfCnt = 0
                        for (b in 10..25) {
                            val v = psdAcc[b] / nSegs
                            if (v > hfMax) hfMax = v
                            hfSum += v
                            hfCnt++
                            if (b < 25) hf += 0.5 * (v + psdAcc[b + 1] / nSegs) * df
                        }
                        val totLh = lf + hf
                        if (totLh > 1e-6 && hfCnt > 0) {
                            hfNu5m[i] = hf / totLh
                            lnLfHf5m[i] = ln((lf + 1e-6) / (hf + 1e-6))
                            val hfMean = hfSum / hfCnt
                            rsaCoh5m[i] = ln(max(1.0, hfMax / (hfMean + 1e-9)))
                        }
                    }
                }
            }
        }

        val validFrac = validHrEpochs.toDouble() / tLen
        if (validHrEpochs < 10) {
            return ExtractedRrFeatures(Array(tLen) { FloatArray(NUM_FEATURES) }, validFrac, validRrCounts)
        }

        // Linearly interpolate missing HR epochs
        val hrInterp = DoubleArray(tLen) { hrLocal[it] }
        val firstValid = (0 until tLen).first { hrLocal[it].isFinite() }
        val lastValid = (tLen - 1 downTo 0).first { hrLocal[it].isFinite() }
        for (i in 0 until firstValid) hrInterp[i] = hrLocal[firstValid]
        for (i in lastValid + 1 until tLen) hrInterp[i] = hrLocal[lastValid]
        var prevV = firstValid
        for (i in firstValid + 1..lastValid) {
            if (hrLocal[i].isFinite()) {
                if (i - prevV > 1) {
                    val v0 = hrLocal[prevV]
                    val v1 = hrLocal[i]
                    val span = (i - prevV).toDouble()
                    for (k in prevV + 1 until i) {
                        hrInterp[k] = v0 + (v1 - v0) * ((k - prevV) / span)
                    }
                }
                prevV = i
            }
        }

        val hrZ = robustZ(hrInterp, floor = 2.5, clip = 4.0)

        // Overnight linear detrend (non-positive slope clipped to [-15, 0])
        var sx = 0.0; var sy = 0.0; var sxx = 0.0; var sxy = 0.0; var vn = 0
        val denomT = max(1, tLen - 1).toDouble()
        for (i in 0 until tLen) {
            if (hrLocal[i].isFinite()) {
                val x = i / denomT
                val y = hrLocal[i]
                sx += x; sy += y; sxx += x * x; sxy += x * y; vn++
            }
        }
        val det = vn * sxx - sx * sx
        val rawSlope = if (abs(det) > 1e-12) (vn * sxy - sx * sy) / det else 0.0
        val slope = rawSlope.coerceIn(-15.0, 0.0)
        val residList = DoubleArray(vn)
        var ri = 0
        for (i in 0 until tLen) {
            if (hrLocal[i].isFinite()) {
                residList[ri++] = hrLocal[i] - slope * (i / denomT)
            }
        }
        val intercept = medianOf(residList)
        val hrDetrended = DoubleArray(tLen) { i -> hrInterp[i] - (slope * (i / denomT) + intercept) }
        val hrTrendZ = robustZ(hrDetrended, floor = 2.2, clip = 4.0)

        val hrDiff2m = FloatArray(tLen)
        for (i in 4 until tLen) hrDiff2m[i] = (hrZ[i] - hrZ[i - 4]).coerceIn(-3.5f, 3.5f)
        val hrRoll10m = rollingMean(hrZ, 20)
        val hrDiff10m = FloatArray(tLen) { i -> (hrZ[i] - hrRoll10m[i]).coerceIn(-3.5f, 3.5f) }

        val c4 = robustZ(hrStd30, 0.15, 3.5)
        val c5 = robustZ(hrStd5m, 0.15, 3.5)
        val c6 = robustZ(lnRmssd30, 0.18, 3.5)
        val c7 = robustZ(lnRmssd5m, 0.18, 3.5)
        val c8 = robustZ(lnSdnn5m, 0.18, 3.5)
        val c9 = robustZ(sd1Sd25m, 0.15, 3.5)
        val c10 = robustZ(pnn505m, 0.05, 3.5)
        val c11 = robustZ(hfNu5m, 0.08, 3.5)
        val c12 = robustZ(lnLfHf5m, 0.25, 3.5)
        val c13 = robustZ(rsaCoh5m, 0.18, 3.5)

        val out = Array(tLen) { i ->
            floatArrayOf(
                hrZ[i], hrTrendZ[i], hrDiff2m[i], hrDiff10m[i],
                c4[i], c5[i], c6[i], c7[i], c8[i], c9[i], c10[i], c11[i], c12[i], c13[i],
                ((i * 0.5 / 60.0) / 8.0).toFloat(),
                (i.toDouble() / denomT).toFloat()
            )
        }
        return ExtractedRrFeatures(out, validFrac, validRrCounts)
    }

    // ── Tensor math primitives (exact PyTorch float32 parity) ──

    private fun conv1dInto(
        x: Array<FloatArray>,
        w: FloatArray,
        b: FloatArray,
        outCh: Int,
        inCh: Int,
        k: Int,
        dst: Array<FloatArray>,
        dstOffset: Int,
        tLen: Int
    ) {
        val pad = k / 2
        val inStride = inCh * k
        for (o in 0 until outCh) {
            val outRow = dst[dstOffset + o]
            val bias = b[o]
            val oBase = o * inStride
            outRow.fill(bias)
            for (c in 0 until inCh) {
                val xRow = x[c]
                val wBase = oBase + c * k
                for (ki in 0 until k) {
                    val wk = w[wBase + ki]
                    val shift = ki - pad
                    val tStart = max(0, -shift)
                    val tEnd = min(tLen, tLen - shift)
                    for (t in tStart until tEnd) {
                        outRow[t] += wk * xRow[t + shift]
                    }
                }
            }
        }
    }

    private fun runBiGruLayer(
        input: Array<FloatArray>,
        inDim: Int,
        hidden: Int,
        fWih: FloatArray, fWhh: FloatArray, fBih: FloatArray, fBhh: FloatArray,
        rWih: FloatArray, rWhh: FloatArray, rBih: FloatArray, rBhh: FloatArray
    ): Array<FloatArray> {
        val tLen = input.size
        val out = Array(tLen) { FloatArray(hidden * 2) }
        runGruDir(input, inDim, hidden, fWih, fWhh, fBih, fBhh, out, outOffset = 0, reverse = false)
        runGruDir(input, inDim, hidden, rWih, rWhh, rBih, rBhh, out, outOffset = hidden, reverse = true)
        return out
    }

    private fun runGruDir(
        input: Array<FloatArray>,
        inDim: Int,
        hidden: Int,
        wih: FloatArray, whh: FloatArray, bih: FloatArray, bhh: FloatArray,
        out: Array<FloatArray>,
        outOffset: Int,
        reverse: Boolean
    ) {
        val tLen = input.size
        val hPrev = FloatArray(hidden)
        val gi = FloatArray(hidden * 3)
        val gh = FloatArray(hidden * 3)
        val h2 = hidden * 2
        val h3 = hidden * 3

        for (step in 0 until tLen) {
            val t = if (reverse) tLen - 1 - step else step
            val x = input[t]
            // gi = wih @ x + bih, gh = whh @ hPrev + bhh
            for (row in 0 until h3) {
                var si = bih[row]
                val wiBase = row * inDim
                for (i in 0 until inDim) si += wih[wiBase + i] * x[i]
                gi[row] = si

                var sh = bhh[row]
                val whBase = row * hidden
                for (j in 0 until hidden) sh += whh[whBase + j] * hPrev[j]
                gh[row] = sh
            }
            val dstRow = out[t]
            for (j in 0 until hidden) {
                val r = sigmoid(gi[j] + gh[j])
                val z = sigmoid(gi[hidden + j] + gh[hidden + j])
                val n = kotlin.math.tanh((gi[h2 + j] + r * gh[h2 + j]).toDouble()).toFloat()
                val hNew = (1.0f - z) * n + z * hPrev[j]
                hPrev[j] = hNew
                dstRow[outOffset + j] = hNew
            }
        }
    }

    private fun sigmoid(x: Float): Float = (1.0 / (1.0 + exp(-x.toDouble()))).toFloat()

    /** Exact GELU matching PyTorch default `F.gelu` (Abramowitz & Stegun 7.1.26 erf, max err < 1.5e-7). */
    private fun gelu(x: Float): Float {
        val xd = x.toDouble()
        val z = abs(xd) * 0.7071067811865475 // 1 / sqrt(2)
        val t = 1.0 / (1.0 + 0.3275911 * z)
        val poly = (((((1.061405429 * t - 1.453152027) * t) + 1.421413741) * t - 0.284496736) * t + 0.254829592) * t
        val erfAbs = 1.0 - poly * exp(-z * z)
        val erfVal = if (xd >= 0.0) erfAbs else -erfAbs
        return (0.5 * xd * (1.0 + erfVal)).toFloat()
    }

    // ── Signal helpers ──

    private fun robustZ(x: DoubleArray, floor: Double, clip: Double): FloatArray {
        val vals = ArrayList<Double>(x.size)
        for (v in x) if (v.isFinite()) vals.add(v)
        if (vals.size < 5) return FloatArray(x.size)
        val arr = DoubleArray(vals.size) { vals[it] }
        val med = medianOf(arr)
        val devs = DoubleArray(arr.size) { abs(arr[it] - med) }
        val mad = medianOf(devs) * 1.4826
        val sd = stdPop(arr)
        val sig = max(floor, max(mad, 0.75 * sd))
        return FloatArray(x.size) { i ->
            val v = x[i]
            if (v.isFinite()) ((v - med) / sig).coerceIn(-clip, clip).toFloat() else 0.0f
        }
    }

    private fun rollingMean(x: FloatArray, win: Int): FloatArray {
        val n = x.size
        val padL = win / 2
        val out = FloatArray(n)
        for (i in 0 until n) {
            var sum = 0.0
            for (k in 0 until win) {
                val idx = (i + k - padL).coerceIn(0, n - 1)
                sum += x[idx]
            }
            out[i] = (sum / win).toFloat()
        }
        return out
    }

    private fun lowerBound(arr: DoubleArray, target: Double): Int {
        var lo = 0
        var hi = arr.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (arr[mid] < target) lo = mid + 1 else hi = mid
        }
        return lo
    }

    private fun medianOf(arr: DoubleArray): Double {
        if (arr.isEmpty()) return 0.0
        val copy = arr.copyOf()
        copy.sort()
        val m = copy.size / 2
        return if (copy.size % 2 == 1) copy[m] else 0.5 * (copy[m - 1] + copy[m])
    }

    private fun stdPop(arr: DoubleArray): Double {
        if (arr.size < 2) return 0.0
        var mean = 0.0
        for (v in arr) mean += v
        mean /= arr.size
        var sumSq = 0.0
        for (v in arr) {
            val d = v - mean
            sumSq += d * d
        }
        return sqrt(sumSq / arr.size)
    }

    /** In-place iterative radix-2 Cooley-Tukey FFT for N = 256. */
    private fun fft256(re: DoubleArray, im: DoubleArray) {
        val n = 256
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val half = len shr 1
            val ang = -2.0 * PI / len
            val wLenR = cos(ang)
            val wLenI = sin(ang)
            var i = 0
            while (i < n) {
                var wR = 1.0
                var wI = 0.0
                for (k in 0 until half) {
                    val uR = re[i + k]
                    val uI = im[i + k]
                    val vR = re[i + k + half] * wR - im[i + k + half] * wI
                    val vI = re[i + k + half] * wI + im[i + k + half] * wR
                    re[i + k] = uR + vR
                    im[i + k] = uI + vI
                    re[i + k + half] = uR - vR
                    im[i + k + half] = uI - vI
                    val nextWR = wR * wLenR - wI * wLenI
                    wI = wR * wLenI + wI * wLenR
                    wR = nextWR
                }
                i += len
            }
            len = len shl 1
        }
    }

    private fun findSleepOnsetIndex(statePath: IntArray): Int {
        var run = 0
        for (i in statePath.indices) {
            if (statePath[i] != 0) {
                run++
                if (run >= 6) return i - 5
            } else {
                run = 0
            }
        }
        return statePath.indexOfFirst { it != 0 }.coerceAtLeast(0)
    }
}
