package dev.takt.app.compute

import dev.takt.app.compute.signal.BeatFlag
import dev.takt.app.compute.signal.BeatQualityFilter
import dev.takt.app.compute.signal.ClassifiedBeat
import dev.takt.app.compute.signal.ExtractionMode
import dev.takt.app.compute.sleep.SpO2NightAnalyzer
import dev.takt.app.compute.strain.WhoopWearSite
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Peer-reviewed HRV, Baevsky Stress Index, and Spectral RSA Respiratory Rate engine.
 *
 * Key integrity upgrades over naive 1Hz beat extraction:
 *  - Reconstructs continuous sub-second beat timestamps across contiguous 1Hz WHOOP records
 *    (eliminating the 1-second quantization bug that locked respiratory rate at 15.0 /min).
 *  - Tracks `rawIndex` prior to ectopic rejection so `computeRmssd` NEVER bridges across a
 *    deleted ectopic beat or recording gap.
 *  - Estimates respiratory rate via 4 Hz resampled Goertzel spectral RSA (0.15–0.45 Hz)
 *    with linear detrending, Hann windowing, parabolic peak interpolation, and SNR gating.
 */
object HrvAndStressEngine {

    const val STRESS_FLOOR_SI = 5.0
    const val STRESS_CEILING_SI = 600.0

    data class TimedBeat(
        val timeMs: Long,
        val rrMs: Double,
        val rawIndex: Int = 0
    )

    /** Extract artifact-cleaned NN beats with continuous sub-second timestamps and raw indices via [BeatQualityFilter]. */
    fun extractCleanNn(
        samples: List<OneHzSample>,
        wearProfile: dev.takt.app.compute.strain.WearSiteProfile = WhoopWearSite.RIGHT_WRIST.profile()
    ): List<TimedBeat> = BeatQualityFilter.extract(
        samples = samples,
        wearProfile = wearProfile,
        mode = ExtractionMode.NOCTURNAL
    ).cleanBeats.map { TimedBeat(timeMs = it.timeMs, rrMs = it.rrMs, rawIndex = it.rawIndex) }

    /** Compute strictly contiguous RMSSD (ms): never bridges deleted ectopics or dropouts; checks `dt` against `prev.rrMs`. */
    fun computeRmssd(beats: List<TimedBeat>): Double? {
        if (beats.size < 5) return null
        var sumSq = 0.0
        var count = 0
        for (i in 1 until beats.size) {
            val prev = beats[i - 1]
            val cur = beats[i]
            val dt = cur.timeMs - prev.timeMs
            val maxDt = minOf(2500L, (prev.rrMs * 1.45).toLong().coerceAtLeast(1500L))
            val isAdjacent = (cur.rawIndex == 0 && prev.rawIndex == 0) || (cur.rawIndex == prev.rawIndex + 1)
            if (isAdjacent && dt in 250L..maxDt) {
                val diff = cur.rrMs - prev.rrMs
                sumSq += diff * diff
                count++
            }
        }
        return if (count >= 4) sqrt(sumSq / count) else null
    }

    /**
     * Nightly RMSSD via strict 5-minute windows (median of valid 5-min window RMSSDs).
     * Requires >= 60% valid adjacent beat-pair coverage inside each 5-min window (adaptive to bradycardia),
     * preventing 15-beat fragments from distorting the nightly median.
     */
    fun computeNightlyRmssd(beats: List<TimedBeat>): Double? {
        if (beats.size < 40) return null
        val t0 = beats.first().timeMs
        val buckets = beats.groupBy { ((it.timeMs - t0) / 300_000L).toInt() }
        val windowRmssds = buckets.values.mapNotNull { w ->
            val medRr = median(w.map { it.rrMs }).coerceIn(350.0, 2000.0)
            val expectedPairs = (300_000.0 / medRr).roundToInt()
            val minPairs = maxOf(80, (expectedPairs * 0.60).roundToInt())
            val classified = w.map { ClassifiedBeat(it.timeMs, it.rrMs, it.rawIndex, BeatFlag.CLEAN) }
            val (rmssd, pairs) = BeatQualityFilter.computeContiguousRmssd(classified, minPairs = minPairs)
            if (pairs >= minPairs) rmssd else null
        }
        return if (windowRmssds.isNotEmpty()) median(windowRmssds) else null
    }

