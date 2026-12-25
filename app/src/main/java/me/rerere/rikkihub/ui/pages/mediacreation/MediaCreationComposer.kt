package me.rerere.rikkihub.ui.pages.mediacreation

import androidx.compose.foundation.layout.PaddingValues
import me.rerere.rikkihub.ui.theme.composerSurface
import me.rerere.rikkihub.ui.theme.dockedComposerTopSeam
import me.rerere.rikkihub.ui.components.ui.ChoiceButton
import me.rerere.rikkihub.ui.components.ui.ConnectedChoiceButtons
import me.rerere.rikkihub.ui.components.ui.ConnectedChoiceLabel
import me.rerere.rikkihub.ui.theme.LocalDesign
import me.rerere.rikkihub.ui.theme.GlyphIcon
import me.rerere.rikkihub.ui.theme.Glyphs
import me.rerere.rikkihub.ui.theme.amoledOutlineBorder
import me.rerere.rikkihub.ui.components.ui.Button
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.unit.sp
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import me.rerere.rikkihub.ui.components.ui.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import me.rerere.rikkihub.ui.components.ui.FilledTonalButton
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Eraser
import me.rerere.hugeicons.stroke.Image02
import me.rerere.hugeicons.stroke.PaintBoard
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.hugeicons.stroke.SlidersHorizontal
import me.rerere.hugeicons.stroke.Tick02
import me.rerere.hugeicons.stroke.Video01
import me.rerere.mediagen.model.ImageRole
import me.rerere.mediagen.model.MediaGenerationModel
import me.rerere.mediagen.model.MediaKind
import me.rerere.mediagen.provider.MediaGenerationCapabilities
import me.rerere.mediagen.provider.MediaGenerationParameter
import me.rerere.mediagen.provider.MediaGenerationProviderSetting
import me.rerere.mediagen.provider.capabilities
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.files.MediaCreationFiles
import me.rerere.rikkihub.data.model.MediaCreationAsset
import me.rerere.rikkihub.data.model.adaptTo
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.rikkihub.data.model.MediaCreationAssetType
import me.rerere.rikkihub.data.model.MediaCreationDraft
import me.rerere.rikkihub.data.model.MediaCreationOutput
import me.rerere.rikkihub.data.model.MediaCreationParams
import me.rerere.rikkihub.data.model.canSubmit
import me.rerere.rikkihub.data.model.mixesFramesWithReferences
import me.rerere.rikkihub.data.model.supportedBy
import me.rerere.rikkihub.data.model.withRequired
import me.rerere.rikkihub.ui.components.ai.PickerHeader
import me.rerere.rikkihub.ui.components.ui.FormItem
import me.rerere.rikkihub.ui.components.ui.RikkaConfirmDialog
import me.rerere.rikkihub.ui.components.ui.Tooltip
import me.rerere.rikkihub.ui.components.sketch.SketchDialog
import me.rerere.rikkihub.ui.components.ui.AutoAIIcon
import me.rerere.rikkihub.ui.components.ui.Tag
import me.rerere.rikkihub.ui.pages.setting.components.label
import me.rerere.rikkihub.ui.pages.setting.components.typeName
import java.io.File
import kotlin.uuid.Uuid

private const val MAX_PICKED_IMAGES = 8

/**
 * 页面底部的输入区：素材、提示词，以及模型和参数的选择。
 */
