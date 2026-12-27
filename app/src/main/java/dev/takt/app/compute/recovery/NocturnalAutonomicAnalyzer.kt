package dev.takt.app.compute.recovery

import dev.takt.app.compute.HrvAndStressEngine
import dev.takt.app.compute.OneHzSample
import dev.takt.app.compute.SleepEpoch
import dev.takt.app.compute.SleepStage
import dev.takt.app.compute.core.CoverageMetrics
import dev.takt.app.compute.core.MeasurementQuality
import dev.takt.app.compute.core.QualifiedValue
import dev.takt.app.compute.signal.BeatFlag
import dev.takt.app.compute.signal.BeatQualityFilter
import dev.takt.app.compute.signal.BeatStream
import dev.takt.app.compute.signal.ClassifiedBeat
import dev.takt.app.compute.strain.WearSiteProfile
import dev.takt.app.compute.strain.WhoopWearSite
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * Stage-free nocturnal autonomic extractor (zero dependency on HSMM Deep/REM labels!).
 *
 * Architectural guarantees:
 *  1. Breaks the circular dependency `HSMM Deep -> Nocturnal HRV` by identifying `quietSleep` purely
 *     from raw 1 Hz wear-site motion, optical saturation, valid HR, and coarse sleep state.
 *  2. Uses ONE invariant smooth night-progress weighting function `w(p)` across all nights (zero
 *     abrupt switching between 4 incompatible weight formulas when Deep epochs cross 15 vs 16).
 *  3. Enforces strict 5-minute window coverage (>= 240 s quiet sleep, >= 60% valid adjacent RR pairs,
 *     <= 15% artifact rate), emitting explicit [QualifiedValue] (`HIGH`, `MEDIUM`, `LOW`, `INSUFFICIENT`).
 *  4. Computes nocturnal RHR as weighted P30 of quiet-sleep 5-minute window medians (resistant to REM
 *     HR surges, early postprandial elevation, and isolated artifact dips).
 */
object NocturnalAutonomicAnalyzer {

    data class NocturnalHrDip(
        val dipPct: Double,           // ((earlyQuietHr - nadirQuietHr) / earlyQuietHr) * 100
        val nadirProgress0To1: Double // 0.0 = quiet sleep onset, 1.0 = quiet sleep end
    )

    data class NocturnalAutonomicSummary(
        val hrvRmssdMs: QualifiedValue<Double>,
        val rhrBpm: QualifiedValue<Double>,
        val sdnnIndexMs: QualifiedValue<Double>,
        val respiratoryRateBpm: QualifiedValue<Double>,
        val skinTempC: QualifiedValue<Double>,
        val hrDip: NocturnalHrDip?,
        /** Signal-only 30-second quiet-sleep bucket indices relative to `sortedSamples.first().epochSec`. */
        val quietAsleepEpochBuckets: Set<Int>
    )

    /**
     * Smooth night-progress weight `w(p)` in `(0.25..1.0]`:
     *  - Softly downweights the first ~25–35% of the night (evening meal / workout / alcohol carryover).
     *  - Anchors cleanly on the settled second half (`p in 0.45..0.90`).
     *  - Mildly tapers pre-wake cortisol rise (`p > 0.92`).
     */
    internal fun progressWeight(progress0To1: Double): Double {
        val p = progress0To1.coerceIn(0.0, 1.0)
        val settle = 1.0 / (1.0 + exp(-(p - 0.35) / 0.10))
        val preWake = 1.0 / (1.0 + exp(-(p - 0.92) / 0.04))
        return 0.25 + 0.75 * settle * (1.0 - 0.25 * preWake)
    }

