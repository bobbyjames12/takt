package dev.takt.app.ui.screens

import dev.takt.app.ui.components.ScrubChartFrame
import dev.takt.app.ui.components.ScrubLayout
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.takt.app.compute.BloodPressureAnalyzer
import dev.takt.app.data.db.BloodPressureEntity
import dev.takt.app.protocol.omron.OmronBpGattClient
import dev.takt.app.ui.TaktViewModel
import dev.takt.app.ui.components.TaktBlock
import dev.takt.app.ui.components.TaktFormatters
import dev.takt.app.ui.components.TaktRowDivider
import dev.takt.app.ui.components.WhoopAtmosphericSurface
import dev.takt.app.ui.components.WhoopSectionHeader
import dev.takt.app.ui.components.WhoopSegmentedTrack
import dev.takt.app.ui.theme.TaktColors
import dev.takt.app.ui.theme.TaktFonts
import dev.takt.app.ui.theme.TaktMotion
import dev.takt.app.ui.theme.TaktNumericStyles
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private enum class BpChartRange(val labelRu: String, val maxCount: Int) {
    WEEK("7 дн", 14),
    MONTH("30 дн", 60),
    ALL("Все", 180)
}

fun bpCategoryColor(cat: BloodPressureAnalyzer.BpCategory?): Color = when (cat) {
    BloodPressureAnalyzer.BpCategory.OPTIMAL -> TaktColors.RecoveryGreen
    BloodPressureAnalyzer.BpCategory.ELEVATED -> TaktColors.RecoveryYellow
    BloodPressureAnalyzer.BpCategory.HYPERTENSION_STAGE1 -> TaktColors.StrainOrange
    BloodPressureAnalyzer.BpCategory.HYPERTENSION_STAGE2,
    BloodPressureAnalyzer.BpCategory.CRISIS -> TaktColors.AlertRed
    null -> TaktColors.SleepBlue
}

fun bpReadingColor(sys: Int, dia: Int): Color {
    val cat = BloodPressureAnalyzer.classifyHomeBp(sys, dia)
    return when {
        cat == BloodPressureAnalyzer.BpCategory.ELEVATED && sys < 130 && dia < 80 -> TaktColors.SleepBlue
        else -> bpCategoryColor(cat)
    }
}

fun bpReadingShortLabel(sys: Int, dia: Int): String {
    val cat = BloodPressureAnalyzer.classifyHomeBp(sys, dia)
    return if (cat == BloodPressureAnalyzer.BpCategory.ELEVATED && sys < 130 && dia < 80) {
        "Норма"
    } else {
        cat.shortLabelRu
    }
}

