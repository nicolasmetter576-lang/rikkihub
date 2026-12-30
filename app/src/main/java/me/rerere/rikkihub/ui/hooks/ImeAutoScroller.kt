package me.rerere.rikkihub.ui.hooks

import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.LocalDensity
import me.rerere.rikkihub.ui.context.LocalTablet

@Composable
fun ImeLazyListAutoScroller(
    lazyListState: LazyListState,
    allowsImeScroll: (delta: Int) -> Boolean = { true },
    imeScrollDelta: ((delta: Int) -> Int)? = null,
    onImeHeightChanged: (height: Int) -> Unit = {},
) {
    val ime = WindowInsets.ime
    val density = LocalDensity.current
    val tablet = LocalTablet.current?.enabled == true
    val currentAllowsImeScroll by rememberUpdatedState(allowsImeScroll)
    val currentImeScrollDelta by rememberUpdatedState(imeScrollDelta)
    val currentOnImeHeightChanged by rememberUpdatedState(onImeHeightChanged)
    LaunchedEffect(lazyListState, ime, density, tablet) {
        // A different pane can already have opened the keyboard when the composer gains focus.
        var previous = ime.getBottom(density)
        currentOnImeHeightChanged(previous)
        snapshotFlow { ime.getBottom(density) }.collect { height ->
            val delta = height - previous
            previous = height
            currentOnImeHeightChanged(height)
            if (height > 0 && delta != 0) {
                val amount = currentImeScrollDelta?.invoke(delta)
                    ?: if (currentAllowsImeScroll(delta)) delta else 0
                if (amount != 0) {
                    lazyListState.scrollBy(amount.toFloat())
                }
            }
        }
    }
}
