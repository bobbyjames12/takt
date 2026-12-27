package dev.takt.app.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.DirectionsRun
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import dev.takt.app.ui.screens.BloodPressureScreen
import dev.takt.app.ui.screens.DevicesScreen
import dev.takt.app.ui.screens.CoachPane
import dev.takt.app.ui.screens.DaySummaryPane
import dev.takt.app.ui.screens.DiaryCalendarScreen
import dev.takt.app.ui.screens.JournalHabitsPane
import dev.takt.app.ui.screens.JournalSectionScreen
import dev.takt.app.ui.screens.MetricHistoryScreen
import dev.takt.app.ui.screens.MetricKind
import dev.takt.app.ui.screens.RecoveryScreen
import dev.takt.app.ui.screens.SettingsSection
import dev.takt.app.ui.screens.SleepScreen
import dev.takt.app.ui.screens.TodayScreen
import dev.takt.app.ui.screens.WatchControlScreen
import dev.takt.app.ui.screens.WeightScreen
import dev.takt.app.ui.screens.WorkoutDetailScreen
import dev.takt.app.ui.screens.WorkoutsScreen
import dev.takt.app.ui.theme.LocalReducedMotion
import dev.takt.app.ui.theme.TaktColors
import dev.takt.app.ui.theme.TaktMotion

/** Two root tabs. Sleep, recovery, pressure, weight and the former journal sections open from Home. */
private enum class TaktTab(val route: String, val labelRu: String, val icon: ImageVector) {
    TODAY("today", "Главная", Icons.Rounded.Home),
    WORKOUTS("workouts", "Спорт", Icons.AutoMirrored.Rounded.DirectionsRun)
}

