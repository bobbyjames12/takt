package dev.takt.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material.icons.rounded.Vibration
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.takt.app.alarm.SmartAlarmEngine
import dev.takt.app.alarm.SmartAlarmScheduler
import dev.takt.app.data.TaktRepository
import dev.takt.app.data.db.UnifiedAlarmEntity
import dev.takt.app.protocol.whoop.WhoopBleClient
import dev.takt.app.ui.TaktViewModel
import dev.takt.app.ui.components.AnimatedMetricBar
import dev.takt.app.ui.components.DemoModeNoticeBar
import dev.takt.app.ui.components.SleepHypnogramCanvas
import dev.takt.app.ui.components.TaktBlock
import dev.takt.app.ui.components.TaktFormatters
import dev.takt.app.ui.components.TaktRowDivider
import dev.takt.app.ui.components.UnifiedAlarmEditorDialog
import dev.takt.app.ui.components.UnifiedAlarmRow
import dev.takt.app.ui.components.WhoopAtmosphericSurface
import dev.takt.app.ui.components.WhoopCircularGauge
import dev.takt.app.ui.components.WhoopDatePill
import dev.takt.app.ui.components.WhoopSectionHeader
import dev.takt.app.ui.components.WhoopSegmentedTrack
import dev.takt.app.ui.theme.TaktColors
import dev.takt.app.ui.theme.TaktNumericStyles
import kotlinx.serialization.json.Json
import kotlin.math.roundToInt

private val sharedSleepJson = Json { ignoreUnknownKeys = true }

private enum class SleepPlannerGoal(val pctRu: String, val factor: Double) {
    PEAK("100%", 1.0),
    PERFORM("85%", 0.85),
    GET_BY("70%", 0.70)
}

/**
 * Sleep drill-down: night switcher, sleep performance dial + key numbers,
 * hypnogram with stage durations, and smart alarm controls.
 */
