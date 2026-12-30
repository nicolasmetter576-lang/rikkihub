package me.rerere.rikkihub.ui.components.ai

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.unit.Dp
import me.rerere.rikkihub.ui.context.LocalToaster
import androidx.compose.foundation.background
import androidx.compose.ui.draw.alpha
import me.rerere.ai.provider.CliVision
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import androidx.compose.ui.draw.clip
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.Box
import android.content.Context
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import me.rerere.rikkihub.ui.components.ui.AssistChip
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import androidx.compose.material3.Surface
import me.rerere.rikkihub.ui.components.ui.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastAny
import androidx.compose.ui.util.fastFilter
import androidx.compose.ui.util.fastForEach
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.filterByKeywords
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.Brain02
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.DragDropHorizontal
import me.rerere.hugeicons.stroke.Favourite
import me.rerere.hugeicons.stroke.Image03
import me.rerere.hugeicons.stroke.Search01
import me.rerere.hugeicons.stroke.Text
import me.rerere.hugeicons.stroke.Tools
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.datastore.findModelById
import me.rerere.rikkihub.data.datastore.findProvider
import me.rerere.rikkihub.ui.components.ui.AutoAIIcon
import me.rerere.rikkihub.ui.components.ui.Tag
import me.rerere.rikkihub.ui.components.ui.TagType
import me.rerere.rikkihub.ui.components.ui.icons.HeartIcon
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.hooks.rememberSharedPreferenceString
import me.rerere.rikkihub.ui.theme.extendColors
import me.rerere.rikkihub.utils.toDp
import org.koin.compose.koinInject
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState
import kotlin.uuid.Uuid

/**
 * 模型选择弹层的空态分类。`enabled` 只决定选择器可见性，
 * 不影响已选模型的运行时解析，所以"全部停用"必须和"没有提供商"区分开。
 */
internal enum class ModelListEmptyReason {
    /** 一个 provider 都没有（或还在加载初始 settings） */
    NO_PROVIDERS,

    /** 有 provider，但全部被停用 */
    ALL_DISABLED,

    /** 有启用的 provider，但没有任何该类型的模型 */
    NO_MATCHING_MODELS,
}

internal fun modelListEmptyReason(
    allProviders: List<ProviderSetting>,
    type: ModelType,
    modelFilter: ((Model, ProviderSetting) -> Boolean)? = null,
): ModelListEmptyReason? {
    if (allProviders.isEmpty()) return ModelListEmptyReason.NO_PROVIDERS
    val enabledProviders = allProviders.fastFilter { it.enabled }
    if (enabledProviders.isEmpty()) return ModelListEmptyReason.ALL_DISABLED
    for (provider in allProviders) {
        if (provider.enabled && provider is ProviderSetting.AntigravityCli && type == ModelType.CHAT) return null
        if (provider.enabled && provider.models.fastAny { it.type == type && (modelFilter == null || modelFilter(it, provider)) }) {
            return null
        }
    }
    return ModelListEmptyReason.NO_MATCHING_MODELS
}

/** 模型选择里列出的提供商：已启用、且有符合条件模型（悬浮面板的模型列表也用它） */
internal fun List<ProviderSetting>.selectableFor(
    type: ModelType,
    modelFilter: ((Model, ProviderSetting) -> Boolean)? = null,
): List<ProviderSetting> =
    fastFilter { provider ->
        provider.enabled && (provider is ProviderSetting.AntigravityCli && type == ModelType.CHAT || provider.models.fastAny { model ->
            model.type == type && (modelFilter == null || modelFilter(model, provider))
        })
    }

internal enum class ModelListSetupBanner {
    NONE,
    UNCONFIGURED,
    NO_MATCHING_MODELS,
}

internal data class ModelListHeaderState(
    val showNoSearchResults: Boolean,
    val setupBanner: ModelListSetupBanner,
    val showClearInBanner: Boolean,
    val emptyReason: ModelListEmptyReason?,
) {
    val hasContent: Boolean
        get() = showNoSearchResults ||
            setupBanner != ModelListSetupBanner.NONE ||
            showClearInBanner ||
            emptyReason != null
}

internal fun matchesKeywords(text: String, query: String): Boolean {
    val keywords = query.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    if (keywords.isEmpty()) return true
    return keywords.all { text.contains(it, ignoreCase = true) }
}

internal fun filterVisibleModelListProviders(
    selectableProviders: List<ProviderSetting>,
    matchingModelsByProvider: Map<Uuid, List<Model>>,
    searchKeywords: String,
): List<ProviderSetting> {
    if (searchKeywords.isBlank()) return selectableProviders
    return selectableProviders.fastFilter { provider ->
        !matchingModelsByProvider[provider.id].isNullOrEmpty() ||
            (provider is ProviderSetting.AntigravityCli && matchesKeywords(provider.name, searchKeywords))
    }
}

