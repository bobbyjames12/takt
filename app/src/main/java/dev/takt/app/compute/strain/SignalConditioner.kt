package dev.takt.app.compute.strain

import dev.takt.app.compute.HrvAndStressEngine
import dev.takt.app.compute.OneHzSample
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Clean 1Hz physiological signal conditioner applied BEFORE Strain, Workout Fusion, and Peak HR.
 *
 * Responsibilities:
 *  1. Reject optical-saturated / off-wrist samples.
 *  2. Apply a wear-site-tuned two-sided Hampel filter that eliminates transient wrist-flexion PPG
 *     spikes (common on dominant right wrist while typing/mousing/gripping) while preserving genuine
 *     monotonic sprint ramps and intervals.
 *  3. Linearly bridge short optical-saturation dropouts (<= 120s) and brief BLE holes (<= 30s) inside
 *     active waking stretches so running minutes are never silently zeroed out.
 *  4. Compute a 30-second rolling locomotor confidence [0.0 .. 1.0] combining WHOOP Gen5 onboard
 *     activityClass / stepCadence (when present) with wear-site-normalized median IMU energy,
 *     cleanly separating sustained walking/running from dominant-hand desk gestures.
 */
object SignalConditioner {

    private const val MAD_TO_SIGMA = 1.4826
    private const val MAX_SATURATION_BRIDGE_SEC = 120L
    private const val MAX_MISSING_PACKET_BRIDGE_SEC = 30L
    private const val LOCOMOTOR_HALF_WINDOW_SEC = 15L

    data class ConditionedSecond(
        val epochSec: Long,
        val hrBpm: Double,
        val rawMotionG: Double?,
        val normalizedMotionG: Double?,
        val locomotorConfidence: Double,  // 0.0 (stationary) .. 1.0 (locomotion / HR-only fallback)
        val isAsleep: Boolean,
        val isBridged: Boolean
    )

