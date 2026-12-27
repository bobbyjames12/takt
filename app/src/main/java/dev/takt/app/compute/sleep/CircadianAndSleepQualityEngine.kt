package dev.takt.app.compute.sleep

import dev.takt.app.compute.HrvAndStressEngine
import dev.takt.app.compute.SleepStageEngine
import java.time.Instant
import java.time.ZoneId
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Strict circadian regularity, personal adaptive sleep need, and composite sleep quality engine.
 *
 * Implements:
 *  1. Personal Sleep Need learning via Empirical Bayes shrinkage on historical Green-Recovery nights.
 *  2. Strict Circadian Alignment (SRI + acute bedtime shift + nocturnal melatonin-window misalignment)
 *     that explicitly penalizes chaotic/late-shifted schedules in BOTH Sleep Performance and Recovery.
 *  3. Composite Sleep Performance (0..100%) blending duration (55%), restorative architecture (20%),
 *     continuity/efficiency (10%), and circadian alignment (15%).
 */
object CircadianAndSleepQualityEngine {

    data class CircadianEvaluation(
        val sriPct: Int?,                  // 0..100% Sleep Regularity Index (when >= 3 nights)
        val bedtimeShiftMin: Int,          // |tonight bedtime - 14d circular median| in minutes
        val latePhaseDelayMin: Int,        // minutes past 01:00 local biological dark-window anchor
        val circadianScorePct: Int,        // 20..100% component fed into composite Sleep Score
        val recoveryPenaltyPct: Int,       // 0..14% explicit circadian penalty fed into Recovery v2
        val noteRu: String?
    )

    data class SleepQualityBreakdown(
        val compositePerformancePct: Int,  // 0..100%
        val durationScorePct: Int,
        val architectureScorePct: Int,
        val continuityScorePct: Int,
        val circadianScorePct: Int,
        val restorativePct: Int
    )

    /**
     * Empirical Bayes personal sleep need learned from nights that produced Green Recovery (>= 67%).
     * Converges smoothly from `priorNeedMin` toward the user's true restorative sleep duration (420..540m).
     */
    fun learnPersonalSleepNeedMin(
        greenNightSleepMins: List<Int>,
        priorNeedMin: Int = 510
    ): Int {
        val valid = greenNightSleepMins.filter { it in 300..660 }.map { it.toDouble() }
        if (valid.size < 5) return priorNeedMin.coerceIn(390, 570)
        val obsMed = HrvAndStressEngine.median(valid)
        val n = valid.size.toDouble()
        val shrunk = (n * obsMed + 7.0 * priorNeedMin) / (n + 7.0)
        return shrunk.roundToInt().coerceIn(420, 540)
    }

