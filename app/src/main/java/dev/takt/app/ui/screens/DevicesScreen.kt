package dev.takt.app.ui.screens

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SaveAlt
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.Vibration
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.takt.app.ai.AiProvider
import dev.takt.app.compute.strain.StrainCalibration
import dev.takt.app.compute.strain.WhoopWearSite
import dev.takt.app.protocol.omron.OmronBpGattClient
import dev.takt.app.protocol.omron.OmronBpScanner
import dev.takt.app.protocol.whoop.WhoopBleClient
import dev.takt.app.protocol.xiaomi.XiaomiCloudAuthClient
import dev.takt.app.protocol.xiaomi.XiaomiScaleS400Scanner
import dev.takt.app.protocol.xiaomi.XiaomiWatchClient
import dev.takt.app.service.CompanionBinder
import dev.takt.app.service.DiscoveredWearable
import dev.takt.app.service.WearableCategory
import dev.takt.app.ui.TaktViewModel
import dev.takt.app.ui.components.TaktBlock
import dev.takt.app.ui.components.TaktRowDivider
import dev.takt.app.ui.components.WhoopSectionHeader
import dev.takt.app.ui.components.WhoopSegmentedTrack
import dev.takt.app.ui.theme.LocalReducedMotion
import dev.takt.app.ui.theme.TaktColors
import dev.takt.app.ui.theme.TaktFonts
import dev.takt.app.ui.theme.TaktMotion
import dev.takt.app.ui.theme.TaktNumericStyles
import kotlinx.coroutines.flow.StateFlow
import java.time.LocalDate
import kotlin.math.roundToInt

/** Scroll anchor for [DevicesScreen]. FORMULAS is kept for nav compatibility and opens at the top. */
enum class SettingsSection {
    WEARABLES,
    AI,
    FORMULAS
}

