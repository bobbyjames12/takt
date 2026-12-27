package dev.takt.app.ui.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.takt.app.compute.BloodPressureAnalyzer
import dev.takt.app.data.db.BloodPressureEntity
import dev.takt.app.data.db.BodyMeasurementEntity
import dev.takt.app.data.db.DailySummaryEntity
import dev.takt.app.ui.TaktViewModel
import dev.takt.app.ui.components.HrZonesMeta
import dev.takt.app.ui.components.ScrubChartFrame
import dev.takt.app.ui.components.ScrubLayout
import dev.takt.app.ui.components.TaktBlock
import dev.takt.app.ui.components.TaktFormatters
import dev.takt.app.ui.components.WhoopAtmosphericSurface
import dev.takt.app.ui.components.WhoopSectionHeader
import dev.takt.app.ui.components.WhoopStressMonitorCanvas
import dev.takt.app.ui.components.stressZoneColor
import dev.takt.app.ui.theme.TaktColors
import dev.takt.app.ui.theme.TaktFonts
import dev.takt.app.ui.theme.TaktNumericStyles
import java.time.LocalDate
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

enum class MetricGroup(val titleRu: String) {
    RECOVERY("Восстановление"),
    SLEEP("Сон"),
    STRAIN("Нагрузка"),
    STRESS("Стресс"),
    OXYGEN("Кислород"),
    BODY("Тело"),
    PRESSURE("Давление")
}

private fun fmtInt(v: Double) = v.roundToInt().toString()
private fun fmt1(v: Double) = String.format(Locale.US, "%.1f", v)
private fun fmt2(v: Double) = String.format(Locale.US, "%.2f", v)
private fun fmtSigned1(v: Double) = (if (v > 0) "+" else "") + String.format(Locale.US, "%.1f", v)
private fun fmtDur(v: Double) = TaktFormatters.durationHm(v.roundToInt())

private typealias DailyFn = (DailySummaryEntity) -> Double?
private typealias BodyFn = (BodyMeasurementEntity) -> Double?
private typealias BpFn = (BloodPressureEntity) -> Double?

/**
 * Every metric in the app that can be opened as a 30-day chart. Exactly one of [daily] / [body] / [bp]
 * is set — that is where the per-day value comes from.
 */