@Composable
fun SleepScreen(
    vm: TaktViewModel,
    onBack: () -> Unit,
    onOpenMetric: (MetricKind, String?) -> Unit,
    onOpenDevices: () -> Unit
) {
    val recentDays by vm.recentDays.collectAsStateWithLifecycle()
    val unifiedAlarms by vm.unifiedAlarms.collectAsStateWithLifecycle()
    val liveAlarm by vm.liveAlarmStatus.collectAsStateWithLifecycle()
    val whoop by vm.whoopStatus.collectAsStateWithLifecycle()
    val sleepEndedToday by vm.sleepEndedToday.collectAsStateWithLifecycle()

    var dayOffset by remember { mutableIntStateOf(0) }
    val safeIndex = dayOffset.coerceIn(0, (recentDays.size - 1).coerceAtLeast(0))
    val daily = recentDays.getOrNull(safeIndex)
    var plannerGoal by remember { mutableStateOf(SleepPlannerGoal.PEAK) }
    var editingAlarm by remember { mutableStateOf<UnifiedAlarmEntity?>(null) }
    var showCreateAlarm by remember { mutableStateOf(false) }

    val whoopConnected = whoop.state == WhoopBleClient.ConnectionState.CONNECTED ||
        whoop.state == WhoopBleClient.ConnectionState.SYNCING

    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    WhoopAtmosphericSurface(
        tintColor = TaktColors.SleepBlue,
        intensity = 0.14f,
        modifier = Modifier.fillMaxSize()
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding(),
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 28.dp + navBottom),
            verticalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            // Header: back + night switcher
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = onBack, modifier = Modifier.size(48.dp)) {
                        Icon(
                            Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = "Назад",
                            tint = TaktColors.TextPrimary
                        )
                    }

                    WhoopDatePill(
                        dateIso = daily?.dateIso,
                        canPrev = safeIndex < recentDays.lastIndex,
                        canNext = safeIndex > 0,
                        onPrev = { dayOffset = safeIndex + 1 },
                        onNext = { dayOffset = safeIndex - 1 },
                        onToday = { dayOffset = 0 },
                        prevDescription = "Предыдущая ночь",
                        nextDescription = "Следующая ночь",
                        animLabel = "sleepDateLabel"
                    )

                    Spacer(Modifier.size(48.dp))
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

            // Sleep performance dial + key numbers
            item {
                val d = daily
                val hasSleep = d != null && d.recoveryStatus != "NO_NIGHT_DATA" && d.sleepTotalMin > 0
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    WhoopCircularGauge(
                        valueText = if (hasSleep) "${d!!.sleepPerformancePct}" else "—",
                        valueSuffix = if (hasSleep) "%" else null,
                        label = "Сон",
                        progress0To1 = if (hasSleep) (d!!.sleepPerformancePct / 100f) else 0f,
                        arcColor = TaktColors.SleepBlue,
                        size = 114.dp,
                        strokeWidth = 5.5.dp,
                        valueFontSize = 32.sp,
                        subLabel = if (hasSleep) TaktFormatters.durationHm(d!!.sleepTotalMin) else null,
                        subLabelColor = TaktColors.SleepBlue,
                        showInnerHairline = true,
                        onClick = { onOpenMetric(MetricKind.SLEEP_PERF, d?.dateIso) }
                    )
                    Spacer(Modifier.width(18.dp))
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        val openM: (MetricKind) -> Unit = { onOpenMetric(it, d?.dateIso) }
                        SleepHeroLine("Длительность", if (hasSleep) TaktFormatters.durationHm(d!!.sleepTotalMin) else "—") { openM(MetricKind.SLEEP_TOTAL) }
                        SleepHeroLine("Потребность", d?.let { TaktFormatters.durationHm(it.sleepNeedMin) } ?: "—") { openM(MetricKind.SLEEP_NEED) }
                        SleepHeroLine("Эффективность", if (hasSleep) "${d!!.sleepEfficiencyPct}%" else "—") { openM(MetricKind.SLEEP_EFF) }
                        SleepHeroLine(
                            "Долг",
                            if (hasSleep) (if (d!!.sleepDebtMin == 0) "0м" else TaktFormatters.durationHm(d.sleepDebtMin)) else "—"
                        ) { openM(MetricKind.SLEEP_DEBT) }
                        if ((d?.napMin ?: 0) > 0) {
                            SleepHeroLine("Дневной сон", TaktFormatters.durationHm(d!!.napMin)) { openM(MetricKind.NAP) }
                        }
                    }
                }
            }

            // End sleep / still sleeping (today only)
            if (safeIndex == 0) {
                item {
                    TaktBlock(
                        onClick = { if (sleepEndedToday) vm.resumeSleepToday() else vm.endSleepNow() },
                        containerColor = if (sleepEndedToday) TaktColors.Surface else TaktColors.SurfaceElevated,
                        padding = 14.dp
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = if (sleepEndedToday) "Сон завершён" else "Завершить сон",
                                style = MaterialTheme.typography.titleSmall,
                                color = if (sleepEndedToday) TaktColors.RecoveryGreen else TaktColors.PureWhite,
                                modifier = Modifier.weight(1f)
                            )
                            if (sleepEndedToday) {
                                Spacer(Modifier.width(12.dp))
                                Text(
                                    text = "Ещё сплю",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = TaktColors.SleepBlue
                                )
                            }
                        }
                    }
                }
            }

            // Hypnogram + stage durations
            item {
                val d = daily
                val blocks = remember(d?.hypnogramJson) {
                    if (d == null) emptyList()
                    else runCatching { sharedSleepJson.decodeFromString<List<TaktRepository.HypnoBlock>>(d.hypnogramJson) }
                        .getOrDefault(emptyList())
                }
                val totalBed = ((d?.sleepTotalMin ?: 0) + (d?.awakeMin ?: 0)).coerceAtLeast(1)
                val stagePcts = remember(d?.deepMin, d?.remMin, d?.lightMin, d?.awakeMin) {
                    TaktFormatters.percentagesSumTo100(
                        intArrayOf(d?.deepMin ?: 0, d?.remMin ?: 0, d?.lightMin ?: 0, d?.awakeMin ?: 0)
                    )
                }

                val lowStageConf = d?.sleepStageConfidence != null && d.sleepStageConfidence < 0.55
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    WhoopSectionHeader(
                        title = "Фазы",
                        trailing = if (lowStageConf) "Ориентировочно" else null,
                        trailingColor = TaktColors.TextTertiary
                    )
                    TaktBlock(padding = 16.dp) {
                        SleepHypnogramCanvas(blocks = blocks, startEpochSec = d?.sleepStartEpochSec ?: 0L)
                        Spacer(Modifier.height(14.dp))
                        StageBarRow("Глубокий", d?.deepMin ?: 0, totalBed, stagePcts[0], TaktColors.SleepDeep) { onOpenMetric(MetricKind.SLEEP_DEEP, d?.dateIso) }
                        StageBarRow("REM", d?.remMin ?: 0, totalBed, stagePcts[1], TaktColors.SleepRem) { onOpenMetric(MetricKind.SLEEP_REM, d?.dateIso) }
                        StageBarRow("Лёгкий", d?.lightMin ?: 0, totalBed, stagePcts[2], TaktColors.SleepLight) { onOpenMetric(MetricKind.SLEEP_LIGHT, d?.dateIso) }
                        StageBarRow("Бодрствование", d?.awakeMin ?: 0, totalBed, stagePcts[3], TaktColors.SleepAwake) { onOpenMetric(MetricKind.SLEEP_AWAKE, d?.dateIso) }
                    }
                }
            }

            // Unified alarms (ТАКТ ↔ Redmi Watch 6 Lite ↔ WHOOP 5.0 MG) + sleep planner
            item {
                val nextOcc = remember(unifiedAlarms) { SmartAlarmScheduler.computeNextOccurrence(unifiedAlarms) }
                val baseNeed = daily?.sleepNeedMin ?: 465
                val targetSleepMin = (baseNeed * plannerGoal.factor).roundToInt()
                val wakeTotalMin = nextOcc?.let { it.alarm.hour * 60 + it.alarm.minute } ?: (7 * 60 + 30)
                val bedtimeMin = ((wakeTotalMin - targetSleepMin - 15) % 1440 + 1440) % 1440
                val bedH = bedtimeMin / 60
                val bedM = bedtimeMin % 60

                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        WhoopSectionHeader(
                            title = "Будильники",
                            trailing = "Отбой ${TaktFormatters.timeHm(bedH, bedM)}",
                            trailingColor = TaktColors.SleepBlue,
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(onClick = { showCreateAlarm = true }) {
                            Icon(
                                imageVector = Icons.Rounded.Add,
                                contentDescription = "Добавить будильник",
                                tint = TaktColors.PureWhite
                            )
                        }
                    }

                    TaktBlock(padding = 0.dp) {
                        if (liveAlarm.state == SmartAlarmEngine.AlarmState.RINGING) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(16.dp)
                            ) {
                                Button(
                                    onClick = { vm.dismissRingingAlarm() },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp),
                                    shape = RoundedCornerShape(10.dp),
                                    colors = ButtonDefaults.buttonColors(containerColor = TaktColors.AlertRed)
                                ) {
                                    Text("Выключить будильник", style = MaterialTheme.typography.labelLarge)
                                }
                            }
                            TaktRowDivider()
                        }

                        // Planner goal
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Цель",
                                style = MaterialTheme.typography.bodyMedium,
                                color = TaktColors.TextPrimary
                            )
                            Spacer(Modifier.width(16.dp))
                            WhoopSegmentedTrack(
                                options = SleepPlannerGoal.entries,
                                selected = plannerGoal,
                                onSelect = { plannerGoal = it },
                                modifier = Modifier.weight(1f)
                            ) { goal, selected ->
                                Text(
                                    text = goal.pctRu,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                    color = if (selected) TaktColors.PureWhite else TaktColors.TextSecondary,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }

                        TaktRowDivider()

                        if (unifiedAlarms.isEmpty()) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable(role = Role.Button) { showCreateAlarm = true }
                                    .padding(horizontal = 16.dp, vertical = 18.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "Нет будильников",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = TaktColors.TextSecondary
                                )
                                Text(
                                    text = "Добавить",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = TaktColors.SleepBlue
                                )
                            }
                        } else {
                            unifiedAlarms.forEachIndexed { idx, itemAlarm ->
                                if (idx > 0) TaktRowDivider()
                                UnifiedAlarmRow(
                                    alarm = itemAlarm,
                                    onClick = { editingAlarm = itemAlarm },
                                    onToggle = { vm.toggleUnifiedAlarm(itemAlarm, it) }
                                )
                            }
                        }

                        TaktRowDivider()

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Button(
                                onClick = { vm.testWhoopHaptics() },
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp),
                                shape = RoundedCornerShape(10.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = TaktColors.SurfaceElevated,
                                    contentColor = TaktColors.TextPrimary
                                )
                            ) {
                                Icon(Icons.Rounded.Vibration, contentDescription = null, modifier = Modifier.size(17.dp))
                                Spacer(Modifier.width(8.dp))
                                Text("Тест вибрации", style = MaterialTheme.typography.labelLarge)
                            }
                        }
                    }
                }
            }
        }
    }

    if (showCreateAlarm || editingAlarm != null) {
        UnifiedAlarmEditorDialog(
            initial = editingAlarm,
            onSave = { vm.saveUnifiedAlarm(it) },
            onDelete = { id -> vm.deleteUnifiedAlarm(id) },
            onDismiss = {
                showCreateAlarm = false
                editingAlarm = null
            }
        )
    }
}

