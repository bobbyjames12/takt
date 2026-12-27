package dev.takt.app.ai

import dev.takt.app.compute.BloodPressureAnalyzer
import dev.takt.app.compute.FactorImpact
import dev.takt.app.compute.SleepStageEngine
import dev.takt.app.data.db.BloodPressureEntity
import dev.takt.app.data.db.DailySummaryEntity
import dev.takt.app.data.db.WorkoutEntity
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.math.roundToInt

/**
 * Free-form Russian journal structuring + biometric analytics powered by DeepSeek API (default)
 * with zero-latency offline Russian heuristic fallback when offline or before API key is entered.
 */
class JournalAiService(private val client: AiClient = AiClient()) {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    @Serializable
    data class ExtractedFactor(
        val key: String,
        val labelRu: String,
        val category: String,
        val intensity: String = "",
        val valence: String = "neutral",
        val timeOfDay: String = "",
        val hoursBeforeSleep: Double? = null
    )

    @Serializable
    data class JournalParseResponse(
        val summaryRu: String = "",
        val factors: List<ExtractedFactor> = emptyList(),
        val isIllness: Boolean = false
    )

    suspend fun parseFreeFormJournal(
        config: AiProviderConfig,
        rawText: String,
        latestMetrics: DailySummaryEntity?
    ): Pair<JournalParseResponse, Boolean> {
        if (!config.isConfigured) {
            return parseOfflineRussianFallback(rawText) to false
        }

        val systemPrompt = """
            Ты — аналитик биометрии в личном фитнес-приложении ТАКТ.
            Пользователь пишет свободным текстом на русском, что было вчера (еда, кофе, сон, стресс, алкоголь, добавки, самочувствие).
            Извлеки структурированные факторы для последующего статистического поиска корреляций с HRV, RHR, сном и восстановлением.
            Используй стабильные нормализованные ключи snake_case (например: late_meal, fast_food, overeating, caffeine_early, caffeine_late, late_bedtime, alcohol, stress_high, illness, magnesium, sauna, stretching, screens_late, cold_shower, good_hydration).
            Правила тайминга:
            - Если упомянуто время (например «в 17:30», «в 22:00»), обязательно заполни "timeOfDay": "HH:mm".
            - Кофеин в 15:00 или позже (или вечером) — используй ключ "caffeine_late"; до 15:00 — "caffeine_early".
            - Еда в 21:00 или позже (или перед сном/на ночь) — используй ключ "late_meal".
            - Если описаны симптомы болезни (температура, простуда, больное горло, ОРВИ, тошнота, отравление) — установи "isIllness": true и добавь фактор "illness".
            Верни СТРОГО валидный JSON без markdown-обёртки:
            {
              "summaryRu": "1 короткое спокойное предложение вывода",
              "isIllness": false,
              "factors": [
                {"key": "late_meal", "labelRu": "Поздняя еда", "category": "Питание", "intensity": "22:30", "timeOfDay": "22:30", "valence": "negative"}
              ]
            }
            Категории: Питание, Кофеин, Сон, Стресс, Восстановление, Тренировка, Самочувствие.
            Valence: positive, negative или neutral.
        """.trimIndent()

        val metricsContext = latestMetrics?.takeIf { it.recoveryStatus != "NO_NIGHT_DATA" && it.sleepTotalMin > 0 }?.let {
            val hrvStr = if (it.hrvRmssdMs > 1.0 && it.hrvQuality != "INSUFFICIENT") "${it.hrvRmssdMs.roundToInt()} мс" else "н/д"
            val rhrStr = if (it.rhrBpm > 30.0 && it.rhrQuality != "INSUFFICIENT") "${it.rhrBpm.roundToInt()}" else "н/д"
            "Показатели сегодняшнего утра: Восстановление ${it.recoveryPct}%, HRV $hrvStr, RHR $rhrStr, Сон ${it.sleepTotalMin / 60}ч ${it.sleepTotalMin % 60}м."
        } ?: ""

        val res = client.complete(
            config = config,
            systemPrompt = systemPrompt,
            messages = listOf(AiClient.ChatMessage("user", "$metricsContext\nЗапись за вчера: $rawText")),
            jsonMode = true
        )

        val body = res.getOrNull() ?: return parseOfflineRussianFallback(rawText) to false
        val cleaned = extractJsonObject(body)
        val parsed = runCatching { json.decodeFromString<JournalParseResponse>(cleaned) }.getOrNull()
        return if (parsed != null && parsed.factors.isNotEmpty()) {
            parsed to true
        } else {
            parseOfflineRussianFallback(rawText) to false
        }
    }