    /** Task Force SDNN index: arithmetic mean of SDNN across consecutive 5-minute windows */
    fun computeSdnnIndex(beats: List<TimedBeat>): Double? {
        if (beats.size < 15) return null
        val t0 = beats.first().timeMs
        val buckets = beats.groupBy { ((it.timeMs - t0) / 300_000L).toInt() }
        val sds = buckets.values.mapNotNull { w ->
            if (w.size >= 15) stddev(w.map { it.rrMs }) else null
        }
        return if (sds.isNotEmpty()) sds.average() else null
    }

    /**
     * Baevsky Stress Index: SI = AMo(%) / (2 * Mo(s) * MxDMn(s))
     * Uses 50 ms histogram bins over cleaned NN intervals (milliseconds -> seconds).
     */
    fun computeBaevskyStress(beats: List<TimedBeat>): StressResult {
        if (beats.size < 20) {
            return StressResult(null, null, null, "Нет данных")
        }
        val rrs = beats.map { it.rrMs }.sorted()
        val trim = (rrs.size * 0.02).toInt()
        val trimmed = if (rrs.size > 2 * trim + 10) rrs.subList(trim, rrs.size - trim) else rrs
        val minSec = trimmed.first() / 1000.0
        val maxSec = trimmed.last() / 1000.0
        val mxDMn = (maxSec - minSec).coerceAtLeast(0.02)

        val bins = HashMap<Int, Int>()
        for (v in trimmed) {
            val bin = (v / 50.0).toInt()
            bins[bin] = (bins[bin] ?: 0) + 1
        }
        val modeEntry = bins.maxByOrNull { it.value } ?: return StressResult(null, null, null, "Нет данных")
        val moSec = ((modeEntry.key * 50.0 + 25.0) / 1000.0).coerceAtLeast(0.3)
        val aMoPct = (modeEntry.value.toDouble() / trimmed.size) * 100.0

        val si = aMoPct / (2.0 * moSec * mxDMn)
        val score100 = stressScoreFromSi(si) ?: return StressResult(null, null, null, "Нет данных")
        val score3 = ((score100 / 100.0) * 3.0).coerceIn(0.0, 3.0)
        val level = when {
            score3 < 1.0 -> "Низкий"
            score3 < 2.0 -> "Умеренный"
            else -> "Высокий"
        }
        return StressResult(
            baevskySi = si,
            score0To100 = score100,
            score0To3 = (score3 * 10.0).roundToInt() / 10.0,
            levelRu = level
        )
    }

    /** Exact OpenStrap calibrated SI -> 0..100 mapping (`onehz_pipeline.dart:2545`) */
    fun stressScoreFromSi(si: Double?): Double? {
        if (si == null || !si.isFinite() || si <= 0.0) return null
        val lo = ln(STRESS_FLOOR_SI)
        val hi = ln(STRESS_CEILING_SI)
        return (100.0 * (ln(si) - lo) / (hi - lo)).coerceIn(0.0, 100.0)
    }

    /** Full waking-day stress output: clock-aligned 15-min series, day mean, and daytime resting baselines. */
    data class DaytimeStressSeries(
        val bucketsCsv: String,
        val dayMeanScore: Double?,
        val dayLevelRu: String,
        val measuredRestHrBpm: Double?,
        val measuredRestRmssdMs: Double?
    )

