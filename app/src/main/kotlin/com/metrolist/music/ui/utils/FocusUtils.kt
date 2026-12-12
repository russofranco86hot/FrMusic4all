/**
 * FrMusic4all (C) 2026
 * Licensed under GPL-3.0
 */

package com.metrolist.music.ui.utils

import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.layout.layout
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.unit.Constraints
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import kotlinx.coroutines.launch
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp

/**
 * Draws a visible outline while the next focusable modifier in the chain holds D-pad focus.
 * Must be placed before `clickable`/`focusable`. Needed for TV remotes, where the default
 * ripple focus overlay is too subtle to read from a distance.
 */
fun Modifier.focusHighlight(shape: Shape): Modifier = composed {
    var focused by remember { mutableStateOf(false) }
    val color = MaterialTheme.colorScheme.primary
    this
        .onFocusChanged { focused = it.isFocused }
        .then(if (focused) Modifier.border(3.dp, color, shape) else Modifier)
}

/**
 * Header that collapses while the list below it scrolls, so small round screens get the
 * whole height for the list. Touch drags go through [connection]; the crown through [LocalCollapsingHeader].
 */
class CollapsingHeaderState {
    var collapsed by mutableFloatStateOf(0f)
    var height = 0

    /** Forward px (>0) collapse first; returns the part that must scroll the list. */
    fun collapseBy(px: Float): Float {
        if (px <= 0f) return px
        val c = minOf(px, height - collapsed).coerceAtLeast(0f)
        collapsed += c
        return px - c
    }

    /** Backward px (<0) re-expands once the list is at its top; returns what is left. */
    fun expandBy(px: Float): Float {
        if (px >= 0f) return px
        val c = minOf(-px, collapsed)
        collapsed -= c
        return px + c
    }

    val connection = object : NestedScrollConnection {
        override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
            val rest = collapseBy(-available.y)
            return Offset(0f, -(-available.y - rest))
        }

        override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
            val rest = expandBy(-available.y)
            return Offset(0f, -(-available.y - rest))
        }
    }
}

val LocalCollapsingHeader = compositionLocalOf<CollapsingHeaderState?> { null }

fun Modifier.collapsingHeader(state: CollapsingHeaderState): Modifier = this
    .clipToBounds()
    .layout { measurable, constraints ->
        val p = measurable.measure(constraints.copy(maxHeight = Constraints.Infinity))
        state.height = p.height
        val h = (p.height - state.collapsed.toInt()).coerceAtLeast(0)
        layout(p.width, h) { p.place(0, -state.collapsed.toInt()) }
    }

/** Scrolls a list with the watch rotary crown (no-op on devices without one). */
fun Modifier.crownScroll(state: LazyListState): Modifier = composed {
    val scope = rememberCoroutineScope()
    val requester = remember { FocusRequester() }
    val header = LocalCollapsingHeader.current
    LaunchedEffect(Unit) { runCatching { requester.requestFocus() } }
    this
        .onRotaryScrollEvent {
            val px = it.verticalScrollPixels
            scope.launch {
                if (header == null) {
                    state.scrollBy(px)
                } else if (px > 0f) {
                    val rest = header.collapseBy(px)
                    if (rest != 0f) state.scrollBy(rest)
                } else {
                    val used = state.scrollBy(px)
                    header.expandBy(px - used)
                }
            }
            true
        }
        .focusRequester(requester)
        .focusable()
}
