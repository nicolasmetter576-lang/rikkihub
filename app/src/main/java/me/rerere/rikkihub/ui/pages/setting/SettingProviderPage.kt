package me.rerere.rikkihub.ui.pages.setting

import androidx.compose.ui.graphics.Color
import me.rerere.rikkihub.ui.theme.LocalAmoledStrong
import androidx.compose.ui.graphics.lerp
import me.rerere.rikkihub.ui.theme.LocalIconPack
import me.rerere.rikkihub.ui.components.ui.ComposerModelIcon
import me.rerere.rikkihub.utils.computeAIIconByName
import me.rerere.rikkihub.ui.components.ui.inputSurface
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import me.rerere.rikkihub.ui.theme.LocalFinishes
import androidx.compose.ui.draw.alpha
import android.net.Uri
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Camera01
import me.rerere.hugeicons.stroke.DragDropHorizontal
import me.rerere.hugeicons.stroke.Image02
import me.rerere.hugeicons.stroke.FileImport
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Search01
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.hugeicons.stroke.Cancel01
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.Card
import androidx.compose.material3.CardDefaults
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkihub.ui.components.ui.AppTopBar
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import me.rerere.rikkihub.ui.components.ui.Switch
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.datastore.BuiltInDescription
import me.rerere.rikkihub.data.datastore.BuiltInShortDescription
import me.rerere.rikkihub.data.datastore.RECOMMENDED_PROVIDERS
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.components.ui.AutoAIIcon
import me.rerere.rikkihub.ui.components.ui.QRCodeScannerDialog
import me.rerere.rikkihub.ui.components.ui.decodeProviderSetting
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.context.LocalDetail
import me.rerere.rikkihub.ui.context.LocalDirectory
import me.rerere.rikkihub.ui.components.ui.directorySelection
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.hooks.useEditState
import me.rerere.rikkihub.ui.pages.setting.components.ProviderConfigure
import me.rerere.rikkihub.ui.theme.CustomColors
import me.rerere.rikkihub.ui.theme.compactSheetTitle
import me.rerere.rikkihub.utils.ImageUtils
import me.rerere.rikkihub.utils.plus
import org.koin.androidx.compose.koinViewModel
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState
import kotlin.uuid.Uuid
import me.rerere.rikkihub.ui.theme.AppSpacing
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.ui.graphics.Shape
import me.rerere.rikkihub.ui.components.ui.CardGroupDivider
import me.rerere.rikkihub.ui.components.ui.cardGroupItemShape
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import me.rerere.rikkihub.ui.components.ui.CardGroupCorner

internal data class ProviderSearchResolution(
    val searchQuery: String,
    val scrollIndex: Int,
    val highlightId: Uuid?,
)

internal fun resolveCodexProviderSearch(
    providers: List<ProviderSetting>,
    codexLabel: String,
): ProviderSearchResolution {
    val matches = providers.filter {
        it is ProviderSetting.Codex || it.name.trim().equals(codexLabel, ignoreCase = true)
    }
    val target = matches.singleOrNull()
    return when {
        target != null -> ProviderSearchResolution(
            searchQuery = "",
            scrollIndex = providers.indexOfFirst { it.id == target.id },
            highlightId = target.id,
        )
        matches.size > 1 -> ProviderSearchResolution(
            searchQuery = codexLabel,
            scrollIndex = 0,
            highlightId = null,
        )
        else -> ProviderSearchResolution(
            searchQuery = "",
            scrollIndex = 0,
            highlightId = null,
        )
    }
}

internal fun filterProviders(
    providers: List<ProviderSetting>,
    searchQuery: String,
    codexLabel: String,
): List<ProviderSetting> {
    val query = searchQuery.trim()
    if (query.isEmpty()) return providers
    return providers.filter {
        it.name.contains(query, ignoreCase = true) ||
            (it is ProviderSetting.Codex && query.equals(codexLabel, ignoreCase = true))
    }
}