@Composable
internal fun MediaCreationComposer(
    vm: MediaCreationVM,
    draft: MediaCreationDraft,
    selection: MediaCreationModelSelection?,
    providers: List<MediaGenerationProviderSetting>,
    recentOutputs: List<MediaCreationRecentOutput>,
    uploadConfigured: Boolean,
    onOpenMediaSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var showModels by remember { mutableStateOf(false) }
    var showParams by remember { mutableStateOf(false) }
    var clearing by remember(vm) { mutableStateOf<MediaCreationDraft?>(null) }

    // 正在为哪个角色挑选素材，非空时显示素材选择面板
    var pickingRole by rememberSaveable { mutableStateOf<ImageRole?>(null) }

    // 系统相册返回时面板已经关闭，这里记住选中的文件该放进哪个角色
    var importRole by rememberSaveable { mutableStateOf(ImageRole.REFERENCE) }

    // 非空时显示画板
    var sketching by remember { mutableStateOf<SketchRequest?>(null) }
    val imagesPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(MAX_PICKED_IMAGES)
    ) { uris ->
        vm.importAssets(uris, MediaCreationAssetType.IMAGE, importRole)
    }
    val imagePicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        vm.importAssets(listOfNotNull(uri), MediaCreationAssetType.IMAGE, importRole)
    }
    val videoPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        vm.importAssets(listOfNotNull(uri), MediaCreationAssetType.VIDEO, ImageRole.REFERENCE)
    }

    val capabilities = selection?.capabilities
    val hasContent = vm.promptState.text.isNotEmpty() || draft.assets.isNotEmpty()
    // 与 draft.assets 逐项对应；当前模型用不上的为 null，留在输入区但不发送
    val adapted = capabilities?.let { draft.assets.adaptTo(it) }.orEmpty()
    val active = adapted.filterNotNull()
    val layer = active.firstOrNull { it.role.isEditLayer }
    val source = active.firstOrNull { it.role == ImageRole.REFERENCE }
    val layerError = when {
        layer == null -> null
        source == null || layer.sourcePath != source.path -> R.string.media_image26_rebind
        layer.isolateMask && (active.size != 2 || (draft.params.count ?: 1) != 1 ||
            draft.params.image26?.format !in listOf(null, "png", "webp")) -> R.string.media_image26_local_requirements
        else -> null
    }
    val canSubmit = capabilities != null && !vm.preparingImages && layerError == null &&
        draft.copy(prompt = vm.promptState.text.toString()).canSubmit(capabilities)

    // 分槽位（首帧、尾帧）的模型一直显示素材行，槽位本身就是提示；只有参考素材的模型没放素材时把这一行
    // 收起来，从输入框左边的加号添加
    val hasFrameSlots = capabilities != null && capabilities.frameRoles.isNotEmpty()
    val showAssets = capabilities != null && capabilities.acceptsAssets &&
        (hasFrameSlots || draft.assets.isNotEmpty())
    val showAddButton = capabilities != null && capabilities.acceptsAssets && !hasFrameSlots

    val inset = LocalDesign.current.composerInset
    val shape = if (inset == 0.dp) RectangleShape else MaterialTheme.shapes.medium
    Surface(
        modifier = modifier
            .windowInsetsPadding(
                if (inset == 0.dp) WindowInsets.ime.only(WindowInsetsSides.Bottom)
                else WindowInsets.ime.union(WindowInsets.navigationBars).only(WindowInsetsSides.Bottom)
            )
            .padding(horizontal = inset)
            .padding(bottom = if (inset == 0.dp) 0.dp else 4.dp)
            .fillMaxWidth()
            .composerSurface(shape)
            .then(if (inset == 0.dp) Modifier.dockedComposerTopSeam() else Modifier),
        color = Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onSurface,
        shape = shape,
        border = if (inset == 0.dp) null else amoledOutlineBorder(),
    ) {
        Column(
            modifier = Modifier
                .then(
                    if (inset == 0.dp) {
                        Modifier.windowInsetsPadding(
                            WindowInsets.navigationBars.exclude(WindowInsets.ime).only(WindowInsetsSides.Bottom)
                        )
                    } else Modifier
                )
                .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            if (draft.editingNodeId != null) {
                EditingBar(
                    onStop = vm::stopEditing,
                    modifier = Modifier.padding(start = 8.dp, end = 4.dp, top = 6.dp),
                )
            }
            AnimatedVisibility(visible = showAssets) {
                if (capabilities != null) {
                    AssetRow(
                        assets = draft.assets,
                        adapted = adapted,
                        capabilities = capabilities,
                        resolve = vm::resolve,
                        onPick = { pickingRole = it },
                        onRemove = vm::removeAsset,
                        onSetRole = vm::setAssetRole,
                        onToggleIsolation = vm::toggleMaskIsolation,
                        onDraw = { asset, role -> sketching = SketchRequest(role, asset) },
                        gif = draft.params.image26?.format == "gif",
                        modifier = Modifier.padding(start = 8.dp, end = 8.dp, top = 8.dp),
                    )
                }
            }
            if (capabilities != null && capabilities.acceptsAssets) {
                val paused = draft.assets.size - active.size
                if (paused > 0) {
                    Text(
                        text = stringResource(R.string.media_creation_page_assets_paused, paused),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 8.dp, end = 8.dp, top = 4.dp),
                    )
                }
                if (layerError != null || layer?.isolateMask == true) {
                    Text(
                        text = stringResource(layerError ?: R.string.media_image26_local_hint),
                        style = MaterialTheme.typography.labelSmall,
                        color = if (layerError == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(start = 8.dp, end = 8.dp, top = 4.dp),
                    )
                }
                if (active.mixesFramesWithReferences(capabilities)) {
                    Text(
                        text = stringResource(R.string.media_creation_page_frames_with_references),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(start = 8.dp, end = 8.dp, top = 4.dp),
                    )
                }
                if (capabilities.requiresRemoteInputs && active.isNotEmpty() && !uploadConfigured) {
                    Text(
                        text = stringResource(R.string.media_creation_page_upload_not_configured_hint),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier
                            .padding(start = 8.dp, end = 8.dp, top = 4.dp)
                            .clickable(onClick = onOpenMediaSettings),
                    )
                }
            }

            TextField(
                state = vm.promptState,
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text(stringResource(R.string.media_creation_page_prompt_placeholder)) },
                lineLimits = TextFieldLineLimits.MultiLine(minHeightInLines = 1, maxHeightInLines = 5),
                shape = MaterialTheme.shapes.small,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                textStyle = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp),
                colors = TextFieldDefaults.colors(
                    focusedContainerColor = Color.Transparent,
                    unfocusedContainerColor = Color.Transparent,
                    focusedIndicatorColor = Color.Transparent,
                    unfocusedIndicatorColor = Color.Transparent,
                ),
                leadingIcon = if (showAddButton) {
                    {
                        IconButton(onClick = { pickingRole = ImageRole.REFERENCE }) {
                            GlyphIcon(Glyphs.AddReference, size = 25.dp)
                        }
                    }
                } else null,
            )

            Row(
                modifier = Modifier.padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ModelButton(model = selection?.model, onClick = { showModels = true })
                    if (selection != null && capabilities != null && capabilities.parameters.isNotEmpty()) {
                        val summary = draft.params
                            .withRequired(capabilities, selection.provider.presets(selection.model.kind).defaults)
                            .summary(selection.model.kind)
                        ComposerChip(
                            icon = HugeIcons.SlidersHorizontal,
                            text = summary.take(3).joinToString(" · ")
                                .ifEmpty { stringResource(R.string.media_creation_page_params) },
                            onClick = { showParams = true },
                            modifier = Modifier.weight(1f, fill = false),
                        )
                    }
                }
                if (hasContent) {
                    IconButton(onClick = { clearing = draft.copy(prompt = vm.promptState.text.toString()) }) {
                        Icon(
                            imageVector = HugeIcons.Eraser,
                            contentDescription = stringResource(R.string.media_creation_page_clear_input),
                        )
                    }
                }
                GenerateButton(enabled = canSubmit, onClick = vm::generate)
            }
        }
    }

    clearing?.let { original ->
        RikkaConfirmDialog(
            show = true,
            title = stringResource(R.string.media_creation_page_clear_input),
            confirmText = stringResource(R.string.media_creation_page_clear_input),
            dismissText = stringResource(R.string.cancel),
            onConfirm = {
                clearing = null
                if (vm.draft.value?.copy(prompt = vm.promptState.text.toString()) == original) vm.clearDraft()
            },
            onDismiss = { clearing = null },
        ) {
            Text(stringResource(R.string.media_creation_clear_draft_confirm))
        }
    }

    if (showModels) {
        ModelSheet(
            providers = providers,
            selectedModelId = draft.modelId,
            onSelect = { provider, model ->
                vm.selectModel(provider, model)
                showModels = false
            },
            onManage = {
                showModels = false
                onOpenMediaSettings()
            },
            onDismiss = { showModels = false },
        )
    }

    if (showParams && selection != null) {
        ParamsSheet(
            selection = selection,
            params = draft.params,
            hasMask = active.any { it.role == ImageRole.MASK },
            onParamsChange = vm::updateParams,
            onDismiss = { showParams = false },
        )
    }

    val role = pickingRole
    if (role != null && capabilities != null) {
        // 视频只能作为参考素材
        val acceptsVideo = capabilities.videoInput && role == ImageRole.REFERENCE
        AssetPickerSheet(
            role = role,
            acceptsVideo = acceptsVideo,
            recentOutputs = recentOutputs.filter { acceptsVideo || !it.output.isVideo },
            resolve = vm::resolve,
            onPickImages = {
                pickingRole = null
                importRole = role
                val request = PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                // 首帧和尾帧各只有一张
                if (role == ImageRole.REFERENCE) imagesPicker.launch(request) else imagePicker.launch(request)
            },
            onPickVideo = {
                pickingRole = null
                videoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
            },
            onSketch = {
                pickingRole = null
                sketching = SketchRequest(role = role)
            },
            onSelect = { output ->
                pickingRole = null
                if (output.isVideo) vm.useVideo(output) else vm.useImage(output, role)
            },
            onDismiss = { pickingRole = null },
        )
    }

    sketching?.let { request ->
        SketchDialog(
            image = request.asset?.let { vm.resolve(it.path).toUri() },
            overlayInstruction = when (request.role) {
                ImageRole.MASK -> stringResource(R.string.media_image26_draw_mask_hint)
                ImageRole.MARKUP -> stringResource(R.string.media_image26_draw_markup_hint)
                ImageRole.REFERENCE, ImageRole.FIRST_FRAME, ImageRole.LAST_FRAME -> null
            },
            // 白纸默认用参数里选的比例，画出来的首帧、参考图和要生成的画面对得上
            aspectRatio = when {
                selection == null || capabilities == null -> null
                capabilities.supportsImage26 -> draft.params.resolution
                    ?.takeIf { draft.params.image26Error() == null }
                    ?.let { parseAspectRatio(it.replace('x', ':')) }
                else -> draft.params
                    .withRequired(capabilities, selection.provider.presets(selection.model.kind).defaults)
                    .aspectRatio
                    ?.let(::parseAspectRatio)
            },
            onDismiss = { sketching = null },
            onConfirm = { result ->
                sketching = null
                vm.addSketch(result, request.role, source = request.asset)
            },
        )
    }
}