    suspend fun askBiometricAnalyst(
        config: AiProviderConfig,
        question: String,
        recentDays: List<DailySummaryEntity>,
        recentWorkouts: List<WorkoutEntity>,
        impacts: List<FactorImpact>,
        latestBody: dev.takt.app.data.db.BodyMeasurementEntity? = null,
        sri: SleepStageEngine.SleepRegularityResult? = null,
        illnessDates: Set<String> = emptySet(),
        bpReadings: List<BloodPressureEntity> = emptyList(),
        algoParams: dev.takt.app.compute.AlgorithmParams? = null
    ): Result<String> {
        val systemPrompt = """
            Ты — персональный ИИ-аналитик здоровья и тренировок в приложении ТАКТ (данные с WHOOP 5.0 MG, Redmi Watch 6 Lite, весов Xiaomi Scale S400 и тонометра Omron M7 Intelli IT).
            Отвечай на русском языке: кратко, конкретно, с опорой на реальные цифры пользователя, без воды и мотивационных клише.
            ВАЖНО: строки с меткой [1Hz] и [Архив WHOOP] используют разные окна расчёта HRV/RHR — НЕ сравнивай их абсолютные значения между собой, сравнивай только дни с одинаковой меткой или их % восстановления / Strain / ACWR.
        """.trimIndent()

        val contextBuilder = StringBuilder()
        if (bpReadings.isNotEmpty()) {
            val bp7d = BloodPressureAnalyzer.evaluateHbpm7DayReport(bpReadings)
            val sessions = BloodPressureAnalyzer.authoritativeSessions(bpReadings).filterNot { it.isDemo }
            if (sessions.isNotEmpty()) {
                contextBuilder.appendLine("=== Артериальное давление (Omron M7 Intelli IT · ESC 2024 HBPM) ===")
                if (bp7d.meanSys != null && bp7d.meanDia != null) {
                    val readiness = if (bp7d.isDiagnosticReady) "диагностически готово" else "предварительно"
                    contextBuilder.appendLine(
                        "Среднее 7 дн ($readiness, ${bp7d.daysCovered} дн, ${bp7d.sessionCount} сесс): ${bp7d.meanSys}/${bp7d.meanDia} мм рт. ст., пульс ${bp7d.meanPulse ?: "-"}, " +
                            "Утро ${bp7d.morningMeanSys ?: "-"}/${bp7d.morningMeanDia ?: "-"}, Вечер ${bp7d.eveningMeanSys ?: "-"}/${bp7d.eveningMeanDia ?: "-"}, " +
                            "Пульсовое ${bp7d.meanPulsePressure ?: "-"}, MAP ${bp7d.meanMap ?: "-"}, SD ${bp7d.sysVariabilitySd ?: "-"}"
                    )
                }
                sessions.take(6).forEach { r ->
                    val flags = buildList {
                        if (r.isSessionSummary) add("${r.readingIndex}×")
                        if (r.isArtifactCompromised) add("АРТЕФАКТ манжеты/движения")
                        if (r.irregularHeartbeat) add("IHB")
                        if (r.afibDetected) add("AFib")
                        if (r.note.isNotBlank()) add(r.note)
                    }.joinToString(", ")
                    contextBuilder.appendLine(
                        "  ${r.dateIso} [${BloodPressureAnalyzer.contextLabelRu(r.contextTag)}]: ${r.sysMmHg}/${r.diaMmHg}, пульс ${r.pulseBpm ?: "-"}" +
                            if (flags.isNotBlank()) " ($flags)" else ""
                    )
                }
                contextBuilder.appendLine()
            }
        }
        latestBody?.let { b ->
            contextBuilder.appendLine("=== Текущий состав тела (Xiaomi Scale S400) ===")
            val zRatio = if (b.impedanceLowOhm != null && b.impedanceHighOhm != null && b.impedanceLowOhm > 10.0) {
                ", Z250/Z50 ${String.format(java.util.Locale.US, "%.3f", b.impedanceHighOhm / b.impedanceLowOhm)}"
            } else ""
            contextBuilder.appendLine(
                "${b.dateIso}: вес ${b.weightKg} кг, жир ${b.bodyFatPct ?: "-"}%, мышцы ${b.muscleMassKg ?: "-"} кг, вода ${b.waterPct ?: "-"}%, BMR ${b.bmrKcal ?: "-"} ккал$zRatio"
            )
            contextBuilder.appendLine()
        }
        sri?.let {
            contextBuilder.appendLine(
                "Регулярность сна (SRI): ${it.sriPct}% (разброс отбоя ±${it.bedtimeStdMin} мин, подъёма ±${it.wakeStdMin} мин за ${it.nightsUsed} ночей)"
            )
            contextBuilder.appendLine()
        }
        algoParams?.let { ap ->
            val dfaBit = if (ap.dfaLt1HrBpm != null && ap.dfaLt2HrBpm != null && ap.dfaConfidence0To1 >= 0.50) {
                ", пороги DFA α1: LT1 ${ap.dfaLt1HrBpm} / LT2 ${ap.dfaLt2HrBpm} уд/м (увер. ${(ap.dfaConfidence0To1 * 100).roundToInt()}%)"
            } else ""
            val needBit = ap.learnedSleepNeedMin?.let { ", личная норма сна ${it / 60}ч${it % 60}м" }.orEmpty()
            contextBuilder.appendLine(
                "Профиль датчика: WHOOP (${ap.wearSite.labelRu}), HRmax ${ap.maxHrBpm}$needBit$dfaBit"
            )
            contextBuilder.appendLine()
        }
        contextBuilder.appendLine("=== Последние дни ===")
        recentDays.take(10).forEach { d ->
            val srcTag = if (d.sourceKind == "WHOOP_1HZ") "[1Hz]" else "[Архив WHOOP]"
            val illnessTag = if (d.dateIso in illnessDates || d.illnessRisk0To1 >= 0.55) " [Болезнь/риск ${(d.illnessRisk0To1 * 100).roundToInt()}%]" else ""
            val acwrBit = d.acwrRatio?.let { ", ACWR ${String.format(java.util.Locale.US, "%.2f", it)} (CTL ${d.ctlLoad ?: "-"}/ATL ${d.atlLoad ?: "-"})" }.orEmpty()
            val monoBit = d.trainingMonotony?.takeIf { it > 0.1 }?.let { ", Монот ${String.format(java.util.Locale.US, "%.1f", it)}" }.orEmpty()
            val effCostBit = d.effectiveStrainCost?.takeIf { kotlin.math.abs(it - d.strainScore) >= 0.4 }?.let { " (цена ${String.format(java.util.Locale.US, "%.1f", it)})" }.orEmpty()
            val mechBit = if (d.mechanicalLoad > 0) ", Мех ${d.mechanicalLoad}/100" else ""
            val kcalBit = if (d.energyKcal > 0) ", ${d.energyKcal} ккал" else ""
            val stressBit = if (d.stressLevelRu == "Нет данных" || d.stressLevelRu == "Импорт") "Стресс н/д" else "Стресс ${d.stressScore0To3}"
            val hrvTrendBit = buildList {
                d.hrv7dRollingMs?.let { add("7д ${it.roundToInt()}мс") }
                d.hrv7dCvPct?.let { add("CV ${String.format(java.util.Locale.US, "%.1f", it)}%") }
                if (d.autonomicState != "BALANCED") add(d.autonomicState)
                d.hrDipPct?.let { add("Dip ${String.format(java.util.Locale.US, "%.0f", it)}%") }
            }.takeIf { it.isNotEmpty() }?.joinToString(", ", " [", "]").orEmpty()
            val sleepExtraBit = buildList {
                d.sleepSolMin?.let { add("засып ${it}м") }
                d.sleepWasoMin?.let { add("WASO ${it}м") }
                if (d.circadianPenaltyPct > 0) add("цирк −${d.circadianPenaltyPct}%")
            }.takeIf { it.isNotEmpty() }?.joinToString(", ", ", ", "").orEmpty()
            if (d.recoveryStatus == "NO_NIGHT_DATA" || d.sleepTotalMin <= 0) {
                contextBuilder.appendLine(
                    "${d.dateIso} $srcTag$illnessTag: Восст н/д (нет ночного сна), Нагрузка ${d.strainScore}$effCostBit$acwrBit$monoBit$mechBit$kcalBit, $stressBit"
                )
            } else {
                val hrvTxt = if (d.hrvRmssdMs > 1.0 && d.hrvQuality != "INSUFFICIENT") "${d.hrvRmssdMs.roundToInt()} мс$hrvTrendBit" else "н/д"
                val rhrTxt = if (d.rhrBpm > 30.0 && d.rhrQuality != "INSUFFICIENT") "${d.rhrBpm.roundToInt()}" else "н/д"
                contextBuilder.appendLine(
                    "${d.dateIso} $srcTag$illnessTag: Восст ${d.recoveryPct}%, HRV $hrvTxt, RHR $rhrTxt, " +
                        "Сон ${d.sleepTotalMin / 60}ч${d.sleepTotalMin % 60}м (${d.sleepPerformancePct}%, Глуб ${d.deepMin}м, REM ${d.remMin}м, Дых ${d.respiratoryRateBpm ?: "-"}$sleepExtraBit), " +
                        "Нагрузка ${d.strainScore}$effCostBit$acwrBit$monoBit$mechBit$kcalBit, $stressBit"
                )
            }
            if (d.bodyInsightRu.isNotBlank()) contextBuilder.appendLine("  → ${d.bodyInsightRu}")
        }
        contextBuilder.appendLine("\n=== Тренировки ===")
        recentWorkouts.take(8).forEach { w ->
            val distBit = if (w.distanceMeters > 0) "${String.format(java.util.Locale.US, "%.2f", w.distanceMeters / 1000.0)} км, " else ""
            val paceBit = w.avgPaceSecPerKm?.let { ", темп ${it / 60}:${(it % 60).toString().padStart(2, '0')}/км" }.orEmpty()
            val hrrBit = w.hrr60Bpm?.let { ", HRR60 -$it" + (w.hrr120Bpm?.let { h2 -> "/HRR120 -$h2" } ?: "") }.orEmpty()
            val mechBit = if (w.mechanicalLoad > 0) ", мех ${w.mechanicalLoad}/100" else ""
            val dfaBit = if (w.dfaEstimatedLt1Hr != null && w.dfaEstimatedLt2Hr != null) ", LT1/LT2 ${w.dfaEstimatedLt1Hr}/${w.dfaEstimatedLt2Hr}" else ""
            val rpeBit = w.sRpe?.let { ", RPE $it/10" }.orEmpty()
            val legsBit = w.legsFeel?.let { ", ноги $it/5" }.orEmpty()
            contextBuilder.appendLine(
                "${w.dateIso} ${w.sportTitleRu} [${w.sourceDevice}]: $distBit${w.durationSec / 60} мин$paceBit, пульс ${w.avgHr ?: "-"}, Strain ${w.strainImpact}$hrrBit$mechBit$dfaBit$rpeBit$legsBit"
            )
        }
        val aiImpacts = impacts.filter { it.sampleDaysWith >= 3 }
        if (aiImpacts.isNotEmpty()) {
            contextBuilder.appendLine("\n=== Корреляции дневника ===")
            aiImpacts.take(8).forEach { f ->
                contextBuilder.appendLine(
                    "${f.labelRu} (${f.sampleDaysWith} дн, уверенность ${(f.confidence0To1 * 100.0).roundToInt()}%): Восст ${formatSign(f.deltaRecoveryPct)}%, HRV ${formatSign(f.deltaHrvMs)} мс, Глубокий сон ${formatSign(f.deltaDeepMin)} мин"
                )
            }
        }

        return client.complete(
            config = config,
            systemPrompt = systemPrompt,
            messages = listOf(
                AiClient.ChatMessage("user", "$contextBuilder\n\nВопрос: $question")
            ),
            jsonMode = false
        )
    }