enum class MetricKind(
    val titleRu: String,
    val unitRu: String,
    val group: MetricGroup,
    val color: Color,
    val fixedMin: Double?,
    val fixedMax: Double?,
    val format: (Double) -> String,
    val daily: DailyFn? = null,
    val body: BodyFn? = null,
    val bp: BpFn? = null
) {
    RECOVERY("Восстановление", "%", MetricGroup.RECOVERY, TaktColors.RecoveryGreen, 0.0, 100.0, ::fmtInt,
        daily = { d -> d.recoveryPct.toDouble().takeIf { d.recoveryStatus != "NO_NIGHT_DATA" && d.recoveryPct > 0 } }),
    HRV("Вариабельность пульса", "мс", MetricGroup.RECOVERY, TaktColors.RecoveryGreen, null, null, ::fmtInt,
        daily = { d -> d.hrvRmssdMs.takeIf { v -> v > 1.0 && d.hrvQuality != "INSUFFICIENT" && d.recoveryStatus != "NO_NIGHT_DATA" } }),
    RHR("Пульс покоя", "уд/мин", MetricGroup.RECOVERY, TaktColors.RecoveryRed, null, null, ::fmtInt,
        daily = { d -> d.rhrBpm.takeIf { v -> v > 30.0 && d.rhrQuality != "INSUFFICIENT" && d.recoveryStatus != "NO_NIGHT_DATA" } }),
    RESP("Частота дыхания", "/мин", MetricGroup.RECOVERY, TaktColors.SleepBlue, null, null, ::fmt1,
        daily = { it.respiratoryRateBpm?.takeIf { v -> v > 0 } }),
    SKIN_TEMP("Температура кожи", "°C", MetricGroup.RECOVERY, TaktColors.StrainOrange, null, null, ::fmt1,
        daily = { it.skinTempC?.takeIf { v -> v > 0 } }),
    SKIN_TEMP_DELTA("Отклонение температуры", "°C", MetricGroup.RECOVERY, TaktColors.StrainOrange, null, null, ::fmtSigned1,
        daily = { it.skinTempDeltaC }),
    HR_DIP("Ночное снижение пульса", "%", MetricGroup.RECOVERY, TaktColors.RecoveryGreen, null, null, ::fmtInt,
        daily = { it.hrDipPct }),

    SPO2("Кислород в крови", "%", MetricGroup.OXYGEN, TaktColors.SleepDeep, null, 100.0, ::fmt1,
        daily = { it.spo2Pct?.takeIf { v -> v > 0 } }),
    SPO2_LOW("SpO2 минимум ночи", "%", MetricGroup.OXYGEN, TaktColors.SleepDeep, null, 100.0, ::fmtInt,
        daily = { it.spo2LowPct?.takeIf { v -> v > 0 } }),
    SPO2_DESAT("Падения SpO2", "/ч", MetricGroup.OXYGEN, TaktColors.RecoveryYellow, 0.0, null, ::fmt1,
        daily = { it.spo2DesatPerHour }),

    SLEEP_PERF("Качество сна", "%", MetricGroup.SLEEP, TaktColors.SleepBlue, 0.0, 100.0, ::fmtInt,
        daily = { d -> d.sleepPerformancePct.toDouble().takeIf { d.sleepTotalMin > 0 } }),
    SLEEP_TOTAL("Длительность сна", "", MetricGroup.SLEEP, TaktColors.SleepBlue, 0.0, null, ::fmtDur,
        daily = { it.sleepTotalMin.toDouble().takeIf { v -> v > 0 } }),
    SLEEP_NEED("Потребность во сне", "", MetricGroup.SLEEP, TaktColors.SleepBlue, 0.0, null, ::fmtDur,
        daily = { it.sleepNeedMin.toDouble().takeIf { v -> v > 0 } }),
    SLEEP_DEBT("Долг сна", "", MetricGroup.SLEEP, TaktColors.RecoveryYellow, 0.0, null, ::fmtDur,
        daily = { d -> d.sleepDebtMin.toDouble().takeIf { d.sleepTotalMin > 0 } }),
    SLEEP_EFF("Эффективность сна", "%", MetricGroup.SLEEP, TaktColors.SleepBlue, 0.0, 100.0, ::fmtInt,
        daily = { d -> d.sleepEfficiencyPct.toDouble().takeIf { d.sleepTotalMin > 0 } }),
    SLEEP_CONSISTENCY("Регулярность сна", "%", MetricGroup.SLEEP, TaktColors.SleepBlue, 0.0, 100.0, ::fmtInt,
        daily = { it.sleepSriPct?.toDouble() }),
    SLEEP_LATENCY("Засыпание", "", MetricGroup.SLEEP, TaktColors.SleepLight, 0.0, null, ::fmtDur,
        daily = { it.sleepSolMin?.toDouble() }),
    SLEEP_AWAKENINGS("Пробуждения", "", MetricGroup.SLEEP, TaktColors.SleepAwake, 0.0, null, ::fmtInt,
        daily = { it.sleepAwakenings?.toDouble() }),
    SLEEP_DEEP("Глубокий сон", "", MetricGroup.SLEEP, TaktColors.SleepDeep, 0.0, null, ::fmtDur,
        daily = { d -> d.deepMin.toDouble().takeIf { d.sleepTotalMin > 0 } }),
    SLEEP_REM("REM-сон", "", MetricGroup.SLEEP, TaktColors.SleepRem, 0.0, null, ::fmtDur,
        daily = { d -> d.remMin.toDouble().takeIf { d.sleepTotalMin > 0 } }),
    SLEEP_LIGHT("Лёгкий сон", "", MetricGroup.SLEEP, TaktColors.SleepLight, 0.0, null, ::fmtDur,
        daily = { d -> d.lightMin.toDouble().takeIf { d.sleepTotalMin > 0 } }),
    SLEEP_AWAKE("Бодрствование", "", MetricGroup.SLEEP, TaktColors.SleepAwake, 0.0, null, ::fmtDur,
        daily = { d -> d.awakeMin.toDouble().takeIf { d.sleepTotalMin > 0 } }),
    NAP("Дневной сон", "", MetricGroup.SLEEP, TaktColors.SleepBlue, 0.0, null, ::fmtDur,
        daily = { it.napMin.toDouble() }),

    STRAIN("Нагрузка", "", MetricGroup.STRAIN, TaktColors.StrainBlue, 0.0, 21.0, ::fmt1,
        daily = { it.strainScore }),
    ENERGY("Калории", "ккал", MetricGroup.STRAIN, TaktColors.StrainOrange, 0.0, null, ::fmtInt,
        daily = { it.energyKcal.toDouble().takeIf { v -> v > 0 } }),
    ACWR("Баланс нагрузки", "", MetricGroup.STRAIN, TaktColors.StrainBlue, 0.0, null, ::fmt2,
        daily = { it.acwrRatio }),
    VO2_MAX("VO2 Max", "мл/кг", MetricGroup.STRAIN, TaktColors.RecoveryGreen, 25.0, null, ::fmt1),

    STRESS("Стресс", "", MetricGroup.STRESS, TaktColors.StressTeal, 0.0, 3.0, ::fmt1,
        daily = { d -> d.stressScore0To3.takeIf { d.stressLevelRu != "Нет данных" && d.stressLevelRu != "Импорт" } }),

    WEIGHT("Вес", "кг", MetricGroup.BODY, TaktColors.SleepBlue, null, null, ::fmt1,
        body = { it.weightKg.takeIf { v -> v > 0 } }),
    BODY_FAT("Жир", "%", MetricGroup.BODY, TaktColors.RecoveryYellow, null, null, ::fmt1,
        body = { it.bodyFatPct }),
    MUSCLE("Мышцы", "кг", MetricGroup.BODY, TaktColors.RecoveryGreen, null, null, ::fmt1,
        body = { it.muscleMassKg }),
    WATER("Вода", "%", MetricGroup.BODY, TaktColors.StrainBlue, null, null, ::fmt1,
        body = { it.waterPct }),
    VISCERAL("Висцеральный жир", "", MetricGroup.BODY, TaktColors.StrainOrange, 0.0, null, ::fmtInt,
        body = { it.visceralFat?.toDouble() }),

    BP_SYS("Верхнее давление", "мм рт. ст.", MetricGroup.PRESSURE, TaktColors.AlertRed, null, null, ::fmtInt,
        bp = { it.sysMmHg.toDouble() }),
    BP_DIA("Нижнее давление", "мм рт. ст.", MetricGroup.PRESSURE, TaktColors.StrainBlue, null, null, ::fmtInt,
        bp = { it.diaMmHg.toDouble() }),
    BP_PULSE("Пульс при замере", "уд/мин", MetricGroup.PRESSURE, TaktColors.RecoveryRed, null, null, ::fmtInt,
        bp = { it.pulseBpm?.toDouble() });

    fun barColor(v: Double): Color = when (this) {
        RECOVERY -> when {
            v >= 67 -> TaktColors.RecoveryGreen
            v >= 34 -> TaktColors.RecoveryYellow
            else -> TaktColors.RecoveryRed
        }
        STRESS -> stressZoneColor(v.toFloat())
        BP_SYS -> when {
            v >= 135 -> TaktColors.AlertRed
            v >= 125 -> TaktColors.RecoveryYellow
            else -> TaktColors.RecoveryGreen
        }
        BP_DIA -> when {
            v >= 85 -> TaktColors.AlertRed
            v >= 80 -> TaktColors.RecoveryYellow
            else -> TaktColors.RecoveryGreen
        }
        else -> color
    }

    fun formatWithUnit(v: Double): String = if (unitRu.isEmpty()) format(v) else "${format(v)} $unitRu"

    companion object {
        /** HealthMonitorEvaluator vital keys → metric. */
        fun fromVitalKey(key: String): MetricKind? = when (key) {
            "hrv" -> HRV
            "rhr" -> RHR
            "resp" -> RESP
            "temp" -> SKIN_TEMP_DELTA
            "spo2" -> SPO2
            else -> null
        }

        fun parse(name: String?): MetricKind = entries.firstOrNull { it.name == name } ?: RECOVERY
    }
}