/**
 * 打开画板的一次请求：给 [role] 画一张新的，或者在已有的 [asset] 上画。
 */
private class SketchRequest(val role: ImageRole, val asset: MediaCreationAsset? = null)

/**
 * 输入区的内容是从时间线上的一条记录填回来的：生成的结果会成为它的新版本。退出后内容保留，生成时另起一条。
 */
@Composable
private fun EditingBar(onStop: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = HugeIcons.PencilEdit01,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(14.dp),
        )
        Text(
            text = stringResource(R.string.media_creation_page_editing_hint),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.weight(1f),
        )
        Icon(
            imageVector = HugeIcons.Cancel01,
            contentDescription = stringResource(R.string.media_creation_page_stop_editing),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .clip(CircleShape)
                .clickable(onClick = onStop)
                .padding(4.dp)
                .size(16.dp),
        )
    }
}

private val MediaGenerationCapabilities.acceptsAssets: Boolean
    get() = imageRoles.isNotEmpty() || videoInput

/** 模型区分的槽位：首帧、尾帧各放一张图。 */
private val MediaGenerationCapabilities.frameRoles: List<ImageRole>
    get() = listOf(ImageRole.FIRST_FRAME, ImageRole.LAST_FRAME).filter { it in imageRoles }

private val MediaGenerationModel.name: String
    get() = displayName.ifBlank { modelId }

