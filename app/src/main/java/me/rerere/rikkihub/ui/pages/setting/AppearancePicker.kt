package me.rerere.rikkihub.ui.pages.setting

import me.rerere.rikkihub.data.datastore.SettingsWriteFailure
import android.content.ActivityNotFoundException
import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import android.graphics.Matrix
import android.net.Uri
import android.util.Base64
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Tick02
import me.rerere.rikkihub.R
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.keySurface
import me.rerere.rikkihub.ui.theme.AppIcon
import me.rerere.rikkihub.ui.theme.Glyph
import me.rerere.rikkihub.ui.theme.GlyphIcon
import me.rerere.rikkihub.ui.theme.Glyphs
import me.rerere.rikkihub.ui.theme.LocalAppearance
import me.rerere.rikkihub.ui.theme.LocalFinishes
import me.rerere.rikkihub.ui.theme.composerSurface
import me.rerere.rikkihub.ui.theme.decodeIcon

private data class IconPreview(val encoded: String, val image: ImageBitmap)

@Composable
internal fun IconPicker(vm: SettingVM, dismiss: () -> Unit) {
    val groups = remember {
        listOf(
            R.string.appearance_toolbar to Glyphs.tools,
            R.string.more_options to Glyphs.moreByLabel.values.toList(),
            R.string.appearance_actions to Glyphs.actions,
            R.string.menu to Glyphs.drawer,
            R.string.setting_page_assistant to Glyphs.assistant,
        ) + settingBlocks.map { block -> block.title to block.entries.map { it.icon } }
    }
    val replacements = LocalAppearance.current.replacements
    var selected by rememberSaveable { mutableStateOf(Glyphs.Photo.id) }
    val group = groups.firstOrNull { (_, icons) -> icons.any { it.id == selected } } ?: groups.first()
    val icon = group.second.firstOrNull { it.id == selected } ?: Glyphs.Photo
    var pending by remember { mutableStateOf<IconPreview?>(null) }
    var failure by remember { mutableStateOf<Int?>(null) }
    var loading by remember { mutableStateOf<Job?>(null) }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val resolver = LocalContext.current.contentResolver

    fun cancelPreview() {
        loading?.cancel()
        loading = null
        pending = null
        failure = null
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            cancelPreview()
            loading = scope.launch {
                try {
                    val result = withContext(Dispatchers.IO) { readIcon(resolver, uri) }
                    if (loading === coroutineContext[Job]) pending = result
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    if (loading === coroutineContext[Job]) failure = R.string.appearance_bad_image
                } finally {
                    if (loading === coroutineContext[Job]) loading = null
                }
            }
        }
    }

    fun save(image: String?) {
        saving = true
        failure = null
        val commit = vm.updateIcon(icon.id, image)
        scope.launch {
            try {
                commit.await()
                pending = null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                failure = (SettingsWriteFailure.of(e) ?: SettingsWriteFailure.UNAVAILABLE).message
            } finally {
                saving = false
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = dismiss,
        sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)),
    ) {
        Column(Modifier.padding(horizontal = 12.dp)) {
            Column(
                Modifier.fillMaxWidth().composerSurface(MaterialTheme.shapes.medium).padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    IconSample(icon, size = 36.dp, preview = pending)
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(group.first), style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(stringResource(icon.label), style = MaterialTheme.typography.titleSmall)
                    }
                    if (loading != null || saving) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                }
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
                ) {
                    val candidate = pending
                    if (candidate != null || loading != null) {
                        TextButton(onClick = ::cancelPreview, enabled = !saving) { Text(stringResource(R.string.cancel)) }
                        if (candidate != null) Button(onClick = { save(candidate.encoded) }, enabled = !saving) {
                            Text(stringResource(R.string.confirm))
                        }
                    } else {
                        if (icon.id in replacements) TextButton(onClick = { save(null) }, enabled = !saving) {
                            Text(stringResource(R.string.appearance_restore))
                        }
                        Button(onClick = {
                            try {
                                picker.launch("image/*")
                            } catch (_: ActivityNotFoundException) {
                                failure = R.string.appearance_bad_image
                            }
                        }, enabled = !saving) { Text(stringResource(R.string.appearance_replace)) }
                    }
                }
                failure?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
            val scale = LocalDensity.current.fontScale
            BoxWithConstraints(Modifier.weight(1f, fill = false)) {
                val columns = (maxWidth / (146.dp * scale.coerceAtLeast(1f))).toInt().coerceIn(1, 4)
                LazyVerticalGrid(columns = GridCells.Fixed(columns)) {
                    groups.forEach { (title, icons) ->
                        item(span = { GridItemSpan(maxLineSpan) }) {
                            Text(stringResource(title), Modifier.padding(start = 8.dp, top = 12.dp, bottom = 4.dp),
                                color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
                        }
                        items(icons, key = { it.id }) { glyph ->
                            val active = glyph == icon
                            Row(
                                Modifier.clip(MaterialTheme.shapes.small)
                                    .background(if (active) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
                                    .selectable(active, enabled = !saving, role = Role.RadioButton) {
                                        if (!active) {
                                            cancelPreview()
                                            selected = glyph.id
                                        }
                                    }
                                    .heightIn(min = 46.dp).padding(horizontal = 6.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                IconSample(glyph, size = 25.dp)
                                Text(
                                    stringResource(glyph.label), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                                    color = if (active) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurface,
                                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                                )
                                if (glyph.id in replacements) {
                                    AppIcon(HugeIcons.Tick02, stringResource(R.string.appearance_custom),
                                        Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun IconSample(icon: Glyph, size: Dp, preview: IconPreview? = null) {
    val face = LocalFinishes.current
    val send = icon == Glyphs.Send
    val base = if (send) Modifier.keySurface(face.action, CircleShape, pressed = false) else Modifier
    val glyphSize = if (send) size * .62f else size
    Box(Modifier.size(size).then(base), contentAlignment = Alignment.Center) {
        if (preview != null) Image(preview.image, null, Modifier.size(glyphSize))
        else GlyphIcon(icon, null, size = glyphSize, tint = if (send) face.actionInk else MaterialTheme.colorScheme.onSurface)
    }
}

private fun readIcon(resolver: ContentResolver, uri: Uri): IconPreview {
    require(uri.scheme == ContentResolver.SCHEME_CONTENT)
    val bytes = requireNotNull(resolver.openInputStream(uri)).use { input ->
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            require(output.size() + count <= 4 * 1024 * 1024)
            output.write(buffer, 0, count)
        }
        output.toByteArray()
    }
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    require(options.outMimeType in setOf("image/png", "image/webp", "image/jpeg"))
    require(options.outWidth in 1..8192 && options.outHeight in 1..8192)
    options.inJustDecodeBounds = false
    options.inPreferredConfig = Bitmap.Config.ARGB_8888
    options.inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
    options.inSampleSize = Integer.highestOneBit((maxOf(options.outWidth, options.outHeight) / 120).coerceAtLeast(1))
    val raw = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options))
    val exif = ExifInterface(bytes.inputStream())
    val transform = Matrix().apply {
        val scale = (120f / maxOf(raw.width, raw.height)).coerceAtMost(1f)
        setScale(if (exif.isFlipped) -scale else scale, scale)
        postRotate(exif.rotationDegrees.toFloat())
    }
    val image = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, transform, true)
    val output = ByteArrayOutputStream()
    require(image.compress(Bitmap.CompressFormat.PNG, 100, output))
    val encoded = Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP)
    return IconPreview(encoded, requireNotNull(decodeIcon(encoded)))
}
