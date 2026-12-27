package dev.takt.app.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.takt.app.data.db.UnifiedAlarmEntity
import dev.takt.app.protocol.xiaomi.WatchAlarmReconciler
import dev.takt.app.ui.theme.TaktColors
import dev.takt.app.ui.theme.TaktNumericStyles

@Composable
fun UnifiedAlarmRow(
    alarm: UnifiedAlarmEntity,
    onClick: () -> Unit,
    onToggle: (Boolean) -> Unit,
    onDelete: (() -> Unit)? = null
) {
    val repeatRu = WatchAlarmReconciler.formatRepeatRu(alarm.repeatMode, alarm.repeatFlags)
    val subtitle = if (alarm.smartEnabled) {
        val (sh, sm) = alarm.windowStartHourMinute()
        "$repeatRu · Умный ${TaktFormatters.timeHm(sh, sm)}–${TaktFormatters.timeHm(alarm.hour, alarm.minute)}"
    } else {
        "$repeatRu · Обычный"
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = TaktFormatters.timeHm(alarm.hour, alarm.minute),
                style = TaktNumericStyles.DialSecondary,
                color = if (alarm.enabled) TaktColors.PureWhite else TaktColors.TextTertiary
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = if (alarm.enabled) TaktColors.TextSecondary else TaktColors.TextTertiary,
                maxLines = 1
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Switch(
                checked = alarm.enabled,
                onCheckedChange = onToggle,
                colors = SwitchDefaults.colors(
                    checkedThumbColor = Color.Black,
                    checkedTrackColor = TaktColors.PureWhite,
                    uncheckedTrackColor = TaktColors.SurfaceElevated
                )
            )
            if (onDelete != null) {
                IconButton(onClick = onDelete) {
                    Icon(
                        imageVector = Icons.Rounded.DeleteOutline,
                        contentDescription = "Удалить будильник",
                        tint = TaktColors.TextTertiary
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun UnifiedAlarmEditorDialog(
    initial: UnifiedAlarmEntity?,
    onSave: (UnifiedAlarmEntity) -> Unit,
    onDelete: ((Long) -> Unit)? = null,
    onDismiss: () -> Unit
) {
    val seed = initial ?: UnifiedAlarmEntity(
        hour = 7,
        minute = 30,
        enabled = true,
        repeatMode = 1,
        repeatFlags = 0,
        smartEnabled = true,
        smartWindowMin = 30
    )
    var hour by remember(seed) { mutableIntStateOf(seed.hour) }
    var minute by remember(seed) { mutableIntStateOf(seed.minute) }
    var repeatMode by remember(seed) { mutableIntStateOf(seed.repeatMode) }
    var repeatFlags by remember(seed) { mutableIntStateOf(if (seed.repeatFlags > 0) seed.repeatFlags else 0x1F) }
    var smartEnabled by remember(seed) { mutableStateOf(seed.smartEnabled) }
    var smartWindowMin by remember(seed) { mutableIntStateOf(seed.smartWindowMin.coerceIn(15, 45)) }
    var useWhoop by remember(seed) { mutableStateOf(seed.useWhoopHaptics) }
    var useWatch by remember(seed) { mutableStateOf(seed.useWatchVibration) }
    var usePhone by remember(seed) { mutableStateOf(seed.usePhoneBackupSound) }

    fun adjustMin(delta: Int) {
        val tot = ((hour * 60 + minute + delta) % 1440 + 1440) % 1440
        hour = tot / 60
        minute = tot % 60
    }

    val dayLabels = remember { arrayOf("Пн", "Вт", "Ср", "Чт", "Пт", "Сб", "Вс") }
    val windowOptions = remember { listOf(15, 20, 30, 45) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = TaktColors.Surface,
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (initial == null) "Новый будильник" else "Будильник",
                    color = TaktColors.PureWhite
                )
                if (initial != null && onDelete != null) {
                    IconButton(onClick = { onDelete(initial.id); onDismiss() }) {
                        Icon(
                            imageVector = Icons.Rounded.DeleteOutline,
                            contentDescription = "Удалить",
                            tint = TaktColors.AlertRed
                        )
                    }
                }
            }
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // Time stepper
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { adjustMin(-60) }) {
                            Text("-1ч", style = MaterialTheme.typography.labelMedium, color = TaktColors.TextSecondary)
                        }
                        IconButton(onClick = { adjustMin(-5) }) {
                            Icon(Icons.Rounded.Remove, contentDescription = "-5м", tint = TaktColors.TextPrimary, modifier = Modifier.size(18.dp))
                        }
                    }
                    Text(
                        text = TaktFormatters.timeHm(hour, minute),
                        style = TaktNumericStyles.DialPrimary,
                        color = TaktColors.PureWhite
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { adjustMin(+5) }) {
                            Icon(Icons.Rounded.Add, contentDescription = "+5м", tint = TaktColors.TextPrimary, modifier = Modifier.size(18.dp))
                        }
                        IconButton(onClick = { adjustMin(+60) }) {
                            Text("+1ч", style = MaterialTheme.typography.labelMedium, color = TaktColors.TextSecondary)
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(onClick = { adjustMin(-1) }) { Text("-1 мин", color = TaktColors.TextSecondary) }
                    Spacer(Modifier.width(12.dp))
                    TextButton(onClick = { adjustMin(+1) }) { Text("+1 мин", color = TaktColors.TextSecondary) }
                }

                // Repeat mode
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    listOf(0 to "Один раз", 1 to "Ежедневно", 5 to "По дням").forEach { (mode, label) ->
                        val sel = repeatMode == mode
                        Surface(
                            onClick = { repeatMode = mode },
                            shape = RoundedCornerShape(8.dp),
                            color = if (sel) TaktColors.PureWhite else TaktColors.SurfaceElevated
                        ) {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Medium,
                                color = if (sel) Color.Black else TaktColors.TextPrimary,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                            )
                        }
                    }
                }

                if (repeatMode == 5) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        dayLabels.forEachIndexed { bitIdx, lbl ->
                            val bit = 1 shl bitIdx
                            val active = (repeatFlags and bit) != 0
                            Surface(
                                onClick = {
                                    val next = repeatFlags xor bit
                                    if (next != 0) repeatFlags = next
                                },
                                shape = RoundedCornerShape(8.dp),
                                color = if (active) TaktColors.SleepBlue else TaktColors.SurfaceElevated
                            ) {
                                Text(
                                    text = lbl,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                    color = if (active) Color.Black else TaktColors.TextSecondary,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp)
                                )
                            }
                        }
                    }
                }

                // Smart AI Light-sleep toggle + window
                EditorToggleLine("Умный (лёгкая фаза)", smartEnabled) { smartEnabled = it }
                if (smartEnabled) {
                    val startTot = ((hour * 60 + minute - smartWindowMin) % 1440 + 1440) % 1440
                    Text(
                        text = "Окно ${TaktFormatters.timeHm(startTot / 60, startTot % 60)}–${TaktFormatters.timeHm(hour, minute)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = TaktColors.SleepBlue
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        windowOptions.forEach { w ->
                            val sel = smartWindowMin == w
                            Surface(
                                onClick = { smartWindowMin = w },
                                shape = RoundedCornerShape(8.dp),
                                color = if (sel) TaktColors.PureWhite else TaktColors.SurfaceElevated
                            ) {
                                Text(
                                    text = "${w}м",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (sel) Color.Black else TaktColors.TextPrimary,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp)
                                )
                            }
                        }
                    }
                }

                EditorToggleLine("Вибрация WHOOP", useWhoop) { useWhoop = it }
                EditorToggleLine("Вибрация часов", useWatch) { useWatch = it }
                EditorToggleLine("Звук телефона", usePhone) { usePhone = it }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val (normMode, normFlags) = WatchAlarmReconciler.normalizeRepeat(
                        repeatMode,
                        if (repeatMode == 5) repeatFlags else 0
                    )
                    onSave(
                        seed.copy(
                            hour = hour,
                            minute = minute,
                            enabled = true,
                            repeatMode = normMode,
                            repeatFlags = normFlags,
                            smartEnabled = smartEnabled,
                            smartWindowMin = smartWindowMin,
                            useWhoopHaptics = useWhoop,
                            useWatchVibration = useWatch,
                            usePhoneBackupSound = usePhone
                        )
                    )
                    onDismiss()
                },
                colors = ButtonDefaults.buttonColors(containerColor = TaktColors.PureWhite, contentColor = Color.Black)
            ) {
                Text(if (initial == null) "Создать" else "Сохранить")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Отмена", color = TaktColors.TextSecondary)
            }
        }
    )
}

@Composable
private fun EditorToggleLine(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 44.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = TaktColors.TextPrimary)
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color.Black,
                checkedTrackColor = TaktColors.PureWhite,
                uncheckedTrackColor = TaktColors.SurfaceElevated
            )
        )
    }
}
