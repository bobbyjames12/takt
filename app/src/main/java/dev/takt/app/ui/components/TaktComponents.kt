package dev.takt.app.ui.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.takt.app.compute.FactorImpact
import dev.takt.app.compute.HealthMonitorEvaluator
import dev.takt.app.data.TaktRepository
import dev.takt.app.ui.theme.LocalReducedMotion
import dev.takt.app.ui.theme.TaktColors
import dev.takt.app.ui.theme.TaktFonts
import dev.takt.app.ui.theme.TaktMotion
import dev.takt.app.ui.theme.TaktNumericStyles
import dev.takt.app.ui.theme.taktPressScale
import java.util.Locale
import kotlin.math.abs

/**
 * Plain OLED screen ground. The decorative tint wash was removed for calm;
 * the signature stays so call sites don't change.
 */
@Suppress("UNUSED_PARAMETER")
@Composable
fun WhoopAtmosphericSurface(
    tintColor: Color,
    modifier: Modifier = Modifier,
    intensity: Float = 0f,
    content: @Composable BoxScope.() -> Unit
) {
    Box(
        modifier = modifier.background(TaktColors.Background),
        content = content
    )
}

/**
 * Instrumental borderless WHOOP tonal well (#101317, 12dp sharp athletic corners, zero outer stroke).
 * Interactive wells get smooth hardware-layer press scale without shifting neighbors.
 */
@Composable
fun TaktBlock(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    padding: Dp = 16.dp,
    containerColor: Color = TaktColors.Surface,
    content: @Composable ColumnScope.() -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    Surface(
        modifier = modifier
            .then(
                if (onClick != null) {
                    Modifier
                        .taktPressScale(interactionSource)
                        .clickable(
                            interactionSource = interactionSource,
                            indication = androidx.compose.material3.ripple(),
                            onClick = onClick
                        )
                } else Modifier
            ),
        shape = RoundedCornerShape(12.dp),
        color = containerColor
    ) {
        Column(modifier = Modifier.padding(padding), content = content)
    }
}

/**
 * 120Hz GPU-only animated horizontal progress bar (animates graphicsLayer scaleX, zero re-layout!).
 */
@Composable
fun AnimatedMetricBar(
    fraction: Float,
    color: Color,
    modifier: Modifier = Modifier,
    height: Dp = 5.dp,
    pivotX: Float = 0f,
    trackColor: Color = TaktColors.TrackBackground,
    shape: RoundedCornerShape = RoundedCornerShape(3.dp)
) {
    val reduced = LocalReducedMotion.current
    var entered by remember { mutableStateOf(reduced) }
    LaunchedEffect(Unit) { entered = true }
    val clamped = if (entered) fraction.coerceIn(0f, 1f) else 0f
    val animFrac by animateFloatAsState(
        targetValue = clamped,
        animationSpec = TaktMotion.valueSpec(TaktMotion.DurationGaugeSweepMs - 100, reduced),
        label = "metricBarScale"
    )
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(height)
            .clip(shape)
            .background(trackColor)
    ) {
        if (fraction > 0f && animFrac > 0.002f) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(height)
                    .graphicsLayer {
                        scaleX = animFrac
                        transformOrigin = TransformOrigin(pivotX, 0.5f)
                    }
                    .clip(shape)
                    .background(color)
            )
        }
    }
}

/** Internal hairline divider strictly inside grouped borderless wells */
@Composable
fun TaktRowDivider(inset: Dp = 16.dp) {
    HorizontalDivider(
        modifier = Modifier.padding(horizontal = inset),
        thickness = 0.75.dp,
        color = TaktColors.Hairline
    )
}

/** Shared status color for Health Monitor vitals across Today and Recovery screens */
fun vitalStatusColor(status: HealthMonitorEvaluator.VitalStatus): Color = when (status) {
    HealthMonitorEvaluator.VitalStatus.IN_RANGE -> TaktColors.RecoveryGreen
    HealthMonitorEvaluator.VitalStatus.ABOVE_RANGE,
    HealthMonitorEvaluator.VitalStatus.BELOW_RANGE -> TaktColors.RecoveryYellow
    HealthMonitorEvaluator.VitalStatus.NO_DATA -> TaktColors.TextTertiary
}

/**
 * Quiet dark OLED segmented tab track (#14181E track + #262F3B active thumb).
 * Reserves pure #FFFFFF strictly for primary actions / CTAs.
 */
@Composable
fun <T> WhoopSegmentedTrack(
    options: List<T>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    itemContent: @Composable (option: T, isSelected: Boolean) -> Unit
) {
    val reduced = LocalReducedMotion.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(Color(0xFF14181E))
            .selectableGroup()
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        options.forEach { option ->
            val isSelected = option == selected
            val thumbBg by animateColorAsState(
                targetValue = if (isSelected) Color(0xFF262F3B) else Color.Transparent,
                animationSpec = TaktMotion.colorSpec(TaktMotion.DurationFeedbackMs, reduced),
                label = "segThumbBg"
            )
            Box(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 44.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(thumbBg)
                    .selectable(
                        selected = isSelected,
                        role = Role.Tab,
                        onClick = { onSelect(option) }
                    )
                    .padding(horizontal = 4.dp, vertical = 4.dp),
                contentAlignment = Alignment.Center
            ) {
                itemContent(option, isSelected)
            }
        }
    }
}

/**
 * Two-line WHOOP date switcher pill — NEVER truncates to "СЕГОДНЯ ..." on 360dp phones.
 */
@Composable
fun WhoopDatePill(
    dateIso: String?,
    canPrev: Boolean,
    canNext: Boolean,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onToday: () -> Unit,
    prevDescription: String = "Предыдущий день",
    nextDescription: String = "Следующий день",
    animLabel: String = "datePill",
    modifier: Modifier = Modifier
) {
    val (topWord, dateShort) = TaktFormatters.splitDayHeader(dateIso)
    val reduced = LocalReducedMotion.current
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(99.dp),
        color = TaktColors.SurfacePill
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .clickable(enabled = canPrev, role = Role.Button, onClick = onPrev),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    Icons.Rounded.ChevronLeft,
                    contentDescription = prevDescription,
                    tint = if (canPrev) TaktColors.TextPrimary else TaktColors.TextTertiary,
                    modifier = Modifier.size(18.dp)
                )
            }
            AnimatedContent(
                targetState = topWord to dateShort,
                transitionSpec = {
                    val dur = if (reduced) 60 else TaktMotion.DurationFeedbackMs
                    fadeIn(tween(dur)) togetherWith fadeOut(tween(dur))
                },
                modifier = Modifier
                    .widthIn(min = 66.dp)
                    .clickable(enabled = canNext, onClick = onToday)
                    .padding(horizontal = 2.dp, vertical = 4.dp),
                label = animLabel
            ) { (kicker, dayText) ->
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = kicker,
                        fontFamily = TaktFonts.GolosUi,
                        fontSize = 11.sp,
                        lineHeight = 13.sp,
                        fontWeight = FontWeight.Medium,
                        letterSpacing = 0.7.sp,
                        color = TaktColors.TextSecondary,
                        maxLines = 1,
                        softWrap = false
                    )
                    Text(
                        text = dayText,
                        fontFamily = TaktFonts.OswaldDisplay,
                        fontSize = 14.sp,
                        lineHeight = 16.sp,
                        fontWeight = FontWeight.Medium,
                        letterSpacing = 0.5.sp,
                        color = TaktColors.PureWhite,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .clickable(enabled = canNext, role = Role.Button, onClick = onNext),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    Icons.Rounded.ChevronRight,
                    contentDescription = nextDescription,
                    tint = if (canNext) TaktColors.TextPrimary else TaktColors.TextTertiary,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}