    /**
     * Evaluate strict circadian alignment for tonight's sleep window against prior sleep windows.
     */
    fun evaluateCircadian(
        sleepStartEpochSec: Long,
        sleepEndEpochSec: Long,
        priorSleepWindows: List<Pair<Long, Long>>,
        zoneId: ZoneId = ZoneId.systemDefault(),
        personalChronotypeBedNoonMin: Int? = null
    ): CircadianEvaluation {
        if (sleepStartEpochSec <= 1_600_000_000L || sleepEndEpochSec <= sleepStartEpochSec) {
            return CircadianEvaluation(
                sriPct = null,
                bedtimeShiftMin = 0,
                latePhaseDelayMin = 0,
                circadianScorePct = 85,
                recoveryPenaltyPct = 0,
                noteRu = null
            )
        }

        val allWindows = (priorSleepWindows.takeLast(13) + (sleepStartEpochSec to sleepEndEpochSec))
            .sortedBy { it.first }
        val sriRes = SleepStageEngine.computeSleepRegularityIndex(allWindows, zoneId)
        val sriPct = sriRes?.sriPct

        // Noon-centered bedtime coordinate (12:00 -> 0, 23:00 -> 660, 01:00 -> 780, 03:00 -> 900, 04:30 -> 990)
        val startZdt = Instant.ofEpochSecond(sleepStartEpochSec).atZone(zoneId)
        val tonightBedNoonMin = noonCenteredMin(startZdt.hour, startZdt.minute)

        // Circular median bedtime over prior nights
        val priorNoonMins = priorSleepWindows
            .filter { (s, e) -> s > 1_600_000_000L && e > s && (e - s) in 10_800L..57_600L }
            .takeLast(14)
            .map { (s, _) ->
                val z = Instant.ofEpochSecond(s).atZone(zoneId)
                noonCenteredMin(z.hour, z.minute)
            }
        val bedtimeShiftMin = if (priorNoonMins.size >= 3) {
            val refMin = circularMeanMin(priorNoonMins)
            circularDiffMin(tonightBedNoonMin, refMin).roundToInt()
        } else 0

        // Personal biological dark-window ceiling: defaults to 01:00 (780) and shifts ONLY UPWARD (with +30m
        // natural buffer, capped at 03:30 = 930) for validated night owls. Early birds (e.g. 22:00) keep 01:00
        // as their biological ceiling so a 23:15 bedtime is penalized ONCE via bedtimeShiftMin/SRI, never twice!
        val darkAnchorMin = if (personalChronotypeBedNoonMin != null) {
            maxOf(780, personalChronotypeBedNoonMin + 30).coerceIn(780, 930)
        } else {
            780
        }
        val personalDelayMin = if (tonightBedNoonMin > darkAnchorMin) {
            (tonightBedNoonMin - darkAnchorMin).coerceAtMost(360)
        } else 0
        // Gentle solar-daylight misalignment guard past 04:30 (990) even for extreme owls
        val solarDaylightDelayMin = if (tonightBedNoonMin > 990) {
            ((tonightBedNoonMin - 990) * 0.5).roundToInt().coerceAtMost(120)
        } else 0
        val latePhaseDelayMin = maxOf(personalDelayMin, solarDaylightDelayMin)

        // Strict circadian score (20..100%)
        val baseSri = (sriPct ?: 88).toDouble()
        val shiftDrop = ((bedtimeShiftMin - 35).coerceAtLeast(0) * 0.18).coerceAtMost(28.0)
        val lateDrop = ((latePhaseDelayMin - 15).coerceAtLeast(0) * 0.14).coerceAtMost(35.0)
        val circadianScore = (baseSri - shiftDrop - lateDrop).roundToInt().coerceIn(20, 100)

        // Explicit Recovery penalty (0..14 percentage points) under strict circadian mode
        val sriPen = if (sriPct != null && sriPct < 75) ((75 - sriPct) * 0.13).coerceAtMost(6.5) else 0.0
        val shiftPen = if (bedtimeShiftMin > 60) ((bedtimeShiftMin - 60) * 0.04).coerceAtMost(5.0) else 0.0
        val latePen = if (latePhaseDelayMin > 30) ((latePhaseDelayMin - 30) * 0.032).coerceAtMost(6.5) else 0.0
        val recPenalty = (sriPen + shiftPen + latePen).roundToInt().coerceIn(0, 14)

        val bedHm = "${startZdt.hour.toString().padStart(2, '0')}:${startZdt.minute.toString().padStart(2, '0')}"
        val note = when {
            recPenalty >= 4 -> buildString {
                append("Сбой режима сна")
                val parts = mutableListOf<String>()
                if (sriPct != null && sriPct < 75) parts.add("SRI $sriPct%")
                if (latePhaseDelayMin > 30) parts.add("отбой в $bedHm")
                if (bedtimeShiftMin > 60) parts.add("сдвиг ${bedtimeShiftMin}м")
                if (parts.isNotEmpty()) append(" (${parts.joinToString(", ")})")
                append(": −$recPenalty% к готовности.")
            }
            else -> null
        }

        return CircadianEvaluation(
            sriPct = sriPct,
            bedtimeShiftMin = bedtimeShiftMin,
            latePhaseDelayMin = latePhaseDelayMin,
            circadianScorePct = circadianScore,
            recoveryPenaltyPct = recPenalty,
            noteRu = note
        )
    }

