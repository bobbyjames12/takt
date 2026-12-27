package dev.takt.app.ui.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.ui.semantics.Role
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.MonitorHeart
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.takt.app.compute.HealthMonitorEvaluator
import dev.takt.app.data.db.DailySummaryEntity
import dev.takt.app.protocol.whoop.WhoopBleClient
import dev.takt.app.ui.TaktViewModel
import dev.takt.app.ui.components.ScrubChartFrame
import dev.takt.app.ui.components.ScrubLayout
import dev.takt.app.ui.components.TaktBlock
import dev.takt.app.ui.components.TaktFormatters
import dev.takt.app.ui.components.TaktRowDivider
import dev.takt.app.ui.components.WhoopAtmosphericSurface
import dev.takt.app.ui.components.WhoopCircularGauge
import dev.takt.app.ui.components.WhoopDatePill
import dev.takt.app.ui.components.WhoopSectionHeader
import dev.takt.app.ui.components.vitalStatusColor
import dev.takt.app.ui.theme.TaktColors
import dev.takt.app.ui.theme.TaktNumericStyles
import kotlin.math.roundToInt

/**
 * Recovery drill-down: day switcher, recovery dial, biometric drivers vs baseline,
 * 7-day trend, and a quiet ECG action.
 */
@Suppress("UNUSED_PARAMETER")
@Composable
fun RecoveryScreen(
    vm: TaktViewModel,
    onBack: () -> Unit,
    onOpenSleep: () -> Unit,
    onOpenCoach: () -> Unit,
    onOpenMetric: (MetricKind, String?) -> Unit,
    onOpenDevices: () -> Unit
) {
    val recentDays by vm.recentDays.collectAsStateWithLifecycle()
    val whoop by vm.whoopStatus.collectAsStateWithLifecycle()

    var dayOffset by remember { mutableIntStateOf(0) }
    val safeIndex = dayOffset.coerceIn(0, (recentDays.size - 1).coerceAtLeast(0))
    val daily = recentDays.getOrNull(safeIndex)
    val healthReport = remember(daily, recentDays) {
        HealthMonitorEvaluator.evaluate(daily, recentDays)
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

    WhoopAtmosphericSurface(
        tintColor = recColor,
        intensity = 0.16f,
        modifier = Modifier.fillMaxSize()
    ) {
        val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding(),
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 28.dp + navBottom),
            verticalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            // Header: back + day switcher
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
                        animLabel = "recoveryDateLabel"
                    )

                    Spacer(Modifier.size(48.dp))
                }
            }

            // Recovery dial
            item {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                    contentAlignment = Alignment.Center
                ) {
                    WhoopCircularGauge(
                        valueText = if (hasNightRecovery) "${daily!!.recoveryPct}" else "—",
                        valueSuffix = if (hasNightRecovery) "%" else null,
                        label = "Восстановление",
                        progress0To1 = recPct / 100f,
                        arcColor = recColor,
                        size = 148.dp,
                        strokeWidth = 6.5.dp,
                        valueFontSize = 40.sp,
                        subLabel = when {
                            daily == null -> null
                            daily.recoveryStatus == "NO_NIGHT_DATA" -> "НЕТ ДАННЫХ СНА"
                            daily.recoveryStatus == "CALIBRATING" -> "${daily.recoveryLabelRu.uppercase()} · КАЛИБРОВКА"
                            else -> daily.recoveryLabelRu.uppercase()
                        },
                        subLabelColor = recColor,
                        showInnerHairline = true,
                        onClick = { onOpenMetric(MetricKind.RECOVERY, daily?.dateIso) }
                    )
                }
            }

            // Drivers vs personal baseline
            item {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    WhoopSectionHeader(
                        title = "Драйверы",
                        trailing = if (healthReport.measuredCount > 0) {
                            "${healthReport.inRangeCount}/${healthReport.measuredCount}"
                        } else null,
                        trailingColor = recColor
                    )
                    TaktBlock(padding = 0.dp) {
                        healthReport.vitals.forEachIndexed { idx, v ->
                            if (idx > 0) TaktRowDivider()
                            val dotColor = vitalStatusColor(v.status)
                            val metric = MetricKind.fromVitalKey(v.key)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .then(
                                        if (metric != null) Modifier.clickable(role = Role.Button) {
                                            onOpenMetric(metric, daily?.dateIso)
                                        } else Modifier
                                    )
                                    .padding(horizontal = 16.dp, vertical = 14.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(8.dp)
                                            .clip(CircleShape)
                                            .background(dotColor)
                                    )
                                    Column {
                                        Text(
                                            text = v.labelRu,
                                            style = MaterialTheme.typography.titleSmall,
                                            color = TaktColors.TextPrimary
                                        )
                                        v.deltaText?.let { delta ->
                                            Text(
                                                text = delta,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = if (v.status == HealthMonitorEvaluator.VitalStatus.ABOVE_RANGE ||
                                                    v.status == HealthMonitorEvaluator.VitalStatus.BELOW_RANGE
                                                ) TaktColors.RecoveryYellow else TaktColors.TextSecondary,
                                                maxLines = 1
                                            )
                                        }
                                    }
                                }
                                Row(
                                    verticalAlignment = Alignment.Bottom,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Text(
                                        text = v.valueText,
                                        style = TaktNumericStyles.DialSecondary,
                                        color = TaktColors.PureWhite
                                    )
                                    Text(
                                        text = v.unitRu,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = TaktColors.TextSecondary,
                                        modifier = Modifier.padding(bottom = 2.dp)
                                    )
                                    if (metric != null) {
                                        Icon(
                                            imageVector = Icons.Rounded.ChevronRight,
                                            contentDescription = null,
                                            tint = TaktColors.TextTertiary,
                                            modifier = Modifier
                                                .padding(start = 4.dp, bottom = 3.dp)
                                                .size(16.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 7-day recovery & HRV trend
            val trendDays = recentDays.take(7).reversed()
            if (trendDays.size >= 2) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        WhoopSectionHeader(title = "Тренд")
                        TaktBlock(padding = 16.dp, onClick = { onOpenMetric(MetricKind.RECOVERY, daily?.dateIso) }) {
                            RecoverySevenDayChart(days = trendDays, selectedDateIso = daily?.dateIso)
                        }
                    }
                }
            }

            // Quiet ECG action
            item {
                Button(
                    onClick = { if (whoopConnected) vm.startWhoopEcg() else onOpenDevices() },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp),
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = TaktColors.SurfaceElevated,
                        contentColor = TaktColors.TextPrimary
                    )
                ) {
                    Icon(Icons.Rounded.MonitorHeart, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("ЭКГ", style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}

@Composable
private fun RecoverySevenDayChart(
    days: List<DailySummaryEntity>,
    selectedDateIso: String?
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        ScrubChartFrame(
            count = days.size,
            layout = ScrubLayout.SLOTS,
            label = { i ->
                val d = days[i]
                val hrv = if (d.hrvRmssdMs > 0) " · ${d.hrvRmssdMs.roundToInt()} мс" else ""
                val hasData = d.recoveryStatus != "NO_NIGHT_DATA" && d.recoveryPct > 0
                if (hasData) "${TaktFormatters.russianDateShort(d.dateIso)} · ${d.recoveryPct}%$hrv"
                else "${TaktFormatters.russianDateShort(d.dateIso)} · нет данных"
            },
            color = { i ->
                val d = days[i]
                val hasData = d.recoveryStatus != "NO_NIGHT_DATA" && d.recoveryPct > 0
                when {
                    !hasData -> TaktColors.TextTertiary
                    d.recoveryPct >= 67 -> TaktColors.RecoveryGreen
                    d.recoveryPct >= 34 -> TaktColors.RecoveryYellow
                    else -> TaktColors.RecoveryRed
                }
            },
            modifier = Modifier
                .fillMaxWidth()
                .height(136.dp)
                .semantics {
                    contentDescription = "Восстановление за ${days.size} дн.: " +
                        days.joinToString { if (it.recoveryStatus != "NO_NIGHT_DATA" && it.recoveryPct > 0) "${it.recoveryPct}%" else "нет данных" }
                }
        ) { scrub ->
        Canvas(modifier = Modifier.fillMaxSize().padding(top = 26.dp)) {
            val count = days.size.coerceAtLeast(1)
            val slotW = size.width / count
            val barW = (slotW * 0.44f).coerceIn(10.dp.toPx(), 26.dp.toPx())
            days.forEachIndexed { idx, d ->
                val hasData = d.recoveryStatus != "NO_NIGHT_DATA" && d.recoveryPct > 0
                val frac = if (hasData) (d.recoveryPct / 100f).coerceIn(0.06f, 1f) else 0.04f
                val barH = size.height * frac
                val x = idx * slotW + (slotW - barW) / 2f
                val y = size.height - barH
                val baseColor = when {
                    !hasData -> TaktColors.TrackBackground
                    d.recoveryPct >= 67 -> TaktColors.RecoveryGreen
                    d.recoveryPct >= 34 -> TaktColors.RecoveryYellow
                    else -> TaktColors.RecoveryRed
                }
                val alpha = when {
                    !hasData -> 0.55f
                    scrub != null -> if (idx == scrub) 1f else 0.30f
                    d.dateIso == selectedDateIso -> 1f
                    else -> 0.78f
                }
                drawRoundRect(
                    color = baseColor.copy(alpha = alpha),
                    topLeft = Offset(x, y),
                    size = Size(barW, barH),
                    cornerRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx())
                )
            }
        }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            days.forEach { d ->
                val shortDay = TaktFormatters.shortDayNumber(d.dateIso)
                val isSelected = d.dateIso == selectedDateIso
                val hasData = d.recoveryStatus != "NO_NIGHT_DATA" && d.recoveryPct > 0
                val hasHrv = hasData && d.hrvRmssdMs > 1.0 && d.hrvQuality != "INSUFFICIENT"
                Column(
                    modifier = Modifier.weight(1f),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = if (hasData) "${d.recoveryPct}%" else "—",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (isSelected && hasData) TaktColors.PureWhite else TaktColors.TextSecondary,
                        maxLines = 1
                    )
                    Text(
                        text = if (hasHrv) "${d.hrvRmssdMs.roundToInt()}мс" else "—",
                        style = MaterialTheme.typography.labelSmall,
                        color = TaktColors.TextTertiary,
                        maxLines = 1
                    )
                    Text(
                        text = shortDay,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (isSelected) TaktColors.TextPrimary else TaktColors.TextTertiary,
                        maxLines = 1
                    )
                }
            }
        }
    }
}
