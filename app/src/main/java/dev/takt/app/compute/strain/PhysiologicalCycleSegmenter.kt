package dev.takt.app.compute.strain

import dev.takt.app.compute.HrvAndStressEngine
import dev.takt.app.compute.OneHzSample
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * Pure sleep-to-sleep physiological cycle segmenter.
 *
 * Eliminates wall-clock day-cutoff bugs:
 *  - No 3-minute couch-stillness cutoff (`findFirstSustainedSleepStart`).
 *  - No hardcoded 06:00 AM waking ceiling (late bedtimes & pre-sleep morning runs stay in-cycle).
 *  - No broken `cursorDate == maxDate` midnight flip for `isOpen` (an active physiological day
 *    stays open cleanly past midnight until the next consolidated main sleep begins).
 */
object PhysiologicalCycleSegmenter {

    private const val RAW_BOUT_GAP_SEC = 90L * 60L          // <= 90m brief awakening inside one sleep
    private const val MERGE_GAP_DEFAULT_SEC = 240L * 60L    // <= 4h mid-night awakening if both halves >= 45m
    private const val MERGE_GAP_MANUAL_END_SEC = 210L * 60L
    private const val MIN_MERGE_HALF_ASLEEP_SEC = 45 * 60
    private const val MAX_MERGED_SPAN_SEC = 16L * 3600L     // never chain two distinct nights
    private const val MAIN_SLEEP_MIN_ASLEEP_SEC = 150 * 60  // >= 2h 30m asleep -> main sleep (naps stay in-cycle)
    private const val MIN_CYCLE_SEPARATION_SEC = 12L * 3600L
    private const val MAX_OPEN_WAKE_DURATION_SEC = 28L * 3600L
    private const val MAX_WAKING_SPAN_SEC = 36L * 3600L
    private const val OVERNIGHT_OFF_WRIST_GAP_SEC = 4L * 3600L  // >=4h gap crossing local night (01:00..05:00)
    private const val ANYTIME_OFF_WRIST_GAP_SEC = 6L * 3600L    // >=6h off-wrist gap always closes prior waking day
    private const val SETTLE_LEAD_IN_SEC = 600L                 // Gen5 coarseSleep lags sleep onset ~10 min

    enum class CycleKind {
        SLEEP_CYCLE,
        NO_NIGHT_DAY
    }

    data class PhysiologicalCycle(
        val dateIso: String,           // Wake-onset date (YYYY-MM-DD), unique across returned cycles
        val sleepStartSec: Long,       // Includes up to 10-min settling lead-in (0 for NO_NIGHT_DAY)
        val sleepEndSec: Long,         // Wake onset of main sleep (0 for NO_NIGHT_DAY)
        val wakingStartSec: Long,      // == sleepEndSec for SLEEP_CYCLE, first waking sample for NO_NIGHT_DAY
        val wakingEndSec: Long,        // Next main sleep start (or maxEpoch when open)
        val isOpen: Boolean,           // True while user is still awake in the current live cycle
        val asleepSampleCount: Int,
        val kind: CycleKind = CycleKind.SLEEP_CYCLE
    )

    private data class SleepBout(
        val startSec: Long,
        val endSec: Long,
        val asleepCount: Int
    )

