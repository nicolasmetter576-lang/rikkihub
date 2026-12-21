package me.rerere.rikkihub.ui.pages.chat.board

import me.rerere.rikkihub.ui.theme.LocalFinishes
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.produceState
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.geometry.Size
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Search01
import me.rerere.rikkihub.data.board.BoardApplyTarget
import me.rerere.rikkihub.data.board.BoardSkinResolver
import me.rerere.rikkihub.data.board.BoardSkinSpec
import me.rerere.rikkihub.data.board.SafeApplyPlan
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.context.LocalSettings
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
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.components.ui.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import me.rerere.rikkihub.ui.components.ui.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import me.rerere.rikkihub.ui.components.ui.FilterChip
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.components.ui.RadioButton
import androidx.compose.material3.Scaffold
import me.rerere.rikkihub.ui.components.ui.SegmentedButton
import me.rerere.rikkihub.ui.components.ui.segmentShape
import me.rerere.rikkihub.ui.components.ui.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import me.rerere.rikkihub.ui.components.ui.AppTopBar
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
import me.rerere.rikkihub.ui.components.ai.assistantNameFallback
import me.rerere.rikkihub.data.board.BoardAssetOrigin
import me.rerere.rikkihub.data.board.BoardIconPackSpec
import me.rerere.rikkihub.data.board.BoardPackCodec
import me.rerere.rikkihub.data.board.BoardPresetCatalog
import me.rerere.rikkihub.data.board.BoardPresetRegistry
import me.rerere.rikkihub.data.board.BoardPreviewSamples
import me.rerere.rikkihub.data.board.BoardSettings
import me.rerere.rikkihub.data.board.BoardSnapshotRenderer
import me.rerere.rikkihub.data.board.BoardTemplate
import me.rerere.rikkihub.data.board.BoardThemeMode
import me.rerere.rikkihub.data.board.BoardMode
import me.rerere.rikkihub.data.board.PackConflictStrategy
import me.rerere.rikkihub.data.board.PackInspectResult
import me.rerere.rikkihub.data.db.dao.BoardBindingRow
import me.rerere.rikkihub.data.db.entity.BoardEntity
import me.rerere.rikkihub.data.repository.BoardRepository
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.components.ui.CardGroup
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.theme.AppSpacing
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
    val skin: BoardSkinSpec? = null,
) {
    fun matches(query: String): Boolean = query.isBlank() || name.contains(query, true) ||
        id.contains(query, true) || description.contains(query, true) || tags.any { it.contains(query, true) }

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

    var searchVisible by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    val boardList = rememberLazyListState()
    val assetsList = rememberLazyListState()
    var activeTab by rememberSaveable(assistantId) { mutableIntStateOf(0) }
    var creating by rememberSaveable { mutableStateOf(false) }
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
    val filteredAssets = remember(allAssets, selectedCategory, query) {
        allAssets.filter { (selectedCategory == AssetCategoryFilter.ALL || it.filter == selectedCategory) && it.matches(query.trim()) }
    }
    val filteredBoards = remember(boards, query) { boards.filter { it.name.contains(query.trim(), true) } }

    Scaffold(
        topBar = {
            AppTopBar(
                title = {
                    if (searchVisible) {
                        AssetSearch(query) { query = it }
                    } else Text(stringResource(if (assistantId != null) R.string.board_assistant_default else R.string.board_library_title))
                },
                navigationIcon = { BackButton() },
                actions = {
                    IconButton(onClick = {
                        searchVisible = !searchVisible
                        if (!searchVisible) query = ""
                    }) {
                        Icon(if (searchVisible) HugeIcons.Cancel01 else HugeIcons.Search01, stringResource(if (searchVisible) R.string.chat_find_close else R.string.history_page_search))
                    }
                    if (assistantId != null || activeTab == 0) {
                        IconButton(onClick = { creating = true }) {
                            Icon(HugeIcons.Add01, contentDescription = stringResource(R.string.board_library_new))
                        }
                    }
                },
            )
        },
        containerColor = LocalFinishes.current.linen,
    ) { innerPadding ->
        val groupModifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp)
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            state = if (activeTab == 0) boardList else assetsList,
            contentPadding = innerPadding + PaddingValues(start = 6.dp, end = 6.dp, top = 6.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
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
                                shape = segmentShape(idx, 2),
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
                if (filteredBoards.isEmpty()) {
                    item(key = "boards_empty") {
                        Column(groupModifier.padding(horizontal = 4.dp)) {
                            Text(
                                stringResource(if (query.isBlank()) R.string.board_library_empty else R.string.board_catalog_no_results),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            FlowRow {
                                TextButton(onClick = { creating = true }) { Text(stringResource(R.string.board_library_new)) }
                                if (assistantId == null) TextButton(onClick = { activeTab = 1 }) {
                                    Text(stringResource(R.string.board_library_tab_assets))
                                }
                            }
                        }
                    }
                } else {
                    items(filteredBoards, key = { it.id }) { board ->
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
                                    val json = buildSelectedBundleJson(catalog, selectedAssetKeys, locale)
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
                    CategoryFilters(AssetCategoryFilter.entries, selectedCategory, modifier = groupModifier) { selectedCategory = it }
                }

                if (filteredAssets.isEmpty()) {
                    item(key = "assets_empty") {
                        Text(
                            stringResource(if (query.isBlank()) R.string.board_assets_empty else R.string.board_catalog_no_results),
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
        var saving by remember { mutableStateOf(false) }
        NewBoardDialog(
            saving = saving,
            defaultName = defaultName,
            onDismiss = { if (!saving) creating = false },
            onCreate = { name, template ->
                saving = true
                appScope.launch {
                    runCatching {
                        val board = repository.createPersistentBoard(
                            name, BoardSettings(templateId = template.id),
                            SafeApplyPlan(template.ops, assets = template.assets()),
                        )
                        if (assistantId != null) repository.bindAssistant(assistantId, board.id)
                    }.onSuccess {
                        creating = false
                    }.onFailure {
                        toaster.show(context.getString(R.string.board_save_failed), type = ToastType.Error)
                    }
                    saving = false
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
        var refresh by remember(board.id) { mutableIntStateOf(0) }
        var busy by remember(board.id) { mutableStateOf(false) }
        val usage by produceState<List<BoardBindingRow>?>(null, board, refresh) {
            value = null
            value = repository.boardBindings(board.id)
        }
        val assistants = LocalSettings.current.assistants
        AlertDialog(
            onDismissRequest = { if (!busy) deleting = null },
            title = { Text(stringResource(R.string.board_catalog_remove, board.name)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    if (refresh > 0) Text(stringResource(R.string.board_delete_changed), color = MaterialTheme.colorScheme.error)
                    Text(stringResource(R.string.board_catalog_loss))
                    usage?.let { bindings ->
                        val chats = bindings.mapNotNull { it.title }
                        val ids = bindings.filter { it.title == null }.map { it.id }
                        Text(stringResource(R.string.board_library_bindings, ids.size, chats.size))
                        ids.forEach { id ->
                            val owner = assistants.firstOrNull { it.id.toString() == id }
                            Text("• " + owner?.name.orEmpty().ifBlank { stringResource(assistantNameFallback(owner?.id)) })
                        }
                        chats.forEach { title -> Text("• " + title.ifBlank { stringResource(R.string.search_page_untitled) }) }
                    }
                }
            },
            confirmButton = {
                TextButton(enabled = !busy && usage != null, onClick = {
                    val shown = usage ?: return@TextButton
                    busy = true
                    appScope.launch {
                        try {
                            if (repository.deleteIfUnchanged(board, shown)) {
                                deleting = null
                            } else {
                                deleting = repository.getBoard(board.id)
                                refresh++
                            }
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            toaster.show(context.getString(R.string.board_save_failed), type = ToastType.Error)
                        } finally {
                            busy = false
                        }
                    }
                }) { Text(stringResource(R.string.board_delete), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(enabled = !busy, onClick = { deleting = null }) { Text(stringResource(R.string.cancel)) } },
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
        val subject = remember(asset, catalog, locale) { resolvePreviewSubject(asset, catalog, locale) }
        if (subject != null) {
            BoardPreviewLabSheet(
                subject = subject,
                catalog = catalog,
                boards = boards,
                repository = repository,
                registeredModuleIds = presetRegistry.registeredModuleIds,
                onDismiss = { inspectingAsset = null },
                onExport = {
                    val json = buildSelectedBundleJson(catalog, setOf(asset.selectionKey), locale)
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
                }) { Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error) }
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
        val filter = presetFilter(reg.spec.category)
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
            skin = reg.spec,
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

private fun resolvePreviewSubject(item: AssetListItem, catalog: BoardPresetCatalog, locale: java.util.Locale): PreviewLabSubject? = when (item.kind) {
    "preset" -> catalog.presets[item.id]?.let { PreviewLabSubject.Preset(it, item.name, item.description, item.tags) }
    "skin" -> catalog.skins[item.id]?.let { PreviewLabSubject.Skin(it, item.name, item.description, item.tags) }
    "blueprint" -> catalog.blueprints[item.id]?.let {
        val local = if (locale.language == "zh" && it.chineseSpec != null) it.copy(spec = it.chineseSpec) else it
        PreviewLabSubject.Blueprint(local, item.name, item.description, item.tags)
    }
    "icon-pack" -> catalog.iconPacks[item.id]?.let { PreviewLabSubject.IconPack(it, item.name, item.description, item.tags) }
    else -> null
}

private fun buildSelectedBundleJson(catalog: BoardPresetCatalog, keys: Set<String>, locale: java.util.Locale): String? {
    val presets = keys.filter { it.startsWith("preset:") }.mapNotNull { catalog.presets[it.removePrefix("preset:")]?.spec }
    val skins = keys.filter { it.startsWith("skin:") }.mapNotNull { catalog.skins[it.removePrefix("skin:")]?.spec }
    val iconPacks = keys.filter { it.startsWith("icon-pack:") }.mapNotNull { catalog.iconPacks[it.removePrefix("icon-pack:")]?.spec }
    val blueprints = keys.filter { it.startsWith("blueprint:") }.mapNotNull { key ->
        catalog.blueprints[key.removePrefix("blueprint:")]?.let { it.chineseSpec?.takeIf { locale.language == "zh" } ?: it.spec }
    }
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
            AssetThumbnail(item, iconPack, previewVars)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    item.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        stringResource(item.filter.labelRes),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (item.origin == BoardAssetOrigin.USER) {
                        AssetTagPill(text = stringResource(R.string.board_assets_origin_user), highlighted = true)
                    }
                    if (item.containsCustomScript == true) {
                        AssetTagPill(text = stringResource(R.string.board_assets_script_custom), highlighted = false, isWarning = true)
                    }
                    item.iconCount?.let { count ->
                        AssetTagPill(text = stringResource(R.string.board_assets_icon_count, count), highlighted = false)
                    }
                }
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
                                                    preview.source,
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
                                shape = segmentShape(idx, 3),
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
            IconButton(onClick = { menu = true }) { Icon(HugeIcons.MoreVertical, contentDescription = stringResource(R.string.file_manager_more)) }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text(stringResource(R.string.board_library_preview)) }, onClick = { menu = false; onPreview() })
                DropdownMenuItem(text = { Text(stringResource(R.string.board_rename)) }, onClick = { menu = false; onRename() })
                DropdownMenuItem(text = { Text(stringResource(R.string.board_delete)) }, onClick = { menu = false; onDelete() })
            }
        }
    }
}

@Composable
private fun NewBoardDialog(defaultName: String, saving: Boolean, onDismiss: () -> Unit, onCreate: (String, BoardTemplate) -> Unit) {
    var name by rememberSaveable { mutableStateOf(defaultName) }
    val templates by rememberBoardTemplates()
    var picked by rememberSaveable { mutableStateOf<String?>(null) }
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
                FlowRow(Modifier.heightIn(max = 210.dp).verticalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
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
            TextButton(enabled = !saving && name.isNotBlank() && template != null, onClick = { onCreate(name.trim(), template!!) }) {
                Text(stringResource(R.string.confirm))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

private fun presetFilter(category: String): AssetCategoryFilter = when (category.lowercase()) {
    "dock" -> AssetCategoryFilter.DOCK
    "tray" -> AssetCategoryFilter.TRAY
    "image" -> AssetCategoryFilter.IMAGE
    "map" -> AssetCategoryFilter.MAP
    else -> AssetCategoryFilter.CARD
}

internal fun presetCategory(category: String): Int = presetFilter(category).labelRes

@Composable
private fun AssetSearch(query: String, onQuery: (String) -> Unit) {
    OutlinedTextField(
        value = query,
        onValueChange = onQuery,
        modifier = Modifier.fillMaxWidth(),
        placeholder = { Text(stringResource(R.string.history_page_search)) },
        singleLine = true,
    )
}

@Composable
private fun CategoryFilters(
    categories: List<AssetCategoryFilter>,
    selected: AssetCategoryFilter,
    modifier: Modifier = Modifier,
    onSelect: (AssetCategoryFilter) -> Unit,
) {
    Row(modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        categories.forEach { category ->
            FilterChip(
                selected = selected == category,
                onClick = { onSelect(category) },
                label = { Text(stringResource(category.labelRes), maxLines = 1) },
            )
        }
    }
}

@Composable
private fun AssetThumbnail(item: AssetListItem, pack: BoardIconPackSpec?, vars: Map<String, String>) {
    val mode = rememberHostBoardThemeMode()
    val colors = remember(item.skin, mode, vars) {
        item.skin?.let { BoardSkinResolver.resolve(vars, it, mode).vars } ?: vars
    }
    val fg = parseHexColorOrNull(colors["--rk-fg"]) ?: MaterialTheme.colorScheme.onSurface
    val accent = parseHexColorOrNull(colors["--rk-accent"]) ?: MaterialTheme.colorScheme.primary
    val bg = parseHexColorOrNull(colors["--rk-bg"]) ?: MaterialTheme.colorScheme.surface
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = bg,
        border = BorderStroke(0.5.dp, fg.copy(alpha = 0.15f)),
        modifier = Modifier.size(width = 62.dp, height = 44.dp),
    ) {
        if (pack != null && pack.icons.isNotEmpty()) {
            val box = remember(pack) { BoardPreviewSamples.parseIconViewBox(pack.viewBox) }
            Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceEvenly) {
                pack.icons.values.take(2).forEach {
                    BoardVectorIcon(it, box, pack.defaultStrokeWidth, vars, fg, Modifier.size(20.dp))
                }
            }
        } else {
            Canvas(Modifier.fillMaxSize().padding(5.dp)) {
                withTransform({
                    scale(scaleX = size.width / 52f, scaleY = size.height / 34f, pivot = Offset.Zero)
                }) {
                    drawAssetSample(item, fg, accent, bg)
                }
            }
        }
    }
}

// The miniature uses a 52 × 34 drawing area and never evaluates a template or its scripts.
private fun DrawScope.drawAssetSample(item: AssetListItem, fg: Color, accent: Color, bg: Color) {
    val faint = fg.copy(alpha = .14f)
    val muted = fg.copy(alpha = .46f)
    val tint = accent.copy(alpha = .25f)
    fun block(x: Int, y: Int, w: Int, h: Int, c: Color, radius: Float = 1.5f) {
        drawRoundRect(c, Offset(x.toFloat(), y.toFloat()), Size(w.toFloat(), h.toFloat()), CornerRadius(radius))
    }
    fun line(x: Int, y: Int, x2: Int, y2: Int, c: Color = muted, width: Float = 1.5f) {
        drawLine(c, Offset(x.toFloat(), y.toFloat()), Offset(x2.toFloat(), y2.toFloat()), width)
    }
    fun dot(x: Int, y: Int, radius: Float, c: Color = accent) {
        drawCircle(c, radius, Offset(x.toFloat(), y.toFloat()))
    }
    fun avatar(x: Int, y: Int, r: Int) {
        dot(x, y, r.toFloat(), tint)
        dot(x, y - r / 4, r * .32f)
        drawArc(accent, 180f, 180f, true, Offset(x - r * .63f, y - r * .12f), Size(r * 1.26f, r * 1.26f))
    }
    fun progress(x: Int, y: Int, w: Int, filled: Int) {
        block(x, y, w, 4, faint)
        block(x, y, filled, 4, accent)
    }
    fun clock(x: Int, y: Int, sweep: Float) {
        dot(x, y, 9f, tint)
        drawArc(accent, -90f, sweep, true, Offset(x - 9f, y - 9f), Size(18f, 18f))
        line(x, y - 9, x, y + 9, bg, .9f)
        line(x - 9, y, x + 9, y, bg, .9f)
    }
    fun image(x: Int, y: Int, w: Int, h: Int) {
        block(x, y, w, h, tint)
        dot(x + w * 3 / 4, y + h / 4, h * .12f)
        val ridge = Path().apply {
            moveTo(x.toFloat(), y + h * .92f)
            lineTo(x + w * .34f, y + h * .32f)
            lineTo(x + w * .57f, y + h * .7f)
            lineTo(x + w * .75f, y + h * .52f)
            lineTo((x + w).toFloat(), y + h * .92f)
            close()
        }
        drawPath(ridge, accent)
    }
    fun route(w: Int) {
        line(4, 26, w / 2, 7, accent)
        line(w / 2, 7, w - 5, 22, accent)
        line(w - 5, 22, 4, 26, muted, 1f)
        dot(4, 26, 3f)
        dot(w / 2, 7, 4f, fg)
        dot(w - 5, 22, 3f)
    }
    val id = item.id.takeIf { item.origin == BoardAssetOrigin.BUILTIN && item.kind == "preset" }
    when (id) {
        "card.artifact_showcase" -> {
            repeat(2) { i ->
                val x = 1 + i * 26
                block(x, 2, 23, 30, if (i == 0) tint else faint)
                block(x + 3, 6, 14, 3, fg)
                block(x + 3, 13, 17, 2, muted)
                block(x + 3, 18, 10, 2, muted)
                dot(x + 17, 26, 3.5f)
            }
        }
        "card.context_overview" -> {
            image(1, 0, 50, 17)
            block(1, 21, 22, 3, fg)
            repeat(3) { block(1 + 16 * it, 27, 13, 6, tint, 3f) }
        }
        "card.document_excerpt" -> {
            block(3, 1, 46, 32, faint)
            block(7, 5, 26, 4, fg)
            line(8, 13, 8, 28, accent, 2f)
            repeat(3) { block(12, 13 + it * 6, if (it < 2) 31 else 20, 2, muted) }
        }
        "card.entity_profile" -> {
            avatar(10, 10, 9)
            block(23, 5, 19, 4, fg)
            block(23, 13, 26, 3, muted)
            progress(2, 22, 48, 33)
            progress(2, 29, 48, 21)
        }
        "card.event_timeline" -> {
            line(6, 5, 6, 29, muted)
            repeat(3) {
                val y = 5 + it * 12
                dot(6, y, 3f, if (it == 0) accent else muted)
                block(14, y - 2, 35 - it * 6, 4, if (it == 0) fg else muted)
            }
        }
        "card.goal_tracker" -> {
            block(1, 1, 23, 6, accent)
            block(27, 1, 23, 6, faint)
            repeat(2) {
                val y = 12 + it * 12
                block(1, y, 7, 7, if (it == 0) accent else tint)
                block(13, y, 29, 2, muted)
                progress(13, y + 4, 37, 28 - it * 13)
            }
            line(2, 15, 4, 17, bg, 1f)
            line(4, 17, 7, 13, bg, 1f)
        }
        "card.metrics_panel" -> {
            repeat(3) {
                block(it * 18, 0, 15, 14, tint)
                block(it * 18 + 3, 7, 9, 4, accent)
            }
            progress(1, 19, 50, 39)
            progress(1, 27, 50, 22)
        }
        "card.relation_overview" -> repeat(2) {
            val y = 8 + it * 18
            avatar(8, y, 7)
            avatar(44, y, 7)
            line(17, y, 35, y)
            dot(26, y, 3f)
        }
        "card.relation_graph" -> {
            val nodes = listOf(7 to 8, 32 to 5, 47 to 22, 14 to 29)
            nodes.forEach { (x, y) -> line(x, y, 24, 17) }
            line(32, 5, 47, 22)
            nodes.forEach { (x, y) -> dot(x, y, 4f) }
            dot(24, 17, 6f, fg)
        }
        "card.resource_grid" -> {
            progress(1, 1, 50, 31)
            repeat(8) { i ->
                val x = 1 + i % 4 * 13
                val y = 9 + i / 4 * 13
                block(x, y, 11, 11, faint)
                if (i < 6) dot(x + 5, y + 5, 2.5f, if (i % 3 == 0) fg else accent)
            }
        }
        "card.progress_clocks" -> {
            clock(13, 13, 270f)
            clock(39, 13, 105f)
            repeat(2) { block(4 + it * 26, 27, 18, 3, muted) }
        }
        "card.clue_corkboard" -> {
            block(0, 0, 52, 34, faint)
            line(12, 6, 28, 20, accent)
            line(28, 20, 42, 7, accent)
            for ((x, y) in listOf(4 to 4, 21 to 18, 33 to 4)) {
                block(x, y, 15, 12, bg)
                dot(x + 7, y, 2f, fg)
                block(x + 3, y + 5, 9, 2, muted)
            }
        }
        "card.comm_messenger" -> {
            block(1, 1, 31, 8, tint, 4f)
            block(14, 13, 37, 8, accent, 4f)
            block(1, 25, 23, 8, tint, 4f)
        }
        "card.stat_radar" -> {
            val outer = listOf(26 to 1, 44 to 13, 37 to 32, 15 to 32, 8 to 13)
            outer.forEach { (x, y) -> line(x, y, 26, 17, faint) }
            outer.forEachIndexed { i, (x, y) ->
                val next = outer[(i + 1) % outer.size]
                line(x, y, next.first, next.second, muted, 1f)
            }
            val radar = Path().apply {
                moveTo(26f, 6f)
                lineTo(42f, 13f)
                lineTo(30f, 23f)
                lineTo(16f, 31f)
                lineTo(15f, 15f)
                close()
            }
            drawPath(radar, tint)
            drawPath(radar, accent, style = Stroke(1.7f))
        }
        "card.turn_tracker" -> repeat(3) {
            val y = it * 12
            if (it == 0) block(0, y, 52, 10, tint)
            dot(6, y + 5, 3f, if (it == 0) accent else muted)
            block(13, y + 3, 24 - it * 3, 4, fg)
            block(42, y + 3, 7, 4, muted)
        }
        "dock.context_strip" -> {
            block(0, 8, 52, 18, faint)
            dot(6, 17, 3f)
            block(12, 12, 18, 4, fg)
            block(12, 19, 23, 2, muted)
            block(39, 12, 10, 10, tint)
        }
        "dock.countdown_watch" -> {
            clock(11, 17, 225f)
            block(24, 10, 23, 4, fg)
            block(24, 18, 14, 5, accent)
        }
        "dock.entity_strip" -> repeat(3) {
            avatar(9 + it * 17, 13, 7)
            progress(2 + it * 17, 24, 14, 12 - it * 3)
        }
        "dock.goal_progress" -> {
            block(1, 8, 26, 4, fg)
            block(41, 8, 10, 4, muted)
            progress(1, 18, 50, 34)
        }
        "dock.metrics_bar" -> {
            block(0, 11, 13, 12, accent, 6f)
            repeat(2) {
                block(16 + it * 19, 11, 11, 3, muted)
                progress(16 + it * 19, 19, 16, 13 - it * 6)
            }
        }
        "dock.step_action" -> {
            line(5, 17, 27, 17)
            repeat(3) { dot(5 + it * 11, 17, 4f, if (it < 2) accent else muted) }
            block(35, 11, 16, 12, tint)
        }
        "image.focal_portrait" -> {
            block(13, 0, 26, 34, faint)
            avatar(26, 14, 10)
            block(18, 27, 16, 3, accent)
        }
        "image.framed_photo" -> {
            block(8, 0, 36, 34, faint)
            image(11, 3, 30, 21)
            block(15, 27, 19, 3, muted)
        }
        "image.media_gallery" -> repeat(4) { image(1 + it % 2 * 26, it / 2 * 18, 24, 16) }
        "image.pending_slot" -> {
            block(2, 2, 48, 30, faint)
            line(26, 9, 26, 25, accent, 2f)
            line(18, 17, 34, 17, accent, 2f)
        }
        "image.wide_banner" -> image(0, 5, 52, 24)
        "map.open_nodes" -> route(52)
        "map.grid_floorplan" -> {
            block(0, 0, 52, 34, faint)
            drawRect(fg, Offset(1f, 1f), Size(50f, 32f), style = Stroke(1.6f))
            line(26, 1, 26, 24, fg, 2f)
            line(1, 24, 16, 24, fg, 2f)
            line(22, 24, 36, 24, fg, 2f)
            line(43, 24, 51, 24, fg, 2f)
            dot(12, 12, 3f)
        }
        "map.micro_sketch" -> {
            for (x in 1..51 step 5) line(x, 0, x, 34, faint, 1f)
            for (y in 2..32 step 5) line(0, y, 52, y, faint, 1f)
            block(6, 7, 15, 10, tint)
            block(31, 17, 15, 10, tint)
            line(11, 27, 26, 27, accent, 2f)
            line(26, 27, 26, 7, accent, 2f)
            line(26, 7, 41, 7, accent, 2f)
        }
        "map.hex_region" -> {
            val hex = Path().apply {
                moveTo(0f, -7f)
                lineTo(6f, -3.5f)
                lineTo(6f, 3.5f)
                lineTo(0f, 7f)
                lineTo(-6f, 3.5f)
                lineTo(-6f, -3.5f)
                close()
            }
            for (y in 0..2) for (x in 0..2) {
                val offset = Offset(10f + 13 * x + 6.5f * (y % 2), 6.5f + y * 10.5f)
                hex.translate(offset)
                if (x == y) drawPath(hex, tint)
                drawPath(hex, accent, style = Stroke(1f))
                hex.translate(-offset)
            }
        }
        "map.free_canvas" -> {
            block(5, 2, 14, 12, tint)
            block(33, 4, 15, 11, faint)
            val river = Path().apply {
                moveTo(0f, 26f)
                cubicTo(21f, 9f, 34f, 40f, 52f, 19f)
            }
            drawPath(river, accent, style = Stroke(3.5f))
        }
        "tray.entity_quick_view" -> {
            repeat(3) { block(1 + it * 17, 1, 15, 5, if (it == 0) accent else faint) }
            avatar(12, 21, 10)
            repeat(3) { block(26, 12 + it * 7, 23 - 4 * it, 3, muted) }
        }
        "tray.memo_outline" -> {
            block(1, 1, 40, 4, fg)
            repeat(3) {
                dot(5, 11 + it * 9, 2f)
                block(11, 10 + it * 9, 39 - 6 * it, 3, muted)
            }
        }
        "tray.quick_actions" -> {
            progress(1, 2, 50, 31)
            repeat(6) { block(1 + it % 3 * 17, 11 + it / 3 * 12, 15, 9, if (it == 0) accent else tint, 3f) }
        }
        "tray.spatial_nav" -> {
            route(27)
            repeat(4) { block(30, 4 + it * 8, 20 - it * 2, 3, muted) }
        }
        else -> when (item.filter) {
            AssetCategoryFilter.SKIN -> {
                block(1, 2, 29, 4, fg)
                block(1, 10, 48, 3, muted)
                block(1, 19, 23, 14, accent)
                block(28, 19, 23, 14, tint)
            }
            AssetCategoryFilter.MAP -> route(52)
            AssetCategoryFilter.IMAGE -> image(1, 1, 50, 32)
            AssetCategoryFilter.DOCK -> progress(1, 15, 50, 32)
            else -> {
                block(1, 2, 29, 4, fg)
                block(1, 11, 50, 3, muted)
                block(1, 18, 43, 3, muted)
                block(1, 25, 25, 4, tint)
            }
        }
    }
}

@Composable
internal fun BoardCatalogSheet(
    board: ChatBoard,
    skins: Boolean,
    onDismiss: () -> Unit,
    onApplied: (panelId: String?, mode: BoardMode, revisionId: String?) -> Unit,
) {
    val registry: BoardPresetRegistry = koinInject()
    val catalog by registry.catalog.collectAsStateWithLifecycle()
    LaunchedEffect(registry) { registry.ensureLoaded() }
    val locale = LocalConfiguration.current.locales[0]
    val target = board.view
    val originalId = rememberSaveable { target?.board?.id.orEmpty() }
    val assets = remember(catalog, locale, skins) {
        buildAssetItems(catalog, locale).filter { it.kind == if (skins) "skin" else "preset" }
    }
    val vars = MaterialTheme.colorScheme.boardVars()
    var selected by rememberSaveable(skins) { mutableStateOf<String?>(null) }
    var category by rememberSaveable { mutableStateOf(AssetCategoryFilter.ALL) }
    var query by rememberSaveable { mutableStateOf("") }
    var showSearch by rememberSaveable { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val filtered = remember(assets, category, query) {
        assets.filter { (category == AssetCategoryFilter.ALL || it.filter == category) && it.matches(query.trim()) }
    }
    val activeSkin = target?.let { BoardSkinResolver.skinIdOf(it.snapshot.theme) }
    val selectedAsset = assets.firstOrNull { it.id == (selected ?: activeSkin.takeIf { skins }) }
        ?: assets.firstOrNull().takeIf { skins }
    val subject = remember(selectedAsset, catalog, locale) {
        selectedAsset?.let { resolvePreviewSubject(it, catalog, locale) }
    }
    val back: () -> Unit = {
        if (skins || selected == null) onDismiss() else selected = null
    }
    ModalBottomSheet(
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        onDismissRequest = onDismiss,
    ) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(.92f).padding(horizontal = 12.dp).padding(bottom = 8.dp)) {
            BoardWriteError(board)
            when {
                !board.viewLoaded || !catalog.loaded -> CircularProgressIndicator(Modifier.align(Alignment.CenterHorizontally))
                originalId != target?.board?.id.orEmpty() -> Text(stringResource(R.string.board_source_changed))
                assets.isEmpty() -> Text(stringResource(R.string.board_assets_empty))
                subject != null -> {
                    BoardApplyContent(
                        subject = subject, view = target, catalog = catalog, busy = board.saving, onBack = back,
                        onSubmit = { plan, mode ->
                            if (target == null) {
                                board.createFromPlan(subject.name, plan, expected = null) {
                                    onApplied(plan.allocatedPanelId, mode, null)
                                }
                            } else {
                                board.applyPlan(target, plan) { revision ->
                                    onApplied(plan.allocatedPanelId, mode, revision.id)
                                }
                            }
                        },
                    ) {
                        if (skins) Row(
                            Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            assets.forEach { skin ->
                                FilterChip(
                                    selected = skin.id == subject.id,
                                    onClick = { selected = skin.id },
                                    label = { Text(skin.name) },
                                    leadingIcon = {
                                        val tone = rememberHostBoardThemeMode()
                                        val tint = BoardSkinResolver.resolve(vars, skin.skin, tone).vars["--rk-accent"]
                                        Surface(Modifier.size(15.dp), shape = CircleShape, color = parseHexColorOrNull(tint) ?: MaterialTheme.colorScheme.primary) {}
                                    },
                                )
                            }
                        }
                    }
                }
                else -> {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f)) {
                            if (showSearch) AssetSearch(query) { query = it }
                            else Text(stringResource(R.string.board_add_panel), style = MaterialTheme.typography.titleMedium)
                        }
                        IconButton(onClick = {
                            showSearch = !showSearch
                            if (!showSearch) query = ""
                        }) {
                            Icon(if (showSearch) HugeIcons.Cancel01 else HugeIcons.Search01, stringResource(if (showSearch) R.string.chat_find_close else R.string.history_page_search))
                        }
                        IconButton(onClick = onDismiss) {
                            Icon(HugeIcons.Cancel01, stringResource(R.string.workspace_terminal_close))
                        }
                    }
                    CategoryFilters(
                        listOf(AssetCategoryFilter.ALL, AssetCategoryFilter.CARD, AssetCategoryFilter.MAP, AssetCategoryFilter.IMAGE, AssetCategoryFilter.DOCK, AssetCategoryFilter.TRAY),
                        category,
                    ) { category = it }
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        if (filtered.isEmpty()) item { Text(stringResource(R.string.board_catalog_no_results)) }
                        items(filtered, key = { it.selectionKey }) { asset ->
                            AssetListCard(
                                item = asset, iconPack = null, previewVars = vars, selectionMode = false, checked = false,
                                onClick = { selected = asset.id }, onDelete = null,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun BoardBlueprintRows(board: ChatBoard, onPicked: (name: String, guide: String, plan: SafeApplyPlan) -> Unit) {
    val registry: BoardPresetRegistry = koinInject()
    val catalog by registry.catalog.collectAsStateWithLifecycle()
    LaunchedEffect(registry) { registry.ensureLoaded() }
    val locale = LocalConfiguration.current.locales[0]
    val imports = remember(catalog, locale) {
        buildAssetItems(catalog, locale).filter { it.kind == "blueprint" && it.origin == BoardAssetOrigin.USER }
    }
    if (imports.isEmpty()) return
    var checking by remember { mutableStateOf<PreviewLabSubject.Blueprint?>(null) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(R.string.board_assets_cat_blueprint), style = MaterialTheme.typography.labelLarge)
        imports.forEach { item ->
            AssetListCard(
                item, null, MaterialTheme.colorScheme.boardVars(), selectionMode = false, checked = false,
                onClick = {
                    val subject = resolvePreviewSubject(item, catalog, locale) as PreviewLabSubject.Blueprint
                    val spec = subject.registered.spec
                    val plan = BoardPreviewSamples.buildNewBoardPlan(BoardApplyTarget.Blueprint(spec))
                    if (subject.registered.containsCustomScript || plan.requiresNewBoard) checking = subject
                    else onPicked(item.name, spec.guide, plan)
                },
                onDelete = null,
            )
        }
    }
    checking?.let { subject ->
        ModalBottomSheet(onDismissRequest = { checking = null }) {
            Box(Modifier.fillMaxWidth().fillMaxHeight(.9f).padding(horizontal = 12.dp)) {
                BoardApplyContent(
                    subject, null, catalog, busy = board.saving, onBack = { checking = null },
                    onSubmit = { plan, _ ->
                        checking = null
                        onPicked(subject.name, subject.registered.spec.guide, plan)
                    },
                )
            }
        }
    }
}