    /** Deterministic offline Russian extractor with factor timing & illness symptom detection */
    fun parseOfflineRussianFallback(rawText: String): JournalParseResponse {
        val lower = rawText.lowercase()
        val factors = mutableListOf<ExtractedFactor>()
        val timeRegex = Regex("""(?<!\d)([01]?\d|2[0-3])[:.]([0-5]\d)(?!\d)""")
        val allTimes = timeRegex.findAll(lower).toList()

        fun match(vararg needles: String) = needles.any { lower.contains(it) }

        fun findTimeNear(vararg needles: String): Pair<Int, String>? {
            val kwRanges = needles.mapNotNull { n ->
                val idx = lower.indexOf(n)
                if (idx >= 0) idx..(idx + n.length) else null
            }
            if (kwRanges.isEmpty()) return null
            val near = allTimes.firstOrNull { m ->
                kwRanges.any { r -> kotlin.math.abs(m.range.first - r.first) <= 35 || kotlin.math.abs(m.range.last - r.last) <= 35 }
            } ?: if (allTimes.size == 1 && lower.length <= 60) allTimes.first() else null
            return near?.let {
                val h = it.groupValues[1].toInt()
                val min = it.groupValues[2].toInt()
                h to "${h.toString().padStart(2, '0')}:${min.toString().padStart(2, '0')}"
            }
        }

        val detectedIllness = match(
            "температур", "заболел", "простуд", "горл", "насморк",
            "кашл", "орви", "грипп", "озноб", "болею", "симптом", "отравлен", "тошнот"
        )
        if (detectedIllness) {
            factors.add(ExtractedFactor("illness", "Болезнь / симптомы", "Самочувствие", "", "negative"))
        }

        if (match("пицц", "фастфуд", "бургер", "жарен", "сладк", "торт", "жирн")) {
            val t = findTimeNear("пицц", "фастфуд", "бургер", "жарен", "сладк", "торт", "жирн")
            factors.add(ExtractedFactor("heavy_food", "Жирная / тяжёлая еда", "Питание", t?.second.orEmpty(), "negative", timeOfDay = t?.second.orEmpty()))
        }
        if (match("переел", "объел", "много съел")) {
            factors.add(ExtractedFactor("overeating", "Переедание", "Питание", "", "negative"))
        }
        if (match("мало двига", "сидячий", "весь день сидел", "без шагов", "малая подвижн")) {
            factors.add(ExtractedFactor("sedentary", "Малая подвижность", "Тренировка", "", "negative"))
        }
        if (match("не бегал", "пропустил бег", "без кардио", "без тренировки", "отсутствие кардио")) {
            factors.add(ExtractedFactor("no_cardio", "Без кардио", "Тренировка", "", "negative"))
        }
        val mealTime = findTimeNear("поел", "ужин", "пицц", "переел", "бургер", "ел ")
        if (match("поздно поел", "на ночь", "поздний ужин", "перед сном поел") || (mealTime != null && mealTime.first >= 21)) {
            val tStr = mealTime?.second.orEmpty()
            factors.add(ExtractedFactor("late_meal", "Поздняя еда", "Питание", tStr, "negative", timeOfDay = tStr))
        }
        if (match("кофе", "эспрессо", "энергетик", "латте", "капучино")) {
            val cafTime = findTimeNear("кофе", "эспрессо", "энергетик", "латте", "капучино")
            val isLateOrHigh = (cafTime != null && cafTime.first >= 15) ||
                match("много кофе", "3 кофе", "4 кофе", "три кофе", "вечером кофе", "поздно кофе")
            val tStr = cafTime?.second.orEmpty()
            val (key, label, valence) = when {
                isLateOrHigh && match("много кофе", "3 кофе", "4 кофе", "три кофе") ->
                    Triple("caffeine_late", "Много кофе", "negative")
                isLateOrHigh ->
                    Triple("caffeine_late", "Поздний кофеин", "negative")
                cafTime != null ->
                    Triple("caffeine_early", "Кофе утром/днём", "neutral")
                else ->
                    Triple("caffeine", "Кофеин", "neutral")
            }
            factors.add(
                ExtractedFactor(
                    key = key,
                    labelRu = label,
                    category = "Кофеин",
                    intensity = tStr,
                    valence = valence,
                    timeOfDay = tStr
                )
            )
        }
        if (match("поздно лег", "поздно лёг", "в 2 ночи", "в 1 ночи", "в 3 ночи", "недоспал", "мало спал")) {
            factors.add(ExtractedFactor("late_bedtime", "Поздний отбой", "Сон", "", "negative"))
        }
        if (match("пиво", "вино", "алкогол", "выпил", "виски", "коктейл") && !match("выпил кофе", "выпил магн", "выпил вод")) {
            factors.add(ExtractedFactor("alcohol", "Алкоголь", "Питание", "", "negative"))
        }
        if (match("стресс", "нервн", "устал", "завал", "переработ")) {
            factors.add(ExtractedFactor("high_stress", "Высокий стресс", "Стресс", "", "negative"))
        }
        if (match("магний", "магнез")) {
            factors.add(ExtractedFactor("magnesium", "Магний", "Восстановление", "", "positive"))
        }
        if (match("баня", "сауна", "растяж", "массаж", "контрастн", "холодный душ")) {
            factors.add(ExtractedFactor("recovery_session", "Восстановление", "Восстановление", "", "positive"))
        }
        if (match("ранний отбой", "рано лег", "рано лёг", "выспался")) {
            factors.add(ExtractedFactor("early_bedtime", "Ранний отбой", "Сон", "", "positive"))
        }
        if (factors.isEmpty()) {
            factors.add(ExtractedFactor("daily_note", "Заметка дня", "Самочувствие", "", "neutral"))
        }
        val summary = "Выделено факторов: ${factors.size}. Для глубокого разбора добавьте ключ DeepSeek в Датчики → ИИ."
        return JournalParseResponse(summaryRu = summary, factors = factors, isIllness = detectedIllness)
    }

    private fun extractJsonObject(raw: String): String {
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        return if (start >= 0 && end > start) raw.substring(start, end + 1) else raw
    }

    private fun formatSign(v: Double): String = if (v >= 0) "+$v" else "$v"
}
