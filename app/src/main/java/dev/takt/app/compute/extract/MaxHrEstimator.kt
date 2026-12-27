package dev.takt.app.compute.extract

import dev.takt.app.compute.AlgorithmParams
import dev.takt.app.compute.HrvAndStressEngine
import dev.takt.app.compute.OneHzSample
import dev.takt.app.compute.core.MetricSource
import dev.takt.app.compute.strain.SignalConditioner
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt

enum class MaxHrSource {
    AGE_PRIOR,
    MULTI_SESSION_CONFIRMED,
    DUAL_SENSOR_CONFIRMED,
    MANUAL,
    BETA_BLOCKER_MANUAL
}

data class MaxHrPeakEvent(
    val dateIso: String,
    val epochSec: Long,
    val sustained20sBpm: Int,
    val dualSensorConfirmed: Boolean = false,
    val source: MetricSource = MetricSource.WHOOP_1HZ
)

data class MaxHrEstimate(
    val effectiveMaxHrBpm: Int,
    val agePriorBpm: Int,
    val source: MaxHrSource,
    val confirmedDaysCount: Int,
    val lastConfirmedDateIso: String?
)

/**
 * Self-correcting, cadence-lock-resistant Max HR estimator.
 *
 * Eliminates the irreversible upward-only Max HR ratchet by:
 *  1. Operating exclusively on conditioned (Hampel-despiked), unsaturated 20-s sustained windows
 *     with physiological 60-s lead-in (`medianHr60s >= max(125, peak - 35)`).
 *  2. Detecting optical wrist cadence lock across fundamental (1×), 2× harmonic, and 0.5× sub-harmonic
 *     bands, cross-checking against Redmi Watch 6 Lite minute HR when available.
 *  3. Requiring multi-session confirmation (2nd order statistic across distinct calendar days, OR
 *     dual-sensor WHOOP+Redmi agreement within ±8 bpm) before raising auto Max HR above the Tanaka/Gulati prior.
 *  4. Applying gentle exponential decay back toward agePrior after 90 days (half-life 180 d) so stale
 *     or unrepeated peaks naturally self-heal without dropping below agePrior during easy training blocks.
 *  5. Keeping manual and beta-blocker overrides strictly isolated (`100..220 bpm`).
 */
object MaxHrEstimator {

    const val WINDOW_SEC = 20
    const val MAX_WINDOW_SPAN_SEC = 23L
    const val MAX_RETAINED_PEAKS = 24
    const val MAX_PEAK_AGE_DAYS = 180L
    const val DECAY_GRACE_DAYS = 90.0
    const val DECAY_HALF_LIFE_DAYS = 180.0

    fun agePriorBpm(ageYears: Int, isFemale: Boolean): Int {
        val raw = if (isFemale) 206.0 - 0.88 * ageYears else 208.0 - 0.7 * ageYears
        return raw.roundToInt().coerceIn(145, 210)
    }

