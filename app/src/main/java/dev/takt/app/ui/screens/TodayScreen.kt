package dev.takt.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.Forum
import androidx.compose.material.icons.rounded.TaskAlt
import androidx.compose.ui.semantics.Role
import dev.takt.app.data.CalendarRecurrence
import java.time.LocalDate
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.DirectionsBike
import androidx.compose.material.icons.automirrored.rounded.DirectionsRun
import androidx.compose.material.icons.rounded.Alarm
import androidx.compose.material.icons.rounded.FitnessCenter
import androidx.compose.material.icons.rounded.MonitorHeart
import androidx.compose.material.icons.rounded.MonitorWeight
import androidx.compose.material.icons.rounded.Pool
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.takt.app.alarm.SmartAlarmScheduler
import dev.takt.app.compute.BloodPressureAnalyzer
import dev.takt.app.compute.HealthMonitorEvaluator
import dev.takt.app.protocol.whoop.WhoopBleClient
import dev.takt.app.protocol.xiaomi.XiaomiWatchClient
import dev.takt.app.ui.TaktViewModel
import dev.takt.app.ui.components.DemoModeNoticeBar
import dev.takt.app.ui.components.HrZonesMeta
import dev.takt.app.ui.components.TaktBlock
import dev.takt.app.ui.components.TaktFormatters
import dev.takt.app.ui.components.TaktRowDivider
import dev.takt.app.ui.components.WhoopAvatarButton
import dev.takt.app.ui.components.WhoopCircularGauge
import dev.takt.app.ui.components.WhoopDatePill
import dev.takt.app.ui.components.WhoopDayRow
import dev.takt.app.ui.components.WhoopSectionHeader
import dev.takt.app.ui.components.WhoopStressMonitorCanvas
import dev.takt.app.ui.components.WhoopWearableBatteryCluster
import dev.takt.app.ui.components.stressZoneColor
import dev.takt.app.ui.components.vitalStatusColor
import dev.takt.app.ui.theme.TaktColors
import dev.takt.app.ui.theme.TaktNumericStyles
import java.util.Locale

/**
 * Home: three dials, health vitals, stress curve, and a short list of today's things.
 * Numbers lead; no prose.
 */
