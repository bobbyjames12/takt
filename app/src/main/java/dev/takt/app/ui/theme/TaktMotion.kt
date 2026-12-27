package dev.takt.app.ui.theme

import android.content.Context
import android.provider.Settings
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer

/**
 * Native Kotlin Jetpack Compose Motion System for ТАКТ (WHOOP 5.0 MG):
 *  - Zero bounce / elastic slop: confident athletic deceleration CubicBezierEasing(0.16, 1, 0.3, 1)
 *  - Exits faster than entrances
 *  - GPU-only transforms (graphicsLayer scale/alpha) for locked 120Hz OLED scrolling
 *  - Automatically honors Android's system "Remove animations" setting (ANIMATOR_DURATION_SCALE == 0)
 */
object TaktMotion {
    val EaseOutExpo = CubicBezierEasing(0.16f, 1f, 0.3f, 1f)
    val EaseInFast = CubicBezierEasing(0.4f, 0f, 1f, 1f)

    const val DurationFeedbackMs = 130
    const val DurationStateMs = 220
    const val DurationRouteEnterMs = 280
    const val DurationRouteExitMs = 180
    const val DurationGaugeSweepMs = 520
    const val DurationAtmosphereMs = 420

    fun <T> valueSpec(durationMs: Int, reducedMotion: Boolean): AnimationSpec<T> =
        if (reducedMotion) snap() else tween(durationMillis = durationMs, easing = EaseOutExpo)

    fun colorSpec(durationMs: Int = DurationStateMs, reducedMotion: Boolean): AnimationSpec<Color> =
        if (reducedMotion) tween(durationMillis = 80) else tween(durationMillis = durationMs, easing = EaseOutExpo)

    fun isSystemReducedMotion(context: Context): Boolean = runCatching {
        Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f
        ) == 0f
    }.getOrDefault(false)
}

val LocalReducedMotion = staticCompositionLocalOf { false }

/** Subtle hardware-native press feedback on GPU graphicsLayer (never shifts sibling layout) */
fun Modifier.taktPressScale(interactionSource: InteractionSource): Modifier = composed {
    val reduced = LocalReducedMotion.current
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && !reduced) 0.978f else 1f,
        animationSpec = if (reduced) snap() else spring(
            dampingRatio = Spring.DampingRatioNoBouncy,
            stiffness = Spring.StiffnessMedium
        ),
        label = "taktPressScale"
    )
    this.graphicsLayer {
        scaleX = scale
        scaleY = scale
    }
}
