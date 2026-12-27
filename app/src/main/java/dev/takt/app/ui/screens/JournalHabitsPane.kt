package dev.takt.app.ui.screens

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.LocalFireDepartment
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.takt.app.compute.HabitStreakCalculator
import dev.takt.app.data.db.HabitEntity
import dev.takt.app.ui.TaktViewModel
import dev.takt.app.ui.components.AnimatedMetricBar
import dev.takt.app.ui.components.TaktBlock
import dev.takt.app.ui.components.WhoopImpactRow
import dev.takt.app.ui.components.WhoopSectionHeader
import dev.takt.app.ui.theme.TaktColors
import dev.takt.app.ui.theme.TaktNumericStyles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.time.LocalDate

private const val INSIGHT_MIN_DAYS = 5
private const val HOLD_CHECK_MS = 360
private const val HOLD_TILE_MS = 280

private val HABIT_ACCENTS = listOf(
    "#1CD760", // green
    "#15A0F0", // blue
    "#BE96F5", // purple
    "#FF9F0A", // orange
    "#F5C518"  // yellow
)

private fun parseHabitColor(hex: String): Color = runCatching {
    Color(android.graphics.Color.parseColor(hex))
}.getOrDefault(TaktColors.RecoveryGreen)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun JournalHabitsPane(
    vm: TaktViewModel,
    onOpenDevices: () -> Unit,
    modifier: Modifier = Modifier
) {
    val habits by vm.habits.collectAsStateWithLifecycle()
    val completedLogs by vm.allCompletedHabitLogs.collectAsStateWithLifecycle()
    val entries by vm.journalEntries.collectAsStateWithLifecycle()
    val impacts by vm.factorImpacts.collectAsStateWithLifecycle()

    val today = remember { LocalDate.now() }
    val todayIso = remember(today) { today.toString() }

    val datesByHabit = remember(completedLogs) {
        completedLogs.groupBy({ it.habitKey }, { it.dateIso }).mapValues { it.value.toSet() }
    }
    val progressByHabit = remember(habits, datesByHabit, today) {
        habits.associate { h ->
            h.key to HabitStreakCalculator.compute(datesByHabit[h.key].orEmpty(), today)
        }
    }
    val doneTodayCount = remember(progressByHabit) {
        progressByHabit.values.count { it.doneToday }
    }

    var selectedHabitKey by remember { mutableStateOf<String?>(null) }
    val selectedHabit = remember(habits, selectedHabitKey) {
        habits.firstOrNull { it.key == selectedHabitKey }
    }
    var editorOpen by remember { mutableStateOf(false) }
    var editingHabit by remember { mutableStateOf<HabitEntity?>(null) }
    var deleteConfirmHabit by remember { mutableStateOf<HabitEntity?>(null) }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                WhoopSectionHeader(
                    title = "Привычки",
                    trailing = if (habits.isNotEmpty()) "$doneTodayCount/${habits.size}" else null,
                    modifier = Modifier.weight(1f)
                )
                IconButton(onClick = {
                    editingHabit = null
                    editorOpen = true
                }) {
                    Icon(
                        Icons.Rounded.Add,
                        contentDescription = "Добавить привычку",
                        tint = TaktColors.TextPrimary,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }

        if (habits.isEmpty()) {
            item {
                TaktBlock(padding = 16.dp) {
                    Text(
                        text = "Нет привычек",
                        style = MaterialTheme.typography.bodySmall,
                        color = TaktColors.TextTertiary
                    )
                }
            }
        } else {
            items(habits, key = { it.key }) { habit ->
                val progress = progressByHabit[habit.key]
                    ?: HabitStreakCalculator.compute(emptySet(), today)
                HabitCard(
                    habit = habit,
                    progress = progress,
                    accent = parseHabitColor(habit.colorHex),
                    onHoldToggleToday = {
                        vm.toggleHabitForDate(todayIso, habit.key, !progress.doneToday, showUndo = true)
                    },
                    onQuickTapHint = { vm.showHabitHoldHint() },
                    onOpenDetail = { selectedHabitKey = habit.key }
                )
            }
        }

        if (impacts.isNotEmpty() || entries.isNotEmpty()) {
            item {
                Spacer(Modifier.height(8.dp))
                val logged = entries.size.coerceAtMost(INSIGHT_MIN_DAYS)
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    WhoopSectionHeader(
                        title = "Влияние",
                        trailing = if (impacts.isEmpty()) "$logged/$INSIGHT_MIN_DAYS дн" else null
                    )
                    TaktBlock(padding = 16.dp) {
                        if (impacts.isNotEmpty()) {
                            val top = impacts.take(6)
                            top.forEachIndexed { idx, impact ->
                                WhoopImpactRow(impact)
                                if (idx < top.lastIndex) Spacer(Modifier.height(14.dp))
                            }
                        } else {
                            AnimatedMetricBar(
                                fraction = logged / INSIGHT_MIN_DAYS.toFloat(),
                                color = TaktColors.PureWhite
                            )
                        }
                    }
                }
            }
        }
    }

    if (selectedHabit != null) {
        val progress = progressByHabit[selectedHabit.key]
            ?: HabitStreakCalculator.compute(emptySet(), today)
        val accent = parseHabitColor(selectedHabit.colorHex)
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { selectedHabitKey = null },
            sheetState = sheetState,
            containerColor = TaktColors.Surface
        ) {
            HabitDetailSheetContent(
                habit = selectedHabit,
                progress = progress,
                accent = accent,
                onEdit = {
                    editingHabit = selectedHabit
                    editorOpen = true
                },
                onRequestDelete = {
                    deleteConfirmHabit = selectedHabit
                },
                onHoldToggleDate = { dateIso, nextDone ->
                    vm.toggleHabitForDate(dateIso, selectedHabit.key, nextDone, showUndo = true)
                },
                onQuickTapHint = { vm.showHabitHoldHint() }
            )
        }
    }

    if (editorOpen) {
        HabitEditorDialog(
            existing = editingHabit,
            onDismiss = { editorOpen = false },
            onSave = { name, colorHex ->
                val cur = editingHabit
                if (cur == null) {
                    vm.addHabit(name, colorHex)
                } else {
                    vm.updateHabit(cur.key, name, colorHex)
                }
                editorOpen = false
            }
        )
    }

    deleteConfirmHabit?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteConfirmHabit = null },
            containerColor = TaktColors.Surface,
            title = { Text("Удалить привычку?", color = TaktColors.PureWhite) },
            text = { Text(target.labelRu, color = TaktColors.TextSecondary) },
            confirmButton = {
                Button(
                    onClick = {
                        vm.archiveHabitWithUndo(target.key, target.labelRu)
                        deleteConfirmHabit = null
                        if (selectedHabitKey == target.key) selectedHabitKey = null
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = TaktColors.AlertRed,
                        contentColor = Color.White
                    )
                ) { Text("Удалить") }
            },
            dismissButton = {
                TextButton(onClick = { deleteConfirmHabit = null }) {
                    Text("Отмена", color = TaktColors.TextSecondary)
                }
            }
        )
    }
}