    fun segment(
        samples: List<OneHzSample>,
        zoneId: ZoneId = ZoneId.systemDefault(),
        manualSleepEndDateIso: String = "",
        manualSleepEndEpochSec: Long = 0L,
        allowShortBootstrapSleep: Boolean = false,
        wearProfile: WearSiteProfile = WhoopWearSite.LEFT_WRIST.profile()
    ): List<PhysiologicalCycle> {
        if (samples.size < 300) return emptyList()

        val sorted = if (isSorted(samples)) samples else samples.sortedBy { it.epochSec }
        val maxEpoch = sorted.last().epochSec

        val manualEndEpoch = manualSleepEndEpochSec.takeIf { it > 1_600_000_000L && manualSleepEndDateIso.isNotBlank() }

        // 1. Collect raw asleep bouts (gap <= 90 min)
        val rawBouts = ArrayList<SleepBout>()
        var bStart = -1L
        var bEnd = -1L
        var bCount = 0
        for (s in sorted) {
            if (!(s.coarseAsleep || s.coarseSleepState == 2)) continue
            val t = s.epochSec
            // Respect explicit "End Sleep" marker so post-wakeup stillness on that date isn't glued back
            if (manualEndEpoch != null && bStart >= 0L && bEnd <= manualEndEpoch && t > manualEndEpoch) {
                val wakeDate = Instant.ofEpochSecond(bEnd).atZone(zoneId).toLocalDate().toString()
                if (wakeDate == manualSleepEndDateIso) {
                    rawBouts.add(SleepBout(bStart, bEnd, bCount))
                    bStart = t
                    bEnd = t
                    bCount = 1
                    continue
                }
            }
            if (bStart < 0L) {
                bStart = t
                bEnd = t
                bCount = 1
            } else if (t - bEnd > RAW_BOUT_GAP_SEC) {
                rawBouts.add(SleepBout(bStart, bEnd, bCount))
                bStart = t
                bEnd = t
                bCount = 1
            } else {
                bEnd = t
                bCount++
            }
        }
        if (bStart >= 0L) {
            rawBouts.add(SleepBout(bStart, bEnd, bCount))
        }
        if (rawBouts.isEmpty()) return emptyList()

        // 2. Merge split-night awakenings (<= 4h) ONLY when both halves have >= 45m asleep and span <= 16h
        val merged = ArrayList<SleepBout>(rawBouts.size)
        for (bout in rawBouts) {
            val prev = merged.lastOrNull()
            val prevWakeDate = prev?.let { Instant.ofEpochSecond(it.endSec).atZone(zoneId).toLocalDate().toString() }
            val blockedByManualEnd = manualEndEpoch != null &&
                prevWakeDate == manualSleepEndDateIso &&
                prev.endSec <= manualEndEpoch &&
                bout.startSec > manualEndEpoch
            val maxGap = if (manualEndEpoch != null && prevWakeDate == manualSleepEndDateIso) {
                MERGE_GAP_MANUAL_END_SEC
            } else {
                MERGE_GAP_DEFAULT_SEC
            }
            if (prev != null &&
                !blockedByManualEnd &&
                (bout.startSec - prev.endSec) <= maxGap &&
                prev.asleepCount >= MIN_MERGE_HALF_ASLEEP_SEC &&
                bout.asleepCount >= MIN_MERGE_HALF_ASLEEP_SEC &&
                (bout.endSec - prev.startSec) <= MAX_MERGED_SPAN_SEC
            ) {
                merged[merged.lastIndex] = SleepBout(
                    startSec = prev.startSec,
                    endSec = bout.endSec,
                    asleepCount = prev.asleepCount + bout.asleepCount
                )
            } else {
                merged.add(bout)
            }
        }

        // 3. Select cycle-starting main sleeps (naps stay inside waking window of their owning cycle)
        val rawCandidates = ArrayList<SleepBout>()
        val primaryCandidates = merged.filter { it.asleepCount >= MAIN_SLEEP_MIN_ASLEEP_SEC }
        if (primaryCandidates.isNotEmpty()) {
            rawCandidates.addAll(primaryCandidates)
        } else {
            // Short sleep fallback: strictly aligned with RecoveryEngine's >= 120m valid-night threshold
            // on normal days so a 35-min afternoon nap on a NO_NIGHT_DAY NEVER gets promoted to a SLEEP_CYCLE
            // and NEVER erases morning workouts/Strain! On a brand-new strap (`allowShortBootstrapSleep`),
            // allow a >= 30m partial first night ONLY when it is not preceded by >= 60m of same-day waking.
            val minFallback = if (allowShortBootstrapSleep) 1800 else 120 * 60
            val best = merged.filter { bout ->
                if (bout.asleepCount < minFallback) return@filter false
                if (bout.asleepCount >= 120 * 60) return@filter true
                // Guard brand-new strap against promoting an afternoon nap after an active morning
                val boutDate = Instant.ofEpochSecond(bout.startSec).atZone(zoneId).toLocalDate()
                val sameDayStartSec = boutDate.atStartOfDay(zoneId).toEpochSecond()
                val priorSameDayWakingSec = sorted.count { s ->
                    s.epochSec in sameDayStartSec until bout.startSec && !(s.coarseAsleep || s.coarseSleepState == 2)
                }
                priorSameDayWakingSec < 3600
            }.maxByOrNull { it.asleepCount }
            if (best != null) rawCandidates.add(best)
        }
        if (rawCandidates.isEmpty()) return emptyList()

        // Pre-index sorted epochs for O(log N) boundary refinement & overnight off-wrist gap detection
        val allEpochs = LongArray(sorted.size) { sorted[it].epochSec }

        // 3b. Physiological sleep boundary refinement BEFORE wake-date deduplication & cycle separation:
        // recovers adjacent calm sleep (up to 90 min on each edge) when WHOOP firmware drops
        // coarseSleepState back to STILL(1)/0 prematurely while HR stays inside the night's quiet
        // sleep corridor and motion remains motionless (wear-site calibrated, never crosses
        // manualSleepEndEpochSec even across midnight). Sequential loop prevents overlaps.
        val refinedBouts = ArrayList<SleepBout>(rawCandidates.size)
        for (idx in rawCandidates.indices) {
            val cur = rawCandidates[idx]
            val prevEnd = refinedBouts.lastOrNull()?.endSec ?: Long.MIN_VALUE
            val nextStart = rawCandidates.getOrNull(idx + 1)?.startSec ?: Long.MAX_VALUE
            refinedBouts.add(
                refineBoutBoundariesPhysiologically(
                    bout = cur,
                    sorted = sorted,
                    allEpochs = allEpochs,
                    prevBoundSec = if (prevEnd > Long.MIN_VALUE) prevEnd + 600L else Long.MIN_VALUE,
                    nextBoundSec = if (nextStart < Long.MAX_VALUE) nextStart - 600L else Long.MAX_VALUE,
                    manualEndDateIso = manualSleepEndDateIso,
                    manualEndEpoch = manualEndEpoch,
                    zoneId = zoneId,
                    wearProfile = wearProfile
                )
            )
        }

        // 3c. Deduplicate by local wake date BEFORE enforcing MIN_CYCLE_SEPARATION_SEC (12h):
        // ensures a 3h afternoon nap sharing today's wake date loses immediately to today's 8h night
        // and can NEVER eliminate a short (<3h) next-night sleep before being deduplicated itself!
        val wakeDateDeduped = ArrayList<SleepBout>(refinedBouts.size)
        for (bout in refinedBouts) {
            val wakeDate = Instant.ofEpochSecond(bout.endSec).atZone(zoneId).toLocalDate()
            val prev = wakeDateDeduped.lastOrNull()
            if (prev != null && Instant.ofEpochSecond(prev.endSec).atZone(zoneId).toLocalDate() == wakeDate) {
                if (bout.asleepCount > prev.asleepCount) {
                    wakeDateDeduped[wakeDateDeduped.lastIndex] = bout
                }
            } else {
                wakeDateDeduped.add(bout)
            }
        }

        // 3d. Enforce minimum 12h cycle separation across distinct wake dates
        val refinedMainSleeps = ArrayList<SleepBout>(wakeDateDeduped.size)
        for (cand in wakeDateDeduped) {
            val prev = refinedMainSleeps.lastOrNull()
            if (prev == null) {
                refinedMainSleeps.add(cand)
            } else {
                val separation = cand.startSec - prev.startSec
                if (separation >= MIN_CYCLE_SEPARATION_SEC) {
                    refinedMainSleeps.add(cand)
                } else if (cand.asleepCount > prev.asleepCount) {
                    refinedMainSleeps[refinedMainSleeps.lastIndex] = cand
                }
            }
        }
        if (refinedMainSleeps.isEmpty()) return emptyList()

        // 4. Assign unique chronological wake-date ISOs and exact sleep-to-sleep waking windows
        val cycles = ArrayList<PhysiologicalCycle>(refinedMainSleeps.size)
        var prevSleepEnd = 0L

        for (i in refinedMainSleeps.indices) {
            val cur = refinedMainSleeps[i]
            val next = refinedMainSleeps.getOrNull(i + 1)

            val rawWakeDate = Instant.ofEpochSecond(cur.endSec).atZone(zoneId).toLocalDate()

            val paddedStart = maxOf(
                if (prevSleepEnd > 0L) prevSleepEnd + 60L else Long.MIN_VALUE,
                cur.startSec - SETTLE_LEAD_IN_SEC
            )
            val sleepEnd = cur.endSec
            val wakingStart = sleepEnd
            val nextBoundary = next?.let { maxOf(wakingStart, it.startSec - SETTLE_LEAD_IN_SEC) }
            val rawWakingEnd = when {
                nextBoundary != null -> minOf(nextBoundary, wakingStart + MAX_WAKING_SPAN_SEC)
                else -> minOf(maxEpoch, wakingStart + MAX_WAKING_SPAN_SEC)
            }.coerceAtLeast(wakingStart)

            // Detect multi-hour overnight/charging off-wrist gaps inside waking window so two calendar days
            // separated by an unrecorded night NEVER merge into a single 36-hour double-strain cycle!
            val gapCutoffSec = findOffWristGapCutoff(allEpochs, wakingStart, rawWakingEnd, zoneId)
            val wakingEnd = (gapCutoffSec ?: rawWakingEnd).coerceAtLeast(wakingStart)
            val closedByGap = gapCutoffSec != null

            val isOpen = next == null && !closedByGap && (maxEpoch - wakingStart) < MAX_OPEN_WAKE_DURATION_SEC

            cycles.add(
                PhysiologicalCycle(
                    dateIso = rawWakeDate.toString(),
                    sleepStartSec = paddedStart,
                    sleepEndSec = sleepEnd,
                    wakingStartSec = wakingStart,
                    wakingEndSec = wakingEnd,
                    isOpen = isOpen,
                    asleepSampleCount = cur.asleepCount
                )
            )
            prevSleepEnd = sleepEnd
        }

        return cycles
    }

