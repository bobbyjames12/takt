package dev.takt.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.takt.app.data.db.CalendarTaskEntity
import dev.takt.app.data.db.DayNoteEntity
import dev.takt.app.ui.TaktViewModel
import dev.takt.app.ui.components.DemoModeNoticeBar
import dev.takt.app.ui.components.FactorPill
import dev.takt.app.ui.components.TaktBlock
import dev.takt.app.ui.components.TaktFormatters
import dev.takt.app.ui.components.WhoopDatePill
import dev.takt.app.ui.components.WhoopSectionHeader
import dev.takt.app.ui.theme.TaktColors
import dev.takt.app.ui.theme.TaktNumericStyles
import java.time.LocalDate

internal val WEEKDAYS_FULL_RU = listOf("понедельник", "вторник", "среду", "четверг", "пятницу", "субботу", "воскресенье")

/** «Итог дня»: free-text reflection for AI correlations, with a day switcher. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DaySummaryPane(
    vm: TaktViewModel,
    onOpenDevices: () -> Unit,
    modifier: Modifier = Modifier
) {
    val entries by vm.journalEntries.collectAsStateWithLifecycle()
    val allFactors by vm.allFactors.collectAsStateWithLifecycle()
    val journalBusy by vm.journalBusy.collectAsStateWithLifecycle()

    val today = remember { LocalDate.now() }
    var dayOffset by rememberSaveable { mutableIntStateOf(0) }
    val selectedDateIso = today.minusDays(dayOffset.toLong()).toString()

    var journalText by remember(selectedDateIso) { mutableStateOf("") }
    val dayEntry = remember(entries, selectedDateIso) { entries.firstOrNull { it.dateIso == selectedDateIso } }
    val dayFactors = remember(allFactors, selectedDateIso) { allFactors.filter { it.entryDateIso == selectedDateIso } }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp)
    ) {
        if (entries.any { it.isDemo }) {
            item { DemoModeNoticeBar(onConnectDevices = onOpenDevices) }
        }
        item {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                WhoopDatePill(
                    dateIso = selectedDateIso,
                    canPrev = dayOffset < 60,
                    canNext = dayOffset > 0,
                    onPrev = { dayOffset += 1 },
                    onNext = { dayOffset -= 1 },
                    onToday = { dayOffset = 0 },
                    animLabel = "summaryDateLabel"
                )
            }
        }
        item {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                WhoopSectionHeader(title = "Итог дня")
                if (dayEntry != null) {
                    TaktBlock(padding = 0.dp) {
                        Column(modifier = Modifier.padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 16.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = TaktFormatters.russianDateShort(dayEntry.dateIso),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = TaktColors.TextTertiary
                                )
                                IconButton(onClick = { vm.deleteJournalEntry(dayEntry.dateIso) }) {
                                    Icon(
                                        imageVector = Icons.Rounded.DeleteOutline,
                                        contentDescription = "Удалить итог дня",
                                        tint = TaktColors.TextTertiary,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                            Box(Modifier.padding(end = 12.dp)) {
                                Text(
                                    text = dayEntry.rawText,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = TaktColors.TextPrimary
                                )
                            }
                            if (dayFactors.isNotEmpty() || dayEntry.isIllness) {
                                Spacer(Modifier.height(10.dp))
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    if (dayEntry.isIllness && dayFactors.none { it.factorKey == "illness" }) {
                                        FactorPill("Болел", "negative")
                                    }
                                    dayFactors.forEach { f -> FactorPill(f.labelRu, f.valence) }
                                }
                            }
                        }
                    }
                } else {
                    var illnessDraft by remember(selectedDateIso) { mutableStateOf(false) }
                    TaktBlock(padding = 16.dp) {
                        OutlinedTextField(
                            value = journalText,
                            onValueChange = { journalText = it },
                            modifier = Modifier.fillMaxWidth(),
                            minLines = 2,
                            maxLines = 5,
                            placeholder = {
                                Text(
                                    text = "Как прошёл день?",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = TaktColors.TextTertiary
                                )
                            },
                            shape = RoundedCornerShape(10.dp),
                            colors = taktFieldColors()
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .toggleable(
                                    value = illnessDraft,
                                    role = Role.Switch,
                                    onValueChange = { illnessDraft = it }
                                ),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Болел",
                                style = MaterialTheme.typography.bodySmall,
                                color = if (illnessDraft) TaktColors.AlertRed else TaktColors.TextSecondary
                            )
                            Switch(
                                checked = illnessDraft,
                                onCheckedChange = null,
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = Color.Black,
                                    checkedTrackColor = TaktColors.AlertRed,
                                    uncheckedTrackColor = TaktColors.SurfaceElevated
                                )
                            )
                        }
                        Spacer(Modifier.height(4.dp))
                        Button(
                            onClick = {
                                vm.submitJournalForDate(selectedDateIso, journalText, isIllness = illnessDraft)
                                journalText = ""
                            },
                            enabled = journalText.isNotBlank() && !journalBusy,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp),
                            shape = RoundedCornerShape(10.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = TaktColors.PureWhite,
                                contentColor = Color.Black,
                                disabledContainerColor = TaktColors.SurfaceElevated,
                                disabledContentColor = TaktColors.TextTertiary
                            )
                        ) {
                            if (journalBusy) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp,
                                    color = Color.Black
                                )
                            } else {
                                Text("Сохранить", style = MaterialTheme.typography.labelLarge)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun taktFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = TaktColors.TextSecondary,
    unfocusedBorderColor = TaktColors.Hairline,
    focusedContainerColor = TaktColors.Background,
    unfocusedContainerColor = TaktColors.Background,
    focusedTextColor = TaktColors.TextPrimary,
    unfocusedTextColor = TaktColors.TextPrimary
)

/**
 * Task editor. [dateIso] is the day the dialog was opened from; a weekly series repeats on its weekday.
 * For an existing weekly occurrence [onDeleteOccurrence] removes only that day, [onDelete] the whole series.
 */