    /**
     * Extract the highest physiologically valid sustained 20-second HR peak from one day/session.
     * Returns `null` if no sustained high-effort window passes lead-in and cadence-lock checks.
     */
    fun extractCandidatePeak(
        rawSamples: List<OneHzSample>,
        conditioned: List<SignalConditioner.ConditionedSecond>,
        agePriorBpm: Int,
        redmiMinuteHr: Map<Long, Double> = emptyMap(),
        dateIso: String
    ): MaxHrPeakEvent? {
        if (conditioned.size < WINDOW_SEC) return null

        val rawByEpoch = rawSamples.associateBy { it.epochSec }
        val ceiling = minOf(220, agePriorBpm + 28)

        // Pre-index conditioned HR by epoch for fast lead-in and cooldown lookups
        val cleanList = conditioned.filter { !it.isBridged && it.hrBpm in 140.0..ceiling.toDouble() }
        if (cleanList.size < WINDOW_SEC) return null

        val condSorted = conditioned.sortedBy { it.epochSec }
        val condEpochs = LongArray(condSorted.size) { condSorted[it].epochSec }

        fun sliceHrsInRange(loSec: Long, hiSec: Long): List<Double> {
            var lo = condEpochs.binarySearch(loSec).let { if (it < 0) -(it + 1) else it }
            val out = ArrayList<Double>(64)
            while (lo < condSorted.size && condSorted[lo].epochSec <= hiSec) {
                val c = condSorted[lo]
                if (!c.isBridged && c.hrBpm in 40.0..230.0) out.add(c.hrBpm)
                lo++
            }
            return out
        }

        var bestPeak: MaxHrPeakEvent? = null

        var i = 0
        while (i + WINDOW_SEC <= cleanList.size) {
            val first = cleanList[i]
            val last = cleanList[i + WINDOW_SEC - 1]
            if (last.epochSec - first.epochSec > MAX_WINDOW_SPAN_SEC) {
                i++
                continue
            }

            // Ensure no optical saturation inside the 20s window
            var hasSat = false
            var minHr = Double.POSITIVE_INFINITY
            var maxHr = Double.NEGATIVE_INFINITY
            var sumHr = 0.0
            val winHrs = ArrayList<Double>(WINDOW_SEC)
            var cadenceChecked = 0
            var cadenceLocked = 0
            var harmonicNon1xLocked = 0
            var rrChecked = 0
            var rrMismatched = 0

            for (k in i until (i + WINDOW_SEC)) {
                val c = cleanList[k]
                val raw = rawByEpoch[c.epochSec]
                if (raw?.opticalSaturated == true) {
                    hasSat = true
                    break
                }
                val h = c.hrBpm
                winHrs.add(h)
                sumHr += h
                if (h < minHr) minHr = h
                if (h > maxHr) maxHr = h

                val cad = raw?.corroboratedStepCadence?.takeIf { it >= 45 }?.toDouble()
                if (cad != null) {
                    cadenceChecked++
                    if (isCadenceHarmonicLock(h, cad)) {
                        cadenceLocked++
                        if (abs(h - 2.0 * cad) <= 6.0 || abs(h - 0.5 * cad) <= 4.0) {
                            harmonicNon1xLocked++
                        }
                    }
                }
                if (raw != null && raw.rrMs.isNotEmpty()) {
                    val expRr = 60_000.0 / h
                    for (rr in raw.rrMs) {
                        rrChecked++
                        if (abs(rr - expRr) / expRr > 0.18) rrMismatched++
                    }
                }
            }
            if (hasSat) {
                i++
                continue
            }

            val avgHr = sumHr / WINDOW_SEC
            val medHr = HrvAndStressEngine.median(winHrs)
            val candBpm = avgHr.roundToInt()

            // Quick reject if already worse than current best or unstable inside the 20s window
            val curBestBpm = bestPeak?.sustained20sBpm ?: 0
            if (candBpm < 145 || candBpm > ceiling || candBpm < curBestBpm) {
                i++
                continue
            }
            if ((maxHr - minHr) > 12.0 || minHr < medHr - 6.0) {
                i++
                continue
            }

            // Physiological 60-second lead-in check (blocks step-function optical artifacts 95 -> 195 bpm)
            val leadHrs = sliceHrsInRange(first.epochSec - 60L, first.epochSec - 1L)
            if (leadHrs.size < 15) {
                i++
                continue
            }
            val leadMed = HrvAndStressEngine.median(leadHrs)
            if (leadMed < maxOf(125.0, candBpm - 35.0)) {
                i++
                continue
            }

            // Cross-check with Redmi Watch 6 Lite minute HR when available
            val minKeyStart = first.epochSec / 60L
            val minKeyEnd = last.epochSec / 60L
            val redmiHrs = (minKeyStart..minKeyEnd).mapNotNull { redmiMinuteHr[it] }.filter { it in 40.0..230.0 }
            val dualConfirmed: Boolean
            if (redmiHrs.isNotEmpty()) {
                val redmiPeak = redmiHrs.max()
                if (candBpm - redmiPeak > 14.0) {
                    // Redmi shows >14 bpm lower in the exact same minute -> WHOOP optical artifact
                    i++
                    continue
                }
                dualConfirmed = abs(candBpm - redmiPeak) <= 8.0
            } else {
                dualConfirmed = false
            }

            // Cadence-lock guard when not dual-sensor confirmed (handles both brief and multi-minute locks)
            val cadenceLockedFrac = if (cadenceChecked >= 6) cadenceLocked.toDouble() / cadenceChecked else 0.0
            val non1xHarmonicFrac = if (cadenceChecked >= 6) harmonicNon1xLocked.toDouble() / cadenceChecked else 0.0
            if (!dualConfirmed && cadenceLockedFrac >= 0.40) {
                // 2× / 0.5× optical harmonic locks without dual-sensor verification are rejected outright
                if (non1xHarmonicFrac >= 0.40) {
                    i++
                    continue
                }
                // Walk outward to the true start and end boundaries of the contiguous plateau (up to 15 min)
                // so multi-minute cadence locks cannot hide their entry step-jump or exit snap-back.
                val startPos = condEpochs.binarySearch(first.epochSec).let { if (it < 0) -(it + 1) else it }
                    .coerceIn(0, condSorted.lastIndex)
                val endPos = condEpochs.binarySearch(last.epochSec).let { if (it < 0) -(it + 1) else it }
                    .coerceIn(0, condSorted.lastIndex)

                var pStartIdx = startPos
                while (pStartIdx > 0) {
                    val prev = condSorted[pStartIdx - 1]
                    val curr = condSorted[pStartIdx]
                    if (curr.epochSec - prev.epochSec > 5L || first.epochSec - prev.epochSec > 900L) break
                    if (abs(prev.hrBpm - medHr) > 8.0) break
                    pStartIdx--
                }
                var pEndIdx = endPos
                while (pEndIdx < condSorted.lastIndex) {
                    val curr = condSorted[pEndIdx]
                    val next = condSorted[pEndIdx + 1]
                    if (next.epochSec - curr.epochSec > 5L || next.epochSec - last.epochSec > 900L) break
                    if (abs(next.hrBpm - medHr) > 8.0) break
                    pEndIdx++
                }

                val plateauStartSec = condSorted[pStartIdx].epochSec
                val plateauEndSec = condSorted[pEndIdx].epochSec
                val plateauStartHr = condSorted[pStartIdx].hrBpm
                val plateauEndHr = condSorted[pEndIdx].hrBpm

                val preEdgeHrs = sliceHrsInRange(plateauStartSec - 20L, plateauStartSec - 2L)
                val postEdgeHrs = sliceHrsInRange(plateauEndSec + 2L, plateauEndSec + 20L)
                val preLead60Hrs = sliceHrsInRange(plateauStartSec - 60L, plateauStartSec - 1L)

                val stepEntryJump = if (preEdgeHrs.size >= 4) {
                    plateauStartHr - HrvAndStressEngine.median(preEdgeHrs)
                } else Double.POSITIVE_INFINITY // no clean pre-plateau physiological ramp
                val stepExitDrop = if (postEdgeHrs.size >= 4) {
                    plateauEndHr - HrvAndStressEngine.median(postEdgeHrs)
                } else 0.0
                val rampTooSharp = preLead60Hrs.size < 15 ||
                    HrvAndStressEngine.median(preLead60Hrs) < maxOf(125.0, candBpm - 20.0)
                val rrBad = rrChecked >= 8 && (rrMismatched.toDouble() / rrChecked) >= 0.25

                if (stepEntryJump >= 10.0 || stepExitDrop >= 10.0 || rampTooSharp || rrBad || rrChecked < 8) {
                    i++
                    continue
                }
            }

            if (candBpm > curBestBpm || (candBpm == curBestBpm && dualConfirmed && bestPeak?.dualSensorConfirmed != true)) {
                bestPeak = MaxHrPeakEvent(
                    dateIso = dateIso,
                    epochSec = first.epochSec,
                    sustained20sBpm = candBpm,
                    dualSensorConfirmed = dualConfirmed,
                    source = MetricSource.WHOOP_1HZ
                )
            }
            i += 5 // stride 5s for O(N) speed
        }

        return bestPeak
    }