internal fun modelListSetupBanner(
    allProviders: List<ProviderSetting>,
    selectableProviders: List<ProviderSetting>,
    modelType: ModelType,
    modelFilter: ((Model, ProviderSetting) -> Boolean)? = null,
    allowProviderSetup: Boolean = true,
): ModelListSetupBanner {
    if (!allowProviderSetup || modelType != ModelType.CHAT) return ModelListSetupBanner.NONE
    val unconfigured = allProviders.isNotEmpty() && allProviders.all { it.models.isEmpty() }
    val emptyReason = modelListEmptyReason(allProviders, modelType, modelFilter)
    val eligible = emptyReason == null || (unconfigured && emptyReason == ModelListEmptyReason.NO_MATCHING_MODELS)
    if (!eligible) return ModelListSetupBanner.NONE
    // An empty CLI group can install a runtime, but it cannot supply a chat model yet.
    val hasMatchingModel = selectableProviders.fastAny { provider ->
        provider.models.fastAny { model ->
            model.type == modelType && (modelFilter == null || modelFilter(model, provider))
        }
    }
    if (hasMatchingModel) return ModelListSetupBanner.NONE
    return if (unconfigured) ModelListSetupBanner.UNCONFIGURED else ModelListSetupBanner.NO_MATCHING_MODELS
}

internal fun modelListHeaderState(
    allProviders: List<ProviderSetting>,
    selectableProviders: List<ProviderSetting>,
    visibleProviders: List<ProviderSetting>,
    modelType: ModelType,
    searchKeywords: String,
    modelFilter: ((Model, ProviderSetting) -> Boolean)? = null,
    allowProviderSetup: Boolean = true,
): ModelListHeaderState {
    val emptyReason = modelListEmptyReason(allProviders, modelType, modelFilter)
    val setupBanner = modelListSetupBanner(
        allProviders = allProviders,
        selectableProviders = selectableProviders,
        modelType = modelType,
        modelFilter = modelFilter,
        allowProviderSetup = allowProviderSetup,
    )
    val searchMissed = searchKeywords.isNotBlank() && visibleProviders.isEmpty()
    return when (setupBanner) {
        ModelListSetupBanner.UNCONFIGURED -> ModelListHeaderState(
            showNoSearchResults = searchMissed,
            setupBanner = ModelListSetupBanner.UNCONFIGURED,
            showClearInBanner = false,
            emptyReason = null,
        )

        ModelListSetupBanner.NO_MATCHING_MODELS -> ModelListHeaderState(
            showNoSearchResults = false,
            setupBanner = ModelListSetupBanner.NO_MATCHING_MODELS,
            showClearInBanner = searchMissed,
            emptyReason = null,
        )

        ModelListSetupBanner.NONE -> if (emptyReason != null) {
            ModelListHeaderState(
                showNoSearchResults = false,
                setupBanner = ModelListSetupBanner.NONE,
                showClearInBanner = false,
                emptyReason = emptyReason,
            )
        } else {
            ModelListHeaderState(
                showNoSearchResults = searchMissed,
                setupBanner = ModelListSetupBanner.NONE,
                showClearInBanner = false,
                emptyReason = null,
            )
        }
    }
}

internal fun reorderFavoriteModelsById(
    favorites: List<Uuid>,
    fromId: Uuid,
    toId: Uuid,
): List<Uuid> {
    val fromIdx = favorites.indexOf(fromId)
    val toIdx = favorites.indexOf(toId)
    if (fromIdx < 0 || toIdx < 0 || fromIdx == toIdx) return favorites
    return favorites.toMutableList().apply {
        add(toIdx, removeAt(fromIdx))
    }
}

class ModelListState internal constructor(
    modelId: Uuid?,
    providers: List<ProviderSetting>,
    type: ModelType,
    modelFilter: ((Model, ProviderSetting) -> Boolean)? = null,
) {
    var modelId by mutableStateOf(modelId)
        private set

    var providers by mutableStateOf(providers)
        private set

    var type by mutableStateOf(type)
        private set

    var modelFilter by mutableStateOf(modelFilter)
        private set

    var visible by mutableStateOf(false)
        private set

    // 不能用 derivedStateOf 缓存: update() 在组合期间写入新值后,
    // derived 的缓存不一定随快照应用即时刷新, 实测会读到旧模型(图标不更新)。
    // 直接 getter 与上游一致, 每帧扫描几个 provider 的开销可忽略。
    val currentModel: Model?
        get() = modelId?.let { providers.findModelById(it) }

    val filteredProviders: List<ProviderSetting>
        get() = providers.selectableFor(type, modelFilter)

    fun open() {
        visible = true
    }

    fun close() {
        visible = false
    }

    internal fun update(
        modelId: Uuid?,
        providers: List<ProviderSetting>,
        type: ModelType,
        modelFilter: ((Model, ProviderSetting) -> Boolean)? = null,
    ) {
        this.modelId = modelId
        this.providers = providers
        this.type = type
        this.modelFilter = modelFilter
    }
}

@Composable
fun rememberModelListState(
    modelId: Uuid?,
    providers: List<ProviderSetting>,
    type: ModelType,
    modelFilter: ((Model, ProviderSetting) -> Boolean)? = null,
): ModelListState {
    return remember {
        ModelListState(
            modelId = modelId,
            providers = providers,
            type = type,
            modelFilter = modelFilter,
        )
    }.also {
        it.update(
            modelId = modelId,
            providers = providers,
            type = type,
            modelFilter = modelFilter,
        )
    }
}