    /**
     * Non-locomotor waking predicate for daytime HR stress:
     * rejects workouts, sleep, optical saturation, firmware walking/running, corroborated stepping
     * cadence >= 40, SignalConditioner locomotion confidence > 0.35, and brisk arm swings,
     * while ALLOWING normal seated desk typing/gesturing so stressful work meetings aren't dropped.
     * Tighter per-second `quietMotionG` is enforced separately inside [BeatQualityFilter] for HRV.
     */
    private fun isStationaryWakingSecond(
        s: OneHzSample,
        quietMotionG: Float,
        locomotorConfidence: Double?,
        inWorkout: Boolean
    ): Boolean {
        if (inWorkout || s.opticalSaturated || s.hrBpm !in 38..210) return false
        if (s.coarseAsleep || s.coarseSleepState == 2) return false
        if (s.activityClass == 1 || s.activityClass == 2) return false
        if ((s.corroboratedStepCadence ?: 0) >= 40) return false
        if (locomotorConfidence != null && locomotorConfidence > 0.35) return false
        val hrMotionCeiling = maxOf(quietMotionG * 2.2f, 0.16f)
        if (s.motionG != null && s.motionG > hrMotionCeiling) return false
        return true
    }

    /**
     * Gated daytime NN extractor backed by [BeatQualityFilter] (Lipponen & Tarvainen 2019).
     * Accepts the UNFILTERED 1 Hz stream plus [excludeEpoch] so single rejected seconds ALWAYS advance
     * `rawIndex` and can never form false beat pairs across a 1-second motion/saturation spike.
     */
    fun extractCleanDaytimeNn(
        samples: List<OneHzSample>,
        quietMotionG: Float = 0.065f,
        excludeEpoch: (OneHzSample) -> Boolean = { false }
    ): List<TimedBeat> = BeatQualityFilter.extract(
        samples = samples,
        mode = ExtractionMode.DAYTIME,
        quietMotionOverrideG = quietMotionG.toDouble(),
        excludeEpoch = excludeEpoch
    ).cleanBeats.map { TimedBeat(timeMs = it.timeMs, rrMs = it.rrMs, rawIndex = it.rawIndex) }

    /**
     * WHOOP-aligned personalized daytime physiological stress score (0.0 – 3.0) for a ~15-min bucket:
     *  - Exclusively scores non-workout, non-locomotor waking seconds (returns null during
     *    runs/walks/off-wrist instead of fabricating a 3.0 stress spike).
     *  - Uses two-tier motion gating: 30s locomotorConfidence + desk-tolerant ceiling for HR, and
     *    strict `quietMotionG` + artifact-fraction <= 0.40 inside [BeatQualityFilter] for HRV RMSSD.
     *  - Pure HR + HRV autonomic model (WHOOP Stress Monitor design; removes non-stationary Baevsky SI
     *    which paradoxically dropped during acute HR ramps).
     *  - Asymmetric posture protection: low supine/lounging HR cannot cancel out severe vagal withdrawal.
     */
    fun computeDaytimeWindowStress(
        samples: List<OneHzSample>,
        personalRhrBpm: Double,
        personalHrvMs: Double?,
        daytimeRestHrBpm: Double? = null,
        daytimeRestRmssdMs: Double? = null,
        quietMotionG: Float = 0.065f,
        locomotorByEpoch: Map<Long, Double> = emptyMap(),
        workoutRanges: List<LongRange> = emptyList(),
        minStationarySec: Int = 120
    ): Double? {
        val exclude: (OneHzSample) -> Boolean = { s ->
            val inWorkout = workoutRanges.any { s.epochSec in it }
            !isStationaryWakingSecond(s, quietMotionG, locomotorByEpoch[s.epochSec], inWorkout)
        }
        val stationary = samples.filterNot(exclude)
        if (stationary.size < minStationarySec) return null

        val hrBase = (daytimeRestHrBpm ?: (personalRhrBpm + 9.0)).coerceIn(45.0, 105.0)
        val medHr = median(stationary.map { it.hrBpm.toDouble() })
        val hrScore = (0.75 + (medHr - hrBase) / 9.0).coerceIn(0.0, 3.0)

        val beatStream = BeatQualityFilter.extract(
            samples = samples,
            mode = ExtractionMode.DAYTIME,
            quietMotionOverrideG = quietMotionG.toDouble(),
            excludeEpoch = exclude
        )
        val cleanRmssd = if (beatStream.artifactFraction <= 0.40) {
            val timed = beatStream.cleanBeats.map { TimedBeat(timeMs = it.timeMs, rrMs = it.rrMs, rawIndex = it.rawIndex) }
            computeStrictDaytimeRmssd(timed)
        } else null

        val hrvBase = (daytimeRestRmssdMs ?: personalHrvMs?.let { it * 0.72 })?.takeIf { it in 10.0..180.0 }
        val hrvScore = if (cleanRmssd != null && cleanRmssd > 4.0 && hrvBase != null) {
            (0.75 + ln(hrvBase / cleanRmssd) * 1.65).coerceIn(0.0, 3.0)
        } else null

        val blended = if (hrvScore != null) {
            val baseBlend = 0.45 * hrScore + 0.55 * hrvScore
            val dominant = maxOf(hrScore, hrvScore)
            0.80 * baseBlend + 0.20 * dominant
        } else {
            hrScore
        }
        return ((blended.coerceIn(0.0, 3.0)) * 100.0).roundToInt() / 100.0
    }

