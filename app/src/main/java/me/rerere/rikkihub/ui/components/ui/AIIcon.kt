package me.rerere.rikkihub.ui.components.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.contentColorFor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.compose.AsyncImagePainter
import coil3.compose.rememberAsyncImagePainter
import coil3.request.ImageRequest
import coil3.request.crossfade
import coil3.svg.css
import me.rerere.rikkihub.R
import me.rerere.rikkihub.ui.hooks.avatarOutlineClip
import me.rerere.rikkihub.ui.hooks.rememberAvatarRotation
import me.rerere.rikkihub.ui.theme.LocalDarkMode
import me.rerere.rikkihub.ui.theme.LocalFinishes
import me.rerere.rikkihub.ui.theme.LocalIconPack
import me.rerere.rikkihub.utils.computeAIIconByName
import me.rerere.rikkihub.utils.toCssHex

@Composable
private fun AIIcon(
    path: String,
    name: String,
    modifier: Modifier = Modifier,
    loading: Boolean = false,
    color: Color = MaterialTheme.colorScheme.secondaryContainer,
) {
    val contentColor = contentColorFor(color)
    val context = LocalContext.current
    val model = remember(path, contentColor, context) {
        val tint = contentColor.toCssHex().take(7)
        ImageRequest.Builder(context)
            .data("file:///android_asset/icons/$path")
            .css("svg { color: $tint; fill: $tint; }")
            .memoryCacheKeyExtra("icon-ink", tint)
            .build()
    }
    val rotationState = rememberAvatarRotation(loading)
    Surface(
        modifier = if (rotationState == null) {
            modifier.size(24.dp)
        } else {
            modifier.size(24.dp).avatarOutlineClip(rotationState)
        },
        shape = if (rotationState == null) CircleShape else RectangleShape,
        color = color,
    ) {
        AsyncImage(
            model = model,
            contentDescription = name,
            modifier = Modifier.padding(4.dp)
        )
    }
}

@Composable
fun AutoAIIcon(
    name: String,
    modifier: Modifier = Modifier,
    loading: Boolean = false,
    color: Color = MaterialTheme.colorScheme.secondaryContainer,
) {
    val path = remember(name) { computeAIIconByName(name) } ?: run {
        TextAvatar(text = name, modifier = modifier, loading = loading, color = color)
        return
    }
    AIIcon(
        path = path,
        name = name,
        modifier = modifier,
        loading = loading,
        color = color,
    )
}

@Composable
internal fun ComposerModelIcon(name: String?, modifier: Modifier = Modifier) {
    val path = remember(name) { name?.let(::computeAIIconByName)?.takeUnless { it == "rikkihub.svg" } }
    val context = LocalContext.current
    val ink = MaterialTheme.colorScheme.onSurface
    val emblem = painterResource(R.drawable.rk_pelican)
    val painter = if (path == null) {
        emblem
    } else {
        val request = remember(path, ink, context) {
            val tint = ink.toCssHex().take(7)
            ImageRequest.Builder(context)
                .data("file:///android_asset/icons/$path")
                .size(96)
                .css("svg { color: $tint; fill: $tint; }")
                .memoryCacheKeyExtra("composer-ink", tint)
                .crossfade(false)
                .build()
        }
        val model = rememberAsyncImagePainter(request)
        val state by model.state.collectAsState()
        if (state is AsyncImagePainter.State.Error) emblem else model
    }
    val slot = modifier.size(20.dp)
    if (LocalIconPack.current.id != "physical") {
        val tint = if (painter === emblem) ColorFilter.tint(MaterialTheme.colorScheme.primary) else null
        Image(painter, null, slot, colorFilter = tint)
        return
    }

    val dark = LocalDarkMode.current
    val face = LocalFinishes.current
    val tint = if (painter === emblem) ColorFilter.tint(face.actionInk) else null
    val backing = if (painter === emblem) face.action else MaterialTheme.colorScheme.surfaceBright
    val metal = if (painter === emblem) null else face.control
    // 反光只落在原图的不透明部分，保留每个模型自己的颜色和轮廓。
    Box(
        slot.keySurface(backing, RoundedCornerShape(4.5.dp), pressed = false, surface = metal)
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .padding(start = 2.dp, top = 1.5.dp, end = 2.dp, bottom = 2.5.dp)
            .drawWithCache {
                val edge = ColorFilter.tint(Color(0x880B1A24))
                val highlight = Brush.verticalGradient(
                    0f to Color.White.copy(alpha = if (dark) .17f else .39f),
                    .42f to Color.White.copy(alpha = .04f),
                    .54f to Color.Black.copy(alpha = .13f),
                    .82f to Color.Transparent,
                    1f to Color.Black.copy(alpha = .22f),
                )
                val bounds = painter.intrinsicSize
                val fitted = if (bounds.isSpecified) {
                    bounds * minOf(size.width / bounds.width, size.height / bounds.height)
                } else size
                val left = (size.width - fitted.width) / 2f
                val top = (size.height - fitted.height) / 2f
                val depth = .75.dp.toPx()
                onDrawBehind {
                    translate(left, top) {
                        with(painter) {
                            translate(top = depth) { draw(fitted, colorFilter = edge) }
                            draw(fitted, alpha = if (dark) .86f else 1f, colorFilter = tint)
                        }
                    }
                    drawRect(highlight, blendMode = BlendMode.SrcAtop)
                }
            },
    )
}

@Preview
@Composable
private fun PreviewAutoAIIcon() {
    Column {
        AutoAIIcon("测试")
    }
}

@Composable
fun SiliconFlowPowerByIcon(modifier: Modifier = Modifier) {
    val darkMode = LocalDarkMode.current
    if (!darkMode) {
        AsyncImage(model = R.drawable.siliconflow_light, contentDescription = null, modifier = modifier)
    } else {
        AsyncImage(model = R.drawable.siliconflow_dark, contentDescription = null, modifier = modifier)
    }
}
