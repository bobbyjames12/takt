package dev.takt.app.compute.strain

import dev.takt.app.compute.sleep.SpO2NightAnalyzer
import dev.takt.app.data.db.DailySummaryEntity
import dev.takt.app.data.db.WorkoutEntity
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.roundToInt

/**
 * Hybrid VO2 Max (mL/kg/min) endurance estimator modeled after WHOOP Healthspan + GPS watch anchor:
 *  - Base daily signal: Uth–Sørensen–Overgaard–Pedersen (2004) formula `15.3 × (HRmax / RHR_14d)`
 *    computed over a causal 14-day rolling median of clean (non-illness) nocturnal RHR.
 *  - Watch calibration anchor: whenever Redmi Watch workouts report GPS-derived `vo2Max` (`20..85`),
 *    learns a bounded additive offset (`-12..+12 mL/kg/min`) so the daily WHOOP-style curve stays
 *    anchored to real submaximal running/cardio fitness while tracking aerobic progress every day.
 *  - Smooth EWMA (`alpha = 0.25`) prevents single bad nights from creating noisy swings.
 */
object Vo2MaxEstimator {

    data class Vo2MaxReport(
        val dailySeries: Map<String, Double>,
        val latestVo2: Double?,
        val latestDateIso: String?,
        val delta30d: Double?,
        val tierLabelRu: String,
        val latestRhr14d: Double?,
        val hasWatchAnchor: Boolean
    )