@Composable
private fun HabitCard(
    habit: HabitEntity,
    progress: HabitStreakCalculator.HabitProgress,
    accent: Color,
    onHoldToggleToday: () -> Unit,
    onQuickTapHint: () -> Unit,
    onOpenDetail: () -> Unit
) {
    TaktBlock(onClick = onOpenDetail, padding = 14.dp) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = habit.labelRu,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Medium,
                    color = TaktColors.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(3.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.LocalFireDepartment,
                        contentDescription = null,
                        tint = if (progress.currentStreak > 0) accent else TaktColors.TextTertiary,
                        modifier = Modifier.size(15.dp)
                    )
                    Text(
                        text = "${progress.currentStreak} дн",
                        style = TaktNumericStyles.CompactMetric,
                        color = if (progress.currentStreak > 0) TaktColors.TextPrimary else TaktColors.TextTertiary
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
            HabitHoldCheckButton(
                checked = progress.doneToday,
                accent = accent,
                onComplete = onHoldToggleToday,
                onQuickTap = onQuickTapHint
            )
        }

        Spacer(Modifier.height(12.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            progress.last7Days.forEach { dot ->
                Column(
                    modifier = Modifier.weight(1f),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = dot.dayOfWeekShortRu,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (dot.isToday) TaktColors.PureWhite else TaktColors.TextTertiary
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(22.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .background(if (dot.completed) accent else TaktColors.SurfaceElevated)
                    )
                }
            }
        }
    }
}

/**
 * Press-and-hold check ring to prevent accidental taps while scrolling.
 * Quick taps show a brief hint without toggling; TalkBack exposes standard onClick.
 */