@Composable
fun SettingProviderPage(vm: SettingVM = koinViewModel()) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val navController = LocalNavController.current
    var searchQuery by rememberSaveable { mutableStateOf("") }
    val lazyListState = rememberLazyListState()
    val coroutineScope = rememberCoroutineScope()
    val selected = if (LocalDirectory.current) (LocalDetail.current as? Screen.SettingProviderDetail)?.providerId else null
    val codex = stringResource(R.string.codex_provider)
    val request = navController.settingSearch?.takeIf {
        it.screen == Screen.SettingProvider && it.key == R.string.codex_provider
    }
    var highlighted by remember(request) { mutableStateOf<Uuid?>(null) }
    // LazyColumn anchors the old first row by key, which can hide the row moved above it
    // or leave the new first row scrolled off the top when row 0 moves down.
    var movingToTop by remember { mutableStateOf<Uuid?>(null) }

    LaunchedEffect(request, settings.init) {
        if (request == null || settings.init) return@LaunchedEffect
        try {
            movingToTop = null
            val resolution = resolveCodexProviderSearch(settings.providers, codex)
            searchQuery = resolution.searchQuery
            withFrameNanos { }
            withFrameNanos { }
            lazyListState.requestScrollToItem(resolution.scrollIndex)
            if (resolution.highlightId != null) {
                highlighted = resolution.highlightId
                delay(1800)
            }
        } finally {
            if (navController.settingSearch === request) {
                highlighted = null
                navController.settingSearch = null
            }
        }
    }
    val currentSearchQuery by rememberUpdatedState(searchQuery)
    fun changeSearch(value: String) {
        highlighted = null
        if (navController.settingSearch === request) navController.settingSearch = null
        if (value.trim() != searchQuery.trim()) {
            movingToTop = null
            lazyListState.requestScrollToItem(0)
        }
        searchQuery = value
    }

    val firstId = settings.providers.firstOrNull()?.id
    LaunchedEffect(firstId, movingToTop) {
        val target = movingToTop ?: return@LaunchedEffect
        if (firstId == target && searchQuery.isBlank()) {
            lazyListState.requestScrollToItem(0)
            movingToTop = null
        }
    }

    fun moveProvider(id: Uuid, step: Int): Boolean {
        val query = currentSearchQuery
        reorderProvidersByStep(vm.settings.value.providers, query, id, step) ?: return false
        coroutineScope.launch {
            var movedTop: Uuid? = null
            val saved = vm.saveProvider { latest ->
                val reordered = reorderProvidersByStep(latest.providers, query, id, step)
                movedTop = topProviderIdAfterReorder(latest.providers, reordered)
                reordered?.let { latest.copy(providers = it) } ?: latest
            }.await()
            if (saved && movedTop != null) movingToTop = movedTop
        }
        return true
    }

    val reorderableState = rememberReorderableLazyListState(lazyListState) { from, to ->
        // Search indices belong to the visible subset, not the stored provider list.
        // 按 key 在最新的提供商列表上重放，期间后台写回的模型列表等不会被旧快照覆盖
        val query = currentSearchQuery
        reorderProvidersByKey(vm.settings.value.providers, query, from.key, to.key)
            ?: return@rememberReorderableLazyListState
        coroutineScope.launch {
            var movedTop: Uuid? = null
            val saved = vm.saveProvider { latest ->
                val reordered = reorderProvidersByKey(latest.providers, query, from.key, to.key)
                movedTop = topProviderIdAfterReorder(latest.providers, reordered)
                reordered?.let { latest.copy(providers = it) } ?: latest
            }.await()
            if (saved && movedTop != null) movingToTop = movedTop
        }.join()
    }

    val filteredProviders = remember(settings.providers, searchQuery, codex) {
        filterProviders(settings.providers, searchQuery, codex)
    }

    // 设置是异步写入的，等新提供商真正出现在列表里再滚过去。
    // 列表按 key 记住滚动位置，新项插在顶部时不滚动的话会被挤出视口，用户看不见
    var pendingScrollId by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(pendingScrollId, filteredProviders) {
        val id = pendingScrollId ?: return@LaunchedEffect
        val index = filteredProviders.indexOfFirst { it.id.toString() == id }
        if (index >= 0) {
            lazyListState.animateScrollToItem(index)
            pendingScrollId = null
        }
    }

    fun addProvider(provider: ProviderSetting) {
        // 搜索词可能把新提供商过滤掉
        searchQuery = ""
        pendingScrollId = provider.id.toString()
        vm.updateSettings { latest -> latest.copy(providers = listOf(provider) + latest.providers) }
    }

    Scaffold(
        topBar = {
            AppTopBar(
                title = {
                    Text(text = stringResource(R.string.setting_provider_page_title))
                },
                navigationIcon = {
                    BackButton()
                },
                actions = {
                    RecommendProviderButton { provider ->
                        addProvider(provider.copyProvider(Uuid.random()))
                    }
                    ImportProviderButton {
                        addProvider(it.copyProvider(Uuid.random()))
                    }
                    AddButton {
                        addProvider(it)
                    }
                },
            )
        },
        containerColor = LocalFinishes.current.linen,
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = innerPadding.calculateTopPadding())
        ) {
            val colors = MaterialTheme.colorScheme
            Row(
                Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                    .fillMaxWidth().inputSurface().heightIn(min = 42.dp).padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(HugeIcons.Search01, null, Modifier.size(18.dp), colors.onSurfaceVariant)
                val searchLabel = stringResource(R.string.setting_provider_page_search_providers)
                BasicTextField(
                    value = searchQuery,
                    onValueChange = ::changeSearch,
                    modifier = Modifier.weight(1f).semantics { contentDescription = searchLabel },
                    textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.onSurface),
                    cursorBrush = SolidColor(colors.primary),
                    singleLine = true,
                    decorationBox = { input ->
                        Box(Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
                            if (searchQuery.isEmpty()) Text(
                                searchLabel,
                                modifier = Modifier.clearAndSetSemantics {},
                                style = MaterialTheme.typography.bodyMedium,
                                color = colors.onSurfaceVariant,
                            )
                            input()
                        }
                    },
                )
                if (searchQuery.isNotEmpty()) {
                    IconButton(onClick = { changeSearch("") }, modifier = Modifier.size(32.dp)) {
                        Icon(HugeIcons.Cancel01, stringResource(R.string.setting_page_search_clear))
                    }
                }
            }

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .imePadding(),
                contentPadding = PaddingValues(horizontal = AppSpacing.sm, vertical = 8.dp) +
                    PaddingValues(bottom = innerPadding.calculateBottomPadding()),
                state = lazyListState,
            ) {
                if (settings.providers.isNotEmpty() && filteredProviders.isEmpty()) {
                    item {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(top = 16.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text(
                                stringResource(R.string.setting_provider_page_search_no_result),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            TextButton(onClick = { changeSearch("") }) {
                                Text(stringResource(R.string.setting_page_search_clear))
                            }
                        }
                    }
                }
                itemsIndexed(filteredProviders, key = { _, provider -> provider.id }) { index, provider ->
                    ReorderableItem(
                        state = reorderableState,
                        key = provider.id
                    ) { isDragging ->
                        ProviderItem(
                            modifier = Modifier
                                .scale(if (isDragging) 0.95f else 1f)
                                .directorySelection(selected == provider.id.toString() || highlighted == provider.id)
                                .fillMaxWidth(),
                            provider = provider,
                            shape = cardGroupItemShape(index, filteredProviders.size),
                            divider = index > 0,
                            onEnabledChange = { enabled ->
                                vm.updateSettings { latest ->
                                    latest.copy(providers = latest.providers.map {
                                        if (it.id == provider.id) it.copyProvider(enabled = enabled) else it
                                    })
                                }
                            },
                            dragHandle = {
                                val haptic = LocalHapticFeedback.current
                                val label = stringResource(R.string.setting_provider_page_reorder, provider.name)
                                val up = stringResource(R.string.assistive_move_up)
                                val down = stringResource(R.string.assistive_move_down)
                                val canMove = searchQuery.isBlank() && filteredProviders.size > 1
                                val actions = buildList {
                                    if (canMove && index > 0) {
                                        add(CustomAccessibilityAction(up) { moveProvider(provider.id, -1) })
                                    }
                                    if (canMove && index < filteredProviders.lastIndex) {
                                        add(CustomAccessibilityAction(down) { moveProvider(provider.id, 1) })
                                    }
                                }
                                Box(
                                    modifier = Modifier
                                        .size(48.dp)
                                        .longPressDraggableHandle(
                                            enabled = canMove,
                                            onDragStarted = {
                                                haptic.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
                                            },
                                            onDragStopped = {
                                                haptic.performHapticFeedback(HapticFeedbackType.GestureEnd)
                                            }
                                        )
                                        .semantics {
                                            contentDescription = label
                                            if (!canMove) disabled()
                                            customActions = actions
                                        }
                                        .onKeyEvent { event ->
                                            if (!canMove || event.type != KeyEventType.KeyDown) return@onKeyEvent false
                                            when (event.key) {
                                                Key.DirectionUp -> index > 0 && moveProvider(provider.id, -1)
                                                Key.DirectionDown -> index < filteredProviders.lastIndex && moveProvider(provider.id, 1)
                                                else -> false
                                            }
                                        }
                                        .focusable(enabled = canMove)
                                        .alpha(if (canMove) 1f else .38f),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        imageVector = HugeIcons.DragDropHorizontal,
                                        contentDescription = null,
                                    )
                                }
                            },
                            onClick = {
                                navController.navigate(Screen.SettingProviderDetail(providerId = provider.id.toString()))
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun RecommendProviderButton(
    onAdd: (ProviderSetting) -> Unit
) {
    val toaster = LocalToaster.current
    var showSheet by remember { mutableStateOf(false) }
    val importSuccessMessage = stringResource(R.string.setting_provider_page_import_success)

    IconButton(
        onClick = { showSheet = true }
    ) {
        Icon(HugeIcons.Sparkles, contentDescription = stringResource(R.string.setting_provider_page_recommend))
    }

    if (showSheet) {
        ModalBottomSheet(
            onDismissRequest = { showSheet = false },
            sheetState = rememberBottomSheetState(
                initialValue = SheetValue.Hidden,
                enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)
            )
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = stringResource(R.string.setting_provider_page_recommend),
                    style = MaterialTheme.typography.compactSheetTitle,
                    modifier = Modifier.padding(bottom = 4.dp)
                )
                Column(
                    modifier = Modifier
                        .clip(RoundedCornerShape(CardGroupCorner))
                        .background(CustomColors.listItemColors.containerColor)
                ) {
                    RECOMMENDED_PROVIDERS.forEachIndexed { index, provider ->
                        if (index > 0) CardGroupDivider()
                        RecommendProviderItem(
                            provider = provider,
                            onAdd = {
                                onAdd(provider)
                                toaster.show(
                                    importSuccessMessage,
                                    type = ToastType.Success
                                )
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun RecommendProviderItem(
    provider: ProviderSetting,
    onAdd: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(AppSpacing.sm),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AutoAIIcon(
            provider = provider,
            modifier = Modifier.size(40.dp)
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = provider.name,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            ProvideTextStyle(MaterialTheme.typography.labelSmall) {
                CompositionLocalProvider(LocalContentColor provides LocalContentColor.current.copy(alpha = 0.7f)) {
                    provider.BuiltInDescription()
                }
            }
        }
        IconButton(onClick = onAdd) {
            Icon(HugeIcons.Add01, contentDescription = stringResource(R.string.setting_provider_page_add))
        }
    }
}

@Composable
private fun ImportProviderButton(
    onAdd: (ProviderSetting) -> Unit
) {
    val toaster = LocalToaster.current
    val context = LocalContext.current
    var showImportDialog by remember { mutableStateOf(false) }
    var showScanner by remember { mutableStateOf(false) }

    if (showScanner) {
        QRCodeScannerDialog(
            onResult = { content ->
                showScanner = false
                handleScannedQRCode(content, onAdd, toaster, context)
            },
            onPermissionDenied = {
                showScanner = false
                toaster.show(context.getString(R.string.setting_provider_page_no_permission), type = ToastType.Error)
            },
            onError = { error ->
                showScanner = false
                toaster.show(
                    context.getString(R.string.setting_provider_page_scan_error, error.message ?: error.toString()),
                    type = ToastType.Error
                )
            },
            onDismissRequest = { showScanner = false },
        )
    }

    val pickImageLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        uri?.let {
            handleImageQRCode(it, onAdd, toaster, context)
        }
    }

    IconButton(
        onClick = {
            showImportDialog = true
        }
    ) {
        Icon(HugeIcons.FileImport, stringResource(R.string.setting_provider_page_import_provider))
    }

    if (showImportDialog) {
        AlertDialog(
            onDismissRequest = { showImportDialog = false },
            title = {
                Text(
                    text = stringResource(R.string.setting_provider_page_import_dialog_title),
                    style = MaterialTheme.typography.titleMedium
                )
            },
            text = {
                Column(
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text = stringResource(R.string.setting_provider_page_import_dialog_message),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        // 主要操作：扫描二维码
                        Button(
                            onClick = {
                                showImportDialog = false
                                showScanner = true
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(56.dp),
                            shape = MaterialTheme.shapes.large
                        ) {
                            Row(
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Icon(
                                    imageVector = HugeIcons.Camera01,
                                    contentDescription = null,
                                    modifier = Modifier.size(20.dp)
                                )
                                Spacer(modifier = Modifier.width(12.dp))
                                Text(
                                    text = stringResource(R.string.setting_provider_page_scan_qr_code),
                                    style = MaterialTheme.typography.labelLarge
                                )
                            }
                        }

                        // 次要操作：从相册选择
                        OutlinedButton(
                            onClick = {
                                showImportDialog = false
                                pickImageLauncher.launch(
                                    androidx.activity.result.PickVisualMediaRequest(
                                        ActivityResultContracts.PickVisualMedia.ImageOnly
                                    )
                                )
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(56.dp),
                            shape = MaterialTheme.shapes.large
                        ) {
                            Row(
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Icon(
                                    imageVector = HugeIcons.Image02,
                                    contentDescription = null,
                                    modifier = Modifier.size(20.dp)
                                )
                                Spacer(modifier = Modifier.width(12.dp))
                                Text(
                                    text = stringResource(R.string.setting_provider_page_select_from_gallery),
                                    style = MaterialTheme.typography.labelLarge
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(
                    onClick = { showImportDialog = false },
                    shape = MaterialTheme.shapes.large
                ) {
                    Text(
                        text = stringResource(R.string.cancel),
                        style = MaterialTheme.typography.labelLarge
                    )
                }
            }
        )
    }
}

private fun handleScannedQRCode(
    content: String,
    onAdd: (ProviderSetting) -> Unit,
    toaster: me.rerere.rikkihub.ui.components.ui.toast.ToasterState,
    context: android.content.Context
) {
    runCatching {
        val setting = decodeProviderSetting(content)
        onAdd(setting)
        toaster.show(
            context.getString(R.string.setting_provider_page_import_success),
            type = ToastType.Success
        )
    }.onFailure { error ->
        toaster.show(
            context.getString(R.string.setting_provider_page_qr_decode_failed, error.message ?: ""),
            type = ToastType.Error
        )
    }
}

private fun handleImageQRCode(
    uri: Uri,
    onAdd: (ProviderSetting) -> Unit,
    toaster: me.rerere.rikkihub.ui.components.ui.toast.ToasterState,
    context: android.content.Context
) {
    runCatching {
        // 使用ImageUtils解析二维码
        val qrContent = ImageUtils.decodeQRCodeFromUri(context, uri)

        if (qrContent.isNullOrEmpty()) {
            toaster.show(
                context.getString(R.string.setting_provider_page_no_qr_found),
                type = ToastType.Error
            )
            return
        }

        val setting = decodeProviderSetting(qrContent)
        onAdd(setting)
        toaster.show(
            context.getString(R.string.setting_provider_page_import_success),
            type = ToastType.Success
        )
    }.onFailure { error ->
        toaster.show(
            context.getString(R.string.setting_provider_page_image_qr_decode_failed, error.message ?: ""),
            type = ToastType.Error
        )
    }
}


@Composable
private fun AddButton(onAdd: (ProviderSetting) -> Unit) {
    val dialogState = useEditState<ProviderSetting> {
        onAdd(it.copyProvider(name = it.name.trim()))
    }

    IconButton(
        onClick = {
            dialogState.open(ProviderSetting.OpenAI())
        }
    ) {
        Icon(HugeIcons.Add01, "Add")
    }

    if (dialogState.isEditing) {
        AlertDialog(
            onDismissRequest = {
                dialogState.dismiss()
            },
            title = {
                Text(stringResource(R.string.setting_provider_page_add_provider))
            },
            text = {
                dialogState.currentState?.let {
                    ProviderConfigure(
                        provider = it,
                        modifier = Modifier.verticalScroll(rememberScrollState()),
                    ) { newState ->
                        dialogState.currentState = newState
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        dialogState.confirm()
                    }
                ) {
                    Text(stringResource(R.string.setting_provider_page_add))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        dialogState.dismiss()
                    }
                ) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}

@Composable
private fun ProviderItem(
    provider: ProviderSetting,
    shape: Shape,
    divider: Boolean,
    modifier: Modifier = Modifier,
    onEnabledChange: (Boolean) -> Unit,
    dragHandle: @Composable () -> Unit,
    onClick: () -> Unit
) {
    Card(
        modifier = modifier,
        shape = shape,
        colors = CardDefaults.cardColors(
            containerColor = when {
                provider.enabled -> CustomColors.listItemColors.containerColor
                LocalAmoledStrong.current -> Color.Black
                else -> lerp(LocalFinishes.current.paper, MaterialTheme.colorScheme.onSurface, .08f)
            },
            contentColor = if (provider.enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
        ),
    ) {
        if (divider) CardGroupDivider()
        Row(
            modifier = Modifier.padding(vertical = 3.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier.weight(1f).clickable(onClick = onClick)
                    .heightIn(min = 48.dp).padding(start = 12.dp, end = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val badge = Modifier.size(28.dp).alpha(if (provider.enabled) 1f else .62f)
                if (LocalIconPack.current.id == "physical" && (provider.avatar != null || computeAIIconByName(provider.name) != null)) {
                    ComposerModelIcon(name = provider.name, modifier = badge, avatar = provider.avatar)
                } else {
                    AutoAIIcon(provider = provider, modifier = badge)
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(1.dp),
                ) {
                    Text(
                        text = provider.name,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    ProvideTextStyle(MaterialTheme.typography.labelSmall) {
                        CompositionLocalProvider(LocalContentColor provides LocalContentColor.current.copy(alpha = 0.7f)) {
                            when (provider) {
                                is ProviderSetting.AntigravityCli -> Text(stringResource(R.string.agy_local))
                                is ProviderSetting.Antigravity -> Text(stringResource(R.string.agy_cloud))
                                else -> provider.BuiltInShortDescription()
                            }
                        }
                    }
                    Text(
                        text = stringResource(R.string.setting_provider_page_model_count, provider.models.size),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Switch(
                checked = provider.enabled,
                onCheckedChange = onEnabledChange,
                modifier = Modifier.semantics { contentDescription = provider.name },
            )
            dragHandle()
        }
    }
}
