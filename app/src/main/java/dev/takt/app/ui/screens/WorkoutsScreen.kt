package dev.takt.app.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.DirectionsBike
import androidx.compose.material.icons.automirrored.rounded.DirectionsRun
import androidx.compose.material.icons.automirrored.rounded.DirectionsWalk
import androidx.compose.material.icons.rounded.FitnessCenter
import androidx.compose.material.icons.rounded.Pool
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.takt.app.data.TaktRepository
import dev.takt.app.data.db.WorkoutEntity
import dev.takt.app.protocol.xiaomi.XiaomiWatchClient
import dev.takt.app.ui.TaktViewModel
import dev.takt.app.ui.components.AnimatedMetricBar
import dev.takt.app.ui.components.DemoModeNoticeBar
import dev.takt.app.ui.components.GpsRouteCanvas
import dev.takt.app.ui.components.HrZonesCard
import dev.takt.app.ui.components.HrZonesMeta
import dev.takt.app.ui.components.TaktBlock
import dev.takt.app.ui.components.TaktFormatters
import dev.takt.app.ui.components.TaktRowDivider
import dev.takt.app.ui.components.WhoopAtmosphericSurface
import dev.takt.app.ui.components.WhoopAvatarButton
import dev.takt.app.ui.components.WhoopSectionHeader
import dev.takt.app.ui.theme.LocalReducedMotion
import dev.takt.app.ui.theme.TaktColors
import dev.takt.app.ui.theme.TaktFonts
import dev.takt.app.ui.theme.TaktMotion
import dev.takt.app.ui.theme.TaktNumericStyles
import kotlinx.serialization.json.Json
import java.util.Locale

private val sharedWorkoutJson = Json { ignoreUnknownKeys = true }

private enum class WorkoutFilter(val labelRu: String) {
    ALL("Все"),
    RUN("Бег"),
    SWIM("Плавание"),
    OTHER("Другие")
}