/**
 * 和聊天输入框一样只显示模型的图标，长按显示名称。
 */
@Composable
private fun ModelButton(model: MediaGenerationModel?, onClick: () -> Unit) {
    val selectModel = stringResource(R.string.media_creation_page_select_model)
    Tooltip(tooltip = { Text(model?.name ?: selectModel) }) {
        OutlinedButton(onClick = onClick, modifier = Modifier.size(40.dp), contentPadding = PaddingValues(0.dp)) {
            if (model != null) {
                AutoAIIcon(
                    name = model.modelId,
                    modifier = Modifier.size(36.dp),
                    color = Color.Transparent,
                )
            } else {
                GlyphIcon(Glyphs.Media, selectModel, size = 24.dp)
            }
        }
    }
}

@Composable
private fun ComposerChip(
    icon: ImageVector,
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    FilledTonalButton(
        onClick = onClick,
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
        Text(
            text = text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            // 文字放不下时省略，图标保持完整
            modifier = Modifier.weight(1f, fill = false),
        )
    }
}

@Composable
private fun GenerateButton(enabled: Boolean, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        modifier = Modifier.size(38.dp),
        contentPadding = PaddingValues(0.dp),
        shape = CircleShape,
        enabled = enabled,
    ) {
        GlyphIcon(Glyphs.Send, stringResource(R.string.media_creation_page_generate))
    }
}

// ---- 素材 ----

/**
 * 视频模型按用途分槽位。图像模型从输入框左侧添加素材，首张原图可以单独绘制编辑图层。
 *
 * [adapted] 与 [assets] 逐项对应，是每份素材本次发送的形态：槽位、标签和菜单按它显示，为 null 的变淡且没有菜单。
 * 改动草稿的回调一律传 [assets] 里的原素材。
 */
@Composable
private fun AssetRow(
    assets: List<MediaCreationAsset>,
    adapted: List<MediaCreationAsset?>,
    capabilities: MediaGenerationCapabilities,
    resolve: (String) -> File,
    onPick: (ImageRole) -> Unit,
    onRemove: (MediaCreationAsset) -> Unit,
    onSetRole: (MediaCreationAsset, ImageRole) -> Unit,
    onToggleIsolation: (MediaCreationAsset) -> Unit,
    onDraw: (MediaCreationAsset, ImageRole) -> Unit,
    gif: Boolean,
    modifier: Modifier = Modifier,
) {
    val frameRoles = capabilities.frameRoles
    val showLabels = frameRoles.isNotEmpty()
    val active = adapted.filterNotNull()
    val source = active.firstOrNull { it.role == ImageRole.REFERENCE }
    val layer = active.firstOrNull { it.role.isEditLayer }
    var inspect by remember(source, layer) { mutableStateOf(false) }
    if (inspect && source != null && layer != null) {
        val overlay by produceState<Result<android.graphics.Bitmap>?>(null, source, layer) {
            value = withContext(Dispatchers.IO) {
                runCatching { checkNotNull(MediaCreationFiles.maskOverlay(resolve(source.path), resolve(layer.path))) }
            }
        }
        AlertDialog(
            onDismissRequest = { inspect = false },
            title = { Text(stringResource(R.string.media_image26_check_mask)) },
            text = {
                if (overlay?.isFailure == true) Text(stringResource(R.string.media_image26_layer_error))
                overlay?.getOrNull()?.let {
                    Image(
                        bitmap = it.asImageBitmap(),
                        contentDescription = stringResource(R.string.media_image26_draw_mask_hint),
                        modifier = Modifier.fillMaxWidth().heightIn(max = 400.dp),
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { inspect = false }) { Text(stringResource(android.R.string.ok)) }
            },
        )
    }
    val layerRoles = capabilities.imageRoles.filter { it.isEditLayer && !(gif && it == ImageRole.MASK) }

    @Composable
    fun Tile(original: MediaCreationAsset, sent: MediaCreationAsset?) {
        val asset = sent ?: original
        val isVideo = asset.type == MediaCreationAssetType.VIDEO
        val file = resolve(asset.path)
        val canAssignLayer = asset != source && (layer == null || layer == asset) && file.extension.equals("png", true)
        AssetTile(
            file = file,
            isVideo = isVideo,
            paused = sent == null,
            label = when {
                isVideo -> stringResource(R.string.video)
                sent?.isolateMask == true -> stringResource(R.string.media_image26_local_badge)
                showLabels || asset.role.isEditLayer -> asset.role.label
                else -> null
            },
            layerActions = { close ->
                if (asset.role.isEditLayer && source != null && asset.sourcePath != source.path) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.media_image26_use_first)) },
                        onClick = {
                            close()
                            onSetRole(original, asset.role)
                        },
                    )
                } else if (asset.role == ImageRole.MASK && source != null) {
                    DropdownMenuItem(
                        text = {
                            Text(stringResource(if (asset.isolateMask) R.string.media_image26_whole else R.string.media_image26_only))
                        },
                        onClick = {
                            close()
                            onToggleIsolation(original)
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.media_image26_check_mask)) },
                        onClick = {
                            close()
                            inspect = true
                        },
                    )
                }
            },
            roleOptions = if (isVideo || sent == null) emptyList() else capabilities.imageRoles.filter { role ->
                role != asset.role && (!role.isEditLayer || (canAssignLayer && role in layerRoles))
            },
            onSetRole = { onSetRole(original, it) },
            drawRoles = when {
                isVideo || sent == null || asset.role.isEditLayer -> emptyList()
                asset == source && layer == null -> layerRoles + asset.role
                else -> listOf(asset.role)
            },
            // 在图上画不改变它原来的角色，首帧画完仍是首帧
            onDraw = { onDraw(original, if (it.isEditLayer) it else original.role) },
            onRemove = { onRemove(original) },
        )
    }

    Row(
        modifier = modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val tiles = assets.zip(adapted)
        frameRoles.forEach { role ->
            val tile = tiles.firstOrNull { (_, asset) -> asset?.role == role }
            if (tile != null) Tile(tile.first, tile.second)
            else EmptyAssetTile(label = role.label, onClick = { onPick(role) })
        }
        tiles.filter { (_, asset) -> asset == null || asset.role !in frameRoles }
            .forEach { (original, sent) -> Tile(original, sent) }
        if (showLabels && (ImageRole.REFERENCE in capabilities.imageRoles || capabilities.videoInput)) {
            EmptyAssetTile(label = ImageRole.REFERENCE.label, onClick = { onPick(ImageRole.REFERENCE) })
        }
    }
}