private const val ROUTE_DEVICES_PATTERN = "devices?section={section}"
private const val ROUTE_WATCH_CONTROL = "watch_control"
private const val ROUTE_WEIGHT = "weight"
private const val ROUTE_RECOVERY = "recovery"
private const val ROUTE_SLEEP = "sleep"
private const val ROUTE_PRESSURE = "pressure"
private const val ROUTE_CALENDAR = "calendar"
private const val ROUTE_HABITS = "habits"
private const val ROUTE_COACH = "coach"
private const val ROUTE_DAY_SUMMARY = "day_summary"
private const val ROUTE_METRIC_PATTERN = "metric/{kind}?date={date}"

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TaktApp(vm: TaktViewModel) {
    val navController = rememberNavController()
    val backStack by navController.currentBackStackEntryAsState()
    val currentRoute = backStack?.destination?.route
    val isTopTab = TaktTab.entries.any { it.route == currentRoute }

    // Hide bottom bar while IME keyboard is open so it never jumps above the keyboard
    val imeVisible = WindowInsets.isImeVisible
    val isWideScreen = LocalConfiguration.current.screenWidthDp >= 600
    val showBottomBar = isTopTab && !isWideScreen && !imeVisible
    val showRail = isTopTab && isWideScreen

    val snackbarHostState = remember { SnackbarHostState() }
    val banner by vm.bannerEvent.collectAsStateWithLifecycle()
    LaunchedEffect(banner) {
        banner?.let { ev ->
            val result = snackbarHostState.showSnackbar(
                message = ev.message,
                actionLabel = ev.actionLabel,
                duration = if (ev.actionLabel != null) SnackbarDuration.Long else SnackbarDuration.Short
            )
            if (result == SnackbarResult.ActionPerformed) {
                ev.onAction?.invoke()
            }
            vm.clearBanner()
        }
    }

    fun navigateTab(tab: TaktTab) {
        navController.navigate(tab.route) {
            popUpTo(navController.graph.findStartDestination().id) { saveState = true }
            launchSingleTop = true
            restoreState = true
        }
    }

    fun openDevices(section: SettingsSection = SettingsSection.WEARABLES) {
        navController.navigate("devices?section=${section.name}") {
            launchSingleTop = true
        }
    }

    fun openCoach() {
        navController.navigate(ROUTE_COACH) { launchSingleTop = true }
    }

    fun openMetric(kind: MetricKind, dateIso: String?) {
        navController.navigate("metric/${kind.name}" + (dateIso?.let { "?date=$it" } ?: "")) { launchSingleTop = true }
    }

    fun openRoute(route: String) {
        navController.navigate(route) { launchSingleTop = true }
    }

    val reducedMotion = LocalReducedMotion.current
    val tabEnter: EnterTransition = if (reducedMotion) {
        fadeIn(tween(80))
    } else {
        fadeIn(tween(TaktMotion.DurationStateMs, easing = TaktMotion.EaseOutExpo)) +
            scaleIn(initialScale = 0.985f, animationSpec = tween(TaktMotion.DurationStateMs, easing = TaktMotion.EaseOutExpo))
    }
    val tabExit: ExitTransition = if (reducedMotion) {
        fadeOut(tween(60))
    } else {
        fadeOut(tween(120, easing = TaktMotion.EaseInFast))
    }
    val pushEnter: EnterTransition = if (reducedMotion) {
        fadeIn(tween(80))
    } else {
        slideInHorizontally(tween(TaktMotion.DurationRouteEnterMs, easing = TaktMotion.EaseOutExpo)) { it / 6 } +
            fadeIn(tween(TaktMotion.DurationRouteEnterMs, easing = TaktMotion.EaseOutExpo))
    }
    val pushExit: ExitTransition = if (reducedMotion) {
        fadeOut(tween(60))
    } else {
        slideOutHorizontally(tween(TaktMotion.DurationRouteExitMs, easing = TaktMotion.EaseInFast)) { -it / 10 } +
            fadeOut(tween(TaktMotion.DurationRouteExitMs, easing = TaktMotion.EaseInFast))
    }
    val popEnter: EnterTransition = if (reducedMotion) {
        fadeIn(tween(80))
    } else {
        slideInHorizontally(tween(TaktMotion.DurationRouteEnterMs, easing = TaktMotion.EaseOutExpo)) { -it / 10 } +
            fadeIn(tween(TaktMotion.DurationRouteEnterMs, easing = TaktMotion.EaseOutExpo))
    }
    val popExit: ExitTransition = if (reducedMotion) {
        fadeOut(tween(60))
    } else {
        slideOutHorizontally(tween(TaktMotion.DurationRouteExitMs, easing = TaktMotion.EaseInFast)) { it / 6 } +
            fadeOut(tween(TaktMotion.DurationRouteExitMs, easing = TaktMotion.EaseInFast))
    }

    Row(
        modifier = Modifier
            .fillMaxSize()
            .background(TaktColors.Background)
            .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
    ) {
        if (showRail) {
            WhoopNavRail(
                currentRoute = currentRoute,
                onSelectTab = ::navigateTab
            )
        }

        Scaffold(
            modifier = Modifier.weight(1f),
            containerColor = TaktColors.Background,
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            snackbarHost = {
                SnackbarHost(snackbarHostState) { data ->
                    Snackbar(
                        snackbarData = data,
                        containerColor = TaktColors.SurfaceElevated,
                        contentColor = TaktColors.TextPrimary,
                        actionColor = TaktColors.PureWhite
                    )
                }
            },
            bottomBar = {
                AnimatedVisibility(
                    visible = showBottomBar,
                    enter = if (reducedMotion) fadeIn(tween(80)) else slideInVertically(tween(200, easing = TaktMotion.EaseOutExpo)) { it } + fadeIn(tween(180)),
                    exit = if (reducedMotion) fadeOut(tween(60)) else slideOutVertically(tween(130, easing = TaktMotion.EaseInFast)) { it } + fadeOut(tween(110))
                ) {
                    WhoopBottomNavBar(
                        currentRoute = currentRoute,
                        onSelectTab = ::navigateTab
                    )
                }
            }
        ) { innerPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                NavHost(
                    navController = navController,
                    startDestination = TaktTab.TODAY.route,
                    enterTransition = { tabEnter },
                    exitTransition = { tabExit },
                    popEnterTransition = { tabEnter },
                    popExitTransition = { tabExit }
                ) {
                    composable(TaktTab.TODAY.route) {
                        TodayScreen(
                            vm = vm,
                            onOpenRecovery = { navController.navigate(ROUTE_RECOVERY) { launchSingleTop = true } },
                            onOpenSleep = { navController.navigate(ROUTE_SLEEP) { launchSingleTop = true } },
                            onOpenWorkouts = { navigateTab(TaktTab.WORKOUTS) },
                            onOpenWorkoutDetail = { id -> navController.navigate("workout/$id") },
                            onOpenPressure = { navController.navigate(ROUTE_PRESSURE) { launchSingleTop = true } },
                            onOpenWeight = { navController.navigate(ROUTE_WEIGHT) { launchSingleTop = true } },
                            onOpenCalendar = { openRoute(ROUTE_CALENDAR) },
                            onOpenHabits = { openRoute(ROUTE_HABITS) },
                            onOpenDaySummary = { openRoute(ROUTE_DAY_SUMMARY) },
                            onOpenCoach = ::openCoach,
                            onOpenMetric = ::openMetric,
                            onOpenDevices = ::openDevices
                        )
                    }
                    composable(
                        route = ROUTE_RECOVERY,
                        enterTransition = { pushEnter },
                        exitTransition = { pushExit },
                        popEnterTransition = { popEnter },
                        popExitTransition = { popExit }
                    ) {
                        RecoveryScreen(
                            vm = vm,
                            onBack = { navController.popBackStack() },
                            onOpenSleep = {
                                navController.navigate(ROUTE_SLEEP) { launchSingleTop = true }
                            },
                            onOpenCoach = ::openCoach,
                            onOpenMetric = ::openMetric,
                            onOpenDevices = ::openDevices
                        )
                    }
                    composable(
                        route = ROUTE_SLEEP,
                        enterTransition = { pushEnter },
                        exitTransition = { pushExit },
                        popEnterTransition = { popEnter },
                        popExitTransition = { popExit }
                    ) {
                        SleepScreen(
                            vm = vm,
                            onBack = { navController.popBackStack() },
                            onOpenMetric = ::openMetric,
                            onOpenDevices = ::openDevices
                        )
                    }
                    composable(TaktTab.WORKOUTS.route) {
                        WorkoutsScreen(
                            vm = vm,
                            onOpenWorkoutDetail = { id -> navController.navigate("workout/$id") },
                            onOpenMetric = ::openMetric,
                            onOpenDevices = ::openDevices
                        )
                    }
                    composable(
                        route = "workout/{id}",
                        arguments = listOf(navArgument("id") { type = NavType.LongType }),
                        enterTransition = { pushEnter },
                        exitTransition = { pushExit },
                        popEnterTransition = { popEnter },
                        popExitTransition = { popExit }
                    ) { entry ->
                        val id = entry.arguments?.getLong("id") ?: return@composable
                        WorkoutDetailScreen(
                            workoutId = id,
                            vm = vm,
                            onOpenMetric = ::openMetric,
                            onBack = { navController.popBackStack() }
                        )
                    }
                    composable(
                        route = ROUTE_PRESSURE,
                        enterTransition = { pushEnter },
                        exitTransition = { pushExit },
                        popEnterTransition = { popEnter },
                        popExitTransition = { popExit }
                    ) {
                        BloodPressureScreen(
                            vm = vm,
                            onBack = { navController.popBackStack() },
                            onOpenMetric = ::openMetric,
                            onOpenDevices = { openDevices(SettingsSection.WEARABLES) }
                        )
                    }
                    composable(
                        route = ROUTE_METRIC_PATTERN,
                        arguments = listOf(
                            navArgument("kind") { type = NavType.StringType },
                            navArgument("date") {
                                type = NavType.StringType
                                nullable = true
                                defaultValue = null
                            }
                        ),
                        enterTransition = { pushEnter },
                        exitTransition = { pushExit },
                        popEnterTransition = { popEnter },
                        popExitTransition = { popExit }
                    ) { entry ->
                        MetricHistoryScreen(
                            vm = vm,
                            initialKind = MetricKind.parse(entry.arguments?.getString("kind")),
                            initialDateIso = entry.arguments?.getString("date"),
                            onBack = { navController.popBackStack() }
                        )
                    }
                    composable(
                        route = ROUTE_CALENDAR,
                        enterTransition = { pushEnter },
                        exitTransition = { pushExit },
                        popEnterTransition = { popEnter },
                        popExitTransition = { popExit }
                    ) {
                        DiaryCalendarScreen(vm = vm, onBack = { navController.popBackStack() })
                    }
                    composable(
                        route = ROUTE_HABITS,
                        enterTransition = { pushEnter },
                        exitTransition = { pushExit },
                        popEnterTransition = { popEnter },
                        popExitTransition = { popExit }
                    ) {
                        JournalSectionScreen(title = "Привычки", onBack = { navController.popBackStack() }) {
                            JournalHabitsPane(vm = vm, onOpenDevices = { openDevices() }, modifier = Modifier.weight(1f))
                        }
                    }
                    composable(
                        route = ROUTE_DAY_SUMMARY,
                        enterTransition = { pushEnter },
                        exitTransition = { pushExit },
                        popEnterTransition = { popEnter },
                        popExitTransition = { popExit }
                    ) {
                        JournalSectionScreen(title = "Итог дня", onBack = { navController.popBackStack() }) {
                            DaySummaryPane(vm = vm, onOpenDevices = { openDevices() }, modifier = Modifier.weight(1f))
                        }
                    }
                    composable(
                        route = ROUTE_COACH,
                        enterTransition = { pushEnter },
                        exitTransition = { pushExit },
                        popEnterTransition = { popEnter },
                        popExitTransition = { popExit }
                    ) {
                        JournalSectionScreen(title = "Коуч", onBack = { navController.popBackStack() }) {
                            CoachPane(vm = vm, onOpenDevices = { openDevices(SettingsSection.AI) }, modifier = Modifier.weight(1f))
                        }
                    }
                    composable(
                        route = ROUTE_WEIGHT,
                        enterTransition = { pushEnter },
                        exitTransition = { pushExit },
                        popEnterTransition = { popEnter },
                        popExitTransition = { popExit }
                    ) {
                        WeightScreen(
                            vm = vm,
                            onBack = { navController.popBackStack() },
                            onOpenMetric = ::openMetric,
                            onOpenDevices = { openDevices(SettingsSection.WEARABLES) }
                        )
                    }
                    composable(
                        route = ROUTE_DEVICES_PATTERN,
                        arguments = listOf(
                            navArgument("section") {
                                type = NavType.StringType
                                defaultValue = SettingsSection.WEARABLES.name
                            }
                        ),
                        enterTransition = { pushEnter },
                        exitTransition = { pushExit },
                        popEnterTransition = { popEnter },
                        popExitTransition = { popExit }
                    ) { entry ->
                        val rawSec = entry.arguments?.getString("section")
                        val initialSec = runCatching { SettingsSection.valueOf(rawSec ?: "") }
                            .getOrDefault(SettingsSection.WEARABLES)
                        DevicesScreen(
                            vm = vm,
                            initialSection = initialSec,
                            onBack = { navController.popBackStack() },
                            onOpenWatchControl = {
                                navController.navigate(ROUTE_WATCH_CONTROL) { launchSingleTop = true }
                            }
                        )
                    }
                    composable(
                        route = ROUTE_WATCH_CONTROL,
                        enterTransition = { pushEnter },
                        exitTransition = { pushExit },
                        popEnterTransition = { popEnter },
                        popExitTransition = { popExit }
                    ) {
                        WatchControlScreen(
                            vm = vm,
                            onBack = { navController.popBackStack() }
                        )
                    }
                }
            }
        }
    }
}