@Composable
fun BloodPressureScreen(
    vm: TaktViewModel,
    onBack: () -> Unit,
    onOpenMetric: (MetricKind, String?) -> Unit,
    onOpenDevices: () -> Unit
) {
    val allHistory by vm.bpHistory.collectAsStateWithLifecycle()
    val omronStatus by vm.omronStatus.collectAsStateWithLifecycle()
    val omronMac by vm.omronMac.collectAsStateWithLifecycle()

    var chartRange by remember { mutableStateOf(BpChartRange.WEEK) }

    // Listen for Omron BLE wake-ups while this screen is open.
    DisposableEffect(omronMac) {
        if (omronMac.isNotBlank()) vm.startOmronActiveListen()
        onDispose { vm.stopOmronActiveListen() }
    }

    val sessions = remember(allHistory) {
        BloodPressureAnalyzer.authoritativeSessions(allHistory)
    }
    val latest = sessions.firstOrNull()
    val report7d = remember(allHistory) {
        BloodPressureAnalyzer.evaluateHbpm7DayReport(allHistory)
    }

    val latestColor = latest?.let {
        if (it.isArtifactCompromised) TaktColors.RecoveryYellow else bpReadingColor(it.sysMmHg, it.diaMmHg)
    } ?: TaktColors.SleepBlue
    val atmosphereColor = latest?.let {
        if (it.isArtifactCompromised) TaktColors.RecoveryYellow else bpReadingColor(it.sysMmHg, it.diaMmHg)
    } ?: bpCategoryColor(report7d.category ?: report7d.provisionalCategory)

    val chartPoints = remember(sessions, chartRange) {
        sessions
            .filterNot { it.isDemo || it.isArtifactCompromised || (!it.isSessionSummary && (it.cuffWrapLoose || it.bodyMovement)) }
            .take(chartRange.maxCount)
            .reversed()
    }

    val omronBusy = omronStatus.state == OmronBpGattClient.State.CONNECTING ||
        omronStatus.state == OmronBpGattClient.State.PAIRING ||
        omronStatus.state == OmronBpGattClient.State.SYNCING

    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    WhoopAtmosphericSurface(
        tintColor = atmosphereColor,
        intensity = 0.12f,
        modifier = Modifier.fillMaxSize()
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding(),
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 28.dp + navBottom),
            verticalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            // Top bar: Back | ДАВЛЕНИЕ + sync action
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = "Назад",
                            tint = TaktColors.TextPrimary
                        )
                    }
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(10.dp))
                            .clickable(enabled = !omronBusy) {
                                if (omronMac.isNotBlank()) vm.syncOmronNow() else onOpenDevices()
                            }
                            .heightIn(min = 48.dp)
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Text(
                            text = "ДАВЛЕНИЕ",
                            style = MaterialTheme.typography.labelMedium,
                            color = TaktColors.TextPrimary,
                            maxLines = 1
                        )
                        Text(
                            text = when {
                                omronBusy -> "Синхронизация…"
                                omronMac.isNotBlank() -> "Обновить"
                                else -> "Подключить"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = TaktColors.TextSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Spacer(Modifier.width(48.dp))
                }
            }

            // Floating Hero Block
            item {
                Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.Bottom
                    ) {
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(12.dp))
                                .clickable(enabled = latest != null, role = Role.Button) {
                                    onOpenMetric(MetricKind.BP_SYS, latest?.dateIso)
                                }
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(7.dp)
                                        .clip(CircleShape)
                                        .background(latestColor)
                                )
                                Text(
                                    text = latest?.let {
                                        if (it.isArtifactCompromised) {
                                            "Ошибка манжеты/движения · перемерьте"
                                        } else {
                                            val label = bpReadingShortLabel(it.sysMmHg, it.diaMmHg)
                                            if (BloodPressureAnalyzer.classifyHomeBp(it.sysMmHg, it.diaMmHg) == BloodPressureAnalyzer.BpCategory.CRISIS) {
                                                "$label · обратитесь к врачу"
                                            } else label
                                        }
                                    } ?: "Нет замеров",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = if (latest != null) latestColor else TaktColors.TextSecondary
                                )
                            }
                            latest?.let { row ->
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    text = buildAnnotatedString {
                                        append("${row.sysMmHg}")
                                        withStyle(SpanStyle(color = TaktColors.TextTertiary)) { append(" / ") }
                                        append("${row.diaMmHg}")
                                        withStyle(
                                            SpanStyle(
                                                fontFamily = TaktFonts.GolosUi,
                                                fontSize = 13.sp,
                                                fontWeight = FontWeight.Normal,
                                                color = TaktColors.TextSecondary
                                            )
                                        ) {
                                            append(" мм рт. ст.")
                                        }
                                    },
                                    style = MaterialTheme.typography.displayLarge,
                                    color = TaktColors.PureWhite
                                )
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    text = buildString {
                                        append(formatBpTimeShort(row.epochSec))
                                        append(" · ")
                                        append(BloodPressureAnalyzer.contextLabelRu(row.contextTag))
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = TaktColors.TextSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (hasBpWarningFlags(row)) {
                                    Spacer(Modifier.height(8.dp))
                                    BpFlagPills(row)
                                }
                            }
                        }
                        latest?.pulseBpm?.let { bpm ->
                            Spacer(Modifier.width(12.dp))
                            Column(
                                horizontalAlignment = Alignment.End,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(12.dp))
                                    .clickable(role = Role.Button) { onOpenMetric(MetricKind.BP_PULSE, latest.dateIso) }
                            ) {
                                Text(
                                    text = "$bpm",
                                    style = TaktNumericStyles.DialPrimary,
                                    color = TaktColors.PureWhite
                                )
                                Text(
                                    text = "уд/м",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = TaktColors.TextSecondary
                                )
                            }
                        }
                    }

                    omronStatus.lastError?.let { err ->
                        TaktBlock(onClick = onOpenDevices, padding = 12.dp) {
                            Text(
                                text = err,
                                style = MaterialTheme.typography.bodySmall,
                                color = TaktColors.RecoveryYellow
                            )
                        }
                    }
                }
            }

            // 7-day average
            if (report7d.daysCovered > 0) {
                item {
                    val r = report7d
                    val avgColor = if (r.meanSys != null && r.meanDia != null) {
                        val c = bpReadingColor(r.meanSys, r.meanDia)
                        if (r.isDiagnosticReady || r.hasRecentCrisis) c else c.copy(alpha = 0.65f)
                    } else {
                        TaktColors.TextSecondary
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        WhoopSectionHeader(
                            title = "7 дней",
                            trailing = if (r.isDiagnosticReady) "${r.daysCovered}/7" else "${r.daysCovered}/7 · предв."
                        )
                        TaktBlock(padding = 0.dp) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(IntrinsicSize.Min)
                                    .heightIn(min = 74.dp)
                                    .padding(horizontal = 6.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                BpRailCell(
                                    label = "Среднее",
                                    value = if (r.meanSys != null && r.meanDia != null) "${r.meanSys}/${r.meanDia}" else "—",
                                    valueColor = avgColor,
                                    modifier = Modifier
                                        .weight(1.1f)
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable(role = Role.Button) { onOpenMetric(MetricKind.BP_SYS, null) }
                                )
                                BpRailDivider()
                                BpRailCell(
                                    label = "Утро",
                                    value = if (r.morningMeanSys != null && r.morningMeanDia != null) "${r.morningMeanSys}/${r.morningMeanDia}" else "—",
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable(role = Role.Button) { onOpenMetric(MetricKind.BP_SYS, null) }
                                )
                                BpRailDivider()
                                BpRailCell(
                                    label = "Вечер",
                                    value = if (r.eveningMeanSys != null && r.eveningMeanDia != null) "${r.eveningMeanSys}/${r.eveningMeanDia}" else "—",
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable(role = Role.Button) { onOpenMetric(MetricKind.BP_SYS, null) }
                                )
                                BpRailDivider()
                                BpRailCell(
                                    label = "Пульс",
                                    value = r.meanPulse?.toString() ?: "—",
                                    modifier = Modifier
                                        .weight(0.8f)
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable(role = Role.Button) { onOpenMetric(MetricKind.BP_PULSE, null) }
                                )
                            }
                        }
                    }
                }
            }

            // DUAL-LINE ANGULAR TREND CHART (shown only when >= 2 readings)
            if (chartPoints.size >= 2) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        WhoopSectionHeader(title = "Динамика")
                        WhoopSegmentedTrack(
                            options = BpChartRange.entries,
                            selected = chartRange,
                            onSelect = { chartRange = it }
                        ) { opt, selected ->
                            Text(
                                text = opt.labelRu,
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                color = if (selected) TaktColors.PureWhite else TaktColors.TextSecondary,
                                maxLines = 1
                            )
                        }
                        TaktBlock(padding = 14.dp, onClick = { onOpenMetric(MetricKind.BP_SYS, null) }) {
                            BpDualTrendCanvas(
                                sysValues = chartPoints.map { it.sysMmHg.toFloat() },
                                diaValues = chartPoints.map { it.diaMmHg.toFloat() },
                                labels = chartPoints.map { formatBpTimeShort(it.epochSec) }
                            )
                            Spacer(Modifier.height(8.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = TaktFormatters.russianDateShort(chartPoints.first().dateIso),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = TaktColors.TextTertiary
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    LegendDot("Верхнее", TaktColors.AlertRed)
                                    LegendDot("Нижнее", TaktColors.StrainBlue)
                                }
                                Text(
                                    text = TaktFormatters.russianDateShort(chartPoints.last().dateIso),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = TaktColors.TextSecondary
                                )
                            }
                        }
                    }
                }
            }

            // History
            if (sessions.isNotEmpty()) {
                item {
                    val shown = sessions.take(30)
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        WhoopSectionHeader(title = "История", trailing = "${shown.size}")
                        TaktBlock(padding = 0.dp) {
                            shown.forEachIndexed { idx, row ->
                                if (idx > 0) TaktRowDivider()
                                BpHistoryRow(
                                    row = row,
                                    subReadings = vm.parseBpSubReadings(row.rawSubReadingsJson),
                                    onDelete = { vm.deleteBloodPressure(row.id) }
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BpDualTrendCanvas(
    sysValues: List<Float>,
    diaValues: List<Float>,
    labels: List<String>
) {
    val all = remember(sysValues, diaValues) { sysValues + diaValues }
    val minV = remember(all) { minOf(all.min() - 10f, 55f) }
    val maxV = remember(all) { maxOf(all.max() + 10f, 150f) }
    val textMeasurer = rememberTextMeasurer()
    val axisStyle = remember {
        TextStyle(
            fontFamily = TaktFonts.GolosUi,
            fontSize = 11.sp,
            color = TaktColors.TextTertiary,
            fontFeatureSettings = "tnum"
        )
    }
    val label135 = remember { textMeasurer.measure("135", style = axisStyle) }
    val label85 = remember { textMeasurer.measure("85", style = axisStyle) }
    val dash = remember { PathEffect.dashPathEffect(floatArrayOf(6f, 6f), 0f) }

    val a11y = "График давления за ${sysValues.size} замеров: верхнее от ${sysValues.min().toInt()} до ${sysValues.max().toInt()}, нижнее от ${diaValues.min().toInt()} до ${diaValues.max().toInt()}"

    ScrubChartFrame(
        count = sysValues.size,
        layout = ScrubLayout.POINTS,
        startPad = 4.dp,
        endPad = 30.dp,
        label = { i -> "${labels.getOrNull(i).orEmpty()} · ${sysValues[i].toInt()}/${diaValues[i].toInt()}" },
        color = { i -> bpReadingColor(sysValues[i].toInt(), diaValues[i].toInt()) },
        modifier = Modifier
            .fillMaxWidth()
            .height(146.dp)
            .semantics { contentDescription = a11y }
    ) { selected ->
    Canvas(modifier = Modifier.fillMaxSize().padding(top = 24.dp)) {
        val rightAxisW = 30.dp.toPx()
        val padY = 8.dp.toPx()
        val padLeft = 4.dp.toPx()
        val plotW = (size.width - padLeft - rightAxisW).coerceAtLeast(1f)
        val plotH = (size.height - padY * 2).coerceAtLeast(1f)

        fun yFor(v: Float): Float = padY + plotH * (1f - ((v - minV) / (maxV - minV)).coerceIn(0f, 1f))

        val stepX = plotW / (sysValues.size - 1).coerceAtLeast(1)
        fun buildCurve(vals: List<Float>): Pair<List<Offset>, Path> {
            val pts = vals.mapIndexed { idx, v -> Offset(padLeft + idx * stepX, yFor(v)) }
            val path = Path().apply {
                moveTo(pts.first().x, pts.first().y)
                for (i in 1 until pts.size) {
                    lineTo(pts[i].x, pts[i].y)
                }
            }
            return pts to path
        }

        val (sysPts, sysPath) = buildCurve(sysValues)
        val (diaPts, diaPath) = buildCurve(diaValues)
        val sysFill = Path().apply {
            addPath(sysPath)
            lineTo(sysPts.last().x, size.height)
            lineTo(sysPts.first().x, size.height)
            close()
        }
        val sysBrush = Brush.verticalGradient(
            colors = listOf(TaktColors.AlertRed.copy(alpha = 0.16f), Color.Transparent),
            startY = padY,
            endY = size.height
        )
        val stroke = Stroke(
            width = 2.dp.toPx(),
            cap = StrokeCap.Butt,
            join = StrokeJoin.Miter,
            miter = 4f
        )
        val y135 = yFor(135f)
        val y85 = yFor(85f)
        val axisX = padLeft + plotW + 6.dp.toPx()

        drawLine(TaktColors.RecoveryYellow.copy(alpha = 0.45f), Offset(padLeft, y135), Offset(padLeft + plotW, y135), 1.dp.toPx(), pathEffect = dash)
        drawLine(TaktColors.StrainBlue.copy(alpha = 0.35f), Offset(padLeft, y85), Offset(padLeft + plotW, y85), 1.dp.toPx(), pathEffect = dash)
        drawText(label135, topLeft = Offset(axisX, (y135 - label135.size.height / 2f).coerceIn(0f, size.height - label135.size.height)))
        drawText(label85, topLeft = Offset(axisX, (y85 - label85.size.height / 2f).coerceIn(0f, size.height - label85.size.height)))

        drawPath(sysFill, brush = sysBrush)
        drawPath(sysPath, color = TaktColors.AlertRed, style = stroke)
        drawPath(diaPath, color = TaktColors.StrainBlue, style = stroke)

        val vertexR = 2.2.dp.toPx()
        val dotR = 3.2.dp.toPx()
        if (sysPts.size <= 24) {
            for (i in 0 until sysPts.lastIndex) {
                drawCircle(TaktColors.AlertRed, radius = vertexR, center = sysPts[i])
                drawCircle(TaktColors.StrainBlue, radius = vertexR, center = diaPts[i])
            }
        }
        val active = selected?.coerceIn(0, sysPts.lastIndex)
        if (active != null) {
            drawCircle(TaktColors.AlertRed.copy(alpha = 0.28f), radius = 7.5.dp.toPx(), center = sysPts[active])
            drawCircle(TaktColors.AlertRed, radius = 4.2.dp.toPx(), center = sysPts[active])
            drawCircle(TaktColors.PureWhite, radius = 2.0.dp.toPx(), center = sysPts[active])
            drawCircle(TaktColors.StrainBlue.copy(alpha = 0.28f), radius = 7.5.dp.toPx(), center = diaPts[active])
            drawCircle(TaktColors.StrainBlue, radius = 4.2.dp.toPx(), center = diaPts[active])
            drawCircle(TaktColors.PureWhite, radius = 2.0.dp.toPx(), center = diaPts[active])
        } else {
            drawCircle(TaktColors.PureWhite, radius = dotR, center = sysPts.last())
            drawCircle(TaktColors.PureWhite, radius = dotR, center = diaPts.last())
        }
    }
    }
}

@Composable
private fun LegendDot(label: String, color: Color) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(modifier = Modifier.size(6.dp).clip(CircleShape).background(color))
        Text(label, style = MaterialTheme.typography.labelSmall, color = TaktColors.TextTertiary)
    }
}

@Composable
private fun BpHistoryRow(
    row: BloodPressureEntity,
    subReadings: List<dev.takt.app.data.TaktRepository.SubBpDto>,
    onDelete: () -> Unit
) {
    val dotColor = if (row.isArtifactCompromised) TaktColors.RecoveryYellow else bpReadingColor(row.sysMmHg, row.diaMmHg)
    val hasExtra = subReadings.size >= 2 || row.note.isNotBlank()
    var expanded by remember(row.id) { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (hasExtra) Modifier.clickable(role = Role.Button) { expanded = !expanded } else Modifier)
            .padding(start = 16.dp, end = 6.dp, top = 12.dp, bottom = 12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .padding(top = 7.dp)
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(dotColor)
                )
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "${row.sysMmHg} / ${row.diaMmHg}",
                            style = TaktNumericStyles.RowMetric,
                            color = if (row.isArtifactCompromised) TaktColors.TextSecondary else TaktColors.PureWhite
                        )
                        row.pulseBpm?.let { bpm ->
                            Text(
                                text = "$bpm уд/м",
                                style = MaterialTheme.typography.labelSmall,
                                color = TaktColors.TextSecondary
                            )
                        }
                        if (row.isSessionSummary) {
                            Surface(
                                shape = RoundedCornerShape(4.dp),
                                color = TaktColors.SurfaceElevated
                            ) {
                                Text(
                                    text = "${row.readingIndex.coerceAtLeast(2)}×",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = TaktColors.StrainBlue,
                                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                                )
                            }
                        }
                    }
                    Text(
                        text = "${formatBpTimeShort(row.epochSec)} · ${BloodPressureAnalyzer.contextLabelRu(row.contextTag)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = TaktColors.TextSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (hasBpWarningFlags(row)) {
                        Spacer(Modifier.height(4.dp))
                        BpFlagPills(row)
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (hasExtra) {
                    Icon(
                        imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                        contentDescription = null,
                        tint = TaktColors.TextTertiary,
                        modifier = Modifier.size(18.dp)
                    )
                }
                IconButton(onClick = onDelete) {
                    Icon(
                        Icons.Rounded.DeleteOutline,
                        contentDescription = "Удалить замер",
                        tint = TaktColors.TextTertiary,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }

        if (hasExtra) {
            AnimatedVisibility(
                visible = expanded,
                enter = expandVertically(tween(TaktMotion.DurationStateMs, easing = TaktMotion.EaseOutExpo)) + fadeIn(tween(TaktMotion.DurationFeedbackMs)),
                exit = shrinkVertically(tween(150, easing = TaktMotion.EaseInFast)) + fadeOut(tween(100))
            ) {
                Column(
                    modifier = Modifier.padding(start = 18.dp, top = 8.dp, end = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    if (subReadings.size >= 2) {
                        Text(
                            text = subReadings.joinToString(" · ") { "${it.sys}/${it.dia}" },
                            style = MaterialTheme.typography.labelSmall,
                            color = TaktColors.TextTertiary
                        )
                    }
                    if (row.note.isNotBlank()) {
                        Text(
                            text = row.note,
                            style = MaterialTheme.typography.labelSmall,
                            color = TaktColors.TextTertiary
                        )
                    }
                }
            }
        }
    }
}

private fun hasBpWarningFlags(row: BloodPressureEntity): Boolean =
    row.afibDetected || row.irregularHeartbeat || row.bodyMovement || row.cuffWrapLoose

@Composable
private fun BpFlagPills(row: BloodPressureEntity) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (row.afibDetected) {
            BpMiniTag("AFib", TaktColors.AlertRed, TaktColors.RedTint)
        } else if (row.irregularHeartbeat) {
            BpMiniTag("Аритмия", TaktColors.RecoveryYellow, TaktColors.YellowTint)
        }
        if (row.bodyMovement) {
            BpMiniTag("Движение", TaktColors.TextSecondary, TaktColors.SurfaceElevated)
        }
        if (row.cuffWrapLoose) {
            BpMiniTag("Манжета", TaktColors.RecoveryYellow, TaktColors.YellowTint)
        }
    }
}

@Composable
private fun BpMiniTag(text: String, textColor: Color, bgColor: Color) {
    Surface(
        shape = RoundedCornerShape(4.dp),
        color = bgColor
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = textColor,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            maxLines = 1
        )
    }
}

@Composable
private fun BpRailCell(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    valueColor: Color = TaktColors.TextPrimary
) {
    Column(
        modifier = modifier.padding(horizontal = 2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = TaktColors.TextSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = value,
            style = TaktNumericStyles.RailMetric,
            color = valueColor,
            maxLines = 1
        )
    }
}

@Composable
private fun BpRailDivider() {
    Box(
        modifier = Modifier
            .width(0.75.dp)
            .fillMaxHeight(0.6f)
            .background(TaktColors.Hairline)
    )
}

private fun formatBpTimeShort(epochSec: Long): String {
    return runCatching {
        val zdt = Instant.ofEpochSecond(epochSec).atZone(ZoneId.systemDefault())
        val sameYear = zdt.year == LocalDate.now().year
        val pattern = if (sameYear) "d MMM, HH:mm" else "d MMM yyyy, HH:mm"
        zdt.format(DateTimeFormatter.ofPattern(pattern, Locale("ru"))).replace(".", "")
    }.getOrDefault("")
}