private val AssetTileSize = 60.dp
private val AssetTileShape = RoundedCornerShape(12.dp)

@Composable
private fun AssetTile(
    file: File,
    isVideo: Boolean,
    paused: Boolean,
    label: String?,
    layerActions: @Composable (() -> Unit) -> Unit,
    roleOptions: List<ImageRole>,
    onSetRole: (ImageRole) -> Unit,
    drawRoles: List<ImageRole>,
    onDraw: (ImageRole) -> Unit,
    onRemove: () -> Unit,
) {
    var showMenu by remember { mutableStateOf(false) }
    val contentAlpha = if (paused) 0.38f else 1f
    Box(modifier = Modifier.size(AssetTileSize)) {
        MediaThumbnail(
            file = file,
            isVideo = isVideo,
            playIconSize = 10.dp,
            modifier = Modifier
                .fillMaxSize()
                .alpha(contentAlpha)
                .clip(AssetTileShape)
                .clickable(enabled = roleOptions.isNotEmpty() || drawRoles.isNotEmpty()) { showMenu = true },
        )
        if (label != null) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = Color.White,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .alpha(contentAlpha)
                    .clip(RoundedCornerShape(bottomStart = 12.dp, bottomEnd = 12.dp))
                    .background(Color.Black.copy(alpha = 0.5f))
                    .padding(vertical = 1.dp),
            )
        }
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(3.dp)
                .size(20.dp)
                .clip(CircleShape)
                .background(Color.Black.copy(alpha = 0.55f))
                .clickable(onClick = onRemove),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = HugeIcons.Cancel01,
                contentDescription = stringResource(R.string.media_creation_page_remove),
                tint = Color.White,
                modifier = Modifier.size(12.dp),
            )
        }
        DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
            layerActions { showMenu = false }
            roleOptions.forEach { role ->
                DropdownMenuItem(
                    text = {
                        Text(
                            stringResource(
                                when (role) {
                                    ImageRole.MASK -> R.string.media_image26_set_mask
                                    ImageRole.MARKUP -> R.string.media_image26_set_markup
                                    ImageRole.FIRST_FRAME -> R.string.media_creation_page_set_as_first_frame
                                    ImageRole.LAST_FRAME -> R.string.media_creation_page_set_as_last_frame
                                    ImageRole.REFERENCE -> R.string.media_creation_page_set_as_reference
                                }
                            )
                        )
                    },
                    onClick = {
                        showMenu = false
                        onSetRole(role)
                    },
                )
            }
            drawRoles.forEach { role ->
                val label = when (role) {
                    ImageRole.MASK -> R.string.media_image26_draw_mask
                    ImageRole.MARKUP -> R.string.media_image26_draw_markup
                    ImageRole.REFERENCE, ImageRole.FIRST_FRAME, ImageRole.LAST_FRAME -> R.string.sketch_draw_on_image
                }
                DropdownMenuItem(
                    text = { Text(stringResource(label)) },
                    onClick = {
                        showMenu = false
                        onDraw(role)
                    },
                )
            }
        }
    }
}

@Composable
private fun EmptyAssetTile(label: String, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        modifier = Modifier.size(AssetTileSize),
        shape = AssetTileShape,
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Icon(HugeIcons.Add01, contentDescription = null, modifier = Modifier.size(18.dp))
            Text(text = label, style = MaterialTheme.typography.labelSmall)
        }
    }
}

