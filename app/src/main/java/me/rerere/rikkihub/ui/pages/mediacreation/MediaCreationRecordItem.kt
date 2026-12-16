package me.rerere.rikkihub.ui.pages.mediacreation

import android.util.Log
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.ButtonDefaults
import me.rerere.rikkihub.ui.components.ui.Card
import androidx.compose.material3.ContainedLoadingIndicator
import me.rerere.rikkihub.ui.components.ui.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import me.rerere.rikkihub.ui.components.ui.FilledTonalButton
import me.rerere.rikkihub.ui.components.ui.FilledTonalIconButton
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.BuildConfig
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.Download01
import me.rerere.hugeicons.stroke.ImageAdd01
import me.rerere.hugeicons.stroke.ImageToVideo
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.hugeicons.stroke.Refresh
import me.rerere.hugeicons.stroke.Share01
import me.rerere.hugeicons.stroke.Tick02
import me.rerere.hugeicons.stroke.Video01
import me.rerere.mediagen.model.ImageRole
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.model.MediaCreationAsset
import me.rerere.rikkihub.data.model.MediaCreationAssetType
import me.rerere.rikkihub.data.model.MediaCreationNode
import me.rerere.rikkihub.data.model.MediaCreationOutput
import me.rerere.rikkihub.data.model.MediaCreationRecord
import me.rerere.rikkihub.data.model.MediaCreationStatus
import me.rerere.rikkihub.ui.components.ui.ImagePreviewDialog
import me.rerere.rikkihub.ui.components.ui.VideoPlayerDialog
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.theme.CustomColors
import me.rerere.rikkihub.utils.toMessageTimeString
import me.rerere.rikkihub.utils.writeClipboardText
import me.rerere.rikkihub.ui.components.ui.RikkaConfirmDialog
import me.rerere.rikkihub.ui.components.ui.Tooltip
import java.io.File
import java.time.Duration
import java.time.Instant
import java.time.ZoneId

/** 正在全屏查看的文件。 */
private data class MediaPreview(val file: File, val isVideo: Boolean)

@Composable
internal fun MediaRecordSummary(
    node: MediaCreationNode,
    focused: Boolean,
    editing: Boolean,
    selected: Boolean?,
    vm: MediaCreationVM,
    onPreview: () -> Unit,
) {
    val record = node.record
    val haptic = LocalHapticFeedback.current
    val active = selected ?: focused
    val shape = MaterialTheme.shapes.medium
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth().testTag("media_record_${node.id}").clip(shape)
            .background(if (active) colors.primary.copy(alpha = .10f) else Color.Transparent)
            .then(if (active) Modifier.border(1.dp, colors.primary.copy(alpha = .6f), shape) else Modifier)
            .semantics { this.selected = active }
            .combinedClickable(
                onClick = {
                    onPreview()
                    if (selected != null) vm.toggleSelection(node.id)
                },
                onLongClick = if (selected == null) ({
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    onPreview()
                    vm.startSelection(node.id)
                }) else null,
            )
            .padding(10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        record.outputs.firstOrNull()?.let { output ->
            MediaThumbnail(
                file = vm.resolve(output.path),
                isVideo = output.isVideo,
                poster = output.posterPath?.let(vm::resolve),
                modifier = Modifier.size(50.dp).clip(MaterialTheme.shapes.small),
                playIconSize = 12.dp,
            )
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = record.prompt.ifBlank { record.modelId },
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                style = if (focused) MaterialTheme.typography.titleSmall else MaterialTheme.typography.bodyMedium,
            )
            val version = if (node.versionCount > 1) "${node.versionIndex + 1}/${node.versionCount}" else null
            val count = if (record.outputs.size > 1) {
                stringResource(
                    if (record.outputs.first().isVideo) R.string.media_creation_page_summary_video_count
                    else R.string.media_creation_page_summary_image_count,
                    record.outputs.size,
                )
            } else null
            Text(
                text = listOfNotNull(
                    if (editing) stringResource(R.string.media_creation_page_editing_hint) else record.status.label,
                    version, count,
                ).joinToString(" · "),
                style = MaterialTheme.typography.labelMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                color = if (record.status == MediaCreationStatus.FAILED) colors.error else colors.onSurfaceVariant,
            )
        }
        if (selected != null) SelectionMark(selected)
    }
}

