package dev.takt.app.ui.screens

import dev.takt.app.ui.components.ScrubChartFrame
import dev.takt.app.ui.components.ScrubLayout
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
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
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.takt.app.data.db.BodyMeasurementEntity
import dev.takt.app.ui.TaktViewModel
import dev.takt.app.ui.components.DemoModeNoticeBar
import dev.takt.app.ui.components.TaktBlock
import dev.takt.app.ui.components.TaktFormatters
import dev.takt.app.ui.components.TaktRowDivider
import dev.takt.app.ui.components.WhoopAtmosphericSurface
import dev.takt.app.ui.components.WhoopSectionHeader
import dev.takt.app.ui.theme.TaktColors
import dev.takt.app.ui.theme.TaktFonts
import dev.takt.app.ui.theme.TaktNumericStyles
import java.util.Locale

private enum class BodyTrendMetric(
    val labelRu: String,
    val unit: String,
    val decimals: Int,
    val color: Color,
    val kind: MetricKind
) {
    WEIGHT("Вес", "кг", 1, TaktColors.SleepBlue, MetricKind.WEIGHT),
    FAT("Жир %", "%", 1, TaktColors.RecoveryYellow, MetricKind.BODY_FAT),
    MUSCLE("Мышцы", "кг", 1, TaktColors.RecoveryGreen, MetricKind.MUSCLE),
    WATER("Вода %", "%", 1, TaktColors.StrainBlue, MetricKind.WATER)
}

private fun BodyMeasurementEntity.valueFor(metric: BodyTrendMetric): Float? = when (metric) {
    BodyTrendMetric.WEIGHT -> weightKg.toFloat()
    BodyTrendMetric.FAT -> bodyFatPct?.toFloat()
    BodyTrendMetric.MUSCLE -> muscleMassKg?.toFloat()
    BodyTrendMetric.WATER -> waterPct?.toFloat()
}