/**
 * 给某个槽位挑素材：之前生成过的内容排在前面，也可以从系统相册导入，或者现画一张草图。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AssetPickerSheet(
    role: ImageRole,
    acceptsVideo: Boolean,
    recentOutputs: List<MediaCreationRecentOutput>,
    resolve: (String) -> File,
    onPickImages: () -> Unit,
    onPickVideo: () -> Unit,
    onSketch: () -> Unit,
    onSelect: (MediaCreationOutput) -> Unit,
    onDismiss: () -> Unit,
) {
    ComposerSheet(onDismiss = onDismiss) {
        Text(
            text = stringResource(
                when (role) {
                    ImageRole.MASK -> R.string.media_image26_mask
                    ImageRole.MARKUP -> R.string.media_image26_markup
                    ImageRole.FIRST_FRAME -> R.string.media_creation_page_add_first_frame_asset
                    ImageRole.LAST_FRAME -> R.string.media_creation_page_add_last_frame_asset
                    ImageRole.REFERENCE -> R.string.media_creation_page_add_reference_asset
                }
            ),
            style = MaterialTheme.typography.titleMedium,
        )

        // 一行两个，放不下的换到下一行
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            maxItemsInEachRow = 2,
        ) {
            OutlinedButton(onClick = onPickImages, modifier = Modifier.weight(1f), shape = MaterialTheme.shapes.medium) {
                Icon(HugeIcons.Image02, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.size(8.dp))
                Text(stringResource(R.string.media_creation_page_gallery_image))
            }
            if (acceptsVideo) {
                OutlinedButton(onClick = onPickVideo, modifier = Modifier.weight(1f), shape = MaterialTheme.shapes.medium) {
                    Icon(HugeIcons.Video01, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.size(8.dp))
                    Text(stringResource(R.string.media_creation_page_gallery_video))
                }
            }
            OutlinedButton(onClick = onSketch, modifier = Modifier.weight(1f), shape = MaterialTheme.shapes.medium) {
                Icon(HugeIcons.PaintBoard, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.size(8.dp))
                Text(stringResource(R.string.sketch))
            }
        }

        Text(
            text = stringResource(R.string.media_creation_page_recent_outputs),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (recentOutputs.isEmpty()) {
            Text(
                text = stringResource(R.string.media_creation_page_recent_outputs_empty),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 16.dp),
            )
        } else {
            LazyVerticalGrid(
                columns = GridCells.Adaptive(minSize = 96.dp),
                modifier = Modifier.heightIn(max = 360.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(recentOutputs, key = { it.output.path }) { item ->
                    MediaThumbnail(
                        file = resolve(item.output.path),
                        isVideo = item.output.isVideo,
                        poster = item.output.posterPath?.let(resolve),
                        modifier = Modifier
                            .aspectRatio(1f)
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { onSelect(item.output) },
                    )
                }
            }
        }
    }
}

// ---- 模型 ----

@Composable
private fun ModelSheet(
    providers: List<MediaGenerationProviderSetting>,
    selectedModelId: Uuid?,
    onSelect: (MediaGenerationProviderSetting, MediaGenerationModel) -> Unit,
    onManage: () -> Unit,
    onDismiss: () -> Unit,
) {
    // 适配器没有实现的类型不列出来
    val groups = providers
        .map { provider -> provider to provider.models.filter { provider.capabilities(it.kind) != null } }
        .filter { it.second.isNotEmpty() }

    ComposerSheet(onDismiss = onDismiss) {
        Text(
            text = stringResource(R.string.media_creation_page_select_model),
            style = MaterialTheme.typography.titleMedium,
        )

        if (groups.isEmpty()) {
            Text(
                text = stringResource(R.string.media_creation_page_no_models),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 16.dp),
            )
        } else {
            LazyColumn(
                modifier = Modifier.heightIn(max = 420.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                groups.forEach { (provider, models) ->
                    item(key = "provider-${provider.id}") {
                        Row(
                            modifier = Modifier.padding(top = 8.dp, bottom = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            val name = provider.name.ifEmpty { provider.typeName }
                            AutoAIIcon(name = name, modifier = Modifier.size(20.dp))
                            Text(
                                text = name,
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    items(models, key = { it.id.toString() }) { model ->
                        ModelRow(
                            model = model,
                            selected = model.id == selectedModelId,
                            onClick = { onSelect(provider, model) },
                        )
                    }
                }
            }
        }

        TextButton(onClick = onManage, modifier = Modifier.align(Alignment.End)) {
            Text(stringResource(R.string.media_creation_page_manage_providers))
        }
    }
}

@Composable
private fun ModelRow(
    model: MediaGenerationModel,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = MaterialTheme.shapes.medium,
        color = if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = if (model.kind == MediaKind.VIDEO) HugeIcons.Video01 else HugeIcons.Image02,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
            )
            Text(
                text = model.name,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Tag { Text(model.kind.label) }
            if (selected) {
                Icon(HugeIcons.Tick02, contentDescription = null, modifier = Modifier.size(18.dp))
            }
        }
    }
}

// ---- 参数 ----

/**
 * 只列出当前模型的适配器支持的公共参数。每一项都可以回到「默认」，即不下发、交给接口决定；
 * 接口必填的参数没有「默认」，不设置时使用第一个快捷选项。
 */
