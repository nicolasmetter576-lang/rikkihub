package me.rerere.rikkihub.ui.pages.chat.board

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.board.BoardAssetOrigin
import me.rerere.rikkihub.data.board.BoardIconPackSpec
import me.rerere.rikkihub.data.board.BoardKind
import me.rerere.rikkihub.data.board.BoardPackCodec
import me.rerere.rikkihub.data.board.BoardPresetCatalog
import me.rerere.rikkihub.data.board.BoardPresetRegistry
import me.rerere.rikkihub.data.board.BoardPreviewSamples
import me.rerere.rikkihub.data.board.BoardRevisionSource
import me.rerere.rikkihub.data.board.BoardSettings
import me.rerere.rikkihub.data.board.BoardSnapshotRenderer
import me.rerere.rikkihub.data.board.BoardTemplate
import me.rerere.rikkihub.data.board.BoardThemeMode
import me.rerere.rikkihub.data.board.PackConflictStrategy
import me.rerere.rikkihub.data.board.PackInspectResult
import me.rerere.rikkihub.data.db.entity.BoardEntity
import me.rerere.rikkihub.data.repository.BoardRepository
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.components.ui.CardGroup
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.AppTopBarHeight
import me.rerere.rikkihub.ui.theme.CustomColors
import me.rerere.rikkihub.utils.plus
import org.koin.compose.koinInject

private enum class AssetCategoryFilter(val labelRes: Int) {
    ALL(R.string.board_assets_cat_all),
    DOCK(R.string.board_assets_cat_dock),
    CARD(R.string.board_assets_cat_card),
    IMAGE(R.string.board_assets_cat_image),
    MAP(R.string.board_assets_cat_map),
    TRAY(R.string.board_assets_cat_tray),
    SKIN(R.string.board_assets_cat_skin),
    ICON(R.string.board_assets_cat_icon),
    BLUEPRINT(R.string.board_assets_cat_blueprint),
}

private data class AssetListItem(
    val kind: String,
    val filter: AssetCategoryFilter,
    val id: String,
    val name: String,
    val description: String,
    val origin: BoardAssetOrigin,
    val containsCustomScript: Boolean?,
    val iconCount: Int? = null,
    val tags: List<String> = emptyList(),
) {
    val selectionKey: String get() = "$kind:$id"
}

/**
 * Persistent boards and (outside assistant-default mode) the offline presets/skins/icons/blueprints
 * asset manager with `.rkboard.json` import/export.
 */
