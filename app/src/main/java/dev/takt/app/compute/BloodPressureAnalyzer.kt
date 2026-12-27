package dev.takt.app.compute

import dev.takt.app.data.db.BloodPressureEntity
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Evidence-based Home Blood Pressure Monitoring (HBPM) clinical analyzer strictly aligned with:
 *  - 2024 ESC Guidelines for the Management of Elevated Blood Pressure and Hypertension
 *  - 2023 ESH Guidelines for the Management of Arterial Hypertension
 *
 * Key medical accuracy guarantees:
 *  - Uses HOME BP diagnostic thresholds (hypertension >= 135/85 mmHg, elevated 120-134 / 70-84 mmHg),
 *    NOT office thresholds (140/90), because Omron M7 measurements are out-of-office HBPM readings.
 *  - Filters artifact-flagged sub-readings (`cuffWrapLoose` / `bodyMovement`) BEFORE averaging a
 *    triple session; flags `isArtifactCompromised = true` if no clean sub-reading exists.
 *  - Excludes non-baseline contexts (`DAY`, `POST_WORKOUT`, `SYMPTOMS`, `AFTER_MEDS`, `NIGHT`) and
 *    artifact-compromised readings from the 7-day clinical HBPM mean while preserving safety alerts
 *    (`hasRecentCrisis`, `ihbCount`, `afibCount`) across ALL readings.
 *  - Slot-balances morning & evening means per day so anxious repeat measurements on one day cannot
 *    dominate the 7-day clinical mean.
 *  - Applies ESH Day-1 exclusion ONLY to a fresh monitoring episode (no prior eligible HBPM in the
 *    preceding 3 days), NOT as a sliding deletion during continuous daily monitoring.
 *  - Requires >= 3 days, >= 6 eligible sessions, >= 2 mornings and >= 2 evenings for `isDiagnosticReady`.
 *  - Reports `morningEveningDiffMmHg` ("Разница утро–вечер") instead of mislabelling it as ABPM surge.
 */
object BloodPressureAnalyzer {

    enum class BpCategory(
        val labelRu: String,
        val shortLabelRu: String,
        val guidanceRu: String
    ) {
        OPTIMAL(
            labelRu = "Норма",
            shortLabelRu = "Норма",
            guidanceRu = "Домашнее давление ниже 120/70 — отличный сосудистый профиль по ESC 2024."
        ),
        ELEVATED(
            labelRu = "Повышенное",
            shortLabelRu = "Повышенное",
            guidanceRu = "Домашний диапазон 120–134 / 70–84. Цель — удержать ниже 125–130/80 за счёт образа жизни и 7-дневного контроля."
        ),
        HYPERTENSION_STAGE1(
            labelRu = "Гипертензия",
            shortLabelRu = "Гипертензия",
            guidanceRu = "Порог домашней гипертензии по ESC 2024 / ESH (≥135/85). Соберите 7-дневный дневник (утро + вечер) и обсудите с врачом."
        ),
        HYPERTENSION_STAGE2(
            labelRu = "Высокая гипертензия",
            shortLabelRu = "Высокое",
            guidanceRu = "Стойко повышенное давление (≥155/95 дома). Требуется консультация терапевта или кардиолога."
        ),
        CRISIS(
            labelRu = "Критический уровень",
            shortLabelRu = "Критично",
            guidanceRu = "≥180/110 мм рт. ст. Посидите спокойно 5 мин и перемерьте. При боли в груди, одышке, онемении или нарушении зрения/речи — срочно вызывайте скорую."
        )
    }

    data class SingleBpInput(
        val sysMmHg: Int,
        val diaMmHg: Int,
        val pulseBpm: Int? = null,
        val epochSec: Long = System.currentTimeMillis() / 1000L,
        val irregularHeartbeat: Boolean = false,
        val afibDetected: Boolean = false,
        val bodyMovement: Boolean = false,
        val cuffWrapLoose: Boolean = false
    )

    enum class TripleMethod {
        SINGLE,
        TWO_READINGS_MEAN,
        ALL_THREE_MEAN,
        LAST_TWO_ALERTING_FILTERED,
        OMRON_HARDWARE_TRIPLE
    }