@Composable
internal fun CalendarTaskDialog(
    existing: CalendarTaskEntity?,
    dateIso: String,
    onDismiss: () -> Unit,
    onSave: (title: String, startMinuteOfDay: Int?, repeatWeekly: Boolean) -> Unit,
    onDelete: (() -> Unit)?,
    onDeleteOccurrence: (() -> Unit)? = null
) {
    var title by remember { mutableStateOf(existing?.title.orEmpty()) }
    var allDay by remember { mutableStateOf(existing == null || existing.startMinuteOfDay == null) }
    var hour by remember { mutableIntStateOf(existing?.startMinuteOfDay?.div(60) ?: 10) }
    var minute by remember { mutableIntStateOf(existing?.startMinuteOfDay?.rem(60) ?: 0) }
    var weekly by remember { mutableStateOf(existing?.repeatWeekday != null) }
    val weekdayIdx = (existing?.repeatWeekday
        ?: runCatching { LocalDate.parse(dateIso).dayOfWeek.value }.getOrDefault(1)) - 1

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = TaktColors.Surface,
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(if (existing == null) "Задача" else "Изменить", color = TaktColors.PureWhite)
                if (onDelete != null && existing?.repeatWeekday == null) {
                    IconButton(onClick = onDelete) {
                        Icon(Icons.Rounded.DeleteOutline, contentDescription = "Удалить задачу", tint = TaktColors.AlertRed)
                    }
                }
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    singleLine = true,
                    placeholder = { Text("Название", color = TaktColors.TextTertiary) },
                    shape = RoundedCornerShape(10.dp),
                    colors = taktFieldColors()
                )
                DialogSwitchRow("Весь день", allDay) { allDay = it }
                if (!allDay) {
                    DialogTimeStepper(hour = hour, minute = minute) { h, m -> hour = h; minute = m }
                }
                DialogSwitchRow("Каждую ${WEEKDAYS_FULL_RU[weekdayIdx.coerceIn(0, 6)]}", weekly) { weekly = it }
                if (existing?.repeatWeekday != null) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        onDeleteOccurrence?.let {
                            TextButton(onClick = it) { Text("Убрать этот день", color = TaktColors.AlertRed) }
                        }
                        onDelete?.let {
                            TextButton(onClick = it) { Text("Удалить серию", color = TaktColors.AlertRed) }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = title.isNotBlank(),
                onClick = { onSave(title.trim(), if (allDay) null else hour * 60 + minute, weekly) },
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

@Composable
private fun DialogSwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .toggleable(value = checked, role = Role.Switch, onValueChange = onChange),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = TaktColors.TextPrimary, modifier = Modifier.weight(1f))
        Switch(
            checked = checked,
            onCheckedChange = null,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color.Black,
                checkedTrackColor = TaktColors.PureWhite,
                uncheckedTrackColor = TaktColors.SurfaceElevated
            )
        )
    }
}

@Composable
internal fun DayNoteDialog(
    existing: DayNoteEntity?,
    onDismiss: () -> Unit,
    onSave: (text: String, hour: Int, minute: Int) -> Unit,
    onDelete: (() -> Unit)?
) {
    var text by remember { mutableStateOf(existing?.text.orEmpty()) }
    var hour by remember { mutableIntStateOf(existing?.hour ?: 9) }
    var minute by remember { mutableIntStateOf(existing?.minute ?: 0) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = TaktColors.Surface,
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(if (existing == null) "Заметка" else "Изменить", color = TaktColors.PureWhite)
                if (onDelete != null) {
                    IconButton(onClick = onDelete) {
                        Icon(Icons.Rounded.DeleteOutline, contentDescription = "Удалить заметку", tint = TaktColors.AlertRed)
                    }
                }
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    minLines = 2,
                    maxLines = 4,
                    placeholder = { Text("Текст", color = TaktColors.TextTertiary) },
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
                DialogTimeStepper(hour = hour, minute = minute) { h, m -> hour = h; minute = m }
            }
        },
        confirmButton = {
            Button(
                enabled = text.isNotBlank(),
                onClick = { onSave(text.trim(), hour, minute) },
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

@Composable
private fun DialogTimeStepper(hour: Int, minute: Int, onChange: (Int, Int) -> Unit) {
    fun shift(delta: Int) {
        val total = ((hour * 60 + minute + delta) % 1440 + 1440) % 1440
        onChange(total / 60, total % 60)
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text("Время", style = MaterialTheme.typography.bodyMedium, color = TaktColors.TextPrimary)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(TaktColors.SurfaceElevated)
                    .clickable(role = Role.Button) { shift(-15) },
                contentAlignment = Alignment.Center
            ) {
                Icon(Icons.Rounded.Remove, contentDescription = "Минус 15 минут", tint = TaktColors.TextPrimary, modifier = Modifier.size(18.dp))
            }
            Text(TaktFormatters.timeHm(hour, minute), style = TaktNumericStyles.DialSecondary, color = TaktColors.PureWhite)
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(TaktColors.SurfaceElevated)
                    .clickable(role = Role.Button) { shift(15) },
                contentAlignment = Alignment.Center
            ) {
                Icon(Icons.Rounded.Add, contentDescription = "Плюс 15 минут", tint = TaktColors.TextPrimary, modifier = Modifier.size(18.dp))
            }
        }
    }
}