@Composable
private fun HabitHoldCheckButton(
    checked: Boolean,
    accent: Color,
    onComplete: () -> Unit,
    onQuickTap: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val holdProgress = remember { Animatable(0f) }

    Box(
        modifier = Modifier
            .size(48.dp)
            .semantics {
                contentDescription = if (checked) "Выполнено сегодня" else "Не выполнено сегодня"
                onClick(label = if (checked) "Снять отметку" else "Отметить выполненным") {
                    onComplete()
                    true
                }
            }
            .pointerInput(checked, onComplete) {
                detectTapGestures(
                    onPress = {
                        var fired = false
                        val job = scope.launch {
                            holdProgress.snapTo(0f)
                            try {
                                holdProgress.animateTo(
                                    targetValue = 1f,
                                    animationSpec = tween(HOLD_CHECK_MS, easing = LinearEasing)
                                )
                                fired = true
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                onComplete()
                            } catch (_: CancellationException) {
                                // Released or cancelled by scroll
                            }
                        }
                        val released = tryAwaitRelease()
                        job.cancel()
                        scope.launch { holdProgress.snapTo(0f) }
                        if (released && !fired) {
                            onQuickTap()
                        }
                    }
                )
            },
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.size(42.dp)) {
            val stroke = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round)
            val inset = stroke.width / 2f
            val arcSize = Size(size.width - stroke.width, size.height - stroke.width)
            drawCircle(
                color = if (checked) accent else TaktColors.SurfaceElevated,
                radius = size.minDimension / 2f - 4.dp.toPx()
            )
            if (holdProgress.value > 0.01f) {
                drawArc(
                    color = if (checked) TaktColors.PureWhite else accent,
                    startAngle = -90f,
                    sweepAngle = 360f * holdProgress.value,
                    useCenter = false,
                    topLeft = Offset(inset, inset),
                    size = arcSize,
                    style = stroke
                )
            }
        }
        Icon(
            imageVector = Icons.Rounded.Check,
            contentDescription = null,
            tint = if (checked) Color.Black else TaktColors.TextTertiary,
            modifier = Modifier.size(18.dp)
        )
    }
}