    data class TripleEvaluation(
        val finalSys: Int,
        val finalDia: Int,
        val finalPulse: Int?,
        val mapMmHg: Int,
        val pulsePressureMmHg: Int,
        val category: BpCategory,
        val method: TripleMethod,
        val methodLabelRu: String,
        val discardedFirstDeltaSys: Int?,
        val spreadSysMmHg: Int,
        val highVariability: Boolean,
        val anyIhb: Boolean,
        val anyAfib: Boolean,
        val anyMovement: Boolean,
        val anyCuffLoose: Boolean,
        val readings: List<SingleBpInput>,
        val isArtifactCompromised: Boolean = false,
        val excludedArtifactSubReadings: Int = 0
    )

    data class Hbpm7DayReport(
        val eligibleSessionCount: Int,
        val excludedContextCount: Int,
        val excludedArtifactCount: Int,
        val daysCovered: Int,
        val completeDaysBothSlots: Int,
        val isDiagnosticReady: Boolean,
        val day1ExcludedApplied: Boolean,
        val meanSys: Int?,
        val meanDia: Int?,
        val meanPulse: Int?,
        val day1ExcludedMeanSys: Int?,
        val day1ExcludedMeanDia: Int?,
        val morningMeanSys: Int?,
        val morningMeanDia: Int?,
        val eveningMeanSys: Int?,
        val eveningMeanDia: Int?,
        val morningEveningDiffMmHg: Int?,
        val morningHypertension: Boolean,
        val eveningHypertension: Boolean,
        val sysVariabilitySd: Double?,
        val meanPulsePressure: Int?,
        val meanMap: Int?,
        val ihbCount: Int,
        val afibCount: Int,
        val hasRecentCrisis: Boolean,
        /** Clinical diagnostic category: set when [isDiagnosticReady] or [hasRecentCrisis], else null. */
        val category: BpCategory?,
        /** Provisional classification when fewer than 3 days / 6 eligible sessions exist. */
        val provisionalCategory: BpCategory?,
        val verdictRu: String
    ) {
        val sessionCount: Int get() = eligibleSessionCount
    }

    private enum class HbpmSlot { MORNING, EVENING }

    /** Classify HOME blood pressure per 2024 ESC & 2023 ESH HBPM thresholds. */
    fun classifyHomeBp(sys: Int, dia: Int): BpCategory = when {
        sys >= 180 || dia >= 110 -> BpCategory.CRISIS
        sys >= 155 || dia >= 95 -> BpCategory.HYPERTENSION_STAGE2
        sys >= 135 || dia >= 85 -> BpCategory.HYPERTENSION_STAGE1
        sys >= 120 || dia >= 70 -> BpCategory.ELEVATED
        else -> BpCategory.OPTIMAL
    }

    fun computeMap(sys: Int, dia: Int): Int = (dia + (sys - dia) / 3.0).roundToInt()

    fun computePulsePressure(sys: Int, dia: Int): Int = (sys - dia).coerceAtLeast(0)

