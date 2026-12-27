package dev.takt.app.compute.signal

import dev.takt.app.compute.OneHzSample
import dev.takt.app.compute.strain.WearSiteProfile
import dev.takt.app.compute.strain.WhoopWearSite
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.sqrt

enum class ExtractionMode { NOCTURNAL, DAYTIME, WORKOUT }

enum class BeatFlag { CLEAN, ARTIFACT_ECTOPIC, ARTIFACT_LONG, ARTIFACT_SHORT, ARTIFACT_OUTLIER }

data class ClassifiedBeat(
    val timeMs: Long,
    val rrMs: Double,
    val rawIndex: Int,
    val flag: BeatFlag
)

data class BeatStream(
    val beats: List<ClassifiedBeat>,
    val totalRawBeats: Int,
    val rejectedSensorBeats: Int,
    val rejectedArtifactBeats: Int
) {
    val cleanBeats: List<ClassifiedBeat> by lazy { beats.filter { it.flag == BeatFlag.CLEAN } }

    val artifactFraction: Double
        get() = if (totalRawBeats > 0) {
            ((rejectedSensorBeats + rejectedArtifactBeats).toDouble() / totalRawBeats).coerceIn(0.0, 1.0)
        } else 1.0
}

/**
 * Single source of truth for NN beat extraction & adaptive artifact classification across
 * Nocturnal HRV, Sleep Staging, Daytime Stress, and Smart Alarm.
 *
 * Implements Lipponen & Tarvainen (2019) adaptive `dRR` / `mRR` thresholding with:
 *  - Unfiltered 1 Hz sensor gating (rejected seconds ALWAYS increment `rawIndex` so RMSSD
 *    can NEVER bridge across a dropped 1-second motion/saturation spike).
 *  - Sub-60 bpm bradycardia-safe continuous clock (legitimate empty-RR seconds at 35–59 bpm
 *    preserve adjacency up to `max(2400 ms, 1.85 * lastValidRrMs)`).
 *  - Optical doubling/halving guard (`±32%` vs `60_000 / hrBpm`) that eliminates missed/split PPG
 *    beats while preserving physiological RSA (up to ±28% swing in healthy/athletic adults).
 */
object BeatQualityFilter {