    /**
     * Compute a full waking-day clock-aligned 15-min stress series (up to 36h, no 24h pile-up).
     * Workout, walking/running, and off-wrist buckets become empty slots ("") in `bucketsCsv` so
     * chart timestamps remain exact after workouts and never inflate the daily average.
     */
    fun computeDaytimeStressSeries(
        wakingSamples: List<OneHzSample>,
        anchorEpochSec: Long,
        nocturnalRhrBpm: Double,
        nocturnalHrvMs: Double?,
        priorDaytimeRestHrs: List<Double> = emptyList(),
        priorDaytimeRestRmssds: List<Double> = emptyList(),
        quietMotionG: Float = 0.065f,
        locomotorByEpoch: Map<Long, Double> = emptyMap(),
        workoutRanges: List<LongRange> = emptyList(),
        minStationarySec: Int = 120
    ): DaytimeStressSeries {
        if (wakingSamples.size < minStationarySec) {
            return DaytimeStressSeries("", null, "Нет данных", null, null)
        }
        val anchor = if (anchorEpochSec > 0L) anchorEpochSec else wakingSamples.first().epochSec
        val grouped = wakingSamples
            .filter { it.epochSec >= anchor }
            .groupBy { ((it.epochSec - anchor) / 900L).toInt() }
            .filterKeys { it in 0..143 } // up to 36h waking cycle

        if (grouped.isEmpty()) {
            return DaytimeStressSeries("", null, "Нет данных", null, null)
        }

        val exclude: (OneHzSample) -> Boolean = { s ->
            val inWorkout = workoutRanges.any { s.epochSec in it }
            !isStationaryWakingSecond(s, quietMotionG, locomotorByEpoch[s.epochSec], inWorkout)
        }

        // Pass 1: retain UNFILTERED chunks for qualifying slots so BeatQualityFilter sees rejected seconds!
        val qualifyingSlots = HashMap<Int, List<OneHzSample>>(grouped.size)
        val quietSlotHrs = ArrayList<Double>()
        val quietSlotRmssds = ArrayList<Double>()

        for ((slot, chunk) in grouped) {
            val st = chunk.filterNot(exclude)
            if (st.size >= minStationarySec) {
                qualifyingSlots[slot] = chunk
                quietSlotHrs.add(median(st.map { it.hrBpm.toDouble() }))
                val stream = BeatQualityFilter.extract(
                    samples = chunk,
                    mode = ExtractionMode.DAYTIME,
                    quietMotionOverrideG = quietMotionG.toDouble(),
                    excludeEpoch = exclude
                )
                if (stream.artifactFraction <= 0.40) {
                    val beats = stream.cleanBeats.map { TimedBeat(timeMs = it.timeMs, rrMs = it.rrMs, rawIndex = it.rawIndex) }
                    computeStrictDaytimeRmssd(beats)?.takeIf { it in 6.0..200.0 }?.let { quietSlotRmssds.add(it) }
                }
            }
        }

        val measuredRestHr = if (quietSlotHrs.size >= 3) {
            (SpO2NightAnalyzer.percentile(quietSlotHrs, 0.20) * 10.0).roundToInt() / 10.0
        } else null
        val measuredRestRmssd = if (quietSlotRmssds.size >= 3) {
            (SpO2NightAnalyzer.percentile(quietSlotRmssds, 0.70) * 10.0).roundToInt() / 10.0
        } else null

        // Strictly causal baseline: NEVER mix today's own waking buckets into today's scoring baseline!
        // Uses prior restored days when >= 3 exist; otherwise pure orthostatic transform from causal 28d nocturnal baseline.
        val cleanPriorHrs = priorDaytimeRestHrs.filter { it in 45.0..105.0 }
        val cleanPriorRmssds = priorDaytimeRestRmssds.filter { it in 10.0..180.0 }
        val fallbackHr = (nocturnalRhrBpm + 9.0).coerceIn(45.0, 105.0)
        val fallbackHrv = nocturnalHrvMs?.let { it * 0.72 }?.takeIf { it in 10.0..180.0 }

        val effectiveRestHr = if (cleanPriorHrs.size >= 3) median(cleanPriorHrs) else fallbackHr
        val effectiveRestHrv = if (cleanPriorRmssds.size >= 3) median(cleanPriorRmssds) else fallbackHrv

        // Pass 2: score each qualifying slot using the unfiltered chunk + exclude predicate.
        val scoredBySlot = HashMap<Int, Double>(qualifyingSlots.size)
        for ((slot, chunk) in qualifyingSlots) {
            val score = computeDaytimeWindowStress(
                samples = chunk,
                personalRhrBpm = nocturnalRhrBpm,
                personalHrvMs = nocturnalHrvMs,
                daytimeRestHrBpm = effectiveRestHr,
                daytimeRestRmssdMs = effectiveRestHrv,
                quietMotionG = quietMotionG,
                locomotorByEpoch = locomotorByEpoch,
                workoutRanges = workoutRanges,
                minStationarySec = minStationarySec
            )
            if (score != null) scoredBySlot[slot] = score
        }

        if (scoredBySlot.isEmpty()) {
            return DaytimeStressSeries("", null, "Нет данных", measuredRestHr, measuredRestRmssd)
        }

        val maxScoredSlot = scoredBySlot.keys.max()
        val csv = if (scoredBySlot.size >= 2) {
            (0..maxScoredSlot).joinToString(",") { slot ->
                scoredBySlot[slot]?.let { String.format(Locale.US, "%.2f", it) }.orEmpty()
            }
        } else ""

        val mean = ((scoredBySlot.values.average() * 10.0).roundToInt() / 10.0).coerceIn(0.0, 3.0)
        val level = when {
            mean < 1.0 -> "Низкий"
            mean < 2.0 -> "Умеренный"
            else -> "Высокий"
        }
        return DaytimeStressSeries(
            bucketsCsv = csv,
            dayMeanScore = mean,
            dayLevelRu = level,
            measuredRestHrBpm = measuredRestHr,
            measuredRestRmssdMs = measuredRestRmssd
        )
    }