    /** Merge a new day's peak into the rolling history (at most 1 highest peak per dateIso, capped to 180d & 24 items). */
    fun mergePeak(
        existing: List<MaxHrPeakEvent>,
        candidate: MaxHrPeakEvent,
        asOfDate: LocalDate
    ): List<MaxHrPeakEvent> {
        val byDate = LinkedHashMap<String, MaxHrPeakEvent>()
        for (p in existing) {
            val d = runCatching { LocalDate.parse(p.dateIso) }.getOrNull() ?: continue
            val age = ChronoUnit.DAYS.between(d, asOfDate)
            if (age !in 0L..MAX_PEAK_AGE_DAYS) continue
            val prev = byDate[p.dateIso]
            if (prev == null || p.sustained20sBpm > prev.sustained20sBpm ||
                (p.sustained20sBpm == prev.sustained20sBpm && p.dualSensorConfirmed && !prev.dualSensorConfirmed)
            ) {
                byDate[p.dateIso] = p
            }
        }
        val candDate = runCatching { LocalDate.parse(candidate.dateIso) }.getOrNull()
        if (candDate != null && ChronoUnit.DAYS.between(candDate, asOfDate) in 0L..MAX_PEAK_AGE_DAYS) {
            val prev = byDate[candidate.dateIso]
            if (prev == null || candidate.sustained20sBpm > prev.sustained20sBpm ||
                (candidate.sustained20sBpm == prev.sustained20sBpm && candidate.dualSensorConfirmed && !prev.dualSensorConfirmed)
            ) {
                byDate[candidate.dateIso] = candidate
            }
        }
        return byDate.values
            .sortedWith(compareByDescending<MaxHrPeakEvent> { it.sustained20sBpm }.thenByDescending { it.dateIso })
            .take(MAX_RETAINED_PEAKS)
    }

    /**
     * Retract a previously stored unconfirmed WHOOP-only peak on [dateIso] once Redmi Watch
     * cross-sensor HR data arrives for that day and disproves the earlier optical spike.
     */
    fun retractUnconfirmedPeakForDate(
        existing: List<MaxHrPeakEvent>,
        dateIso: String
    ): List<MaxHrPeakEvent> = existing.filterNot { it.dateIso == dateIso && !it.dualSensorConfirmed }