    fun condition(
        samples: List<OneHzSample>,
        profile: WearSiteProfile = WhoopWearSite.RIGHT_WRIST.profile(),
        personalQuietMotionG: Double? = null
    ): List<ConditionedSecond> {
        if (samples.isEmpty()) return emptyList()

        // Sort & deduplicate by epochSec (fast-path check avoids extra copies on already-sorted room reads)
        val sorted = ensureSortedUnique(samples)
        val n = sorted.size

        // Stage 1: Identify clean raw HR samples & track whether an index had optical saturation/motion
        val rawHr = DoubleArray(n) { Double.NaN }
        val isAsleepArr = BooleanArray(n)
        val hasOnWristArtifact = BooleanArray(n)
        for (i in 0 until n) {
            val s = sorted[i]
            val asleep = s.coarseAsleep || s.coarseSleepState == 2
            isAsleepArr[i] = asleep
            val validHr = !s.opticalSaturated && s.hrBpm in 35..230
            if (validHr) {
                rawHr[i] = s.hrBpm.toDouble()
            } else if (s.opticalSaturated || ((s.motionG ?: 0f) >= 0.12f)) {
                hasOnWristArtifact[i] = true
            }
        }

        // Stage 2: Two-sided Hampel filter on clean 1Hz HR (removes transient spikes, keeps monotonic ramps)
        val cleanHr = rawHr.copyOf()
        val halfWin = profile.hampelHalfWindowSec.toLong()
        val winVals = ArrayList<Double>(2 * profile.hampelHalfWindowSec + 4)
        val leftVals = ArrayList<Double>(profile.hampelHalfWindowSec + 2)
        val rightVals = ArrayList<Double>(profile.hampelHalfWindowSec + 2)

        var lo = 0
        var hi = 0
        for (i in 0 until n) {
            val cur = rawHr[i]
            if (!cur.isFinite()) continue
            val t = sorted[i].epochSec
            while (lo < i && sorted[lo].epochSec < t - halfWin) lo++
            if (hi < i) hi = i
            while (hi + 1 < n && sorted[hi + 1].epochSec <= t + halfWin) hi++

            winVals.clear()
            leftVals.clear()
            rightVals.clear()
            for (j in lo..hi) {
                val v = rawHr[j]
                if (!v.isFinite()) continue
                winVals.add(v)
                if (j < i) leftVals.add(v) else if (j > i) rightVals.add(v)
            }
            if (winVals.size < 5) continue

            val med = HrvAndStressEngine.median(winVals)
            val diff = abs(cur - med)
            if (diff < profile.minSpikeDeltaBpm) continue

            val madSigma = HrvAndStressEngine.mad(winVals) * MAD_TO_SIGMA
            val sigma = maxOf(2.5, madSigma)
            if (diff <= profile.hampelSigmaThreshold * sigma) continue

            // Protect genuine monotonic ramps (start/end of hard interval): only replace if BOTH sides agree
            // that `cur` is an excursion in the same direction (spike up or drop down).
            val isTwoSidedExcursion = if (leftVals.size >= 2 && rightVals.size >= 2) {
                val lMed = HrvAndStressEngine.median(leftVals)
                val rMed = HrvAndStressEngine.median(rightVals)
                val aboveBoth = cur > lMed + profile.minSpikeDeltaBpm * 0.7 && cur > rMed + profile.minSpikeDeltaBpm * 0.7
                val belowBoth = cur < lMed - profile.minSpikeDeltaBpm * 0.7 && cur < rMed - profile.minSpikeDeltaBpm * 0.7
                aboveBoth || belowBoth
            } else {
                // Edge of stream: reject extreme impossible jump (> 28 bpm from neighbors)
                diff >= 28.0
            }
            if (isTwoSidedExcursion) {
                cleanHr[i] = med
            }
        }

        // Stage 3: Precompute 30s rolling locomotor confidence per raw index (two-pointer O(N))
        val effectiveFloorG = personalQuietMotionG
            ?.coerceIn(profile.quietMotionBoundsG.first, profile.quietMotionBoundsG.second)
            ?.let { maxOf(it * 1.85, profile.locomotorMotionFloorG * 0.75) }
            ?: profile.locomotorMotionFloorG
        val locoConf = computeLocomotorConfidence(sorted, effectiveFloorG)

        // Stage 4: Emit clean seconds + bridge short awake optical-saturation / BLE holes
        val output = ArrayList<ConditionedSecond>(n + 64)
        var lastCleanIdx = -1
        for (i in 0 until n) {
            val hr = cleanHr[i]
            if (!hr.isFinite()) continue

            if (lastCleanIdx >= 0) {
                val prevT = sorted[lastCleanIdx].epochSec
                val curT = sorted[i].epochSec
                val gapSec = curT - prevT
                if (gapSec >= 2L && !isAsleepArr[lastCleanIdx] && !isAsleepArr[i]) {
                    val intermediateCount = i - lastCleanIdx - 1
                    val anyArtifactInGap = if (intermediateCount > 0) {
                        var artifactCount = 0
                        for (k in (lastCleanIdx + 1) until i) {
                            if (hasOnWristArtifact[k]) artifactCount++
                        }
                        artifactCount >= (intermediateCount + 1) / 2
                    } else false

                    val shouldBridge = when {
                        anyArtifactInGap && gapSec <= MAX_SATURATION_BRIDGE_SEC -> true
                        intermediateCount == 0 && gapSec <= MAX_MISSING_PACKET_BRIDGE_SEC -> true
                        else -> false
                    }
                    if (shouldBridge) {
                        val hrA = localCleanMedian(cleanHr, sorted, lastCleanIdx, lookBack = true)
                        val hrB = localCleanMedian(cleanHr, sorted, i, lookBack = false)
                        val locoA = locoConf[lastCleanIdx]
                        val locoB = locoConf[i]
                        // Prefer preserving real IMU rows inside the gap if present; otherwise synthesize 1Hz points
                        if (intermediateCount > 0) {
                            for (k in (lastCleanIdx + 1) until i) {
                                if (isAsleepArr[k]) continue
                                val tk = sorted[k].epochSec
                                val frac = (tk - prevT).toDouble() / gapSec.toDouble()
                                val mRaw = sorted[k].motionG?.toDouble()
                                output.add(
                                    ConditionedSecond(
                                        epochSec = tk,
                                        hrBpm = hrA + (hrB - hrA) * frac,
                                        rawMotionG = mRaw,
                                        normalizedMotionG = mRaw?.let { it / profile.motionNoiseScale },
                                        locomotorConfidence = locoConf[k],
                                        isAsleep = false,
                                        isBridged = true
                                    )
                                )
                            }
                        } else {
                            var tk = prevT + 1L
                            while (tk < curT) {
                                val frac = (tk - prevT).toDouble() / gapSec.toDouble()
                                output.add(
                                    ConditionedSecond(
                                        epochSec = tk,
                                        hrBpm = hrA + (hrB - hrA) * frac,
                                        rawMotionG = null,
                                        normalizedMotionG = null,
                                        locomotorConfidence = locoA + (locoB - locoA) * frac,
                                        isAsleep = false,
                                        isBridged = true
                                    )
                                )
                                tk++
                            }
                        }
                    }
                }
            }

            val mRaw = sorted[i].motionG?.toDouble()
            output.add(
                ConditionedSecond(
                    epochSec = sorted[i].epochSec,
                    hrBpm = hr,
                    rawMotionG = mRaw,
                    normalizedMotionG = mRaw?.let { it / profile.motionNoiseScale },
                    locomotorConfidence = locoConf[i],
                    isAsleep = isAsleepArr[i],
                    isBridged = false
                )
            )
            lastCleanIdx = i
        }
        return output
    }