/**
 * 时间线上的一项，显示它当前选中的版本：上面是这次生成的输入，下面是进度或产出，
 * 最后一行是可以对它做的操作，有多个版本时右下角可以切换。
 *
 * [editing] 表示输入区正在修改这一项。[selected] 非空时处在多选状态，点按整张卡片切换选中，里面的操作不响应；
 * 不在多选状态时长按卡片进入多选。
 */
@Composable
internal fun MediaCreationRecordItem(
    node: MediaCreationNode,
    editing: Boolean,
    selected: Boolean?,
    vm: MediaCreationVM,
    modifier: Modifier = Modifier,
    previewHeight: Dp? = null,
) {
    val record = node.record
    var preview by remember(record.id) { mutableStateOf<MediaPreview?>(null) }
    val haptic = LocalHapticFeedback.current
    var lastPreview by remember(record.id) { mutableStateOf<BitmapPainter?>(null) }
    if (record.params.image26?.partialImages != null) {
        LaunchedEffect(record.id, record.status.isActive) {
            if (record.status.isActive) {
                lastPreview = null
                vm.observePreview(record.id).collect { bitmap ->
                    if (bitmap != null) lastPreview = BitmapPainter(bitmap.asImageBitmap())
                }
            } else if (record.status != MediaCreationStatus.SUCCEEDED) {
                lastPreview = null
            }
        }
    }

    Card(
        modifier = modifier
            .fillMaxWidth()
            .then(
                if (selected == null) {
                    // 里面的按钮、预览自己处理点按，只有点在空白处的长按会落到这里
                    Modifier.pointerInput(node.id) {
                        detectTapGestures(
                            onLongPress = {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                vm.startSelection(node.id)
                            },
                        )
                    }
                } else {
                    Modifier
                }
            ),
        shape = MaterialTheme.shapes.medium,
        colors = CustomColors.cardColors,
        border = if (selected ?: editing) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null,
    ) {
        Box {
            Column(
                modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 12.dp, bottom = 4.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                RecordInput(
                    record = record,
                    resolve = vm::resolve,
                    onPreview = { preview = it },
                )
                when {
                    record.status.isActive -> RecordProgress(record, lastPreview, previewHeight)
                    record.status == MediaCreationStatus.SUCCEEDED -> RecordOutputs(
                        record = record,
                        lastPreview = lastPreview,
                        previewHeight = previewHeight,
                        onLoaded = { lastPreview = null },
                        vm = vm,
                        onPreview = { preview = it },
                    )

                    else -> RecordFailure(record)
                }
                RecordActions(node = node, vm = vm)
            }
            if (selected != null) {
                // 盖在内容上面，接住所有点按
                Box(
                    modifier = Modifier
                        .matchParentSize()
                        .toggleable(value = selected, onValueChange = { vm.toggleSelection(node.id) }),
                ) {
                    SelectionMark(
                        selected = selected,
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(12.dp),
                    )
                }
            }
        }
    }

    preview?.let { target ->
        if (target.isVideo) {
            VideoPlayerDialog(file = target.file, onDismissRequest = { preview = null })
        } else {
            ImagePreviewDialog(images = listOf(target.file.absolutePath), onDismissRequest = { preview = null })
        }
    }
}

/** 多选时卡片角上的勾选标记。 */
@Composable
private fun SelectionMark(selected: Boolean, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .size(24.dp)
            .clip(CircleShape)
            .then(
                if (selected) {
                    Modifier.background(MaterialTheme.colorScheme.primary)
                } else {
                    Modifier
                        .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                        .border(2.dp, MaterialTheme.colorScheme.outline, CircleShape)
                }
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (selected) {
            Icon(
                imageVector = HugeIcons.Tick02,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier.size(16.dp),
            )
        }
    }
}