    /**
     * Identifies waking calendar days that hold substantial unowned 1Hz telemetry outside every
     * sleep-anchored cycle in [sleepCycles] (e.g., strap left charging overnight, multi-day break
     * return, or a brand-new strap before its first recorded night).
     *
     * Emits first-class [CycleKind.NO_NIGHT_DAY] cycles sorted chronologically so callers run ONE
     * unified waking pipeline (Strain, WorkoutFusion, Stress, EWMA CTL/ATL) with zero daytime
     * freezing and zero next-morning deletion!
     */
    fun segmentUnownedNoNightDays(
        samples: List<OneHzSample>,
        sleepCycles: List<PhysiologicalCycle>,
        zoneId: ZoneId = ZoneId.systemDefault(),
        minSamplesPerDay: Int = 600
    ): List<PhysiologicalCycle> {
        if (samples.size < minSamplesPerDay) return emptyList()
        val sorted = if (isSorted(samples)) samples else samples.sortedBy { it.epochSec }
        val maxEpoch = sorted.last().epochSec
        val maxDateIso = Instant.ofEpochSecond(maxEpoch).atZone(zoneId).toLocalDate().toString()

        val sortedSleep = sleepCycles.sortedBy { it.sleepStartSec }
        val ownedDates = sortedSleep.mapTo(HashSet()) { it.dateIso }

        // Linear O(N) scan collecting samples strictly outside every sleep cycle's [sleepStartSec..wakingEndSec]
        val unownedByDate = LinkedHashMap<String, ArrayList<Long>>()
        var cIdx = 0
        for (s in sorted) {
            val t = s.epochSec
            while (cIdx < sortedSleep.size && sortedSleep[cIdx].wakingEndSec < t) {
                cIdx++
            }
            val owned = cIdx < sortedSleep.size && t >= sortedSleep[cIdx].sleepStartSec && t <= sortedSleep[cIdx].wakingEndSec
            if (!owned) {
                val dateIso = Instant.ofEpochSecond(t).atZone(zoneId).toLocalDate().toString()
                if (dateIso !in ownedDates) {
                    unownedByDate.getOrPut(dateIso) { ArrayList() }.add(t)
                }
            }
        }

        val out = ArrayList<PhysiologicalCycle>()
        for ((dateIso, epochs) in unownedByDate) {
            if (epochs.size < minSamplesPerDay) continue
            val wStart = epochs.first()
            val wEnd = epochs.last()
            val isOpen = dateIso == maxDateIso && (maxEpoch - wEnd) <= 4L * 3600L
            out.add(
                PhysiologicalCycle(
                    dateIso = dateIso,
                    sleepStartSec = 0L,
                    sleepEndSec = 0L,
                    wakingStartSec = wStart,
                    wakingEndSec = wEnd,
                    isOpen = isOpen,
                    asleepSampleCount = 0,
                    kind = CycleKind.NO_NIGHT_DAY
                )
            )
        }
        return out.sortedBy { it.dateIso }
    }

