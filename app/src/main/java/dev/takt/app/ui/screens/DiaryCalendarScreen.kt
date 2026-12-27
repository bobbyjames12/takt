package dev.takt.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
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
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Repeat
import androidx.compose.material.icons.rounded.Today
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.takt.app.data.CalendarRecurrence
import dev.takt.app.data.TaskOccurrence
import dev.takt.app.data.db.DayNoteEntity
import dev.takt.app.ui.TaktViewModel
import dev.takt.app.ui.components.TaktFormatters
import dev.takt.app.ui.theme.TaktColors
import dev.takt.app.ui.theme.TaktNumericStyles
import kotlinx.coroutines.launch
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAdjusters
import java.util.Locale

private const val PAGE_COUNT = 521
private const val CENTER_PAGE = 260
private val DIARY_DAY_NAMES = listOf("ПОНЕДЕЛЬНИК", "ВТОРНИК", "СРЕДА", "ЧЕТВЕРГ", "ПЯТНИЦА", "СУББОТА", "ВОСКРЕСЕНЬЕ")
private val LINE_HEIGHT = 48.dp
private val TIME_COL = 44.dp
private val MARK_COL = 40.dp
private val MarginRed = Color(0xFFFF4567).copy(alpha = 0.42f)

/** One ruled line in a diary day: a task occurrence or a watch-synced note. */
private sealed interface DiaryLine {
    val sortMinute: Int
    data class Task(val occ: TaskOccurrence) : DiaryLine {
        override val sortMinute: Int get() = occ.task.startMinuteOfDay ?: -1
    }
    data class Note(val note: DayNoteEntity) : DiaryLine {
        override val sortMinute: Int get() = note.hour * 60 + note.minute
    }
}