    /**
     * Measure personal quiet-waking raw `motionG` (50th percentile of calm awake samples) for the
     * active wear site. Only computed on completed cycles with >= 300 calm waking minutes so partial
     * mornings never drag the floor.
     */
    fun measureQuietMotionG(
        conditioned: List<ConditionedSecond>,
        restingHrBpm: Double,
        maxHrBpm: Double,
        profile: WearSiteProfile,
        isCycleOpen: Boolean
    ): Double? {
        if (isCycleOpen) return null
        val span = (maxHrBpm - restingHrBpm).coerceAtLeast(40.0)
        // Aggregate per minute first so one noisy minute doesn't outweigh others
        val minMotions = LinkedHashMap<Long, MutableList<Double>>()
        for (c in conditioned) {
            if (c.isAsleep) continue
            val m = c.rawMotionG ?: continue
            val hrr = ((c.hrBpm - restingHrBpm) / span).coerceIn(0.0, 1.0)
            if (hrr < 0.35 && m in 0.0..1.5) {
                minMotions.getOrPut(c.epochSec / 60L) { ArrayList() }.add(m)
            }
        }
        if (minMotions.size < 300) return null
        val minuteMedians = minMotions.values.map { HrvAndStressEngine.median(it) }.sorted()
        val p50 = minuteMedians[minuteMedians.size / 2]
        return p50.coerceIn(profile.quietMotionBoundsG.first, profile.quietMotionBoundsG.second)
    }