    /**
     * Resolve effective Max HR from user profile + rolling peak events.
     *  - Beta blockers -> strictly manual (`100..220`).
     *  - Manual mode (`!maxHrAutoMode`) -> strictly manual (`120..220`).
     *  - Auto mode -> Tanaka/Gulati `agePrior` + confirmed decayed excess (2nd order statistic across distinct days,
     *    or 1 dual-sensor confirmed event). A single unconfirmed spike NEVER raises Max HR.
     */
    fun resolve(
        params: AlgorithmParams,
        recentPeaks: List<MaxHrPeakEvent>,
        asOfDate: LocalDate = LocalDate.now()
    ): MaxHrEstimate {
        val prior = agePriorBpm(params.ageYears, params.isFemale)

        if (params.usesBetaBlockers) {
            return MaxHrEstimate(
                effectiveMaxHrBpm = params.maxHrBpm.coerceIn(100, 220),
                agePriorBpm = prior,
                source = MaxHrSource.BETA_BLOCKER_MANUAL,
                confirmedDaysCount = 0,
                lastConfirmedDateIso = null
            )
        }
        if (!params.maxHrAutoMode) {
            return MaxHrEstimate(
                effectiveMaxHrBpm = params.maxHrBpm.coerceIn(120, 220),
                agePriorBpm = prior,
                source = MaxHrSource.MANUAL,
                confirmedDaysCount = 0,
                lastConfirmedDateIso = null
            )
        }

        // Deduplicate per dateIso and compute age-decayed excess above agePrior
        val perDayBest = LinkedHashMap<String, MaxHrPeakEvent>()
        for (p in recentPeaks) {
            val d = runCatching { LocalDate.parse(p.dateIso) }.getOrNull() ?: continue
            val age = ChronoUnit.DAYS.between(d, asOfDate)
            if (age < 0L || age > MAX_PEAK_AGE_DAYS) continue
            val prev = perDayBest[p.dateIso]
            if (prev == null || p.sustained20sBpm > prev.sustained20sBpm) {
                perDayBest[p.dateIso] = p
            }
        }

        data class ScoredPeak(val event: MaxHrPeakEvent, val decayedExcess: Double)

        val scored = perDayBest.values.mapNotNull { ev ->
            val d = runCatching { LocalDate.parse(ev.dateIso) }.getOrNull() ?: return@mapNotNull null
            val ageDays = ChronoUnit.DAYS.between(d, asOfDate).coerceAtLeast(0L).toDouble()
            val rawExcess = (ev.sustained20sBpm.coerceAtMost(prior + 28) - prior).toDouble()
            if (rawExcess <= 0.0) return@mapNotNull null
            val srcWeight = if (ev.source == MetricSource.WHOOP_EXPORT) 0.80 else 1.0
            val decayDays = (ageDays - DECAY_GRACE_DAYS).coerceAtLeast(0.0)
            val decay = exp(-ln(2.0) * decayDays / DECAY_HALF_LIFE_DAYS)
            val eff = (rawExcess * srcWeight * decay).coerceIn(0.0, 24.0)
            if (eff < 0.5) null else ScoredPeak(ev, eff)
        }.sortedByDescending { it.decayedExcess }

        val dualBest = scored.firstOrNull { it.event.dualSensorConfirmed }
        val multiSecond = if (scored.size >= 2) scored[1] else null

        val (chosenExcess, chosenSource, lastDate) = when {
            dualBest != null && (multiSecond == null || dualBest.decayedExcess >= multiSecond.decayedExcess) ->
                Triple(dualBest.decayedExcess, MaxHrSource.DUAL_SENSOR_CONFIRMED, dualBest.event.dateIso)
            multiSecond != null ->
                Triple(multiSecond.decayedExcess, MaxHrSource.MULTI_SESSION_CONFIRMED, scored.first().event.dateIso)
            else ->
                Triple(0.0, MaxHrSource.AGE_PRIOR, null)
        }

        return MaxHrEstimate(
            effectiveMaxHrBpm = (prior + chosenExcess).roundToInt().coerceIn(145, 220),
            agePriorBpm = prior,
            source = chosenSource,
            confirmedDaysCount = scored.size,
            lastConfirmedDateIso = lastDate
        )
    }

    internal fun isCadenceHarmonicLock(hrBpm: Double, cadenceSpm: Double): Boolean {
        if (cadenceSpm < 45.0) return false
        return abs(hrBpm - cadenceSpm) <= 4.0 ||
            abs(hrBpm - 2.0 * cadenceSpm) <= 6.0 ||
            abs(hrBpm - 0.5 * cadenceSpm) <= 4.0
    }
}