    /**
     * Evaluate 1..N consecutive measurements from a session.
     *  - Drops sub-readings flagged with `cuffWrapLoose` or `bodyMovement` BEFORE averaging when clean
     *    sub-readings exist; if all sub-readings are flagged, averages all for display and marks
     *    `isArtifactCompromised = true`.
     *  - On 3+ clean sub-readings (evaluating the latest 3), applies the ESH alerting-reaction filter
     *    (`|r1 - r2| > 5 && |r2 - r3| <= |r1 - r2|`) to average #2 and #3.
     */
    fun evaluateTripleSession(readings: List<SingleBpInput>): TripleEvaluation {
        require(readings.isNotEmpty()) { "At least one BP reading is required" }

        val anyIhb = readings.any { it.irregularHeartbeat }
        val anyAfib = readings.any { it.afibDetected }
        val anyMov = readings.any { it.bodyMovement }
        val anyLoose = readings.any { it.cuffWrapLoose }

        val clean = readings.filter { !it.cuffWrapLoose && !it.bodyMovement }
        val isArtifactCompromised = clean.isEmpty()
        val excludedArtifacts = if (isArtifactCompromised) 0 else readings.size - clean.size
        val pool = if (isArtifactCompromised) readings.takeLast(3) else clean.takeLast(3)

        val used: List<SingleBpInput>
        val method: TripleMethod
        var methodLabel: String
        var discardedDelta: Int? = null
        var highVar = false

        when (pool.size) {
            1 -> {
                used = pool
                method = TripleMethod.SINGLE
                methodLabel = if (isArtifactCompromised) {
                    "Ошибка манжеты/движения — перемерьте в покое"
                } else if (excludedArtifacts > 0) {
                    "Чистый замер (отброшено с ошибкой: $excludedArtifacts)"
                } else {
                    "Разовый замер"
                }
            }
            2 -> {
                used = pool
                method = TripleMethod.TWO_READINGS_MEAN
                val dSys = abs(pool[0].sysMmHg - pool[1].sysMmHg)
                highVar = dSys > 10
                methodLabel = if (isArtifactCompromised) {
                    "Ошибка манжеты/движения — перемерьте в покое"
                } else if (excludedArtifacts > 0) {
                    "Среднее 2× чистых (отброшено: $excludedArtifacts)"
                } else {
                    "Среднее 2×"
                }
            }
            else -> {
                val r1 = pool[0]
                val r2 = pool[1]
                val r3 = pool[2]
                val diff12Sys = abs(r1.sysMmHg - r2.sysMmHg)
                val diff23Sys = abs(r2.sysMmHg - r3.sysMmHg)
                val diff12Dia = abs(r1.diaMmHg - r2.diaMmHg)
                val diff23Dia = abs(r2.diaMmHg - r3.diaMmHg)

                val firstDiverges = (diff12Sys > 5 && diff23Sys <= diff12Sys) ||
                    (diff12Dia > 5 && diff23Dia <= diff12Dia)

                if (firstDiverges) {
                    used = listOf(r2, r3)
                    method = TripleMethod.LAST_TWO_ALERTING_FILTERED
                    val delta1 = r1.sysMmHg - ((r2.sysMmHg + r3.sysMmHg) / 2.0).roundToInt()
                    discardedDelta = delta1
                    val sign = if (delta1 > 0) "+" else ""
                    methodLabel = "3× · среднее 2–3 (1-й ${sign}${delta1})"
                    highVar = diff23Sys > 10
                } else {
                    used = pool
                    method = TripleMethod.ALL_THREE_MEAN
                    methodLabel = "3× · среднее всех трёх"
                    highVar = (used.maxOf { it.sysMmHg } - used.minOf { it.sysMmHg }) > 12
                }
                if (isArtifactCompromised) {
                    methodLabel = "Ошибка манжеты/движения — перемерьте в покое"
                }
            }
        }

        val finalSys = used.map { it.sysMmHg }.average().roundToInt()
        val finalDia = used.map { it.diaMmHg }.average().roundToInt()
        val pulses = used.mapNotNull { it.pulseBpm }
        val finalPulse = if (pulses.isNotEmpty()) pulses.average().roundToInt() else null
        val spreadSys = pool.maxOf { it.sysMmHg } - pool.minOf { it.sysMmHg }

        return TripleEvaluation(
            finalSys = finalSys,
            finalDia = finalDia,
            finalPulse = finalPulse,
            mapMmHg = computeMap(finalSys, finalDia),
            pulsePressureMmHg = computePulsePressure(finalSys, finalDia),
            category = classifyHomeBp(finalSys, finalDia),
            method = method,
            methodLabelRu = methodLabel,
            discardedFirstDeltaSys = discardedDelta,
            spreadSysMmHg = spreadSys,
            highVariability = highVar,
            anyIhb = anyIhb,
            anyAfib = anyAfib,
            anyMovement = anyMov,
            anyCuffLoose = anyLoose,
            readings = readings,
            isArtifactCompromised = isArtifactCompromised,
            excludedArtifactSubReadings = excludedArtifacts
        )
    }

    /**
     * Filter entity rows to authoritative session-level rows (so 3 sub-readings belonging to a
     * triple session are NEVER triple-counted in averages or trend charts).
     */
    fun authoritativeSessions(allRows: List<BloodPressureEntity>): List<BloodPressureEntity> {
        val summarySessions = allRows
            .filter { it.isSessionSummary && !it.sessionId.isNullOrBlank() }
            .mapNotNull { it.sessionId }
            .toHashSet()
        return allRows
            .filter { row ->
                row.isSessionSummary || row.sessionId.isNullOrBlank() || row.sessionId !in summarySessions
            }
            .sortedByDescending { it.epochSec }
    }

