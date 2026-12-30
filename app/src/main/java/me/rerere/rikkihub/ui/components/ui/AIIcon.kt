package me.rerere.rikkihub.ui.components.ui

import android.content.Context
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.contentColorFor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import coil3.compose.AsyncImagePainter
import coil3.compose.rememberAsyncImagePainter
import coil3.request.ImageRequest
import coil3.request.crossfade
import coil3.svg.css
import me.rerere.ai.provider.AIAvatar
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.files.FileFolders
import me.rerere.rikkihub.data.files.FileUtils
import me.rerere.rikkihub.ui.hooks.avatarOutlineClip
import me.rerere.rikkihub.ui.hooks.rememberAvatarRotation
import me.rerere.rikkihub.ui.theme.LocalDarkMode
import me.rerere.rikkihub.ui.theme.LocalFinishes
import me.rerere.rikkihub.ui.theme.LocalIconPack
import me.rerere.rikkihub.utils.computeAIIconByName
import me.rerere.rikkihub.utils.toCssHex
import java.io.File

internal sealed interface ResolvedAIAvatar {
    data class Image(val relativePath: String) : ResolvedAIAvatar
    data class Emoji(val emoji: String) : ResolvedAIAvatar
    data class BuiltinIcon(val assetFileName: String) : ResolvedAIAvatar
}

private fun AIAvatar?.toResolvedOrNull(): ResolvedAIAvatar? {
    if (this == null) return null
    return when (kind) {
        AIAvatar.KIND_IMAGE -> imagePathOrNull?.let(ResolvedAIAvatar::Image)
        AIAvatar.KIND_EMOJI -> emojiOrNull?.let(ResolvedAIAvatar::Emoji)
        AIAvatar.KIND_ICON -> iconKeyOrNull?.let(ResolvedAIAvatar::BuiltinIcon)
        else -> null
    }
}

internal fun buildProviderAvatarChain(name: String, avatar: AIAvatar?): List<ResolvedAIAvatar> =
    buildList {
        avatar.toResolvedOrNull()?.let(::add)
        computeAIIconByName(name)?.let { add(ResolvedAIAvatar.BuiltinIcon(it)) }
    }.distinct()

internal fun buildModelAvatarChain(
    modelId: String?,
    avatar: AIAvatar?,
    providerAvatar: AIAvatar?,
    excludeRikkihub: Boolean = false,
): List<ResolvedAIAvatar> = buildList {
    avatar.toResolvedOrNull()?.let(::add)
    modelId?.let(::computeAIIconByName)
        ?.takeUnless { excludeRikkihub && it == "rikkihub.svg" }
        ?.let { add(ResolvedAIAvatar.BuiltinIcon(it)) }
    providerAvatar.toResolvedOrNull()?.let(::add)
}.distinct()

internal fun resolveDedicatedAvatarFile(context: Context, relativePath: String): File? {
    if (!AIAvatar.isValidImagePath(relativePath)) return null
    val uploadDir = File(context.filesDir, FileFolders.UPLOAD)
    val fileName = relativePath.removePrefix("${FileFolders.UPLOAD}/")
    return FileUtils.resolveChildWithin(uploadDir, fileName)
}

internal fun isAIAvatarImageMissing(context: Context, avatar: AIAvatar?): Boolean {
    val rel = avatar?.imagePathOrNull ?: return false
    val file = resolveDedicatedAvatarFile(context, rel) ?: return true
    return !file.isFile
}