@Composable
private fun HabitDetailSheetContent(
    habit: HabitEntity,
    progress: HabitStreakCalculator.HabitProgress,
    accent: Color,
    onEdit: () -> Unit,
    onRequestDelete: () -> Unit,
    onHoldToggleDate: (dateIso: String, nextDone: Boolean) -> Unit,
    onQuickTapHint: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 20.dp, end = 20.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = habit.labelRu,
                style = MaterialTheme.typography.headlineSmall,
                color = TaktColors.PureWhite,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            IconButton(onClick = onEdit) {
                Icon(Icons.Rounded.Edit, contentDescription = "Изменить привычку", tint = TaktColors.TextSecondary)
            }
            IconButton(onClick = onRequestDelete) {
                Icon(Icons.Rounded.DeleteOutline, contentDescription = "Удалить привычку", tint = TaktColors.AlertRed)
            }
        }

        // 3-KPI streak rail
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(TaktColors.Background)
                .height(IntrinsicSize.Min)
                .padding(vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            HabitStatCell("Подряд", "${progress.currentStreak} дн", Modifier.weight(1f))
            Box(Modifier.width(0.75.dp).fillMaxHeight(0.65f).background(TaktColors.Hairline))
            HabitStatCell("Рекорд", "${progress.bestStreak} дн", Modifier.weight(1f))
            Box(Modifier.width(0.75.dp).fillMaxHeight(0.65f).background(TaktColors.Hairline))
            HabitStatCell("30 дней", "${progress.rate30dPct}%", Modifier.weight(1f))
        }

        // 28-day heatmap (4 x 7), hold tile to backfill/undo
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            WhoopSectionHeader(title = "28 дней")
            val rows = progress.last28Days.chunked(7)
            rows.forEach { week ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    week.forEach { dot ->
                        HabitHoldTile(
                            dot = dot,
                            accent = accent,
                            onComplete = { onHoldToggleDate(dot.dateIso, !dot.completed) },
                            onQuickTap = onQuickTapHint,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun HabitStatCell(label: String, value: String, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(text = value, style = TaktNumericStyles.DialSecondary, color = TaktColors.PureWhite)
        Spacer(Modifier.height(2.dp))
        Text(text = label, style = MaterialTheme.typography.labelSmall, color = TaktColors.TextSecondary)
    }
}

@Composable
private fun HabitHoldTile(
    dot: HabitStreakCalculator.DayDot,
    accent: Color,
    onComplete: () -> Unit,
    onQuickTap: () -> Unit,
    modifier: Modifier = Modifier
) {
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val holdProgress = remember { Animatable(0f) }

    Box(
        modifier = modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(if (dot.completed) accent else TaktColors.Background)
            .then(
                if (dot.isToday && !dot.completed) {
                    Modifier.border(1.dp, TaktColors.TextSecondary, RoundedCornerShape(8.dp))
                } else Modifier
            )
            .semantics {
                contentDescription = "${dot.dayOfMonth} ${dot.dayOfWeekShortRu}, ${if (dot.completed) "выполнено" else "нет"}"
                onClick(label = if (dot.completed) "Снять отметку" else "Отметить") {
                    onComplete()
                    true
                }
            }
            .pointerInput(dot.dateIso, dot.completed) {
                detectTapGestures(
                    onPress = {
                        var fired = false
                        val job = scope.launch {
                            holdProgress.snapTo(0f)
                            try {
                                holdProgress.animateTo(
                                    targetValue = 1f,
                                    animationSpec = tween(HOLD_TILE_MS, easing = LinearEasing)
                                )
                                fired = true
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                onComplete()
                            } catch (_: CancellationException) {
                            }
                        }
                        val released = tryAwaitRelease()
                        job.cancel()
                        scope.launch { holdProgress.snapTo(0f) }
                        if (released && !fired) onQuickTap()
                    }
                )
            },
        contentAlignment = Alignment.Center
    ) {
        if (holdProgress.value > 0.01f) {
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .background(
                        if (dot.completed) Color.Black.copy(alpha = 0.25f * holdProgress.value)
                        else accent.copy(alpha = 0.35f * holdProgress.value)
                    )
            )
        }
        Text(
            text = "${dot.dayOfMonth}",
            style = TaktNumericStyles.CompactMetric,
            color = if (dot.completed) Color.Black else TaktColors.TextSecondary
        )
    }
}

@Composable
private fun HabitEditorDialog(
    existing: HabitEntity?,
    onDismiss: () -> Unit,
    onSave: (name: String, colorHex: String) -> Unit
) {
    var name by remember { mutableStateOf(existing?.labelRu.orEmpty()) }
    var colorHex by remember { mutableStateOf(existing?.colorHex ?: HABIT_ACCENTS.first()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = TaktColors.Surface,
        title = {
            Text(if (existing == null) "Новая привычка" else "Привычка", color = TaktColors.PureWhite)
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    singleLine = true,
                    placeholder = { Text("Название", color = TaktColors.TextTertiary) },
                    shape = RoundedCornerShape(10.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = TaktColors.TextSecondary,
                        unfocusedBorderColor = TaktColors.Hairline,
                        focusedContainerColor = TaktColors.Background,
                        unfocusedContainerColor = TaktColors.Background,
                        focusedTextColor = TaktColors.TextPrimary,
                        unfocusedTextColor = TaktColors.TextPrimary
                    )
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    HABIT_ACCENTS.forEach { hex ->
                        val c = parseHabitColor(hex)
                        val selected = hex.equals(colorHex, ignoreCase = true)
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .clip(CircleShape)
                                .clickable(role = Role.RadioButton) { colorHex = hex }
                                .semantics { contentDescription = "Цвет привычки" },
                            contentAlignment = Alignment.Center
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(34.dp)
                                    .then(
                                        if (selected) Modifier.border(2.dp, TaktColors.PureWhite, CircleShape)
                                        else Modifier
                                    ),
                                contentAlignment = Alignment.Center
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(24.dp)
                                        .clip(CircleShape)
                                        .background(c)
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = name.isNotBlank(),
                onClick = { onSave(name.trim(), colorHex) },
                colors = ButtonDefaults.buttonColors(
                    containerColor = TaktColors.PureWhite,
                    contentColor = Color.Black,
                    disabledContainerColor = TaktColors.SurfaceElevated,
                    disabledContentColor = TaktColors.TextTertiary
                )
            ) { Text("Сохранить") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Отмена", color = TaktColors.TextSecondary) }
        }
    )
}