    private fun computeStrictDaytimeRmssd(beats: List<TimedBeat>): Double? {
        if (beats.size < 12) return null
        var sumSq = 0.0
        var count = 0
        for (i in 1 until beats.size) {
            val prev = beats[i - 1]
            val cur = beats[i]
            val dt = cur.timeMs - prev.timeMs
            val maxDt = minOf(2400L, (prev.rrMs * 1.45).toLong().coerceAtLeast(1500L))
            val isAdjacent = (cur.rawIndex == 0 && prev.rawIndex == 0) || (cur.rawIndex == prev.rawIndex + 1)
            val diff = cur.rrMs - prev.rrMs
            if (isAdjacent && dt in 300L..maxDt && abs(diff) <= 250.0) {
                sumSq += diff * diff
                count++
            }
        }
        return if (count >= 25) sqrt(sumSq / count) else null
    }

    /** Median Baevsky SI across stationary 3-minute sub-windows mapped to 0.0..3.0 (daytime resting range 25..550). */
    private fun computeSubWindowBaevsky3(beats: List<TimedBeat>): Double? {
        if (beats.size < 25) return null
        val t0 = beats.first().timeMs
        val subWindows = beats.groupBy { ((it.timeMs - t0) / 180_000L).toInt() }
        val sis = subWindows.values.mapNotNull { chunk ->
            if (chunk.size < 25) null else computeBaevskyStress(chunk).baevskySi
        }
        val medSi = if (sis.isNotEmpty()) median(sis) else computeBaevskyStress(beats).baevskySi ?: return null
        val lo = ln(25.0)
        val hi = ln(550.0)
        return (3.0 * (ln(medSi.coerceAtLeast(25.0)) - lo) / (hi - lo)).coerceIn(0.0, 3.0)
    }