/** Tracked uppercase WHOOP section header with high-contrast metadata */
@Composable
fun WhoopSectionHeader(
    title: String,
    trailing: String? = null,
    trailingColor: Color = TaktColors.TextSecondary,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title.uppercase(),
            style = MaterialTheme.typography.labelMedium,
            color = TaktColors.TextSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        if (trailing != null) {
            Spacer(Modifier.width(12.dp))
            Text(
                text = trailing,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Medium,
                color = trailingColor,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/** Honest, WCAG-accessible banner distinguishing Demo preview mode vs Empty disconnected state */
@Composable
fun DemoModeNoticeBar(
    isDemo: Boolean = true,
    onConnectDevices: () -> Unit,
    modifier: Modifier = Modifier
) {
    val label = if (isDemo) "Демо-данные" else "Датчики не подключены"
    val a11y = "$label. Открыть датчики"
    Surface(
        onClick = onConnectDevices,
        modifier = modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) { contentDescription = a11y },
        shape = RoundedCornerShape(10.dp),
        color = TaktColors.SurfaceElevated
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall,
                color = TaktColors.TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Spacer(Modifier.width(8.dp))
            Icon(
                imageVector = Icons.Rounded.ChevronRight,
                contentDescription = null,
                tint = TaktColors.TextSecondary,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}

/** Settings entry: a plain gear icon button (48dp target). */
@Suppress("UNUSED_PARAMETER")
@Composable
fun WhoopAvatarButton(
    initials: String = "",
    onClick: () -> Unit
) {
    androidx.compose.material3.IconButton(onClick = onClick) {
        Icon(
            imageVector = Icons.Rounded.Settings,
            contentDescription = "Настройки",
            tint = TaktColors.TextSecondary,
            modifier = Modifier.size(22.dp)
        )
    }
}

/**
 * Honest top-right wearable status cluster (zero fake batteries when disconnected,
 * explicit W / R labels so users don't memorize dot colors, full TalkBack label).
 */
@Composable
fun WhoopWearableBatteryCluster(
    whoopBatteryPct: Int?,
    whoopActive: Boolean,
    redmiBatteryPct: Int?,
    redmiActive: Boolean,
    redmiNeedsKey: Boolean = false,
    onClick: () -> Unit
) {
    val a11ySummary = buildString {
        append("WHOOP ")
        append(if (whoopActive) "подключён ${whoopBatteryPct?.let { "$it%" } ?: ""}" else "не подключён")
        append(", Redmi Watch ")
        append(
            when {
                redmiActive -> "подключены ${redmiBatteryPct?.let { "$it%" } ?: ""}"
                redmiNeedsKey -> "нужен ключ авторизации"
                else -> "не подключены"
            }
        )
    }

    Row(
        modifier = Modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(10.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .semantics(mergeDescendants = true) { contentDescription = a11ySummary }
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        DeviceChipIndicator("W", whoopBatteryPct, whoopActive, false, TaktColors.RecoveryGreen)
        DeviceChipIndicator("R", redmiBatteryPct, redmiActive, redmiNeedsKey, TaktColors.StrainBlue)
    }
}

@Composable
private fun DeviceChipIndicator(
    code: String,
    pct: Int?,
    active: Boolean,
    needsKey: Boolean,
    activeColor: Color
) {
    val dotColor = when {
        active -> activeColor
        needsKey -> TaktColors.RecoveryYellow
        else -> TaktColors.TextTertiary
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(dotColor)
        )
        Text(
            text = if (active && pct != null) "$code $pct%" else code,
            style = MaterialTheme.typography.labelSmall,
            color = if (active || needsKey) TaktColors.TextPrimary else TaktColors.TextTertiary,
            maxLines = 1,
            softWrap = false
        )
    }
}

/**
 * Floating WHOOP 5.0 Precision Dial (Sleep / Recovery / Strain).
 * Scales cleanly at large font sizes without clipping into the arc stroke,
 * with full merged TalkBack accessibility.
 */
@Composable
fun WhoopCircularGauge(
    valueText: String,
    label: String,
    progress0To1: Float,
    arcColor: Color,
    modifier: Modifier = Modifier,
    size: Dp = 96.dp,
    strokeWidth: Dp = 4.5.dp,
    valueFontSize: TextUnit = 24.sp,
    valueSuffix: String? = null,
    subLabel: String? = null,
    subLabelColor: Color = TaktColors.TextSecondary,
    showInnerHairline: Boolean = false,
    onClick: (() -> Unit)? = null
) {
    val reduced = LocalReducedMotion.current
    var entered by remember { mutableStateOf(reduced) }
    LaunchedEffect(Unit) { entered = true }

    val animatedProgress by animateFloatAsState(
        targetValue = if (entered) progress0To1.coerceIn(0f, 1f) else 0f,
        animationSpec = TaktMotion.valueSpec(TaktMotion.DurationGaugeSweepMs, reduced),
        label = "gaugeSweep"
    )
    val animatedArcColor by animateColorAsState(
        targetValue = arcColor,
        animationSpec = TaktMotion.colorSpec(TaktMotion.DurationAtmosphereMs, reduced),
        label = "gaugeColor"
    )
    val interactionSource = remember { MutableInteractionSource() }

    val a11yText = buildString {
        append("$label: $valueText")
        if (valueSuffix != null) append(valueSuffix)
        if (subLabel != null) append(", $subLabel")
    }

    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .then(
                if (onClick != null) {
                    Modifier
                        .taktPressScale(interactionSource)
                        .clickable(
                            interactionSource = interactionSource,
                            indication = androidx.compose.material3.ripple(),
                            role = Role.Button,
                            onClick = onClick
                        )
                } else Modifier
            )
            .semantics(mergeDescendants = true) { contentDescription = a11yText }
            .padding(horizontal = 2.dp, vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            modifier = Modifier.size(size),
            contentAlignment = Alignment.Center
        ) {
            Canvas(modifier = Modifier.size(size)) {
                val strokePx = strokeWidth.toPx()
                val inset = strokePx / 2f + 1.dp.toPx()
                val arcSize = Size(this.size.width - inset * 2f, this.size.height - inset * 2f)
                val topLeft = Offset(inset, inset)
                val startAngle = 128f
                val maxSweep = 284f

                drawArc(
                    color = TaktColors.TrackBackground,
                    startAngle = startAngle,
                    sweepAngle = maxSweep,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(width = strokePx, cap = StrokeCap.Round)
                )
                if (animatedProgress > 0.005f) {
                    val sweep = (maxSweep * animatedProgress.coerceIn(0.02f, 1f))
                    drawArc(
                        color = animatedArcColor,
                        startAngle = startAngle,
                        sweepAngle = sweep,
                        useCenter = false,
                        topLeft = topLeft,
                        size = arcSize,
                        style = Stroke(width = strokePx, cap = StrokeCap.Round)
                    )
                }
                if (showInnerHairline) {
                    val innerRadius = (arcSize.width / 2f) - 7.dp.toPx()
                    if (innerRadius > 0f) {
                        drawCircle(
                            color = animatedArcColor.copy(alpha = 0.16f),
                            radius = innerRadius,
                            center = center,
                            style = Stroke(width = 1.dp.toPx())
                        )
                    }
                }
            }
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density.density, fontScale = density.fontScale.coerceAtMost(1.15f))
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.padding(horizontal = strokeWidth + 6.dp)
                ) {
                    Text(
                        text = buildAnnotatedString {
                            append(valueText)
                            if (valueSuffix != null) {
                                withStyle(
                                    SpanStyle(
                                        fontSize = (valueFontSize.value * 0.50f).sp,
                                        color = TaktColors.TextSecondary,
                                        fontWeight = FontWeight.Normal
                                    )
                                ) {
                                    append(valueSuffix)
                                }
                            }
                        },
                        fontFamily = TaktFonts.OswaldDisplay,
                        fontWeight = FontWeight.Medium,
                        fontSize = valueFontSize,
                        lineHeight = valueFontSize,
                        color = TaktColors.PureWhite,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Clip
                    )
                    if (subLabel != null) {
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = subLabel,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = if (showInnerHairline) FontWeight.SemiBold else FontWeight.Normal,
                            color = subLabelColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = label.uppercase(),
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = TaktColors.TextSecondary,
            letterSpacing = 0.9.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/**
 * Authentic WHOOP Activity / Day Row — ZERO banned side stripes!
 * Uses a restrained leading vector icon slot, clear two-line hierarchy,
 * and right-aligned Oswald metric or crisp vector chevron.
 */
@Composable
fun WhoopDayRow(
    icon: ImageVector,
    iconTint: Color,
    title: String,
    subtitle: String? = null,
    trailingValue: String? = null,
    trailingColor: Color = TaktColors.PureWhite,
    trailingCompactLabel: String? = null,
    showChevron: Boolean = false,
    onClick: (() -> Unit)? = null
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(TaktColors.SurfaceElevated),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = iconTint,
                    modifier = Modifier.size(19.dp)
                )
            }
            Column {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = TaktColors.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (!subtitle.isNullOrBlank()) {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = TaktColors.TextSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
        Spacer(Modifier.width(12.dp))
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            if (trailingValue != null) {
                Text(
                    text = trailingValue,
                    style = TaktNumericStyles.RowMetric,
                    color = trailingColor,
                    maxLines = 1
                )
            } else if (trailingCompactLabel != null) {
                Text(
                    text = trailingCompactLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = trailingColor,
                    maxLines = 1
                )
            }
            if (showChevron) {
                Icon(
                    imageVector = Icons.Rounded.ChevronRight,
                    contentDescription = null,
                    tint = TaktColors.TextTertiary,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}

/** WHOOP Stress Monitor zone colors: 0–1 blue (low), 1–2 neutral silver-ice (medium), 2–3 orange (high). */
fun stressZoneColor(stress: Float): Color = when {
    stress >= 2.0f -> TaktColors.StrainOrange
    stress >= 1.0f -> Color(0xFFB8C8D8)
    else -> TaktColors.StrainBlue
}

/**
 * Honest WHOOP Stress Monitor (0.0 – 3.0):
 * Plots ONLY real telemetry points from Room (DailySummaryEntity.stressSeriesCsv).
 * Null slots (workouts, active locomotion, off-wrist) cleanly break the curve so clock timestamps
 * stay exact without fabricating fake stress during exercise.
 */
@Composable
fun WhoopStressMonitorCanvas(
    points: List<Float?>,
    currentStress: Double?,
    modifier: Modifier = Modifier,
    startEpochSec: Long = 0L,
    bucketMinutes: Int = 15
) {
    val nonNull = remember(points) { points.filterNotNull() }
    if (nonNull.size < 2) {
        Box(
            modifier = modifier
                .fillMaxWidth()
                .heightIn(min = 42.dp)
                .semantics(mergeDescendants = true) {
                    contentDescription = "График стресса за день: накопление данных"
                },
            contentAlignment = Alignment.CenterStart
        ) {
            Text(
                text = "Нет данных",
                style = MaterialTheme.typography.bodySmall,
                color = TaktColors.TextSecondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
        return
    }

    val latest = nonNull.last().coerceIn(0f, 3f)
    val a11ySummary = "График стресса за день: минимум ${String.format(Locale.US, "%.1f", nonNull.min())}, " +
        "максимум ${String.format(Locale.US, "%.1f", nonNull.max())}, сейчас ${String.format(Locale.US, "%.1f", latest)} из 3.0"
    val textMeasurer = rememberTextMeasurer()
    val axisStyle = remember {
        TextStyle(
            fontFamily = TaktFonts.GolosUi,
            fontSize = 11.sp,
            color = TaktColors.TextTertiary,
            fontFeatureSettings = "tnum"
        )
    }
    val label1 = remember { textMeasurer.measure("1.0", style = axisStyle) }
    val label2 = remember { textMeasurer.measure("2.0", style = axisStyle) }
    val dash = remember { PathEffect.dashPathEffect(floatArrayOf(4f, 6f), 0f) }

    val timeFmt = remember { java.time.format.DateTimeFormatter.ofPattern("HH:mm") }
    ScrubChartFrame(
        count = points.size,
        layout = ScrubLayout.POINTS,
        endPad = 28.dp,
        label = { i ->
            val v = points[i]?.let { String.format(Locale.US, "%.1f", it) } ?: "—"
            if (startEpochSec > 0L) {
                val t = java.time.Instant.ofEpochSecond(startEpochSec + i * bucketMinutes * 60L)
                    .atZone(java.time.ZoneId.systemDefault()).format(timeFmt)
                "$t · $v"
            } else v
        },
        color = { i -> points[i]?.let { stressZoneColor(it) } ?: TaktColors.SurfaceElevated },
        modifier = modifier
            .fillMaxWidth()
            .height(96.dp)
            .semantics { contentDescription = a11ySummary }
    ) { selected ->
    Canvas(modifier = Modifier.fillMaxSize()) {
        val rightAxisW = 28.dp.toPx()
        val padY = 6.dp.toPx()
        val plotW = (size.width - rightAxisW).coerceAtLeast(1f)
        val topY = 26.dp.toPx()
        val h = (size.height - topY - padY).coerceAtLeast(1f)
        fun yFor(v: Float): Float = topY + h * (1f - (v / 3.0f).coerceIn(0f, 1f))

        val stepX = plotW / (points.size - 1).coerceAtLeast(1)
        val coords: List<Offset?> = points.mapIndexed { idx, v -> v?.let { Offset(idx * stepX, yFor(it)) } }

        val fillBrush = Brush.verticalGradient(
            colorStops = arrayOf(
                0.00f to TaktColors.StrainOrange.copy(alpha = 0.24f),
                0.33f to TaktColors.StrainOrange.copy(alpha = 0.14f),
                0.55f to Color(0xFFB8C8D8).copy(alpha = 0.08f),
                0.78f to TaktColors.StrainBlue.copy(alpha = 0.12f),
                1.00f to Color.Transparent
            ),
            startY = topY,
            endY = size.height
        )
        val lineBrush = Brush.verticalGradient(
            colorStops = arrayOf(
                0.00f to Color(0xFFFF7A1A),
                0.28f to TaktColors.StrainOrange,
                0.38f to Color(0xFFD6C9B8),
                0.52f to Color(0xFFB8C8D8),
                0.66f to Color(0xFF53ADEB),
                0.76f to TaktColors.StrainBlue,
                1.00f to TaktColors.StrainBlue
            ),
            startY = topY,
            endY = topY + h
        )
        val lineStroke = Stroke(
            width = 2.2.dp.toPx(),
            cap = StrokeCap.Round,
            join = StrokeJoin.Round
        )
        val y1 = yFor(1.0f)
        val y2 = yFor(2.0f)
        val axisX = plotW + 6.dp.toPx()

        drawLine(TaktColors.ChartGrid, Offset(0f, y1), Offset(plotW, y1), 1.dp.toPx(), pathEffect = dash)
        drawLine(TaktColors.ChartGrid, Offset(0f, y2), Offset(plotW, y2), 1.dp.toPx(), pathEffect = dash)
        drawText(label1, topLeft = Offset(axisX, (y1 - label1.size.height / 2f).coerceIn(0f, size.height - label1.size.height)))
        drawText(label2, topLeft = Offset(axisX, (y2 - label2.size.height / 2f).coerceIn(0f, size.height - label2.size.height)))

        // Draw each contiguous non-null segment separately so workout / locomotion gaps remain honest breaks.
        var segStart = 0
        while (segStart < coords.size) {
            while (segStart < coords.size && coords[segStart] == null) segStart++
            if (segStart >= coords.size) break
            var segEnd = segStart
            while (segEnd + 1 < coords.size && coords[segEnd + 1] != null) segEnd++
            if (segEnd == segStart) {
                val p = coords[segStart]!!
                drawCircle(stressZoneColor(points[segStart]!!), radius = 2.6.dp.toPx(), center = p)
            } else {
                val linePath = Path().apply {
                    val first = coords[segStart]!!
                    moveTo(first.x, first.y)
                    for (i in segStart + 1..segEnd) {
                        val pt = coords[i]!!
                        lineTo(pt.x, pt.y)
                    }
                }
                val fillPath = Path().apply {
                    addPath(linePath)
                    lineTo(coords[segEnd]!!.x, size.height)
                    lineTo(coords[segStart]!!.x, size.height)
                    close()
                }
                drawPath(fillPath, brush = fillBrush)
                drawPath(linePath, brush = lineBrush, style = lineStroke)
            }
            segStart = segEnd + 1
        }

        val activeIdx = selected?.coerceIn(0, coords.lastIndex)
        if (activeIdx != null) {
            val pt = coords[activeIdx]
            val v = points[activeIdx]
            if (pt != null && v != null) {
                val c = stressZoneColor(v)
                drawCircle(c.copy(alpha = 0.28f), radius = 8.dp.toPx(), center = pt)
                drawCircle(c, radius = 4.6.dp.toPx(), center = pt)
                drawCircle(TaktColors.PureWhite, radius = 2.2.dp.toPx(), center = pt)
            }
        } else {
            val lastIdx = coords.indexOfLast { it != null }
            if (lastIdx >= 0) {
                val lastPt = coords[lastIdx]!!
                drawCircle(stressZoneColor(latest), radius = 4.2.dp.toPx(), center = lastPt)
                drawCircle(TaktColors.PureWhite, radius = 2.0.dp.toPx(), center = lastPt)
            }
        }
    }
    }
}

/** WHOOP 4-stage Sleep Architecture Hypnogram with cached grid effect & TalkBack description */
@Composable
fun SleepHypnogramCanvas(
    blocks: List<TaktRepository.HypnoBlock>,
    modifier: Modifier = Modifier,
    startEpochSec: Long = 0L
) {
    if (blocks.isEmpty()) {
        Box(
            modifier = modifier
                .fillMaxWidth()
                .height(64.dp),
            contentAlignment = Alignment.CenterStart
        ) {
            Text(
                text = "Нет данных",
                style = MaterialTheme.typography.bodySmall,
                color = TaktColors.TextSecondary
            )
        }
        return
    }
    val totalMin = remember(blocks) { blocks.sumOf { it.m }.coerceAtLeast(1) }
    val dash = remember { PathEffect.dashPathEffect(floatArrayOf(3f, 5f), 0f) }

    val minuteStage = remember(blocks) {
        val arr = IntArray(totalMin + 1)
        var t = 0
        blocks.forEach { b -> repeat(b.m) { if (t <= totalMin) arr[t++] = b.s } }
        if (totalMin > 0) arr[totalMin] = arr[totalMin - 1]
        arr
    }
    val timeFmt = remember { java.time.format.DateTimeFormatter.ofPattern("HH:mm") }
    Column(modifier = modifier.fillMaxWidth()) {
        ScrubChartFrame(
            count = totalMin + 1,
            layout = ScrubLayout.POINTS,
            startPad = 8.dp,
            endPad = 8.dp,
            label = { i ->
                val stage = when (minuteStage[i]) {
                    0 -> "Бодрствование"
                    1 -> "Лёгкий"
                    3 -> "REM"
                    else -> "Глубокий"
                }
                val t = if (startEpochSec > 0L) {
                    java.time.Instant.ofEpochSecond(startEpochSec + i * 60L)
                        .atZone(java.time.ZoneId.systemDefault()).format(timeFmt)
                } else TaktFormatters.durationHm(i)
                "$t · $stage"
            },
            color = { i ->
                when (minuteStage[i]) {
                    0 -> TaktColors.SleepAwake
                    1 -> TaktColors.SleepLight
                    3 -> TaktColors.SleepRem
                    else -> TaktColors.SleepDeep
                }
            },
            modifier = Modifier
                .fillMaxWidth()
                .height(114.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(TaktColors.Background)
                .semantics {
                    contentDescription = "Гипнограмма сна из ${blocks.size} интервалов общей длительностью ${TaktFormatters.durationHm(totalMin)}"
                }
        ) { _ ->
        Canvas(modifier = Modifier.fillMaxSize()) {
            val padX = 8.dp.toPx()
            val topY = 28.dp.toPx()
            val padBot = 8.dp.toPx()
            val usableW = size.width - padX * 2
            val usableH = (size.height - topY - padBot).coerceAtLeast(1f)
            val rowH = usableH / 4f
            val barH = rowH * 0.56f

            for (r in 1..3) {
                val y = topY + r * rowH
                drawLine(TaktColors.ChartGrid, Offset(padX, y), Offset(size.width - padX, y), 1f, pathEffect = dash)
            }

            var cursorX = padX
            for (b in blocks) {
                val w = (b.m.toFloat() / totalMin.toFloat()) * usableW
                val lane = when (b.s) {
                    0 -> 0
                    1 -> 1
                    3 -> 2
                    else -> 3
                }
                val color = when (b.s) {
                    0 -> TaktColors.SleepAwake
                    1 -> TaktColors.SleepLight
                    3 -> TaktColors.SleepRem
                    else -> TaktColors.SleepDeep
                }
                val top = topY + lane * rowH + (rowH - barH) / 2f
                drawRoundRect(
                    color = color,
                    topLeft = Offset(cursorX, top),
                    size = Size(w.coerceAtLeast(2f), barH),
                    cornerRadius = CornerRadius(3f, 3f)
                )
                cursorX += w
            }
        }
        }
        Spacer(Modifier.height(6.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text("0ч", style = MaterialTheme.typography.labelSmall, color = TaktColors.TextTertiary)
            Text(TaktFormatters.durationHm(totalMin / 4), style = MaterialTheme.typography.labelSmall, color = TaktColors.TextTertiary)
            Text(TaktFormatters.durationHm(totalMin / 2), style = MaterialTheme.typography.labelSmall, color = TaktColors.TextTertiary)
            Text(TaktFormatters.durationHm((totalMin * 3) / 4), style = MaterialTheme.typography.labelSmall, color = TaktColors.TextTertiary)
            Text(TaktFormatters.durationHm(totalMin), style = MaterialTheme.typography.labelSmall, color = TaktColors.TextSecondary)
        }
    }
}

/** WHOOP-style Pure OLED Dark GPS Route Map colored per HR zone */
@Composable
fun GpsRouteCanvas(
    points: List<TaktRepository.GpsPointDto>,
    maxHrBpm: Int = 192,
    modifier: Modifier = Modifier
) {
    if (points.size < 2) return
    val bounds = remember(points) {
        val minLat = points.minOf { it.lat }
        val maxLat = points.maxOf { it.lat }
        val minLon = points.minOf { it.lon }
        val maxLon = points.maxOf { it.lon }
        floatArrayOf(
            minLat.toFloat(),
            maxLat.toFloat(),
            minLon.toFloat(),
            (maxLat - minLat).coerceAtLeast(1e-5).toFloat(),
            (maxLon - minLon).coerceAtLeast(1e-5).toFloat()
        )
    }
    val dash = remember { PathEffect.dashPathEffect(floatArrayOf(3f, 6f), 0f) }

    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(180.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(TaktColors.Background)
            .semantics {
                contentDescription = "GPS-маршрут тренировки из ${points.size} точек с раскраской по пульсовым зонам"
            }
    ) {
        val maxLat = bounds[1]
        val minLon = bounds[2]
        val latSpan = bounds[3]
        val lonSpan = bounds[4]

        val pad = 22.dp.toPx()
        val w = size.width - pad * 2
        val h = size.height - pad * 2
        val scale = minOf(w / lonSpan, h / latSpan)
        val offsetX = pad + (w - lonSpan * scale) / 2f
        val offsetY = pad + (h - latSpan * scale) / 2f

        for (i in 1..3) {
            val gx = size.width * i / 4f
            val gy = size.height * i / 4f
            drawLine(TaktColors.ChartGrid, Offset(gx, 0f), Offset(gx, size.height), 1f, pathEffect = dash)
            drawLine(TaktColors.ChartGrid, Offset(0f, gy), Offset(size.width, gy), 1f, pathEffect = dash)
        }

        fun toOffset(p: TaktRepository.GpsPointDto): Offset {
            val x = offsetX + ((p.lon.toFloat() - minLon) * scale)
            val y = offsetY + ((maxLat - p.lat.toFloat()) * scale)
            return Offset(x, y)
        }

        val strokePx = 3.dp.toPx()
        for (i in 0 until points.lastIndex) {
            val a = toOffset(points[i])
            val b = toOffset(points[i + 1])
            val hr = points[i].hr ?: 145
            drawLine(
                color = HrZonesMeta.colorForHr(hr, maxHrBpm),
                start = a,
                end = b,
                strokeWidth = strokePx,
                cap = StrokeCap.Round
            )
        }

        val startPt = toOffset(points.first())
        val endPt = toOffset(points.last())
        drawCircle(TaktColors.RecoveryGreen, radius = 5.dp.toPx(), center = startPt)
        drawCircle(TaktColors.Background, radius = 2.dp.toPx(), center = startPt)
        drawCircle(TaktColors.PureWhite, radius = 4.5.dp.toPx(), center = endPt)
    }
}

/** Authentic WHOOP 5-Zone HR helper with dynamic BPM bounds from user's maxHrBpm */
object HrZonesMeta {
    @Immutable
    data class ZoneSpec(
        val index: Int,
        val shortTitleRu: String,
        val pctLabel: String,
        val minBpm: Int,
        val maxBpm: Int,
        val color: Color
    )

    fun specs(maxHrBpm: Int = 192): List<ZoneSpec> {
        val m = maxHrBpm.coerceIn(150, 220)
        val z1Lo = (m * 0.50).toInt()
        val z2Lo = (m * 0.60).toInt()
        val z3Lo = (m * 0.70).toInt()
        val z4Lo = (m * 0.80).toInt()
        val z5Lo = (m * 0.90).toInt()
        return listOf(
            ZoneSpec(0, "Зона 1 · Разминка", "50–60%", z1Lo, z2Lo - 1, TaktColors.Zone1Neutral),
            ZoneSpec(1, "Зона 2 · База", "60–70%", z2Lo, z3Lo - 1, TaktColors.StrainBlue),
            ZoneSpec(2, "Зона 3 · Аэробная", "70–80%", z3Lo, z4Lo - 1, TaktColors.RecoveryGreen),
            ZoneSpec(3, "Зона 4 · Порог", "80–90%", z4Lo, z5Lo - 1, TaktColors.StrainOrange),
            ZoneSpec(4, "Зона 5 · Макс", "90–100%", z5Lo, m, TaktColors.AlertRed)
        )
    }

    fun colorForHr(hr: Int, maxHrBpm: Int = 192): Color {
        val pct = hr.toFloat() / maxHrBpm.coerceIn(150, 220).toFloat()
        return when {
            pct >= 0.90f -> TaktColors.AlertRed
            pct >= 0.80f -> TaktColors.StrainOrange
            pct >= 0.70f -> TaktColors.RecoveryGreen
            pct >= 0.60f -> TaktColors.StrainBlue
            else -> TaktColors.Zone1Neutral
        }
    }

    fun parseCsv(csv: String): IntArray {
        val parts = csv.split(",").mapNotNull { it.toIntOrNull() }
        return IntArray(5) { idx -> parts.getOrElse(idx) { 0 }.coerceAtLeast(0) }
    }

    fun parseFloatSeriesCsv(csv: String): List<Float> {
        if (csv.isBlank()) return emptyList()
        return csv.split(",").mapNotNull { it.trim().toFloatOrNull() }
    }

    /** Preserves empty gap slots ("") as null so clock-aligned 15-min curves keep exact timestamps across workouts. */
    fun parseNullableFloatSeriesCsv(csv: String): List<Float?> {
        if (csv.isBlank()) return emptyList()
        return csv.split(",").map { it.trim().toFloatOrNull() }
    }

    /** Largest-remainder rounding so displayed zone percentages ALWAYS sum cleanly to 100% */
    fun percentagesSumTo100(zonesSec: IntArray): IntArray {
        val total = zonesSec.sum()
        if (total <= 0) return IntArray(5)
        val exact = DoubleArray(5) { i -> (zonesSec.getOrElse(i) { 0 } * 100.0) / total.toDouble() }
        val floors = IntArray(5) { i -> exact[i].toInt() }
        var remainder = 100 - floors.sum()
        val order = (0..4).sortedByDescending { i -> exact[i] - floors[i] }
        for (idx in order) {
            if (remainder <= 0) break
            if (zonesSec.getOrElse(idx) { 0 } > 0) {
                floors[idx] += 1
                remainder -= 1
            }
        }
        return floors
    }
}

/** Razor-slim 5dp WHOOP 5-zone segmented bar with 100%-consistent zone percentages */
@Composable
fun HrZonesStackedStrip(
    hrZonesSec: IntArray,
    maxHrBpm: Int = 192,
    modifier: Modifier = Modifier
) {
    val total = hrZonesSec.sum()
    if (total <= 0) return
    val specs = remember(maxHrBpm) { HrZonesMeta.specs(maxHrBpm) }
    val pcts = remember(hrZonesSec.contentHashCode()) { HrZonesMeta.percentagesSumTo100(hrZonesSec) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) {
                contentDescription = "Пульсовые зоны: " + (0..4).joinToString(", ") { i -> "Зона ${i + 1} ${pcts[i]}%" }
            }
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(5.dp)
                .clip(RoundedCornerShape(3.dp))
                .background(TaktColors.TrackBackground),
            horizontalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            for (i in 0..4) {
                val sec = hrZonesSec.getOrElse(i) { 0 }
                if (sec > 0) {
                    Box(
                        modifier = Modifier
                            .weight(sec.toFloat() / total.toFloat())
                            .height(5.dp)
                            .background(specs[i].color)
                    )
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            for (i in 0..4) {
                val pct = pcts[i]
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(5.dp)
                            .clip(CircleShape)
                            .background(if (pct > 0) specs[i].color else TaktColors.TrackBackground)
                    )
                    Text(
                        text = "Z${i + 1} $pct%",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (pct > 0) TaktColors.TextSecondary else TaktColors.TextTertiary
                    )
                }
            }
        }
    }
}

/**
 * Refined WHOOP Heart Rate Timeline (cached measurements + WCAG AA 11sp right BPM axis):
 *  - Left 86%: subtle 6% tinted Z5..Z2 bands + dotted gridlines + crisp 2.2dp multi-zone curve
 *  - Right 14%: dedicated non-overlapping BPM axis ticks (dynamic from user maxHrBpm)
 */
@Composable
fun HrZoneTimelineCanvas(
    hrSeries: List<Int>,
    maxHrBpm: Int = 192,
    durationSec: Int = 0,
    modifier: Modifier = Modifier
) {
    if (hrSeries.size < 2) return
    val m = maxHrBpm.coerceIn(150, 220)
    val loBpm = m * 0.48f
    val hiBpm = m * 1.02f
    val textMeasurer = rememberTextMeasurer()
    val axisTextStyle = remember {
        TextStyle(
            fontFamily = TaktFonts.GolosUi,
            fontSize = 11.sp,
            color = TaktColors.TextTertiary,
            fontFeatureSettings = "tnum"
        )
    }
    val tickSpecs = remember(m) {
        listOf(0.90f, 0.80f, 0.70f, 0.60f).map { f ->
            val bpm = (m * f).toInt()
            bpm to textMeasurer.measure(bpm.toString(), style = axisTextStyle)
        }
    }
    val dash = remember { PathEffect.dashPathEffect(floatArrayOf(4f, 5f), 0f) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) {
                contentDescription = "График пульса за тренировку: минимум ${hrSeries.min()}, максимум ${hrSeries.max()} ударов в минуту"
            }
    ) {
        ScrubChartFrame(
            count = hrSeries.size,
            layout = ScrubLayout.POINTS,
            startPad = 2.dp,
            endPad = 40.dp,
            label = { i ->
                val bpm = "${hrSeries[i]} уд/мин"
                if (durationSec > 0) {
                    "${TaktFormatters.durationMs((i.toLong() * durationSec / (hrSeries.size - 1).coerceAtLeast(1)).toInt())} · $bpm"
                } else bpm
            },
            color = { i -> HrZonesMeta.colorForHr(hrSeries[i], m) },
            modifier = Modifier
                .fillMaxWidth()
                .height(148.dp)
        ) { selected ->
        Canvas(modifier = Modifier.fillMaxSize()) {
            val rightAxisW = 36.dp.toPx()
            val plotW = (size.width - rightAxisW).coerceAtLeast(1f)
            val topY = 26.dp.toPx()
            val padBot = 8.dp.toPx()
            val plotH = (size.height - topY - padBot).coerceAtLeast(1f)

            fun yForBpm(bpm: Float): Float {
                val norm = ((bpm - loBpm) / (hiBpm - loBpm)).coerceIn(0f, 1f)
                return topY + plotH * (1f - norm)
            }

            val bands = listOf(
                Triple(0.90f, 1.02f, TaktColors.AlertRed),
                Triple(0.80f, 0.90f, TaktColors.StrainOrange),
                Triple(0.70f, 0.80f, TaktColors.RecoveryGreen),
                Triple(0.60f, 0.70f, TaktColors.StrainBlue)
            )
            for ((lo, hi, col) in bands) {
                val yTop = yForBpm(m * hi)
                val yBot = yForBpm(m * lo)
                drawRect(
                    color = col.copy(alpha = 0.06f),
                    topLeft = Offset(0f, yTop),
                    size = Size(plotW, (yBot - yTop).coerceAtLeast(1f))
                )
            }

            for ((bpm, measured) in tickSpecs) {
                val y = yForBpm(bpm.toFloat())
                drawLine(
                    color = TaktColors.ChartGrid,
                    start = Offset(0f, y),
                    end = Offset(plotW, y),
                    strokeWidth = 1.dp.toPx(),
                    pathEffect = dash
                )
                drawText(
                    textLayoutResult = measured,
                    topLeft = Offset(
                        x = size.width - measured.size.width,
                        y = (y - measured.size.height / 2f).coerceIn(topY, size.height - measured.size.height)
                    )
                )
            }

            val startX = 2.dp.toPx()
            val usableW = (plotW - 6.dp.toPx()).coerceAtLeast(1f)
            val stepX = usableW / (hrSeries.size - 1).coerceAtLeast(1)
            val strokePx = 2.2.dp.toPx()

            for (i in 0 until hrSeries.lastIndex) {
                val hrA = hrSeries[i]
                val hrB = hrSeries[i + 1]
                val pA = Offset(startX + i * stepX, yForBpm(hrA.toFloat()))
                val pB = Offset(startX + (i + 1) * stepX, yForBpm(hrB.toFloat()))
                val col = HrZonesMeta.colorForHr((hrA + hrB) / 2, m)
                drawLine(col, pA, pB, strokeWidth = strokePx, cap = StrokeCap.Round)
            }
            selected?.coerceIn(0, hrSeries.lastIndex)?.let { idx ->
                val pt = Offset(startX + idx * stepX, yForBpm(hrSeries[idx].toFloat()))
                val col = HrZonesMeta.colorForHr(hrSeries[idx], m)
                drawCircle(col.copy(alpha = 0.28f), radius = 8.dp.toPx(), center = pt)
                drawCircle(col, radius = 4.6.dp.toPx(), center = pt)
                drawCircle(TaktColors.PureWhite, radius = 2.2.dp.toPx(), center = pt)
            }
        }
        }
        if (durationSec > 0) {
            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(end = 36.dp),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                val q1 = durationSec / 4
                val q2 = durationSec / 2
                val q3 = (durationSec * 3) / 4
                Text("0:00", style = MaterialTheme.typography.labelSmall, color = TaktColors.TextTertiary)
                Text(TaktFormatters.durationMs(q1), style = MaterialTheme.typography.labelSmall, color = TaktColors.TextTertiary)
                Text(TaktFormatters.durationMs(q2), style = MaterialTheme.typography.labelSmall, color = TaktColors.TextTertiary)
                Text(TaktFormatters.durationMs(q3), style = MaterialTheme.typography.labelSmall, color = TaktColors.TextTertiary)
                Text(TaktFormatters.durationMs(durationSec), style = MaterialTheme.typography.labelSmall, color = TaktColors.TextTertiary)
            }
        }
    }
}

/**
 * Refined WHOOP Heart Rate Zones Breakdown (Z5 -> Z1) with exact 100%-consistent percentages.
 */
@Composable
fun HrZonesCard(
    hrZonesSec: IntArray,
    maxHrBpm: Int = 192,
    avgHr: Int? = null,
    maxHr: Int? = null,
    hrSeries: List<Int> = emptyList(),
    durationSec: Int = 0
) {
    val total = hrZonesSec.sum().coerceAtLeast(1)
    val specs = remember(maxHrBpm) { HrZonesMeta.specs(maxHrBpm) }
    val pcts = remember(hrZonesSec.contentHashCode()) { HrZonesMeta.percentagesSumTo100(hrZonesSec) }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        WhoopSectionHeader(
            title = "Пульс и зоны",
            trailing = when {
                maxHr != null -> "Макс $maxHr уд/м"
                avgHr != null -> "Ср. $avgHr уд/м"
                else -> null
            },
            trailingColor = TaktColors.TextSecondary
        )

        if (hrSeries.size >= 2) {
            TaktBlock(padding = 14.dp) {
                HrZoneTimelineCanvas(
                    hrSeries = hrSeries,
                    maxHrBpm = maxHrBpm,
                    durationSec = durationSec
                )
            }
        }

        TaktBlock(padding = 16.dp) {
            for (i in 4 downTo 0) {
                val spec = specs[i]
                val sec = hrZonesSec.getOrElse(i) { 0 }
                val frac = sec.toFloat() / total.toFloat()
                val pct = pcts[i]
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 6.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.Bottom
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = spec.shortTitleRu,
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.SemiBold,
                                color = TaktColors.TextPrimary
                            )
                            Text(
                                text = "${spec.minBpm}–${spec.maxBpm}",
                                style = MaterialTheme.typography.labelSmall,
                                color = TaktColors.TextTertiary
                            )
                        }
                        Row(
                            verticalAlignment = Alignment.Bottom,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Text(
                                text = TaktFormatters.durationMs(sec),
                                style = MaterialTheme.typography.bodySmall,
                                color = TaktColors.TextSecondary
                            )
                            Text(
                                text = "$pct%",
                                style = TaktNumericStyles.CompactMetric,
                                color = if (pct > 0) TaktColors.PureWhite else TaktColors.TextTertiary,
                                modifier = Modifier.widthIn(min = 36.dp),
                                maxLines = 1,
                                textAlign = TextAlign.End
                            )
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    AnimatedMetricBar(
                        fraction = if (sec > 0) frac.coerceIn(0.03f, 1f) else 0f,
                        color = spec.color
                    )
                }
            }
        }
    }
}

/** Authentic WHOOP Insights diverging impact bar (center 0% axis + statistical EvidenceTier & 95% CI) */
@Composable
fun WhoopImpactRow(impact: FactorImpact) {
    val positive = impact.deltaRecoveryPct >= 0
    val isPreliminary = impact.evidenceTier == dev.takt.app.compute.EvidenceTier.PRELIMINARY
    val baseCol = if (positive) TaktColors.RecoveryGreen else TaktColors.AlertRed
    val col = if (isPreliminary) baseCol.copy(alpha = 0.58f) else baseCol
    val frac = (abs(impact.deltaRecoveryPct) / 25.0).toFloat().coerceIn(0.10f, 1f)
    val sign = if (positive) "+" else ""
    val hrvSign = if (impact.deltaHrvMs >= 0) "+" else ""
    val ciLowInt = impact.recoveryCi95Low.toInt()
    val ciHighInt = impact.recoveryCi95High.toInt()
    val hasCiSpread = ciHighInt > ciLowInt
    val metaText = buildString {
        append("${impact.sampleDaysWith} дн")
        if (hasCiSpread) {
            val loS = if (ciLowInt > 0) "+$ciLowInt" else "$ciLowInt"
            val hiS = if (ciHighInt > 0) "+$ciHighInt" else "$ciHighInt"
            append(" · $loS..$hiS%")
        }
        if (impact.evidenceTier != dev.takt.app.compute.EvidenceTier.SIGNIFICANT) {
            append(" · ${impact.evidenceTier.labelRu.lowercase()}")
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) {
                contentDescription = "${impact.labelRu}: влияние $sign${impact.deltaRecoveryPct.toInt()}% на восстановление, " +
                    "$hrvSign${impact.deltaHrvMs.toInt()} мс HRV, по данным ${impact.sampleDaysWith} дней, ${impact.evidenceTier.labelRu}"
            }
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Bottom
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = impact.labelRu,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.SemiBold,
                    color = if (isPreliminary) TaktColors.TextSecondary else TaktColors.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = metaText,
                    style = MaterialTheme.typography.labelSmall,
                    color = TaktColors.TextTertiary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(Modifier.width(8.dp))
            Row(
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "$hrvSign${impact.deltaHrvMs.toInt()} мс",
                    style = MaterialTheme.typography.labelSmall,
                    color = TaktColors.TextSecondary
                )
                Text(
                    text = "$sign${impact.deltaRecoveryPct.toInt()}%",
                    style = TaktNumericStyles.CompactMetric,
                    color = col
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            AnimatedMetricBar(
                fraction = if (!positive) frac else 0f,
                color = if (isPreliminary) TaktColors.AlertRed.copy(alpha = 0.50f) else TaktColors.AlertRed,
                pivotX = 1f,
                shape = RoundedCornerShape(topStart = 3.dp, bottomStart = 3.dp),
                modifier = Modifier.weight(1f)
            )
            Box(
                modifier = Modifier
                    .width(1.5.dp)
                    .height(10.dp)
                    .background(TaktColors.TextTertiary)
            )
            AnimatedMetricBar(
                fraction = if (positive) frac else 0f,
                color = if (isPreliminary) TaktColors.RecoveryGreen.copy(alpha = 0.50f) else TaktColors.RecoveryGreen,
                pivotX = 0f,
                shape = RoundedCornerShape(topEnd = 3.dp, bottomEnd = 3.dp),
                modifier = Modifier.weight(1f)
            )
        }
        impact.confounderNoteRu?.let { note ->
            Spacer(Modifier.height(4.dp))
            Text(
                text = note,
                style = MaterialTheme.typography.labelSmall,
                color = TaktColors.TextTertiary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/** Restrained monochrome tag pill with quiet valence dot */
@Composable
fun FactorPill(label: String, valence: String) {
    val dotColor = when (valence) {
        "positive" -> TaktColors.RecoveryGreen
        "negative" -> TaktColors.AlertRed
        else -> TaktColors.TextSecondary
    }
    Surface(
        shape = RoundedCornerShape(99.dp),
        color = TaktColors.SurfaceElevated
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(5.dp)
                    .clip(CircleShape)
                    .background(dotColor)
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = TaktColors.TextPrimary,
                maxLines = 1
            )
        }
    }
}

object TaktFormatters {
    /** Distinct Russian duration format ("7ч 42м") so it is never confused with wall-clock time "07:42" */
    fun durationHm(totalMin: Int): String {
        val safe = totalMin.coerceAtLeast(0)
        val h = safe / 60
        val m = safe % 60
        return when {
            h > 0 && m > 0 -> "${h}ч ${m}м"
            h > 0 -> "${h}ч"
            else -> "${m}м"
        }
    }

    fun durationMs(totalSec: Int): String {
        val safe = totalSec.coerceAtLeast(0)
        val h = safe / 3600
        val m = (safe % 3600) / 60
        val s = safe % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%d:%02d", m, s)
    }

    fun paceSecPerKm(secPerKm: Int?): String {
        if (secPerKm == null || secPerKm <= 0) return "—"
        return "${secPerKm / 60}:${(secPerKm % 60).toString().padStart(2, '0')} /км"
    }

    fun paceCompact(secPerKm: Int?): String {
        if (secPerKm == null || secPerKm <= 0) return "—"
        return "${secPerKm / 60}:${(secPerKm % 60).toString().padStart(2, '0')}"
    }

    fun distanceKm(meters: Int): String =
        if (meters >= 1000) String.format(Locale.US, "%.2f км", meters / 1000.0)
        else "$meters м"

    fun distanceValue(meters: Int): String =
        if (meters >= 1000) String.format(Locale.US, "%.2f", meters / 1000.0)
        else meters.toString()

    fun timeHm(hour: Int, minute: Int): String =
        "${hour.toString().padStart(2, '0')}:${minute.toString().padStart(2, '0')}"

    /**
     * Unambiguous Russian calendar header label comparing dateIso strictly against real LocalDate.now():
     *  - Today -> "СЕГОДНЯ · 23 ДЕК"
     *  - Yesterday -> "ВЧЕРА · 22 ДЕК"
     *  - Older -> "ВС, 20 ДЕК"
     */
    fun dayHeaderLabel(dateIso: String?): String {
        val today = java.time.LocalDate.now()
        val parsed = dateIso?.let { runCatching { java.time.LocalDate.parse(it) }.getOrNull() } ?: today
        val ru = Locale("ru")
        val dayMonth = parsed.format(java.time.format.DateTimeFormatter.ofPattern("d MMM", ru))
            .replace(".", "")
            .uppercase(ru)
        return when (parsed) {
            today -> "СЕГОДНЯ · $dayMonth"
            today.minusDays(1) -> "ВЧЕРА · $dayMonth"
            else -> {
                val dow = parsed.format(java.time.format.DateTimeFormatter.ofPattern("EE", ru))
                    .replace(".", "")
                    .uppercase(ru)
                "$dow, $dayMonth"
            }
        }
    }

    fun splitDayHeader(dateIso: String?): Pair<String, String> {
        val today = java.time.LocalDate.now()
        val parsed = dateIso?.let { runCatching { java.time.LocalDate.parse(it) }.getOrNull() } ?: today
        val ru = Locale("ru")
        val dayMonth = parsed.format(java.time.format.DateTimeFormatter.ofPattern("d MMM", ru))
            .replace(".", "")
            .uppercase(ru)
        val kicker = when (parsed) {
            today -> "СЕГОДНЯ"
            today.minusDays(1) -> "ВЧЕРА"
            else -> parsed.format(java.time.format.DateTimeFormatter.ofPattern("EEEE", ru))
                .uppercase(ru)
        }
        return kicker to dayMonth
    }

    fun russianDateShort(dateIso: String?): String {
        val parsed = dateIso?.let { runCatching { java.time.LocalDate.parse(it) }.getOrNull() } ?: return dateIso ?: "—"
        val ru = Locale("ru")
        return parsed.format(java.time.format.DateTimeFormatter.ofPattern("d MMM", ru)).replace(".", "")
    }

    /** Largest-remainder rounding so stage / zone percentages ALWAYS sum cleanly to 100% */
    fun percentagesSumTo100(values: IntArray): IntArray {
        val total = values.sum()
        if (total <= 0) return IntArray(values.size)
        val exact = DoubleArray(values.size) { i -> (values[i] * 100.0) / total.toDouble() }
        val floors = IntArray(values.size) { i -> exact[i].toInt() }
        var remainder = 100 - floors.sum()
        val order = values.indices.sortedByDescending { i -> exact[i] - floors[i] }
        for (idx in order) {
            if (remainder <= 0) break
            if (values[idx] > 0) {
                floors[idx] += 1
                remainder -= 1
            }
        }
        return floors
    }

    fun shortDayNumber(dateIso: String?): String {
        val parsed = dateIso?.let { runCatching { java.time.LocalDate.parse(it) }.getOrNull() } ?: return "—"
        return parsed.format(java.time.format.DateTimeFormatter.ofPattern("dd.MM"))
    }
}