    /**
     * Composite Sleep Performance (0..100%) for UI Sleep tab:
     *  - 55% Duration fulfillment
     *  - Up to 20% Restorative architecture (scaled by [stageConfidence0To1]; low confidence
     *    redistributes weight 75% to Duration and 25% to Continuity so uncertain staging never dominates)
     *  - 10% Continuity (Efficiency + WASO)
     *  - 15% Strict circadian alignment (SRI + bedtime stability + dark-window timing)
     */
    fun evaluateQuality(
        totalSleepMin: Int,
        sleepNeedMin: Int,
        deepMin: Int,
        remMin: Int,
        efficiencyPct: Int,
        wasoMin: Int,
        circadian: CircadianEvaluation,
        stageConfidence0To1: Double = 1.0
    ): SleepQualityBreakdown {
        val safeSleep = maxOf(1, totalSleepMin)
        val safeNeed = maxOf(180, sleepNeedMin)

        val durationScore = ((totalSleepMin * 100.0) / safeNeed).roundToInt().coerceIn(0, 100)
        val restorativePct = (((deepMin + remMin) * 100.0) / safeSleep).roundToInt().coerceIn(0, 100)
        val deepPct = (deepMin * 100.0) / safeSleep
        val remPct = (remMin * 100.0) / safeSleep

        // Physiological restorative target: >= 42% (Deep + REM) scores 100; linear down to 15% -> 30
        var archRaw = (30.0 + ((restorativePct - 15.0) / 27.0).coerceIn(0.0, 1.0) * 65.0)
        if (deepPct >= 13.0 && remPct >= 15.0) archRaw += 5.0
        val archScore = archRaw.roundToInt().coerceIn(20, 100)

        val wasoPenalty = ((wasoMin - 20).coerceAtLeast(0) * 0.45).coerceAtMost(30.0)
        val continuityScore = (efficiencyPct - wasoPenalty).roundToInt().coerceIn(20, 100)

        val conf = stageConfidence0To1.coerceIn(0.0, 1.0)
        val wArch = 0.20 * conf
        val redistrib = 0.20 - wArch
        val wDur = 0.55 + 0.75 * redistrib
        val wCont = 0.10 + 0.25 * redistrib

        val weighted = (
            wDur * durationScore +
                wArch * archScore +
                wCont * continuityScore +
                0.15 * circadian.circadianScorePct
            ).roundToInt().coerceIn(0, 100)

        // Severe short-sleep cap: 4h of regular sleep cannot be rescued to 75% by high SRI/efficiency
        val finalScore = if (durationScore < 65) {
            minOf(weighted, durationScore + 8)
        } else {
            weighted
        }.coerceIn(0, 100)

        return SleepQualityBreakdown(
            compositePerformancePct = finalScore,
            durationScorePct = durationScore,
            architectureScorePct = archScore,
            continuityScorePct = continuityScore,
            circadianScorePct = circadian.circadianScorePct,
            restorativePct = restorativePct
        )
    }

    private fun noonCenteredMin(hour: Int, minute: Int): Int =
        ((hour * 60 + minute - 720) % 1440 + 1440) % 1440

    private fun circularMeanMin(mins: List<Int>): Double {
        var sinSum = 0.0
        var cosSum = 0.0
        for (m in mins) {
            val rad = 2.0 * PI * (m / 1440.0)
            sinSum += sin(rad)
            cosSum += cos(rad)
        }
        var angle = atan2(sinSum, cosSum)
        if (angle < 0) angle += 2.0 * PI
        return (angle / (2.0 * PI)) * 1440.0
    }

    private fun circularDiffMin(a: Int, b: Double): Double {
        val raw = abs(a.toDouble() - b)
        return minOf(raw, 1440.0 - raw)
    }
}
