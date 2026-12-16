package me.rerere.rikkihub.ui.components.nav

import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.theme.Glyphs
import me.rerere.rikkihub.ui.theme.TitleGlyph

@Composable
fun BackButton(modifier: Modifier = Modifier, onClick: (() -> Unit)? = null) {
    val directory = me.rerere.rikkihub.ui.context.LocalDirectory.current
    val navController = LocalNavController.current
    IconButton(
        onClick = { if (onClick != null) onClick() else if (directory) navController.closeDirectory() else navController.popBackStack() },
        modifier = modifier,
    ) {
        TitleGlyph(Glyphs.Back)
    }
}