    /**
     * Extract all nocturnal autonomic metrics purely from 1 Hz samples + [BeatStream] + [WearSiteProfile].
     */
    fun analyze(
        sortedSamples: List<OneHzSample>,
        beatStream: BeatStream,
        wearProfile: WearSiteProfile = WhoopWearSite.RIGHT_WRIST.profile()
    ): NocturnalAutonomicSummary {
        if (sortedSamples.size < 300) {
            val ins = QualifiedValue.insufficient<Double>("Слишком короткая запись (<5 мин)")
            return NocturnalAutonomicSummary(ins, ins, ins, ins, ins, null, emptySet())
        }

        val t0 = sortedSamples.first().epochSec
        val tEnd = sortedSamples.last().epochSec
        val totalSpanSec = (tEnd - t0 + 1L).toInt().coerceAtLeast(1)
        val motionThr = wearProfile.sleepMotionActiveThresholdG

        // 1. Build 30-second signal-only quiet-sleep mask (no HSMM!)
        // WhoopDecoders.CoarseSleepState ordinals: 0=WAKE, 1=STILL, 2=SLEEP, 3=UP.
        // Detect whether real firmware sleep labels are present so legacy HR-only synthetic streams
        // (where every sample defaults to coarseSleepState=0) still fall back cleanly to motion gating.
        val hasFirmwareLabels = sortedSamples.any {
            it.coarseSleepState == 2 || it.coarseSleepState == 3 || it.coarseAsleep
        }
        val epochBuckets = sortedSamples.groupBy { ((it.epochSec - t0) / 30L).toInt() }
        val quietBuckets = HashSet<Int>()
        val quietBucketMedHr = HashMap<Int, Double>()

        for ((bucket, chunk) in epochBuckets) {
            if (chunk.size < 12) continue
            val validHr = chunk.filter { !it.opticalSaturated && it.hrBpm in 28..165 }
            if (validHr.size.toDouble() / chunk.size < 0.70) continue

            val motionRows = chunk.mapNotNull { it.motionG?.toDouble() }
            val activeFrac = if (motionRows.isNotEmpty()) {
                motionRows.count { it > motionThr }.toDouble() / motionRows.size
            } else 0.0
            if (activeFrac > 0.10) continue

            val explicitUpFrac = chunk.count { it.coarseSleepState == 3 }.toDouble() / chunk.size
            if (explicitUpFrac > 0.50) continue
            if (hasFirmwareLabels) {
                val explicitAwakeFrac = chunk.count {
                    !it.coarseAsleep && (it.coarseSleepState == 0 || it.coarseSleepState == 3)
                }.toDouble() / chunk.size
                if (explicitAwakeFrac > 0.50) continue
            }

            quietBuckets.add(bucket)
            quietBucketMedHr[bucket] = HrvAndStressEngine.median(validHr.map { it.hrBpm.toDouble() })
        }

        if (quietBuckets.isEmpty()) {
            val ins = QualifiedValue.insufficient<Double>("Нет тихих интервалов сна", CoverageMetrics(0, totalSpanSec))
            return NocturnalAutonomicSummary(ins, ins, ins, ins, ins, null, emptySet())
        }

        // Effective quiet sleep boundaries: first & last consolidated 5-min run (>= 7 of 10 quiet 30s epochs)
        val sortedQuiet = quietBuckets.sorted()
        val maxBucket = sortedQuiet.last()
        var effStartBucket = sortedQuiet.first()
        var effEndBucket = maxBucket
        for (b in sortedQuiet) {
            val countIn5m = (b until (b + 10)).count { it in quietBuckets }
            if (countIn5m >= 7) {
                effStartBucket = b
                break
            }
        }
        for (b in sortedQuiet.reversed()) {
            val countIn5m = ((b - 9)..b).count { it in quietBuckets }
            if (countIn5m >= 7) {
                effEndBucket = b
                break
            }
        }
        val effStartSec = t0 + effStartBucket * 30L
        val effEndSec = t0 + (effEndBucket + 1) * 30L
        val effSpanSec = (effEndSec - effStartSec).toInt().coerceAtLeast(300)
        val total5mWindows = maxOf(1, (effSpanSec + 299) / 300)

        // 2. Partition quiet-sleep samples & beats into strict 5-minute windows
        val samplesByWin = HashMap<Int, MutableList<OneHzSample>>()
        for (s in sortedSamples) {
            if (s.epochSec < effStartSec || s.epochSec >= effEndSec) continue
            val b = ((s.epochSec - t0) / 30L).toInt()
            if (b !in quietBuckets) continue
            val wIdx = ((s.epochSec - effStartSec) / 300L).toInt()
            samplesByWin.getOrPut(wIdx) { ArrayList(300) }.add(s)
        }

        val allBeatsByWin = HashMap<Int, MutableList<ClassifiedBeat>>()
        for (beat in beatStream.beats) {
            val sec = beat.timeMs / 1000L
            if (sec < effStartSec || sec >= effEndSec) continue
            val b = ((sec - t0) / 30L).toInt()
            if (b !in quietBuckets) continue
            val wIdx = ((sec - effStartSec) / 300L).toInt()
            allBeatsByWin.getOrPut(wIdx) { ArrayList(320) }.add(beat)
        }

        val hrvWindowPairs = ArrayList<Pair<Double, Double>>() // (lnRmssd, weight)
        val rhrWindowPairs = ArrayList<Pair<Double, Double>>() // (medHr, weight)
        val sdnnValues = ArrayList<Double>()
        var hrvValidSec = 0
        var rhrValidSec = 0

        for (wIdx in 0 until total5mWindows) {
            val wSamples = samplesByWin[wIdx] ?: continue
            val validHrSamples = wSamples.filter { !it.opticalSaturated && it.hrBpm in 28..165 }
            if (validHrSamples.size < 240) continue // require >= 80% (240s) clean quiet sleep in the 5-min window

            val winMedHr = HrvAndStressEngine.median(validHrSamples.map { it.hrBpm.toDouble() })
            val progress = ((wIdx + 0.5) / total5mWindows.toDouble()).coerceIn(0.0, 1.0)
            val w = progressWeight(progress)

            rhrWindowPairs.add(winMedHr to w)
            rhrValidSec += validHrSamples.size

            val wBeats = allBeatsByWin[wIdx] ?: continue
            val cleanW = wBeats.filter { it.flag == BeatFlag.CLEAN }
            val expectedBeats = (300.0 * (winMedHr / 60.0)).roundToInt().coerceAtLeast(100)
            val minPairs = maxOf(80, (expectedBeats * 0.60).roundToInt())
            val winArtifactFrac = if (wBeats.isNotEmpty()) {
                (wBeats.size - cleanW.size).toDouble() / wBeats.size
            } else 1.0
            if (winArtifactFrac > 0.15) continue

            val (winRmssd, validPairs) = BeatQualityFilter.computeContiguousRmssd(wBeats, minPairs = minPairs)
            if (winRmssd != null && winRmssd in 4.0..350.0 && validPairs >= minPairs) {
                hrvWindowPairs.add(ln(winRmssd) to w)
                hrvValidSec += validHrSamples.size
                HrvAndStressEngine.stddev(cleanW.map { it.rrMs })?.let { sdnnValues.add(it) }
            }
        }

        // 3. Aggregate HRV with explicit MeasurementQuality (never falls back to 4 noisy pairs!)
        val hrvQuality = when {
            hrvWindowPairs.size >= 12 -> MeasurementQuality.HIGH       // >= 60 min clean 5-min windows
            hrvWindowPairs.size >= 6 -> MeasurementQuality.MEDIUM      // 30..55 min
            hrvWindowPairs.size >= 3 -> MeasurementQuality.LOW         // 15..25 min (scoring attenuated, excluded from baseline)
            else -> MeasurementQuality.INSUFFICIENT
        }
        val hrvCov = CoverageMetrics(
            validSeconds = hrvValidSec,
            totalSeconds = effSpanSec,
            validWindows = hrvWindowPairs.size,
            totalWindows = total5mWindows,
            artifactFraction = beatStream.artifactFraction
        )
        val hrvQualified = if (hrvQuality != MeasurementQuality.INSUFFICIENT) {
            val lnMed = weightedPercentile(hrvWindowPairs, 0.50)
            val ms = (exp(lnMed) * 10.0).roundToInt() / 10.0
            QualifiedValue(ms, hrvQuality, hrvCov)
        } else {
            QualifiedValue.insufficient("Недостаточно чистых 5-мин окон HRV (${hrvWindowPairs.size}/3)", hrvCov)
        }

        // 4. Aggregate RHR as weighted P30 of quiet-sleep 5-minute window medians
        val rhrQuality = when {
            rhrWindowPairs.size >= 12 -> MeasurementQuality.HIGH
            rhrWindowPairs.size >= 6 -> MeasurementQuality.MEDIUM
            rhrWindowPairs.size >= 3 -> MeasurementQuality.LOW
            else -> MeasurementQuality.INSUFFICIENT
        }
        val rhrCov = CoverageMetrics(
            validSeconds = rhrValidSec,
            totalSeconds = effSpanSec,
            validWindows = rhrWindowPairs.size,
            totalWindows = total5mWindows
        )
        val rhrQualified = if (rhrQuality != MeasurementQuality.INSUFFICIENT) {
            val p30 = (weightedPercentile(rhrWindowPairs, 0.30) * 10.0).roundToInt() / 10.0
            QualifiedValue(p30, rhrQuality, rhrCov)
        } else {
            QualifiedValue.insufficient("Недостаточно чистых 5-мин окон ЧСС (${rhrWindowPairs.size}/3)", rhrCov)
        }

        // 5. SDNN index
        val sdnnQualified = if (sdnnValues.size >= 3) {
            QualifiedValue((sdnnValues.average() * 10.0).roundToInt() / 10.0, hrvQuality, hrvCov)
        } else {
            QualifiedValue.insufficient("Недостаточно окон для SDNN", hrvCov)
        }

        // 6. Respiratory rate via spectral RSA over quiet-sleep clean beats
        val quietTimedBeats = beatStream.cleanBeats.mapNotNull { b ->
            val sec = b.timeMs / 1000L
            if (sec in effStartSec until effEndSec && ((sec - t0) / 30L).toInt() in quietBuckets) {
                HrvAndStressEngine.TimedBeat(b.timeMs, b.rrMs, b.rawIndex)
            } else null
        }
        val respRpm = HrvAndStressEngine.estimateRespiratoryRate(quietTimedBeats)
        val respQualified = if (respRpm != null) {
            QualifiedValue(respRpm, if (hrvWindowPairs.size >= 6) MeasurementQuality.HIGH else MeasurementQuality.MEDIUM, hrvCov)
        } else {
            QualifiedValue.insufficient("Нет уверенного RSA-пика дыхания", hrvCov)
        }

        // 7. Settled nocturnal core skin temperature (drop first 30 min warm-up, quiet sleep only)
        val tempStartSec = effStartSec + 1800L
        val coreTemps = sortedSamples.mapNotNull { s ->
            if (s.epochSec >= tempStartSec && s.epochSec < effEndSec &&
                ((s.epochSec - t0) / 30L).toInt() in quietBuckets
            ) {
                s.skinTempC?.takeIf { it in 30f..41f }?.toDouble()
            } else null
        }
        val tempCov = CoverageMetrics(coreTemps.size, effSpanSec)
        val tempQualified = if (coreTemps.size >= 180) {
            QualifiedValue((HrvAndStressEngine.median(coreTemps) * 100.0).roundToInt() / 100.0, MeasurementQuality.HIGH, tempCov)
        } else if (coreTemps.size >= 30) {
            QualifiedValue((HrvAndStressEngine.median(coreTemps) * 100.0).roundToInt() / 100.0, MeasurementQuality.MEDIUM, tempCov)
        } else {
            QualifiedValue.insufficient("Мало замеров температуры кожи", tempCov)
        }

        // 8. Stage-free Nocturnal HR Dip over 15-min quiet-sleep chunks (>= 90 min = 6 chunks)
        val hrDip = computeQuietNocturnalHrDip(quietBucketMedHr, effStartBucket, effEndBucket)

        return NocturnalAutonomicSummary(
            hrvRmssdMs = hrvQualified,
            rhrBpm = rhrQualified,
            sdnnIndexMs = sdnnQualified,
            respiratoryRateBpm = respQualified,
            skinTempC = tempQualified,
            hrDip = hrDip,
            quietAsleepEpochBuckets = quietBuckets
        )
    }

