package dev.takt.app.compute.sleep

import dev.takt.app.compute.OneHzSample
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * Nightly blood-oxygen analysis for wrist reflectance SpO2 (WHOOP 1 Hz history).
 *
 * Why not "median of all 1 Hz values": the strap either holds/repeats its last SpO2 estimate across
 * seconds or duty-cycles red/IR measurements periodically during sleep, and the optical channel is
 * easily corrupted by motion or ambient-light saturation. A plain median over seconds is weighted by
 * hold duration and lets motion/saturation artefacts through.
 *
 * Pipeline (handles BOTH continuous/held 1 Hz AND duty-cycled sparse WHOOP sampling):
 *  1. Per-second gating — asleep epoch (HSMM), valid HR, value in 70..100, no optical saturation within
 *     ±[SAT_GUARD_SEC], no motion above the wear-site quiet threshold within ±[MOTION_GUARD_SEC].
 *  2. 30-s epoch collapsing — median of accepted seconds per 30-s bucket (collapses sample-and-hold
 *     runs and suppresses single-second spikes/dips).
 *     - Dense stream (median bucket fill ≥ [DENSE_SEC_PER_EPOCH]): requires ≥ [DENSE_SEC_PER_EPOCH]
 *       clean seconds per epoch and ≥ [MIN_DENSE_EPOCHS] clean epochs (15 min).
 *     - Sparse / duty-cycled stream: accepts any clean non-empty 30-s bucket, drops isolated
 *       single-bucket spikes (> [SPARSE_SPIKE_DIFF] pts from both neighbors), requires ≥ [MIN_SPARSE_EPOCHS].
 *  3. Night — outputs P50 (headline), P10 ("lowest" level robust to outliers), and clean coverage minutes.
 *  4. Desaturation rate (ODI-3-like) — computed only when epochs are dense & contiguous enough
 *     (≥ [MIN_ODI_EPOCHS] epochs and median inter-epoch gap ≤ [MAX_ODI_MEDIAN_GAP_EPOCHS]); otherwise null.
 *     Event = epoch ≤ local baseline − 3 pts, baseline = P90 of preceding [BASELINE_EPOCHS] clean epochs (5 min).
 */
object SpO2NightAnalyzer {

    const val SAT_GUARD_SEC = 10
    const val MOTION_GUARD_SEC = 15
    const val DENSE_SEC_PER_EPOCH = 10
    const val MIN_DENSE_EPOCHS = 30        // 15 min of clean 30-s epochs
    const val MIN_SPARSE_EPOCHS = 10       // 10 distinct clean measurement epochs when duty-cycled
    const val SPARSE_SPIKE_DIFF = 5.0
    const val MIN_ODI_EPOCHS = 40          // 20 min minimum for reliable ODI-3/hr
    const val MAX_ODI_MEDIAN_GAP_EPOCHS = 4 // <= 2 min median gap between clean epochs
    const val BASELINE_EPOCHS = 10
    const val DESAT_DROP = 3.0

    data class Result(
        val medianPct: Double?,
        val p10Pct: Double?,
        val desatPerHour: Double?,
        val validMin: Int,
        val cleanEpochs: Int
    )

    fun analyze(
        sorted: List<OneHzSample>,
        asleepEpochBuckets: Set<Int>,
        t0: Long,
        motionQuietG: Double
    ): Result {
        if (sorted.isEmpty()) return Result(null, null, null, 0, 0)
        val span = (sorted.last().epochSec - t0).toInt().coerceAtLeast(0) + 1
        if (span > 20 * 3600) return Result(null, null, null, 0, 0)

        // Prefix counts of "bad" seconds for O(1) guard-window checks.
        val satPrefix = IntArray(span + 1)
        val motionPrefix = IntArray(span + 1)
        val satAt = BooleanArray(span)
        val motionAt = BooleanArray(span)
        for (s in sorted) {
            val i = (s.epochSec - t0).toInt()
            if (i !in 0 until span) continue
            if (s.opticalSaturated) satAt[i] = true
            val m = s.motionG
            if (m != null && m > motionQuietG) motionAt[i] = true
        }
        for (i in 0 until span) {
            satPrefix[i + 1] = satPrefix[i] + if (satAt[i]) 1 else 0
            motionPrefix[i + 1] = motionPrefix[i] + if (motionAt[i]) 1 else 0
        }
        fun anyIn(prefix: IntArray, center: Int, radius: Int): Boolean {
            val a = (center - radius).coerceAtLeast(0)
            val b = (center + radius).coerceAtMost(span - 1)
            return prefix[b + 1] - prefix[a] > 0
        }

        // 1. Gate seconds, group into 30-s epochs.
        val perEpoch = HashMap<Int, MutableList<Int>>()
        for (s in sorted) {
            val v = s.spo2Pct ?: continue
            if (v !in 70..100 || s.hrBpm <= 30) continue
            val i = (s.epochSec - t0).toInt()
            if (i !in 0 until span) continue
            val bucket = i / 30
            if (bucket !in asleepEpochBuckets) continue
            if (anyIn(satPrefix, i, SAT_GUARD_SEC)) continue
            if (anyIn(motionPrefix, i, MOTION_GUARD_SEC)) continue
            perEpoch.getOrPut(bucket) { ArrayList(16) }.add(v)
        }
        if (perEpoch.isEmpty()) return Result(null, null, null, 0, 0)

        // 2. Detect continuous/held vs duty-cycled sparse sampling from bucket fill distribution.
        val bucketSizes = perEpoch.values.map { it.size.toDouble() }
        val isDense = percentile(bucketSizes, 0.50) >= DENSE_SEC_PER_EPOCH

        val rawEpochs = if (isDense) {
            perEpoch.entries
                .filter { it.value.size >= DENSE_SEC_PER_EPOCH }
                .sortedBy { it.key }
                .map { it.key to medianInt(it.value) }
        } else {
            val sortedSparse = perEpoch.entries
                .sortedBy { it.key }
                .map { it.key to medianInt(it.value) }
            rejectIsolatedSpikes(sortedSparse)
        }

        val minRequired = if (isDense) MIN_DENSE_EPOCHS else MIN_SPARSE_EPOCHS
        val validMin = if (isDense) rawEpochs.size / 2 else ((rawEpochs.size + 1) / 2)
        if (rawEpochs.size < minRequired) return Result(null, null, null, validMin, rawEpochs.size)

        val vals = rawEpochs.map { it.second }
        val median = percentile(vals, 0.50)
        val p10 = percentile(vals, 0.10)

        // 4. ODI-3-like events only when temporal resolution is contiguous enough to capture dips.
        val odi = computeOdiIfContiguous(rawEpochs)

        return Result(
            medianPct = (median * 10.0).roundToInt() / 10.0,
            p10Pct = (p10 * 10.0).roundToInt() / 10.0,
            desatPerHour = odi,
            validMin = validMin,
            cleanEpochs = rawEpochs.size
        )
    }