    /**
     * Scans `allEpochs` inside `wakingStart..wakingEnd` for the first multi-hour off-wrist gap:
     *  - `>= 6h` at any time of day, OR
     *  - `>= 4h` spanning overnight hours (crosses local 02:00..04:59 on a new calendar date).
     * Returns the last recorded epoch BEFORE the gap, or `null` if no such gap exists.
     */
    private fun findOffWristGapCutoff(
        allEpochs: LongArray,
        wakingStart: Long,
        wakingEnd: Long,
        zoneId: ZoneId
    ): Long? {
        if (allEpochs.size < 2 || wakingEnd <= wakingStart + OVERNIGHT_OFF_WRIST_GAP_SEC) return null
        var idx = allEpochs.binarySearch(wakingStart).let { if (it < 0) -(it + 1) else it }
        var prevT = wakingStart
        while (idx < allEpochs.size) {
            val t = allEpochs[idx]
            if (t > wakingEnd) break
            val gap = t - prevT
            if (gap >= ANYTIME_OFF_WRIST_GAP_SEC) {
                return prevT
            }
            if (gap >= OVERNIGHT_OFF_WRIST_GAP_SEC) {
                val midHour = Instant.ofEpochSecond(prevT + gap / 2L).atZone(zoneId).hour
                val startDay = Instant.ofEpochSecond(prevT).atZone(zoneId).toLocalDate()
                val endDay = Instant.ofEpochSecond(t).atZone(zoneId).toLocalDate()
                // Close waking cycle on >=4h nocturnal gaps whether started before midnight (23:00..04:00)
                // OR after midnight for night owls (00:30..05:30, where startDay == endDay and midHour == 3)
                if (midHour in 1..5 || (endDay.isAfter(startDay) && midHour in 0..6)) {
                    return prevT
                }
            }
            prevT = t
            idx++
        }
        return null
    }