    /** Stage-free nocturnal HR Dip % across 15-minute (30-epoch) quiet-sleep chunks. */
    fun computeQuietNocturnalHrDip(
        quietBucketMedHr: Map<Int, Double>,
        startBucket: Int,
        endBucket: Int
    ): NocturnalHrDip? {
        val ordered = quietBucketMedHr.entries
            .filter { it.key in startBucket..endBucket && it.value in 28.0..155.0 }
            .sortedBy { it.key }
        if (ordered.size < 180) return null // >= 90 min quiet sleep

        val chunkSize = 30
        val chunks = ArrayList<Pair<Double, Double>>()
        var i = 0
        while (i < ordered.size) {
            val end = minOf(ordered.size, i + chunkSize)
            if (end - i >= 12) {
                val hrs = ordered.subList(i, end).map { it.value }
                val progress = ((i + end) * 0.5) / ordered.size.toDouble()
                chunks.add(progress.coerceIn(0.0, 1.0) to HrvAndStressEngine.median(hrs))
            }
            i += chunkSize
        }
        if (chunks.size < 4) return null

        val earlyCount = maxOf(2, minOf(4, chunks.size / 3))
        val earlyHr = HrvAndStressEngine.median(chunks.take(earlyCount).map { it.second })
        if (earlyHr <= 30.0) return null

        val nadir = chunks.minByOrNull { it.second } ?: return null
        val dipPct = (((earlyHr - nadir.second) / earlyHr) * 100.0).coerceIn(-10.0, 40.0)
        return NocturnalHrDip(
            dipPct = (dipPct * 10.0).roundToInt() / 10.0,
            nadirProgress0To1 = (nadir.first * 100.0).roundToInt() / 100.0
        )
    }

