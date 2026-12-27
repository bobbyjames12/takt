package dev.takt.app.compute.recovery

import dev.takt.app.compute.AlgorithmParams
import dev.takt.app.compute.BaselineHistory
import dev.takt.app.compute.HrvAndStressEngine
import dev.takt.app.compute.baseline.PersonalBaselineEngine
import dev.takt.app.compute.core.MeasurementQuality
import dev.takt.app.compute.sleep.SpO2NightAnalyzer
import java.time.LocalDate
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * Longitudinal autonomic trend analyzer (Plews et al., Flatt et al., Altini 2021-2025):
 *  1. Calendar-windowed 7-day rolling `ln(RMSSD)` & `CV%` (never stitches across a 20-day strap-off gap!).
 *  2. Strictly PRIOR 7-day `prior7dSwcZ` (excludes tonight so tonight's HRV is NEVER double-counted in Recovery).
 *  3. Strictly 5-criteria gated Parasympathetic Saturation detector (requires athlete/high-CTL context,
 *     no beta-blockers, true bradycardia, strong divergence, clean quality, and zero confounders).
 *  4. Multimodal Prodromal Illness Early-Warning (`↑Temp + ↑Resp + ↑RHR + ↓HRV + ↓SpO2`).
 */
object AutonomicTrendAnalyzer {

    enum class AutonomicState(val labelRu: String) {
        PRIMED("Пик готовности"),
        BALANCED("Баланс"),
        PARASYMPATHETIC_SATURATION("Парасимпатическое насыщение"),
        SYMPATHETIC_FATIGUE("Симпатическая усталость"),
        ILLNESS_WARNING("Риск болезни")
    }

    data class TrendAssessment(
        val hrv7dRollingMs: Double?,
        val hrv7dCvPct: Double?,
        /** Strictly prior 7-day rolling lnRMSSD z-score (excludes tonight so Recovery has zero double-counting). */
        val swcZ: Double?,
        val illnessRisk0To1: Double,
        val state: AutonomicState,
        val insightRu: String?
    )

    fun evaluate(
        hrvMs: Double?,
        rhrBpm: Double?,
        respBpm: Double?,
        skinTempC: Double?,
        spo2Pct: Double?,
        hrvZ: Double?,
        rhrZ: Double?,
        respZ: Double?,
        skinTempZ: Double?,
        baseline: BaselineHistory,
        params: AlgorithmParams = AlgorithmParams(),
        ctlLoad: Double? = null,
        sleepTotalMin: Int? = null,
        hrvQuality: MeasurementQuality = MeasurementQuality.HIGH,
        rhrQuality: MeasurementQuality = MeasurementQuality.HIGH
    ): TrendAssessment {
        val asOf = baseline.asOfDateIso?.let { runCatching { LocalDate.parse(it) }.getOrNull() }

        // 1. Calendar-windowed 7-day rolling ln(RMSSD) & CV% (display: today + prior 6 calendar days)
        val prior6ForDisplay = if (asOf != null && baseline.hrvDated.isNotEmpty()) {
            PersonalBaselineEngine.withinCalendarWindow(baseline.hrvDated, asOf, daysBackInclusive = 6L)
        } else {
            baseline.hrvValues.filter { it > 1.0 }.take(6)
        }
        val recentDisplayHrv = buildList {
            hrvMs?.takeIf { it > 1.0 && hrvQuality != MeasurementQuality.INSUFFICIENT }?.let { add(it) }
            addAll(prior6ForDisplay.filter { it > 1.0 })
        }
        val lnRecentDisplay = recentDisplayHrv.map { ln(it) }
        val hrv7dRollingMs = if (lnRecentDisplay.size >= 3) {
            (exp(lnRecentDisplay.average()) * 10.0).roundToInt() / 10.0
        } else null

        val hrv7dCvPct = if (lnRecentDisplay.size >= 4) {
            val meanLn = lnRecentDisplay.average()
            val sdLn = HrvAndStressEngine.stddev(lnRecentDisplay)
            if (sdLn != null && meanLn > 0.5) {
                (((sdLn / meanLn) * 100.0) * 10.0).roundToInt() / 10.0
            } else null
        } else null

        // Strictly PRIOR 7 calendar days for swcZ stabilizer (excludes tonight -> zero double counting!)
        val prior7ForSwc = if (asOf != null && baseline.hrvDated.isNotEmpty()) {
            PersonalBaselineEngine.withinCalendarWindow(baseline.hrvDated, asOf, daysBackInclusive = 7L)
        } else {
            baseline.hrvValues.filter { it > 1.0 }.take(7)
        }
        val lnPrior7 = prior7ForSwc.filter { it > 1.0 }.map { ln(it) }
        val baseLnHrv = baseline.hrvValues.filter { it > 1.0 }.map { ln(it) }
        val swcZ = if (lnPrior7.size >= 3 && baseLnHrv.size >= 7) {
            val baseMed = HrvAndStressEngine.median(baseLnHrv)
            val baseSig = maxOf(
                0.14,
                (HrvAndStressEngine.mad(baseLnHrv) * 1.4826).takeIf { it > 0.02 }
                    ?: HrvAndStressEngine.stddev(baseLnHrv)
                    ?: 0.22
            )
            ((lnPrior7.average() - baseMed) / baseSig).coerceIn(-3.0, 3.0)
        } else null

        // 2. Multimodal prodromal illness detector (requires >= 2 independent physiological axes)
        val tempDeltaC = if (skinTempC != null && baseline.skinTempValues.size >= 3) {
            skinTempC - HrvAndStressEngine.median(baseline.skinTempValues)
        } else null
        val respDelta = if (respBpm != null && baseline.respValues.size >= 3) {
            respBpm - HrvAndStressEngine.median(baseline.respValues)
        } else null
        val baselineRhrMed = if (baseline.rhrValues.size >= 3) {
            HrvAndStressEngine.median(baseline.rhrValues)
        } else null
        val rhrDelta = if (rhrBpm != null && baselineRhrMed != null) {
            rhrBpm - baselineRhrMed
        } else null

        var activeAxes = 0
        var riskSum = 0.0

        val tempSignal = when {
            tempDeltaC != null && tempDeltaC >= 0.45 -> ((tempDeltaC - 0.35) / 0.75).coerceIn(0.0, 1.0)
            skinTempZ != null && skinTempZ <= -1.6 -> ((-skinTempZ - 1.2) / 1.5).coerceIn(0.0, 1.0)
            else -> 0.0
        }
        if (tempSignal > 0.20) { activeAxes++; riskSum += 0.34 * tempSignal }

        val respSignal = when {
            respDelta != null && respDelta >= 0.9 -> ((respDelta - 0.7) / 1.5).coerceIn(0.0, 1.0)
            respZ != null && respZ <= -1.4 -> ((-respZ - 1.1) / 1.5).coerceIn(0.0, 1.0)
            else -> 0.0
        }
        if (respSignal > 0.20) { activeAxes++; riskSum += 0.26 * respSignal }

        val rhrSignal = when {
            rhrDelta != null && rhrDelta >= 3.5 -> ((rhrDelta - 2.5) / 5.5).coerceIn(0.0, 1.0)
            rhrZ != null && rhrZ <= -1.3 -> ((-rhrZ - 1.0) / 1.5).coerceIn(0.0, 1.0)
            else -> 0.0
        }
        if (rhrSignal > 0.20) { activeAxes++; riskSum += 0.22 * rhrSignal }

        val hrvSignal = if (hrvZ != null && hrvZ <= -1.2) ((-hrvZ - 0.9) / 1.6).coerceIn(0.0, 1.0) else 0.0
        if (hrvSignal > 0.25) { activeAxes++; riskSum += 0.12 * hrvSignal }

        val spo2Drop = SpO2NightAnalyzer.dropVsBaseline(spo2Pct, baseline.spo2Values)
        val spo2Signal = when {
            spo2Drop != null -> ((spo2Drop - 1.0) / 2.5).coerceIn(0.0, 1.0)
            spo2Pct != null && spo2Pct < 92.0 -> ((92.0 - spo2Pct) / 3.0).coerceIn(0.0, 1.0)
            else -> 0.0
        }
        if (spo2Signal > 0.20) { activeAxes++; riskSum += 0.12 * spo2Signal }

        val illnessRisk = if (activeAxes >= 2) {
            (riskSum * if (activeAxes >= 3) 1.25 else 1.05).coerceIn(0.0, 1.0)
        } else {
            (riskSum * 0.30).coerceIn(0.0, 0.30)
        }
        val roundedRisk = (illnessRisk * 100.0).roundToInt() / 100.0

        // 3. Strictly 5-criteria gated Parasympathetic Saturation (Plews et al.)
        val isAthleticContext = (params.trainingFrequency == "ATHLETE" ||
            params.trainingFrequency == "DAILY" ||
            (ctlLoad != null && ctlLoad >= 11.5)) && !params.usesBetaBlockers
        val rhrBradyMax = if (params.isFemale) 57.0 else 54.0
        val baseBradyMax = if (params.isFemale) 61.0 else 58.0
        val hasAbsoluteBradycardia = rhrBpm != null && rhrBpm <= rhrBradyMax &&
            (baselineRhrMed == null || baselineRhrMed <= baseBradyMax)
        val hasDivergence = hrvZ != null && hrvZ <= -0.80 &&
            rhrZ != null && rhrZ >= 0.75 &&
            (rhrDelta == null || rhrDelta <= -2.0)
        val noConfounders = roundedRisk < 0.25 &&
            (tempDeltaC == null || tempDeltaC <= 0.25) &&
            (respDelta == null || respDelta <= 0.6) &&
            (sleepTotalMin == null || sleepTotalMin >= 360)
        val qualityClean = (hrvQuality == MeasurementQuality.HIGH || hrvQuality == MeasurementQuality.MEDIUM) &&
            (rhrQuality == MeasurementQuality.HIGH || rhrQuality == MeasurementQuality.MEDIUM)

        val isParasympatheticSaturation =
            isAthleticContext && hasAbsoluteBradycardia && hasDivergence && noConfounders && qualityClean

        val isSympatheticFatigue =
            (hrvZ != null && hrvZ <= -0.80 && rhrZ != null && rhrZ <= -0.50) ||
                (swcZ != null && swcZ <= -0.75 && hrv7dCvPct != null && hrv7dCvPct >= 8.0)

        val isPrimed =
            (hrvZ != null && hrvZ >= 0.65 && (rhrZ == null || rhrZ >= 0.10)) &&
                (swcZ == null || swcZ >= -0.20) &&
                roundedRisk < 0.25

        val state = when {
            roundedRisk >= 0.55 -> AutonomicState.ILLNESS_WARNING
            isParasympatheticSaturation -> AutonomicState.PARASYMPATHETIC_SATURATION
            isSympatheticFatigue -> AutonomicState.SYMPATHETIC_FATIGUE
            isPrimed -> AutonomicState.PRIMED
            else -> AutonomicState.BALANCED
        }

        val insight = when (state) {
            AutonomicState.ILLNESS_WARNING ->
                "Ранний сигнал перегрузки/инфекции (сдвиг сразу по $activeAxes биометрическим осям) — береги ресурсы и дай организму отдых."
            AutonomicState.PARASYMPATHETIC_SATURATION ->
                "Низкий HRV при выраженной брадикардии похож на парасимпатическое насыщение (высокий тонус блуждающего нерва), а не на усталость."
            AutonomicState.SYMPATHETIC_FATIGUE ->
                if (hrv7dCvPct != null && hrv7dCvPct >= 8.0) {
                    "Нестабильный 7-дневный HRV (CV ${hrv7dCvPct}%) и симпатическое напряжение — снизь интенсивность на 1–2 дня."
                } else {
                    "Симпатическое напряжение (↓HRV + ↑RHR) — лучше лёгкое восстановление."
                }
            AutonomicState.PRIMED -> null
            AutonomicState.BALANCED -> null
        }

        return TrendAssessment(
            hrv7dRollingMs = hrv7dRollingMs,
            hrv7dCvPct = hrv7dCvPct,
            swcZ = swcZ,
            illnessRisk0To1 = roundedRisk,
            state = state,
            insightRu = insight
        )
    }
}