@Composable
private fun SleepHeroLine(label: String, value: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 32.dp)
            .clip(RoundedCornerShape(6.dp))
            .clickable(role = Role.Button, onClick = onClick),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Bottom
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = TaktColors.TextSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = value,
            style = TaktNumericStyles.RailMetric,
            color = TaktColors.TextPrimary,
            maxLines = 1,
            softWrap = false,
            textAlign = TextAlign.End
        )
    }
}

@Composable
private fun StageBarRow(label: String, minutes: Int, totalMin: Int, pct: Int, color: Color, onClick: () -> Unit) {
    val frac = (minutes.toFloat() / totalMin.toFloat()).coerceIn(0f, 1f)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(6.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(vertical = 5.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Bottom
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f)
            ) {
                Box(Modifier.size(6.dp).clip(CircleShape).background(color))
                Text(label, style = MaterialTheme.typography.bodySmall, color = TaktColors.TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.width(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.Bottom) {
                Text(
                    TaktFormatters.durationHm(minutes),
                    style = MaterialTheme.typography.bodySmall,
                    color = TaktColors.TextSecondary,
                    maxLines = 1,
                    softWrap = false,
                    textAlign = TextAlign.End,
                    modifier = Modifier.widthIn(min = 50.dp)
                )
                Text(
                    text = "$pct%",
                    style = TaktNumericStyles.CompactMetric,
                    color = TaktColors.PureWhite,
                    maxLines = 1,
                    softWrap = false,
                    textAlign = TextAlign.End,
                    modifier = Modifier.widthIn(min = 38.dp)
                )
            }
        }
        Spacer(Modifier.height(5.dp))
        AnimatedMetricBar(
            fraction = if (minutes > 0) frac.coerceAtLeast(0.02f) else 0f,
            color = color
        )
    }
}