@Suppress("UNUSED_PARAMETER")
@Composable
fun TodayScreen(
    vm: TaktViewModel,
    onOpenRecovery: () -> Unit,
    onOpenSleep: () -> Unit,
    onOpenWorkouts: () -> Unit,
    onOpenWorkoutDetail: (Long) -> Unit,
    onOpenPressure: () -> Unit,
    onOpenWeight: () -> Unit,
    onOpenCalendar: () -> Unit,
    onOpenHabits: () -> Unit,
    onOpenDaySummary: () -> Unit,
    onOpenCoach: () -> Unit,
    onOpenMetric: (MetricKind, String?) -> Unit,
    onOpenDevices: () -> Unit
) {
    val recentDays by vm.recentDays.collectAsStateWithLifecycle()
    val workouts by vm.workouts.collectAsStateWithLifecycle()
    val latestBody by vm.latestBody.collectAsStateWithLifecycle()
    val bpHistory by vm.bpHistory.collectAsStateWithLifecycle()
    val latestBp = remember(bpHistory) { BloodPressureAnalyzer.authoritativeSessions(bpHistory).firstOrNull() }
    val unifiedAlarms by vm.unifiedAlarms.collectAsStateWithLifecycle()
    val nextAlarm = remember(unifiedAlarms) { SmartAlarmScheduler.computeNextOccurrence(unifiedAlarms) }
    val whoop by vm.whoopStatus.collectAsStateWithLifecycle()
    val redmi by vm.redmiStatus.collectAsStateWithLifecycle()
    val calendarTasks by vm.calendarTasks.collectAsStateWithLifecycle()
    val habits by vm.habits.collectAsStateWithLifecycle()
    val todayHabitLogs by vm.todayHabitLogs.collectAsStateWithLifecycle()
    val journalEntries by vm.journalEntries.collectAsStateWithLifecycle()
    val todayIso = remember { LocalDate.now().toString() }
    val todayTasks = remember(calendarTasks) { CalendarRecurrence.onDate(calendarTasks, LocalDate.now()) }

    var dayOffset by remember { mutableIntStateOf(0) }
    val safeIndex = dayOffset.coerceIn(0, (recentDays.size - 1).coerceAtLeast(0))
    val daily = recentDays.getOrNull(safeIndex)
    val dayWorkouts = remember(daily, workouts) {
        if (daily == null) emptyList()
        else workouts.filter { it.dateIso == daily.dateIso }
    }
    val healthReport = remember(daily, recentDays) {
        HealthMonitorEvaluator.evaluate(daily, recentDays)
    }
    val stressPoints = remember(daily?.stressSeriesCsv) {
        HrZonesMeta.parseNullableFloatSeriesCsv(daily?.stressSeriesCsv ?: "")
    }

    val hasNightRecovery = daily != null && daily.recoveryStatus != "NO_NIGHT_DATA" && daily.recoveryPct > 0
    val recPct = if (hasNightRecovery) daily!!.recoveryPct else 0
    val recColor = when {
        !hasNightRecovery -> TaktColors.SleepBlue
        recPct >= 67 -> TaktColors.RecoveryGreen
        recPct >= 34 -> TaktColors.RecoveryYellow
        else -> TaktColors.RecoveryRed
    }

    val whoopConnected = whoop.state == WhoopBleClient.ConnectionState.CONNECTED ||
        whoop.state == WhoopBleClient.ConnectionState.SYNCING
    val redmiConnected = redmi.state == XiaomiWatchClient.ConnectionState.CONNECTED ||
        redmi.state == XiaomiWatchClient.ConnectionState.SYNCING

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(TaktColors.Background)
            .statusBarsPadding(),
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(24.dp)
    ) {
        // Header: settings · date · wearables
        item {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    WhoopAvatarButton(onClick = onOpenDevices)
                    WhoopDatePill(
                        dateIso = daily?.dateIso,
                        canPrev = safeIndex < recentDays.lastIndex,
                        canNext = safeIndex > 0,
                        onPrev = { dayOffset = safeIndex + 1 },
                        onNext = { dayOffset = safeIndex - 1 },
                        onToday = { dayOffset = 0 },
                        animLabel = "todayDateLabel"
                    )
                    WhoopWearableBatteryCluster(
                        whoopBatteryPct = whoop.batteryPct,
                        whoopActive = whoopConnected,
                        redmiBatteryPct = redmi.batteryPct,
                        redmiActive = redmiConnected,
                        redmiNeedsKey = !redmiConnected && redmi.errorMessage?.contains("ключ", ignoreCase = true) == true,
                        onClick = onOpenDevices
                    )
                }
                if (whoop.state == WhoopBleClient.ConnectionState.SYNCING) {
                    val pct = whoop.syncProgressPct?.takeIf { it in 1..99 }?.let { " · $it%" }.orEmpty()
                    Text(
                        text = "Синхронизация$pct",
                        style = MaterialTheme.typography.labelSmall,
                        color = TaktColors.TextSecondary,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }

        if (daily?.isDemo == true || (daily == null && !whoopConnected)) {
            item {
                DemoModeNoticeBar(
                    isDemo = daily?.isDemo == true,
                    onConnectDevices = onOpenDevices
                )
            }
        }

        // Three dials
        item {
            val d = daily
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.Bottom
            ) {
                val hasSleepData = d != null && d.recoveryStatus != "NO_NIGHT_DATA" && d.sleepTotalMin > 0
                WhoopCircularGauge(
                    valueText = if (hasSleepData) "${d!!.sleepPerformancePct}" else "—",
                    valueSuffix = if (hasSleepData) "%" else null,
                    label = "Сон",
                    progress0To1 = if (hasSleepData) (d!!.sleepPerformancePct / 100f) else 0f,
                    arcColor = TaktColors.SleepBlue,
                    size = 90.dp,
                    strokeWidth = 4.5.dp,
                    valueFontSize = 23.sp,
                    subLabel = if (hasSleepData) TaktFormatters.durationHm(d!!.sleepTotalMin) else null,
                    modifier = Modifier.weight(1f),
                    onClick = onOpenSleep
                )
                WhoopCircularGauge(
                    valueText = if (hasNightRecovery) "${daily!!.recoveryPct}" else "—",
                    valueSuffix = if (hasNightRecovery) "%" else null,
                    label = "Восстан.",
                    progress0To1 = recPct / 100f,
                    arcColor = recColor,
                    size = 114.dp,
                    strokeWidth = 5.5.dp,
                    valueFontSize = 32.sp,
                    modifier = Modifier.weight(1.25f),
                    onClick = onOpenRecovery
                )
                WhoopCircularGauge(
                    valueText = d?.let { String.format(Locale.US, "%.1f", it.strainScore) } ?: "—",
                    label = "Нагрузка",
                    progress0To1 = ((d?.strainScore ?: 0.0) / 21.0).toFloat(),
                    arcColor = TaktColors.StrainBlue,
                    size = 90.dp,
                    strokeWidth = 4.5.dp,
                    valueFontSize = 23.sp,
                    modifier = Modifier.weight(1f),
                    onClick = { onOpenMetric(MetricKind.STRAIN, d?.dateIso) }
                )
            }
        }

        // Health vitals
        item {
            val outOfRange = healthReport.measuredCount - healthReport.inRangeCount
            val statusText = if (healthReport.measuredCount == 0) null
            else "${healthReport.inRangeCount}/${healthReport.measuredCount}"
            val statusColor = when {
                outOfRange == 0 -> TaktColors.RecoveryGreen
                outOfRange <= 2 -> TaktColors.RecoveryYellow
                else -> TaktColors.AlertRed
            }

            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                WhoopSectionHeader(
                    title = "Здоровье",
                    trailing = statusText,
                    trailingColor = statusColor
                )
                TaktBlock(padding = 0.dp) {
                    val isLargeFont = LocalDensity.current.fontScale > 1.15f
                    val rows = if (isLargeFont) {
                        listOf(healthReport.vitals.take(3), healthReport.vitals.drop(3))
                    } else {
                        listOf(healthReport.vitals)
                    }
                    rows.forEachIndexed { rowIdx, rowVitals ->
                        if (rowIdx > 0) TaktRowDivider(inset = 8.dp)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(IntrinsicSize.Min)
                                .heightIn(min = 72.dp)
                                .padding(horizontal = 4.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            rowVitals.forEachIndexed { idx, v ->
                                if (idx > 0) RailVerticalDivider()
                                val metric = MetricKind.fromVitalKey(v.key)
                                HealthRailCell(
                                    v,
                                    Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable(role = Role.Button) {
                                            if (metric != null) onOpenMetric(metric, daily?.dateIso) else onOpenRecovery()
                                        }
                                )
                            }
                        }
                    }
                }
            }
        }

        // Stress
        item {
            val d = daily
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(role = Role.Button) { onOpenMetric(MetricKind.STRESS, d?.dateIso) },
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val validStress = d?.takeIf { it.stressLevelRu != "Нет данных" && it.stressLevelRu != "Импорт" }
                    WhoopSectionHeader(
                        title = "Стресс",
                        trailing = validStress?.let { String.format(Locale.US, "ср. %.1f", it.stressScore0To3) },
                        trailingColor = validStress?.let { stressZoneColor(it.stressScore0To3.toFloat()) } ?: TaktColors.TextSecondary,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(4.dp))
                    Icon(
                        imageVector = Icons.Rounded.ChevronRight,
                        contentDescription = "График стресса за 30 дней",
                        tint = TaktColors.TextTertiary,
                        modifier = Modifier.size(16.dp)
                    )
                }
                TaktBlock(padding = 14.dp, onClick = { onOpenMetric(MetricKind.STRESS, d?.dateIso) }) {
                    WhoopStressMonitorCanvas(
                        points = stressPoints,
                        currentStress = d?.stressScore0To3,
                        startEpochSec = d?.sleepEndEpochSec ?: 0L
                    )
                    if (stressPoints.count { it != null } >= 2 && d != null && d.sleepEndEpochSec > 0L) {
                        val fmt = java.time.format.DateTimeFormatter.ofPattern("HH:mm")
                        val zone = java.time.ZoneId.systemDefault()
                        val startLabel = runCatching {
                            java.time.Instant.ofEpochSecond(d.sleepEndEpochSec).atZone(zone).format(fmt)
                        }.getOrNull()
                        val endEpochSec = d.sleepEndEpochSec + (stressPoints.size - 1).coerceAtLeast(0) * 900L
                        val isLiveNow = d.dateIso == java.time.LocalDate.now(zone).toString() &&
                            kotlin.math.abs(java.time.Instant.now().epochSecond - endEpochSec) <= 25 * 60L
                        val endLabel = if (isLiveNow) {
                            "Сейчас"
                        } else {
                            runCatching {
                                java.time.Instant.ofEpochSecond(endEpochSec).atZone(zone).format(fmt)
                            }.getOrNull()
                        }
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

        // Today: workouts, alarm, pressure, weight
        item {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                WhoopSectionHeader(title = "Сегодня")
                TaktBlock(padding = 0.dp) {
                    dayWorkouts.forEach { w ->
                        WhoopDayRow(
                            icon = when {
                                w.sportKind.contains("SWIM") -> Icons.Rounded.Pool
                                w.sportKind.contains("CYCLING") -> Icons.AutoMirrored.Rounded.DirectionsBike
                                w.sportKind.contains("RUN") || w.sportKind == "TREADMILL" -> Icons.AutoMirrored.Rounded.DirectionsRun
                                else -> Icons.Rounded.FitnessCenter
                            },
                            iconTint = TaktColors.StrainBlue,
                            title = w.sportTitleRu,
                            subtitle = if (w.distanceMeters > 0) TaktFormatters.distanceKm(w.distanceMeters) else null,
                            trailingValue = String.format(Locale.US, "%.1f", w.strainImpact),
                            trailingColor = TaktColors.StrainBlue,
                            showChevron = true,
                            onClick = { onOpenWorkoutDetail(w.id) }
                        )
                        TaktRowDivider()
                    }

                    run {
                        val active = nextAlarm?.alarm
                        val trailingTime = active?.let { a ->
                            if (a.smartEnabled) {
                                val (sh, sm) = a.windowStartHourMinute()
                                "${TaktFormatters.timeHm(sh, sm)}–${TaktFormatters.timeHm(a.hour, a.minute)}"
                            } else {
                                TaktFormatters.timeHm(a.hour, a.minute)
                            }
                        }
                        WhoopDayRow(
                            icon = Icons.Rounded.Alarm,
                            iconTint = if (active != null) TaktColors.RecoveryGreen else TaktColors.TextTertiary,
                            title = "Будильник",
                            trailingValue = trailingTime,
                            trailingCompactLabel = if (active == null) "ВЫКЛ" else null,
                            trailingColor = if (active != null) TaktColors.PureWhite else TaktColors.TextSecondary,
                            showChevron = true,
                            onClick = onOpenSleep
                        )
                        TaktRowDivider()
                    }

                    WhoopDayRow(
                        icon = Icons.Rounded.MonitorHeart,
                        iconTint = latestBp?.let { bpReadingColor(it.sysMmHg, it.diaMmHg) } ?: TaktColors.TextSecondary,
                        title = "Давление",
                        trailingValue = latestBp?.let { "${it.sysMmHg}/${it.diaMmHg}" } ?: "—",
                        trailingColor = latestBp?.let { bpReadingColor(it.sysMmHg, it.diaMmHg) } ?: TaktColors.TextTertiary,
                        showChevron = true,
                        onClick = onOpenPressure
                    )
                    TaktRowDivider()
                    WhoopDayRow(
                        icon = Icons.Rounded.MonitorWeight,
                        iconTint = TaktColors.TextSecondary,
                        title = "Вес",
                        trailingValue = latestBody?.let { String.format(Locale.US, "%.1f", it.weightKg) } ?: "—",
                        trailingColor = if (latestBody != null) TaktColors.PureWhite else TaktColors.TextTertiary,
                        showChevron = true,
                        onClick = onOpenWeight
                    )
                }
            }
        }

        // Former «Дневник» sections
        item {
            val openToday = todayTasks.count { !it.completed }
            val habitsDone = todayHabitLogs.count { it.completed && habits.any { h -> h.key == it.habitKey } }
            val hasSummary = journalEntries.any { it.dateIso == todayIso }
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                WhoopSectionHeader(title = "Дневник")
                TaktBlock(padding = 0.dp) {
                    WhoopDayRow(
                        icon = Icons.Rounded.CalendarMonth,
                        iconTint = TaktColors.StrainBlue,
                        title = "Календарь",
                        subtitle = todayTasks.firstOrNull { !it.completed }?.task?.title,
                        trailingValue = if (todayTasks.isNotEmpty()) "$openToday" else null,
                        trailingCompactLabel = if (todayTasks.isEmpty()) "НЕТ ЗАДАЧ" else null,
                        trailingColor = if (openToday > 0) TaktColors.PureWhite else TaktColors.TextSecondary,
                        showChevron = true,
                        onClick = onOpenCalendar
                    )
                    TaktRowDivider()
                    WhoopDayRow(
                        icon = Icons.Rounded.TaskAlt,
                        iconTint = TaktColors.RecoveryGreen,
                        title = "Привычки",
                        trailingValue = if (habits.isNotEmpty()) "$habitsDone/${habits.size}" else null,
                        trailingColor = if (habits.isNotEmpty() && habitsDone == habits.size) TaktColors.RecoveryGreen else TaktColors.PureWhite,
                        showChevron = true,
                        onClick = onOpenHabits
                    )
                    TaktRowDivider()
                    WhoopDayRow(
                        icon = Icons.Rounded.EditNote,
                        iconTint = TaktColors.RecoveryYellow,
                        title = "Итог дня",
                        trailingCompactLabel = if (hasSummary) "ЗАПИСАН" else null,
                        trailingColor = TaktColors.TextSecondary,
                        showChevron = true,
                        onClick = onOpenDaySummary
                    )
                    TaktRowDivider()
                    WhoopDayRow(
                        icon = Icons.Rounded.Forum,
                        iconTint = TaktColors.SleepRem,
                        title = "Коуч",
                        showChevron = true,
                        onClick = onOpenCoach
                    )
                }
            }
        }
    }
}