    /**
     * Compute 30s rolling locomotor confidence [0..1] for every sample.
     * Uses median (50th percentile) rather than max/p90 so isolated right-wrist desk flicks stay ~0,
     * while continuous walking/running stays ~1. Uses Gen5 activityClass/stepCadence when available.
     */
    private fun computeLocomotorConfidence(
        sorted: List<OneHzSample>,
        effectiveFloorG: Double
    ): DoubleArray {
        val n = sorted.size
        val out = DoubleArray(n) { 1.0 }
        val motions = ArrayList<Double>(36)
        val cadences = ArrayList<Int>(36)

        var lo = 0
        var hi = 0
        val loRamp = effectiveFloorG * 0.65
        val hiRamp = effectiveFloorG * 1.55
        val rampSpan = (hiRamp - loRamp).coerceAtLeast(0.02)

        for (i in 0 until n) {
            val t = sorted[i].epochSec
            while (lo < i && sorted[lo].epochSec < t - LOCOMOTOR_HALF_WINDOW_SEC) lo++
            if (hi < i) hi = i
            while (hi + 1 < n && sorted[hi + 1].epochSec <= t + LOCOMOTOR_HALF_WINDOW_SEC) hi++

            motions.clear()
            cadences.clear()
            var actKnownCount = 0
            var actLocomotorCount = 0

            for (j in lo..hi) {
                val sj = sorted[j]
                sj.motionG?.takeIf { it.isFinite() && it >= 0f }?.let { motions.add(it.toDouble()) }
                sj.corroboratedStepCadence?.let { cadences.add(it) }
                sj.activityClass?.let { ac ->
                    actKnownCount++
                    if (ac == 1 || ac == 2) actLocomotorCount++
                }
            }

            // 1. Hardware 50Hz IMU classifier signal (WHOOP Gen5 walk/run + cadence)
            val hwConfidence: Double? = if (actKnownCount >= 5 || cadences.size >= 5) {
                val actFrac = if (actKnownCount >= 5) actLocomotorCount.toDouble() / actKnownCount else 0.0
                val activeCadenceFrac = if (cadences.size >= 5) {
                    cadences.count { it >= 50 }.toDouble() / cadences.size
                } else 0.0
                when {
                    actFrac >= 0.40 || activeCadenceFrac >= 0.45 -> 1.0
                    actFrac >= 0.15 || activeCadenceFrac >= 0.20 ->
                        maxOf((actFrac / 0.40), (activeCadenceFrac / 0.45)).coerceIn(0.0, 1.0)
                    else -> 0.0
                }
            } else null

            // 2. Smooth 30s median motionG signal (works on all historical samples where Gen5 class is null)
            val imuConfidence: Double? = if (motions.isNotEmpty()) {
                motions.sort()
                // 55th percentile resists single-second right-hand mouse flicks while responding promptly to walking
                val p55 = motions[((motions.size - 1) * 0.55).roundToInt()]
                ((p55 - loRamp) / rampSpan).coerceIn(0.0, 1.0)
            } else null

            out[i] = when {
                hwConfidence != null && imuConfidence != null -> {
                    // When onboard 50Hz classifier explicitly says walking/running -> trust it;
                    // when it says unknown/0, blend down so right-wrist hand waving doesn't fool IMU alone.
                    if (hwConfidence >= 0.5) maxOf(hwConfidence, imuConfidence)
                    else (0.35 * hwConfidence + 0.65 * imuConfidence).coerceIn(0.0, 1.0)
                }
                hwConfidence != null -> hwConfidence
                imuConfidence != null -> imuConfidence
                else -> 1.0 // Pure HR-only synthetic series with no IMU metadata
            }
        }
        return out
    }

    private fun localCleanMedian(
        cleanHr: DoubleArray,
        sorted: List<OneHzSample>,
        anchorIdx: Int,
        lookBack: Boolean
    ): Double {
        val anchorT = sorted[anchorIdx].epochSec
        val vals = ArrayList<Double>(6)
        if (lookBack) {
            var j = anchorIdx
            while (j >= 0 && anchorT - sorted[j].epochSec <= 5L && vals.size < 5) {
                val v = cleanHr[j]
                if (v.isFinite()) vals.add(v)
                j--
            }
        } else {
            var j = anchorIdx
            while (j < sorted.size && sorted[j].epochSec - anchorT <= 5L && vals.size < 5) {
                val v = cleanHr[j]
                if (v.isFinite()) vals.add(v)
                j++
            }
        }
        return if (vals.isNotEmpty()) HrvAndStressEngine.median(vals) else cleanHr[anchorIdx]
    }

    private fun ensureSortedUnique(samples: List<OneHzSample>): List<OneHzSample> {
        var alreadyStrictlySorted = true
        for (i in 1 until samples.size) {
            if (samples[i].epochSec <= samples[i - 1].epochSec) {
                alreadyStrictlySorted = false
                break
            }
        }
        if (alreadyStrictlySorted) return samples
        val byEpoch = LinkedHashMap<Long, OneHzSample>(samples.size)
        for (s in samples.sortedBy { it.epochSec }) {
            byEpoch[s.epochSec] = s
        }
        return byEpoch.values.toList()
    }
}