/** Tab «Спорт»: what did I do. Volume summary, filter chips, workout list. */
@Composable
fun WorkoutsScreen(
    vm: TaktViewModel,
    onOpenWorkoutDetail: (Long) -> Unit,
    onOpenMetric: (MetricKind, String?) -> Unit,
    onOpenDevices: () -> Unit
) {
    val daily by vm.latestDaily.collectAsStateWithLifecycle()
    val recentDays by vm.recentDays.collectAsStateWithLifecycle()
    val workouts by vm.workouts.collectAsStateWithLifecycle()
    val redmi by vm.redmiStatus.collectAsStateWithLifecycle()
    var filter by remember { mutableStateOf(WorkoutFilter.ALL) }

    val filtered = remember(workouts, filter) {
        when (filter) {
            WorkoutFilter.ALL -> workouts
            WorkoutFilter.RUN -> workouts.filter { it.sportKind.contains("RUN") || it.sportKind == "TREADMILL" }
            WorkoutFilter.SWIM -> workouts.filter { it.sportKind.contains("SWIM") }
            WorkoutFilter.OTHER -> workouts.filter {
                !it.sportKind.contains("RUN") && it.sportKind != "TREADMILL" && !it.sportKind.contains("SWIM")
            }
        }
    }

    val totalMeters = remember(filtered) { filtered.sumOf { it.distanceMeters } }
    val totalDurationSec = remember(filtered) { filtered.sumOf { it.durationSec } }

    val redmiConnected = redmi.state == XiaomiWatchClient.ConnectionState.CONNECTED ||
        redmi.state == XiaomiWatchClient.ConnectionState.SYNCING

    WhoopAtmosphericSurface(
        tintColor = TaktColors.StrainBlue,
        intensity = 0.14f,
        modifier = Modifier.fillMaxSize()
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding(),
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp)
        ) {
            item {
                Box(
                    modifier = Modifier.fillMaxWidth(),
                    contentAlignment = Alignment.Center
                ) {
                    Box(modifier = Modifier.align(Alignment.CenterStart)) {
                        WhoopAvatarButton(onClick = onOpenDevices)
                    }
                    Text(
                        text = "СПОРТ",
                        style = MaterialTheme.typography.labelMedium,
                        color = TaktColors.TextPrimary
                    )
                }
            }

            if (workouts.any { it.isDemo } || daily?.isDemo == true) {
                item { DemoModeNoticeBar(onConnectDevices = onOpenDevices) }
            }

            // Volume summary for the current filter
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    HeroKpiCell(
                        "ДИСТАНЦИЯ",
                        if (totalMeters > 0) TaktFormatters.distanceValue(totalMeters) else "—",
                        if (totalMeters >= 1000) "км" else if (totalMeters > 0) "м" else null
                    )
                    HeroKpiCell("ВРЕМЯ", TaktFormatters.durationMs(totalDurationSec))
                    HeroKpiCell("СЕССИЙ", filtered.size.toString())
                }
            }

            // VO2 Max endurance trend (WHOOP Healthspan-style + Redmi Watch anchor)
            item {
                Vo2MaxTrendCard(days = recentDays, workouts = workouts, onOpenMetric = onOpenMetric)
            }

            item {
                LazyRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(WorkoutFilter.entries) { f ->
                        val reduced = LocalReducedMotion.current
                        val selected = filter == f
                        val bg by animateColorAsState(
                            targetValue = if (selected) Color(0xFF262F3B) else Color(0xFF14181E),
                            animationSpec = TaktMotion.colorSpec(TaktMotion.DurationFeedbackMs, reduced),
                            label = "filterBg"
                        )
                        Box(
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .clip(RoundedCornerShape(99.dp))
                                .background(bg)
                                .selectable(selected = selected, role = Role.Tab) { filter = f }
                                .padding(horizontal = 16.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = f.labelRu,
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                color = if (selected) TaktColors.PureWhite else TaktColors.TextSecondary,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }
            }

            if (filtered.isEmpty()) {
                item {
                    val watchNotReady = !redmiConnected && redmi.batteryPct == null
                    TaktBlock {
                        Text(
                            text = "Нет тренировок",
                            style = MaterialTheme.typography.titleMedium,
                            color = TaktColors.TextPrimary
                        )
                        if (watchNotReady) {
                            Spacer(Modifier.height(12.dp))
                            Button(
                                onClick = onOpenDevices,
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                shape = RoundedCornerShape(10.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = TaktColors.PureWhite,
                                    contentColor = Color.Black
                                )
                            ) {
                                Text("Подключить часы", style = MaterialTheme.typography.labelLarge)
                            }
                        }
                    }
                }
            } else {
                itemsIndexed(filtered, key = { _, w -> w.id }) { _, workout ->
                    WhoopWorkoutWell(
                        workout = workout,
                        modifier = Modifier.animateItem(),
                        onClick = { onOpenWorkoutDetail(workout.id) }
                    )
                }
            }
        }
    }
}

@Composable
private fun WhoopWorkoutWell(
    workout: WorkoutEntity,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val iconTint = when {
        workout.sportKind.contains("SWIM") -> TaktColors.SleepBlue
        workout.sportKind.contains("RUN") || workout.sportKind == "TREADMILL" -> TaktColors.StrainBlue
        else -> TaktColors.TextSecondary
    }

    TaktBlock(modifier = modifier, onClick = onClick, padding = 16.dp) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.weight(1f)
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(TaktColors.SurfaceElevated),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = sportIcon(workout.sportKind),
                        contentDescription = null,
                        tint = iconTint,
                        modifier = Modifier.size(20.dp)
                    )
                }
                Column {
                    Text(
                        text = workout.sportTitleRu,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = TaktColors.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = TaktFormatters.russianDateShort(workout.dateIso),
                        style = MaterialTheme.typography.bodySmall,
                        color = TaktColors.TextSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Spacer(Modifier.width(10.dp))
            Text(
                text = String.format(Locale.US, "%.1f", workout.strainImpact),
                style = TaktNumericStyles.DialSecondary,
                color = TaktColors.StrainBlue
            )
        }

        Spacer(Modifier.height(14.dp))
        HorizontalDivider(thickness = 0.75.dp, color = TaktColors.Hairline)
        Spacer(Modifier.height(12.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(28.dp)
        ) {
            if (workout.distanceMeters > 0) {
                HeroKpiCell(
                    "ДИСТАНЦИЯ",
                    TaktFormatters.distanceValue(workout.distanceMeters),
                    if (workout.distanceMeters >= 1000) "км" else "м"
                )
            }
            HeroKpiCell("ВРЕМЯ", TaktFormatters.durationMs(workout.durationSec))
        }
    }
}