/**
 * Calendar in the form factor of a school diary («дневник»): a week spread — Mon–Wed on the left page,
 * Thu–Sat on the right, Sunday along the bottom. Each day is a ruled block «время | задача | отметка».
 * Swipe to turn weeks.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DiaryCalendarScreen(vm: TaktViewModel, onBack: () -> Unit) {
    val tasks by vm.calendarTasks.collectAsStateWithLifecycle()
    val notes by vm.dayNotes.collectAsStateWithLifecycle()

    val today = remember { LocalDate.now() }
    val thisMonday = remember(today) { today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)) }
    val pagerState = rememberPagerState(initialPage = CENTER_PAGE) { PAGE_COUNT }
    val scope = rememberCoroutineScope()
    val currentMonday = thisMonday.plusWeeks((pagerState.currentPage - CENTER_PAGE).toLong())

    var taskDialog by remember { mutableStateOf<Pair<TaskOccurrence?, String>?>(null) }
    var noteDialog by remember { mutableStateOf<Pair<DayNoteEntity?, String>?>(null) }

    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(TaktColors.Background)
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
                Text("КАЛЕНДАРЬ", style = MaterialTheme.typography.labelMedium, color = TaktColors.TextSecondary)
            },
            actions = {
                IconButton(
                    onClick = { scope.launch { pagerState.animateScrollToPage(CENTER_PAGE) } },
                    enabled = pagerState.currentPage != CENTER_PAGE
                ) {
                    Icon(
                        Icons.Rounded.Today,
                        contentDescription = "Текущая неделя",
                        tint = if (pagerState.currentPage != CENTER_PAGE) TaktColors.TextPrimary else TaktColors.TextTertiary
                    )
                }
            }
        )

        // Week header
        val weekOcc = remember(tasks, currentMonday) {
            CalendarRecurrence.expand(tasks, currentMonday, currentMonday.plusDays(6))
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = { scope.launch { pagerState.animateScrollToPage(pagerState.currentPage - 1) } }) {
                Icon(Icons.Rounded.ChevronLeft, contentDescription = "Предыдущая неделя", tint = TaktColors.TextPrimary)
            }
            Column(modifier = Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = weekRangeLabel(currentMonday),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = TaktColors.PureWhite,
                    maxLines = 1
                )
                val done = weekOcc.count { it.completed }
                Text(
                    text = if (weekOcc.isEmpty()) "${currentMonday.year} · нет задач"
                    else "${currentMonday.year} · выполнено $done из ${weekOcc.size}",
                    style = MaterialTheme.typography.labelSmall,
                    color = TaktColors.TextSecondary
                )
            }
            IconButton(onClick = { scope.launch { pagerState.animateScrollToPage(pagerState.currentPage + 1) } }) {
                Icon(Icons.Rounded.ChevronRight, contentDescription = "Следующая неделя", tint = TaktColors.TextPrimary)
            }
        }

        HorizontalPager(
            state = pagerState,
            modifier = Modifier.fillMaxSize(),
            beyondViewportPageCount = 1
        ) { page ->
            val monday = thisMonday.plusWeeks((page - CENTER_PAGE).toLong())
            val linesByDate = remember(tasks, notes, monday) {
                val occ = CalendarRecurrence.expand(tasks, monday, monday.plusDays(6))
                (0..6).associate { i ->
                    val iso = monday.plusDays(i.toLong()).toString()
                    val lines: List<DiaryLine> = occ.filter { it.dateIso == iso }.map { DiaryLine.Task(it) } +
                        notes.filter { it.dateIso == iso }.map { DiaryLine.Note(it) }
                    iso to lines.sortedBy { it.sortMinute }
                }
            }
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 24.dp + navBottom)
            ) {
                DiarySpread(
                    monday = monday,
                    today = today,
                    linesByDate = linesByDate,
                    onAddTask = { iso -> taskDialog = null to iso },
                    onAddNote = { iso -> noteDialog = null to iso },
                    onOpenTask = { occ -> taskDialog = occ to occ.dateIso },
                    onOpenNote = { n -> noteDialog = n to n.dateIso },
                    onToggleTask = { occ -> vm.toggleCalendarTask(occ.task.id, !occ.completed, occ.dateIso) },
                    onToggleNote = { n -> vm.toggleDayNoteCompleted(n.id, !n.completed) }
                )
            }
        }
    }

    taskDialog?.let { (occ, iso) ->
        val existing = occ?.task
        CalendarTaskDialog(
            existing = existing,
            dateIso = iso,
            onDismiss = { taskDialog = null },
            onSave = { title, startMinute, weekly ->
                val saveDate = if (existing?.repeatWeekday != null && weekly) existing.dateIso else iso
                vm.saveCalendarTask(
                    id = existing?.id ?: 0L,
                    dateIso = saveDate,
                    title = title,
                    startMinuteOfDay = startMinute,
                    repeatWeekly = weekly
                )
                taskDialog = null
            },
            onDelete = existing?.let { t ->
                {
                    vm.deleteCalendarTask(t.id)
                    taskDialog = null
                }
            },
            onDeleteOccurrence = existing?.let { t ->
                {
                    vm.skipCalendarOccurrence(t.id, iso)
                    taskDialog = null
                }
            }
        )
    }

    noteDialog?.let { (cur, iso) ->
        DayNoteDialog(
            existing = cur,
            onDismiss = { noteDialog = null },
            onSave = { text, hour, minute ->
                if (cur == null) vm.createDayNote(iso, hour, minute, text)
                else vm.updateDayNote(cur.id, iso, hour, minute, text)
                noteDialog = null
            },
            onDelete = cur?.let { n ->
                {
                    vm.deleteDayNote(n.id)
                    noteDialog = null
                }
            }
        )
    }
}

private fun weekRangeLabel(monday: LocalDate): String {
    val ru = Locale("ru")
    val sunday = monday.plusDays(6)
    return if (monday.month == sunday.month) {
        "${monday.dayOfMonth} – ${sunday.format(DateTimeFormatter.ofPattern("d MMMM", ru))}"
    } else {
        val f = DateTimeFormatter.ofPattern("d MMM", ru)
        "${monday.format(f).replace(".", "")} – ${sunday.format(f).replace(".", "")}"
    }
}

@Composable
private fun DiarySpread(
    monday: LocalDate,
    today: LocalDate,
    linesByDate: Map<String, List<DiaryLine>>,
    onAddTask: (String) -> Unit,
    onAddNote: (String) -> Unit,
    onOpenTask: (TaskOccurrence) -> Unit,
    onOpenNote: (DayNoteEntity) -> Unit,
    onToggleTask: (TaskOccurrence) -> Unit,
    onToggleNote: (DayNoteEntity) -> Unit
) {
    val days = (0..6).map { monday.plusDays(it.toLong()) }

    @Composable
    fun Page(pageDays: List<LocalDate>, shape: Shape, modifier: Modifier) {
        Column(
            modifier = modifier
                .clip(shape)
                .background(TaktColors.Surface)
                .padding(bottom = 6.dp)
        ) {
            pageDays.forEach { d ->
                DiaryDayBlock(
                    date = d,
                    isToday = d == today,
                    lines = linesByDate[d.toString()].orEmpty(),
                    onAddTask = onAddTask,
                    onAddNote = onAddNote,
                    onOpenTask = onOpenTask,
                    onOpenNote = onOpenNote,
                    onToggleTask = onToggleTask,
                    onToggleNote = onToggleNote
                )
            }
        }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val wide = maxWidth >= 360.dp && LocalDensity.current.fontScale <= 1.3f
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (wide) {
                Row(modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                    Page(
                        days.subList(0, 3),
                        RoundedCornerShape(topStart = 12.dp, bottomStart = 12.dp, topEnd = 2.dp, bottomEnd = 2.dp),
                        Modifier.weight(1f).fillMaxHeight()
                    )
                    DiarySpine()
                    Page(
                        days.subList(3, 6),
                        RoundedCornerShape(topStart = 2.dp, bottomStart = 2.dp, topEnd = 12.dp, bottomEnd = 12.dp),
                        Modifier.weight(1f).fillMaxHeight()
                    )
                }
            } else {
                Page(days.subList(0, 3), RoundedCornerShape(12.dp), Modifier.fillMaxWidth())
                Page(days.subList(3, 6), RoundedCornerShape(12.dp), Modifier.fillMaxWidth())
            }
            Page(listOf(days[6]), RoundedCornerShape(12.dp), Modifier.fillMaxWidth())
        }
    }
}

/** Book binding between the two pages: dark gutter with inner page shading. */
@Composable
private fun DiarySpine() {
    Box(
        modifier = Modifier
            .width(10.dp)
            .fillMaxHeight()
            .drawBehind {
                drawRect(
                    Brush.horizontalGradient(
                        0f to TaktColors.Surface,
                        0.35f to Color.Black,
                        0.65f to Color.Black,
                        1f to TaktColors.Surface
                    )
                )
                drawLine(
                    TaktColors.Hairline,
                    Offset(size.width / 2f, 0f),
                    Offset(size.width / 2f, size.height),
                    strokeWidth = 1.dp.toPx()
                )
            }
    )
}