    private fun rejectIsolatedSpikes(epochs: List<Pair<Int, Double>>): List<Pair<Int, Double>> {
        if (epochs.size < 3) return epochs
        return epochs.filterIndexed { i, (_, v) ->
            if (i == 0 || i == epochs.lastIndex) return@filterIndexed true
            val prev = epochs[i - 1].second
            val next = epochs[i + 1].second
            val isSpike = abs(v - prev) > SPARSE_SPIKE_DIFF &&
                abs(v - next) > SPARSE_SPIKE_DIFF &&
                abs(prev - next) <= SPARSE_SPIKE_DIFF
            !isSpike
        }
    }

    private const val MAX_ODI_EVENT_EPOCHS = 6          // 3 min max transient desat latch (prevents permanent shift lock)

    private fun computeOdiIfContiguous(epochs: List<Pair<Int, Double>>): Double? {
        if (epochs.size < MIN_ODI_EPOCHS) return null
        val gaps = (1 until epochs.size).map { (epochs[it].first - epochs[it - 1].first).toDouble() }
        if (percentile(gaps, 0.50) > MAX_ODI_MEDIAN_GAP_EPOCHS) return null

        var events = 0
        var inEvent = false
        var eventEpochs = 0
        var prevEpochIdx = -1
        val window = ArrayDeque<Double>()
        for ((epochIdx, v) in epochs) {
            // Reset baseline & event latch across multi-minute awakenings / signal dropouts
            if (prevEpochIdx >= 0 && (epochIdx - prevEpochIdx) > MAX_ODI_MEDIAN_GAP_EPOCHS) {
                window.clear()
                inEvent = false
                eventEpochs = 0
            }
            prevEpochIdx = epochIdx

            if (window.size >= BASELINE_EPOCHS / 2) {
                val baseline = percentile(window.toList(), 0.90)
                if (!inEvent && v <= baseline - DESAT_DROP) {
                    events++
                    inEvent = true
                    eventEpochs = 1
                } else if (inEvent) {
                    if (v >= baseline - 1.0) {
                        inEvent = false
                        eventEpochs = 0
                    } else {
                        eventEpochs++
                        // Sustained >3 min plateau drop is a positional/strap baseline shift, NOT a 6-hour apnea:
                        // release latch & re-baseline so subsequent genuine desaturations are still detected.
                        if (eventEpochs > MAX_ODI_EVENT_EPOCHS) {
                            inEvent = false
                            eventEpochs = 0
                            window.clear()
                        }
                    }
                }
            }
            if (!inEvent) {
                window.addLast(v)
                if (window.size > BASELINE_EPOCHS) window.removeFirst()
            }
        }
        val validHours = epochs.size * 30.0 / 3600.0
        return (events / validHours * 10.0).roundToInt() / 10.0
    }

    private fun medianInt(v: List<Int>): Double {
        val s = v.sorted()
        val n = s.size
        return if (n % 2 == 1) s[n / 2].toDouble() else (s[n / 2 - 1] + s[n / 2]) / 2.0
    }

    /** Linear-interpolated percentile, q in 0..1. */
    fun percentile(values: List<Double>, q: Double): Double {
        val s = values.sorted()
        if (s.isEmpty()) return Double.NaN
        if (s.size == 1) return s[0]
        val pos = q.coerceIn(0.0, 1.0) * (s.size - 1)
        val lo = floor(pos).toInt()
        val hi = ceil(pos).toInt()
        return s[lo] + (s[hi] - s[lo]) * (pos - lo)
    }

    /**
     * Personal-baseline drop: positive = tonight is that many points below the median of prior nights.
     * Needs ≥ 5 prior nights, otherwise null (no relative judgement possible yet).
     */
    fun dropVsBaseline(tonight: Double?, priorNights: List<Double>): Double? {
        if (tonight == null) return null
        val prior = priorNights.filter { it in 80.0..100.0 }
        if (prior.size < 5) return null
        return percentile(prior, 0.5) - tonight
    }
}