const val METRIC_WINDOW_DAYS = 30

/** Per-day values (YYYY-MM-DD → value) for any metric from the three data sources. */
fun metricDailyValues(
    kind: MetricKind,
    days: List<DailySummaryEntity>,
    body: List<BodyMeasurementEntity>,
    bp: List<BloodPressureEntity>,
    workouts: List<dev.takt.app.data.db.WorkoutEntity> = emptyList()
): Map<String, Double> {
    if (kind == MetricKind.VO2_MAX) {
        return dev.takt.app.compute.strain.Vo2MaxEstimator.estimateSeries(days = days, workouts = workouts).dailySeries
    }
    kind.daily?.let { f ->
        return days.filterNot { it.isDemo && days.any { d -> !d.isDemo } }
            .mapNotNull { d -> f(d)?.let { d.dateIso to it } }.toMap()
    }
    kind.body?.let { f ->
        // last weigh-in of the day
        return body.groupBy { it.dateIso }
            .mapNotNull { (date, rows) -> rows.maxByOrNull { it.epochSec }?.let(f)?.let { date to it } }
            .toMap()
    }
    kind.bp?.let { f ->
        // Mean of clean (non-demo, non-artifact-compromised) authoritative sessions of the day
        return BloodPressureAnalyzer.authoritativeSessions(bp)
            .filterNot { it.isDemo || it.isArtifactCompromised || (!it.isSessionSummary && (it.cuffWrapLoose || it.bodyMovement)) }
            .groupBy { it.dateIso }
            .mapNotNull { (date, rows) ->
                val vs = rows.mapNotNull(f)
                if (vs.isEmpty()) null else date to vs.average()
            }.toMap()
    }
    return emptyMap()
}