@Composable
private fun DiaryDayBlock(
    date: LocalDate,
    isToday: Boolean,
    lines: List<DiaryLine>,
    onAddTask: (String) -> Unit,
    onAddNote: (String) -> Unit,
    onOpenTask: (TaskOccurrence) -> Unit,
    onOpenNote: (DayNoteEntity) -> Unit,
    onToggleTask: (TaskOccurrence) -> Unit,
    onToggleNote: (DayNoteEntity) -> Unit
) {
    val iso = date.toString()
    val dayName = DIARY_DAY_NAMES[date.dayOfWeek.value - 1]
    var menuOpen by remember { mutableStateOf(false) }

    Column(modifier = Modifier.fillMaxWidth()) {
        // Day header: weekday + date, tap to add
        Box {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clickable(role = Role.Button) { menuOpen = true }
                    .semantics(mergeDescendants = true) {
                        contentDescription = "$dayName ${date.dayOfMonth}${if (isToday) ", сегодня" else ""}. Добавить запись"
                    }
                    .drawBehind {
                        val y = size.height - 1.dp.toPx()
                        drawLine(
                            if (isToday) TaktColors.PureWhite.copy(alpha = 0.7f) else TaktColors.TextTertiary.copy(alpha = 0.45f),
                            Offset(0f, y),
                            Offset(size.width, y),
                            strokeWidth = 1.5.dp.toPx()
                        )
                    }
                    .padding(start = 10.dp, end = 10.dp, top = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = dayName,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = if (isToday) TaktColors.PureWhite else TaktColors.TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(6.dp))
                if (isToday) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(99.dp))
                            .background(TaktColors.PureWhite)
                            .padding(horizontal = 8.dp, vertical = 1.dp)
                    ) {
                        Text("${date.dayOfMonth}", style = TaktNumericStyles.CompactMetric, color = Color.Black)
                    }
                } else {
                    Text("${date.dayOfMonth}", style = TaktNumericStyles.CompactMetric, color = TaktColors.TextPrimary)
                }
            }
            DropdownMenu(
                expanded = menuOpen,
                onDismissRequest = { menuOpen = false },
                containerColor = TaktColors.SurfaceElevated
            ) {
                DropdownMenuItem(
                    text = { Text("Задача", color = TaktColors.TextPrimary) },
                    onClick = { menuOpen = false; onAddTask(iso) }
                )
                DropdownMenuItem(
                    text = { Text("Заметка (часы)", color = TaktColors.TextPrimary) },
                    onClick = { menuOpen = false; onAddNote(iso) }
                )
            }
        }

        // Ruled lines
        lines.forEach { line ->
            when (line) {
                is DiaryLine.Task -> {
                    val t = line.occ.task
                    DiaryRuledLine(
                        timeText = t.startMinuteOfDay?.let { TaktFormatters.timeHm(it / 60, it % 60) } ?: "день",
                        timeColor = TaktColors.TextSecondary,
                        title = t.title,
                        recurring = line.occ.isRecurring,
                        completed = line.occ.completed,
                        markColor = TaktColors.RecoveryGreen,
                        onClick = { onOpenTask(line.occ) },
                        onToggle = { onToggleTask(line.occ) }
                    )
                }
                is DiaryLine.Note -> {
                    val n = line.note
                    DiaryRuledLine(
                        timeText = TaktFormatters.timeHm(n.hour, n.minute),
                        timeColor = TaktColors.RecoveryYellow,
                        title = n.text,
                        recurring = false,
                        completed = n.completed,
                        markColor = TaktColors.RecoveryYellow,
                        onClick = { onOpenNote(n) },
                        onToggle = { onToggleNote(n) }
                    )
                }
            }
        }
        repeat((3 - lines.size).coerceAtLeast(1)) {
            DiaryEmptyLine(onClick = { onAddTask(iso) }, dayName = dayName)
        }
    }
}

