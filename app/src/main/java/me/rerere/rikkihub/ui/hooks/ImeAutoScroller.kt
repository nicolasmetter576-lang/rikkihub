package me.rerere.rikkihub.ui.hooks

import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.LocalDensity
import me.rerere.rikkihub.ui.context.LocalTablet

@Composable
fun ImeLazyListAutoScroller(lazyListState: LazyListState) {
    val ime = WindowInsets.ime
    val density = LocalDensity.current
    val tablet = LocalTablet.current?.enabled == true
    LaunchedEffect(lazyListState, ime, density, tablet) {
        // A different pane can already have opened the keyboard when the composer gains focus.
        var previous = if (tablet) ime.getBottom(density) else 0
        snapshotFlow { ime.getBottom(density) }.collect { height ->
            if (height > 0 && height != previous) {
                lazyListState.scrollBy((height - previous).toFloat())
            }
            if (tablet || height > 0) previous = height
        }
    }
}