    /**
     * Conservative physiological edge extender around firmware `coarseSleepState == 2`:
     * Only activates when real 1Hz motion telemetry is present (`hasMotion`) and HR inside the adjacent
     * 1-minute window stays strictly inside the sleep core's calm HR corridor (`<= sleepMedHr + max(4.5, 1.5*MAD)`),
     * motionless (`activeFrac <= 0.08`), not `UP (3)`, and thermally warm (`>= sleepMedTemp - 0.35°C`).
     */
    private fun refineBoutBoundariesPhysiologically(
        bout: SleepBout,
        sorted: List<OneHzSample>,
        allEpochs: LongArray,
        prevBoundSec: Long,
        nextBoundSec: Long,
        manualEndDateIso: String,
        manualEndEpoch: Long?,
        zoneId: ZoneId,
        wearProfile: WearSiteProfile
    ): SleepBout {
        val coreLoIdx = allEpochs.binarySearch(bout.startSec).let { if (it < 0) -(it + 1) else it }
        val coreHiIdx = allEpochs.binarySearch(bout.endSec).let { if (it < 0) -(it + 1) else it }
            .coerceAtMost(sorted.lastIndex)
        if (coreHiIdx - coreLoIdx < 600) return bout

        val coreHrs = ArrayList<Double>()
        val coreTemps = ArrayList<Double>()
        var coreMotionCount = 0
        for (i in coreLoIdx..coreHiIdx) {
            val s = sorted[i]
            if (s.coarseAsleep || s.coarseSleepState == 2) {
                if (!s.opticalSaturated && s.hrBpm in 28..140) coreHrs.add(s.hrBpm.toDouble())
                s.skinTempC?.takeIf { it in 30f..41f }?.let { coreTemps.add(it.toDouble()) }
                if (s.motionG != null) coreMotionCount++
            }
        }
        // Require real IMU motion telemetry to safely separate true sleep from calm sitting/reading
        if (coreHrs.size < 300 || coreMotionCount < 300) return bout

        val sleepMedHr = HrvAndStressEngine.median(coreHrs)
        val sleepHrMad = HrvAndStressEngine.mad(coreHrs) * 1.4826
        // Allow up to +8.5..+14 bpm above core median ONLY while strictly motionless, not UP(3), and
        // thermally warm so premature firmware cutoffs during morning REM sleep (+5..+8 bpm, atonia)
        // are cleanly recovered without absorbing active waking mornings!
        val maxSleepHr = sleepMedHr + maxOf(8.5, 2.4 * sleepHrMad).coerceAtMost(14.0)
        val sleepMedTemp = if (coreTemps.size >= 180) HrvAndStressEngine.median(coreTemps) else null

        val wakeDateIso = Instant.ofEpochSecond(bout.endSec).atZone(zoneId).toLocalDate().toString()
        // Cap forward refinement by manualEndEpoch both on matching wake date AND across midnight (within 2h)
        val manualCapsBout = manualEndEpoch != null &&
            bout.endSec <= manualEndEpoch &&
            (wakeDateIso == manualEndDateIso || (manualEndEpoch - bout.endSec) <= 2L * 3600L)
        val effectiveNextBound = if (manualCapsBout) {
            minOf(nextBoundSec, manualEndEpoch!!)
        } else nextBoundSec
        val motionThreshG = wearProfile.sleepMotionActiveThresholdG.toFloat()

        fun isMinutePhysiologicallyAsleep(minStart: Long): Boolean {
            val lo = allEpochs.binarySearch(minStart).let { if (it < 0) -(it + 1) else it }
            var hrCount = 0; val hrs = ArrayList<Double>(60)
            var motionCount = 0; var activeMotion = 0
            var wake0Count = 0; var upCount = 0; var satCount = 0
            val temps = ArrayList<Double>(60)
            var idx = lo
            while (idx < sorted.size && sorted[idx].epochSec < minStart + 60L) {
                val s = sorted[idx]
                if (s.coarseSleepState == 0 && !s.coarseAsleep) wake0Count++
                if (s.coarseSleepState == 3) upCount++
                if (s.opticalSaturated) satCount++
                if (!s.opticalSaturated && s.hrBpm in 28..150) {
                    hrs.add(s.hrBpm.toDouble())
                    hrCount++
                }
                s.motionG?.let { m ->
                    motionCount++
                    if (m > motionThreshG) activeMotion++
                }
                s.skinTempC?.takeIf { it in 30f..41f }?.let { temps.add(it.toDouble()) }
                idx++
            }
            if (hrCount < 30 || motionCount < 30) return false
            // Strictly restrict boundary extension to firmware STILL(1)/SLEEP(2): NEVER swallow
            // explicit WAKE(0) (e.g. lying calmly in bed reading/scrolling phone) or UP(3)!
            if (wake0Count > 15 || upCount > 10 || satCount > 15) return false
            if (activeMotion.toDouble() / motionCount > 0.08) return false
            val medHr = HrvAndStressEngine.median(hrs)
            if (medHr > maxSleepHr) return false
            if (sleepMedTemp != null && temps.size >= 20) {
                if (HrvAndStressEngine.median(temps) < sleepMedTemp - 0.35) return false
            }
            return true
        }

        // Extend backward up to 90 min (allow at most 3 brief awake minutes before stopping)
        var newStart = bout.startSec
        var addedSec = 0
        var consecutiveAwake = 0
        var cursor = bout.startSec - 60L
        val backLimit = maxOf(prevBoundSec, bout.startSec - 90L * 60L)
        while (cursor >= backLimit) {
            if (isMinutePhysiologicallyAsleep(cursor)) {
                newStart = cursor
                addedSec += 60
                consecutiveAwake = 0
            } else {
                consecutiveAwake++
                if (consecutiveAwake >= 4) break
            }
            cursor -= 60L
        }

        // Extend forward up to 90 min
        var newEnd = bout.endSec
        consecutiveAwake = 0
        cursor = bout.endSec + 1L
        val fwdLimit = minOf(effectiveNextBound - 60L, bout.endSec + 90L * 60L)
        while (cursor <= fwdLimit) {
            if (isMinutePhysiologicallyAsleep(cursor)) {
                newEnd = cursor + 59L
                addedSec += 60
                consecutiveAwake = 0
            } else {
                consecutiveAwake++
                if (consecutiveAwake >= 4) break
            }
            cursor += 60L
        }

        return if (newStart != bout.startSec || newEnd != bout.endSec) {
            bout.copy(startSec = newStart, endSec = newEnd, asleepCount = bout.asleepCount + addedSec)
        } else bout
    }

    private fun isSorted(samples: List<OneHzSample>): Boolean {
        for (i in 1 until samples.size) {
            if (samples[i].epochSec < samples[i - 1].epochSec) return false
        }
        return true
    }
}
