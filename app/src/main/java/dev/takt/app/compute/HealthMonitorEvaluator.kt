package dev.takt.app.compute

import dev.takt.app.compute.baseline.PersonalBaselineEngine
import dev.takt.app.compute.core.MeasurementQuality
import dev.takt.app.compute.core.MetricSource
import dev.takt.app.compute.sleep.SpO2NightAnalyzer
import dev.takt.app.data.db.DailySummaryEntity
import java.time.LocalDate
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * WHOOP 5.0 MG "Health Monitor" 5-vital evaluation & honest physiological outlook.
 *
 * Delegates all personal baselines to [PersonalBaselineEngine.buildAutonomicBaseline] (strictly
 * 28-day calendar window, same engine, non-demo, non-illness, HIGH/MEDIUM quality gated) so
 * `WHOOP_EXPORT` never contaminates `WHOOP_1HZ`, `NO_NIGHT_DATA` / `INSUFFICIENT` vitals never
 * emit `-100%` / `-55` deltas, and SpO2 uses the exact same isolated personal baseline.
 */
object HealthMonitorEvaluator {

    enum class VitalStatus { IN_RANGE, BELOW_RANGE, ABOVE_RANGE, NO_DATA }

    data class VitalAssessment(
        val key: String,
        val labelRu: String,
        val valueText: String,
        val unitRu: String,
        val deltaText: String?,
        val status: VitalStatus
    )

    data class HealthMonitorReport(
        val vitals: List<VitalAssessment>,
        val inRangeCount: Int,
        val measuredCount: Int,
        val dailyOutlookRu: String
    )