@Composable
private fun ParamsSheet(
    selection: MediaCreationModelSelection,
    params: MediaCreationParams,
    hasMask: Boolean,
    onParamsChange: (MediaCreationParams) -> Unit,
    onDismiss: () -> Unit,
) {
    // 面板打开期间以本地状态为准，输入框不用等草稿绕一圈回来
    var current by remember(selection) { mutableStateOf(params.supportedBy(selection.capabilities)) }
    fun update(value: MediaCreationParams) {
        current = value
        onParamsChange(value)
    }

    val kind = selection.model.kind
    val supported = selection.capabilities.parameters
    val required = selection.capabilities.requiredParameters
    val presets = remember(selection.provider, kind) { selection.provider.presets(kind) }
    val defaults = presets.defaults

    ComposerSheet(onDismiss = onDismiss) {
        if (selection.capabilities.supportsImage26) {
            Image26Params(selection.model.modelId, current, hasMask, ::update)
            return@ComposerSheet
        }
        // 改过的参数，和输入区按钮上显示的是同一份
        val changed = current.summary(kind)
        PickerHeader(
            title = stringResource(R.string.media_creation_page_params_title),
            hint = changed.joinToString(" · ")
                .ifEmpty { stringResource(R.string.media_creation_page_param_default) },
            modifier = Modifier.padding(start = 8.dp, bottom = 8.dp),
        ) {
            // 这里不放形状，参数多的时候要把高度留给下面的列表
            TextButton(
                onClick = { update(MediaCreationParams()) },
                enabled = changed.isNotEmpty(),
            ) {
                Text(stringResource(R.string.media_creation_page_params_reset))
            }
        }

        Column(
            modifier = Modifier
                .weight(1f, fill = false)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (MediaGenerationParameter.ASPECT_RATIO in supported) {
                TextParam(
                    label = stringResource(R.string.media_creation_page_param_aspect_ratio),
                    value = current.aspectRatio,
                    presets = presets.aspectRatios,
                    default = defaults.aspectRatio.takeIf { MediaGenerationParameter.ASPECT_RATIO in required },
                    placeholder = stringResource(R.string.media_creation_page_param_aspect_ratio_hint),
                    presetIcon = { AspectRatioIcon(it) },
                    onValueChange = { update(current.copy(aspectRatio = it)) },
                )
            }
            if (MediaGenerationParameter.RESOLUTION in supported) {
                TextParam(
                    label = stringResource(R.string.media_creation_page_param_resolution),
                    value = current.resolution,
                    presets = presets.resolutions,
                    default = defaults.resolution.takeIf { MediaGenerationParameter.RESOLUTION in required },
                    placeholder = stringResource(
                        if (kind == MediaKind.VIDEO) {
                            R.string.media_creation_page_param_resolution_hint_video
                        } else {
                            R.string.media_creation_page_param_resolution_hint_image
                        }
                    ),
                    onValueChange = { update(current.copy(resolution = it)) },
                )
            }
            if (MediaGenerationParameter.DURATION in supported) {
                NumberParam(
                    label = stringResource(R.string.media_creation_page_param_duration),
                    value = current.durationSeconds?.toLong(),
                    presets = presets.durations.map { it.toLong() },
                    default = defaults.durationSeconds?.toLong()
                        .takeIf { MediaGenerationParameter.DURATION in required },
                    special = AUTO_DURATION.toLong() to
                        stringResource(R.string.media_creation_page_param_duration_auto),
                    onValueChange = { update(current.copy(durationSeconds = it?.toInt())) },
                )
            }
            if (MediaGenerationParameter.COUNT in supported) {
                NumberParam(
                    label = stringResource(R.string.media_creation_page_param_count),
                    value = current.count?.toLong(),
                    presets = presets.counts.map { it.toLong() },
                    default = defaults.count?.toLong().takeIf { MediaGenerationParameter.COUNT in required },
                    onValueChange = { update(current.copy(count = it?.toInt())) },
                )
            }
            if (MediaGenerationParameter.GENERATE_AUDIO in supported) {
                ToggleParam(
                    label = stringResource(R.string.media_creation_page_param_audio),
                    value = current.generateAudio,
                    onValueChange = { update(current.copy(generateAudio = it)) },
                )
            }
            if (MediaGenerationParameter.WATERMARK in supported) {
                ToggleParam(
                    label = stringResource(R.string.media_creation_page_param_watermark),
                    value = current.watermark,
                    onValueChange = { update(current.copy(watermark = it)) },
                )
            }
            if (MediaGenerationParameter.PROMPT_ENHANCEMENT in supported) {
                ToggleParam(
                    label = stringResource(R.string.media_creation_page_param_prompt_enhancement),
                    value = current.promptEnhancement,
                    onValueChange = { update(current.copy(promptEnhancement = it)) },
                )
            }
            if (MediaGenerationParameter.SEED in supported) {
                NumberParam(
                    label = stringResource(R.string.media_creation_page_param_seed),
                    value = current.seed,
                    presets = emptyList(),
                    allowZero = true,
                    maxDigits = 10,
                    onValueChange = { update(current.copy(seed = it)) },
                )
            }
        }
    }
}

// [default] 不为空表示这一项必填：没有「默认」，还没设置时选中的是 [default]
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun <T> PresetChips(
    value: T?,
    presets: List<T>,
    default: T?,
    onValueChange: (T?) -> Unit,
    label: (T) -> String = { it.toString() },
    icon: (@Composable (T) -> Unit)? = null,
) {
    FlowRow(
        modifier = Modifier.selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (default == null) {
            PresetButton(
                selected = value == null,
                onClick = { onValueChange(null) },
                text = stringResource(R.string.media_creation_page_param_default),
            )
        }
        presets.forEach { preset ->
            PresetButton(
                selected = (value ?: default) == preset,
                onClick = { onValueChange(preset) },
                text = label(preset),
                icon = icon?.let { { it(preset) } },
            )
        }
    }
}