/** Weight & body composition: current weight, trend, composition numbers, history. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WeightScreen(
    vm: TaktViewModel,
    onBack: () -> Unit,
    onOpenMetric: (MetricKind, String?) -> Unit,
    onOpenDevices: () -> Unit
) {
    val latest by vm.latestBody.collectAsStateWithLifecycle()
    val history by vm.bodyHistory.collectAsStateWithLifecycle()
    val scaleKey by vm.scaleBindKey.collectAsStateWithLifecycle()

    var showManualDialog by remember { mutableStateOf(false) }
    var manualWeightInput by remember { mutableStateOf("") }
    var selectedMetric by remember { mutableStateOf(BodyTrendMetric.WEIGHT) }

    val chronological = remember(history) { history.take(30).reversed() }
    val weekDelta = remember(history) {
        if (history.size < 2) null
        else {
            val newest = history.first().weightKg
            val older = history.getOrElse(minOf(6, history.lastIndex)) { history.last() }.weightKg
            newest - older
        }
    }

    WhoopAtmosphericSurface(
        tintColor = TaktColors.SleepBlue,
        intensity = 0.12f,
        modifier = Modifier.fillMaxSize()
    ) {
        val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
        ) {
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
                        text = "ВЕС",
                        style = MaterialTheme.typography.labelMedium,
                        color = TaktColors.TextSecondary
                    )
                },
                actions = {
                    IconButton(onClick = { showManualDialog = true }) {
                        Icon(Icons.Rounded.Add, contentDescription = "Добавить вес", tint = TaktColors.TextPrimary)
                    }
                    IconButton(onClick = onOpenDevices) {
                        Icon(Icons.Rounded.Tune, contentDescription = "Весы", tint = TaktColors.TextSecondary)
                    }
                }
            )

            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 28.dp + navBottom),
                verticalArrangement = Arrangement.spacedBy(20.dp)
            ) {
                if (latest?.isDemo == true || (latest == null && scaleKey.length < 32)) {
                    item {
                        DemoModeNoticeBar(
                            isDemo = latest?.isDemo == true,
                            onConnectDevices = onOpenDevices
                        )
                    }
                }

                // Weight hero
                item {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .clickable(role = Role.Button) { onOpenMetric(MetricKind.WEIGHT, latest?.dateIso) }
                    ) {
                        Text(
                            text = buildAnnotatedString {
                                append(latest?.let { String.format(Locale.US, "%.1f", it.weightKg) } ?: "—")
                                if (latest != null) {
                                    withStyle(
                                        SpanStyle(
                                            fontFamily = TaktFonts.GolosUi,
                                            fontSize = 15.sp,
                                            fontWeight = FontWeight.Normal,
                                            color = TaktColors.TextSecondary
                                        )
                                    ) {
                                        append(" кг")
                                    }
                                }
                            },
                            style = MaterialTheme.typography.displayLarge,
                            color = TaktColors.PureWhite
                        )
                        weekDelta?.let { d ->
                            val sign = if (d > 0) "+" else ""
                            Text(
                                text = "$sign${String.format(Locale.US, "%.1f", d)} кг за 7 дн",
                                style = MaterialTheme.typography.labelSmall,
                                color = TaktColors.TextSecondary
                            )
                        }
                    }
                }

                // Trend chart
                if (chronological.isNotEmpty()) {
                    item {
                        val metricPoints = remember(chronological, selectedMetric) {
                            chronological.mapNotNull { row ->
                                row.valueFor(selectedMetric)?.let { row.dateIso to it }
                            }
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            WhoopSectionHeader(title = "Динамика")
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState())
                                    .selectableGroup(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                BodyTrendMetric.entries.forEach { metric ->
                                    val active = selectedMetric == metric
                                    Surface(
                                        shape = RoundedCornerShape(99.dp),
                                        color = if (active) Color(0xFF262F3B) else TaktColors.SurfaceElevated,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(99.dp))
                                            .clickable(role = Role.RadioButton) { selectedMetric = metric }
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .heightIn(min = 44.dp)
                                                .padding(horizontal = 14.dp),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Text(
                                                text = metric.labelRu,
                                                style = MaterialTheme.typography.bodySmall,
                                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                                                color = if (active) TaktColors.PureWhite else TaktColors.TextSecondary,
                                                maxLines = 1,
                                                softWrap = false
                                            )
                                        }
                                    }
                                }
                            }
                            TaktBlock(padding = 14.dp, onClick = { onOpenMetric(selectedMetric.kind, null) }) {
                                if (metricPoints.size >= 2) {
                                    BodyMetricTrendCanvas(
                                        values = metricPoints.map { it.second },
                                        dates = metricPoints.map { it.first },
                                        metric = selectedMetric
                                    )
                                    Spacer(Modifier.height(8.dp))
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Text(
                                            TaktFormatters.russianDateShort(metricPoints.first().first),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = TaktColors.TextTertiary
                                        )
                                        Text(
                                            TaktFormatters.russianDateShort(metricPoints.last().first),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = TaktColors.TextSecondary
                                        )
                                    }
                                } else {
                                    Text(
                                        text = "Нет данных",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = TaktColors.TextSecondary
                                    )
                                }
                            }
                        }
                    }
                }

                // Composition
                if (latest != null) item {
                    val m = latest
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        WhoopSectionHeader(title = "Состав")
                        TaktBlock(padding = 0.dp) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(IntrinsicSize.Min)
                                    .heightIn(min = 78.dp)
                                    .padding(horizontal = 6.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                val cell: (MetricKind) -> Modifier = { k ->
                                    Modifier.clip(RoundedCornerShape(8.dp)).clickable(role = Role.Button) { onOpenMetric(k, m?.dateIso) }
                                }
                                BodyRailCell("Жир", m?.bodyFatPct?.let { String.format(Locale.US, "%.1f", it) } ?: "—", "%", Modifier.weight(1f).then(cell(MetricKind.BODY_FAT)))
                                BodyRailDivider()
                                BodyRailCell("Мышцы", m?.muscleMassKg?.let { String.format(Locale.US, "%.1f", it) } ?: "—", "кг", Modifier.weight(1f).then(cell(MetricKind.MUSCLE)))
                                BodyRailDivider()
                                BodyRailCell("Вода", m?.waterPct?.let { String.format(Locale.US, "%.1f", it) } ?: "—", "%", Modifier.weight(1f).then(cell(MetricKind.WATER)))
                                BodyRailDivider()
                                BodyRailCell("Висц.", m?.visceralFat?.toString() ?: "—", "", Modifier.weight(1f).then(cell(MetricKind.VISCERAL)))
                            }
                        }
                    }
                }

                // History List
                if (history.isNotEmpty()) {
                    item {
                        val shown = history.take(14)
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            WhoopSectionHeader(title = "История", trailing = "${shown.size}")
                            TaktBlock(padding = 0.dp) {
                                shown.forEachIndexed { idx, row ->
                                    if (idx > 0) TaktRowDivider()
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 16.dp, vertical = 12.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = "${String.format(Locale.US, "%.1f", row.weightKg)} кг",
                                                style = TaktNumericStyles.RailMetric,
                                                color = TaktColors.PureWhite
                                            )
                                            Text(
                                                text = buildString {
                                                    append(TaktFormatters.russianDateShort(row.dateIso))
                                                    row.bodyFatPct?.let { append(" · Жир ${String.format(Locale.US, "%.1f", it)}%") }
                                                    row.muscleMassKg?.let { append(" · Мышцы ${String.format(Locale.US, "%.1f", it)}") }
                                                },
                                                style = MaterialTheme.typography.bodySmall,
                                                color = TaktColors.TextSecondary,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                        IconButton(onClick = { vm.deleteBodyMeasurement(row.id) }) {
                                            Icon(
                                                Icons.Rounded.DeleteOutline,
                                                contentDescription = "Удалить взвешивание ${row.dateIso}",
                                                tint = TaktColors.TextTertiary,
                                                modifier = Modifier.size(18.dp)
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

    if (showManualDialog) {
        val parsed = manualWeightInput.replace(",", ".").toDoubleOrNull()
        val isValidWeight = parsed != null && parsed in 20.0..300.0
        val showError = manualWeightInput.isNotBlank() && !isValidWeight
        AlertDialog(
            onDismissRequest = { showManualDialog = false },
            containerColor = TaktColors.Surface,
            title = { Text("Добавить вес", color = TaktColors.PureWhite) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(
                        value = manualWeightInput,
                        onValueChange = { manualWeightInput = it },
                        singleLine = true,
                        isError = showError,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        placeholder = { Text("78.4", color = TaktColors.TextTertiary) },
                        suffix = { Text("кг", color = TaktColors.TextSecondary) },
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = TaktColors.TextSecondary,
                            unfocusedBorderColor = TaktColors.Hairline,
                            focusedContainerColor = TaktColors.Background,
                            unfocusedContainerColor = TaktColors.Background,
                            focusedTextColor = TaktColors.TextPrimary,
                            unfocusedTextColor = TaktColors.TextPrimary
                        )
                    )
                    if (showError) {
                        Text(
                            text = "20–300 кг",
                            style = MaterialTheme.typography.labelSmall,
                            color = TaktColors.AlertRed
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = isValidWeight,
                    onClick = {
                        vm.addManualWeight(parsed!!)
                        manualWeightInput = ""
                        showManualDialog = false
                    }
                ) {
                    Text(
                        "Сохранить",
                        color = if (isValidWeight) TaktColors.PureWhite else TaktColors.TextTertiary
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showManualDialog = false }) {
                    Text("Отмена", color = TaktColors.TextSecondary)
                }
            }
        )
    }
}

@Composable
private fun BodyMetricTrendCanvas(values: List<Float>, dates: List<String>, metric: BodyTrendMetric) {
    val rawMin = remember(values) { values.min() }
    val rawMax = remember(values) { values.max() }
    val pad = remember(rawMin, rawMax, metric) {
        val span = (rawMax - rawMin).coerceAtLeast(0.8f)
        span * 0.25f
    }
    val minV = rawMin - pad
    val maxV = (rawMax + pad).coerceAtLeast(minV + 0.5f)
    val fmtPattern = "%.${metric.decimals}f"
    val lineColor = metric.color
    val a11y = "График ${metric.labelRu} из ${values.size} измерений от ${String.format(Locale.US, fmtPattern, rawMin)} до ${String.format(Locale.US, fmtPattern, rawMax)} ${metric.unit}".trim()

    ScrubChartFrame(
        count = values.size,
        layout = ScrubLayout.POINTS,
        startPad = 6.dp,
        endPad = 6.dp,
        label = { i ->
            "${TaktFormatters.russianDateShort(dates.getOrNull(i))} · ${String.format(Locale.US, fmtPattern, values[i])} ${metric.unit}".trim()
        },
        color = { metric.color },
        modifier = Modifier
            .fillMaxWidth()
            .height(112.dp)
            .semantics { contentDescription = a11y }
    ) { selected ->
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(top = 22.dp)
            .drawWithCache {
                val padY = 8.dp.toPx()
                val padX = 6.dp.toPx()
                val w = (size.width - padX * 2).coerceAtLeast(1f)
                val h = (size.height - padY * 2).coerceAtLeast(1f)
                fun yFor(v: Float): Float = padY + h * (1f - ((v - minV) / (maxV - minV)).coerceIn(0f, 1f))

                val dash = PathEffect.dashPathEffect(floatArrayOf(4f, 6f), 0f)
                val stepX = w / (values.size - 1).coerceAtLeast(1)
                val coords = values.mapIndexed { idx, v -> Offset(padX + idx * stepX, yFor(v)) }
                val linePath = Path().apply {
                    moveTo(coords.first().x, coords.first().y)
                    for (i in 1 until coords.size) {
                        lineTo(coords[i].x, coords[i].y)
                    }
                }
                val fillPath = Path().apply {
                    addPath(linePath)
                    lineTo(coords.last().x, size.height)
                    lineTo(coords.first().x, size.height)
                    close()
                }
                val fillBrush = Brush.verticalGradient(
                    colors = listOf(lineColor.copy(alpha = 0.22f), Color.Transparent),
                    startY = padY,
                    endY = size.height
                )
                val stroke = Stroke(
                    width = 2.dp.toPx(),
                    cap = StrokeCap.Butt,
                    join = StrokeJoin.Miter,
                    miter = 4f
                )
                val midY = padY + h / 2f
                val lastPt = coords.last()
                val dotR = 3.5.dp.toPx()

                onDrawBehind {
                    drawLine(TaktColors.ChartGrid, Offset(0f, midY), Offset(size.width, midY), 1.dp.toPx(), pathEffect = dash)
                    drawPath(fillPath, brush = fillBrush)
                    drawPath(linePath, color = lineColor, style = stroke)
                    val active = selected?.coerceIn(0, coords.lastIndex)
                    if (active != null) {
                        drawCircle(lineColor.copy(alpha = 0.28f), radius = 8.dp.toPx(), center = coords[active])
                        drawCircle(lineColor, radius = 4.6.dp.toPx(), center = coords[active])
                        drawCircle(TaktColors.PureWhite, radius = 2.2.dp.toPx(), center = coords[active])
                    } else {
                        drawCircle(TaktColors.PureWhite, radius = dotR, center = lastPt)
                    }
                }
            }
    )
    }
}

@Composable
private fun BodyRailCell(label: String, value: String, unit: String, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.padding(horizontal = 2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = TaktColors.TextSecondary, maxLines = 1)
        Spacer(Modifier.height(3.dp))
        Text(text = value, style = TaktNumericStyles.RailMetric, color = TaktColors.TextPrimary, maxLines = 1)
        Text(unit, style = MaterialTheme.typography.labelSmall, color = TaktColors.TextTertiary, maxLines = 1)
    }
}

@Composable
private fun BodyRailDivider() {
    Box(
        modifier = Modifier
            .width(0.75.dp)
            .fillMaxHeight(0.65f)
            .background(TaktColors.Hairline)
    )
}