/** The last [count] calendar days ending today (oldest first). */
fun metricWindowDates(count: Int = METRIC_WINDOW_DAYS, end: LocalDate = LocalDate.now()): List<String> =
    (count - 1 downTo 0).map { end.minusDays(it.toLong()).toString() }

/**
 * 30-day history for one metric. Press and hold the chart, then slide (WHOOP-style scrub) to read
 * any day; releasing returns to the latest reading. Sibling metrics of the same group switch in place.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun MetricHistoryScreen(
    vm: TaktViewModel,
    initialKind: MetricKind,
    initialDateIso: String?,
    onBack: () -> Unit
) {
    val recentDays by vm.recentDays.collectAsStateWithLifecycle()
    val bodyHistory by vm.bodyHistory.collectAsStateWithLifecycle()
    val bpHistory by vm.bpHistory.collectAsStateWithLifecycle()
    val workouts by vm.workouts.collectAsStateWithLifecycle()
    var kindName by rememberSaveable { mutableStateOf(initialKind.name) }
    val kind = MetricKind.parse(kindName)

    val dates = remember { metricWindowDates() }
    val byDate = remember(kind, recentDays, bodyHistory, bpHistory, workouts) {
        metricDailyValues(kind, recentDays, bodyHistory, bpHistory, workouts)
    }
    val values: List<Double?> = remember(byDate, dates) { dates.map { byDate[it] } }

    // Idle readout: the day we came from (if it has data), else the latest day with data.
    val idleIdx = remember(values, initialDateIso) {
        initialDateIso?.let { dates.indexOf(it) }?.takeIf { it >= 0 && values[it] != null }
            ?: values.indexOfLast { it != null }.takeIf { it >= 0 }
            ?: dates.lastIndex
    }
    var scrubIdx by remember { mutableStateOf<Int?>(null) }
    val shownIdx = scrubIdx ?: idleIdx
    val shownValue = values[shownIdx]

    val present = values.filterNotNull()
    val avg = present.takeIf { it.isNotEmpty() }?.average()
    val minV = present.minOrNull()
    val maxV = present.maxOrNull()

    val siblings = remember(kind) { MetricKind.entries.filter { it.group == kind.group } }
    val siblingMaps = remember(siblings, recentDays, bodyHistory, bpHistory, workouts) {
        siblings.associateWith { metricDailyValues(it, recentDays, bodyHistory, bpHistory, workouts) }
    }
    val daySummaryMap = remember(recentDays) { recentDays.associateBy { it.dateIso } }
    val shownDaySummary = daySummaryMap[dates[shownIdx]]
    val shownIntradayStress = remember(kind, shownDaySummary?.stressSeriesCsv) {
        if (kind == MetricKind.STRESS && shownDaySummary != null) {
            HrZonesMeta.parseNullableFloatSeriesCsv(shownDaySummary.stressSeriesCsv)
        } else emptyList()
    }

    val tint = shownValue?.let { kind.barColor(it) } ?: kind.color
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    WhoopAtmosphericSurface(tintColor = tint, intensity = 0.12f, modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize().statusBarsPadding()) {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Color.Transparent,
                    navigationIconContentColor = TaktColors.TextPrimary,
                    titleContentColor = TaktColors.TextPrimary
                ),
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Назад")
                    }
                },
                title = {
                    Text(
                        text = kind.titleRu.uppercase(),
                        style = MaterialTheme.typography.labelMedium,
                        color = TaktColors.TextSecondary
                    )
                }
            )

            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                userScrollEnabled = scrubIdx == null,
                contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 28.dp + navBottom),
                verticalArrangement = Arrangement.spacedBy(20.dp)
            ) {
                // Readout: idle = latest / opened day, scrubbing = day under the finger
                item {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .semantics(mergeDescendants = true) {},
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = TaktFormatters.dayHeaderLabel(dates[shownIdx]),
                            style = MaterialTheme.typography.labelMedium,
                            color = if (scrubIdx != null) TaktColors.PureWhite else TaktColors.TextSecondary
                        )
                        Row(verticalAlignment = Alignment.Bottom) {
                            Text(
                                text = shownValue?.let(kind.format) ?: "—",
                                style = TaktNumericStyles.HeroStrain,
                                color = if (shownValue != null) tint else TaktColors.TextTertiary
                            )
                            if (kind.unitRu.isNotEmpty() && shownValue != null) {
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    text = kind.unitRu,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = TaktColors.TextSecondary,
                                    modifier = Modifier.padding(bottom = 6.dp)
                                )
                            }
                        }
                        val deltaText = if (shownValue != null && avg != null) {
                            val diff = shownValue - avg
                            val sign = if (diff >= 0) "+" else "−"
                            "$sign${kind.format(abs(diff))} к среднему за $METRIC_WINDOW_DAYS дн."
                        } else if (shownValue == null) "Нет данных за этот день" else null
                        deltaText?.let {
                            Text(it, style = MaterialTheme.typography.bodySmall, color = TaktColors.TextSecondary)
                        }
                    }
                }

                // 30-day chart
                item {
                    TaktBlock(padding = 14.dp) {
                        MetricBarChart(
                            kind = kind,
                            dates = dates,
                            values = values,
                            average = avg,
                            onScrub = { scrubIdx = it }
                        )
                        Spacer(Modifier.height(8.dp))
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(end = 42.dp),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            listOf(0, METRIC_WINDOW_DAYS / 2, METRIC_WINDOW_DAYS - 1).forEach { i ->
                                Text(
                                    text = TaktFormatters.russianDateShort(dates[i]),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = TaktColors.TextTertiary
                                )
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = "Зажмите график и ведите пальцем",
                            style = MaterialTheme.typography.labelSmall,
                            color = TaktColors.TextTertiary
                        )
                    }
                }

                // 30-day stats
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        WhoopSectionHeader(title = "$METRIC_WINDOW_DAYS дней", trailing = "${present.size} дн. с данными")
                        TaktBlock(padding = 0.dp) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 14.dp)
                            ) {
                                StatCell("Среднее", avg?.let(kind.format) ?: "—", Modifier.weight(1f))
                                StatCell("Мин.", minV?.let(kind.format) ?: "—", Modifier.weight(1f))
                                StatCell("Макс.", maxV?.let(kind.format) ?: "—", Modifier.weight(1f))
                            }
                        }
                    }
                }

                // Intraday stress curve for the currently viewed / scrubbed day
                if (kind == MetricKind.STRESS && shownDaySummary != null && shownIntradayStress.count { it != null } >= 2) {
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            WhoopSectionHeader(
                                title = "В течение дня",
                                trailing = TaktFormatters.russianDateShort(shownDaySummary.dateIso)
                            )
                            TaktBlock(padding = 14.dp) {
                                WhoopStressMonitorCanvas(
                                    points = shownIntradayStress,
                                    currentStress = shownDaySummary.stressScore0To3,
                                    startEpochSec = shownDaySummary.sleepEndEpochSec
                                )
                                if (shownDaySummary.sleepEndEpochSec > 0L) {
                                    val fmt = java.time.format.DateTimeFormatter.ofPattern("HH:mm")
                                    val zone = java.time.ZoneId.systemDefault()
                                    val startLabel = runCatching {
                                        java.time.Instant.ofEpochSecond(shownDaySummary.sleepEndEpochSec).atZone(zone).format(fmt)
                                    }.getOrNull()
                                    val endSec = shownDaySummary.sleepEndEpochSec + (shownIntradayStress.size - 1).coerceAtLeast(0) * 900L
                                    val endLabel = runCatching {
                                        java.time.Instant.ofEpochSecond(endSec).atZone(zone).format(fmt)
                                    }.getOrNull()
                                    if (startLabel != null && endLabel != null) {
                                        Spacer(Modifier.height(8.dp))
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(end = 28.dp),
                                            horizontalArrangement = Arrangement.SpaceBetween
                                        ) {
                                            Text(startLabel, style = MaterialTheme.typography.labelSmall, color = TaktColors.TextTertiary)
                                            Text(endLabel, style = MaterialTheme.typography.labelSmall, color = TaktColors.TextTertiary)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // Sibling metrics of the same group
                if (siblings.size > 1) {
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            WhoopSectionHeader(title = kind.group.titleRu)
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                siblings.forEach { s ->
                                    val sel = s == kind
                                    val v = siblingMaps[s]?.get(dates[shownIdx])
                                    TaktBlock(
                                        modifier = Modifier
                                            .heightIn(min = 48.dp)
                                            .semantics { contentDescription = s.titleRu },
                                        onClick = { kindName = s.name },
                                        padding = 10.dp,
                                        containerColor = if (sel) TaktColors.PureWhite else TaktColors.Surface
                                    ) {
                                        Text(
                                            text = s.titleRu,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = if (sel) Color.Black else TaktColors.TextSecondary
                                        )
                                        Text(
                                            text = v?.let(s::formatWithUnit) ?: "—",
                                            style = TaktNumericStyles.CompactMetric,
                                            color = if (sel) Color.Black else TaktColors.TextPrimary
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StatCell(label: String, value: String, modifier: Modifier = Modifier) {
    Column(modifier = modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, style = TaktNumericStyles.RailMetric, color = TaktColors.TextPrimary, maxLines = 1)
        Spacer(Modifier.height(2.dp))
        Text(label, style = MaterialTheme.typography.labelSmall, color = TaktColors.TextSecondary, maxLines = 1)
    }
}

/** Standard daily bar chart (zone-coloured bars, dashed mean, hold-to-scrub). Reused by inline trend cards. */
@Composable
fun MetricBarChart(
    kind: MetricKind,
    dates: List<String>,
    values: List<Double?>,
    average: Double?,
    modifier: Modifier = Modifier,
    height: androidx.compose.ui.unit.Dp = 220.dp,
    onScrub: (Int?) -> Unit = {}
) {
    val count = values.size.coerceAtLeast(1)
    val present = values.filterNotNull()
    val lo: Double
    val hi: Double
    run {
        val dMin = present.minOrNull() ?: 0.0
        val dMax = present.maxOrNull() ?: 1.0
        val range = (dMax - dMin).takeIf { it > 0 } ?: (abs(dMax) * 0.2).coerceAtLeast(1.0)
        lo = kind.fixedMin ?: (dMin - range * 0.6).coerceAtLeast(if (dMin >= 0) 0.0 else dMin - range)
        val top = kind.fixedMax?.let { maxOf(it, dMax) } ?: (dMax + range * 0.15)
        hi = if (top > lo) top else lo + 1.0
    }

    val textMeasurer = rememberTextMeasurer()
    val axisStyle = remember {
        TextStyle(
            fontFamily = TaktFonts.GolosUi,
            fontSize = 11.sp,
            color = TaktColors.TextTertiary,
            fontFeatureSettings = "tnum"
        )
    }
    val hiLabel = remember(kind, hi) { textMeasurer.measure(kind.format(hi), style = axisStyle) }
    val midLabel = remember(kind, lo, hi) { textMeasurer.measure(kind.format((lo + hi) / 2.0), style = axisStyle) }
    val loLabel = remember(kind, lo) { textMeasurer.measure(kind.format(lo), style = axisStyle) }
    val axisWidthDp = 42.dp

    ScrubChartFrame(
        count = count,
        layout = ScrubLayout.SLOTS,
        endPad = axisWidthDp,
        label = { i ->
            "${TaktFormatters.russianDateShort(dates[i])} · ${values.getOrNull(i)?.let(kind::formatWithUnit) ?: "нет данных"}"
        },
        color = { i -> values.getOrNull(i)?.let(kind::barColor) ?: TaktColors.SurfaceElevated },
        onScrub = onScrub,
        modifier = modifier
            .fillMaxWidth()
            .height(height)
            .semantics {
                contentDescription = "${kind.titleRu} за ${values.size} дн.: " +
                    dates.indices.filter { values[it] != null }
                        .joinToString { "${TaktFormatters.russianDateShort(dates[it])} ${kind.formatWithUnit(values[it]!!)}" }
            }
    ) { selected ->
        Canvas(modifier = Modifier.fillMaxSize()) {
            val rightAxisW = axisWidthDp.toPx()
            val plotW = (size.width - rightAxisW).coerceAtLeast(1f)
            val topPad = 30.dp.toPx()
            val chartH = (size.height - topPad).coerceAtLeast(1f)
            val slotW = plotW / count
            val barW = (slotW * 0.62f).coerceAtLeast(2.dp.toPx())
            fun yOf(v: Double): Float = topPad + chartH * (1f - ((v - lo) / (hi - lo)).toFloat().coerceIn(0f, 1f))

            val axisX = plotW + 6.dp.toPx()
            listOf(0f to hiLabel, 0.5f to midLabel, 1f to loLabel).forEach { (f, measured) ->
                val y = topPad + chartH * f
                drawLine(TaktColors.ChartGrid, Offset(0f, y), Offset(plotW, y), strokeWidth = 0.75.dp.toPx())
                drawText(
                    textLayoutResult = measured,
                    topLeft = Offset(
                        x = axisX,
                        y = (y - measured.size.height / 2f).coerceIn(topPad - 4.dp.toPx(), size.height - measured.size.height)
                    )
                )
            }
            values.forEachIndexed { i, v ->
                val cx = i * slotW + slotW / 2f
                if (v == null) {
                    drawCircle(TaktColors.Hairline, radius = 1.5.dp.toPx(), center = Offset(cx, size.height - 2.dp.toPx()))
                } else {
                    val y = yOf(v).coerceAtMost(size.height - 3.dp.toPx())
                    val c = kind.barColor(v)
                    val alpha = when {
                        selected == null -> 0.9f
                        i == selected -> 1f
                        else -> 0.3f
                    }
                    drawRoundRect(
                        color = c.copy(alpha = alpha),
                        topLeft = Offset(cx - barW / 2f, y),
                        size = Size(barW, size.height - y),
                        cornerRadius = CornerRadius(3.dp.toPx(), 3.dp.toPx())
                    )
                }
            }
            if (average != null) {
                val y = yOf(average)
                drawLine(
                    color = TaktColors.TextSecondary.copy(alpha = 0.7f),
                    start = Offset(0f, y),
                    end = Offset(plotW, y),
                    strokeWidth = 1.dp.toPx(),
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 5.dp.toPx()))
                )
            }
        }
    }
}