    fun estimateSeries(
        days: List<DailySummaryEntity>,
        workouts: List<WorkoutEntity> = emptyList(),
        maxHrBpm: Double = 190.0,
        ageYears: Int = 30,
        isFemale: Boolean = false,
        zoneId: ZoneId = ZoneId.systemDefault()
    ): Vo2MaxReport {
        val cleanDays = days
            .filterNot { it.isDemo && days.any { d -> !d.isDemo } }
            .sortedBy { it.dateIso }
        if (cleanDays.isEmpty()) {
            return Vo2MaxReport(emptyMap(), null, null, null, "Нет данных", null, false)
        }

        val effectiveMaxHr = maxHrBpm.coerceIn(150.0, 220.0)
        // Map workout watch-measured VO2 Max by dateIso (take highest valid measurement of the day)
        val watchVo2ByDate = HashMap<String, Double>()
        for (w in workouts) {
            if (w.isDemo && workouts.any { !it.isDemo }) continue
            val v = w.vo2Max?.takeIf { it in 20..85 }?.toDouble() ?: continue
            val dIso = runCatching {
                Instant.ofEpochSecond(w.startTimeSec).atZone(zoneId).toLocalDate().toString()
            }.getOrNull() ?: continue
            val prev = watchVo2ByDate[dIso]
            if (prev == null || v > prev) watchVo2ByDate[dIso] = v
        }

        // First pass: causal 14-day rolling median clean RHR -> raw Uth VO2 Max per day
        val rawUthByDate = LinkedHashMap<String, Double>(cleanDays.size)
        val rhr14dByDate = LinkedHashMap<String, Double>(cleanDays.size)
        val validRhrHistory = ArrayList<Pair<LocalDate, Double>>(cleanDays.size)

        for (d in cleanDays) {
            val date = runCatching { LocalDate.parse(d.dateIso) }.getOrNull() ?: continue
            val rhr = d.rhrBpm.takeIf { it in 35.0..105.0 && d.illnessRisk0To1 < 0.55 }
            if (rhr != null) {
                validRhrHistory.add(date to rhr)
            }
            val cutoff = date.minusDays(13)
            val windowRhrs = validRhrHistory.filter { !it.first.isBefore(cutoff) && !it.first.isAfter(date) }.map { it.second }
            if (windowRhrs.isNotEmpty()) {
                val medRhr = SpO2NightAnalyzer.percentile(windowRhrs, 0.50)
                rhr14dByDate[d.dateIso] = medRhr
                val uth = (15.3 * (effectiveMaxHr / medRhr)).coerceIn(22.0, 80.0)
                rawUthByDate[d.dateIso] = uth
            }
        }

        // Second pass: causal watch-anchor calibration + smooth EWMA
        val out = LinkedHashMap<String, Double>(cleanDays.size)
        val residuals = ArrayList<Pair<LocalDate, Double>>()
        var ewma: Double? = null
        var anyWatchAnchor = false

        for (d in cleanDays) {
            val date = runCatching { LocalDate.parse(d.dateIso) }.getOrNull() ?: continue
            val rawUth = rawUthByDate[d.dateIso]
            val watchVo2 = watchVo2ByDate[d.dateIso]

            if (watchVo2 != null && rawUth != null) {
                residuals.add(date to (watchVo2 - rawUth))
                anyWatchAnchor = true
            }

            val anchorCutoff = date.minusDays(60)
            val recentResiduals = residuals.filter { !it.first.isBefore(anchorCutoff) && !it.first.isAfter(date) }.map { it.second }
            val offset = if (recentResiduals.isNotEmpty()) {
                SpO2NightAnalyzer.percentile(recentResiduals, 0.50).coerceIn(-12.0, 12.0)
            } else 0.0

            val todayEstimate = when {
                watchVo2 != null && rawUth != null -> (0.65 * watchVo2 + 0.35 * (rawUth + offset)).coerceIn(20.0, 85.0)
                watchVo2 != null -> watchVo2.coerceIn(20.0, 85.0)
                rawUth != null -> (rawUth + offset).coerceIn(20.0, 85.0)
                else -> null
            } ?: continue

            ewma = if (ewma == null) todayEstimate else (0.25 * todayEstimate + 0.75 * ewma)
            out[d.dateIso] = (ewma * 10.0).roundToInt() / 10.0
        }

        val latestEntry = out.entries.lastOrNull()
        val latestVo2 = latestEntry?.value
        val latestDateIso = latestEntry?.key
        val delta30d = if (latestEntry != null && out.size >= 4) {
            val latestDate = runCatching { LocalDate.parse(latestEntry.key) }.getOrNull()
            val refEntry = latestDate?.let { ld ->
                val target = ld.minusDays(30)
                out.entries.firstOrNull { e ->
                    runCatching { !LocalDate.parse(e.key).isBefore(target) }.getOrDefault(false)
                }
            } ?: out.entries.first()
            if (refEntry.key != latestEntry.key) {
                ((latestEntry.value - refEntry.value) * 10.0).roundToInt() / 10.0
            } else null
        } else null

        val tier = latestVo2?.let { classifyTierRu(it, ageYears, isFemale) } ?: "Нет данных"
        val latestRhr14d = latestDateIso?.let { rhr14dByDate[it] }?.let { (it * 10.0).roundToInt() / 10.0 }

        return Vo2MaxReport(
            dailySeries = out,
            latestVo2 = latestVo2,
            latestDateIso = latestDateIso,
            delta30d = delta30d,
            tierLabelRu = tier,
            latestRhr14d = latestRhr14d,
            hasWatchAnchor = anyWatchAnchor
        )
    }

    /** ACSM age/sex-adjusted aerobic fitness classification (mL/kg/min). */
    fun classifyTierRu(vo2: Double, ageYears: Int = 30, isFemale: Boolean = false): String {
        val ageShift = ((ageYears.coerceIn(20, 75) - 25) / 10.0) * 3.0
        val sexShift = if (isFemale) 6.0 else 0.0
        val adj = vo2 + ageShift + sexShift
        return when {
            adj >= 56.0 -> "Элитный"
            adj >= 49.0 -> "Отличный"
            adj >= 43.0 -> "Хороший"
            adj >= 37.0 -> "Средний"
            else -> "Ниже нормы"
        }
    }
}