private fun Modifier.ruledLine(): Modifier = drawBehind {
    val hair = 0.75.dp.toPx()
    drawLine(TaktColors.Hairline, Offset(0f, size.height - hair), Offset(size.width, size.height - hair), strokeWidth = hair)
    val mx = TIME_COL.toPx()
    drawLine(MarginRed, Offset(mx, 0f), Offset(mx, size.height), strokeWidth = 1.dp.toPx())
    val gx = size.width - MARK_COL.toPx()
    drawLine(TaktColors.Hairline, Offset(gx, 0f), Offset(gx, size.height), strokeWidth = hair)
}

@Composable
private fun DiaryRuledLine(
    timeText: String,
    timeColor: Color,
    title: String,
    recurring: Boolean,
    completed: Boolean,
    markColor: Color,
    onClick: () -> Unit,
    onToggle: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = LINE_HEIGHT)
            .height(IntrinsicSize.Min)
            .ruledLine(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .clickable(role = Role.Button, onClick = onClick),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = timeText,
                style = MaterialTheme.typography.labelSmall,
                color = timeColor,
                maxLines = 1,
                modifier = Modifier
                    .width(TIME_COL)
                    .padding(start = 6.dp, end = 4.dp)
            )
            Text(
                text = title,
                style = MaterialTheme.typography.bodySmall,
                color = if (completed) TaktColors.TextTertiary else TaktColors.TextPrimary,
                textDecoration = if (completed) TextDecoration.LineThrough else TextDecoration.None,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    .padding(start = 8.dp, end = 4.dp, top = 4.dp, bottom = 4.dp)
            )
            if (recurring) {
                Icon(
                    Icons.Rounded.Repeat,
                    contentDescription = "Повторяется каждую неделю",
                    tint = TaktColors.TextTertiary,
                    modifier = Modifier
                        .padding(end = 4.dp)
                        .size(13.dp)
                )
            }
        }
        // «Отметка» column
        Box(
            modifier = Modifier
                .width(MARK_COL)
                .fillMaxHeight()
                .toggleable(value = completed, role = Role.Checkbox, onValueChange = { onToggle() })
                .semantics { contentDescription = if (completed) "Выполнено" else "Не выполнено" },
            contentAlignment = Alignment.Center
        ) {
            if (completed) {
                Icon(Icons.Rounded.Check, contentDescription = null, tint = markColor, modifier = Modifier.size(20.dp))
            }
        }
    }
}

@Composable
private fun DiaryEmptyLine(onClick: () -> Unit, dayName: String) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(LINE_HEIGHT)
            .ruledLine()
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = "Добавить задачу: ${dayName.lowercase()}" }
    )
}