@Composable
internal fun BuiltinAIIconAsset(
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
private fun AIAvatarChainIcon(
    chain: List<ResolvedAIAvatar>,
    name: String,
    modifier: Modifier = Modifier,
    loading: Boolean = false,
    color: Color = MaterialTheme.colorScheme.secondaryContainer,
    fallback: @Composable () -> Unit = {
        TextAvatar(text = name, modifier = modifier, loading = loading, color = color)
    },
) {
    val context = LocalContext.current
    val resolvedChain = remember(context, chain) {
        chain.filter { step ->
            step !is ResolvedAIAvatar.Image || resolveDedicatedAvatarFile(context, step.relativePath) != null
        }
    }
    var stepIndex by remember(resolvedChain) { mutableIntStateOf(0) }
    val step = resolvedChain.getOrNull(stepIndex)
    if (step == null) {
        fallback()
        return
    }
    val rotationState = rememberAvatarRotation(loading)
    val containerModifier = if (rotationState == null) {
        modifier.size(24.dp)
    } else {
        modifier.size(24.dp).avatarOutlineClip(rotationState)
    }
    val shape = if (rotationState == null) CircleShape else RectangleShape
    when (step) {
        is ResolvedAIAvatar.Image -> {
            val file = remember(context, step.relativePath) {
                resolveDedicatedAvatarFile(context, step.relativePath)
            }
            val request = remember(context, file) {
                ImageRequest.Builder(context)
                    .data(file)
                    .crossfade(false)
                    .build()
            }
            Surface(
                modifier = containerModifier,
                shape = shape,
                color = color,
            ) {
                AsyncImage(
                    model = request,
                    contentDescription = name,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                    onError = {
                        if (stepIndex < resolvedChain.size) stepIndex++
                    },
                )
            }
        }

        is ResolvedAIAvatar.Emoji -> {
            Surface(
                modifier = containerModifier,
                shape = shape,
                color = color,
            ) {
                Box(
                    modifier = Modifier.fillMaxSize().padding(2.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = step.emoji,
                        maxLines = 1,
                        overflow = TextOverflow.Clip,
                        autoSize = TextAutoSize.StepBased(
                            minFontSize = 8.sp,
                            maxFontSize = 28.sp,
                            stepSize = 1.sp,
                        ),
                        lineHeight = 1.em,
                    )
                }
            }
        }

        is ResolvedAIAvatar.BuiltinIcon -> {
            BuiltinAIIconAsset(
                path = step.assetFileName,
                name = name,
                modifier = modifier,
                loading = loading,
                color = color,
            )
        }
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
    BuiltinAIIconAsset(
        path = path,
        name = name,
        modifier = modifier,
        loading = loading,
        color = color,
    )
}

@Composable
fun AutoAIIcon(
    provider: ProviderSetting,
    modifier: Modifier = Modifier,
    loading: Boolean = false,
    color: Color = MaterialTheme.colorScheme.secondaryContainer,
) {
    val chain = remember(provider.name, provider.avatar) {
        buildProviderAvatarChain(provider.name, provider.avatar)
    }
    AIAvatarChainIcon(
        chain = chain,
        name = provider.name,
        modifier = modifier,
        loading = loading,
        color = color,
    )
}

@Composable
fun AutoAIIcon(
    model: Model,
    providerAvatar: AIAvatar? = null,
    modifier: Modifier = Modifier,
    loading: Boolean = false,
    color: Color = MaterialTheme.colorScheme.secondaryContainer,
    fallback: @Composable () -> Unit = {
        TextAvatar(text = model.modelId.ifBlank { model.displayName }, modifier = modifier, loading = loading, color = color)
    },
) {
    val label = model.modelId.ifBlank { model.displayName }
    val chain = remember(label, model.avatar, providerAvatar) {
        buildModelAvatarChain(label, model.avatar, providerAvatar)
    }
    AIAvatarChainIcon(
        chain = chain,
        name = label,
        modifier = modifier,
        loading = loading,
        color = color,
        fallback = fallback,
    )
}

@Composable
fun AutoAIIcon(
    name: String,
    avatar: AIAvatar?,
    providerAvatar: AIAvatar? = null,
    modifier: Modifier = Modifier,
    loading: Boolean = false,
    color: Color = MaterialTheme.colorScheme.secondaryContainer,
    fallback: @Composable () -> Unit = {
        TextAvatar(text = name, modifier = modifier, loading = loading, color = color)
    },
) {
    val chain = remember(name, avatar, providerAvatar) {
        buildModelAvatarChain(name, avatar, providerAvatar)
    }
    AIAvatarChainIcon(
        chain = chain,
        name = name,
        modifier = modifier,
        loading = loading,
        color = color,
        fallback = fallback,
    )
}

@Composable
internal fun ComposerModelIcon(
    name: String?,
    modifier: Modifier = Modifier,
    avatar: AIAvatar? = null,
    providerAvatar: AIAvatar? = null,
) {
    val context = LocalContext.current
    val chain = remember(context, name, avatar, providerAvatar) {
        buildModelAvatarChain(name, avatar, providerAvatar, excludeRikkihub = true).filter { step ->
            step !is ResolvedAIAvatar.Image || resolveDedicatedAvatarFile(context, step.relativePath) != null
        }
    }
    var stepIndex by remember(chain) { mutableIntStateOf(0) }
    val step = chain.getOrNull(stepIndex)
    val slot = modifier.size(20.dp)
    val physical = LocalIconPack.current.id == "physical"

    when (step) {
        is ResolvedAIAvatar.Image -> {
            val file = remember(context, step.relativePath) {
                resolveDedicatedAvatarFile(context, step.relativePath)
            }
            val request = remember(context, file) {
                ImageRequest.Builder(context)
                    .data(file)
                    .size(96)
                    .crossfade(false)
                    .build()
            }
            val painter = rememberAsyncImagePainter(request)
            val state by painter.state.collectAsState()
            LaunchedEffect(stepIndex, state) {
                if (state is AsyncImagePainter.State.Error && stepIndex < chain.size) {
                    stepIndex++
                }
            }
            if (state is AsyncImagePainter.State.Error) {
                return
            }
            if (!physical) {
                Image(
                    painter = painter,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = slot.clip(CircleShape),
                )
                return
            }
            val dark = LocalDarkMode.current
            val face = LocalFinishes.current
            Box(
                slot.keySurface(
                    MaterialTheme.colorScheme.surfaceBright,
                    RoundedCornerShape(4.5.dp),
                    pressed = false,
                    surface = face.control,
                ).padding(1.5.dp)
            ) {
                Image(
                    painter = painter,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxSize()
                        .clip(RoundedCornerShape(3.dp))
                        .drawWithCache {
                            val highlight = Brush.verticalGradient(
                                0f to Color.White.copy(alpha = if (dark) .12f else .24f),
                                .45f to Color.Transparent,
                                1f to Color.Black.copy(alpha = .14f),
                            )
                            onDrawWithContent {
                                drawContent()
                                drawRect(highlight)
                            }
                        },
                )
            }
            return
        }

        is ResolvedAIAvatar.Emoji -> {
            if (!physical) {
                Box(slot, contentAlignment = Alignment.Center) {
                    Text(
                        text = step.emoji,
                        maxLines = 1,
                        overflow = TextOverflow.Clip,
                        autoSize = TextAutoSize.StepBased(
                            minFontSize = 8.sp,
                            maxFontSize = 18.sp,
                            stepSize = 1.sp,
                        ),
                        lineHeight = 1.em,
                    )
                }
                return
            }
            val face = LocalFinishes.current
            Box(
                slot.keySurface(
                    MaterialTheme.colorScheme.surfaceBright,
                    RoundedCornerShape(4.5.dp),
                    pressed = false,
                    surface = face.control,
                ),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = step.emoji,
                    maxLines = 1,
                    overflow = TextOverflow.Clip,
                    autoSize = TextAutoSize.StepBased(
                        minFontSize = 8.sp,
                        maxFontSize = 16.sp,
                        stepSize = 1.sp,
                    ),
                    lineHeight = 1.em,
                )
            }
            return
        }

        else -> {
            val path = (step as? ResolvedAIAvatar.BuiltinIcon)?.assetFileName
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
            if (!physical) {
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
    }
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