@Composable
private fun HealthRailCell(
    vital: HealthMonitorEvaluator.VitalAssessment,
    modifier: Modifier = Modifier
) {
    val displayVal = when {
        vital.valueText == "—" -> "—"
        vital.key == "temp" -> "${vital.valueText}°"
        vital.key == "spo2" -> "${vital.valueText}%"
        else -> vital.valueText
    }
    Column(
        modifier = modifier
            .padding(horizontal = 2.dp)
            .semantics(mergeDescendants = true) {
                contentDescription = "${vital.labelRu}: ${vital.valueText} ${vital.unitRu}, ${vital.deltaText ?: "нет базы"}"
            },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            text = displayVal,
            style = TaktNumericStyles.RailMetric,
            color = TaktColors.TextPrimary,
            textAlign = TextAlign.Center,
            maxLines = 1
        )
        Spacer(Modifier.height(4.dp))
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(5.dp)
                    .clip(CircleShape)
                    .background(vitalStatusColor(vital.status))
            )
            Text(
                text = vital.labelRu,
                style = MaterialTheme.typography.labelSmall,
                color = TaktColors.TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun RailVerticalDivider() {
    Box(
        modifier = Modifier
            .width(0.75.dp)
            .fillMaxHeight(0.65f)
            .background(TaktColors.Hairline)
    )
}