    fun extract(
        samples: List<OneHzSample>,
        wearProfile: WearSiteProfile = WhoopWearSite.RIGHT_WRIST.profile(),
        mode: ExtractionMode = ExtractionMode.NOCTURNAL,
        quietMotionOverrideG: Double? = null,
        excludeEpoch: (OneHzSample) -> Boolean = { false }
    ): BeatStream {
        if (samples.isEmpty()) return BeatStream(emptyList(), 0, 0, 0)

        val hrMin = when (mode) {
            ExtractionMode.NOCTURNAL -> 28
            ExtractionMode.DAYTIME -> 38
            ExtractionMode.WORKOUT -> 40
        }
        val hrMax = when (mode) {
            ExtractionMode.NOCTURNAL -> 165
            ExtractionMode.DAYTIME -> 210
            ExtractionMode.WORKOUT -> 230
        }
        val rrMin = if (mode == ExtractionMode.NOCTURNAL) 340 else 280
        val rrMax = if (mode == ExtractionMode.DAYTIME) 1850 else 2200
        val motionCeiling = quietMotionOverrideG ?: when (mode) {
            ExtractionMode.NOCTURNAL -> wearProfile.sleepMotionActiveThresholdG * 1.15
            ExtractionMode.DAYTIME -> wearProfile.locomotorMotionFloorG * 0.65
            ExtractionMode.WORKOUT -> Double.POSITIVE_INFINITY
        }
        val hrCrossTol = if (mode == ExtractionMode.DAYTIME) 0.28 else 0.32

        val raw = ArrayList<ClassifiedBeat>(samples.size)
        var prevEpochSec: Long? = null
        var cursorEndMs = 0L
        var lastValidRrMs = 900.0
        var rawIdx = 0
        var totalRawBeats = 0
        var rejectedSensorBeats = 0

        for (s in samples) {
            val beatSlots = s.rrMs.size
            val sensorRejected = excludeEpoch(s) ||
                s.opticalSaturated ||
                s.hrBpm !in hrMin..hrMax ||
                (s.motionG != null && s.motionG.toDouble() > motionCeiling) ||
                (mode == ExtractionMode.DAYTIME && (s.activityClass == 1 || s.activityClass == 2 || (s.corroboratedStepCadence ?: 0) >= 40))

            if (sensorRejected) {
                totalRawBeats += beatSlots
                rejectedSensorBeats += beatSlots
                // Always advance rawIndex on a rejected second so adjacent beats cannot bridge across it
                rawIdx += maxOf(1, beatSlots)
                prevEpochSec = null
                continue
            }

            val sampleMs = s.epochSec * 1000L
            // Sub-60 bpm bradycardia guard: legitimate empty-RR seconds do NOT break adjacency
            // unless elapsed silence exceeds 1.85× the last beat interval (missed beat).
            if (s.rrMs.isEmpty()) {
                val maxSilenceMs = maxOf(2400L, (lastValidRrMs * 1.85).toLong())
                if (prevEpochSec != null && (sampleMs - cursorEndMs) > maxSilenceMs) {
                    rawIdx++
                    prevEpochSec = null
                }
                continue
            }

            val maxGapSec = if (lastValidRrMs >= 1150.0) 3L else 2L
            val driftTolMs = maxOf(1500L, (lastValidRrMs * 1.65).toLong())
            val startMs = if (prevEpochSec != null &&
                (s.epochSec - prevEpochSec) in 0L..maxGapSec &&
                abs(cursorEndMs - sampleMs) <= driftTolMs
            ) {
                cursorEndMs
            } else {
                if (prevEpochSec != null) rawIdx++ // real time discontinuity breaks adjacency
                sampleMs
            }

            val expRr = 60_000.0 / s.hrBpm.toDouble()
            var tMs = startMs
            var anyValid = false
            for (rr in s.rrMs) {
                totalRawBeats++
                val r = rr.toDouble()
                val plausible = rr in rrMin..rrMax && abs(r - expRr) / expRr <= hrCrossTol
                if (plausible) {
                    raw.add(ClassifiedBeat(timeMs = tMs, rrMs = r, rawIndex = rawIdx++, flag = BeatFlag.CLEAN))
                    tMs += rr.toLong()
                    lastValidRrMs = r
                    anyValid = true
                } else {
                    rejectedSensorBeats++
                    rawIdx++
                    tMs += rr.coerceIn(rrMin, rrMax).toLong()
                }
            }
            if (anyValid) {
                prevEpochSec = s.epochSec
                cursorEndMs = tMs
            }
        }

        if (raw.size < 5) {
            return BeatStream(
                beats = raw,
                totalRawBeats = totalRawBeats,
                rejectedSensorBeats = rejectedSensorBeats,
                rejectedArtifactBeats = 0
            )
        }

        // Partition into contiguous rawIndex segments and apply Lipponen & Tarvainen (2019).
        // In DAYTIME mode, discard micro-fragments (< 8 contiguous beats) between wrist movements
        // so uncleaned motion-edge beats never leak into RMSSD as BeatFlag.CLEAN.
        val flags = Array(raw.size) { BeatFlag.CLEAN }
        var segStart = 0
        while (segStart < raw.size) {
            var segEnd = segStart
            while (segEnd + 1 < raw.size && raw[segEnd + 1].rawIndex == raw[segEnd].rawIndex + 1) {
                segEnd++
            }
            val segLen = segEnd - segStart + 1
            if (mode == ExtractionMode.DAYTIME && segLen < 8) {
                for (k in segStart..segEnd) flags[k] = BeatFlag.ARTIFACT_OUTLIER
            } else {
                classifySegment(raw, segStart, segEnd, flags)
            }
            segStart = segEnd + 1
        }

        var rejectedArtifacts = 0
        val classified = ArrayList<ClassifiedBeat>(raw.size)
        for (i in raw.indices) {
            val f = flags[i]
            if (f != BeatFlag.CLEAN) rejectedArtifacts++
            classified.add(if (f == BeatFlag.CLEAN) raw[i] else raw[i].copy(flag = f))
        }
        return BeatStream(
            beats = classified,
            totalRawBeats = totalRawBeats,
            rejectedSensorBeats = rejectedSensorBeats,
            rejectedArtifactBeats = rejectedArtifacts
        )
    }

