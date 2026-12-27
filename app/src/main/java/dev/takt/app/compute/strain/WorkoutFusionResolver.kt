package dev.takt.app.compute.strain

import dev.takt.app.compute.AlgorithmParams
import dev.takt.app.compute.RecoveryAndStrainEngine
import kotlin.math.roundToInt

/**
 * Single source of truth for fusing Redmi Watch workouts with conditioned WHOOP 1Hz telemetry.
 *
 * Used identically by both `TaktRepository.ingestRedmiWorkout` and `recomputeTodayFromWhoopRawLocked`
 * so re-computation NEVER overwrites Redmi minute-HR backfills or pause-trimmed averages, and uses
 * the exact same 15-second sustained `effectiveMaxHrBpm` as daily Strain.
 */
object WorkoutFusionResolver {

    data class FusedWorkoutResult(
        val sourceDevice: String,
        val avgHr: Int?,
        val maxHr: Int?,
        val strainImpact: Double,
        val hrZonesSecCsv: String,
        val calories: Int
    )

    fun resolve(
        startSec: Long,
        endSec: Long,
        activeDurationSec: Int,
        existingCalories: Int,
        redmiAvgHr: Int?,
        redmiMaxHr: Int?,
        redmiMinuteHr: Map<Long, Double>,
        conditionedWhoop: List<SignalConditioner.ConditionedSecond>,
        steadyRhrBpm: Double,
        effectiveMaxHrBpm: Int,
        params: AlgorithmParams,
        previousSourceDevice: String? = null,
        existingHrZonesSecCsv: String = ""
    ): FusedWorkoutResult {
        val durSec = activeDurationSec.coerceAtLeast(60)
        val expectedMins = maxOf(1, (durSec / 60.0).roundToInt())

        val whoopWin = conditionedWhoop.filter {
            !it.isAsleep && it.epochSec in startSec..endSec && it.hrBpm in 40.0..230.0
        }
        val minRequiredWhoopSec = maxOf(30, (durSec * 0.50).roundToInt())
        val useWhoop = whoopWin.size >= minRequiredWhoopSec

        val hadRedmiHr = redmiAvgHr != null || redmiMinuteHr.isNotEmpty() || previousSourceDevice == "Redmi + WHOOP"
        val sourceLabel = when {
            useWhoop && hadRedmiHr -> "Redmi + WHOOP"
            useWhoop -> "Redmi GPS + WHOOP HR"
            else -> "Redmi Watch 6 Lite"
        }

        // Build clean minute series (pause-trimmed when wall span exceeds active duration,
        // and backfilled from exact timestamped `redmiMinuteHr` whenever WHOOP has missing minutes)
        val minuteSeries: List<Double>
        val secondSeriesForStrain: List<Double>
        val hrIntsForZones: List<Int>
        val finalAvgHr: Int?
        val finalMaxHr: Int?

        if (useWhoop) {
            val whoopByMin = whoopWin.groupBy { it.epochSec / 60L }.toSortedMap()
            val substantial = whoopByMin.filterValues { it.size >= 15 }.ifEmpty { whoopByMin }
            val obsMinAvg = substantial.mapValues { (_, list) -> list.map { it.hrBpm }.average() }
            val obsMinLoco = substantial.mapValues { (_, list) -> list.map { it.locomotorConfidence }.average() }

            // Only invoke pause-trimming when actual wall-clock span exceeds active workout duration by > 45s
            // (prevents unpaused workouts straddling clock minute boundaries from losing their final finish minute!)
            val wallSpanSec = (endSec - startSec).coerceAtLeast(0L)
            val trimPauses = wallSpanSec > (durSec + 45L) && obsMinAvg.size > expectedMins
            if (trimPauses) {
                val span = (effectiveMaxHrBpm - steadyRhrBpm).coerceAtLeast(40.0)
                val indexed = obsMinAvg.entries.toList()
                val excess = indexed.size - expectedMins
                // Rank pause-drop candidates by combined low locomotor confidence + low HRR so standing
                // interval pauses (105..125 bpm, loco ~0.0) drop cleanly instead of active running minutes.
                val dropKeys = indexed
                    .sortedBy { (minKey, hr) ->
                        val hrr = ((hr - steadyRhrBpm) / span).coerceIn(0.0, 1.0)
                        val loco = obsMinLoco[minKey] ?: 0.5
                        0.60 * loco + 0.40 * hrr
                    }
                    .take(excess)
                    .map { it.key }
                    .toHashSet()
                val keptMinKeys = indexed.filter { it.key !in dropKeys }.map { it.key }.toHashSet()
                val keptHrs = indexed.filter { it.key in keptMinKeys }.map { it.value }
                minuteSeries = keptHrs
                // Use native 1Hz seconds from kept active minutes for zero Jensen's inequality loss
                val keptSeconds = whoopWin.filter { (it.epochSec / 60L) in keptMinKeys }.map { it.hrBpm }
                secondSeriesForStrain = scaleSecondsToDuration(keptSeconds, durSec)
                hrIntsForZones = keptSeconds.map { it.roundToInt() }
                finalAvgHr = keptSeconds.takeIf { it.isNotEmpty() }?.average()?.roundToInt()
                    ?: keptHrs.takeIf { it.isNotEmpty() }?.average()?.roundToInt()
                    ?: redmiAvgHr
            } else {
                // Full WHOOP coverage OR partial WHOOP coverage (50..99%): preserve native 1Hz seconds
                // and backfill missing minutes from exact timestamped `redmiMinuteHr` first!
                val assembledMins = ArrayList<Double>(expectedMins)
                val assembledSecs = ArrayList<Double>(durSec)
                assembledMins.addAll(obsMinAvg.values)
                for (w in whoopWin) assembledSecs.add(w.hrBpm)

                val backfillRedmi = redmiMinuteHr.entries
                    .filter { (mKey, hr) -> !obsMinAvg.containsKey(mKey) && hr in 40.0..230.0 }
                    .sortedBy { it.key }
                for ((_, rHr) in backfillRedmi) {
                    if (assembledMins.size >= expectedMins) break
                    assembledMins.add(rHr)
                    repeat(60) { if (assembledSecs.size < durSec) assembledSecs.add(rHr) }
                }

                val fillHr = assembledMins.takeIf { it.isNotEmpty() }?.average() ?: redmiAvgHr?.toDouble()
                if (fillHr != null) {
                    while (assembledMins.size < expectedMins) assembledMins.add(fillHr)
                    while (assembledSecs.size < durSec) assembledSecs.add(fillHr)
                }

                minuteSeries = assembledMins
                secondSeriesForStrain = if (assembledSecs.size > durSec) {
                    scaleSecondsToDuration(assembledSecs, durSec)
                } else assembledSecs
                hrIntsForZones = secondSeriesForStrain.map { it.roundToInt() }
                finalAvgHr = secondSeriesForStrain.takeIf { it.isNotEmpty() }?.average()?.roundToInt()
                    ?: redmiAvgHr
            }

            val whoopMax = whoopWin.maxOf { it.hrBpm }.roundToInt()
            finalMaxHr = if (hadRedmiHr) maxOf(whoopMax, redmiMaxHr ?: 0) else whoopMax
        } else {
            // Redmi-only path: uses exact timestamped `redmiMinuteHr` (never loses duration to integer secPerSample!)
            val validRedmiMins = redmiMinuteHr.entries
                .filter { it.value in 40.0..230.0 }
                .sortedBy { it.key }
                .map { it.value }
            minuteSeries = when {
                validRedmiMins.isNotEmpty() -> rescaleMinuteList(validRedmiMins, expectedMins)
                redmiAvgHr != null && redmiAvgHr in 40..230 -> List(expectedMins) { redmiAvgHr.toDouble() }
                else -> emptyList()
            }
            secondSeriesForStrain = if (minuteSeries.isNotEmpty()) {
                val expanded = ArrayList<Double>(minuteSeries.size * 60)
                for (mHr in minuteSeries) repeat(60) { expanded.add(mHr) }
                scaleSecondsToDuration(expanded, durSec)
            } else emptyList()
            hrIntsForZones = minuteSeries.map { it.roundToInt() }
            finalAvgHr = redmiAvgHr ?: minuteSeries.takeIf { it.isNotEmpty() }?.average()?.roundToInt()
            finalMaxHr = redmiMaxHr ?: minuteSeries.maxOrNull()?.roundToInt()
        }

        val strain = if (secondSeriesForStrain.isNotEmpty()) {
            StrainEngine.computeWorkoutStrain1Hz(
                hrSeconds = secondSeriesForStrain,
                restingHrBpm = steadyRhrBpm,
                maxHrBpm = effectiveMaxHrBpm,
                params = params
            )
        } else 0.0

        // Single source of truth for watch HR zones: when WHOOP wasn't worn and Redmi only sent
        // summary zones (no per-minute HR map), preserve the watch's real 5-zone distribution
        // instead of collapsing all minutes into a single constant-avgHr zone!
        val preserveWatchSummaryZones = sourceLabel == "Redmi Watch 6 Lite" &&
            redmiMinuteHr.isEmpty() &&
            existingHrZonesSecCsv.isNotBlank() &&
            existingHrZonesSecCsv != "0,0,0,0,0"

        val zonesCsv = when {
            preserveWatchSummaryZones -> existingHrZonesSecCsv
            hrIntsForZones.size >= 3 -> RecoveryAndStrainEngine.computeKarvonenZonesScaled(
                hrSamples = hrIntsForZones,
                totalDurationSec = durSec,
                restingHrBpm = steadyRhrBpm,
                maxHrBpm = effectiveMaxHrBpm
            ).joinToString(",")
            else -> "0,0,0,0,0"
        }

        val calories = if (existingCalories > 0) {
            existingCalories
        } else {
            RecoveryAndStrainEngine.computeWorkoutNetKcal(minuteSeries, params)
        }

        return FusedWorkoutResult(
            sourceDevice = sourceLabel,
            avgHr = finalAvgHr,
            maxHr = finalMaxHr,
            strainImpact = strain,
            hrZonesSecCsv = zonesCsv,
            calories = calories
        )
    }

    private fun rescaleMinuteList(values: List<Double>, targetLen: Int): List<Double> {
        if (values.isEmpty() || targetLen <= 0) return emptyList()
        if (values.size == targetLen) return values
        return List(targetLen) { k ->
            val pos = ((k.toDouble() * values.size) / targetLen.toDouble()).toInt()
                .coerceIn(0, values.lastIndex)
            values[pos]
        }
    }

    private fun scaleSecondsToDuration(values: List<Double>, targetSec: Int): List<Double> {
        if (values.isEmpty() || targetSec <= 0) return emptyList()
        if (values.size == targetSec) return values
        return List(targetSec) { k ->
            val pos = ((k.toDouble() * values.size) / targetSec.toDouble()).toInt()
                .coerceIn(0, values.lastIndex)
            values[pos]
        }
    }
}