    fun evaluate(
        day: DailySummaryEntity?,
        history: List<DailySummaryEntity>,
        illnessDates: Set<String> = emptySet()
    ): HealthMonitorReport {
        if (day == null) {
            return HealthMonitorReport(
                vitals = listOf(
                    VitalAssessment("hrv", "HRV", "—", "мс", null, VitalStatus.NO_DATA),
                    VitalAssessment("rhr", "ЧСС", "—", "уд/м", null, VitalStatus.NO_DATA),
                    VitalAssessment("resp", "Дых.", "—", "/мин", null, VitalStatus.NO_DATA),
                    VitalAssessment("temp", "Кожа", "—", "°C", null, VitalStatus.NO_DATA),
                    VitalAssessment("spo2", "SpO2", "—", "%", null, VitalStatus.NO_DATA)
                ),
                inRangeCount = 0,
                measuredCount = 0,
                dailyOutlookRu = "Подключите WHOOP 5.0 MG, чтобы получать персональный расчёт восстановления и сна."
            )
        }

        val asOfDate = runCatching { LocalDate.parse(day.dateIso) }.getOrNull() ?: LocalDate.now()
        val source = MetricSource.fromSourceKind(day.sourceKind)
        val autoBaseline = PersonalBaselineEngine.buildAutonomicBaseline(
            priorSummaries = history,
            asOfDate = asOfDate,
            source = source,
            illnessDates = illnessDates
        )

        val isNoNightData = day.recoveryStatus == "NO_NIGHT_DATA"
        val hrvQ = MeasurementQuality.parseOrDefault(day.hrvQuality)
        val rhrQ = MeasurementQuality.parseOrDefault(day.rhrQuality)

        // 1. HRV (higher is better; drop > 12% below personal 28d median flags BELOW_RANGE)
        val hrvValid = !isNoNightData && day.hrvRmssdMs > 1.0 && hrvQ != MeasurementQuality.INSUFFICIENT
        val hrvPeers = autoBaseline.hrv28d.map { it.value }
        val hrvMed = if (hrvPeers.size >= 3) HrvAndStressEngine.median(hrvPeers) else null
        val hrvPctDiff = if (hrvValid && hrvMed != null && hrvMed > 0.0) {
            (((day.hrvRmssdMs - hrvMed) / hrvMed) * 100.0).roundToInt()
        } else null
        val hrvStatus = when {
            !hrvValid -> VitalStatus.NO_DATA
            hrvPctDiff != null && hrvPctDiff < -12 -> VitalStatus.BELOW_RANGE
            else -> VitalStatus.IN_RANGE
        }
        val hrvDelta = hrvPctDiff?.let { (if (it >= 0) "+" else "") + "$it%" }

        // 2. RHR (lower is better; > +3.5 bpm above personal 28d median flags ABOVE_RANGE)
        val rhrValid = !isNoNightData && day.rhrBpm > 30.0 && rhrQ != MeasurementQuality.INSUFFICIENT
        val rhrPeers = autoBaseline.rhr28d.map { it.value }
        val rhrMed = if (rhrPeers.size >= 3) HrvAndStressEngine.median(rhrPeers) else null
        val rhrDiff = if (rhrValid && rhrMed != null) day.rhrBpm - rhrMed else null
        val rhrStatus = when {
            !rhrValid -> VitalStatus.NO_DATA
            rhrDiff != null && rhrDiff > 3.5 -> VitalStatus.ABOVE_RANGE
            else -> VitalStatus.IN_RANGE
        }
        val rhrDelta = rhrDiff?.roundToInt()?.let { (if (it > 0) "+" else "") + "$it" }

        // 3. Respiratory rate (normal corridor: ±1.5 br/min vs baseline, or 10.5..20.5 absolute)
        val respPeers = autoBaseline.resp28d.map { it.value }
        val respMed = if (respPeers.size >= 3) HrvAndStressEngine.median(respPeers) else null
        val respVal = if (!isNoNightData) day.respiratoryRateBpm?.takeIf { it in 8.0..30.0 } else null
        val respDiff = if (respVal != null && respMed != null) respVal - respMed else null
        val respStatus = when {
            respVal == null -> VitalStatus.NO_DATA
            respDiff != null && respDiff > 1.5 -> VitalStatus.ABOVE_RANGE
            respDiff != null && respDiff < -1.5 -> VitalStatus.BELOW_RANGE
            respVal !in 10.5..20.5 -> if (respVal > 20.5) VitalStatus.ABOVE_RANGE else VitalStatus.BELOW_RANGE
            else -> VitalStatus.IN_RANGE
        }
        val respDelta = respDiff?.let {
            if (abs(it) < 0.15) "норма"
            else (if (it > 0) "+" else "") + String.format(Locale.US, "%.1f", it)
        }

        // 4. Skin temperature delta (normal corridor: -0.6..+0.6 °C); falls back to `skinTempC - 28d median`
        //    so WHOOP_EXPORT nights (where `skinTempDeltaC` is null) still flag fevers on the same-engine baseline!
        val tempPeers = autoBaseline.skinTemp28d.map { it.value }
        val tempMed = if (tempPeers.size >= 3) HrvAndStressEngine.median(tempPeers) else null
        val tempDeltaVal = if (!isNoNightData) {
            day.skinTempDeltaC ?: day.skinTempC?.takeIf { it in 30.0..41.0 }?.let { cur ->
                tempMed?.let { cur - it }
            }
        } else null
        val tempStatus = when {
            tempDeltaVal == null -> VitalStatus.NO_DATA
            tempDeltaVal > 0.6 -> VitalStatus.ABOVE_RANGE
            tempDeltaVal < -0.6 -> VitalStatus.BELOW_RANGE
            else -> VitalStatus.IN_RANGE
        }

        // 5. Blood oxygen SpO2 (strictly same-engine, calendar-windowed, quality/illness-gated baseline)
        val spo2Val = if (!isNoNightData) day.spo2Pct?.takeIf { it in 70.0..100.0 } else null
        val spo2Drop = SpO2NightAnalyzer.dropVsBaseline(
            spo2Val,
            autoBaseline.spo2_28d.map { it.value }
        )
        val spo2Status = when {
            spo2Val == null -> VitalStatus.NO_DATA
            spo2Val < 92.0 -> VitalStatus.BELOW_RANGE
            spo2Drop != null -> if (spo2Drop >= 2.0) VitalStatus.BELOW_RANGE else VitalStatus.IN_RANGE
            spo2Val < 94.5 -> VitalStatus.BELOW_RANGE
            else -> VitalStatus.IN_RANGE
        }

        val vitals = listOf(
            VitalAssessment(
                key = "hrv",
                labelRu = "HRV",
                valueText = if (hrvValid) "${day.hrvRmssdMs.roundToInt()}" else "—",
                unitRu = "мс",
                deltaText = hrvDelta,
                status = hrvStatus
            ),
            VitalAssessment(
                key = "rhr",
                labelRu = "ЧСС",
                valueText = if (rhrValid) "${day.rhrBpm.roundToInt()}" else "—",
                unitRu = "уд/м",
                deltaText = rhrDelta,
                status = rhrStatus
            ),
            VitalAssessment(
                key = "resp",
                labelRu = "Дых.",
                valueText = respVal?.let { String.format(Locale.US, "%.1f", it) } ?: "—",
                unitRu = "/мин",
                deltaText = respDelta,
                status = respStatus
            ),
            VitalAssessment(
                key = "temp",
                labelRu = "Кожа",
                valueText = tempDeltaVal?.let { (if (it >= 0) "+" else "") + String.format(Locale.US, "%.1f", it) } ?: "—",
                unitRu = "°C",
                deltaText = if (tempDeltaVal != null) {
                    if (tempStatus == VitalStatus.IN_RANGE) "норма" else "сдвиг"
                } else null,
                status = tempStatus
            ),
            VitalAssessment(
                key = "spo2",
                labelRu = "SpO2",
                valueText = spo2Val?.let { "${it.roundToInt()}" } ?: "—",
                unitRu = "%",
                deltaText = if (spo2Val != null) {
                    when {
                        spo2Drop != null && abs(spo2Drop) >= 0.5 ->
                            (if (spo2Drop > 0) "−" else "+") + String.format(Locale.US, "%.1f", abs(spo2Drop)) + " к норме"
                        spo2Status == VitalStatus.IN_RANGE -> "норма"
                        else -> "низкий"
                    }
                } else null,
                status = spo2Status
            )
        )

        val measured = vitals.count { it.status != VitalStatus.NO_DATA }
        val inRange = vitals.count { it.status == VitalStatus.IN_RANGE }

        val outlook = buildOutlook(day, inRange, measured, hrvPctDiff)
        return HealthMonitorReport(
            vitals = vitals,
            inRangeCount = inRange,
            measuredCount = measured,
            dailyOutlookRu = outlook
        )
    }

