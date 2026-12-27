package dev.takt.app.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.takt.app.ui.theme.TaktColors
import dev.takt.app.ui.theme.TaktFonts
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * ТАКТ chart standard (WHOOP-style scrub):
 *  - press and hold, then slide — a cursor follows the finger and reads out the value under it;
 *  - nothing is selected while the finger is up; release = cursor disappears;
 *  - a quick tap is NOT consumed, so the card behind the chart can still open its 30-day view;
 *  - a vertical swipe that starts on the chart still scrolls the page.
 */
enum class ScrubLayout {
    /** N equal slots (bar charts); index i is centred in its slot. */
    SLOTS,
    /** N points spread edge-to-edge (line charts); index 0 at the left, N-1 at the right. */
    POINTS
}

/** Hold time after which a still finger starts scrubbing. */
private const val SCRUB_HOLD_MS = 140L

/**
 * Low-level gesture: reports the finger x (px, relative to this node) while scrubbing, `null` on release.
 */
fun Modifier.scrubGesture(enabled: Boolean = true, onScrubX: (Float?) -> Unit): Modifier =
    if (!enabled) this else pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val slop = viewConfiguration.touchSlop
            var last: PointerInputChange = down
            // Phase 1 — decide: hold still (timeout) or horizontal drag = scrub; vertical drag or tap = not ours.
            val decision: Boolean? = withTimeoutOrNull(SCRUB_HOLD_MS) {
                var result = false
                while (true) {
                    val ev = awaitPointerEvent()
                    val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                    last = ch
                    if (!ch.pressed) break
                    val d = ch.position - down.position
                    if (abs(d.y) > slop && abs(d.y) >= abs(d.x)) break
                    if (abs(d.x) > slop) {
                        result = true
                        break
                    }
                }
                result
            }
            if (decision == false) return@awaitEachGesture
            if (!last.pressed) return@awaitEachGesture
            // Phase 2 — scrub until the finger lifts; consume everything so parents neither scroll nor click.
            try {
                last.consume()
                onScrubX(last.position.x)
                while (true) {
                    val ev = awaitPointerEvent()
                    val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                    ch.consume()
                    if (!ch.pressed) break
                    onScrubX(ch.position.x)
                }
            } finally {
                onScrubX(null)
            }
        }
    }

object ScrubMath {
    fun indexAt(x: Float, width: Float, count: Int, layout: ScrubLayout, startPad: Float, endPad: Float): Int {
        if (count <= 1) return 0
        val w = (width - startPad - endPad).coerceAtLeast(1f)
        val rel = (x - startPad).coerceIn(0f, w)
        return when (layout) {
            ScrubLayout.SLOTS -> (rel / (w / count)).toInt().coerceIn(0, count - 1)
            ScrubLayout.POINTS -> (rel / (w / (count - 1))).roundToInt().coerceIn(0, count - 1)
        }
    }

    fun xOf(index: Int, width: Float, count: Int, layout: ScrubLayout, startPad: Float, endPad: Float): Float {
        val w = (width - startPad - endPad).coerceAtLeast(1f)
        if (count <= 1) return startPad + w / 2f
        return startPad + when (layout) {
            ScrubLayout.SLOTS -> (index + 0.5f) * (w / count)
            ScrubLayout.POINTS -> index * (w / (count - 1))
        }
    }
}

/**
 * Standard scrubbable chart frame. Draws [content] (your chart) and, while the finger is down,
 * the shared cursor: a vertical guide plus a pill with [label] for the index under the finger.
 *
 * [onScrub] receives the selected index while scrubbing and `null` after release so that a parent
 * can mirror the readout (e.g. big number in a header) or highlight the bar.
 */
@Composable
fun ScrubChartFrame(
    count: Int,
    layout: ScrubLayout,
    label: (Int) -> String,
    modifier: Modifier = Modifier,
    color: (Int) -> Color = { TaktColors.PureWhite },
    startPad: Dp = 0.dp,
    endPad: Dp = 0.dp,
    onScrub: (Int?) -> Unit = {},
    content: @Composable BoxScope.(selected: Int?) -> Unit
) {
    val haptic = LocalHapticFeedback.current
    val textMeasurer = rememberTextMeasurer()
    var selected by remember { mutableStateOf<Int?>(null) }
    var widthPx by remember { mutableFloatStateOf(0f) }
    val currentCount by rememberUpdatedState(count)
    val currentOnScrub by rememberUpdatedState(onScrub)
    val currentLayout by rememberUpdatedState(layout)
    val pillStyle = remember {
        TextStyle(fontFamily = TaktFonts.GolosUi, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum")
    }
    val startPx by rememberUpdatedState(with(LocalDensity.current) { startPad.toPx() })
    val endPx by rememberUpdatedState(with(LocalDensity.current) { endPad.toPx() })

    Box(
        modifier = modifier
            .onSizeChanged { widthPx = it.width.toFloat() }
            .scrubGesture(enabled = count > 0) { x ->
                val idx = x?.let { ScrubMath.indexAt(it, widthPx, currentCount, currentLayout, startPx, endPx) }
                if (idx != selected) {
                    if (idx != null) {
                        haptic.performHapticFeedback(
                            if (selected == null) HapticFeedbackType.LongPress else HapticFeedbackType.TextHandleMove
                        )
                    }
                    selected = idx
                    currentOnScrub(idx)
                }
            }
    ) {
        content(selected)
        Canvas(modifier = Modifier.matchParentSize()) {
            val sel = selected ?: return@Canvas
            if (sel >= count) return@Canvas
            val x = ScrubMath.xOf(sel, size.width, count, layout, startPx, endPx)
            val c = color(sel)
            val text = label(sel)
            val pillText = textMeasurer.measure(
                text,
                style = pillStyle.copy(color = if (c.luminance() > 0.45f) Color.Black else Color.White)
            )
            val padH = 8.dp.toPx()
            val bw = pillText.size.width + padH * 2
            val bh = pillText.size.height + 6.dp.toPx()
            val bx = (x - bw / 2f).coerceIn(0f, (size.width - bw).coerceAtLeast(0f))
            drawLine(
                color = TaktColors.PureWhite.copy(alpha = 0.85f),
                start = Offset(x, bh),
                end = Offset(x, size.height),
                strokeWidth = 1.dp.toPx()
            )
            drawRoundRect(
                color = c,
                topLeft = Offset(bx, 0f),
                size = Size(bw, bh),
                cornerRadius = CornerRadius(bh / 2f, bh / 2f)
            )
            drawText(pillText, topLeft = Offset(bx + padH, 3.dp.toPx()))
        }
    }
}