    /**
     * Backwards-compatible morning-anchored RMSSD over already-cleaned beats + epoch timing.
     * Uses the exact same invariant smooth progress weighting `w(p)` (NO HSMM Deep dependency!).
     */
    fun computeAnchoredNocturnalRmssd(
        decodedEpochs: List<SleepEpoch>,
        allBeats: List<HrvAndStressEngine.TimedBeat>,
        sleepStartEpochSec: Long
    ): Double? {
        if (allBeats.size < 40) return null
        val t0 = if (decodedEpochs.isNotEmpty()) decodedEpochs.first().epochStartSec else (allBeats.first().timeMs / 1000L)
        val tEnd = if (decodedEpochs.isNotEmpty()) decodedEpochs.last().epochStartSec + 30L else (allBeats.last().timeMs / 1000L)
        val spanSec = (tEnd - t0).coerceAtLeast(300L)
        val totalWins = maxOf(1, ((spanSec + 299L) / 300L).toInt())

        // Filter out explicitly awake / high-motion epochs when epoch metadata is provided (ignores DEEP/REM labels!)
        val quietEpochSet = if (decodedEpochs.isNotEmpty()) {
            decodedEpochs.filter { it.stage != SleepStage.AWAKE && it.motionG < 0.08 }
                .map { ((it.epochStartSec - sleepStartEpochSec) / 30L).toInt() }
                .toHashSet()
        } else null

        val beatsByWin = HashMap<Int, MutableList<ClassifiedBeat>>()
        for (b in allBeats) {
            val sec = b.timeMs / 1000L
            if (quietEpochSet != null && ((sec - sleepStartEpochSec) / 30L).toInt() !in quietEpochSet) continue
            val wIdx = ((sec - t0) / 300L).toInt().coerceIn(0, totalWins - 1)
            beatsByWin.getOrPut(wIdx) { ArrayList(300) }.add(ClassifiedBeat(b.timeMs, b.rrMs, b.rawIndex, BeatFlag.CLEAN))
        }

        val pairs = ArrayList<Pair<Double, Double>>()
        for ((wIdx, wBeats) in beatsByWin) {
            if (wBeats.size < 40) continue
            val medRr = HrvAndStressEngine.median(wBeats.map { it.rrMs }).coerceIn(350.0, 2000.0)
            val expectedPairs = (300_000.0 / medRr).roundToInt()
            val minPairs = maxOf(80, (expectedPairs * 0.60).roundToInt())
            val (rmssd, count) = BeatQualityFilter.computeContiguousRmssd(wBeats, minPairs = minPairs)
            if (rmssd != null && rmssd in 4.0..350.0 && count >= minPairs) {
                val p = ((wIdx + 0.5) / totalWins.toDouble()).coerceIn(0.0, 1.0)
                pairs.add(ln(rmssd) to progressWeight(p))
            }
        }
        if (pairs.size < 3) return null
        val res = exp(weightedPercentile(pairs, 0.50))
        return (res * 10.0).roundToInt() / 10.0
    }