@Composable
private fun RecordInput(
    record: MediaCreationRecord,
    resolve: (String) -> File,
    onPreview: (MediaPreview) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (record.inputs.isNotEmpty()) {
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                // 只有区分角色的输入才标注，纯参考图不需要说明
                val showRoles = record.inputs.any { it.type == MediaCreationAssetType.IMAGE && it.role != ImageRole.REFERENCE }
                record.inputs.forEach { asset ->
                    InputThumbnail(
                        asset = asset,
                        file = resolve(asset.path),
                        showRole = showRoles,
                        onPreview = onPreview,
                    )
                }
            }
        }
        if (record.prompt.isNotBlank()) {
            var expanded by remember { mutableStateOf(false) }
            Text(
                text = record.prompt,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = if (expanded) Int.MAX_VALUE else 4,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.clickable { expanded = !expanded },
            )
        }
        val time = remember(record.createAt) {
            record.createAt.atZone(ZoneId.systemDefault()).toLocalDateTime().toMessageTimeString()
        }
        val mode = if (record.inputs.any { it.isolateMask }) stringResource(R.string.media_image26_only) else null
        val usage = record.outputs.firstOrNull()?.requestTokens?.let {
            stringResource(R.string.media_image26_usage, it)
        }
        Text(
            text = (listOf(record.modelId) + record.params.summary(record.kind) + listOfNotNull(mode, usage, time))
                .joinToString(" · "),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun InputThumbnail(
    asset: MediaCreationAsset,
    file: File,
    showRole: Boolean,
    onPreview: (MediaPreview) -> Unit,
) {
    val isVideo = asset.type == MediaCreationAssetType.VIDEO
    Box(
        modifier = Modifier
            .size(48.dp)
            .clip(RoundedCornerShape(8.dp))
            .clickable { onPreview(MediaPreview(file, isVideo)) },
    ) {
        MediaThumbnail(
            file = file,
            isVideo = isVideo,
            modifier = Modifier.fillMaxSize(),
            playIconSize = 8.dp,
        )
        if (showRole && !isVideo) {
            Text(
                text = asset.role.label,
                style = MaterialTheme.typography.labelSmall,
                color = Color.White,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .background(Color.Black.copy(alpha = 0.5f))
                    .padding(vertical = 1.dp),
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun RecordProgress(record: MediaCreationRecord, preview: BitmapPainter?, previewHeight: Dp?) {
    if (preview != null) {
        val trace = remember(preview) {
            var drawn = false
            if (BuildConfig.DEBUG) Modifier.drawWithContent {
                drawContent()
                if (!drawn) {
                    Log.d("MediaCreationService", "Preview ${record.id} drawn")
                    drawn = true
                }
            } else Modifier
        }
        Image(
            painter = preview,
            contentDescription = stringResource(R.string.media_image26_preview),
            modifier = (if (previewHeight == null) {
                Modifier.sizeIn(maxWidth = SingleOutputMaxWidth, maxHeight = OutputMaxHeight)
            } else {
                Modifier.fillMaxWidth().height(previewHeight)
            }).clip(RoundedCornerShape(12.dp)).then(trace),
        )
    }
    // 当前阶段已经持续的时间
    val elapsed by produceState(initialValue = elapsedSeconds(record.updateAt), record.updateAt) {
        while (true) {
            value = elapsedSeconds(record.updateAt)
            delay(1000)
        }
    }
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        shape = MaterialTheme.shapes.small,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ContainedLoadingIndicator(modifier = Modifier.size(32.dp))
            Text(
                text = "${record.status.label}  %d:%02d".format(elapsed / 60, elapsed % 60),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

private fun elapsedSeconds(since: Instant): Long = Duration.between(since, Instant.now()).seconds.coerceAtLeast(0)

@Composable
private fun RecordFailure(record: MediaCreationRecord) {
    val cancelled = record.status == MediaCreationStatus.CANCELLED
    Surface(
        color = if (cancelled) {
            MaterialTheme.colorScheme.surfaceContainerHighest
        } else {
            MaterialTheme.colorScheme.errorContainer
        },
        contentColor = if (cancelled) {
            MaterialTheme.colorScheme.onSurfaceVariant
        } else {
            MaterialTheme.colorScheme.onErrorContainer
        },
        shape = MaterialTheme.shapes.small,
        modifier = Modifier.fillMaxWidth(),
    ) {
        SelectionContainer {
            Text(
                text = when {
                    !cancelled -> record.error ?: record.status.label
                    record.taskId != null -> stringResource(R.string.media_creation_page_cancelled_task_running)
                    else -> record.status.label
                },
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(12.dp),
            )
        }
    }
}

private val SingleOutputMaxWidth = 200.dp
private val OutputMaxHeight = 160.dp

// 多项产出时一行摆几格
private const val OUTPUT_COLUMNS = 3

@Composable
private fun RecordOutputs(
    record: MediaCreationRecord,
    lastPreview: BitmapPainter?,
    previewHeight: Dp?,
    onLoaded: () -> Unit,
    vm: MediaCreationVM,
    onPreview: (MediaPreview) -> Unit,
) {
    val outputs = record.outputs
    if (previewHeight != null && outputs.isNotEmpty()) {
        var selected by rememberSaveable(record.id) { mutableIntStateOf(0) }
        val index = selected.coerceAtMost(outputs.lastIndex)
        val output = outputs[index]
        key(output.path) {
            OutputTile(
                output = output,
                placeholder = lastPreview,
                onLoaded = onLoaded,
                vm = vm,
                onPreview = onPreview,
                previewHeight = previewHeight,
            )
        }
        if (outputs.size > 1) {
            Row(
                Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                outputs.forEachIndexed { i, item ->
                    val shape = MaterialTheme.shapes.small
                    val outline = if (i == index) Modifier.border(2.dp, MaterialTheme.colorScheme.primary, shape) else Modifier
                    MediaThumbnail(
                        file = vm.resolve(item.path),
                        isVideo = item.isVideo,
                        poster = item.posterPath?.let(vm::resolve),
                        playIconSize = 12.dp,
                        modifier = Modifier.size(54.dp).clip(shape).then(outline)
                            .semantics { this.selected = index == i }
                            .clickable(onClickLabel = "${i + 1}/${outputs.size}") { selected = i },
                    )
                }
            }
        }
    }
    if (outputs.size == 1) {
        if (previewHeight == null) {
            OutputTile(
                output = outputs.single(),
                placeholder = lastPreview,
                onLoaded = onLoaded,
                vm = vm,
                onPreview = onPreview,
                modifier = Modifier.sizeIn(maxWidth = SingleOutputMaxWidth, maxHeight = OutputMaxHeight),
            )
        }
        val output = outputs.single()
        output.patchPath?.let { patch ->
            val original = record.inputs.first { it.role == ImageRole.REFERENCE }
            val warning = when {
                patch == output.path -> R.string.media_image26_unmerged
                output.selectionCleared -> R.string.media_image26_cleared
                else -> null
            }
            if (warning != null) {
                Text(stringResource(warning), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ActionChip(stringResource(R.string.media_image26_original), HugeIcons.ImageAdd01) {
                    onPreview(MediaPreview(vm.resolve(original.path), false))
                }
                if (patch != output.path) {
                    ActionChip(stringResource(R.string.media_image26_patch), HugeIcons.ImageAdd01) {
                        onPreview(MediaPreview(vm.resolve(patch), false))
                    }
                }
            }
        }
    } else if (previewHeight == null) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            outputs.chunked(OUTPUT_COLUMNS).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    row.forEach { output ->
                        // 每格宽度固定，太高的竖图在格子里按高度上限缩小
                        Box(modifier = Modifier.weight(1f)) {
                            OutputTile(
                                output = output,
                                vm = vm,
                                onPreview = onPreview,
                                modifier = Modifier.heightIn(max = OutputMaxHeight),
                            )
                        }
                    }
                    // 没摆满的一行用空格占位，每格宽度保持一致
                    repeat(OUTPUT_COLUMNS - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}

private fun MediaCreationOutput.aspectRatio(): Float {
    val width = width ?: return 1f
    val height = height ?: return 1f
    if (width <= 0 || height <= 0) return 1f
    return (width.toFloat() / height).coerceIn(0.5f, 2.4f)
}

@Composable
private fun OutputTile(
    output: MediaCreationOutput,
    vm: MediaCreationVM,
    onPreview: (MediaPreview) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: BitmapPainter? = null,
    onLoaded: (() -> Unit)? = null,
    previewHeight: Dp? = null,
) {
    val file = remember(output.path) { vm.resolve(output.path) }
    Box(
        modifier = modifier
            .then(if (previewHeight == null) Modifier.aspectRatio(output.aspectRatio())
                else Modifier.fillMaxWidth().height(previewHeight).testTag("media_selected_output"))
            .clip(RoundedCornerShape(12.dp))
            .clickable { onPreview(MediaPreview(file, output.isVideo)) },
    ) {
        MediaThumbnail(
            file = file,
            isVideo = output.isVideo,
            poster = output.posterPath?.let(vm::resolve),
            placeholder = placeholder,
            contentScale = if (previewHeight == null) ContentScale.Crop else ContentScale.Fit,
            onLoaded = onLoaded,
            modifier = Modifier.fillMaxSize(),
        )
        output.durationSeconds?.takeIf { output.isVideo }?.let { duration ->
            Text(
                text = "%d:%02d".format(duration.toInt() / 60, duration.toInt() % 60),
                style = MaterialTheme.typography.labelSmall,
                color = Color.White,
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(8.dp)
                    .background(Color.Black.copy(alpha = 0.5f), RoundedCornerShape(4.dp))
                    .padding(horizontal = 4.dp, vertical = 1.dp),
            )
        }
        OutputMenu(
            output = output,
            file = file,
            vm = vm,
            modifier = Modifier.align(Alignment.TopEnd),
            showSave = previewHeight != null,
        )
    }
}

/** 单项产出的操作：放回输入区、保存、分享。 */
@Composable
private fun OutputMenu(
    output: MediaCreationOutput,
    file: File,
    vm: MediaCreationVM,
    modifier: Modifier = Modifier,
    showSave: Boolean = false,
) {
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    var expanded by remember { mutableStateOf(false) }

    fun save() {
        scope.launch {
            runCatching { saveMediaToGallery(context, file, output.mimeType) }
                .onSuccess {
                    toaster.show(
                        context.getString(R.string.media_creation_page_saved_to_gallery),
                        type = ToastType.Success,
                    )
                }
                .onFailure {
                    toaster.show(
                        it.message ?: context.getString(R.string.media_creation_page_save_failed),
                        type = ToastType.Error,
                    )
                }
        }
    }

    @Composable
    fun MenuItem(text: String, icon: ImageVector, onClick: () -> Unit) {
        DropdownMenuItem(
            text = { Text(text) },
            leadingIcon = { Icon(icon, contentDescription = null) },
            onClick = {
                expanded = false
                onClick()
            },
        )
    }

    Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically) {
        if (showSave) {
            FilledTonalIconButton(onClick = ::save) {
                Icon(HugeIcons.Download01, stringResource(R.string.media_creation_page_save_to_gallery))
            }
        }
        Box(
            modifier = Modifier
                .padding(6.dp)
                .size(28.dp)
                .clip(CircleShape)
                .background(Color.Black.copy(alpha = 0.45f))
                .clickable { expanded = true },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = HugeIcons.MoreVertical,
                contentDescription = stringResource(R.string.more_options),
                tint = Color.White,
                modifier = Modifier.size(16.dp),
            )
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            if (output.isVideo) {
                MenuItem(stringResource(R.string.media_creation_page_continue_video_long), HugeIcons.Video01) {
                    vm.continueVideo(output)
                }
                MenuItem(stringResource(R.string.media_creation_page_use_as_reference_video), HugeIcons.ImageAdd01) {
                    vm.useVideo(output)
                }
            } else {
                MenuItem(stringResource(R.string.media_creation_page_use_as_reference_image), HugeIcons.ImageAdd01) {
                    vm.useImage(output, ImageRole.REFERENCE)
                }
                MenuItem(stringResource(R.string.media_creation_page_use_as_first_frame), HugeIcons.ImageToVideo) {
                    vm.useImage(output, ImageRole.FIRST_FRAME)
                }
                MenuItem(stringResource(R.string.media_creation_page_use_as_last_frame), HugeIcons.ImageToVideo) {
                    vm.useImage(output, ImageRole.LAST_FRAME)
                }
            }
            MenuItem(stringResource(R.string.media_creation_page_save_to_gallery), HugeIcons.Download01, ::save)
            MenuItem(stringResource(R.string.share), HugeIcons.Share01) {
                runCatching { shareMedia(context, file, output.mimeType) }
                    .onFailure {
                        toaster.show(
                            it.message ?: context.getString(R.string.media_creation_page_share_failed),
                            type = ToastType.Error,
                        )
                    }
            }
        }
    }
}

@Composable
private fun RecordActions(
    node: MediaCreationNode,
    vm: MediaCreationVM,
) {
    val record = node.record
    val hasVersions = node.versionCount > 1
    val context = LocalContext.current
    val toaster = LocalToaster.current
    var confirmCancel by remember(record.id) { mutableStateOf(false) }
    var confirmDelete by remember(record.id) { mutableStateOf(false) }

    // 右边的版本切换和左边的最后一行对齐
    Row(verticalAlignment = Alignment.Bottom) {
        // 放不下时换行，保证每个操作都看得见
        FlowRow(
            modifier = Modifier.weight(1f),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            when {
                record.status.isActive -> ActionChip(stringResource(R.string.cancel), HugeIcons.Cancel01) {
                    // 已经提交给服务端的任务撤不回来，先说明清楚
                    if (record.taskId != null) confirmCancel = true else vm.cancel(record)
                }

                record.status == MediaCreationStatus.SUCCEEDED -> {
                    // 只有一项产出时把最常用的去向直接摆出来，多项产出走各自的菜单
                    record.outputs.singleOrNull()?.let { output ->
                        if (output.isVideo) {
                            ActionChip(
                                stringResource(R.string.media_creation_page_continue_video),
                                HugeIcons.Video01,
                            ) { vm.continueVideo(output) }
                        } else {
                            ActionChip(
                                stringResource(R.string.media_creation_page_use_as_reference),
                                HugeIcons.ImageAdd01,
                            ) { vm.useImage(output, ImageRole.REFERENCE) }
                            ActionChip(
                                stringResource(R.string.media_creation_page_make_video),
                                HugeIcons.ImageToVideo,
                            ) { vm.useImage(output, ImageRole.FIRST_FRAME) }
                        }
                    }
                    ActionChip(stringResource(R.string.media_creation_page_rerun), HugeIcons.Refresh) {
                        vm.rerun(record)
                    }
                }

                else -> {
                    ActionChip(
                        text = stringResource(
                            if (record.taskId != null) {
                                R.string.media_creation_page_resume
                            } else {
                                R.string.media_creation_page_retry
                            }
                        ),
                        icon = HugeIcons.Refresh,
                    ) { vm.retry(record) }
                    // 服务端的任务可能已经取不回来了（被清掉、结果地址失效），而这一点客户端判断不了：
                    // 留一个不依赖旧任务的出口，另起一个版本重新提交
                    if (record.taskId != null) {
                        ActionChip(stringResource(R.string.media_creation_page_rerun), HugeIcons.Refresh) {
                            vm.rerun(record)
                        }
                    }
                }
            }
            ActionChip(stringResource(R.string.media_creation_page_edit), HugeIcons.PencilEdit01) {
                vm.editFrom(record)
            }
            // 次要操作只放图标，跟在后面一起换行，不再收进弹出菜单
            if (record.prompt.isNotBlank()) {
                ActionIcon(stringResource(R.string.media_creation_page_copy_prompt), HugeIcons.Copy01) {
                    context.writeClipboardText(record.prompt)
                    toaster.show(
                        context.getString(R.string.media_creation_page_prompt_copied),
                        type = ToastType.Success,
                    )
                }
            }
            ActionIcon(
                text = stringResource(
                    if (hasVersions) R.string.media_creation_page_delete_version else R.string.delete
                ),
                icon = HugeIcons.Delete01,
                destructive = true,
            ) { confirmDelete = true }
        }
        if (hasVersions) {
            VersionSwitcher(node = node, onSwitch = { vm.switchVersion(node, it) })
        }
    }

    RikkaConfirmDialog(
        show = confirmCancel,
        title = stringResource(R.string.media_creation_page_stop_waiting_title),
        confirmText = stringResource(R.string.media_creation_page_stop_waiting),
        dismissText = stringResource(R.string.media_creation_page_keep_waiting),
        onConfirm = {
            confirmCancel = false
            vm.cancel(record)
        },
        onDismiss = { confirmCancel = false },
    ) {
        Text(stringResource(R.string.media_creation_page_stop_waiting_text))
    }

    RikkaConfirmDialog(
        show = confirmDelete,
        title = stringResource(R.string.confirm_delete),
        confirmText = stringResource(R.string.delete),
        dismissText = stringResource(R.string.cancel),
        onConfirm = {
            confirmDelete = false
            vm.delete(record)
        },
        onDismiss = { confirmDelete = false },
    ) {
        val active = record.status.isActive
        Text(
            when {
                hasVersions && active -> stringResource(
                    R.string.media_creation_page_delete_version_active_text,
                    node.versionCount - 1,
                )

                hasVersions -> stringResource(
                    R.string.media_creation_page_delete_version_text,
                    node.versionCount - 1,
                )

                active -> stringResource(R.string.media_creation_page_delete_record_active_text)
                else -> stringResource(R.string.media_creation_page_delete_record_text)
            }
        )
    }
}

/** 在一项的各个版本之间切换。 */
@Composable
private fun VersionSwitcher(
    node: MediaCreationNode,
    onSwitch: (offset: Int) -> Unit,
) {
    val color = MaterialTheme.colorScheme.onSurfaceVariant

    @Composable
    fun Arrow(icon: ImageVector, description: String, offset: Int) {
        val enabled = node.versionIndex + offset in 0 until node.versionCount
        Icon(
            imageVector = icon,
            contentDescription = description,
            tint = color,
            modifier = Modifier
                .clip(CircleShape)
                .alpha(if (enabled) 1f else 0.5f)
                .clickable(enabled = enabled) { onSwitch(offset) }
                .padding(8.dp)
                .size(16.dp),
        )
    }

    Row(
        // 和左边的操作按钮同高
        modifier = Modifier.heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Arrow(HugeIcons.ArrowLeft01, stringResource(R.string.media_creation_page_previous_version), offset = -1)
        Text(
            text = "${node.versionIndex + 1}/${node.versionCount}",
            style = MaterialTheme.typography.bodySmall,
            color = color,
        )
        Arrow(HugeIcons.ArrowRight01, stringResource(R.string.media_creation_page_next_version), offset = 1)
    }
}

@Composable
private fun ActionChip(text: String, icon: ImageVector, onClick: () -> Unit) {
    val height = ButtonDefaults.ExtraSmallContainerHeight
    FilledTonalButton(
        onClick = onClick,
        modifier = Modifier.heightIn(min = height),
        colors = ButtonDefaults.filledTonalButtonColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
        contentPadding = ButtonDefaults.contentPaddingFor(height, hasStartIcon = true)
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(ButtonDefaults.iconSizeFor(height)))
        Spacer(Modifier.width(ButtonDefaults.iconSpacingFor(height)))
        Text(text = text, style = ButtonDefaults.textStyleFor(height))
    }
}

/** 只有图标的操作，长按显示名称。 */
@Composable
private fun ActionIcon(
    text: String,
    icon: ImageVector,
    destructive: Boolean = false,
    onClick: () -> Unit,
) {
    // 尺寸写死后最小点击区撑不开，按钮只占 32dp 高；外面补到和 ActionChip 一样的 48dp，居中才对得齐
    Box(modifier = Modifier.heightIn(min = 48.dp), contentAlignment = Alignment.Center) {
        Tooltip(tooltip = { Text(text) }) {
            FilledTonalIconButton(
                onClick = onClick,
                modifier = Modifier.size(
                    IconButtonDefaults.extraSmallContainerSize(IconButtonDefaults.IconButtonWidthOption.Wide)
                ),
                colors = IconButtonDefaults.filledTonalIconButtonColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                    contentColor = if (destructive) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                ),
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = text,
                    modifier = Modifier.size(IconButtonDefaults.extraSmallIconSize),
                )
            }
        }
    }
}