    private fun buildOutlook(
        day: DailySummaryEntity,
        inRange: Int,
        measured: Int,
        hrvPctDiff: Int?
    ): String {
        if (day.recoveryStatus == "NO_NIGHT_DATA") {
            return "Нет данных ночного сна для расчёта восстановления. Наденьте WHOOP на ночь."
        }
        val targetBand = String.format(Locale.US, "%.0f–%.0f", day.strainTargetMin, day.strainTargetMax)
        val base = when {
            day.illnessRisk0To1 >= 0.55 -> {
                "Ранний сигнал перегрузки или инфекции ($inRange/$measured в норме). Снизь нагрузку до $targetBand и приоритетно восстановись."
            }
            measured > 0 && inRange < measured -> {
                "Отклонение показателей ($inRange/$measured в норме). Держите умеренную нагрузку $targetBand и восстановительный сон."
            }
            day.autonomicState == "PARASYMPATHETIC_SATURATION" -> {
                "Парасимпатическое насыщение (↓HRV при низком RHR — высокий тонус, не усталость). Целевая нагрузка $targetBand."
            }
            day.recoveryPct >= 67 -> {
                val hrvBit = hrvPctDiff?.takeIf { it > 0 }?.let { "HRV на +$it% выше базы · " } ?: ""
                "${hrvBit}Организм готов к целевой нагрузке $targetBand."
            }
            day.recoveryPct >= 34 -> {
                "Умеренное восстановление (${day.recoveryPct}%). Оптимальная аэробная нагрузка $targetBand без перегруза."
            }
            else -> {
                "Низкое восстановление (${day.recoveryPct}%). Сфокусируйтесь на лёгкой активности и раннем отбое."
            }
        }
        val extra = when {
            day.trainingMonotony != null && day.trainingMonotony >= 2.0 ->
                " Монотонность нагрузок за 7 дн (${String.format(Locale.US, "%.1f", day.trainingMonotony)}) — добавь лёгкий день."
            day.acwrRatio != null && day.acwrRatio > 1.30 ->
                " Темп нагрузок выше привычного (ACWR ${String.format(Locale.US, "%.2f", day.acwrRatio)})."
            day.circadianPenaltyPct >= 5 ->
                " Сдвиг режима сна (−${day.circadianPenaltyPct}% к готовности) — постарайся лечь раньше и стабильнее."
            day.bodyInsightRu.isNotBlank() -> " ${day.bodyInsightRu}"
            else -> ""
        }
        return base + extra
    }
}