@Composable
private fun AlarmSwitchRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = TaktColors.TextPrimary,
            modifier = Modifier.weight(1f)
        )
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color.Black,
                checkedTrackColor = TaktColors.RecoveryGreen,
                uncheckedTrackColor = TaktColors.SurfaceElevated
            )
        )
    }
}

@Composable
private fun TimeStepperRow(
    label: String,
    hour: Int,
    minute: Int,
    onAdjust: (Int) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = TaktColors.TextPrimary,
            modifier = Modifier.weight(1f)
        )
        Spacer(Modifier.width(12.dp))
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .background(TaktColors.SurfaceElevated)
                    .clickable(role = Role.Button) { onAdjust(-5) },
                contentAlignment = Alignment.Center
            ) {
                Icon(Icons.Rounded.Remove, contentDescription = "$label: −5 минут", tint = TaktColors.TextPrimary, modifier = Modifier.size(18.dp))
            }
            Text(
                text = TaktFormatters.timeHm(hour, minute),
                style = TaktNumericStyles.DialSecondary,
                color = TaktColors.PureWhite
            )
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .background(TaktColors.SurfaceElevated)
                    .clickable(role = Role.Button) { onAdjust(5) },
                contentAlignment = Alignment.Center
            ) {
                Icon(Icons.Rounded.Add, contentDescription = "$label: +5 минут", tint = TaktColors.TextPrimary, modifier = Modifier.size(18.dp))
            }
        }
    }
}

private fun shiftTime(hour: Int, minute: Int, deltaMin: Int): Pair<Int, Int> {
    val total = ((hour * 60 + minute + deltaMin) % 1440 + 1440) % 1440
    return (total / 60) to (total % 60)
}