    /**
     * Spectral RSA respiratory rate estimation (breaths/min) using 4 Hz linear resampling,
     * least-squares linear detrending, Hann windowing, and Goertzel power spectrum over
     * 0.15..0.45 Hz (9..27 rpm) with parabolic peak interpolation and SNR gating.
     */
    fun estimateRespiratoryRate(beats: List<TimedBeat>): Double? {
        if (beats.size < 80) return null

        // Split on recording gaps > 4s so interpolation never bridges dropouts
        val segments = ArrayList<List<TimedBeat>>()
        var segStart = 0
        for (i in 1 until beats.size) {
            if (beats[i].timeMs - beats[i - 1].timeMs > 4000L) {
                if (i - segStart >= 80) segments.add(beats.subList(segStart, i))
                segStart = i
            }
        }
        if (beats.size - segStart >= 80) segments.add(beats.subList(segStart, beats.size))
        if (segments.isEmpty()) return null

        val fs = 4.0
        val stepMs = 250L
        val winMs = 180_000L
        val strideMs = 120_000L
        val fMin = 0.15
        val fStep = 0.0025
        val nBins = 121 // 0.15 .. 0.45 Hz inclusive
        val goertzelCoeff = DoubleArray(nBins) { k ->
            val freq = fMin + k * fStep
            2.0 * cos(2.0 * PI * freq / fs)
        }
        val powers = DoubleArray(nBins)
        val sortedPowers = ArrayList<Double>(nBins)
        val acceptedRpm = ArrayList<Double>()

        for (seg in segments) {
            val segStartMs = seg.first().timeMs
            val segEndMs = seg.last().timeMs
            if (segEndMs - segStartMs < 120_000L) continue

            var winStart = segStartMs
            var bLo = 0
            while (winStart + 120_000L <= segEndMs) {
                val winEnd = minOf(winStart + winMs, segEndMs)
                while (bLo < seg.size && seg[bLo].timeMs < winStart) bLo++
                var bHi = bLo
                while (bHi < seg.size && seg[bHi].timeMs <= winEnd) bHi++
                val beatCount = bHi - bLo
                val spanMs = if (beatCount >= 2) seg[bHi - 1].timeMs - seg[bLo].timeMs else 0L

                if (beatCount >= 80 && spanMs >= 120_000L) {
                    val t0 = seg[bLo].timeMs
                    val tLast = seg[bHi - 1].timeMs
                    val nGrid = ((tLast - t0) / stepMs).toInt() + 1
                    if (nGrid >= 400) {
                        val sig = DoubleArray(nGrid)
                        var idx = bLo
                        var sumX = 0.0
                        var sumY = 0.0
                        var sumXX = 0.0
                        var sumXY = 0.0
                        for (g in 0 until nGrid) {
                            val tg = t0 + g * stepMs
                            while (idx + 1 < bHi && seg[idx + 1].timeMs < tg) idx++
                            val y = if (idx + 1 < bHi && seg[idx + 1].timeMs > seg[idx].timeMs) {
                                val a = seg[idx]
                                val b = seg[idx + 1]
                                val frac = (tg - a.timeMs).toDouble() / (b.timeMs - a.timeMs).toDouble()
                                a.rrMs + frac * (b.rrMs - a.rrMs)
                            } else {
                                seg[idx].rrMs
                            }
                            sig[g] = y
                            val x = g.toDouble()
                            sumX += x
                            sumY += y
                            sumXX += x * x
                            sumXY += x * y
                        }

                        // Least-squares linear detrend + Hann window
                        val dn = nGrid.toDouble()
                        val denom = dn * sumXX - sumX * sumX
                        val slope = if (abs(denom) > 1e-9) (dn * sumXY - sumX * sumY) / denom else 0.0
                        val intercept = (sumY - slope * sumX) / dn
                        val invNm1 = 2.0 * PI / (nGrid - 1).coerceAtLeast(1)
                        for (g in 0 until nGrid) {
                            val w = 0.5 * (1.0 - cos(invNm1 * g))
                            sig[g] = (sig[g] - (intercept + slope * g)) * w
                        }

                        // Goertzel power evaluation across 0.15..0.45 Hz
                        var bestK = 1
                        var bestP = -1.0
                        sortedPowers.clear()
                        for (k in 0 until nBins) {
                            val c = goertzelCoeff[k]
                            var s1 = 0.0
                            var s2 = 0.0
                            for (g in 0 until nGrid) {
                                val s0 = sig[g] + c * s1 - s2
                                s2 = s1
                                s1 = s0
                            }
                            val p = s1 * s1 + s2 * s2 - c * s1 * s2
                            powers[k] = p
                            sortedPowers.add(p)
                            if (k in 1 until (nBins - 1) && p > bestP) {
                                bestP = p
                                bestK = k
                            }
                        }
                        val noiseMed = median(sortedPowers).coerceAtLeast(1e-9)
                        val snr = bestP / noiseMed
                        if (snr >= 2.2) {
                            val pPrev = powers[bestK - 1]
                            val pCur = powers[bestK]
                            val pNext = powers[bestK + 1]
                            val curv = pPrev - 2.0 * pCur + pNext
                            val delta = if (abs(curv) > 1e-9) {
                                (0.5 * (pPrev - pNext) / curv).coerceIn(-0.5, 0.5)
                            } else 0.0
                            val fPeak = fMin + (bestK + delta) * fStep
                            val rpm = fPeak * 60.0
                            if (rpm in 9.5..26.0) acceptedRpm.add(rpm)
                        }
                    }
                }
                if (winStart + winMs >= segEndMs) break
                winStart += strideMs
            }
        }

        val medRpm = if (acceptedRpm.size >= 2) median(acceptedRpm) else return null
        return (medRpm * 10.0).roundToInt() / 10.0
    }

    fun median(values: List<Double>): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        val m = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[m] else (sorted[m - 1] + sorted[m]) / 2.0
    }

    fun mad(values: List<Double>): Double {
        if (values.size < 2) return 0.0
        val med = median(values)
        return median(values.map { abs(it - med) })
    }

    fun stddev(values: List<Double>): Double? {
        if (values.size < 2) return null
        val avg = values.average()
        val variance = values.sumOf { (it - avg).pow(2) } / (values.size - 1)
        return sqrt(variance)
    }
}