    /**
     * Lipponen & Tarvainen (2019) adaptive dRR / mRR classifier on one contiguous beat segment.
     * Distinguishes smooth high-amplitude physiological RSA (where successive dRR have the same sign)
     * from ectopic beats (abrupt sign-flip in dRR), missed/long beats, and extra/short beats.
     */
    private fun classifySegment(
        raw: List<ClassifiedBeat>,
        segStart: Int,
        segEnd: Int,
        flags: Array<BeatFlag>
    ) {
        val n = segEnd - segStart + 1
        if (n < 5) return

        val rr = DoubleArray(n) { raw[segStart + it].rrMs }
        val dRr = DoubleArray(n)
        for (i in 1 until n) dRr[i] = rr[i] - rr[i - 1]
        dRr[0] = dRr[1]

        val med11 = DoubleArray(n)
        val mRr = DoubleArray(n)
        val scratch11 = ArrayList<Double>(11)
        for (i in 0 until n) {
            val lo = maxOf(0, i - 5)
            val hi = minOf(n - 1, i + 5)
            scratch11.clear()
            for (j in lo..hi) scratch11.add(rr[j])
            val m = medianList(scratch11)
            med11[i] = m
            val diff = rr[i] - m
            // Symmetrize -50% vs +100% deviations per Lipponen & Tarvainen (2019)
            mRr[i] = if (diff < 0.0) 2.0 * diff else diff
        }

        // Compute adaptive quartile deviations in sliding 91-beat windows (strided every 15 beats for speed)
        val th1 = DoubleArray(n)
        val th2 = DoubleArray(n)
        val absD = DoubleArray(n) { abs(dRr[it]) }
        val absM = DoubleArray(n) { abs(mRr[it]) }
        val winScratchD = ArrayList<Double>(91)
        val winScratchM = ArrayList<Double>(91)
        val step = 15
        var anchor = 0
        while (anchor < n) {
            val center = minOf(n - 1, anchor + step / 2)
            val lo = maxOf(0, center - 45)
            val hi = minOf(n - 1, center + 45)
            winScratchD.clear()
            winScratchM.clear()
            for (j in lo..hi) {
                winScratchD.add(absD[j])
                winScratchM.add(absM[j])
            }
            val qd1 = quartileDeviation(winScratchD)
            val qd2 = quartileDeviation(winScratchM)
            val t1 = (5.2 * qd1).coerceIn(50.0, 350.0)
            val t2 = (5.2 * qd2).coerceIn(60.0, 350.0)
            val fillEnd = minOf(n - 1, anchor + step - 1)
            for (k in anchor..fillEnd) {
                th1[k] = t1
                th2[k] = t2
            }
            anchor += step
        }

        val dRrs = DoubleArray(n) { dRr[it] / th1[it] }
        val mRrs = DoubleArray(n) { mRr[it] / th2[it] }

        var i = 0
        while (i < n) {
            val s11 = dRrs[i]
            val mNorm = mRrs[i]
            val prevD = if (i > 0) dRrs[i - 1] else 0.0
            val nextD = if (i + 1 < n) dRrs[i + 1] else 0.0

            // 1. Ectopic beat (PVC/PAC): sharp opposite-sign dRR pair (S1 subspace)
            val s12 = if (s11 > 0.0) minOf(prevD, nextD) else maxOf(prevD, nextD)
            val isEctopic = (s11 > 1.0 && s12 < -0.13 * s11 - 0.17) ||
                (s11 < -1.0 && s12 > -0.13 * s11 + 0.17)

            // 2. Missed / Long beat: RR ~ 2x local median
            val isLong = abs(s11) > 1.0 && mNorm > 1.0 &&
                abs(rr[i] * 0.5 - med11[i]) < 2.0 * th2[i]

            // 3. Extra / Short beat: RR[i] + RR[i+1] ~ local median
            val isShort = i + 1 < n && abs(s11) > 1.0 && mNorm < -1.0 &&
                abs((rr[i] + rr[i + 1]) - med11[i]) < 2.0 * th2[i]

            // 4. Extreme standalone outlier
            val isExtreme = abs(mNorm) > 2.2 || abs(s11) > 2.5

            when {
                isShort -> {
                    flags[segStart + i] = BeatFlag.ARTIFACT_SHORT
                    flags[segStart + i + 1] = BeatFlag.ARTIFACT_SHORT
                    i += 2
                }
                isLong -> {
                    flags[segStart + i] = BeatFlag.ARTIFACT_LONG
                    i++
                }
                isEctopic -> {
                    flags[segStart + i] = BeatFlag.ARTIFACT_ECTOPIC
                    i++
                }
                isExtreme -> {
                    flags[segStart + i] = BeatFlag.ARTIFACT_OUTLIER
                    i++
                }
                else -> i++
            }
        }
    }