@Composable
fun ModelSelector(
    modelId: Uuid?,
    providers: List<ProviderSetting>,
    type: ModelType,
    modifier: Modifier = Modifier,
    onlyIcon: Boolean = false,
    allowClear: Boolean = false,
    onClear: (() -> Unit)? = null,
    modelFilter: ((Model, ProviderSetting) -> Boolean)? = null,
    currentCliEffort: String? = null,
    onSelectWithEffort: ((Model, String?) -> Unit)? = null,
    allowProviderSetup: Boolean = true,
    onSelect: (Model) -> Unit = {},
) {
    val state = rememberModelListState(
        modelId = modelId,
        providers = providers,
        type = type,
        modelFilter = modelFilter,
    )

    val model = state.currentModel
    val modelProviderAvatar = remember(model, providers) {
        model?.findProvider(providers, checkOverwrite = false)?.avatar
    }

    if (!onlyIcon) {
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
            Row(
                Modifier.heightIn(min = 42.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(
                    onClick = {
                        state.open()
                    },
                    modifier = modifier.weight(1f, fill = false),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                ) {
                    model?.let {
                        AutoAIIcon(
                            model = it,
                            providerAvatar = modelProviderAvatar,
                            modifier = Modifier
                                .padding(end = 4.dp)
                                .size(22.dp),
                            color = Color.Transparent
                        )
                    }
                    Text(
                        text = model?.selectionLabel(providers, currentCliEffort) ?: stringResource(R.string.model_list_select_model),
                        maxLines = 1,
                        overflow = if (providers.cliFor(model?.id) != null) TextOverflow.MiddleEllipsis else TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                if (allowClear && (model != null || state.modelId != null)) {
                    IconButton(
                        modifier = Modifier.size(36.dp),
                        onClick = onClear ?: { onSelectWithEffort?.invoke(Model(), null) ?: onSelect(Model()) },
                    ) {
                        Icon(
                            imageVector = HugeIcons.Cancel01,
                            contentDescription = stringResource(R.string.chat_page_conversation_system_prompt_clear)
                        )
                    }
                }
            }
        }
    } else {
        Box(
            modifier = Modifier
                .minimumInteractiveComponentSize()
                .size(40.dp)
                .clip(CircleShape)
                .clickable(role = Role.Button) { state.open() },
            contentAlignment = Alignment.Center,
        ) {
            if (model != null) {
                AutoAIIcon(
                    model = model,
                    providerAvatar = modelProviderAvatar,
                    modifier = Modifier.size(36.dp),
                    color = Color.Transparent
                )
            } else {
                Icon(
                    imageVector = HugeIcons.Brain02,
                    contentDescription = stringResource(R.string.setting_model_page_chat_model),
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }

    ModelListSheet(
        state = state,
        currentCliEffort = currentCliEffort,
        onSelectWithEffort = onSelectWithEffort,
        allowProviderSetup = allowProviderSetup,
        onSelect = onSelect,
    )
}

@Composable
fun ModelListSheet(
    state: ModelListState,
    header: (@Composable () -> Unit)? = null,
    currentCliEffort: String? = null,
    onSelectWithEffort: ((Model, String?) -> Unit)? = null,
    allowProviderSetup: Boolean = true,
    onSelect: (Model) -> Unit = {},
) {
    if (!state.visible) return

    val coroutineScope = rememberCoroutineScope()
    val sheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)
    )

    fun dismiss() {
        coroutineScope.launch {
            sheetState.hide()
            state.close()
        }
    }

    ModalBottomSheet(
        onDismissRequest = {
            state.close()
        },
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .padding(8.dp)
                .fillMaxHeight(0.8f)
                .imePadding(),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            header?.invoke()
            ModelList(
                currentModel = state.modelId,
                selectableProviders = state.filteredProviders,
                allProviders = state.providers,
                modelType = state.type,
                modelFilter = state.modelFilter,
                currentCliEffort = currentCliEffort,
                allowEffort = onSelectWithEffort != null,
                allowProviderSetup = allowProviderSetup,
                onSelect = { model, effort ->
                    onSelectWithEffort?.invoke(model, effort) ?: onSelect(model)
                    dismiss()
                },
                onDismiss = {
                    dismiss()
                }
            )
        }
    }
}

@Composable
private fun ColumnScope.ModelList(
    currentModel: Uuid? = null,
    selectableProviders: List<ProviderSetting>,
    allProviders: List<ProviderSetting>,
    modelType: ModelType,
    modelFilter: ((Model, ProviderSetting) -> Boolean)? = null,
    currentCliEffort: String?,
    allowEffort: Boolean,
    allowProviderSetup: Boolean = true,
    onSelect: (Model, String?) -> Unit,
    onDismiss: () -> Unit
) {
    val coroutineScope = rememberCoroutineScope()
    val settingsStore = koinInject<SettingsStore>()
    val settings = settingsStore.settingsFlow
        .collectAsStateWithLifecycle()

    val settingsValue = settings.value

    val favoriteModelIds = remember(settingsValue.favoriteModels) {
        settingsValue.favoriteModels.toSet()
    }

    val allFavorites = remember(settingsValue.favoriteModels, allProviders, modelType, modelFilter) {
        // modelId → model 和 modelId → provider 的索引，避免每个收藏项都线性扫描全部 provider
        val modelsById = buildMap<Uuid, Model> {
            allProviders.forEach { p ->
                p.models.forEach { m -> putIfAbsent(m.id, m) }
            }
        }
        val providerByModelId = buildMap<Uuid, ProviderSetting> {
            allProviders.forEach { p ->
                p.models.forEach { m -> putIfAbsent(m.id, p) }
            }
        }
        settingsValue.favoriteModels.mapNotNull { modelId ->
            val model = modelsById[modelId] ?: return@mapNotNull null
            if (model.type != modelType) return@mapNotNull null
            // 停用 provider 的模型在选择器中隐藏，收藏里同样不可选
            val provider = providerByModelId[modelId]?.takeIf { it.enabled }
                ?: return@mapNotNull null
            if (modelFilter != null && !modelFilter(model, provider)) return@mapNotNull null
            model to provider
        }
    }

    var searchKeywords by remember { mutableStateOf("") }

    val collapsedProvidersPref by rememberSharedPreferenceString(MODEL_LIST_COLLAPSED_PROVIDERS_KEY, "")
    val collapsedProviders = remember(collapsedProvidersPref) {
        decodeModelListCollapsedProviders(collapsedProvidersPref)
    }
    val context = LocalContext.current
    val collapsePreferences = remember(context) {
        context.getSharedPreferences("rikkihub.preferences", Context.MODE_PRIVATE)
    }
    fun toggleCollapsed(providerId: Uuid) {
        toggleModelListProviderCollapse(
            providerId = providerId,
            searchKeywords = searchKeywords,
            readLatest = { collapsePreferences.getString(MODEL_LIST_COLLAPSED_PROVIDERS_KEY, "") },
            write = { value ->
                collapsePreferences.edit().putString(MODEL_LIST_COLLAPSED_PROVIDERS_KEY, value).apply()
            },
        )
    }

    val searchFilteredModelsByProvider = remember(selectableProviders, modelType, modelFilter, searchKeywords) {
        selectableProviders.associate { provider ->
            provider.id to provider.models
                .fastFilter { it.type == modelType && (provider is ProviderSetting.AntigravityCli || modelFilter == null || modelFilter(it, provider)) }
                .filterByKeywords(searchKeywords)
        }
    }

    val searching = searchKeywords.isNotBlank()
    val providers = filterVisibleModelListProviders(
        selectableProviders = selectableProviders,
        matchingModelsByProvider = searchFilteredModelsByProvider,
        searchKeywords = searchKeywords,
    )
    val favoriteModels = if (!searching) allFavorites else allFavorites.fastFilter { (model, provider) ->
        searchFilteredModelsByProvider[provider.id]?.any { it.id == model.id } == true
    }
    val headerState = modelListHeaderState(
        allProviders = allProviders,
        selectableProviders = selectableProviders,
        visibleProviders = providers,
        modelType = modelType,
        searchKeywords = searchKeywords,
        modelFilter = modelFilter,
        allowProviderSetup = allowProviderSetup,
    )
    // 调用方 settings 还没加载完（VM 初始值 providers=emptyList）时显示加载态，
    // 避免闪现"没有可用AI提供商"
    val isLoading = settingsValue.init ||
        (allProviders.isEmpty() && settingsValue.providers.isNotEmpty())
    val disabledProviders = allProviders.fastFilter { provider ->
        !provider.enabled && (provider is ProviderSetting.AntigravityCli && modelType == ModelType.CHAT ||
            provider.models.fastAny { it.type == modelType && (modelFilter == null || modelFilter(it, provider)) })
    }
    val prefixItemCount = if (isLoading || headerState.hasContent) 1 else 0
    val visibilityProjection = remember(
        providers, searchFilteredModelsByProvider, collapsedProviders, searchKeywords,
        favoriteModels, prefixItemCount,
    ) {
        projectModelListVisibility(
            providers = providers,
            matchingModelsByProvider = searchFilteredModelsByProvider,
            collapsedProviders = collapsedProviders,
            searchKeywords = searchKeywords,
            favoriteModelIds = favoriteModels.map { it.first.id },
            prefixItemCount = prefixItemCount,
        )
    }
    val selectedModelPosition = visibilityProjection.selectedIndex(currentModel)

    val lazyListState = rememberLazyListState(
        initialFirstVisibleItemIndex = visibilityProjection.initialScrollIndex(selectedModelPosition)
    )
    val reorderableState = rememberReorderableLazyListState(lazyListState) { from, to ->
        // 计算favorite models在列表中的位置偏移
        val favoriteStartIndex = visibilityProjection.favoriteStartIndex

        val fromIndex = from.index - favoriteStartIndex
        val toIndex = to.index - favoriteStartIndex

        // 只处理favorite models范围内的拖拽，按 ID 在最新收藏里定位重排
        if (fromIndex >= 0 && toIndex >= 0 &&
            fromIndex < favoriteModels.size && toIndex < favoriteModels.size
        ) {
            val fromId = favoriteModels[fromIndex].first.id
            val toId = favoriteModels[toIndex].first.id
            coroutineScope.launch {
                settingsStore.tryUpdate { oldSettings ->
                    oldSettings.copy(
                        favoriteModels = reorderFavoriteModelsById(oldSettings.favoriteModels, fromId, toId)
                    )
                }
            }
        }
    }
    val haptic = LocalHapticFeedback.current

    val providerPositions = visibilityProjection.providerPositions

    val cli = allProviders.filterIsInstance<ProviderSetting.AntigravityCli>().firstOrNull()
        ?.takeIf { modelType == ModelType.CHAT && (it.enabled || it == allProviders.cliFor(currentModel)) }
    val controls = cli?.let { cliCatalogControls(settingsValue, it) }
    val selected = cli?.models?.find { it.id == currentModel }
    if (selected != null && controls != null) {
        val issue = cli.issue(selected.modelId, currentCliEffort)
        if (issue != null) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(issue), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                when (issue) {
                    R.string.agy_effort_removed -> CliChoiceChip(stringResource(R.string.agy_reset), false, {
                        onSelect(selected, cli.resetUnavailableEffort(selected.modelId, currentCliEffort))
                    })
                    R.string.agy_removed -> CliChoiceChip(stringResource(R.string.agy_replace), false, {
                        searchKeywords = ""
                        coroutineScope.launch { lazyListState.scrollToItem(providerPositions[cli.id] ?: 0) }
                    })
                    R.string.agy_bind -> CliChoiceChip(stringResource(R.string.agy_bind_action), false, {
                        if (controls.current?.ready == true) controls.refresh(controls.current.id) else controls.configure()
                    })
                    else -> CliChoiceChip(stringResource(R.string.agy_configure), false, controls.configure)
                }
            }
        }
    }
    val showNotice = remember { !collapsePreferences.getBoolean("agy_catalog_notice_seen", false) }
    OutlinedTextField(
        value = searchKeywords,
        onValueChange = {
            searchKeywords = it
            lazyListState.requestScrollToItem(0)
        },
        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
        placeholder = { Text(stringResource(R.string.model_list_search_placeholder)) },
        leadingIcon = { Icon(HugeIcons.Search01, null) },
        maxLines = 1,
    )

    LazyColumn(
        state = lazyListState,
        verticalArrangement = Arrangement.spacedBy(8.dp),
        contentPadding = PaddingValues(8.dp),
        modifier = Modifier
            .weight(1f)
            .fillMaxWidth(),
    ) {
        when {
            isLoading -> {
                item {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(24.dp),
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(24.dp))
                    }
                }
            }

            headerState.hasContent -> {
                item {
                    Column(Modifier.fillMaxWidth()) {
                        if (headerState.showNoSearchResults) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    stringResource(R.string.model_list_search_no_result),
                                    modifier = Modifier.weight(1f),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                TextButton(onClick = {
                                    searchKeywords = ""
                                    lazyListState.requestScrollToItem(0)
                                }) {
                                    Text(stringResource(R.string.setting_page_search_clear))
                                }
                            }
                            if (headerState.setupBanner == ModelListSetupBanner.UNCONFIGURED) {
                                HorizontalDivider()
                            }
                        }
                        when (headerState.setupBanner) {
                            ModelListSetupBanner.UNCONFIGURED -> {
                                val navigator = LocalNavController.current
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            stringResource(R.string.setting_page_config_api_title),
                                            style = MaterialTheme.typography.titleSmall,
                                        )
                                        Text(
                                            stringResource(R.string.model_list_setup_hint),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    Button(
                                        onClick = {
                                            onDismiss()
                                            navigator.navigate(Screen.SettingProvider)
                                        },
                                        modifier = Modifier.widthIn(max = 152.dp),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                                    ) {
                                        Text(stringResource(R.string.model_list_setup_provider))
                                    }
                                }
                                if (providers.isNotEmpty()) HorizontalDivider()
                            }

                            ModelListSetupBanner.NO_MATCHING_MODELS -> {
                                val navigator = LocalNavController.current
                                if (headerState.showClearInBanner) {
                                    Column(
                                        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Text(
                                            stringResource(R.string.model_list_no_matching_models),
                                            style = MaterialTheme.typography.titleSmall,
                                        )
                                        FlowRow(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            verticalArrangement = Arrangement.spacedBy(4.dp),
                                        ) {
                                            TextButton(
                                                onClick = {
                                                    searchKeywords = ""
                                                    lazyListState.requestScrollToItem(0)
                                                },
                                            ) {
                                                Text(stringResource(R.string.setting_page_search_clear))
                                            }
                                            Button(
                                                onClick = {
                                                    onDismiss()
                                                    navigator.navigate(Screen.SettingProvider)
                                                },
                                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                                            ) {
                                                Text(stringResource(R.string.model_list_setup_provider))
                                            }
                                        }
                                    }
                                } else {
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Text(
                                            stringResource(R.string.model_list_no_matching_models),
                                            modifier = Modifier.weight(1f),
                                            style = MaterialTheme.typography.titleSmall,
                                        )
                                        Button(
                                            onClick = {
                                                onDismiss()
                                                navigator.navigate(Screen.SettingProvider)
                                            },
                                            modifier = Modifier.widthIn(max = 152.dp),
                                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                                        ) {
                                            Text(stringResource(R.string.model_list_setup_provider))
                                        }
                                    }
                                }
                                if (providers.isNotEmpty()) HorizontalDivider()
                            }

                            ModelListSetupBanner.NONE -> {
                                headerState.emptyReason?.let { reason ->
                                    ModelListEmptyState(
                                        reason = reason,
                                        modelType = modelType,
                                        canEnableHere = disabledProviders.isNotEmpty(),
                                        allowProviderSetup = allowProviderSetup,
                                        onDismiss = onDismiss,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        if (favoriteModels.isNotEmpty()) {
            stickyHeader {
                Text(
                    text = stringResource(R.string.model_list_favorite),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .padding(bottom = 4.dp, top = 8.dp)
                )
            }

            items(
                items = favoriteModels,
                key = { "favorite:" + it.first.id.toString() },
                contentType = { "favorite_model" }
            ) { (model, provider) ->
                ReorderableItem(
                    state = reorderableState,
                    key = "favorite:" + model.id.toString()
                ) { isDragging ->
                    ModelItem(
                        model = model,
                        currentCliEffort = currentCliEffort,
                        allowEffort = allowEffort,
                        onSelect = onSelect,
                        modifier = Modifier
                            .scale(if (isDragging) 0.95f else 1f)
                            .animateItem(),
                        providerSetting = provider,
                        select = model.id == currentModel,
                        onDismiss = {
                            onDismiss()
                        },
                        tail = {
                            IconButton(
                                onClick = {
                                    coroutineScope.launch {
                                        settingsStore.tryUpdate { settings ->
                                            settings.copy(
                                                favoriteModels = settings.favoriteModels.filter { it != model.id }
                                            )
                                        }
                                    }
                                }
                            ) {
                                Icon(
                                    HeartIcon,
                                    contentDescription = null,
                                    modifier = Modifier.size(20.dp),
                                    tint = MaterialTheme.colorScheme.primary,
                                )
                            }
                        },
                        dragHandle = {
                            Icon(
                                imageVector = HugeIcons.DragDropHorizontal,
                                contentDescription = null,
                                modifier = Modifier.longPressDraggableHandle(
                                    onDragStarted = {
                                        haptic.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
                                    },
                                    onDragStopped = {
                                        haptic.performHapticFeedback(HapticFeedbackType.GestureEnd)
                                    }
                                )
                            )
                        }
                    )
                }
            }
        }

        providers.fastForEach { providerSetting ->
            val section = visibilityProjection.sections.first { it.providerId == providerSetting.id }
            stickyHeader(key = "header:${providerSetting.id}") {
                Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface)) {
                    Row(
                        modifier = Modifier
                            .padding(horizontal = 8.dp)
                            .padding(bottom = 4.dp, top = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            modifier = Modifier.clickable(
                                enabled = searchKeywords.isBlank(),
                                role = Role.Button,
                                onClickLabel = stringResource(
                                    if (section.collapsed) R.string.model_list_expand_provider
                                    else R.string.model_list_collapse_provider,
                                    providerSetting.name,
                                ),
                                onClick = { toggleCollapsed(providerSetting.id) },
                            ).padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(
                                imageVector = if (section.collapsed) HugeIcons.ArrowRight01 else HugeIcons.ArrowDown01,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                                tint = MaterialTheme.colorScheme.primary,
                            )
                            Text(
                                text = providerSetting.name,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }

                        Spacer(modifier = Modifier.weight(1f))

                        if (providerSetting is ProviderSetting.AntigravityCli && controls != null) {
                            CliHostPicker(controls)
                        } else if (providerSetting is ProviderSetting.Antigravity && cli?.enabled == true) {
                            Text(stringResource(R.string.agy_cloud), style = MaterialTheme.typography.labelSmall)
                        } else ProviderBalanceText(
                            providerSetting = providerSetting,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    if (providerSetting is ProviderSetting.AntigravityCli && controls != null) {
                        Text(stringResource(R.string.agy_local), style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (!section.collapsed) {
                            if (showNotice) {
                                LaunchedEffect(Unit) { collapsePreferences.edit().putBoolean("agy_catalog_notice_seen", true).apply() }
                                Text(stringResource(R.string.agy_notice), style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            CliCatalogStatus(providerSetting, controls)
                        }
                    }
                }
            }

            items(
                items = section.visibleModels,
                key = { it.id },
                contentType = { "model" }
            ) { model ->
                val favorite = model.id in favoriteModelIds
                ModelItem(
                    model = model,
                    currentCliEffort = currentCliEffort,
                    allowEffort = allowEffort,
                    modelFilter = modelFilter,
                    onSelect = onSelect,
                    modifier = Modifier.animateItem(),
                    providerSetting = providerSetting,
                    select = currentModel == model.id,
                    onDismiss = {
                        onDismiss()
                    },
                    tail = {
                        IconButton(
                            onClick = {
                                coroutineScope.launch {
                                    settingsStore.tryUpdate { settings ->
                                        if (favorite) {
                                            settings.copy(
                                                favoriteModels = settings.favoriteModels.filter { it != model.id }
                                            )

                                        } else {
                                            settings.copy(
                                                favoriteModels = settings.favoriteModels + model.id
                                            )
                                        }
                                    }
                                }
                            }
                        ) {
                            if (favorite) {
                                Icon(
                                    HeartIcon,
                                    contentDescription = null,
                                    modifier = Modifier.size(20.dp),
                                    tint = MaterialTheme.colorScheme.primary,
                                )
                            } else {
                                Icon(
                                    imageVector = HugeIcons.Favourite,
                                    contentDescription = null,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }
                    }
                )
            }
        }

        // 停用 provider 的模型不参与选择（enabled 只影响选择器可见性，
        // 不影响已选模型的运行时解析），但列出来可以直接重新启用——
        // 否则"已停用"和"没配提供商"共用一句文案，只能干瞪眼
        if (disabledProviders.isNotEmpty()) {
            stickyHeader(key = "header:disabled") {
                Text(
                    text = stringResource(R.string.model_list_disabled_section),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 4.dp, top = 8.dp),
                )
            }
            items(
                items = disabledProviders,
                key = { "disabled:" + it.id.toString() },
                contentType = { "disabled_provider" }
            ) { provider ->
                DisabledProviderItem(
                    provider = provider,
                    onEnable = {
                        coroutineScope.launch {
                            settingsStore.tryUpdate { current ->
                                current.copy(
                                    providers = current.providers.map {
                                        if (it.id == provider.id) {
                                            it.copyProvider(enabled = true)
                                        } else it
                                    }
                                )
                            }
                        }
                    },
                )
            }
        }
    }

    // 供应商Badge行
    val providerBadgeListState = rememberLazyListState()
    LaunchedEffect(lazyListState, providerPositions, providers) {
        // 当LazyColumn滚动时，LazyRow也跟随滚动
        snapshotFlow { lazyListState.firstVisibleItemIndex }
            .distinctUntilChanged()
            .debounce(100) // 防抖处理
            .collect { index ->
                if (index > 0) {
                    val currentProvider = providerPositions.entries.findLast {
                        index >= it.value
                    }
                    val index = providers.indexOfFirst { it.id == currentProvider?.key }
                    if (index >= 0) {
                        providerBadgeListState.animateScrollToItem(index)
                    } else {
                        providerBadgeListState.requestScrollToItem(0)
                    }
                } else {
                    providerBadgeListState.requestScrollToItem(0)
                }
            }
    }
    if (providers.isNotEmpty()) {
        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 8.dp),
            state = providerBadgeListState
        ) {
            items(providers, key = { it.id }, contentType = { "provider_chip" }) { provider ->
                AssistChip(
                    onClick = {
                        val position = providerPositions[provider.id] ?: 0
                        coroutineScope.launch {
                            lazyListState.animateScrollToItem(position)
                        }
                    },
                    label = {
                        Text(provider.name)
                    },
                    leadingIcon = {
                        AutoAIIcon(provider = provider, modifier = Modifier.size(16.dp))
                    },
                )
            }
        }
    }
}

@Composable
private fun ModelListEmptyState(
    reason: ModelListEmptyReason,
    modelType: ModelType,
    canEnableHere: Boolean,
    allowProviderSetup: Boolean = true,
    onDismiss: () -> Unit,
) {
    val navController = LocalNavController.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(8.dp),
    ) {
        Text(
            text = stringResource(
                when (reason) {
                    ModelListEmptyReason.NO_PROVIDERS -> R.string.model_list_no_providers
                    ModelListEmptyReason.ALL_DISABLED -> R.string.model_list_all_disabled
                    ModelListEmptyReason.NO_MATCHING_MODELS -> R.string.model_list_no_matching_models
                }
            ),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.extendColors.gray6,
        )
        if (reason == ModelListEmptyReason.NO_MATCHING_MODELS) {
            Text(
                text = stringResource(
                    R.string.model_list_no_matching_models_hint,
                    stringResource(modelTypeNameRes(modelType)),
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.extendColors.gray6,
            )
        }
        if (allowProviderSetup && (reason != ModelListEmptyReason.ALL_DISABLED || !canEnableHere)) {
            TextButton(
                onClick = {
                    onDismiss()
                    navController.navigate(Screen.SettingProvider)
                },
            ) {
                Text(stringResource(R.string.model_list_goto_providers))
            }
        }
    }
}

internal fun modelTypeNameRes(type: ModelType): Int = when (type) {
    ModelType.CHAT -> R.string.setting_provider_page_chat_model
    ModelType.EMBEDDING -> R.string.setting_provider_page_embedding_model
    ModelType.IMAGE -> R.string.setting_provider_page_image_model
}

@Composable
private fun DisabledProviderItem(
    provider: ProviderSetting,
    onEnable: () -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface,
        )
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 5.dp, horizontal = 12.dp)
        ) {
            Surface(
                color = MaterialTheme.colorScheme.secondaryContainer,
                shape = MaterialTheme.shapes.small,
            ) {
                AutoAIIcon(
                    provider = provider,
                    modifier = Modifier
                        .padding(4.dp)
                        .size(32.dp)
                )
            }
            Text(
                text = provider.name,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Switch(
                checked = false,
                onCheckedChange = { onEnable() },
                contentDescription = provider.name,
            )
        }
    }
}

@Composable
private fun ModelItem(
    model: Model,
    providerSetting: ProviderSetting,
    select: Boolean,
    modelFilter: ((Model, ProviderSetting) -> Boolean)? = null,
    currentCliEffort: String?,
    allowEffort: Boolean,
    onSelect: (Model, String?) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    tail: @Composable RowScope.() -> Unit = {},
    dragHandle: @Composable (RowScope.() -> Unit)? = null
) {
    val navController = LocalNavController.current
    val interactionSource = remember { MutableInteractionSource() }
    val cli = providerSetting as? ProviderSetting.AntigravityCli
    val info = cli?.catalog?.get(model.modelId)
    val blocked = cli?.issue(model.modelId, null) ?: when {
        modelFilter == null || modelFilter(model, providerSetting) -> null
        info?.vision == CliVision.UNSUPPORTED &&
            (info.toolHandoff || !modelFilter(model.copy(abilities = model.abilities + ModelAbility.TOOL), providerSetting)) -> R.string.agy_text
        else -> R.string.agy_no_tools
    }
    val reason = blocked?.let { stringResource(it) }
    val toaster = LocalToaster.current
    Card(
        modifier = if (blocked != null) modifier.alpha(0.55f) else modifier,
        colors = CardDefaults.cardColors(
            containerColor = if (select) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
            contentColor = if (select) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
        )
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 5.dp, horizontal = 12.dp)
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .combinedClickable(
                        enabled = true,
                        onLongClick = {
                            onDismiss()
                            navController.navigate(
                                Screen.SettingProviderDetail(
                                    providerSetting.id.toString()
                                )
                            )
                        },
                        onClick = {
                            if (reason != null) toaster.show(reason)
                            else onSelect(model, currentCliEffort.takeIf { select })
                        },
                        interactionSource = interactionSource,
                        indication = LocalIndication.current
                    ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    shape = MaterialTheme.shapes.small,
                ) {
                    AutoAIIcon(
                        model = model,
                        providerAvatar = providerSetting.avatar,
                        modifier = Modifier
                            .padding(4.dp)
                            .size(32.dp)
                    )
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = model.displayName,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (providerSetting is ProviderSetting.Codex) CodexAvailability(model.modelId)

                    FlowRow(
                        modifier = Modifier
                            .fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        ModelTypeTag(model = model)

                        ModelModalityTag(model = model)

                        ModelAbilityTag(model = model)
                        if (cli != null && dragHandle != null) {
                            Tag(type = TagType.INFO) { Text(stringResource(R.string.agy_device)) }
                        }
                    }
                    if (reason != null) {
                        Text(reason, style = MaterialTheme.typography.labelSmall)
                    } else if (info != null) {
                        Text(stringResource(info.visionLabel()), style = MaterialTheme.typography.labelSmall)
                    }
                }
                tail()
            }
            dragHandle?.let { it() }
        }
        if (allowEffort && blocked == null && !info?.efforts.isNullOrEmpty()) {
            Box(Modifier.padding(start = 12.dp, end = 12.dp, bottom = 6.dp)) {
                CliEfforts(info, currentCliEffort, select) { onSelect(model, it) }
            }
        }
    }
}