@Composable
fun BoardLibraryPage(assistantId: String?) {
    val repository: BoardRepository = koinInject()
    val presetRegistry: BoardPresetRegistry = koinInject()
    val packCodec: BoardPackCodec = koinInject()
    val snapshotRenderer: BoardSnapshotRenderer = koinInject()
    val appScope: AppScope = koinInject()
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val locale = LocalConfiguration.current.locales[0]
    val hostColorScheme = MaterialTheme.colorScheme
    val hostThemeMode = rememberHostBoardThemeMode()
    val hostBaseVars = remember(hostColorScheme, hostThemeMode) {
        previewColorSchemeFor(hostColorScheme, hostThemeMode).boardVars()
    }

    val boards by repository.observePersistentBoards().collectAsStateWithLifecycle(emptyList())
    val catalog by presetRegistry.catalog.collectAsStateWithLifecycle()
    val defaultBoardId by remember(assistantId) {
        assistantId?.let { id -> repository.observeAssistantBinding(id).map { it?.boardId } } ?: flowOf(null)
    }.collectAsStateWithLifecycle(null)

    var activeTab by rememberSaveable(assistantId) { mutableIntStateOf(0) }
    var creating by remember { mutableStateOf(false) }
    var inspectingBoardId by remember { mutableStateOf<String?>(null) }
    var renaming by remember { mutableStateOf<BoardEntity?>(null) }
    var deleting by remember { mutableStateOf<BoardEntity?>(null) }
    var selectedCategory by rememberSaveable { mutableStateOf(AssetCategoryFilter.ALL) }
    var selectionMode by remember { mutableStateOf(false) }
    var selectedAssetKeys by remember { mutableStateOf(setOf<String>()) }
    var inspectingAsset by remember { mutableStateOf<AssetListItem?>(null) }
    var deletingAsset by remember { mutableStateOf<AssetListItem?>(null) }
    var pendingImport by remember { mutableStateOf<Pair<String, PackInspectResult>?>(null) }
    var pendingExportJson by remember { mutableStateOf<String?>(null) }

    val defaultName = stringResource(R.string.board_default_name)
    val exportSuccess = stringResource(R.string.board_export_success)

    LaunchedEffect(presetRegistry, activeTab) {
        if (assistantId == null && activeTab == 1) presetRegistry.ensureLoaded()
    }

    // SAF launchers lifted to page top so dialog dismissal never cancels an active picker callback.
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        appScope.launch(Dispatchers.IO) {
            val result = runCatching {
                val raw = context.contentResolver.openInputStream(uri)?.use { input ->
                    BoardPackCodec.readBoundedUtf8(input)
                } ?: error("cannot open file")
                raw to packCodec.inspect(raw)
            }
            withContext(Dispatchers.Main) {
                result.onSuccess { pair ->
                    pendingImport = pair
                }.onFailure { err ->
                    toaster.show(context.getString(R.string.board_import_failed, err.message ?: "error"), type = ToastType.Error)
                }
            }
        }
    }

    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val content = pendingExportJson
        pendingExportJson = null
        if (uri == null || content == null) return@rememberLauncherForActivityResult
        appScope.launch(Dispatchers.IO) {
            val result = runCatching {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(content.toByteArray(Charsets.UTF_8))
                    out.flush()
                } ?: error("cannot open output stream")
            }
            withContext(Dispatchers.Main) {
                result.onSuccess {
                    toaster.show(exportSuccess, type = ToastType.Success)
                }.onFailure { err ->
                    toaster.show(context.getString(R.string.board_export_failed, err.message ?: "error"), type = ToastType.Error)
                }
            }
        }
    }

    fun launchExport(suggestedName: String, json: String) {
        val clean = suggestedName.trim().replace(Regex("[^a-zA-Z0-9._\\-\\u4E00-\\u9FFF]+"), "_").trim('_').take(48).ifEmpty { "board_pack" }
        pendingExportJson = json
        exportLauncher.launch(if (clean.endsWith(".rkboard.json")) clean else "$clean.rkboard.json")
    }

    val allAssets = remember(catalog, locale) { buildAssetItems(catalog, locale) }
    val filteredAssets = remember(allAssets, selectedCategory) {
        if (selectedCategory == AssetCategoryFilter.ALL) allAssets else allAssets.filter { it.filter == selectedCategory }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(stringResource(if (assistantId != null) R.string.board_assistant_default else R.string.board_library_title))
                },
                navigationIcon = { BackButton() },
                actions = {
                    if (assistantId != null || activeTab == 0) {
                        IconButton(onClick = { creating = true }) {
                            Icon(HugeIcons.Add01, contentDescription = stringResource(R.string.board_library_new))
                        }
                    }
                },
                colors = CustomColors.topBarColors,
                expandedHeight = AppTopBarHeight,
            )
        },
        containerColor = CustomColors.topBarColors.containerColor,
    ) { innerPadding ->
        val groupModifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp)
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = innerPadding + PaddingValues(8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (assistantId == null) {
                item(key = "library_tabs") {
                    SingleChoiceSegmentedButtonRow(groupModifier) {
                        listOf(
                            0 to R.string.board_library_tab_boards,
                            1 to R.string.board_library_tab_assets,
                        ).forEachIndexed { idx, (tabValue, labelRes) ->
                            SegmentedButton(
                                selected = activeTab == tabValue,
                                onClick = {
                                    activeTab = tabValue
                                    if (tabValue == 0) {
                                        selectionMode = false
                                        selectedAssetKeys = emptySet()
                                    }
                                },
                                shape = SegmentedButtonDefaults.itemShape(idx, 2),
                            ) {
                                Text(
                                    stringResource(labelRes),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }

            if (assistantId != null || activeTab == 0) {
                item(key = "boards_desc") {
                    Text(
                        stringResource(if (assistantId != null) R.string.board_assistant_default_desc else R.string.board_library_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = groupModifier.padding(horizontal = 4.dp),
                    )
                }
                if (assistantId != null) {
                    item(key = "boards_none_option") {
                        CardGroup(modifier = groupModifier) {
                            item(
                                onClick = { appScope.launch { repository.unbindAssistant(assistantId) } },
                                trailingContent = { RadioButton(selected = defaultBoardId == null, onClick = null) },
                                headlineContent = { Text(stringResource(R.string.board_assistant_none)) },
                            )
                        }
                    }
                }
                if (boards.isEmpty()) {
                    item(key = "boards_empty") {
                        Text(
                            stringResource(R.string.board_library_empty),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = groupModifier.padding(16.dp),
                        )
                    }
                } else {
                    items(boards, key = { it.id }) { board ->
                        PersistentBoardCard(
                            board = board,
                            repository = repository,
                            renderer = snapshotRenderer,
                            themeMode = hostThemeMode,
                            baseVars = hostBaseVars,
                            selected = (defaultBoardId == board.id).takeIf { assistantId != null },
                            modifier = groupModifier,
                            onPreview = { inspectingBoardId = board.id },
                            onSelectDefault = if (assistantId != null) {
                                { appScope.launch { repository.bindAssistant(assistantId, board.id) } }
                            } else null,
                            onRename = { renaming = board },
                            onDelete = { deleting = board },
                        )
                    }
                }
            } else {
                item(key = "assets_actions") {
                    FlowRow(
                        modifier = groupModifier,
                        horizontalArrangement = Arrangement.spacedBy(AppSpacing.xs),
                        verticalArrangement = Arrangement.spacedBy(AppSpacing.xxs),
                    ) {
                        OutlinedButton(
                            onClick = {
                                importLauncher.launch(arrayOf("application/json", "text/plain", "application/octet-stream"))
                            },
                        ) { Text(stringResource(R.string.board_assets_import), maxLines = 1) }

                        if (!selectionMode) {
                            OutlinedButton(
                                onClick = {
                                    selectionMode = true
                                    selectedAssetKeys = emptySet()
                                },
                            ) { Text(stringResource(R.string.board_assets_export_bundle), maxLines = 1) }
                        } else {
                            OutlinedButton(
                                enabled = selectedAssetKeys.isNotEmpty(),
                                onClick = {
                                    val json = buildSelectedBundleJson(catalog, selectedAssetKeys)
                                    if (json != null) {
                                        launchExport("board_bundle", json)
                                        selectionMode = false
                                        selectedAssetKeys = emptySet()
                                    }
                                },
                            ) { Text(stringResource(R.string.board_assets_export_selected, selectedAssetKeys.size), maxLines = 1) }
                            TextButton(
                                onClick = {
                                    selectionMode = false
                                    selectedAssetKeys = emptySet()
                                },
                            ) { Text(stringResource(R.string.cancel), maxLines = 1) }
                        }
                    }
                }

                item(key = "assets_filters") {
                    Row(
                        modifier = groupModifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        AssetCategoryFilter.entries.forEach { category ->
                            FilterChip(
                                selected = selectedCategory == category,
                                onClick = { selectedCategory = category },
                                label = { Text(stringResource(category.labelRes), maxLines = 1) },
                            )
                        }
                    }
                }

                if (filteredAssets.isEmpty()) {
                    item(key = "assets_empty") {
                        Text(
                            stringResource(R.string.board_assets_empty),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = groupModifier.padding(16.dp),
                        )
                    }
                } else {
                    items(filteredAssets, key = { it.selectionKey }) { asset ->
                        val checked = asset.selectionKey in selectedAssetKeys
                        val iconPack = if (asset.kind == "icon-pack") catalog.iconPacks[asset.id]?.spec else null
                        AssetListCard(
                            item = asset,
                            iconPack = iconPack,
                            previewVars = hostBaseVars,
                            selectionMode = selectionMode,
                            checked = checked,
                            modifier = groupModifier,
                            onClick = {
                                if (selectionMode) {
                                    selectedAssetKeys = if (checked) selectedAssetKeys - asset.selectionKey else selectedAssetKeys + asset.selectionKey
                                } else {
                                    inspectingAsset = asset
                                }
                            },
                            onDelete = if (asset.origin == BoardAssetOrigin.USER && !selectionMode) {
                                { deletingAsset = asset }
                            } else null,
                        )
                    }
                }
            }
        }
    }

    if (creating) {
        NewBoardDialog(
            defaultName = defaultName,
            onDismiss = { creating = false },
            onCreate = { name, template ->
                creating = false
                appScope.launch {
                    val board = repository.createBoard(name, BoardKind.PERSISTENT, settings = BoardSettings(templateId = template.id))
                    if (template.ops.isNotEmpty()) repository.commit(board.id, null, null, null, BoardRevisionSource.USER, template.ops)
                    if (assistantId != null) repository.bindAssistant(assistantId, board.id)
                }
            },
        )
    }
    renaming?.let { board ->
        var name by remember(board.id) { mutableStateOf(board.name) }
        AlertDialog(
            onDismissRequest = { renaming = null },
            title = { Text(stringResource(R.string.board_rename)) },
            text = { OutlinedTextField(value = name, onValueChange = { name = it }, singleLine = true) },
            confirmButton = {
                TextButton(
                    enabled = name.isNotBlank(),
                    onClick = {
                        renaming = null
                        appScope.launch { repository.rename(board.id, name.trim()) }
                    },
                ) { Text(stringResource(R.string.confirm)) }
            },
            dismissButton = { TextButton(onClick = { renaming = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    deleting?.let { board ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text(stringResource(R.string.board_delete)) },
            text = { Text(stringResource(R.string.board_delete_desc)) },
            confirmButton = {
                TextButton(onClick = {
                    deleting = null
                    appScope.launch { repository.delete(board.id) }
                }) { Text(stringResource(R.string.confirm)) }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }

    inspectingBoardId?.let { targetId ->
        val liveBoard = boards.firstOrNull { it.id == targetId }
        if (liveBoard != null) {
            val isDefault = assistantId != null && defaultBoardId == liveBoard.id
            PersistentBoardPreviewSheet(
                board = liveBoard,
                repository = repository,
                renderer = snapshotRenderer,
                assistantId = assistantId,
                isAssistantDefault = isDefault,
                onToggleDefault = if (assistantId != null) {
                    {
                        appScope.launch {
                            if (isDefault) repository.unbindAssistant(assistantId)
                            else repository.bindAssistant(assistantId, liveBoard.id)
                        }
                    }
                } else null,
                onRename = { renaming = liveBoard },
                onDelete = {
                    inspectingBoardId = null
                    deleting = liveBoard
                },
                onDismiss = { inspectingBoardId = null },
            )
        } else {
            inspectingBoardId = null
        }
    }

    inspectingAsset?.let { asset ->
        val subject = remember(asset, catalog) { resolvePreviewSubject(asset, catalog) }
        if (subject != null) {
            BoardPreviewLabSheet(
                subject = subject,
                catalog = catalog,
                boards = boards,
                repository = repository,
                registeredModuleIds = presetRegistry.registeredModuleIds,
                onDismiss = { inspectingAsset = null },
                onExport = {
                    val json = buildSelectedBundleJson(catalog, setOf(asset.selectionKey))
                    inspectingAsset = null
                    if (json != null) launchExport(asset.id, json)
                },
                onDelete = if (asset.origin == BoardAssetOrigin.USER) {
                    {
                        inspectingAsset = null
                        deletingAsset = asset
                    }
                } else null,
                onNotify = { message, type -> toaster.show(message, type = type) },
            )
        } else {
            inspectingAsset = null
        }
    }

    deletingAsset?.let { asset ->
        AlertDialog(
            onDismissRequest = { deletingAsset = null },
            title = { Text(stringResource(R.string.board_assets_delete_title)) },
            text = { Text(stringResource(R.string.board_assets_delete_desc, asset.name)) },
            confirmButton = {
                TextButton(onClick = {
                    val target = asset
                    deletingAsset = null
                    appScope.launch { presetRegistry.deleteUserAsset(target.kind, target.id) }
                }) { Text(stringResource(R.string.delete)) }
            },
            dismissButton = { TextButton(onClick = { deletingAsset = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }

    pendingImport?.let { (raw, inspected) ->
        ImportPackDialog(
            inspected = inspected,
            onDismiss = { pendingImport = null },
            onConfirm = { strategy ->
                pendingImport = null
                appScope.launch {
                    val res = runCatching { packCodec.importPack(raw, strategy) }
                    withContext(Dispatchers.Main) {
                        res.onSuccess { report ->
                            val count = report.importedPresets + report.importedSkins + report.importedIconPacks + report.importedBlueprints
                            toaster.show(context.getString(R.string.board_import_success, count), type = ToastType.Success)
                        }.onFailure { err ->
                            toaster.show(context.getString(R.string.board_import_failed, err.message ?: "error"), type = ToastType.Error)
                        }
                    }
                }
            },
        )
    }
}

private fun buildAssetItems(catalog: BoardPresetCatalog, locale: java.util.Locale): List<AssetListItem> {
    val out = mutableListOf<AssetListItem>()
    catalog.presets.values.forEach { reg ->
        val loc = BoardPresetCatalog.localize(reg.spec.name, reg.spec.description, reg.spec.tags, reg.spec.i18n, locale)
        val filter = when (reg.spec.category.lowercase()) {
            "dock" -> AssetCategoryFilter.DOCK
            "image" -> AssetCategoryFilter.IMAGE
            "map" -> AssetCategoryFilter.MAP
            "tray" -> AssetCategoryFilter.TRAY
            else -> AssetCategoryFilter.CARD
        }
        out += AssetListItem(
            kind = "preset",
            filter = filter,
            id = reg.spec.id,
            name = loc.name,
            description = loc.description,
            origin = reg.origin,
            containsCustomScript = reg.containsCustomScript,
            tags = loc.tags,
        )
    }
    catalog.skins.values.forEach { reg ->
        val loc = BoardPresetCatalog.localize(reg.spec.name, reg.spec.description, reg.spec.tags, reg.spec.i18n, locale)
        out += AssetListItem(
            kind = "skin",
            filter = AssetCategoryFilter.SKIN,
            id = reg.spec.id,
            name = loc.name,
            description = loc.description,
            origin = reg.origin,
            containsCustomScript = null,
            tags = loc.tags,
        )
    }
    catalog.iconPacks.values.forEach { reg ->
        val loc = BoardPresetCatalog.localize(reg.spec.name, reg.spec.description, emptyList(), reg.spec.i18n, locale)
        out += AssetListItem(
            kind = "icon-pack",
            filter = AssetCategoryFilter.ICON,
            id = reg.spec.id,
            name = loc.name,
            description = loc.description,
            origin = reg.origin,
            containsCustomScript = null,
            iconCount = reg.spec.icons.size,
        )
    }
    catalog.blueprints.values.forEach { reg ->
        val loc = BoardPresetCatalog.localize(reg.spec.name, reg.spec.description, reg.spec.tags, reg.spec.i18n, locale)
        out += AssetListItem(
            kind = "blueprint",
            filter = AssetCategoryFilter.BLUEPRINT,
            id = reg.spec.id,
            name = loc.name,
            description = loc.description,
            origin = reg.origin,
            containsCustomScript = reg.containsCustomScript,
            tags = loc.tags,
        )
    }
    return out
}

private fun resolvePreviewSubject(item: AssetListItem, catalog: BoardPresetCatalog): PreviewLabSubject? = when (item.kind) {
    "preset" -> catalog.presets[item.id]?.let { PreviewLabSubject.Preset(it, item.name, item.description, item.tags) }
    "skin" -> catalog.skins[item.id]?.let { PreviewLabSubject.Skin(it, item.name, item.description, item.tags) }
    "blueprint" -> catalog.blueprints[item.id]?.let { PreviewLabSubject.Blueprint(it, item.name, item.description, item.tags) }
    "icon-pack" -> catalog.iconPacks[item.id]?.let { PreviewLabSubject.IconPack(it, item.name, item.description, item.tags) }
    else -> null
}

private fun buildSelectedBundleJson(catalog: BoardPresetCatalog, keys: Set<String>): String? {
    val presets = keys.filter { it.startsWith("preset:") }.mapNotNull { catalog.presets[it.removePrefix("preset:")]?.spec }
    val skins = keys.filter { it.startsWith("skin:") }.mapNotNull { catalog.skins[it.removePrefix("skin:")]?.spec }
    val iconPacks = keys.filter { it.startsWith("icon-pack:") }.mapNotNull { catalog.iconPacks[it.removePrefix("icon-pack:")]?.spec }
    val blueprints = keys.filter { it.startsWith("blueprint:") }.mapNotNull { catalog.blueprints[it.removePrefix("blueprint:")]?.spec }
    if (presets.isEmpty() && skins.isEmpty() && iconPacks.isEmpty() && blueprints.isEmpty()) return null
    val bundleName = when {
        presets.size + skins.size + iconPacks.size + blueprints.size == 1 ->
            presets.firstOrNull()?.name ?: skins.firstOrNull()?.name ?: iconPacks.firstOrNull()?.name ?: blueprints.first().name
        else -> "Board Assets (${presets.size + skins.size + iconPacks.size + blueprints.size})"
    }
    return BoardPackCodec.exportSelection(
        bundleName = bundleName,
        presets = presets,
        skins = skins,
        iconPacks = iconPacks,
        blueprints = blueprints,
    )
}

@Composable
private fun PersistentBoardCard(
    board: BoardEntity,
    repository: BoardRepository,
    renderer: BoardSnapshotRenderer,
    themeMode: BoardThemeMode,
    baseVars: Map<String, String>,
    selected: Boolean?,
    modifier: Modifier = Modifier,
    onPreview: () -> Unit,
    onSelectDefault: (() -> Unit)?,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    var retryNonce by remember(board.id) { mutableIntStateOf(0) }
    val previewState = rememberPersistentBoardPreview(
        board = board,
        repository = repository,
        renderer = renderer,
        themeMode = themeMode,
        baseVars = baseVars,
        mode = "focus",
        widthPx = 420,
        maxHeightPx = 420,
        retryNonce = retryNonce,
    )
    val previewBg = remember(themeMode, baseVars) {
        parseHexColorOrNull(baseVars["--rk-bg"])
            ?: if (themeMode == BoardThemeMode.LIGHT) Color(0xFFF6F7FB) else Color(0xFF101218)
    }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = if (selected == true) BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary) else null,
        modifier = modifier,
    ) {
        Column(Modifier.fillMaxWidth()) {
            // Player-view offscreen finished preview strip (tap to open full preview sheet)
            Surface(
                color = previewBg,
                shape = RoundedCornerShape(topStart = 14.dp, topEnd = 14.dp),
                border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(148.dp)
                    .clickable(onClick = onPreview),
            ) {
                when (previewState) {
                    PersistentBoardPreviewState.Loading -> {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.dp)
                        }
                    }

                    PersistentBoardPreviewState.Empty -> {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text(
                                text = stringResource(R.string.board_library_preview_empty),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    PersistentBoardPreviewState.Failed -> {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .clickable { retryNonce++ },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = stringResource(R.string.board_library_preview_failed),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }

                    is PersistentBoardPreviewState.Ready -> {
                        Image(
                            bitmap = previewState.bitmap,
                            contentDescription = board.name,
                            contentScale = ContentScale.Crop,
                            alignment = Alignment.TopCenter,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onSelectDefault ?: onPreview)
                    .padding(start = AppSpacing.sm, end = 4.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AppSpacing.xs),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = board.name,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    BoardUsage(repository, board.id)
                }
                BoardRowActions(
                    selected = selected,
                    onPreview = onPreview,
                    onRename = onRename,
                    onDelete = onDelete,
                )
            }
        }
    }
}

@Composable
private fun AssetListCard(
    item: AssetListItem,
    iconPack: BoardIconPackSpec?,
    previewVars: Map<String, String>,
    selectionMode: Boolean,
    checked: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
    onDelete: (() -> Unit)?,
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = modifier.clickable(onClick = onClick),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(AppSpacing.sm),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AppSpacing.xs),
        ) {
            if (selectionMode) {
                Checkbox(checked = checked, onCheckedChange = { onClick() })
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    item.name,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    AssetTagPill(
                        text = stringResource(if (item.origin == BoardAssetOrigin.BUILTIN) R.string.board_assets_origin_builtin else R.string.board_assets_origin_user),
                        highlighted = item.origin == BoardAssetOrigin.USER,
                    )
                    item.containsCustomScript?.let { hasScript ->
                        AssetTagPill(
                            text = stringResource(if (hasScript) R.string.board_assets_script_custom else R.string.board_assets_script_declarative),
                            highlighted = false,
                            isWarning = hasScript,
                        )
                    }
                    item.iconCount?.let { count ->
                        AssetTagPill(text = stringResource(R.string.board_assets_icon_count, count), highlighted = false)
                    }
                }
                if (iconPack != null && iconPack.icons.isNotEmpty()) {
                    val sampleIcons = remember(iconPack) { iconPack.icons.values.take(8) }
                    val viewBox = remember(iconPack.viewBox) { BoardPreviewSamples.parseIconViewBox(iconPack.viewBox) }
                    val fg = parseHexColorOrNull(previewVars["--rk-fg"]) ?: MaterialTheme.colorScheme.onSurface
                    Row(
                        modifier = Modifier.padding(top = 2.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        sampleIcons.forEach { spec ->
                            Surface(
                                shape = RoundedCornerShape(7.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                modifier = Modifier.size(28.dp),
                            ) {
                                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                    BoardVectorIcon(
                                        spec = spec,
                                        viewBox = viewBox,
                                        defaultStrokeWidth = iconPack.defaultStrokeWidth,
                                        vars = previewVars,
                                        fallbackTint = fg,
                                        modifier = Modifier.size(17.dp),
                                    )
                                }
                            }
                        }
                    }
                }
                if (item.description.isNotBlank()) {
                    Text(
                        item.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    item.id,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (onDelete != null) {
                IconButton(onClick = onDelete, modifier = Modifier.size(36.dp)) {
                    Icon(HugeIcons.Delete01, contentDescription = stringResource(R.string.delete), modifier = Modifier.size(18.dp))
                }
            }
        }
    }
}

@Composable
private fun AssetTagPill(text: String, highlighted: Boolean, isWarning: Boolean = false) {
    val bg = when {
        isWarning -> MaterialTheme.colorScheme.errorContainer
        highlighted -> MaterialTheme.colorScheme.primaryContainer
        else -> MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val fg = when {
        isWarning -> MaterialTheme.colorScheme.onErrorContainer
        highlighted -> MaterialTheme.colorScheme.onPrimaryContainer
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(shape = CircleShape, color = bg) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = fg,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
        )
    }
}

/** Import confirmation dialog with forced script scanner warning and expandable source preview. */
@Composable
private fun ImportPackDialog(
    inspected: PackInspectResult,
    onDismiss: () -> Unit,
    onConfirm: (PackConflictStrategy) -> Unit,
) {
    var conflictStrategy by remember { mutableStateOf(PackConflictStrategy.KEEP_COPY) }
    var showSources by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.board_import_title)) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(AppSpacing.sm),
            ) {
                Text(inspected.envelope.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text(
                    stringResource(
                        R.string.board_import_summary,
                        inspected.presetCount,
                        inspected.skinCount,
                        inspected.iconPackCount,
                        inspected.blueprintCount,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                if (inspected.containsCustomScript) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.errorContainer,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(AppSpacing.sm), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                stringResource(R.string.board_import_script_warning_title),
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                            )
                            Text(
                                stringResource(R.string.board_import_script_warning_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                            )
                            TextButton(onClick = { showSources = !showSources }) {
                                Text(stringResource(R.string.board_import_view_source, inspected.scriptPreviews.size))
                            }
                            if (showSources) {
                                inspected.scriptPreviews.forEach { preview ->
                                    Surface(
                                        shape = RoundedCornerShape(8.dp),
                                        color = MaterialTheme.colorScheme.surface,
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Column(Modifier.padding(AppSpacing.xs), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                            Text(
                                                "${preview.title} (${preview.itemId})",
                                                style = MaterialTheme.typography.labelSmall,
                                                fontWeight = FontWeight.SemiBold,
                                            )
                                            SelectionContainer {
                                                Text(
                                                    preview.source.take(4000),
                                                    fontFamily = FontFamily.Monospace,
                                                    fontSize = 10.sp,
                                                    lineHeight = 14.sp,
                                                    modifier = Modifier.heightIn(max = 180.dp).verticalScroll(rememberScrollState()),
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                if (inspected.conflicts.isNotEmpty()) {
                    Text(
                        stringResource(R.string.board_import_conflicts, inspected.conflicts.size),
                        style = MaterialTheme.typography.labelLarge,
                    )
                    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                        listOf(
                            PackConflictStrategy.KEEP_COPY to R.string.board_import_conflict_keep,
                            PackConflictStrategy.OVERWRITE to R.string.board_import_conflict_overwrite,
                            PackConflictStrategy.SKIP to R.string.board_import_conflict_skip,
                        ).forEachIndexed { idx, (strategy, labelRes) ->
                            SegmentedButton(
                                selected = conflictStrategy == strategy,
                                onClick = { conflictStrategy = strategy },
                                shape = SegmentedButtonDefaults.itemShape(idx, 3),
                            ) {
                                Text(stringResource(labelRes), fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(conflictStrategy) }) {
                Text(stringResource(R.string.board_import_confirm))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

/** The assistant's default board name, for its detail page. */
@OptIn(ExperimentalCoroutinesApi::class)
@Composable
internal fun assistantDefaultBoardName(assistantId: String): String {
    val repository: BoardRepository = koinInject()
    val name by remember(assistantId) {
        repository.observeAssistantBinding(assistantId).flatMapLatest { binding ->
            binding?.let { repository.observeBoard(it.boardId).map { board -> board?.name } } ?: flowOf(null)
        }
    }.collectAsStateWithLifecycle(null)
    return name ?: stringResource(R.string.board_assistant_none)
}

@Composable
private fun BoardUsage(repository: BoardRepository, boardId: String) {
    val usage by remember(boardId) { repository.observeUsage(boardId) }.collectAsStateWithLifecycle(0 to 0)
    Text(
        stringResource(R.string.board_library_bindings, usage.first, usage.second),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** [selected] is null outside assistant mode, where rows have no radio. */
@Composable
private fun BoardRowActions(selected: Boolean?, onPreview: () -> Unit, onRename: () -> Unit, onDelete: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (selected != null) RadioButton(selected = selected, onClick = null)
        Box {
            IconButton(onClick = { menu = true }) { Icon(HugeIcons.MoreVertical, contentDescription = null) }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text(stringResource(R.string.board_library_preview)) }, onClick = { menu = false; onPreview() })
                DropdownMenuItem(text = { Text(stringResource(R.string.board_rename)) }, onClick = { menu = false; onRename() })
                DropdownMenuItem(text = { Text(stringResource(R.string.board_delete)) }, onClick = { menu = false; onDelete() })
            }
        }
    }
}

@Composable
private fun NewBoardDialog(defaultName: String, onDismiss: () -> Unit, onCreate: (String, BoardTemplate) -> Unit) {
    var name by remember { mutableStateOf(defaultName) }
    val templates by rememberBoardTemplates()
    var picked by remember { mutableStateOf<String?>(null) }
    val template = templates.firstOrNull { it.id == picked } ?: templates.firstOrNull()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.board_library_new)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(R.string.board_name)) },
                    singleLine = true,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    templates.forEach { option ->
                        FilterChip(
                            selected = template?.id == option.id,
                            onClick = { picked = option.id },
                            label = { Text(option.name) },
                        )
                    }
                }
                template?.description?.takeIf { it.isNotEmpty() }?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        },
        confirmButton = {
            TextButton(enabled = name.isNotBlank() && template != null, onClick = { onCreate(name.trim(), template!!) }) {
                Text(stringResource(R.string.confirm))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}