/**
 * Pure OLED #000000 WHOOP 5.0 Bottom Bar with native Android Role.Tab semantics,
 * real Material touch ripple, WCAG AA inactive contrast (6.2:1), and font-scale-safe min height.
 */
@Composable
private fun WhoopBottomNavBar(
    currentRoute: String?,
    onSelectTab: (TaktTab) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(TaktColors.Background)
            .navigationBarsPadding()
    ) {
        HorizontalDivider(thickness = 0.75.dp, color = TaktColors.NavHairline)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 64.dp)
                .selectableGroup()
                .padding(horizontal = 2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val reduced = LocalReducedMotion.current
            TaktTab.entries.forEach { tab ->
                val selected = currentRoute == tab.route
                val tint by animateColorAsState(
                    targetValue = if (selected) TaktColors.PureWhite else TaktColors.TextTertiary,
                    animationSpec = TaktMotion.colorSpec(TaktMotion.DurationFeedbackMs, reduced),
                    label = "tabTint"
                )
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 60.dp)
                        .selectable(
                            selected = selected,
                            role = Role.Tab,
                            onClick = { onSelectTab(tab) }
                        )
                        .padding(bottom = 8.dp, start = 0.dp, end = 0.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Top
                ) {
                    Box(
                        modifier = Modifier
                            .width(20.dp)
                            .height(2.dp)
                            .background(
                                color = if (selected) TaktColors.PureWhite else androidx.compose.ui.graphics.Color.Transparent,
                                shape = androidx.compose.foundation.shape.RoundedCornerShape(1.dp)
                            )
                    )
                    Spacer(Modifier.height(9.dp))
                    Icon(
                        imageVector = tab.icon,
                        contentDescription = null,
                        tint = tint,
                        modifier = Modifier.size(21.dp)
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = tab.labelRu,
                        style = MaterialTheme.typography.labelSmall.copy(letterSpacing = (-0.2).sp),
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        color = tint,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

/** Adaptive OLED NavigationRail for tablets & foldables (>= 600dp) */
@Composable
private fun WhoopNavRail(
    currentRoute: String?,
    onSelectTab: (TaktTab) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxHeight()
            .background(TaktColors.Background)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        Column(
            modifier = Modifier
                .width(84.dp)
                .fillMaxHeight()
                .selectableGroup()
                .padding(vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            val reduced = LocalReducedMotion.current
            TaktTab.entries.forEach { tab ->
                val selected = currentRoute == tab.route
                val tint by animateColorAsState(
                    targetValue = if (selected) TaktColors.PureWhite else TaktColors.TextTertiary,
                    animationSpec = TaktMotion.colorSpec(TaktMotion.DurationFeedbackMs, reduced),
                    label = "tabTint"
                )
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 60.dp)
                        .selectable(
                            selected = selected,
                            role = Role.Tab,
                            onClick = { onSelectTab(tab) }
                        )
                        .padding(vertical = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Icon(
                        imageVector = tab.icon,
                        contentDescription = null,
                        tint = tint,
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = tab.labelRu,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        color = tint,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
        VerticalDivider(thickness = 0.75.dp, color = TaktColors.NavHairline)
    }
}