@Composable
fun ModelTypeTag(model: Model) {
    Tag(
        type = TagType.INFO
    ) {
        Text(
            text = stringResource(modelTypeNameRes(model.type))
        )
    }
}

@Composable
fun ModelModalityTag(model: Model) {
    Tag(
        type = TagType.SUCCESS
    ) {
        model.inputModalities.fastForEach { modality ->
            Icon(
                imageVector = when (modality) {
                    Modality.TEXT -> HugeIcons.Text
                    Modality.IMAGE -> HugeIcons.Image03
                },
                contentDescription = null,
                modifier = Modifier
                    .size(LocalTextStyle.current.lineHeight.toDp())
                    .padding(1.dp)
            )
        }
        Icon(
            imageVector = HugeIcons.ArrowRight01,
            contentDescription = null,
            modifier = Modifier.size(LocalTextStyle.current.lineHeight.toDp())
        )
        model.outputModalities.fastForEach { modality ->
            Icon(
                imageVector = when (modality) {
                    Modality.TEXT -> HugeIcons.Text
                    Modality.IMAGE -> HugeIcons.Image03
                },
                contentDescription = null,
                modifier = Modifier
                    .size(LocalTextStyle.current.lineHeight.toDp())
                    .padding(1.dp)
            )
        }
    }
}

@Composable
fun ModelAbilityTag(model: Model) {
    model.abilities.fastForEach { ability ->
        when (ability) {
            ModelAbility.TOOL -> {
                Tag(
                    type = TagType.WARNING
                ) {
                    Icon(
                        imageVector = HugeIcons.Tools,
                        contentDescription = null,
                        modifier = Modifier.size(LocalTextStyle.current.lineHeight.toDp())
                    )
                }
            }

            ModelAbility.REASONING -> {
                Tag(
                    type = TagType.INFO
                ) {
                    androidx.compose.material3.Icon(
                        painter = painterResource(R.drawable.deepthink),
                        contentDescription = null,
                        modifier = Modifier.size(LocalTextStyle.current.lineHeight.toDp()),
                    )
                }
            }
        }
    }
}
