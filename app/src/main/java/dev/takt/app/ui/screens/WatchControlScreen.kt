package dev.takt.app.ui.screens

import android.Manifest
import android.app.NotificationManager
import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.UploadFile
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.takt.app.protocol.xiaomi.XiaomiWatchClient
import dev.takt.app.service.watch.TaktNotificationListenerService
import dev.takt.app.ui.TaktViewModel
import dev.takt.app.ui.components.AnimatedMetricBar
import dev.takt.app.ui.components.TaktBlock
import dev.takt.app.ui.components.TaktFormatters
import dev.takt.app.ui.components.TaktRowDivider
import dev.takt.app.ui.components.WhoopSectionHeader
import dev.takt.app.ui.components.WhoopSegmentedTrack
import dev.takt.app.ui.theme.TaktColors
import dev.takt.app.ui.theme.TaktNumericStyles
import java.time.LocalDate
import kotlin.math.roundToInt

private enum class WatchTab(val labelRu: String) {
    GENERAL("Функции"),
    ALARMS("Будильники"),
    FACES("Циферблаты")
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WatchControlScreen(
    vm: TaktViewModel,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val redmi by vm.redmiStatus.collectAsStateWithLifecycle()
    val prefs by vm.watchPrefs.collectAsStateWithLifecycle()
    val watchfaces by vm.watchfaces.collectAsStateWithLifecycle()
    val alarms by vm.watchAlarms.collectAsStateWithLifecycle()
    val reminders by vm.watchReminders.collectAsStateWithLifecycle()
    val worldClocks by vm.watchWorldClocks.collectAsStateWithLifecycle()
    val uploadPct by vm.watchUploadProgress.collectAsStateWithLifecycle()
    val uploadErr by vm.watchUploadError.collectAsStateWithLifecycle()
    val listenerBound by vm.notificationListenerEnabled.collectAsStateWithLifecycle()
    val weatherCity by vm.weatherCity.collectAsStateWithLifecycle()

    val listenerAllowed = listenerBound || TaktNotificationListenerService.isPermissionGranted(context)
    val dndAllowed = remember(listenerBound) {
        context.getSystemService(NotificationManager::class.java)?.isNotificationPolicyAccessGranted == true
    }

    var activeTab by remember { mutableStateOf(WatchTab.GENERAL) }
    var showWeatherCityDialog by remember { mutableStateOf(false) }
    var weatherCityInput by remember(weatherCity) { mutableStateOf(weatherCity) }
    var findingWatch by remember { mutableStateOf(false) }
    var showAddAlarmDialog by remember { mutableStateOf(false) }
    var showAddReminderDialog by remember { mutableStateOf(false) }
    var alarmHour by remember { mutableIntStateOf(7) }
    var alarmMin by remember { mutableIntStateOf(30) }
    var reminderTitle by remember { mutableStateOf("") }
    var reminderHour by remember { mutableIntStateOf(12) }
    var reminderMin by remember { mutableIntStateOf(0) }

    val permsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        vm.syncCalendarToWatch()
        vm.syncContactsToWatch()
    }

