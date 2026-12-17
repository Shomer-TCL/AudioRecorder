/*
 * Shomer D-pad layer: small helpers so the flip phone's keys drive the Compose UI
 * the same way everywhere (OK, held OK, tab keys, one-row list steps, page steps).
 */
package com.dimowner.audiorecorder.dpad

import android.view.KeyEvent
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** Centre, Enter and keypad Enter all count as the OK key. */
fun isOk(keyCode: Int): Boolean =
    keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
        keyCode == KeyEvent.KEYCODE_ENTER ||
        keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER

/**
 * Tells a short OK press from a held one. The first key repeat means "held":
 * [onDown] returns true exactly once then, so the caller runs the context action;
 * [onUp] returns true when the release must be swallowed (a hold already acted).
 */
class OkHold {
    private var held = false
    private var armedKey: Int? = null
    private var armedDownTime = 0L

    fun onDown(event: KeyEvent): Boolean =
        onDown(event.keyCode, event.downTime, event.repeatCount)

    internal fun onDown(keyCode: Int, downTime: Long, repeatCount: Int): Boolean {
        if (repeatCount == 0) {
            held = false
            armedKey = keyCode
            armedDownTime = downTime
            return false
        }
        if (held || armedKey != keyCode || armedDownTime != downTime) return false
        held = true
        return true
    }

    fun onUp(): Boolean {
        val wasHeld = held
        held = false
        armedKey = null
        return wasHeld
    }
}

/**
 * True when Left/Right should move the text cursor rather than switch anything:
 * the field has text, nothing is selected, and the cursor is not yet at that end.
 */
fun cursorOwns(value: TextFieldValue, keyCode: Int): Boolean {
    if (keyCode != KeyEvent.KEYCODE_DPAD_LEFT && keyCode != KeyEvent.KEYCODE_DPAD_RIGHT) return false
    val text = value.text
    if (text.isEmpty()) return false
    if (!value.selection.collapsed) return true
    val at = value.selection.start
    return when (keyCode) {
        KeyEvent.KEYCODE_DPAD_LEFT -> at > 0
        KeyEvent.KEYCODE_DPAD_RIGHT -> at < text.length
        else -> false
    }
}

/** Left/Right as a tab step: only the first press counts, a held key does not race. */
fun tabStep(event: KeyEvent): Int {
    if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount != 0) return 0
    return when (event.keyCode) {
        KeyEvent.KEYCODE_DPAD_LEFT -> -1
        KeyEvent.KEYCODE_DPAD_RIGHT -> 1
        else -> 0
    }
}

/** Next tab index after a step, wrapping round both ends. */
fun wrapTab(current: Int, step: Int, count: Int): Int =
    if (count <= 0) 0 else ((current + step) % count + count) % count

/** The selected row paints its own solid highlight, so it shows on any background. */
fun Modifier.rowHighlight(selected: Boolean, highlight: Color): Modifier =
    if (selected) this.background(highlight) else this

/**
 * Brings row [target] into view with the least movement: a row already fully on
 * screen stays put; one cut off at an edge slides in just to that edge; one far
 * away lands at the edge it is coming in from. So each key press moves one row
 * and the list never jumps or creeps.
 */
suspend fun LazyListState.keepRowInView(target: Int) {
    if (target < 0) return
    if (layoutInfo.totalItemsCount == 0) {
        // Not laid out yet (screen just opened): wait briefly for the first layout.
        withTimeoutOrNull(1000) { snapshotFlow { layoutInfo.totalItemsCount }.first { it > 0 } } ?: return
    }
    val info = layoutInfo
    if (target >= info.totalItemsCount) return
    val top = 0
    val bottom = info.viewportEndOffset - info.afterContentPadding
    val row = info.visibleItemsInfo.firstOrNull { it.index == target }
    if (row != null) {
        val end = row.offset + row.size
        when {
            row.offset < top -> scrollBy((row.offset - top).toFloat())
            end > bottom -> scrollBy((end - bottom).coerceAtMost(row.offset - top).toFloat())
        }
        return
    }
    val firstShown = info.visibleItemsInfo.firstOrNull()?.index ?: 0
    scrollToItem(target)
    if (target > firstShown) {
        // Coming from below: put the row on the bottom edge, rows above it stay in view.
        val placed = layoutInfo.visibleItemsInfo.firstOrNull { it.index == target } ?: return
        val gap = bottom - (placed.offset + placed.size)
        if (gap > 0) scrollBy(-gap.toFloat())
    }
}

/** Fixed distance one Up/Down press moves a reading page. */
val PAGE_STEP: Dp = 60.dp

@Composable
fun pageStepPx(): Float = with(LocalDensity.current) { PAGE_STEP.toPx() }

/** Scrolls a reading page one step; ScrollState stops by itself at top and bottom. */
suspend fun ScrollState.pageStep(direction: Int, stepPx: Float) {
    if (direction == 0) return
    scrollBy(direction * stepPx)
}