    /** Backwards-compatible wrapper over SleepEpoch list (uses non-awake epochs only, no Deep/REM dependence). */
    fun computeNocturnalHrDip(decodedEpochs: List<SleepEpoch>): NocturnalHrDip? {
        val asleep = decodedEpochs.filter { it.stage != SleepStage.AWAKE && it.avgHr in 32.0..150.0 }
        if (asleep.size < 180) return null
        val t0 = asleep.first().epochStartSec
        val map = asleep.associate { ((it.epochStartSec - t0) / 30L).toInt() to it.avgHr }
        return computeQuietNocturnalHrDip(map, map.keys.min(), map.keys.max())
    }

    /** Weighted quantile (`q` in 0..1) over `(value, weight)` pairs. */
    internal fun weightedPercentile(items: List<Pair<Double, Double>>, q: Double): Double {
        if (items.isEmpty()) return 0.0
        if (items.size == 1) return items[0].first
        val sorted = items.sortedBy { it.first }
        val totalW = sorted.sumOf { it.second.coerceAtLeast(0.0) }
        if (totalW <= 0.0) return sorted[sorted.size / 2].first
        val target = q.coerceIn(0.0, 1.0) * totalW
        var cum = 0.0
        for ((v, w) in sorted) {
            cum += w.coerceAtLeast(0.0)
            if (cum >= target) return v
        }
        return sorted.last().first
    }
}