    val watchfacePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) vm.installWatchfaceUri(uri)
    }

    val connected = redmi.state == XiaomiWatchClient.ConnectionState.CONNECTED ||
        redmi.state == XiaomiWatchClient.ConnectionState.SYNCING
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(TaktColors.Background)
            .statusBarsPadding()
    ) {
        TopAppBar(
            colors = TopAppBarDefaults.topAppBarColors(
                containerColor = TaktColors.Background,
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
                    text = "Часы",
                    style = MaterialTheme.typography.titleLarge,
                    color = TaktColors.PureWhite,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            },
            actions = {
                redmi.batteryPct?.let { pct ->
                    Text(
                        text = "$pct%",
                        style = TaktNumericStyles.CompactMetric,
                        color = if (connected) TaktColors.RecoveryGreen else TaktColors.TextSecondary,
                        modifier = Modifier.padding(end = 16.dp)
                    )
                }
            }
        )

        WhoopSegmentedTrack(
            options = WatchTab.entries,
            selected = activeTab,
            onSelect = { activeTab = it },
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp)
        ) { tab, selected ->
            Text(
                text = tab.labelRu,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                color = if (selected) TaktColors.PureWhite else TaktColors.TextSecondary,
                maxLines = 1,
                softWrap = false
            )
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 14.dp, bottom = 32.dp + navBottom),
            verticalArrangement = Arrangement.spacedBy(18.dp)
        ) {
            when (activeTab) {
                WatchTab.GENERAL -> {
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            WhoopSectionHeader(title = "Доступы")
                            TaktBlock(padding = 0.dp) {
                                AccessRow(
                                    title = "Уведомления",
                                    ok = listenerAllowed,
                                    actionLabel = if (listenerAllowed) "Открыть" else "Включить",
                                    onClick = {
                                        runCatching {
                                            context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                                        }
                                    }
                                )
                                TaktRowDivider()
                                AccessRow(
                                    title = "Не беспокоить",
                                    ok = dndAllowed,
                                    actionLabel = if (dndAllowed) "Открыть" else "Включить",
                                    onClick = {
                                        runCatching {
                                            context.startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
                                        }
                                    }
                                )
                                TaktRowDivider()
                                Button(
                                    onClick = {
                                        permsLauncher.launch(
                                            arrayOf(
                                                Manifest.permission.READ_CALENDAR,
                                                Manifest.permission.READ_CONTACTS,
                                                Manifest.permission.READ_PHONE_STATE,
                                                Manifest.permission.ANSWER_PHONE_CALLS,
                                                Manifest.permission.ACCESS_FINE_LOCATION,
                                                Manifest.permission.ACCESS_COARSE_LOCATION
                                            )
                                        )
                                    },
                                    modifier = Modifier.fillMaxWidth().padding(16.dp).heightIn(min = 48.dp),
                                    shape = RoundedCornerShape(10.dp),
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = TaktColors.SurfaceElevated,
                                        contentColor = TaktColors.TextPrimary
                                    )
                                ) {
                                    Text("Выдать доступы", style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }

                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            WhoopSectionHeader(title = "Функции")
                            TaktBlock(padding = 0.dp) {
                                WatchToggleRow("Уведомления", prefs.notificationsEnabled) {
                                    vm.updateWatchPrefs(prefs.copy(notificationsEnabled = it))
                                }
                                TaktRowDivider()
                                WatchToggleRow("Экран при уведомлении", prefs.screenOnOnNotif) {
                                    vm.updateWatchPrefs(prefs.copy(screenOnOnNotif = it))
                                }
                                TaktRowDivider()
                                WatchToggleRow("Звонки", prefs.callsEnabled) {
                                    vm.updateWatchPrefs(prefs.copy(callsEnabled = it))
                                }
                                TaktRowDivider()
                                WatchToggleRow("Музыка", prefs.musicEnabled) {
                                    vm.updateWatchPrefs(prefs.copy(musicEnabled = it))
                                }
                                TaktRowDivider()
                                WatchToggleRow("Пульт камеры", prefs.cameraRemoteEnabled) {
                                    vm.updateWatchPrefs(prefs.copy(cameraRemoteEnabled = it))
                                }
                                TaktRowDivider()
                                WatchToggleRow("Не беспокоить", prefs.dndSyncEnabled) {
                                    vm.updateWatchPrefs(prefs.copy(dndSyncEnabled = it))
                                }
                                TaktRowDivider()
                                WatchToggleRow("Беззвучный", prefs.silentSyncEnabled) {
                                    vm.updateWatchPrefs(prefs.copy(silentSyncEnabled = it))
                                }
                                TaktRowDivider()
                                WatchToggleRow("GPS с телефона", prefs.gpsAssistEnabled) {
                                    vm.updateWatchPrefs(prefs.copy(gpsAssistEnabled = it))
                                }
                                TaktRowDivider()
                                SyncActionRow(
                                    title = "Календарь",
                                    checked = prefs.calendarSyncEnabled,
                                    onChecked = { vm.updateWatchPrefs(prefs.copy(calendarSyncEnabled = it)) },
                                    onSync = { vm.syncCalendarToWatch() }
                                )
                                TaktRowDivider()
                                SyncActionRow(
                                    title = "Контакты",
                                    checked = prefs.contactsSyncEnabled,
                                    onChecked = { vm.updateWatchPrefs(prefs.copy(contactsSyncEnabled = it)) },
                                    onSync = { vm.syncContactsToWatch() }
                                )
                                TaktRowDivider()
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .clickable(role = Role.Button) {
                                            weatherCityInput = weatherCity
                                            showWeatherCityDialog = true
                                        }
                                        .padding(horizontal = 16.dp, vertical = 10.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text("Погода", style = MaterialTheme.typography.bodyMedium, color = TaktColors.TextPrimary)
                                    Text(
                                        text = weatherCity.ifBlank { "Авто" },
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = TaktColors.TextSecondary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }

                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            WhoopSectionHeader(title = "Измерения")
                            TaktBlock(padding = 16.dp) {
                                Text("Подъём руки", style = MaterialTheme.typography.labelSmall, color = TaktColors.TextSecondary)
                                Spacer(Modifier.height(8.dp))
                                val raiseOpts = listOf(0 to "Всегда", 1 to "График", 2 to "Выкл")
                                WhoopSegmentedTrack(
                                    options = raiseOpts,
                                    selected = raiseOpts.firstOrNull { it.first == prefs.raiseMode } ?: raiseOpts.first(),
                                    onSelect = { vm.updateWatchPrefs(prefs.copy(raiseMode = it.first)) }
                                ) { (_, label), sel ->
                                    Text(label, style = MaterialTheme.typography.labelSmall, color = if (sel) TaktColors.PureWhite else TaktColors.TextSecondary, maxLines = 1)
                                }
                                Spacer(Modifier.height(16.dp))
                                Text("Пульс", style = MaterialTheme.typography.labelSmall, color = TaktColors.TextSecondary)
                                Spacer(Modifier.height(8.dp))
                                val hrOpts = listOf(0 to "Умный", 1 to "1м", 10 to "10м", 30 to "30м", -1 to "Выкл")
                                WhoopSegmentedTrack(
                                    options = hrOpts,
                                    selected = hrOpts.firstOrNull { it.first == prefs.hrIntervalMin } ?: hrOpts.first(),
                                    onSelect = { vm.updateWatchPrefs(prefs.copy(hrIntervalMin = it.first)) }
                                ) { (_, label), sel ->
                                    Text(label, style = MaterialTheme.typography.labelSmall, color = if (sel) TaktColors.PureWhite else TaktColors.TextSecondary, maxLines = 1)
                                }
                                Spacer(Modifier.height(16.dp))
                                Text("SpO2", style = MaterialTheme.typography.labelSmall, color = TaktColors.TextSecondary)
                                Spacer(Modifier.height(8.dp))
                                val spo2Opts = listOf(0 to "Выкл", 1 to "Сон", 2 to "Весь день")
                                WhoopSegmentedTrack(
                                    options = spo2Opts,
                                    selected = spo2Opts.firstOrNull { it.first == prefs.spo2Mode } ?: spo2Opts.first(),
                                    onSelect = { vm.updateWatchPrefs(prefs.copy(spo2Mode = it.first)) }
                                ) { (_, label), sel ->
                                    Text(label, style = MaterialTheme.typography.labelSmall, color = if (sel) TaktColors.PureWhite else TaktColors.TextSecondary, maxLines = 1)
                                }
                            }
                            TaktBlock(padding = 0.dp) {
                                WatchToggleRow("Стресс", prefs.stressAllDay) {
                                    vm.updateWatchPrefs(prefs.copy(stressAllDay = it))
                                }
                                TaktRowDivider()
                                WatchToggleRow("Разминка", prefs.standingEnabled) {
                                    vm.updateWatchPrefs(prefs.copy(standingEnabled = it))
                                }
                            }
                        }
                    }

                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            WhoopSectionHeader(title = "Цели")
                            TaktBlock(padding = 16.dp) {
                                GoalSlider("Шаги", "${prefs.stepGoal}", prefs.stepGoal.toFloat(), 2000f..25000f, 500f) {
                                    vm.updateWatchPrefs(prefs.copy(stepGoal = it.roundToInt()))
                                }
                                Spacer(Modifier.height(10.dp))
                                GoalSlider("Калории", "${prefs.calorieGoal} ккал", prefs.calorieGoal.toFloat(), 150f..2000f, 50f) {
                                    vm.updateWatchPrefs(prefs.copy(calorieGoal = it.roundToInt()))
                                }
                                Spacer(Modifier.height(10.dp))
                                GoalSlider("Активность", "${prefs.standingGoal} ч", prefs.standingGoal.toFloat(), 6f..18f, 1f) {
                                    vm.updateWatchPrefs(prefs.copy(standingGoal = it.roundToInt()))
                                }
                                Spacer(Modifier.height(14.dp))
                                Button(
                                    onClick = { vm.applyWatchHealthSettings() },
                                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                    shape = RoundedCornerShape(10.dp),
                                    colors = ButtonDefaults.buttonColors(containerColor = TaktColors.PureWhite, contentColor = Color.Black)
                                ) {
                                    Text("Применить", style = MaterialTheme.typography.labelLarge)
                                }
                            }
                        }
                    }

                    item {
                        Button(
                            onClick = {
                                findingWatch = !findingWatch
                                vm.findWatch(findingWatch)
                            },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                            shape = RoundedCornerShape(10.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (findingWatch) TaktColors.RecoveryRed else TaktColors.SurfaceElevated,
                                contentColor = TaktColors.PureWhite
                            )
                        ) {
                            Icon(Icons.Rounded.Search, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(if (findingWatch) "Остановить" else "Найти часы", style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }

                WatchTab.ALARMS -> {
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            ListHeader(title = "Будильники", onAdd = { showAddAlarmDialog = true }, addDescription = "Добавить будильник")
                            TaktBlock(padding = 0.dp) {
                                if (alarms.isEmpty()) {
                                    EmptyLine("Нет будильников")
                                } else {
                                    alarms.forEachIndexed { idx, a ->
                                        if (idx > 0) TaktRowDivider()
                                        Row(
                                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(TaktFormatters.timeHm(a.hour, a.minute), style = TaktNumericStyles.DialSecondary, color = TaktColors.PureWhite)
                                                Text(
                                                    when (a.repeatMode) {
                                                        0 -> "Один раз"
                                                        1 -> "Ежедневно"
                                                        else -> "По дням"
                                                    },
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = TaktColors.TextSecondary
                                                )
                                            }
                                            Switch(
                                                checked = a.enabled,
                                                onCheckedChange = { vm.toggleWatchAlarm(a, it) },
                                                colors = SwitchDefaults.colors(checkedThumbColor = Color.Black, checkedTrackColor = TaktColors.PureWhite, uncheckedTrackColor = TaktColors.SurfaceElevated)
                                            )
                                            IconButton(onClick = { vm.deleteWatchAlarm(a.id) }) {
                                                Icon(Icons.Rounded.DeleteOutline, contentDescription = "Удалить будильник", tint = TaktColors.TextTertiary)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            WhoopSectionHeader(title = "Сон")
                            TaktBlock(padding = 0.dp) {
                                WatchToggleRow("По расписанию", prefs.sleepModeEnabled) {
                                    vm.updateWatchPrefs(prefs.copy(sleepModeEnabled = it), pushSleepMode = true)
                                }
                                TaktRowDivider()
                                CompactTimeRow("Начало", prefs.sleepStartH, prefs.sleepStartM) { h, m ->
                                    vm.updateWatchPrefs(prefs.copy(sleepStartH = h, sleepStartM = m), pushSleepMode = true)
                                }
                                TaktRowDivider()
                                CompactTimeRow("Конец", prefs.sleepEndH, prefs.sleepEndM) { h, m ->
                                    vm.updateWatchPrefs(prefs.copy(sleepEndH = h, sleepEndM = m), pushSleepMode = true)
                                }
                            }
                        }
                    }

                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            ListHeader(title = "Напоминания", onAdd = { showAddReminderDialog = true }, addDescription = "Добавить напоминание")
                            TaktBlock(padding = 0.dp) {
                                if (reminders.isEmpty()) {
                                    EmptyLine("Нет напоминаний")
                                } else {
                                    reminders.forEachIndexed { idx, r ->
                                        if (idx > 0) TaktRowDivider()
                                        Row(
                                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(r.title.ifBlank { "Напоминание" }, style = MaterialTheme.typography.bodyMedium, color = TaktColors.TextPrimary)
                                                Text("${r.day}.${r.month} · ${TaktFormatters.timeHm(r.hour, r.minute)}", style = MaterialTheme.typography.labelSmall, color = TaktColors.TextSecondary)
                                            }
                                            IconButton(onClick = { vm.deleteWatchReminder(r.id) }) {
                                                Icon(Icons.Rounded.DeleteOutline, contentDescription = "Удалить напоминание", tint = TaktColors.TextTertiary)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if (worldClocks.isNotEmpty()) {
                        item {
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                WhoopSectionHeader(title = "Мировое время")
                                TaktBlock(padding = 16.dp) {
                                    Text(worldClocks.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = TaktColors.TextSecondary)
                                }
                            }
                        }
                    }
                }

                WatchTab.FACES -> {
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Button(
                                onClick = { watchfacePicker.launch(arrayOf("*/*")) },
                                enabled = uploadPct == null && connected,
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                shape = RoundedCornerShape(10.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = TaktColors.PureWhite,
                                    contentColor = Color.Black,
                                    disabledContainerColor = TaktColors.SurfaceElevated,
                                    disabledContentColor = TaktColors.TextTertiary
                                )
                            ) {
                                Icon(Icons.Rounded.UploadFile, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text(if (uploadPct != null) "Загрузка $uploadPct%" else "Установить", style = MaterialTheme.typography.labelLarge)
                            }
                            uploadPct?.let { pct ->
                                AnimatedMetricBar(fraction = pct / 100f, color = TaktColors.StrainBlue)
                            }
                            uploadErr?.let { err ->
                                Text(err, style = MaterialTheme.typography.bodySmall, color = TaktColors.AlertRed)
                            }
                        }
                    }

                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                WhoopSectionHeader(
                                    title = "На часах",
                                    trailing = if (watchfaces.isNotEmpty()) "${watchfaces.size}" else null,
                                    modifier = Modifier.weight(1f)
                                )
                                IconButton(onClick = { vm.refreshWatchfaces() }) {
                                    Icon(Icons.Rounded.Refresh, contentDescription = "Обновить список", tint = TaktColors.TextSecondary, modifier = Modifier.size(18.dp))
                                }
                            }
                            TaktBlock(padding = 0.dp) {
                                if (watchfaces.isEmpty()) {
                                    EmptyLine("Нет циферблатов")
                                } else {
                                    watchfaces.forEachIndexed { idx, wf ->
                                        if (idx > 0) TaktRowDivider()
                                        Row(
                                            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 4.dp),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Row(modifier = Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                                Box(
                                                    modifier = Modifier
                                                        .size(8.dp)
                                                        .clip(CircleShape)
                                                        .background(if (wf.active) TaktColors.RecoveryGreen else TaktColors.TextTertiary)
                                                )
                                                Column {
                                                    Text(wf.name, style = MaterialTheme.typography.bodyMedium, color = TaktColors.TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                    if (wf.active) {
                                                        Text("Активен", style = MaterialTheme.typography.labelSmall, color = TaktColors.TextSecondary)
                                                    }
                                                }
                                            }
                                            if (!wf.active) {
                                                TextButton(onClick = { vm.activateWatchface(wf.id) }) {
                                                    Text("Выбрать", color = TaktColors.PureWhite)
                                                }
                                            }
                                            if (wf.canDelete && !wf.active) {
                                                IconButton(onClick = { vm.deleteWatchface(wf.id) }) {
                                                    Icon(Icons.Rounded.DeleteOutline, contentDescription = "Удалить циферблат", tint = TaktColors.TextTertiary)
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
        }
    }

    if (showWeatherCityDialog) {
        AlertDialog(
            onDismissRequest = { showWeatherCityDialog = false },
            containerColor = TaktColors.Surface,
            title = { Text("Погода", color = TaktColors.PureWhite) },
            text = {
                OutlinedTextField(
                    value = weatherCityInput,
                    onValueChange = { weatherCityInput = it },
                    singleLine = true,
                    placeholder = { Text("Город", color = TaktColors.TextTertiary) },
                    shape = RoundedCornerShape(10.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = TaktColors.TextSecondary,
                        unfocusedBorderColor = Color.Transparent,
                        focusedContainerColor = TaktColors.Background,
                        unfocusedContainerColor = TaktColors.Background,
                        focusedTextColor = TaktColors.TextPrimary,
                        unfocusedTextColor = TaktColors.TextPrimary
                    )
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        vm.saveWeatherCity(weatherCityInput)
                        showWeatherCityDialog = false
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = TaktColors.PureWhite, contentColor = Color.Black)
                ) { Text("Сохранить") }
            },
            dismissButton = {
                TextButton(onClick = { showWeatherCityDialog = false }) { Text("Отмена", color = TaktColors.TextSecondary) }
            }
        )
    }

    if (showAddAlarmDialog) {
        AlertDialog(
            onDismissRequest = { showAddAlarmDialog = false },
            containerColor = TaktColors.Surface,
            title = { Text("Новый будильник", color = TaktColors.PureWhite) },
            text = {
                CompactTimeRow("Время", alarmHour, alarmMin) { h, m -> alarmHour = h; alarmMin = m }
            },
            confirmButton = {
                Button(
                    onClick = {
                        vm.createWatchAlarm(alarmHour, alarmMin, repeatMode = 1)
                        showAddAlarmDialog = false
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = TaktColors.PureWhite, contentColor = Color.Black)
                ) { Text("Создать") }
            },
            dismissButton = {
                TextButton(onClick = { showAddAlarmDialog = false }) { Text("Отмена", color = TaktColors.TextSecondary) }
            }
        )
    }

    if (showAddReminderDialog) {
        AlertDialog(
            onDismissRequest = { showAddReminderDialog = false },
            containerColor = TaktColors.Surface,
            title = { Text("Новое напоминание", color = TaktColors.PureWhite) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = reminderTitle,
                        onValueChange = { reminderTitle = it },
                        singleLine = true,
                        placeholder = { Text("Название", color = TaktColors.TextTertiary) },
                        shape = RoundedCornerShape(10.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = TaktColors.TextSecondary,
                            unfocusedBorderColor = Color.Transparent,
                            focusedContainerColor = TaktColors.Background,
                            unfocusedContainerColor = TaktColors.Background,
                            focusedTextColor = TaktColors.TextPrimary,
                            unfocusedTextColor = TaktColors.TextPrimary
                        )
                    )
                    CompactTimeRow("Время", reminderHour, reminderMin) { h, m -> reminderHour = h; reminderMin = m }
                }
            },
            confirmButton = {
                Button(
                    enabled = reminderTitle.isNotBlank(),
                    onClick = {
                        val today = LocalDate.now()
                        vm.createWatchReminder(today.year, today.monthValue, today.dayOfMonth, reminderHour, reminderMin, reminderTitle.trim())
                        reminderTitle = ""
                        showAddReminderDialog = false
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = TaktColors.PureWhite, contentColor = Color.Black)
                ) { Text("Добавить") }
            },
            dismissButton = {
                TextButton(onClick = { showAddReminderDialog = false }) { Text("Отмена", color = TaktColors.TextSecondary) }
            }
        )
    }
}

@Composable
private fun ListHeader(title: String, onAdd: () -> Unit, addDescription: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        WhoopSectionHeader(title = title, modifier = Modifier.weight(1f))
        IconButton(onClick = onAdd) {
            Icon(Icons.Rounded.Add, contentDescription = addDescription, tint = TaktColors.PureWhite, modifier = Modifier.size(20.dp))
        }
    }
}

@Composable
private fun EmptyLine(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = TaktColors.TextSecondary,
        modifier = Modifier.padding(16.dp)
    )
}

@Composable
private fun AccessRow(title: String, ok: Boolean, actionLabel: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(modifier = Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(modifier = Modifier.size(8.dp).clip(CircleShape).background(if (ok) TaktColors.RecoveryGreen else TaktColors.RecoveryYellow))
            Text(title, style = MaterialTheme.typography.bodyMedium, color = TaktColors.TextPrimary)
        }
        TextButton(onClick = onClick) { Text(actionLabel, color = TaktColors.PureWhite) }
    }
}

@Composable
private fun WatchToggleRow(title: String, checked: Boolean, onChecked: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(title, style = MaterialTheme.typography.bodyMedium, color = TaktColors.TextPrimary, modifier = Modifier.weight(1f))
        Spacer(Modifier.width(10.dp))
        Switch(
            checked = checked,
            onCheckedChange = onChecked,
            colors = SwitchDefaults.colors(checkedThumbColor = Color.Black, checkedTrackColor = TaktColors.PureWhite, uncheckedTrackColor = TaktColors.SurfaceElevated)
        )
    }
}

@Composable
private fun SyncActionRow(title: String, checked: Boolean, onChecked: (Boolean) -> Unit, onSync: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(title, style = MaterialTheme.typography.bodyMedium, color = TaktColors.TextPrimary, modifier = Modifier.weight(1f))
        IconButton(onClick = onSync) {
            Icon(Icons.Rounded.Sync, contentDescription = "Синхронизировать: $title", tint = TaktColors.TextSecondary, modifier = Modifier.size(18.dp))
        }
        Switch(
            checked = checked,
            onCheckedChange = onChecked,
            colors = SwitchDefaults.colors(checkedThumbColor = Color.Black, checkedTrackColor = TaktColors.PureWhite, uncheckedTrackColor = TaktColors.SurfaceElevated)
        )
    }
}

@Composable
private fun CompactTimeRow(label: String, hour: Int, minute: Int, onChange: (Int, Int) -> Unit) {
    fun shift(delta: Int) {
        val total = ((hour * 60 + minute + delta) % 1440 + 1440) % 1440
        onChange(total / 60, total % 60)
    }
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = TaktColors.TextPrimary)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(
                modifier = Modifier.size(44.dp).clip(CircleShape).background(TaktColors.SurfaceElevated).clickable(role = Role.Button) { shift(-15) },
                contentAlignment = Alignment.Center
            ) { Icon(Icons.Rounded.Remove, contentDescription = "Минус 15 минут", tint = TaktColors.TextPrimary, modifier = Modifier.size(18.dp)) }
            Text(TaktFormatters.timeHm(hour, minute), style = TaktNumericStyles.DialSecondary, color = TaktColors.PureWhite)
            Box(
                modifier = Modifier.size(44.dp).clip(CircleShape).background(TaktColors.SurfaceElevated).clickable(role = Role.Button) { shift(15) },
                contentAlignment = Alignment.Center
            ) { Icon(Icons.Rounded.Add, contentDescription = "Плюс 15 минут", tint = TaktColors.TextPrimary, modifier = Modifier.size(18.dp)) }
        }
    }
}

@Composable
private fun GoalSlider(label: String, valueText: String, value: Float, range: ClosedFloatingPointRange<Float>, stepSize: Float, onValueChange: (Float) -> Unit) {
    Column {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, style = MaterialTheme.typography.bodySmall, color = TaktColors.TextSecondary)
            Text(valueText, style = TaktNumericStyles.CompactMetric, color = TaktColors.PureWhite)
        }
        Slider(
            value = value.coerceIn(range),
            onValueChange = { raw ->
                val snapped = (raw / stepSize).roundToInt() * stepSize
                onValueChange(snapped.coerceIn(range))
            },
            valueRange = range,
            colors = SliderDefaults.colors(
                thumbColor = TaktColors.PureWhite,
                activeTrackColor = TaktColors.PureWhite,
                inactiveTrackColor = TaktColors.TrackBackground
            )
        )
    }
}