    private fun resolveHbpmSlot(row: BloodPressureEntity, zoneId: ZoneId): HbpmSlot? {
        val tag = row.contextTag.trim().uppercase()
        return when (tag) {
            "MORNING" -> HbpmSlot.MORNING
            "EVENING" -> HbpmSlot.EVENING
            "DAY", "POST_WORKOUT", "SYMPTOMS", "AFTER_MEDS", "NIGHT" -> null
            "" -> {
                val hour = Instant.ofEpochSecond(row.epochSec).atZone(zoneId).hour
                when (hour) {
                    in 4..11 -> HbpmSlot.MORNING
                    in 17..23 -> HbpmSlot.EVENING
                    else -> null
                }
            }
            else -> null
        }
    }

    private fun isRowArtifactCompromised(row: BloodPressureEntity): Boolean =
        if (row.isSessionSummary) row.isArtifactCompromised
        else row.isArtifactCompromised || row.cuffWrapLoose || row.bodyMovement

    /**
     * Compute 7-day Home Blood Pressure Monitoring clinical report (ESC 2024 / ESH 2023).
     */
    fun evaluateHbpm7DayReport(
        allRows: List<BloodPressureEntity>,
        today: LocalDate = LocalDate.now(),
        zoneId: ZoneId = ZoneId.systemDefault()
    ): Hbpm7DayReport {
        val cutoffDate = today.minusDays(6).toString()
        val todayIso = today.toString()
        val allAuth = authoritativeSessions(allRows).filter { !it.isDemo && it.dateIso <= todayIso }
        val windowSessions = allAuth.filter { it.dateIso >= cutoffDate }

        // Clinical safety signals ALWAYS evaluate over ALL window readings regardless of context/slot
        val ihbCount = windowSessions.count { it.irregularHeartbeat || it.afibDetected }
        val afibCount = windowSessions.count { it.afibDetected }
        val hasRecentCrisis = windowSessions.any { it.sysMmHg >= 180 || it.diaMmHg >= 110 }

        var excludedContext = 0
        var excludedArtifact = 0
        val eligible = ArrayList<Pair<BloodPressureEntity, HbpmSlot>>()

        for (r in windowSessions) {
            val slot = resolveHbpmSlot(r, zoneId)
            if (slot == null) {
                excludedContext++
                continue
            }
            if (isRowArtifactCompromised(r)) {
                excludedArtifact++
                continue
            }
            eligible.add(r to slot)
        }

        if (eligible.isEmpty()) {
            val verdict = when {
                hasRecentCrisis -> "Зафиксирован критический уровень ≥180/110 — обратитесь к врачу"
                afibCount > 0 -> "Обнаружена фибрилляция предсердий — снимите ЭКГ и покажите врачу"
                ihbCount >= 2 -> "Аритмия ${ihbCount}× — снимите ЭКГ и покажите врачу"
                else -> "Замеряйте утром и вечером в покое 7 дней"
            }
            return Hbpm7DayReport(
                eligibleSessionCount = 0,
                excludedContextCount = excludedContext,
                excludedArtifactCount = excludedArtifact,
                daysCovered = 0,
                completeDaysBothSlots = 0,
                isDiagnosticReady = false,
                day1ExcludedApplied = false,
                meanSys = null,
                meanDia = null,
                meanPulse = null,
                day1ExcludedMeanSys = null,
                day1ExcludedMeanDia = null,
                morningMeanSys = null,
                morningMeanDia = null,
                eveningMeanSys = null,
                eveningMeanDia = null,
                morningEveningDiffMmHg = null,
                morningHypertension = false,
                eveningHypertension = false,
                sysVariabilitySd = null,
                meanPulsePressure = null,
                meanMap = null,
                ihbCount = ihbCount,
                afibCount = afibCount,
                hasRecentCrisis = hasRecentCrisis,
                category = if (hasRecentCrisis) BpCategory.CRISIS else null,
                provisionalCategory = if (hasRecentCrisis) BpCategory.CRISIS else null,
                verdictRu = verdict
            )
        }

        // Slot-balanced daily means: each (dateIso, slot) gets equal weight (1 vote) regardless of repeats
        data class SlotAvg(val dateIso: String, val slot: HbpmSlot, val sys: Double, val dia: Double, val pulse: Double?)

        val slotAverages = eligible
            .groupBy { it.first.dateIso to it.second }
            .map { (key, list) ->
                val rows = list.map { it.first }
                val ps = rows.mapNotNull { it.pulseBpm }
                SlotAvg(
                    dateIso = key.first,
                    slot = key.second,
                    sys = rows.map { it.sysMmHg.toDouble() }.average(),
                    dia = rows.map { it.diaMmHg.toDouble() }.average(),
                    pulse = if (ps.isNotEmpty()) ps.average() else null
                )
            }

        val sortedDates = slotAverages.map { it.dateIso }.distinct().sorted()
        val morningSlotAvgs = slotAverages.filter { it.slot == HbpmSlot.MORNING }
        val eveningSlotAvgs = slotAverages.filter { it.slot == HbpmSlot.EVENING }
        val morningDates = morningSlotAvgs.map { it.dateIso }.toHashSet()
        val eveningDates = eveningSlotAvgs.map { it.dateIso }.toHashSet()
        val completeDays = sortedDates.count { it in morningDates && it in eveningDates }

        // Check whether Day 1 of this window starts a fresh HBPM episode (no eligible HBPM in prior 3 days)
        val firstDayDate = runCatching { LocalDate.parse(sortedDates.first()) }.getOrNull()
        val priorStartIso = firstDayDate?.minusDays(3)?.toString()
        val priorEndIso = firstDayDate?.minusDays(1)?.toString()
        val hasPriorEligible = if (priorStartIso != null && priorEndIso != null) {
            allAuth.any { r ->
                r.dateIso in priorStartIso..priorEndIso &&
                    resolveHbpmSlot(r, zoneId) != null &&
                    !isRowArtifactCompromised(r)
            }
        } else false
        val isFreshEpisode = !hasPriorEligible

        val allSlotMeanSys = slotAverages.map { it.sys }.average().roundToInt()
        val allSlotMeanDia = slotAverages.map { it.dia }.average().roundToInt()
        val allPulses = slotAverages.mapNotNull { it.pulse }
        val allSlotMeanPulse = if (allPulses.isNotEmpty()) allPulses.average().roundToInt() else null

        val (d1ExclSys, d1ExclDia) = if (sortedDates.size >= 4) {
            val rest = slotAverages.filter { it.dateIso != sortedDates.first() }
            if (rest.isNotEmpty()) {
                rest.map { it.sys }.average().roundToInt() to rest.map { it.dia }.average().roundToInt()
            } else null to null
        } else null to null

        val day1ExcludedApplied = isFreshEpisode && d1ExclSys != null && d1ExclDia != null
        val effSlots = if (day1ExcludedApplied) slotAverages.filter { it.dateIso != sortedDates.first() } else slotAverages
        val effMorning = effSlots.filter { it.slot == HbpmSlot.MORNING }
        val effEvening = effSlots.filter { it.slot == HbpmSlot.EVENING }
        val effDaysCount = effSlots.map { it.dateIso }.distinct().size
        val effSessionCount = if (day1ExcludedApplied) {
            eligible.count { it.first.dateIso != sortedDates.first() }
        } else eligible.size

        val primaryMeanSys = if (day1ExcludedApplied) d1ExclSys!! else allSlotMeanSys
        val primaryMeanDia = if (day1ExcludedApplied) d1ExclDia!! else allSlotMeanDia
        val effPulses = effSlots.mapNotNull { it.pulse }
        val primaryMeanPulse = if (effPulses.isNotEmpty()) effPulses.average().roundToInt() else allSlotMeanPulse

        val mSys = if (effMorning.isNotEmpty()) effMorning.map { it.sys }.average().roundToInt() else null
        val mDia = if (effMorning.isNotEmpty()) effMorning.map { it.dia }.average().roundToInt() else null
        val eSys = if (effEvening.isNotEmpty()) effEvening.map { it.sys }.average().roundToInt() else null
        val eDia = if (effEvening.isNotEmpty()) effEvening.map { it.dia }.average().roundToInt() else null
        val morningEveningDiff = if (mSys != null && eSys != null) mSys - eSys else null

        val morningHypertension = (mSys != null && mSys >= 135) || (mDia != null && mDia >= 85)
        val eveningHypertension = (eSys != null && eSys >= 135) || (eDia != null && eDia >= 85)

        val sdSys = if (effSlots.size >= 3) {
            val avg = effSlots.map { it.sys }.average()
            val variance = effSlots.sumOf { (it.sys - avg) * (it.sys - avg) } / (effSlots.size - 1)
            ((sqrt(variance) * 10.0).roundToInt() / 10.0)
        } else null

        // ESH 2023 clinical diagnostic readiness: >= 3 effective days, >= 6 eligible sessions, >= 2 mornings & >= 2 evenings
        val isDiagnosticReady = effDaysCount >= 3 &&
            effSessionCount >= 6 &&
            effMorning.size >= 2 &&
            effEvening.size >= 2

        val provisionalCat = classifyHomeBp(primaryMeanSys, primaryMeanDia)
        val diagnosticCat = when {
            hasRecentCrisis -> BpCategory.CRISIS
            isDiagnosticReady -> provisionalCat
            else -> null
        }

        val verdict = when {
            hasRecentCrisis -> "Критический уровень ≥180/110 — обратитесь к врачу"
            afibCount > 0 -> "Обнаружена ФП (${afibCount}×) — снимите ЭКГ и покажите врачу"
            ihbCount >= 2 -> "Аритмия ${ihbCount}× — снимите ЭКГ и покажите врачу"
            !isDiagnosticReady -> "Предварительно (${provisionalCat.shortLabelRu}) · соберите ≥ 3 дн. (утро + вечер в покое)"
            morningEveningDiff != null && morningEveningDiff >= 15 -> "Разница утро–вечер +$morningEveningDiff мм рт. ст."
            sortedDates.size >= 7 -> "${provisionalCat.shortLabelRu} · 7-дневный профиль собран"
            else -> "${provisionalCat.shortLabelRu} · ср. $primaryMeanSys/$primaryMeanDia мм рт. ст."
        }

        return Hbpm7DayReport(
            eligibleSessionCount = eligible.size,
            excludedContextCount = excludedContext,
            excludedArtifactCount = excludedArtifact,
            daysCovered = sortedDates.size,
            completeDaysBothSlots = completeDays,
            isDiagnosticReady = isDiagnosticReady,
            day1ExcludedApplied = day1ExcludedApplied,
            meanSys = primaryMeanSys,
            meanDia = primaryMeanDia,
            meanPulse = primaryMeanPulse,
            day1ExcludedMeanSys = d1ExclSys,
            day1ExcludedMeanDia = d1ExclDia,
            morningMeanSys = mSys,
            morningMeanDia = mDia,
            eveningMeanSys = eSys,
            eveningMeanDia = eDia,
            morningEveningDiffMmHg = morningEveningDiff,
            morningHypertension = morningHypertension,
            eveningHypertension = eveningHypertension,
            sysVariabilitySd = sdSys,
            meanPulsePressure = computePulsePressure(primaryMeanSys, primaryMeanDia),
            meanMap = computeMap(primaryMeanSys, primaryMeanDia),
            ihbCount = ihbCount,
            afibCount = afibCount,
            hasRecentCrisis = hasRecentCrisis,
            category = diagnosticCat,
            provisionalCategory = provisionalCat,
            verdictRu = verdict
        )
    }

    /** Suggest time-of-day clinical context tag from current local hour. */
    fun inferContextTag(epochSec: Long = System.currentTimeMillis() / 1000L, zoneId: ZoneId = ZoneId.systemDefault()): String {
        val hour = Instant.ofEpochSecond(epochSec).atZone(zoneId).hour
        return when (hour) {
            in 0..3 -> "NIGHT"
            in 4..11 -> "MORNING"
            in 17..23 -> "EVENING"
            else -> "DAY"
        }
    }

    fun contextLabelRu(tag: String): String = when (tag.uppercase()) {
        "MORNING" -> "Утро"
        "EVENING" -> "Вечер"
        "NIGHT" -> "Ночь"
        "AFTER_MEDS" -> "После лекарств"
        "SYMPTOMS" -> "Симптомы"
        "POST_WORKOUT" -> "После трен."
        else -> "День"
    }
}