    /**
     * Strictly contiguous RMSSD (ms) + valid pair count.
     * Checks `dt` against `prev.rrMs` (NOT `cur.rrMs`) so clean transitions from long to short beats
     * are preserved while deleted artifacts or dropouts NEVER form a pair.
     */
    fun computeContiguousRmssd(
        beats: List<ClassifiedBeat>,
        maxAbsDiffMs: Double = Double.POSITIVE_INFINITY,
        minPairs: Int = 4
    ): Pair<Double?, Int> {
        if (beats.size < minPairs + 1) return null to 0
        var sumSq = 0.0
        var count = 0
        for (i in 1 until beats.size) {
            val prev = beats[i - 1]
            val cur = beats[i]
            if (prev.flag != BeatFlag.CLEAN || cur.flag != BeatFlag.CLEAN) continue
            val isAdjacent = (cur.rawIndex == 0 && prev.rawIndex == 0) || (cur.rawIndex == prev.rawIndex + 1)
            if (!isAdjacent) continue
            val dt = cur.timeMs - prev.timeMs
            val maxDt = minOf(2500L, (prev.rrMs * 1.45).toLong().coerceAtLeast(1500L))
            if (dt !in 250L..maxDt) continue
            val diff = cur.rrMs - prev.rrMs
            if (abs(diff) > maxAbsDiffMs) continue
            sumSq += diff * diff
            count++
        }
        return if (count >= minPairs) sqrt(sumSq / count) to count else null to count
    }

    private fun quartileDeviation(values: List<Double>): Double {
        if (values.size < 4) return 25.0
        val s = values.sorted()
        val q25 = interpPercentile(s, 0.25)
        val q75 = interpPercentile(s, 0.75)
        return ((q75 - q25) * 0.5).coerceAtLeast(1.0)
    }

    private fun medianList(values: List<Double>): Double {
        if (values.isEmpty()) return 0.0
        val s = values.sorted()
        val m = s.size / 2
        return if (s.size % 2 == 1) s[m] else (s[m - 1] + s[m]) * 0.5
    }

    private fun interpPercentile(sorted: List<Double>, q: Double): Double {
        if (sorted.isEmpty()) return 0.0
        if (sorted.size == 1) return sorted[0]
        val pos = q.coerceIn(0.0, 1.0) * (sorted.size - 1)
        val lo = floor(pos).toInt()
        val hi = ceil(pos).toInt()
        return sorted[lo] + (sorted[hi] - sorted[lo]) * (pos - lo)
    }
}