@Composable
private fun PresetButton(
    selected: Boolean,
    onClick: () -> Unit,
    text: String,
    icon: (@Composable () -> Unit)? = null,
) {
    ChoiceButton(
        selected = selected,
        onClick = onClick,
        modifier = Modifier,
        role = Role.RadioButton,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        if (icon != null) {
            icon()
            Spacer(Modifier.width(6.dp))
        }
        Text(text)
    }
}

/**
 * 比例选项前面的小图标：按「宽:高」画出对应形状的方框。adaptive 这类不是固定比例的取值画成虚线方框。
 */
@Composable
private fun AspectRatioIcon(value: String) {
    val ratio = remember(value) { parseAspectRatio(value) }
    val color = LocalContentColor.current
    Canvas(modifier = Modifier.size(18.dp)) {
        val strokeWidth = 1.5.dp.toPx()
        // 描边压在边线两侧，留出一个线宽才不会被裁掉
        val box = size.minDimension - strokeWidth
        // 太扁或太窄的比例收一收，保证看得出是个方框
        val shape = (ratio ?: 1f).coerceIn(0.4f, 2.5f)
        val frame = if (shape >= 1f) Size(box, box / shape) else Size(box * shape, box)
        drawRoundRect(
            color = color,
            topLeft = Offset((size.width - frame.width) / 2, (size.height - frame.height) / 2),
            size = frame,
            cornerRadius = CornerRadius(2.dp.toPx()),
            style = Stroke(
                width = strokeWidth,
                pathEffect = if (ratio == null) {
                    PathEffect.dashPathEffect(floatArrayOf(2.dp.toPx(), 2.dp.toPx()))
                } else {
                    null
                },
            ),
        )
    }
}

private fun parseAspectRatio(value: String): Float? {
    val parts = value.split(':')
    if (parts.size != 2) return null
    val width = parts[0].trim().toFloatOrNull() ?: return null
    val height = parts[1].trim().toFloatOrNull() ?: return null
    return if (width > 0 && height > 0) width / height else null
}

@Composable
private fun TextParam(
    label: String,
    value: String?,
    presets: List<String>,
    default: String?,
    placeholder: String,
    onValueChange: (String?) -> Unit,
    presetIcon: (@Composable (String) -> Unit)? = null,
) {
    FormItem(label = { Text(label) }) {
        PresetChips(
            value = value,
            presets = presets,
            default = default,
            onValueChange = onValueChange,
            icon = presetIcon,
        )
        OutlinedTextField(
            value = value.orEmpty(),
            onValueChange = { text -> onValueChange(text.trim().ifEmpty { null }) },
            modifier = Modifier.fillMaxWidth(),
            placeholder = { Text(default ?: placeholder) },
            singleLine = true,
            shape = MaterialTheme.shapes.small,
            textStyle = MaterialTheme.typography.bodyMedium,
        )
    }
}

// 只接受正整数（[allowZero] 时含 0）；清空输入框等于回到默认。
// [special] 是额外接受的一个负数取值和它在快捷选项上的名字，输入框里打出负号就算选中它
@Composable
private fun NumberParam(
    label: String,
    value: Long?,
    presets: List<Long>,
    onValueChange: (Long?) -> Unit,
    default: Long? = null,
    allowZero: Boolean = false,
    maxDigits: Int = 3,
    special: Pair<Long, String>? = null,
) {
    FormItem(label = { Text(label) }) {
        if (presets.isNotEmpty()) {
            PresetChips(
                value = value,
                presets = presets,
                default = default,
                onValueChange = onValueChange,
                label = { preset -> special?.takeIf { it.first == preset }?.second ?: preset.toString() },
            )
        }
        OutlinedTextField(
            value = value?.toString().orEmpty(),
            onValueChange = { text ->
                val input = text.trim()
                val number = if (special != null && input.startsWith("-")) {
                    // 已经是特殊取值时内容变短，说明是在删除
                    special.first.takeUnless { value == it && input.length < it.toString().length }
                } else {
                    input.filter(Char::isDigit).take(maxDigits).toLongOrNull()?.takeIf { allowZero || it > 0 }
                }
                onValueChange(number)
            },
            modifier = Modifier.fillMaxWidth(),
            placeholder = { Text(default?.toString() ?: stringResource(R.string.media_creation_page_param_default)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            shape = MaterialTheme.shapes.small,
            textStyle = MaterialTheme.typography.bodyMedium,
        )
    }
}

@Composable
private fun ToggleParam(
    label: String,
    value: Boolean?,
    onValueChange: (Boolean?) -> Unit,
) {
    FormItem(label = { Text(label) }) {
        ConnectedChoiceButtons(
            options = listOf(null, true, false),
            selected = value,
            onSelect = onValueChange,
            minHeight = 40.dp,
        ) { option, selected ->
            val title = when (option) {
                null -> R.string.media_creation_page_param_default
                true -> R.string.media_creation_page_param_on
                false -> R.string.media_creation_page_param_off
            }
            ConnectedChoiceLabel(stringResource(title), selected)
        }
    }
}

@Composable
private fun ComposerSheet(
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val sheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)
    )
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 16.dp)
                .imePadding(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            content = content,
        )
    }
}