/** «Настройки»: one page — Датчики · ИИ · Профиль. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DevicesScreen(
    vm: TaktViewModel,
    initialSection: SettingsSection = SettingsSection.WEARABLES,
    onBack: () -> Unit,
    onOpenWatchControl: () -> Unit = {}
) {
    val context = LocalContext.current
    val whoop by vm.whoopStatus.collectAsStateWithLifecycle()
    val redmi by vm.redmiStatus.collectAsStateWithLifecycle()
    val scaleStatus by vm.scaleStatus.collectAsStateWithLifecycle()
    val scaleGattStatus by vm.scaleGattStatus.collectAsStateWithLifecycle()
    val omronStatus by vm.omronStatus.collectAsStateWithLifecycle()
    val omronScanStatus by vm.omronScanStatus.collectAsStateWithLifecycle()
    val discovery by vm.discoveryState.collectAsStateWithLifecycle()
    val aiConfig by vm.aiConfig.collectAsStateWithLifecycle()
    val algo by vm.algoParams.collectAsStateWithLifecycle()
    val srpeDrift by vm.srpeDrift.collectAsStateWithLifecycle()
    val storedWhoopMac by vm.whoopMac.collectAsStateWithLifecycle()
    val storedRedmiMac by vm.redmiMac.collectAsStateWithLifecycle()
    val storedRedmiKey by vm.redmiAuthKey.collectAsStateWithLifecycle()
    val storedScaleToken by vm.scaleLoginToken.collectAsStateWithLifecycle()
    val storedOmronMac by vm.omronMac.collectAsStateWithLifecycle()
    val storedOmronPaired by vm.omronPaired.collectAsStateWithLifecycle()
    val storedHeightCm by vm.userHeightCm.collectAsStateWithLifecycle()
    val storedAgeYears by vm.userAgeYears.collectAsStateWithLifecycle()
    val cloudBusy by vm.cloudFetchBusy.collectAsStateWithLifecycle()
    val cloudResult by vm.cloudFetchResult.collectAsStateWithLifecycle()

    val powerManager = remember(context) {
        context.getSystemService(Context.POWER_SERVICE) as? PowerManager
    }
    var batteryExempt by remember(context) {
        mutableStateOf(powerManager?.isIgnoringBatteryOptimizations(context.packageName) ?: true)
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, powerManager) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                batteryExempt = powerManager?.isIgnoringBatteryOptimizations(context.packageName) ?: true
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val dbBackupLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/x-sqlite3")
    ) { uri ->
        if (uri != null) vm.exportDatabaseBackup(uri)
    }

    var showModelInput by remember { mutableStateOf(false) }
    var showXiaomiLoginDialog by remember { mutableStateOf(false) }
    var pendingCompanionMac by remember { mutableStateOf<String?>(null) }

    var heightSlider by remember(storedHeightCm) { mutableFloatStateOf(storedHeightCm.toFloat()) }
    var ageSlider by remember(storedAgeYears) { mutableFloatStateOf(storedAgeYears.toFloat()) }
    var isFemaleInput by remember(algo.isFemale) { mutableStateOf(algo.isFemale) }
    var wearSiteInput by remember(algo.wearSite) { mutableStateOf(algo.wearSite) }

    var apiKeyInput by remember(aiConfig.provider, aiConfig.apiKey) { mutableStateOf(aiConfig.apiKey) }
    var baseUrlInput by remember(aiConfig.provider, aiConfig.baseUrl) { mutableStateOf(aiConfig.baseUrl) }
    var modelInput by remember(aiConfig.provider, aiConfig.model) { mutableStateOf(aiConfig.model) }

    val scrollState = rememberScrollState()
    var aiSectionY by remember { mutableStateOf<Int?>(null) }
    var didInitialScroll by remember(initialSection) { mutableStateOf(false) }
    LaunchedEffect(aiSectionY, initialSection) {
        val y = aiSectionY
        if (!didInitialScroll && initialSection == SettingsSection.AI && y != null) {
            didInitialScroll = true
            scrollState.scrollTo(y)
        }
    }

    val btPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        vm.refreshBondedOnly()
    }

    val companionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) {
        pendingCompanionMac?.let { mac ->
            CompanionBinder.startObservingByContext(context, mac)
        }
        pendingCompanionMac = null
        vm.startBackgroundSync()
    }

    fun triggerCompanionPresence(mac: String, isBleOnly: Boolean) {
        pendingCompanionMac = mac
        CompanionBinder.requestPresenceAssociation(
            context = context,
            macAddress = mac,
            isBleOnly = isBleOnly,
            onIntentSenderReady = { sender ->
                runCatching {
                    companionLauncher.launch(IntentSenderRequest.Builder(sender).build())
                }
            },
            onAlreadyAssociated = {
                pendingCompanionMac = null
                vm.startBackgroundSync()
            },
            onUnsupportedOrFailed = {
                pendingCompanionMac = null
                vm.startBackgroundSync()
            }
        )
    }

    fun openXiaomiLogin() {
        vm.clearCloudFetchResult()
        showXiaomiLoginDialog = true
    }

    DisposableEffect(Unit) {
        val anyMissing = storedWhoopMac.isBlank() || storedRedmiMac.isBlank() || storedOmronMac.isBlank()
        if (anyMissing) vm.refreshAndScanWearables() else vm.refreshBondedOnly()
        onDispose { vm.stopWearableScan() }
    }

    LaunchedEffect(storedRedmiKey) {
        if (storedRedmiKey.length >= 32 && showXiaomiLoginDialog) {
            showXiaomiLoginDialog = false
            if (storedRedmiMac.isNotBlank()) triggerCompanionPresence(storedRedmiMac, isBleOnly = false)
        }
    }

    LaunchedEffect(storedScaleToken) {
        if (storedScaleToken.length == 24 && showXiaomiLoginDialog) {
            showXiaomiLoginDialog = false
        }
    }

    val whoopCandidates = remember(discovery.devices) {
        discovery.devices.filter { it.category == WearableCategory.WHOOP }
    }
    val redmiCandidates = remember(discovery.devices) {
        discovery.devices.filter { it.category == WearableCategory.REDMI_WATCH }
    }
    val omronCandidates = remember(discovery.devices) {
        discovery.devices.filter { it.category == WearableCategory.OMRON_BP }
    }
    val notFound = if (discovery.isScanning) "Поиск…" else "Не найден"

    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(TaktColors.Background)
            .statusBarsPadding()
            .imePadding()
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
                    text = "Настройки",
                    style = MaterialTheme.typography.headlineSmall,
                    color = TaktColors.PureWhite
                )
            },
            actions = {
                IconButton(onClick = { vm.startBackgroundSync() }) {
                    if (discovery.isScanning) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = TaktColors.TextPrimary
                        )
                    } else {
                        Icon(Icons.Rounded.Refresh, contentDescription = "Синхронизировать", tint = TaktColors.TextPrimary)
                    }
                }
            }
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(scrollState)
                .padding(start = 20.dp, end = 20.dp, top = 14.dp, bottom = 32.dp + navBottom),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // ── ДАТЧИКИ ──
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                WhoopSectionHeader(title = "Датчики")

                if (!discovery.permissionsGranted) {
                    NoticeRow(text = "Нет доступа к Bluetooth", actionLabel = "Разрешить") {
                        val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
                        } else {
                            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
                        }
                        btPermissionLauncher.launch(perms)
                    }
                } else if (!discovery.bluetoothEnabled) {
                    NoticeRow(text = "Bluetooth выключен")
                }
                if (!batteryExempt) {
                    NoticeRow(text = "Оптимизация батареи", actionLabel = "Снять") {
                        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                            data = Uri.parse("package:${context.packageName}")
                        }
                        runCatching { context.startActivity(intent) }.onFailure {
                            runCatching {
                                context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                            }
                        }
                    }
                }

                TaktBlock(padding = 0.dp) {
                    // WHOOP
                    val whoopConnected = whoop.state == WhoopBleClient.ConnectionState.CONNECTED ||
                        whoop.state == WhoopBleClient.ConnectionState.SYNCING
                    if (storedWhoopMac.isNotBlank()) {
                        SensorRow(
                            name = "WHOOP",
                            status = when (whoop.state) {
                                WhoopBleClient.ConnectionState.CONNECTED -> "Подключён"
                                WhoopBleClient.ConnectionState.SYNCING ->
                                    whoop.syncProgressPct?.let { "Синхр. $it%" } ?: "Синхр…"
                                WhoopBleClient.ConnectionState.CONNECTING,
                                WhoopBleClient.ConnectionState.HANDSHAKING -> "Подключение…"
                                WhoopBleClient.ConnectionState.ERROR -> "Ошибка"
                                WhoopBleClient.ConnectionState.DISCONNECTED -> "Нет связи"
                            },
                            tint = when {
                                whoopConnected -> TaktColors.RecoveryGreen
                                whoop.state == WhoopBleClient.ConnectionState.ERROR -> TaktColors.RecoveryRed
                                else -> TaktColors.TextTertiary
                            },
                            battery = whoop.batteryPct
                        ) {
                            WhoopLiveHrReadout(liveHrFlow = vm.whoopLiveHr)
                            IconButton(onClick = { vm.testWhoopHaptics() }) {
                                Icon(
                                    Icons.Rounded.Vibration,
                                    contentDescription = "Тест вибрации",
                                    tint = TaktColors.TextSecondary,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }
                    } else {
                        SensorRow(name = "WHOOP", status = notFound, tint = TaktColors.TextTertiary, battery = null)
                        whoopCandidates.forEach { dev ->
                            CandidateRow(device = dev) {
                                vm.bindDiscoveredWhoop(dev)
                                triggerCompanionPresence(dev.mac, isBleOnly = true)
                            }
                        }
                    }

                    TaktRowDivider()

                    // Redmi Watch
                    val redmiConnected = redmi.state == XiaomiWatchClient.ConnectionState.CONNECTED ||
                        redmi.state == XiaomiWatchClient.ConnectionState.SYNCING
                    val hasRedmiKey = storedRedmiKey.length >= 32
                    if (storedRedmiMac.isNotBlank()) {
                        SensorRow(
                            name = "Redmi Watch",
                            status = when {
                                !hasRedmiKey -> "Нужен ключ"
                                redmi.state == XiaomiWatchClient.ConnectionState.CONNECTED -> "Подключены"
                                redmi.state == XiaomiWatchClient.ConnectionState.SYNCING -> "Синхр…"
                                redmi.state == XiaomiWatchClient.ConnectionState.AUTHENTICATING -> "Подключение…"
                                redmi.state == XiaomiWatchClient.ConnectionState.ERROR -> "Ошибка"
                                else -> "Нет связи"
                            },
                            tint = when {
                                !hasRedmiKey -> TaktColors.RecoveryYellow
                                redmiConnected -> TaktColors.RecoveryGreen
                                redmi.state == XiaomiWatchClient.ConnectionState.ERROR -> TaktColors.RecoveryRed
                                else -> TaktColors.TextTertiary
                            },
                            battery = redmi.batteryPct
                        ) {
                            if (hasRedmiKey) {
                                RowAction(label = "Часы", primary = false, onClick = onOpenWatchControl)
                            } else {
                                RowAction(label = "Ключ", primary = true, onClick = ::openXiaomiLogin)
                            }
                        }
                    } else {
                        SensorRow(name = "Redmi Watch", status = notFound, tint = TaktColors.TextTertiary, battery = null)
                        redmiCandidates.forEach { dev ->
                            CandidateRow(device = dev) {
                                vm.bindDiscoveredRedmi(dev)
                                triggerCompanionPresence(dev.mac, isBleOnly = false)
                            }
                        }
                    }

                    TaktRowDivider()

                    // Весы
                    val hasScaleToken = storedScaleToken.length == 24
                    val scaleListening = scaleStatus.state == XiaomiScaleS400Scanner.State.LISTENING
                    SensorRow(
                        name = "Весы",
                        status = when {
                            scaleGattStatus.syncing -> "Синхр…"
                            scaleGattStatus.lastError != null -> "Ошибка"
                            !hasScaleToken -> "Нужен ключ"
                            scaleListening -> "Подключены"
                            else -> "Нет связи"
                        },
                        tint = when {
                            scaleGattStatus.lastError != null -> TaktColors.RecoveryRed
                            !hasScaleToken -> TaktColors.RecoveryYellow
                            scaleListening || scaleGattStatus.syncing -> TaktColors.RecoveryGreen
                            else -> TaktColors.TextTertiary
                        },
                        battery = null
                    ) {
                        if (hasScaleToken) {
                            IconButton(
                                onClick = { vm.syncScaleGattNow() },
                                enabled = !scaleGattStatus.syncing
                            ) {
                                Icon(
                                    Icons.Rounded.Sync,
                                    contentDescription = "Синхронизировать весы",
                                    tint = TaktColors.TextSecondary,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        } else {
                            RowAction(label = "Ключ", primary = true, onClick = ::openXiaomiLogin)
                        }
                    }

                    TaktRowDivider()

                    // Omron
                    val omronBusy = omronStatus.state == OmronBpGattClient.State.CONNECTING ||
                        omronStatus.state == OmronBpGattClient.State.PAIRING ||
                        omronStatus.state == OmronBpGattClient.State.SYNCING
                    val omronListening = omronScanStatus.state == OmronBpScanner.State.LISTENING ||
                        omronScanStatus.state == OmronBpScanner.State.SESSION_ACTIVE
                    val needsRePair = !storedOmronPaired ||
                        omronStatus.lastError?.contains("Ключ", ignoreCase = true) == true
                    if (storedOmronMac.isNotBlank()) {
                        SensorRow(
                            name = "Omron",
                            status = when {
                                omronBusy -> "Синхр…"
                                omronStatus.lastError != null -> "Ошибка"
                                !storedOmronPaired -> "Не сопряжён"
                                else -> "Готов"
                            },
                            tint = when {
                                omronStatus.lastError != null -> TaktColors.RecoveryRed
                                storedOmronPaired || omronListening -> TaktColors.RecoveryGreen
                                else -> TaktColors.TextTertiary
                            },
                            battery = omronStatus.batteryPct
                        ) {
                            IconButton(onClick = { vm.syncOmronNow() }, enabled = !omronBusy) {
                                Icon(
                                    Icons.Rounded.Sync,
                                    contentDescription = "Синхронизировать тонометр",
                                    tint = TaktColors.TextSecondary,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                            if (needsRePair) {
                                RowAction(label = "Сопрячь", primary = true, enabled = !omronBusy) {
                                    vm.pairOmronNow()
                                }
                            }
                        }
                    } else {
                        SensorRow(name = "Omron", status = notFound, tint = TaktColors.TextTertiary, battery = null)
                        omronCandidates.forEach { dev ->
                            CandidateRow(device = dev) {
                                vm.bindDiscoveredOmron(dev, startPairingNow = true)
                                triggerCompanionPresence(dev.mac, isBleOnly = true)
                            }
                        }
                    }
                }
            }

            // ── ИИ ──
            Column(
                modifier = Modifier.onGloballyPositioned { coords ->
                    if (aiSectionY == null) aiSectionY = coords.positionInParent().y.roundToInt()
                },
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                WhoopSectionHeader(title = "ИИ")
                TaktBlock(padding = 16.dp) {
                    ProviderChips(
                        selected = aiConfig.provider,
                        onSelect = { vm.selectAiProvider(it) }
                    )

                    Spacer(Modifier.height(14.dp))
                    TaktInput(
                        value = apiKeyInput,
                        onValueChange = { apiKeyInput = it },
                        label = "API-ключ",
                        placeholder = "sk-...",
                        isSecret = true,
                        monospace = true
                    )

                    if (aiConfig.provider == AiProvider.CUSTOM) {
                        Spacer(Modifier.height(10.dp))
                        TaktInput(
                            value = baseUrlInput,
                            onValueChange = { baseUrlInput = it },
                            label = "Адрес API",
                            placeholder = aiConfig.provider.defaultBaseUrl,
                            monospace = true
                        )
                        Spacer(Modifier.height(10.dp))
                        TaktInput(
                            value = modelInput,
                            onValueChange = { modelInput = it },
                            label = "Модель",
                            placeholder = aiConfig.provider.defaultModel,
                            monospace = true
                        )
                    } else {
                        Spacer(Modifier.height(8.dp))
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .clickable(role = Role.Button) { showModelInput = !showModelInput },
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Модель", style = MaterialTheme.typography.bodySmall, color = TaktColors.TextSecondary)
                            Icon(
                                imageVector = if (showModelInput) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                                contentDescription = if (showModelInput) "Скрыть" else "Показать",
                                tint = TaktColors.TextSecondary
                            )
                        }
                        if (showModelInput) {
                            TaktInput(
                                value = modelInput,
                                onValueChange = { modelInput = it },
                                label = "Модель",
                                placeholder = aiConfig.provider.defaultModel,
                                monospace = true
                            )
                        }
                    }

                    Spacer(Modifier.height(14.dp))
                    PrimaryButton(label = "Сохранить") {
                        vm.saveAiConfig(
                            aiConfig.copy(
                                apiKey = apiKeyInput,
                                baseUrl = baseUrlInput,
                                model = modelInput
                            )
                        )
                    }
                }
            }

            // ── ПРОФИЛЬ ──
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                WhoopSectionHeader(title = "Профиль")
                TaktBlock(padding = 16.dp) {
                    val sexOpts = listOf(false to "Мужской", true to "Женский")
                    WhoopSegmentedTrack(
                        options = sexOpts,
                        selected = sexOpts.first { it.first == isFemaleInput },
                        onSelect = { (fem, _) -> isFemaleInput = fem }
                    ) { (_, label), sel ->
                        Text(label, style = MaterialTheme.typography.labelSmall, color = if (sel) TaktColors.PureWhite else TaktColors.TextSecondary, maxLines = 1)
                    }
                    Spacer(Modifier.height(14.dp))

                    Text(
                        text = "Расположение WHOOP",
                        style = MaterialTheme.typography.labelSmall,
                        color = TaktColors.TextSecondary
                    )
                    Spacer(Modifier.height(6.dp))
                    val siteOpts = WhoopWearSite.entries.toList()
                    WhoopSegmentedTrack(
                        options = siteOpts,
                        selected = wearSiteInput,
                        onSelect = { wearSiteInput = it }
                    ) { site, sel ->
                        Text(site.labelRu, style = MaterialTheme.typography.labelSmall, color = if (sel) TaktColors.PureWhite else TaktColors.TextSecondary, maxLines = 1)
                    }
                    Spacer(Modifier.height(14.dp))

                    ValueRow("Рост", "${heightSlider.roundToInt()} см")
                    Slider(
                        value = heightSlider,
                        onValueChange = { heightSlider = it },
                        valueRange = 140f..215f,
                        colors = SliderDefaults.colors(thumbColor = TaktColors.PureWhite, activeTrackColor = TaktColors.PureWhite, inactiveTrackColor = TaktColors.TrackBackground)
                    )
                    Spacer(Modifier.height(6.dp))

                    ValueRow("Возраст", "${ageSlider.roundToInt()} лет")
                    Slider(
                        value = ageSlider,
                        onValueChange = { ageSlider = it },
                        valueRange = 16f..80f,
                        colors = SliderDefaults.colors(thumbColor = TaktColors.PureWhite, activeTrackColor = TaktColors.PureWhite, inactiveTrackColor = TaktColors.TrackBackground)
                    )

                    Spacer(Modifier.height(10.dp))
                    val cal = algo.strainCalibration
                    val calLabel = buildString {
                        append(cal.source.labelRu)
                        cal.fitMae?.let { append(" · ±${String.format(java.util.Locale.US, "%.1f", it)}") }
                    }
                    ValueRow("Калибровка нагрузки", calLabel)

                    if (srpeDrift.shouldSuggestRecalibration && srpeDrift.adviceRu != null && srpeDrift.proposedCalibration != null) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = srpeDrift.adviceRu!!,
                            style = MaterialTheme.typography.bodySmall,
                            color = TaktColors.TextSecondary
                        )
                        Spacer(Modifier.height(6.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            RowAction(label = "Уточнить по sRPE", primary = false) {
                                vm.applyStrainCalibration(srpeDrift.proposedCalibration!!)
                            }
                            RowAction(label = "Сброс", primary = false) {
                                vm.applyStrainCalibration(StrainCalibration.DEFAULT)
                            }
                        }
                    } else {
                        Spacer(Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            RowAction(label = "Перекалибровать", primary = false) {
                                vm.recalibrateStrainFromBundledWhoop()
                            }
                        }
                    }

                    Spacer(Modifier.height(12.dp))
                    PrimaryButton(label = "Сохранить") {
                        vm.saveCalibrationProfile(
                            params = algo.copy(isFemale = isFemaleInput, wearSite = wearSiteInput),
                            heightCm = heightSlider.roundToInt(),
                            ageYears = ageSlider.roundToInt()
                        )
                    }
                }
            }

            // ── Резервная копия ──
            TaktBlock(
                onClick = { dbBackupLauncher.launch("takt_backup_${LocalDate.now()}.db") },
                padding = 14.dp
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 36.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.SaveAlt,
                        contentDescription = null,
                        tint = TaktColors.TextSecondary,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = "Резервная копия",
                        style = MaterialTheme.typography.bodyMedium,
                        color = TaktColors.TextPrimary
                    )
                }
            }
        }
    }

    if (showXiaomiLoginDialog) {
        XiaomiCloudKeyDialog(
            busy = cloudBusy,
            result = cloudResult,
            onFetch = { user, pass, reg -> vm.fetchXiaomiWatchKeyFromCloud(user, pass, reg) },
            onSubmit2fa = { code -> vm.submitXiaomi2faCode(code) },
            onSelectWatch = { watch ->
                if (watch.isScale) {
                    vm.applyCloudScaleKey(watch)
                } else {
                    vm.applyCloudWatchKey(watch)
                    if (watch.mac.isNotBlank()) triggerCompanionPresence(watch.mac, isBleOnly = false)
                }
                showXiaomiLoginDialog = false
            },
            onOpenVerificationUrl = { url ->
                if (XiaomiCloudAuthClient.isTrustedXiaomiUrl(url)) {
                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                        addCategory(Intent.CATEGORY_BROWSABLE)
                    }
                    runCatching { context.startActivity(intent) }
                }
            },
            onDismiss = {
                vm.clearCloudFetchResult()
                showXiaomiLoginDialog = false
            }
        )
    }
}

@Composable
private fun SensorRow(
    name: String,
    status: String,
    tint: Color,
    battery: Int?,
    trailing: @Composable RowScope.() -> Unit = {}
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = name,
                style = MaterialTheme.typography.titleMedium,
                color = TaktColors.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(tint)
                )
                Text(
                    text = status,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (tint == TaktColors.TextTertiary) TaktColors.TextSecondary else tint,
                    maxLines = 1
                )
            }
        }
        battery?.let {
            Text(
                text = "$it%",
                style = TaktNumericStyles.CompactMetric,
                color = TaktColors.TextSecondary
            )
        }
        trailing()
    }
}

@Composable
private fun CandidateRow(device: DiscoveredWearable, onSelect: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 8.dp, top = 4.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = device.name,
            style = MaterialTheme.typography.bodyMedium,
            color = TaktColors.TextSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        RowAction(label = "Подключить", primary = true, onClick = onSelect)
    }
}

@Composable
private fun NoticeRow(text: String, actionLabel: String? = null, onAction: () -> Unit = {}) {
    TaktBlock(padding = 0.dp) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .padding(start = 16.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = text,
                style = MaterialTheme.typography.bodyMedium,
                color = TaktColors.TextPrimary,
                modifier = Modifier.weight(1f)
            )
            if (actionLabel != null) {
                RowAction(label = actionLabel, primary = true, onClick = onAction)
            }
        }
    }
}

@Composable
private fun RowAction(label: String, primary: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.heightIn(min = 48.dp),
        shape = RoundedCornerShape(10.dp),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = if (primary) TaktColors.PureWhite else TaktColors.SurfaceElevated,
            contentColor = if (primary) Color.Black else TaktColors.TextPrimary
        )
    ) {
        Text(label, style = MaterialTheme.typography.labelLarge, maxLines = 1)
    }
}

@Composable
private fun PrimaryButton(label: String, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        shape = RoundedCornerShape(10.dp),
        colors = ButtonDefaults.buttonColors(containerColor = TaktColors.PureWhite, contentColor = Color.Black)
    ) {
        Text(label, style = MaterialTheme.typography.labelLarge)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProviderChips(selected: AiProvider, onSelect: (AiProvider) -> Unit) {
    val reduced = LocalReducedMotion.current
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        AiProvider.entries.forEach { provider ->
            val isSelected = selected == provider
            val bg by animateColorAsState(
                targetValue = if (isSelected) Color(0xFF262F3B) else TaktColors.SurfaceElevated,
                animationSpec = TaktMotion.colorSpec(TaktMotion.DurationFeedbackMs, reduced),
                label = "providerBg"
            )
            val fg by animateColorAsState(
                targetValue = if (isSelected) TaktColors.PureWhite else TaktColors.TextSecondary,
                animationSpec = TaktMotion.colorSpec(TaktMotion.DurationFeedbackMs, reduced),
                label = "providerFg"
            )
            Surface(
                onClick = { onSelect(provider) },
                shape = RoundedCornerShape(99.dp),
                color = bg
            ) {
                Box(
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .padding(horizontal = 14.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = provider.displayName,
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                        color = fg
                    )
                }
            }
        }
    }
}

@Composable
private fun WhoopLiveHrReadout(liveHrFlow: StateFlow<WhoopBleClient.LiveHrSnapshot>) {
    val live by liveHrFlow.collectAsStateWithLifecycle()
    live.liveHr?.let { hr ->
        Row(
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text("$hr", style = TaktNumericStyles.DialSecondary, color = TaktColors.PureWhite)
            Text(
                text = "уд/м",
                style = MaterialTheme.typography.labelSmall,
                color = TaktColors.TextSecondary,
                modifier = Modifier.padding(bottom = 3.dp)
            )
        }
    }
}

@Composable
private fun ValueRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = TaktColors.TextPrimary)
        Text(value, style = TaktNumericStyles.CompactMetric, color = TaktColors.PureWhite)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun XiaomiCloudKeyDialog(
    busy: Boolean,
    result: XiaomiCloudAuthClient.FetchResult?,
    onFetch: (String, String, XiaomiCloudAuthClient.Region) -> Unit,
    onSubmit2fa: (String) -> Unit,
    onSelectWatch: (XiaomiCloudAuthClient.CloudWatchKey) -> Unit,
    onOpenVerificationUrl: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var twoFaCode by remember { mutableStateOf("") }
    var selectedRegion by remember { mutableStateOf(XiaomiCloudAuthClient.Region.AUTO) }
    val awaiting2fa = result is XiaomiCloudAuthClient.FetchResult.Needs2faCode

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = TaktColors.Surface,
        title = { Text("Вход Xiaomi", color = TaktColors.PureWhite) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (!awaiting2fa) {
                    TaktInput(
                        value = username,
                        onValueChange = { username = it },
                        label = "Логин",
                        placeholder = "name@example.com"
                    )
                    TaktInput(
                        value = password,
                        onValueChange = { password = it },
                        label = "Пароль",
                        placeholder = "••••••••",
                        isSecret = true
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        XiaomiCloudAuthClient.Region.entries.forEach { reg ->
                            val sel = reg == selectedRegion
                            Surface(
                                onClick = { selectedRegion = reg },
                                shape = RoundedCornerShape(8.dp),
                                color = if (sel) TaktColors.PureWhite else TaktColors.SurfaceElevated
                            ) {
                                Text(
                                    text = reg.labelRu,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (sel) Color.Black else TaktColors.TextPrimary,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp)
                                )
                            }
                        }
                    }
                } else {
                    Text(
                        text = (result as XiaomiCloudAuthClient.FetchResult.Needs2faCode).messageRu,
                        style = MaterialTheme.typography.bodySmall,
                        color = TaktColors.TextPrimary
                    )
                    TaktInput(
                        value = twoFaCode,
                        onValueChange = { twoFaCode = it.filter(Char::isDigit).take(6) },
                        label = "Код подтверждения",
                        placeholder = "123456",
                        monospace = true
                    )
                }

                when (result) {
                    is XiaomiCloudAuthClient.FetchResult.Success -> {
                        if (result.watches.size > 1) {
                            result.watches.forEach { w ->
                                Button(
                                    onClick = { onSelectWatch(w) },
                                    modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp),
                                    shape = RoundedCornerShape(10.dp),
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = TaktColors.SurfaceElevated,
                                        contentColor = TaktColors.TextPrimary
                                    )
                                ) {
                                    Text("${w.name} (${w.mac})", maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                    is XiaomiCloudAuthClient.FetchResult.NeedsVerification -> {
                        Text(result.messageRu, style = MaterialTheme.typography.bodySmall, color = TaktColors.RecoveryYellow)
                        TextButton(onClick = { onOpenVerificationUrl(result.verificationUrl) }) {
                            Text("Открыть проверку", color = TaktColors.StrainBlue)
                        }
                    }
                    is XiaomiCloudAuthClient.FetchResult.Error -> {
                        Text(result.messageRu, style = MaterialTheme.typography.bodySmall, color = TaktColors.RecoveryRed)
                    }
                    else -> {}
                }
            }
        },
        confirmButton = {
            Button(
                enabled = !busy && (if (awaiting2fa) twoFaCode.length >= 4 else username.isNotBlank() && password.isNotBlank()),
                onClick = {
                    if (awaiting2fa) onSubmit2fa(twoFaCode)
                    else onFetch(username, password, selectedRegion)
                },
                shape = RoundedCornerShape(10.dp),
                colors = ButtonDefaults.buttonColors(containerColor = TaktColors.PureWhite, contentColor = Color.Black)
            ) {
                if (busy) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = Color.Black)
                } else {
                    Text(if (awaiting2fa) "Подтвердить" else "Войти")
                }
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
private fun TaktInput(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    placeholder: String,
    isSecret: Boolean = false,
    monospace: Boolean = false
) {
    var visible by remember { mutableStateOf(!isSecret) }
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = Modifier.fillMaxWidth(),
        singleLine = true,
        label = { Text(label, style = MaterialTheme.typography.labelSmall, color = TaktColors.TextSecondary) },
        placeholder = { Text(placeholder, style = MaterialTheme.typography.bodySmall, color = TaktColors.TextTertiary) },
        textStyle = TextStyle(
            fontFamily = if (monospace) TaktFonts.IbmMono else TaktFonts.GolosUi,
            fontSize = 13.sp,
            color = TaktColors.TextPrimary
        ),
        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = if (isSecret) {
            {
                IconButton(onClick = { visible = !visible }) {
                    Icon(
                        imageVector = if (visible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                        contentDescription = if (visible) "Скрыть" else "Показать",
                        tint = TaktColors.TextSecondary,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        } else null,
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
}