/** How did this workout go: hero numbers, HR zones, route, splits, swim laps. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WorkoutDetailScreen(
    workoutId: Long,
    vm: TaktViewModel,
    onOpenMetric: (MetricKind, String?) -> Unit,
    onBack: () -> Unit
) {
    val workout by vm.observeWorkout(workoutId).collectAsStateWithLifecycle(initialValue = null)
    val algo by vm.algoParams.collectAsStateWithLifecycle()

    WhoopAtmosphericSurface(
        tintColor = TaktColors.StrainBlue,
        intensity = 0.14f,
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
                title = {}
            )

            val w = workout
            if (w == null) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "Загрузка…",
                        style = MaterialTheme.typography.bodyMedium,
                        color = TaktColors.TextSecondary
                    )
                }
                return@Column
            }

            val gps = remember(w.gpsPointsJson) {
                runCatching { sharedWorkoutJson.decodeFromString<List<TaktRepository.GpsPointDto>>(w.gpsPointsJson) }
                    .getOrDefault(emptyList())
            }
            val splits = remember(w.kmSplitsJson) {
                runCatching { sharedWorkoutJson.decodeFromString<List<TaktRepository.KmSplitDto>>(w.kmSplitsJson) }
                    .getOrDefault(emptyList())
            }
            val swimLaps = remember(w.swimLapsJson) {
                runCatching { sharedWorkoutJson.decodeFromString<List<TaktRepository.SwimLapDto>>(w.swimLapsJson) }
                    .getOrDefault(emptyList())
            }
            val hrZones = remember(w.hrZonesSecCsv) { HrZonesMeta.parseCsv(w.hrZonesSecCsv) }
            val hrSeries = remember(gps, splits, swimLaps) {
                val fromGps = gps.mapNotNull { it.hr }
                if (fromGps.size >= 4) fromGps
                else splits.mapNotNull { it.hr }.ifEmpty { swimLaps.mapNotNull { it.hr } }
            }
            val isSwim = w.sportKind.contains("SWIM")
            // Secondary numbers not already in the hero / HR card; only those the watch recorded.
            val dynamics = remember(w) {
                listOfNotNull(
                    w.avgCadenceSpm?.let { Triple("КАДЕНС", it.toString(), "/мин") },
                    w.avgStrideCm?.let { Triple("ШАГ", it.toString(), "см") },
                    w.elevationGainM?.let { Triple("НАБОР", "+$it", "м") },
                    w.bestPaceSecPerKm?.let { Triple("ЛУЧШ. ТЕМП", TaktFormatters.paceCompact(it), "/км") },
                    w.vo2Max?.let { Triple("VO2 MAX", it.toString(), "мл/кг") },
                    w.aerobicEffect?.let { Triple("АЭРОБ.", String.format(Locale.US, "%.1f", it), "из 5") },
                    w.anaerobicEffect?.let { Triple("АНАЭРОБ.", String.format(Locale.US, "%.1f", it), "из 5") }
                )
            }

            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 28.dp + navBottom),
                verticalArrangement = Arrangement.spacedBy(20.dp)
            ) {
                item {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.Bottom
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = w.sportTitleRu,
                                    style = MaterialTheme.typography.headlineMedium,
                                    color = TaktColors.PureWhite
                                )
                                Spacer(Modifier.height(3.dp))
                                Text(
                                    text = "${TaktFormatters.russianDateShort(w.dateIso)} · ${w.calories} ккал",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = TaktColors.TextSecondary,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .clickable(role = Role.Button) { onOpenMetric(MetricKind.ENERGY, w.dateIso) }
                                )
                            }
                            Spacer(Modifier.width(12.dp))
                            Column(
                                horizontalAlignment = Alignment.End,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable(role = Role.Button) { onOpenMetric(MetricKind.STRAIN, w.dateIso) }
                            ) {
                                Text(
                                    text = String.format(Locale.US, "%.1f", w.strainImpact),
                                    style = MaterialTheme.typography.displayLarge,
                                    color = TaktColors.StrainBlue
                                )
                                Text(
                                    text = "НАГРУЗКА",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = TaktColors.TextSecondary
                                )
                            }
                        }

                        Spacer(Modifier.height(18.dp))
                        HorizontalDivider(thickness = 0.75.dp, color = TaktColors.Hairline)
                        Spacer(Modifier.height(14.dp))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            HeroKpiCell(
                                label = "ДИСТАНЦИЯ",
                                value = if (w.distanceMeters > 0) TaktFormatters.distanceValue(w.distanceMeters) else "—",
                                unit = if (w.distanceMeters >= 1000) "км" else if (w.distanceMeters > 0) "м" else null
                            )
                            HeroKpiCell(
                                label = if (isSwim) "SWOLF" else "ТЕМП",
                                value = if (isSwim) (w.avgSwolf?.toString() ?: "—") else TaktFormatters.paceCompact(w.avgPaceSecPerKm)
                            )
                            HeroKpiCell("ВРЕМЯ", TaktFormatters.durationMs(w.durationSec))
                            HeroKpiCell("СР. ЧСС", w.avgHr?.toString() ?: "—")
                        }
                    }
                }

                item {
                    HrZonesCard(
                        hrZonesSec = hrZones,
                        maxHrBpm = algo.maxHrBpm,
                        avgHr = w.avgHr,
                        maxHr = w.maxHr,
                        hrSeries = hrSeries,
                        durationSec = w.durationSec
                    )
                }

                if (gps.size >= 2) {
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            WhoopSectionHeader(title = "Маршрут")
                            TaktBlock(padding = 12.dp) {
                                GpsRouteCanvas(points = gps, maxHrBpm = algo.maxHrBpm)
                            }
                        }
                    }
                }

                if (splits.isNotEmpty()) {
                    item {
                        val minP = splits.minOf { it.pace }.coerceAtLeast(180)
                        val maxP = splits.maxOf { it.pace }.coerceAtLeast(minP + 10)
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            WhoopSectionHeader(title = "Сплиты")
                            TaktBlock(padding = 16.dp) {
                                splits.forEachIndexed { idx, sp ->
                                    val norm = 1f - ((sp.pace - minP).toFloat() / (maxP - minP).toFloat()).coerceIn(0f, 1f)
                                    val widthFrac = 0.34f + norm * 0.66f
                                    val zColor = sp.hr?.let { HrZonesMeta.colorForHr(it, algo.maxHrBpm) } ?: TaktColors.StrainBlue
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(vertical = 7.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = "${sp.km} км",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = TaktColors.TextSecondary,
                                            maxLines = 1,
                                            modifier = Modifier.widthIn(min = 44.dp)
                                        )
                                        AnimatedMetricBar(
                                            fraction = widthFrac,
                                            color = zColor,
                                            modifier = Modifier.weight(1f)
                                        )
                                        Spacer(Modifier.width(12.dp))
                                        Text(
                                            text = "${sp.pace / 60}:${(sp.pace % 60).toString().padStart(2, '0')}",
                                            style = TaktNumericStyles.CompactMetric,
                                            color = TaktColors.PureWhite,
                                            maxLines = 1,
                                            modifier = Modifier.widthIn(min = 42.dp),
                                            textAlign = TextAlign.End
                                        )
                                        Spacer(Modifier.width(8.dp))
                                        Text(
                                            text = sp.hr?.toString() ?: "—",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = TaktColors.TextSecondary,
                                            maxLines = 1,
                                            modifier = Modifier.widthIn(min = 30.dp),
                                            textAlign = TextAlign.End
                                        )
                                    }
                                    if (idx < splits.lastIndex) {
                                        HorizontalDivider(thickness = 0.5.dp, color = TaktColors.Hairline)
                                    }
                                }
                            }
                        }
                    }
                }

                if (dynamics.isNotEmpty()) {
                    item {
                        val rows = dynamics.chunked(4)
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            WhoopSectionHeader(title = "Динамика")
                            TaktBlock(padding = 0.dp) {
                                rows.forEachIndexed { rowIdx, cells ->
                                    if (rowIdx > 0) TaktRowDivider()
                                    MetricRail {
                                        cells.forEachIndexed { i, (label, value, unit) ->
                                            if (i > 0) DetailRailDivider()
                                            MetricRailCell(label, value, unit, Modifier.weight(1f))
                                        }
                                        // Keep column widths stable on a partial last row.
                                        repeat(4 - cells.size) { Spacer(Modifier.weight(1f)) }
                                    }
                                }
                            }
                        }
                    }
                }

                if (isSwim) {
                    item {
                        val laps = swimLaps.take(12)
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            WhoopSectionHeader(title = "Бассейн", trailing = w.swimStyleRu)
                            TaktBlock(padding = 0.dp) {
                                MetricRail {
                                    MetricRailCell("ДЛИНА", "${w.poolLengthMeters ?: 25}", "м", Modifier.weight(1f))
                                    DetailRailDivider()
                                    MetricRailCell("ОТРЕЗКОВ", "${w.swimLaps ?: swimLaps.size}", null, Modifier.weight(1f))
                                    DetailRailDivider()
                                    MetricRailCell("ГРЕБКИ", "${w.totalStrokes ?: 0}", null, Modifier.weight(1f))
                                }
                                if (laps.isNotEmpty()) {
                                    TaktRowDivider(inset = 16.dp)
                                    laps.forEachIndexed { idx, lap ->
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 16.dp, vertical = 12.dp),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text("${lap.lap}", style = MaterialTheme.typography.bodySmall, color = TaktColors.TextSecondary)
                                            Text(
                                                text = "${lap.sec} сек · ${lap.strokes} гр · SWOLF ${lap.swolf}",
                                                style = MaterialTheme.typography.bodySmall,
                                                fontWeight = FontWeight.Medium,
                                                color = TaktColors.TextPrimary
                                            )
                                        }
                                        if (idx < laps.lastIndex) TaktRowDivider(inset = 16.dp)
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
private fun HeroKpiCell(label: String, value: String, unit: String? = null) {
    Column {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = TaktColors.TextSecondary
        )
        Spacer(Modifier.height(3.dp))
        Text(
            text = buildAnnotatedString {
                append(value)
                if (unit != null) {
                    withStyle(
                        SpanStyle(
                            fontFamily = TaktFonts.GolosUi,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Normal,
                            color = TaktColors.TextSecondary
                        )
                    ) {
                        append(" $unit")
                    }
                }
            },
            style = TaktNumericStyles.RailMetric,
            color = TaktColors.TextPrimary
        )
    }
}

@Composable
private fun MetricRail(content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min)
            .heightIn(min = 78.dp)
            .padding(horizontal = 6.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        content = content
    )
}

@Composable
private fun MetricRailCell(label: String, value: String, unit: String?, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.padding(horizontal = 2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = TaktColors.TextSecondary, maxLines = 1)
        Spacer(Modifier.height(3.dp))
        Text(text = value, style = TaktNumericStyles.RailMetric, color = TaktColors.TextPrimary, maxLines = 1)
        if (unit != null) {
            Text(unit, style = MaterialTheme.typography.labelSmall, color = TaktColors.TextTertiary, maxLines = 1)
        }
    }
}

@Composable
private fun DetailRailDivider() {
    Box(
        modifier = Modifier
            .width(0.75.dp)
            .fillMaxHeight(0.65f)
            .background(TaktColors.Hairline)
    )
}

private fun sportIcon(sportKind: String): ImageVector = when {
    sportKind.contains("SWIM") -> Icons.Rounded.Pool
    sportKind.contains("CYCLING") -> Icons.AutoMirrored.Rounded.DirectionsBike
    sportKind.contains("WALK") || sportKind.contains("HIKE") -> Icons.AutoMirrored.Rounded.DirectionsWalk
    sportKind.contains("RUN") || sportKind == "TREADMILL" -> Icons.AutoMirrored.Rounded.DirectionsRun
    else -> Icons.Rounded.FitnessCenter
}


/** VO2 Max endurance trend: 30-day bars (hold to scrub) + tier, 30d delta, and 14d RHR. */
@Composable
private fun Vo2MaxTrendCard(
    days: List<dev.takt.app.data.db.DailySummaryEntity>,
    workouts: List<WorkoutEntity>,
    onOpenMetric: (MetricKind, String?) -> Unit
) {
    val dates = remember { metricWindowDates() }
    val report = remember(days, workouts) {
        dev.takt.app.compute.strain.Vo2MaxEstimator.estimateSeries(days = days, workouts = workouts)
    }
    val values = remember(report.dailySeries, dates) { dates.map { report.dailySeries[it] } }
    val present = values.filterNotNull()
    val avg = remember(present) { present.takeIf { it.isNotEmpty() }?.average() }
    val latestIdx = values.indexOfLast { it != null }
    var scrubIdx by remember { mutableStateOf<Int?>(null) }
    val shownIdx = scrubIdx ?: latestIdx

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        WhoopSectionHeader(
            title = "VO2 Max · выносливость",
            trailing = shownIdx.takeIf { it >= 0 }?.let { i ->
                val v = values[i]
                "${TaktFormatters.russianDateShort(dates[i])} · ${v?.let { MetricKind.VO2_MAX.formatWithUnit(it) } ?: "—"}"
            },
            trailingColor = if (scrubIdx != null) TaktColors.PureWhite else TaktColors.TextSecondary
        )
        TaktBlock(padding = 14.dp, onClick = { onOpenMetric(MetricKind.VO2_MAX, report.latestDateIso) }) {
            if (present.isEmpty()) {
                Text(
                    text = "Нужно несколько ночей с пульсом покоя или пробежка с часами",
                    style = MaterialTheme.typography.bodySmall,
                    color = TaktColors.TextSecondary
                )
            } else {
                MetricBarChart(
                    kind = MetricKind.VO2_MAX,
                    dates = dates,
                    values = values,
                    average = avg,
                    height = 144.dp,
                    onScrub = { scrubIdx = it }
                )
            }
        }
        TaktBlock(padding = 0.dp) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(IntrinsicSize.Min)
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Vo2Cell(
                    label = "Уровень",
                    value = report.tierLabelRu,
                    modifier = Modifier.weight(1f)
                ) { onOpenMetric(MetricKind.VO2_MAX, report.latestDateIso) }
                Vo2Cell(
                    label = "Тренд 30 дн.",
                    value = report.delta30d?.let { d ->
                        val sign = if (d > 0) "+" else ""
                        String.format(Locale.US, "%s%.1f", sign, d)
                    } ?: "—",
                    modifier = Modifier.weight(1f)
                ) { onOpenMetric(MetricKind.VO2_MAX, null) }
                Vo2Cell(
                    label = "Пульс покоя",
                    value = report.latestRhr14d?.let { String.format(Locale.US, "%.0f уд/м", it) } ?: "—",
                    modifier = Modifier.weight(1f)
                ) { onOpenMetric(MetricKind.RHR, report.latestDateIso) }
            }
        }
    }
}

@Composable
private fun Vo2Cell(label: String, value: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = 64.dp)
            .padding(vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(value, style = TaktNumericStyles.RailMetric, color = TaktColors.TextPrimary, maxLines = 1)
        Spacer(Modifier.height(2.dp))
        Text(label, style = MaterialTheme.typography.labelSmall, color = TaktColors.TextSecondary, maxLines = 1)
    }
}
