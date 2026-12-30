package me.rerere.rikkihub.ui.pages.setting

import me.rerere.rikkihub.ui.pages.setting.components.AntigravityCliProviderConfigure
import me.rerere.rikkihub.ui.components.ui.FilledTonalIconButton
import androidx.compose.material3.IconButtonDefaults
import me.rerere.rikkihub.ui.components.ui.PageTabs
import me.rerere.rikkihub.ui.components.ui.BottomTabs
import me.rerere.rikkihub.ui.components.ui.BottomTab
import me.rerere.rikkihub.ui.theme.LocalFinishes
import me.rerere.rikkihub.ui.theme.AppSpacing
import android.util.Log
import me.rerere.ai.provider.ModelPricing
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Package01
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.hugeicons.stroke.Refresh03
import me.rerere.hugeicons.stroke.Tools
import me.rerere.hugeicons.stroke.Share01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.Cancel01
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.Card
import androidx.compose.material3.FloatingToolbarDefaults.ScreenOffset
import androidx.compose.material3.FloatingToolbarDefaults.floatingToolbarVerticalNestedScroll
import me.rerere.rikkihub.ui.components.ui.AppFloatingAction
import me.rerere.rikkihub.ui.components.ui.AppFloatingToolbar
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.IconButton
import me.rerere.rikkihub.ui.components.ui.LoadingTrack
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.MultiChoiceSegmentedButtonRow
import me.rerere.rikkihub.ui.components.ui.OutlinedCard
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import androidx.compose.material3.Scaffold
import me.rerere.rikkihub.ui.components.ui.SegmentedButton
import me.rerere.rikkihub.ui.components.ui.segmentShape
import me.rerere.rikkihub.ui.components.ui.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.SwipeToDismissBox
import me.rerere.rikkihub.ui.components.ui.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import me.rerere.rikkihub.ui.components.ui.AppTopBar
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.rerere.ai.ccdisguise.ClaudeCodeDisguiseSwitch
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.filterByKeywords
import me.rerere.ai.registry.ModelRegistry
import me.rerere.rikkihub.R
import me.rerere.rikkihub.ui.context.ConfirmDetailExit
import me.rerere.rikkihub.data.ai.ModelsDevUpdater
import me.rerere.rikkihub.ui.components.ai.ModelAbilityTag
import me.rerere.rikkihub.ui.components.ai.ModelModalityTag
import me.rerere.rikkihub.ui.components.ai.ModelTypeTag
import me.rerere.rikkihub.ui.components.ai.ProviderBalanceText
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.components.ui.AutoAIIcon
import me.rerere.rikkihub.ui.components.ui.ShareSheet
import me.rerere.rikkihub.ui.components.ui.SiliconFlowPowerByIcon
import me.rerere.rikkihub.ui.components.ui.Tag
import me.rerere.rikkihub.ui.components.ui.TagType
import me.rerere.rikkihub.ui.components.ui.rememberShareSheetState
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.hooks.useEditState
import me.rerere.rikkihub.ui.pages.assistant.detail.CustomBodies
import me.rerere.rikkihub.ui.pages.assistant.detail.CustomHeaders
import me.rerere.rikkihub.ui.pages.setting.components.CodexProviderConfigure
import me.rerere.rikkihub.ui.pages.setting.components.SiwcProviderConfigure
import me.rerere.rikkihub.ui.pages.setting.components.AntigravityProviderConfigure
import me.rerere.rikkihub.ui.pages.setting.components.DevinProviderConfigure
import me.rerere.rikkihub.ui.pages.setting.components.ProviderConfigure
import me.rerere.rikkihub.ui.pages.setting.components.ProviderConnectionTester
import me.rerere.ai.provider.effectiveQuotaQuery
import me.rerere.ai.provider.supportsCustomQuotaQuery
import me.rerere.ai.provider.withQuotaQuery
import me.rerere.rikkihub.ui.pages.setting.components.SettingProviderQuotaQuery
import me.rerere.rikkihub.ui.pages.setting.components.isUsingDefaultBaseUrl
import me.rerere.rikkihub.ui.pages.setting.components.resetBaseUrlToDefault
import me.rerere.rikkihub.ui.pages.setting.components.withProviderReferencePrices
import me.rerere.rikkihub.ui.pages.setting.components.withRefreshedOAuthModels
import me.rerere.rikkihub.ui.theme.CustomColors
import me.rerere.rikkihub.ui.theme.compactSheetTitle
import me.rerere.rikkihub.utils.plus
import me.rerere.rikkihub.utils.replaceByKey
import me.rerere.rikkihub.data.datastore.mergeObjectEdits
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState
import kotlin.uuid.Uuid
import android.net.Uri
import me.rerere.ai.provider.AIAvatar
import me.rerere.ai.provider.MAX_MODEL_CONTEXT_LENGTH
import me.rerere.rikkihub.data.files.FilesManager
import me.rerere.rikkihub.ui.components.ui.AIAvatarEditorRow
import me.rerere.rikkihub.ui.components.ui.AIAvatarPickerSheet
import me.rerere.rikkihub.ui.components.ui.rememberAIAvatarImagePicker
import me.rerere.rikkihub.utils.formatNumber
import androidx.compose.foundation.clickable
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import kotlinx.coroutines.delay
import me.rerere.rikkihub.ui.components.ui.CardGroupDivider
import me.rerere.rikkihub.ui.components.ui.cardGroupItemShape

internal fun ProviderDraft<ProviderSetting>.mergeConfiguration(current: ProviderSetting): ProviderSetting {
    require(base.id == current.id && edited.id == current.id && current::class == base::class)
    if (current == base) return edited
    if (base::class != edited::class) {
        // A type conversion is a complete configuration. Only the independent list controls can be replayed.
        require(current.copyProvider(models = base.models, enabled = base.enabled, avatar = base.avatar) == base)
        return edited.copyProvider(
            models = current.models,
            enabled = if (edited.enabled == base.enabled) current.enabled else edited.enabled,
            avatar = if (edited.avatar == base.avatar) current.avatar else edited.avatar,
        )
    }
    return mergeObjectEdits(ProviderSetting.serializer(), base, edited, current).copyProvider(
        builtIn = current.builtIn,
    )
}

@Composable
fun SettingProviderDetailPage(id: Uuid, openModels: Boolean = false, vm: SettingVM = koinViewModel()) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val navController = LocalNavController.current
    val provider = settings.providers.find { it.id == id } ?: return
    val pager = rememberPagerState(initialPage = if (openModels) 1 else 0) { 2 }
    val scope = rememberCoroutineScope()
    val toaster = LocalToaster.current
    val context = LocalContext.current

    val providerManager = koinInject<ProviderManager>()
    val pending = vm.providerDraft?.takeIf { it.base.id == id }
    val login = vm.loginDraft(id)
    val version = when (provider) {
        is ProviderSetting.Devin -> provider.clientVersion
        is ProviderSetting.Antigravity -> provider.clientVersion
        else -> null
    }
    ConfirmDetailExit(
        dirty = {
            vm.providerDraft?.let { it.base.id == id && it.base != it.edited } == true ||
                login.manualInput.isNotBlank() || login.version?.let { it.trim() != version } == true
        },
        discard = {
            vm.providerDraft = null
            login.manualInput = ""
            login.version = null
        },
    )

    // 在最新的提供商列表上只替换 / 删除这一个，其余提供商取最新值
    val onEdit = { newProvider: ProviderSetting ->
        vm.updateSettings { latest ->
            latest.copy(providers = latest.providers.replaceByKey({ it.id }, newProvider))
        }
    }
    val onModelsRefreshed = { models: List<Model> ->
        vm.updateSettings { latest -> latest.withRefreshedOAuthModels(id, models) }
    }
    val onFillReferencePrices = {
        vm.updateSettings { latest -> latest.withProviderReferencePrices(id) }
    }
    val onDelete = {
        vm.providerDraft = null
        vm.updateSettings { latest -> latest.copy(providers = latest.providers.filter { it.id != provider.id }) }
        navController.popBackStack()
    }
    var showProviderAvatarPicker by remember { mutableStateOf(false) }
    val pickAvatarImage = rememberAIAvatarImagePicker()
    val commitProviderChange: suspend ((ProviderSetting) -> ProviderSetting) -> Boolean = { change ->
        vm.saveProvider { latest ->
            latest.copy(
                providers = latest.providers.map { item ->
                    if (item.id == id) change(item) else item
                }
            )
        }.await()
    }
    val commitProviderAvatar: suspend (AIAvatar?) -> Boolean = { nextAvatar ->
        val saved = commitProviderChange { it.copyProvider(avatar = nextAvatar) }
        if (saved) {
            vm.providerDraft?.takeIf { it.base.id == id }?.let { draft ->
                vm.providerDraft = ProviderDraft(
                    base = draft.base.copyProvider(avatar = nextAvatar),
                    edited = draft.edited.copyProvider(avatar = nextAvatar),
                )
            }
        }
        saved
    }

    if (showProviderAvatarPicker) {
        AIAvatarPickerSheet(
            name = provider.name,
            currentAvatar = provider.avatar,
            onPickImage = pickAvatarImage,
            onDismiss = { showProviderAvatarPicker = false },
            onCommit = commitProviderAvatar,
        )
    }

    Scaffold(
        containerColor = LocalFinishes.current.linen,
        topBar = {
            AppTopBar(
                navigationIcon = {
                    BackButton()
                },
                title = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier
                            .clip(MaterialTheme.shapes.small)
                            .clickable { showProviderAvatarPicker = true }
                            .padding(horizontal = 4.dp, vertical = 2.dp),
                    ) {
                        AutoAIIcon(provider = provider, modifier = Modifier.size(24.dp))
                        Text(text = provider.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                },
                actions = {
                    if (provider !is ProviderSetting.Siwc && provider !is ProviderSetting.Codex && provider !is ProviderSetting.Devin &&
                        provider !is ProviderSetting.Antigravity && provider !is ProviderSetting.AntigravityCli
                    ) {
                        val shareSheetState = rememberShareSheetState()
                        ShareSheet(shareSheetState)
                        IconButton(
                            onClick = {
                                shareSheetState.show(provider)
                            }
                        ) {
                            Icon(HugeIcons.Share01, null)
                        }
                    }
                },
            )
        },
        bottomBar = {
            if (provider !is ProviderSetting.AntigravityCli) BottomTabs {
                BottomTab(
                    selected = pager.currentPage == 0,
                    label = { Text(stringResource(id = R.string.setting_provider_page_configuration)) },
                    icon = { Icon(HugeIcons.Tools, null) },
                    onClick = {
                        scope.launch {
                            pager.animateScrollToPage(0)
                        }
                    }
                )
                BottomTab(
                    selected = pager.currentPage == 1,
                    label = { Text(stringResource(id = R.string.setting_provider_page_models)) },
                    icon = { Icon(HugeIcons.Package01, null) },
                    onClick = {
                        scope.launch {
                            pager.animateScrollToPage(1)
                        }
                    }
                )
            }
        }
    ) {
        if (provider is ProviderSetting.AntigravityCli) {
            AntigravityCliProviderConfigure(
                settings = settings,
                provider = provider,
                modifier = Modifier.padding(it).consumeWindowInsets(it),
                onEditProviderAvatar = { showProviderAvatarPicker = true },
                onPickImage = pickAvatarImage,
                onCommitModelAvatar = { targetModel, nextAvatar ->
                    vm.saveProvider { latest ->
                        latest.copy(providers = latest.providers.map { item ->
                            if (item.id == id && item is ProviderSetting.AntigravityCli) {
                                item.editModel(targetModel.copy(avatar = nextAvatar))
                            } else item
                        })
                    }.await()
                },
            ) { change ->
                vm.updateSettings { latest ->
                    latest.copy(providers = latest.providers.map { item ->
                        if (item.id == id && item is ProviderSetting.AntigravityCli) change(item) else item
                    })
                }
            }
            return@Scaffold
        }
        HorizontalPager(
            state = pager,
            modifier = Modifier
                .padding(it)
                .consumeWindowInsets(it)
        ) { page ->
            if (provider is ProviderSetting.Siwc) {
                Column(modifier = Modifier.fillMaxSize()) {
                    if (page == 0) {
                        AIAvatarEditorRow(
                            name = provider.name,
                            avatar = provider.avatar,
                            onClick = { showProviderAvatarPicker = true },
                            modifier = Modifier.padding(horizontal = AppSpacing.sm, vertical = 6.dp),
                        )
                    }
                    SiwcProviderConfigure(provider, onEnable = { enabled ->
                        vm.updateSettings { latest ->
                            latest.copy(providers = latest.providers.map {
                                if (it.id == provider.id && it is ProviderSetting.Siwc) it.copy(enabled = enabled) else it
                            })
                        }
                    }, showModels = page == 1)
                }
                return@HorizontalPager
            }
            when (page) {
                0 -> Column {
                    ProviderSpendLimitRow(provider)
                    SettingProviderConfigPage(
                        provider = provider,
                        internalProvider = pending?.edited ?: provider,
                        login = login,
                        onDraft = { updated ->
                            val base = pending?.base ?: provider
                            vm.providerDraft = if (updated == base) null else ProviderDraft(base, updated)
                        },
                        onSave = { saved ->
                            val base = pending?.base ?: provider
                            val result = vm.saveProvider { latest ->
                                val current = requireNotNull(latest.providers.find { it.id == id })
                                val merged = ProviderDraft(base, saved).mergeConfiguration(current)
                                latest.copy(providers = latest.providers.replaceByKey({ it.id }, merged))
                            }
                            scope.launch {
                                if (result.await()) {
                                    providerManager.credentialPool.resetChanged(provider.id.toString(), base, saved)
                                    if (vm.providerDraft === pending) vm.providerDraft = null
                                    toaster.show(context.getString(R.string.setting_provider_page_save_success), type = ToastType.Success)
                                }
                            }
                        },
                        onModelsRefreshed = onModelsRefreshed,
                        onEdit = {
                            onEdit(it)
                            toaster.show(
                                context.getString(R.string.setting_provider_page_save_success),
                                type = ToastType.Success
                            )
                        },
                        onDelete = {
                            onDelete()
                        },
                        onEditAvatar = { showProviderAvatarPicker = true },
                    )
                }

                1 -> {
                    SettingProviderModelPage(
                        provider = provider,
                        onEdit = onEdit,
                        onCommitProvider = commitProviderChange,
                        onPickImage = pickAvatarImage,
                        onFillReferencePrices = onFillReferencePrices,
                    )
                }
            }
        }
    }
}

@Composable
private fun SettingProviderConfigPage(
    provider: ProviderSetting,
    internalProvider: ProviderSetting,
    login: SettingVM.ProviderLogin,
    onDraft: (ProviderSetting) -> Unit,
    onSave: (ProviderSetting) -> Unit,
    onEdit: (ProviderSetting) -> Unit,
    onModelsRefreshed: (List<Model>) -> Unit,
    onDelete: () -> Unit,
    onEditAvatar: () -> Unit,
) {
    if (provider is ProviderSetting.Antigravity) {
        Column(modifier = Modifier.fillMaxSize()) {
            AIAvatarEditorRow(
                name = provider.name,
                avatar = provider.avatar,
                onClick = onEditAvatar,
                modifier = Modifier.padding(horizontal = AppSpacing.sm, vertical = 6.dp),
            )
            AntigravityProviderConfigure(
                provider = provider,
                login = login,
                onEdit = onEdit,
                onModelsRefreshed = onModelsRefreshed,
            )
        }
        return
    }
    if (provider is ProviderSetting.Devin) {
        Column(modifier = Modifier.fillMaxSize()) {
            AIAvatarEditorRow(
                name = provider.name,
                avatar = provider.avatar,
                onClick = onEditAvatar,
                modifier = Modifier.padding(horizontal = AppSpacing.sm, vertical = 6.dp),
            )
            DevinProviderConfigure(
                provider = provider,
                login = login,
                onEdit = onEdit,
                onModelsRefreshed = onModelsRefreshed,
            )
        }
        return
    }
    if (provider is ProviderSetting.Codex) {
        Column(modifier = Modifier.fillMaxSize()) {
            AIAvatarEditorRow(
                name = provider.name,
                avatar = provider.avatar,
                onClick = onEditAvatar,
                modifier = Modifier.padding(horizontal = AppSpacing.sm, vertical = 6.dp),
            )
            CodexProviderConfigure(provider, onEdit)
        }
        return
    }
    var showDeleteDialog by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(AppSpacing.sm),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        AIAvatarEditorRow(
            name = provider.name,
            avatar = provider.avatar,
            onClick = onEditAvatar,
        )

        ProviderConfigure(
            provider = internalProvider,
            onEdit = onDraft,
        )

        CustomHeaders(
            headers = internalProvider.customHeaders,
            onUpdate = { onDraft(internalProvider.copyProvider(customHeaders = it)) },
        )

        if (internalProvider.supportsCustomQuotaQuery) {
            SettingProviderQuotaQuery(
                provider = internalProvider,
                query = internalProvider.effectiveQuotaQuery(),
                onEdit = { onDraft(internalProvider.withQuotaQuery(it)) },
            )
            ProviderBalanceText(providerSetting = provider, style = MaterialTheme.typography.labelSmall)
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            ProviderConnectionTester(
                internalProvider = internalProvider,
            )

            Spacer(Modifier.weight(1f))

            if (!internalProvider.builtIn) {
                IconButton(
                    onClick = {
                        showDeleteDialog = true
                    },
                ) {
                    Icon(HugeIcons.Delete01, null)
                }
            }

            IconButton(
                onClick = {
                    onDraft(internalProvider.resetBaseUrlToDefault())
                },
                enabled = !internalProvider.isUsingDefaultBaseUrl(),
            ) {
                Icon(
                    imageVector = HugeIcons.Refresh03,
                    contentDescription = stringResource(R.string.setting_model_page_reset_to_default)
                )
            }

            Button(
                onClick = {
                    val savedProvider = internalProvider.copyProvider(name = internalProvider.name.trim())
                    onSave(savedProvider)
                },
                shape = MaterialTheme.shapes.medium,
            ) {
                Text(stringResource(R.string.setting_provider_page_save))
            }
        }

        // 硅基流动图标
        if (provider is ProviderSetting.OpenAI && provider.baseUrl.contains("siliconflow.cn")) {
            SiliconFlowPowerByIcon(
                modifier = Modifier
                    .align(Alignment.CenterHorizontally)
                    .padding(vertical = 16.dp)
            )
        }
    }

    // Delete confirmation dialog
    if (showDeleteDialog) {
        AlertDialog(
            onDismissRequest = { showDeleteDialog = false },
            title = {
                Text(stringResource(R.string.confirm_delete))
            },
            text = {
                Text(stringResource(R.string.setting_provider_page_delete_dialog_text))
            },
            dismissButton = {
                TextButton(onClick = { showDeleteDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDeleteDialog = false
                        onDelete()
                    }
                ) {
                    Text(stringResource(R.string.delete))
                }
            }
        )
    }
}

@Composable
private fun SettingProviderModelPage(
    provider: ProviderSetting,
    onEdit: (ProviderSetting) -> Unit,
    onCommitProvider: suspend ((ProviderSetting) -> ProviderSetting) -> Boolean,
    onPickImage: ((Uri) -> Unit) -> Unit,
    onFillReferencePrices: () -> Unit,
) {
    ModelList(
        providerSetting = provider,
        onUpdateProvider = onEdit,
        onCommitProvider = onCommitProvider,
        onPickImage = onPickImage,
        onFillReferencePrices = onFillReferencePrices,
    )
}

@Composable
private fun ModelList(
    providerSetting: ProviderSetting,
    onUpdateProvider: (ProviderSetting) -> Unit,
    onCommitProvider: suspend ((ProviderSetting) -> ProviderSetting) -> Boolean,
    onPickImage: ((Uri) -> Unit) -> Unit,
    onFillReferencePrices: () -> Unit,
) {
    val providerManager = koinInject<ProviderManager>()
    val catalog by koinInject<ModelsDevUpdater>().status.collectAsStateWithLifecycle()
    // 增删、排序已添加的模型或修改展示头像不影响远端列表，去掉 models/avatar 再作为 key
    val listKey = remember(providerSetting) { providerSetting.copyProvider(models = emptyList(), avatar = null) }
    var refreshCount by remember { mutableIntStateOf(0) }
    val remoteModels by produceState(RemoteModels(), listKey, refreshCount) {
        value = value.copy(loading = true, error = null)
        value = try {
            val models = providerManager.getProviderByType(listKey)
                .listModels(listKey)
                .sortedBy { it.modelId }
            RemoteModels(models = models)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("ProviderModelList", "Failed to list models", e)
            // 失败时保留上次拿到的列表
            value.copy(loading = false, error = e)
        }
    }
    var expanded by rememberSaveable { mutableStateOf(true) }
    // 没填价格、但 models.dev 有参考价的聊天模型：列表顶部给一个一次填好的入口
    val unpricedCount = remember(providerSetting.models, catalog.updatedAt) {
        providerSetting.models.count { model ->
            model.type == ModelType.CHAT && (model.pricing == null || model.pricing!!.isEmpty) &&
                ModelRegistry.referencePrice(model.modelId) != null
        }
    }
    val lazyListState = rememberLazyListState()
    val reorderableLazyListState = rememberReorderableLazyListState(lazyListState) { from, to ->
        val fromIndex = providerSetting.models.indexOfFirst { it.id == from.key }
        val toIndex = providerSetting.models.indexOfFirst { it.id == to.key }
        if (fromIndex >= 0 && toIndex >= 0) onUpdateProvider(providerSetting.moveMove(fromIndex, toIndex))
    }

    Box(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .floatingToolbarVerticalNestedScroll(
                    expanded = expanded,
                    onExpand = { expanded = true },
                    onCollapse = { expanded = false },
                ),
            contentPadding = PaddingValues(AppSpacing.sm) + PaddingValues(bottom = 128.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            state = lazyListState
        ) {
            if (unpricedCount > 0) {
                item(key = "reference_prices") {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(start = AppSpacing.sm),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.setting_provider_page_pricing_fill_all_hint, unpricedCount),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = onFillReferencePrices) {
                            Text(stringResource(R.string.setting_provider_page_pricing_fill))
                        }
                    }
                }
            }
            // 模型列表
            if (providerSetting.models.isEmpty()) {
                item {
                    Column(
                        modifier = Modifier
                            .fillParentMaxHeight(0.8f)
                            .fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Text(
                            text = stringResource(R.string.setting_provider_page_no_models),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = stringResource(R.string.setting_provider_page_add_models_hint),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                        )
                    }
                }
            } else {
                itemsIndexed(providerSetting.models, key = { _, model -> model.id }) { index, item ->
                    ReorderableItem(
                        state = reorderableLazyListState,
                        key = item.id
                    ) { isDragging ->
                        ModelCard(
                            model = item,
                            shape = cardGroupItemShape(index, providerSetting.models.size),
                            divider = index > 0,
                            onDelete = {
                                onUpdateProvider(providerSetting.delModel(item))
                            },
                            onCommitEdit = { editedModel ->
                                onCommitProvider { latest -> latest.editModel(editedModel) }
                            },
                            onPickImage = onPickImage,
                            parentProvider = providerSetting,
                            modifier = Modifier
                                .longPressDraggableHandle()
                                .graphicsLayer {
                                    if (isDragging) {
                                        scaleX = 1.05f
                                        scaleY = 1.05f
                                    } else {
                                        scaleX = 1f
                                        scaleY = 1f
                                    }
                                },
                        )
                    }
                }
            }
        }
        AppFloatingToolbar(
            expanded = expanded,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .offset(y = -ScreenOffset),
        ) {
            AddModelButton(
                remoteModels = remoteModels,
                onRefresh = { refreshCount++ },
                selectedModels = providerSetting.models,
                onAddModel = {
                    onUpdateProvider(providerSetting.addModel(it))
                },
                onCommitAddModel = { addedModel ->
                    onCommitProvider { latest -> latest.addModel(addedModel) }
                },
                onPickImage = onPickImage,
                onRemoveModel = {
                    onUpdateProvider(providerSetting.delModel(it))
                },
                expanded = expanded,
                parentProvider = providerSetting,
                onUpdateProvider = onUpdateProvider
            )
        }
    }
}

private fun Model.withKnownCapabilities(): Model =
    if (ModelRegistry.recognizes(modelId)) {
        val detected = ModelRegistry.withDetectedCapabilities(this)
        if (codexManualContext == true) detected.copy(contextLength = contextLength) else detected
    } else this

@Composable
private fun ModelSettingsForm(
    model: Model,
    onModelChange: (Model) -> Unit,
    isEdit: Boolean,
    parentProvider: ProviderSetting? = null,
    onPickImage: ((Uri) -> Unit) -> Unit,
    onTrackDraftAvatarPath: ((String) -> Unit)? = null,
) {
    val pagerState = rememberPagerState { 3 }
    val scope = rememberCoroutineScope()
    val catalog by koinInject<ModelsDevUpdater>().status.collectAsStateWithLifecycle()
    val filesManager = koinInject<FilesManager>()
    var showAvatarPicker by remember { mutableStateOf(false) }

    val draftAvatarPath = model.avatar?.imagePathOrNull
    LaunchedEffect(draftAvatarPath) {
        val owner = "model-edit:${model.id}"
        if (draftAvatarPath == null) {
            filesManager.attachmentLeases.releaseExcept(owner, emptySet())
            return@LaunchedEffect
        }
        try {
            while (true) {
                filesManager.attachmentLeases.renew(draftAvatarPath, owner = owner)
                delay(3 * 60 * 1000L)
            }
        } finally {
            filesManager.attachmentLeases.releaseExcept(owner, emptySet())
        }
    }

    if (showAvatarPicker) {
        AIAvatarPickerSheet(
            name = model.modelId.ifBlank { model.displayName },
            currentAvatar = model.avatar,
            providerAvatar = parentProvider?.avatar,
            releaseLeaseOnCommit = false,
            onPickImage = onPickImage,
            onDismiss = { showAvatarPicker = false },
            onCommit = { nextAvatar ->
                nextAvatar?.imagePathOrNull?.let { onTrackDraftAvatarPath?.invoke(it) }
                onModelChange(model.copy(avatar = nextAvatar))
                true
            },
        )
    }

    fun setModelId(id: String) {
        onModelChange(model.copy(modelId = id, displayName = id).withKnownCapabilities())
    }

    Column {
        PageTabs(
            labels = listOf(
                stringResource(R.string.setting_provider_page_basic_settings),
                stringResource(R.string.setting_provider_page_advanced_settings),
                stringResource(R.string.setting_page_built_in_tools),
            ),
            selectedIndex = pagerState.currentPage,
            onSelect = { index -> scope.launch { pagerState.animateScrollToPage(index) } },
        )

        HorizontalPager(
            state = pagerState,
            modifier = Modifier.fillMaxWidth()
        ) { page ->
            when (page) {
                0 -> {
                    // 基本设置页面
                    Column(
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(vertical = 16.dp)
                            .verticalScroll(rememberScrollState())
                    ) {
                        AIAvatarEditorRow(
                            name = model.modelId.ifBlank { model.displayName },
                            avatar = model.avatar,
                            providerAvatar = parentProvider?.avatar,
                            onClick = { showAvatarPicker = true },
                        )

                        OutlinedTextField(
                            value = model.modelId,
                            onValueChange = {
                                if (!isEdit) {
                                    setModelId(it.trim())
                                }
                            },
                            label = { Text(stringResource(R.string.setting_provider_page_model_id)) },
                            modifier = Modifier.fillMaxWidth(),
                            placeholder = {
                                if (!isEdit) {
                                    Text(stringResource(R.string.setting_provider_page_model_id_placeholder))
                                }
                            },
                            enabled = !isEdit
                        )

                        OutlinedTextField(
                            value = model.displayName,
                            onValueChange = {
                                onModelChange(model.copy(displayName = it))
                            },
                            label = { Text(stringResource(if (isEdit) R.string.setting_provider_page_model_name else R.string.setting_provider_page_model_display_name)) },
                            modifier = Modifier.fillMaxWidth(),
                            placeholder = {
                                if (!isEdit) {
                                    Text(stringResource(R.string.setting_provider_page_model_display_name_placeholder))
                                }
                            }
                        )

                        ModelTypeSelector(
                            selectedType = model.type,
                            onTypeSelected = {
                                onModelChange(model.copy(type = it))
                            }
                        )

                        if (model.type == ModelType.CHAT && model.modelId.isNotBlank()) {
                            val recognized = remember(model.modelId, catalog.updatedAt) {
                                ModelRegistry.recognizes(model.modelId)
                            }
                            if (recognized) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        text = stringResource(R.string.setting_provider_page_capabilities_hint),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.weight(1f),
                                    )
                                    TextButton(onClick = { onModelChange(model.withKnownCapabilities()) }) {
                                        Text(stringResource(R.string.setting_provider_page_capabilities_fill))
                                    }
                                }
                            }
                        }

                        ModelModalitySelector(
                            model = model,
                            inputModalities = model.inputModalities,
                            onUpdateInputModalities = {
                                onModelChange(model.copy(inputModalities = it))
                            },
                            outputModalities = model.outputModalities,
                            onUpdateOutputModalities = {
                                onModelChange(model.copy(outputModalities = it))
                            }
                        )

                        if (model.type == ModelType.CHAT) {
                            ModalAbilitySelector(
                                abilities = model.abilities,
                                onUpdateAbilities = {
                                    onModelChange(model.copy(abilities = it))
                                }
                            )

                            val codex = (model.providerOverwrite ?: parentProvider) is ProviderSetting.Codex
                            if (codex) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(stringResource(R.string.codex_follow_window), Modifier.weight(1f))
                                    Switch(
                                        checked = model.codexManualContext != true,
                                        onCheckedChange = { onModelChange(model.copy(codexManualContext = !it)) },
                                    )
                                }
                            }
                            ModelContextLengthSelector(
                                contextLength = model.contextLength,
                                following = codex && model.codexManualContext != true,
                                onUpdateContextLength = {
                                    onModelChange(model.copy(contextLength = it, codexManualContext = if (codex) true else null))
                                }
                            )

                            ModelPricingEditor(
                                reference = remember(model.modelId, catalog.updatedAt) {
                                    ModelRegistry.referencePrice(model.modelId)
                                },
                                pricing = model.pricing,
                                onUpdate = { onModelChange(model.copy(pricing = it)) },
                            )
                        }
                    }
                }

                1 -> {
                    // 高级设置页面
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(AppSpacing.sm),
                        verticalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        ClaudeCodeDisguiseSwitch(
                            checked = model.ccDisguise,
                            effectiveProvider = model.providerOverwrite ?: parentProvider,
                            onCheckedChange = { enabled ->
                                onModelChange(model.copy(ccDisguise = enabled))
                            },
                            title = stringResource(R.string.setting_provider_page_cc_disguise),
                            description = stringResource(R.string.setting_provider_page_cc_disguise_desc),
                            claudeOnlyHint = stringResource(R.string.setting_provider_page_cc_disguise_claude_only),
                        )

                        ProviderOverrideSettings(
                            providerOverride = model.providerOverwrite,
                            onUpdateProviderOverride = { providerOverride ->
                                onModelChange(model.copy(providerOverwrite = providerOverride))
                            },
                            parentProvider = parentProvider
                        )

                        CustomHeaders(
                            headers = model.customHeaders,
                            onUpdate = { headers ->
                                onModelChange(model.copy(customHeaders = headers))
                            }
                        )

                        CustomBodies(
                            customBodies = model.customBodies,
                            onUpdate = { bodies ->
                                onModelChange(model.copy(customBodies = bodies))
                            }
                        )
                    }
                }

                2 -> {
                    // 内置工具页面
                    BuiltInToolsSettings(
                        tools = model.tools,
                        effectiveProvider = model.providerOverwrite ?: parentProvider,
                        modelType = model.type,
                        onUpdateTools = { tools ->
                            onModelChange(model.copy(tools = tools))
                        }
                    )
                }
            }
        }
    }
}

/** 提供商远端的可用模型列表，[error] 不为空时 [models] 是上次成功拿到的结果 */
private data class RemoteModels(
    val models: List<Model> = emptyList(),
    val loading: Boolean = false,
    val error: Throwable? = null,
)

@Composable
private fun AddModelButton(
    remoteModels: RemoteModels,
    onRefresh: () -> Unit,
    selectedModels: List<Model>,
    expanded: Boolean,
    onAddModel: (Model) -> Unit,
    onCommitAddModel: suspend (Model) -> Boolean,
    onPickImage: ((Uri) -> Unit) -> Unit,
    onRemoveModel: (Model) -> Unit,
    parentProvider: ProviderSetting,
    onUpdateProvider: (ProviderSetting) -> Unit
) {
    val dialogState = useEditState<Model> {}
    val scope = rememberCoroutineScope()
    val toaster = LocalToaster.current
    val saveFailedText = stringResource(R.string.ai_avatar_save_failed)

    Row(
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ModelPicker(
            codex = parentProvider is ProviderSetting.Codex,
            providerAvatar = parentProvider.avatar,
            remoteModels = remoteModels,
            onRefresh = onRefresh,
            selectedModels = selectedModels,
            onModelSelected = { model ->
                onAddModel(if (parentProvider is ProviderSetting.Codex) model else model.withKnownCapabilities())
            },
            onModelDeselected = { model ->
                onRemoveModel(model)
            },
            onAllModelSelected = {
                onUpdateProvider(
                    parentProvider.copyProvider(
                        models = parentProvider.models + it.filter { model ->
                            parentProvider.models.none { existing -> existing.modelId == model.modelId }
                        }.map { model ->
                            if (parentProvider is ProviderSetting.Codex) model else model.withKnownCapabilities()
                        }
                    )
                )
            },
            onAllModelDeselected = { filteredModels ->
                onUpdateProvider(
                    parentProvider.copyProvider(
                        models = parentProvider.models.filter { model ->
                            filteredModels.none { filtered -> filtered.modelId == model.modelId }
                        }
                    )
                )
            }
        )

        AppFloatingAction(
            expanded = expanded,
            icon = HugeIcons.Add01,
            label = stringResource(R.string.setting_provider_page_add_new_model),
            collapsedLabel = stringResource(R.string.setting_provider_page_add_model),
            onClick = { dialogState.open(if (parentProvider is ProviderSetting.Codex) Model(codexManualContext = false) else Model()) },
        )
    }

    if (dialogState.isEditing) {
        dialogState.currentState?.let { modelState ->
            val filesManager = koinInject<FilesManager>()
            val uploadedDraftPaths = remember(modelState.id) { mutableSetOf<String>() }
            var confirmed by remember(modelState.id) { mutableStateOf(false) }
            var savingModel by remember(modelState.id) { mutableStateOf(false) }
            val latestAvatarPath by rememberUpdatedState(modelState.avatar?.imagePathOrNull)
            DisposableEffect(modelState.id) {
                onDispose {
                    val kept = if (confirmed) latestAvatarPath else null
                    val abandoned = uploadedDraftPaths.filter { it != kept }
                    if (abandoned.isNotEmpty()) {
                        filesManager.releaseDedicatedAvatarPaths(abandoned, reason = "model-draft-discarded")
                    }
                    uploadedDraftPaths.forEach { filesManager.attachmentLeases.release(it) }
                }
            }
            val sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded))
            ModalBottomSheet(
                onDismissRequest = {
                    if (!savingModel) dialogState.dismiss()
                },
                sheetState = sheetState,
                sheetGesturesEnabled = false,
                dragHandle = {
                    IconButton(
                        enabled = !savingModel,
                        onClick = {
                            scope.launch {
                                sheetState.hide()
                                dialogState.dismiss()
                            }
                        }
                    ) {
                        Icon(HugeIcons.ArrowDown01, null)
                    }
                }
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .fillMaxHeight(0.95f)
                        .padding(AppSpacing.sm),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = stringResource(R.string.setting_provider_page_add_model),
                        style = MaterialTheme.typography.compactSheetTitle
                    )
                    Column(
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                    ) {
                        ModelSettingsForm(
                            model = modelState,
                            onModelChange = { dialogState.currentState = it },
                            isEdit = false,
                            parentProvider = parentProvider,
                            onPickImage = onPickImage,
                            onTrackDraftAvatarPath = { uploadedDraftPaths += it },
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    ) {
                        TextButton(
                            enabled = !savingModel,
                            onClick = {
                                dialogState.dismiss()
                            },
                        ) {
                            Text(stringResource(R.string.cancel))
                        }
                        TextButton(
                            enabled = !savingModel && modelState.modelId.isNotBlank() && modelState.displayName.isNotBlank(),
                            onClick = {
                                if (savingModel || modelState.modelId.isBlank() || modelState.displayName.isBlank()) return@TextButton
                                scope.launch {
                                    savingModel = true
                                    try {
                                        val committed = onCommitAddModel(modelState.copy(displayName = modelState.displayName.trim()))
                                        if (committed) {
                                            confirmed = true
                                            dialogState.dismiss()
                                        } else {
                                            toaster.show(saveFailedText, type = ToastType.Error)
                                        }
                                    } finally {
                                        savingModel = false
                                    }
                                }
                            },
                        ) {
                            Text(stringResource(R.string.setting_provider_page_add))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ModelPicker(
    codex: Boolean,
    providerAvatar: AIAvatar? = null,
    remoteModels: RemoteModels,
    onRefresh: () -> Unit,
    selectedModels: List<Model>,
    onModelSelected: (Model) -> Unit,
    onModelDeselected: (Model) -> Unit,
    onAllModelSelected: (List<Model>) -> Unit,
    onAllModelDeselected: (List<Model>) -> Unit
) {
    var showModal by remember { mutableStateOf(false) }
    if (showModal) {
        val catalog by koinInject<ModelsDevUpdater>().status.collectAsStateWithLifecycle()
        ModalBottomSheet(
            onDismissRequest = { showModal = false },
            sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)),
        ) {
            var filterText by remember { mutableStateOf("") }
            val filteredModels = remoteModels.models.filterByKeywords(filterText)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(0.9f)
                    .padding(8.dp)
                    .imePadding(),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                // 标题栏和添加所有按钮
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.setting_provider_page_avaliable_models),
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.weight(1f),
                    )

                    IconButton(
                        onClick = onRefresh,
                        enabled = !remoteModels.loading,
                    ) {
                        Icon(HugeIcons.Refresh01, contentDescription = stringResource(R.string.setting_provider_page_refresh_models))
                    }

                    val unselectedCount = filteredModels.count { model ->
                        selectedModels.none { it.modelId == model.modelId }
                    }

                    TextButton(
                        onClick = {
                            if (unselectedCount > 0) {
                                onAllModelSelected(filteredModels)
                            } else {
                                onAllModelDeselected(filteredModels)
                            }
                        },
                    ) {
                        Text(
                            if (unselectedCount > 0) stringResource(
                                R.string.setting_provider_page_select_all,
                                unselectedCount
                            ) else stringResource(R.string.setting_provider_page_deselect_models)
                        )
                    }
                }

                if (remoteModels.loading) {
                    LoadingTrack(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp)
                    )
                }

                remoteModels.error?.let { error ->
                    Surface(
                        shape = MaterialTheme.shapes.large,
                        color = MaterialTheme.colorScheme.errorContainer,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp),
                    ) {
                        Text(
                            text = error.message ?: error.javaClass.simpleName,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            maxLines = 4,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(12.dp),
                        )
                    }
                }

                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(8.dp),
                ) {
                    items(filteredModels, contentType = { "available_model" }) {
                        Card {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(
                                    8.dp
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(8.dp),
                            ) {
                                AutoAIIcon(
                                    name = it.modelId,
                                    avatar = it.avatar,
                                    providerAvatar = providerAvatar,
                                    modifier = Modifier.size(32.dp)
                                )
                                Column(
                                    verticalArrangement = Arrangement.spacedBy(
                                        4.dp
                                    ),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text(
                                        text = it.modelId,
                                        style = MaterialTheme.typography.titleSmall,
                                    )
                                    if (codex) me.rerere.rikkihub.ui.components.ai.CodexAvailability(it.modelId)

                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(2.dp)
                                    ) {
                                        val modelMeta = remember(it, catalog.updatedAt) {
                                            if (codex) it else it.withKnownCapabilities()
                                        }
                                        ModelModalityTag(
                                            model = modelMeta,
                                        )
                                        ModelAbilityTag(
                                            model = modelMeta,
                                        )
                                    }
                                }
                                IconButton(
                                    onClick = {
                                        if (selectedModels.any { model -> model.modelId == it.modelId }) {
                                            // 从selectedModels中计算出要删除的model，因为删除需要id匹配，而不是ModelId
                                            onModelDeselected(selectedModels.firstOrNull { model -> model.modelId == it.modelId }
                                                ?: it)
                                        } else {
                                            onModelSelected(it)
                                        }
                                    }
                                ) {
                                    if (selectedModels.any { model -> model.modelId == it.modelId }) {
                                        Icon(HugeIcons.Cancel01, null)
                                    } else {
                                        Icon(HugeIcons.Add01, null)
                                    }
                                }
                            }
                        }
                    }
                }
                OutlinedTextField(
                    value = filterText,
                    onValueChange = {
                        filterText = it
                    },
                    label = { Text(stringResource(R.string.setting_provider_page_filter_placeholder)) },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = {
                        Text(stringResource(R.string.setting_provider_page_filter_example))
                    },
                )
            }
        }
    }
    BadgedBox(
        badge = {
            if (remoteModels.models.isNotEmpty()) {
                Badge {
                    Text(remoteModels.models.size.toString())
                }
            }
        }
    ) {
        IconButton(
            onClick = {
                showModal = true
            }
        ) {
            Icon(HugeIcons.Package01, stringResource(R.string.setting_provider_page_avaliable_models))
        }
    }
}

@Composable
private fun ModelTypeSelector(
    selectedType: ModelType,
    onTypeSelected: (ModelType) -> Unit
) {
    Text(
        stringResource(R.string.setting_provider_page_model_type),
        style = MaterialTheme.typography.titleSmall
    )
    SingleChoiceSegmentedButtonRow(
        modifier = Modifier.fillMaxWidth()
    ) {
        ModelType.entries.forEachIndexed { index, type ->
            SegmentedButton(
                shape = segmentShape(index, ModelType.entries.size),
                label = {
                    Text(
                        text = stringResource(
                            when (type) {
                                ModelType.CHAT -> R.string.setting_provider_page_chat_model
                                ModelType.EMBEDDING -> R.string.setting_provider_page_embedding_model
                                ModelType.IMAGE -> R.string.setting_provider_page_image_model
                            }
                        )
                    )
                },
                selected = selectedType == type,
                onClick = { onTypeSelected(type) }
            )
        }
    }
}

@Composable
private fun ModelModalitySelector(
    model: Model,
    inputModalities: List<Modality>,
    onUpdateInputModalities: (List<Modality>) -> Unit,
    outputModalities: List<Modality>,
    onUpdateOutputModalities: (List<Modality>) -> Unit
) {
    if (model.type == ModelType.CHAT) {
        Text(
            stringResource(R.string.setting_provider_page_input_modality),
            style = MaterialTheme.typography.titleSmall
        )
        MultiChoiceSegmentedButtonRow(
            modifier = Modifier.fillMaxWidth(),
        ) {
            Modality.entries.forEachIndexed { index, modality ->
                SegmentedButton(
                    checked = modality in inputModalities,
                    shape = segmentShape(index, Modality.entries.size),
                    onCheckedChange = {
                        if (it) {
                            onUpdateInputModalities(inputModalities + modality)
                        } else {
                            onUpdateInputModalities(inputModalities - modality)
                        }
                    }
                ) {
                    Text(
                        text = stringResource(
                            when (modality) {
                                Modality.TEXT -> R.string.setting_provider_page_text
                                Modality.IMAGE -> R.string.setting_provider_page_image
                            }
                        )
                    )
                }
            }
        }

        Text(
            stringResource(R.string.setting_provider_page_output_modality),
            style = MaterialTheme.typography.titleSmall
        )
        MultiChoiceSegmentedButtonRow(
            modifier = Modifier.fillMaxWidth(),
        ) {
            Modality.entries.forEachIndexed { index, modality ->
                SegmentedButton(
                    checked = modality in outputModalities,
                    shape = segmentShape(index, Modality.entries.size),
                    onCheckedChange = {
                        if (it) {
                            onUpdateOutputModalities(outputModalities + modality)
                        } else {
                            onUpdateOutputModalities(outputModalities - modality)
                        }
                    }
                ) {
                    Text(
                        text = stringResource(
                            when (modality) {
                                Modality.TEXT -> R.string.setting_provider_page_text
                                Modality.IMAGE -> R.string.setting_provider_page_image
                            }
                        )
                    )
                }
            }
        }
    }
}

@Composable
fun ModalAbilitySelector(
    abilities: List<ModelAbility>,
    onUpdateAbilities: (List<ModelAbility>) -> Unit
) {
    Text(
        stringResource(R.string.setting_provider_page_abilities),
        style = MaterialTheme.typography.titleSmall
    )
    MultiChoiceSegmentedButtonRow(
        modifier = Modifier.fillMaxWidth(),
    ) {
        ModelAbility.entries.forEachIndexed { index, ability ->
            SegmentedButton(
                checked = ability in abilities,
                shape = segmentShape(index, ModelAbility.entries.size),
                onCheckedChange = {
                    if (it) {
                        onUpdateAbilities(abilities + ability)
                    } else {
                        onUpdateAbilities(abilities - ability)
                    }
                },
                label = {
                    Text(
                        text = stringResource(
                            when (ability) {
                                ModelAbility.TOOL -> R.string.setting_provider_page_tool
                                ModelAbility.REASONING -> R.string.setting_provider_page_reasoning
                            }
                        )
                    )
                }
            )
        }
    }
}

// 常见的上下文窗口大小，其余的走自定义输入
private val ContextLengthPresets = listOf(128_000, 200_000, 1_000_000)

@Composable
private fun ModelContextLengthSelector(
    contextLength: Int,
    following: Boolean,
    onUpdateContextLength: (Int) -> Unit
) {
    var custom by remember { mutableStateOf(contextLength !in ContextLengthPresets) }
    // 输入过程中允许为空，只有合法的正整数才写回模型
    var customText by remember { mutableStateOf(contextLength.toString()) }
    val options: List<Int?> = ContextLengthPresets + null

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            stringResource(R.string.setting_provider_page_context_length),
            style = MaterialTheme.typography.titleSmall
        )
        Text(
            stringResource(R.string.setting_provider_page_context_length_desc),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    // null 表示自定义
    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
        options.forEachIndexed { index, preset ->
            SegmentedButton(
                selected = if (preset == null) custom else !following && !custom && contextLength == preset,
                onClick = {
                    custom = preset == null
                    if (preset != null) {
                        customText = preset.toString()
                        onUpdateContextLength(preset)
                    }
                },
                shape = segmentShape(index, options.size),
                label = {
                    Text(preset?.formatNumber() ?: stringResource(R.string.setting_provider_page_context_length_custom))
                },
            )
        }
    }
    AnimatedVisibility(visible = custom) {
        OutlinedTextField(
            value = customText,
            onValueChange = { value ->
                customText = value.filter { it.isDigit() }.take(9)
                customText.toIntOrNull()?.takeIf { it in 1..MAX_MODEL_CONTEXT_LENGTH }?.let(onUpdateContextLength)
            },
            modifier = Modifier.fillMaxWidth(),
            suffix = { Text("tokens") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            singleLine = true,
            isError = (customText.toIntOrNull() ?: 0) !in 1..MAX_MODEL_CONTEXT_LENGTH,
        )
    }
}

/** 价格（每百万 token）：只用于统计页估算花费；有 models.dev 参考价时可一键填入 */
@Composable
private fun ModelPricingEditor(
    reference: ModelPricing?,
    pricing: ModelPricing?,
    onUpdate: (ModelPricing?) -> Unit,
) {
    // 输入过程中保留原文（允许「1.」这样的中间状态），合法的数才写回
    var inputText by remember { mutableStateOf(pricing?.input?.formatPrice().orEmpty()) }
    var cachedText by remember { mutableStateOf(pricing?.cachedInput?.formatPrice().orEmpty()) }
    var outputText by remember { mutableStateOf(pricing?.output?.formatPrice().orEmpty()) }

    fun commit(input: String, cached: String, output: String) {
        val next = ModelPricing(input.toPriceOrNull(), output.toPriceOrNull(), cached.toPriceOrNull())
        onUpdate(next.takeUnless { it.isEmpty })
    }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(R.string.setting_provider_page_pricing), style = MaterialTheme.typography.titleSmall)
        Text(
            stringResource(R.string.setting_provider_page_pricing_desc),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(
            Triple(R.string.setting_provider_page_pricing_input, inputText) { v: String -> inputText = v },
            Triple(R.string.setting_provider_page_pricing_cached, cachedText) { v: String -> cachedText = v },
            Triple(R.string.setting_provider_page_pricing_output, outputText) { v: String -> outputText = v },
        ).forEach { (label, value, setter) ->
            OutlinedTextField(
                value = value,
                onValueChange = { raw ->
                    // 拒绝非法粘贴，而不是把负价静默改成正价或把非法项存成未填。
                    if (raw.length > 32 || (raw.isNotEmpty() && raw.toPriceOrNull() == null)) return@OutlinedTextField
                    val cleaned = raw
                    setter(cleaned)
                    when (label) {
                        R.string.setting_provider_page_pricing_input -> commit(cleaned, cachedText, outputText)
                        R.string.setting_provider_page_pricing_cached -> commit(inputText, cleaned, outputText)
                        else -> commit(inputText, cachedText, cleaned)
                    }
                },
                label = { Text(stringResource(label), maxLines = 1) },
                modifier = Modifier.weight(1f),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                singleLine = true,
                isError = value.isNotEmpty() && value.toPriceOrNull() == null,
            )
        }
    }
    if (reference != null) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = stringResource(
                    R.string.setting_provider_page_pricing_reference,
                    reference.input?.formatPrice().orEmpty(),
                    reference.output?.formatPrice().orEmpty(),
                    reference.cachedInput?.formatPrice() ?: "—",
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = {
                inputText = reference.input?.formatPrice().orEmpty()
                cachedText = reference.cachedInput?.formatPrice().orEmpty()
                outputText = reference.output?.formatPrice().orEmpty()
                onUpdate(reference)
            }) {
                Text(stringResource(R.string.setting_provider_page_pricing_fill))
            }
        }
    }
}

private fun Double.formatPrice(): String =
    java.math.BigDecimal.valueOf(this).stripTrailingZeros().toPlainString()

private fun String.toPriceOrNull(): Double? =
    trim().takeIf { it.isNotEmpty() }?.toDoubleOrNull()?.takeIf { it.isFinite() && it in 0.0..1_000_000.0 }

@Composable
private fun ModelCard(
    model: Model,
    shape: Shape,
    divider: Boolean,
    modifier: Modifier = Modifier,
    onDelete: () -> Unit,
    onCommitEdit: suspend (Model) -> Boolean,
    onPickImage: ((Uri) -> Unit) -> Unit,
    parentProvider: ProviderSetting
) {
    val dialogState = useEditState<Model> {}
    val swipeToDismissBoxState = rememberSwipeToDismissBoxState()
    val scope = rememberCoroutineScope()
    val toaster = LocalToaster.current
    val saveFailedText = stringResource(R.string.ai_avatar_save_failed)


    if (dialogState.isEditing) {
        dialogState.currentState?.let { editingModel ->
            val filesManager = koinInject<FilesManager>()
            val uploadedDraftPaths = remember(editingModel.id) { mutableSetOf<String>() }
            var confirmed by remember(editingModel.id) { mutableStateOf(false) }
            var savingModel by remember(editingModel.id) { mutableStateOf(false) }
            val latestAvatarPath by rememberUpdatedState(editingModel.avatar?.imagePathOrNull)
            DisposableEffect(editingModel.id) {
                onDispose {
                    val kept = if (confirmed) latestAvatarPath else null
                    val abandoned = uploadedDraftPaths.filter { it != kept }
                    if (abandoned.isNotEmpty()) {
                        filesManager.releaseDedicatedAvatarPaths(abandoned, reason = "model-draft-discarded")
                    }
                    uploadedDraftPaths.forEach { filesManager.attachmentLeases.release(it) }
                }
            }
            val sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded))
            ModalBottomSheet(
                onDismissRequest = {
                    if (!savingModel) dialogState.dismiss()
                },
                sheetState = sheetState,
                sheetGesturesEnabled = false,
                dragHandle = null,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .fillMaxHeight(0.95f)
                        .padding(AppSpacing.sm),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Box(
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        IconButton(
                            enabled = !savingModel,
                            onClick = {
                                scope.launch {
                                    sheetState.hide()
                                    dialogState.dismiss()
                                }
                            },
                            modifier = Modifier.align(Alignment.CenterStart)
                        ) {
                            Icon(HugeIcons.Cancel01, null)
                        }
                        Text(
                            text = stringResource(R.string.setting_provider_page_edit_model),
                            style = MaterialTheme.typography.compactSheetTitle,
                            modifier = Modifier.align(Alignment.Center),
                        )
                    }
                    Column(
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                    ) {
                        ModelSettingsForm(
                            model = editingModel,
                            onModelChange = { dialogState.currentState = it },
                            isEdit = true,
                            parentProvider = parentProvider,
                            onPickImage = onPickImage,
                            onTrackDraftAvatarPath = { uploadedDraftPaths += it },
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    ) {
                        TextButton(
                            enabled = !savingModel,
                            onClick = {
                                dialogState.dismiss()
                            },
                        ) {
                            Text(stringResource(R.string.cancel))
                        }
                        TextButton(
                            enabled = !savingModel && editingModel.displayName.isNotBlank(),
                            onClick = {
                                if (savingModel || editingModel.displayName.isBlank()) return@TextButton
                                scope.launch {
                                    savingModel = true
                                    try {
                                        val committed = onCommitEdit(editingModel.copy(displayName = editingModel.displayName.trim()))
                                        if (committed) {
                                            confirmed = true
                                            dialogState.dismiss()
                                        } else {
                                            toaster.show(saveFailedText, type = ToastType.Error)
                                        }
                                    } finally {
                                        savingModel = false
                                    }
                                }
                            },
                        ) {
                            Text(stringResource(R.string.confirm))
                        }
                    }
                }
            }
        }
    }

    SwipeToDismissBox(
        state = swipeToDismissBoxState,
        backgroundContent = {
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = {
                        scope.launch {
                            swipeToDismissBoxState.reset()
                        }
                    }
                ) {
                    Icon(HugeIcons.Cancel01, null)
                }
                FilledTonalIconButton(
                    colors = IconButtonDefaults.filledIconButtonColors(),
                    onClick = {
                        scope.launch {
                            onDelete()
                            swipeToDismissBoxState.reset()
                        }
                    }
                ) {
                    Icon(
                        HugeIcons.Delete01,
                        contentDescription = stringResource(R.string.chat_page_delete)
                    )
                }
            }
        },
        enableDismissFromStartToEnd = false,
        gesturesEnabled = true,
        modifier = modifier
    ) {
        Card(shape = shape, colors = CustomColors.cardColorsOnSurfaceContainer) {
            if (divider) CardGroupDivider()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AppSpacing.sm, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(AppSpacing.sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    shape = MaterialTheme.shapes.small,
                ) {
                    AutoAIIcon(
                        model = model,
                        providerAvatar = parentProvider.avatar,
                        modifier = Modifier.size(36.dp),
                    )
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = model.displayName,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        if (model.providerOverwrite != null) {
                            Tag(type = TagType.INFO) {
                                Text(
                                    model.providerOverwrite?.javaClass?.simpleName ?: model.providerOverwrite?.name
                                    ?: "ProviderOverwrite"
                                )
                            }
                        }
                        ModelTypeTag(model = model)
                        ModelModalityTag(model = model)
                        ModelAbilityTag(model = model)
                    }
                }

                // Edit button
                IconButton(
                    onClick = {
                        dialogState.open(model.copy())
                    }
                ) {
                    Icon(HugeIcons.Tools, "Edit")
                }
            }
        }
    }
}

internal enum class BuiltInToolSupport {
    SUPPORTED,
    IGNORED,
    GOOGLE_IMAGE,
    ANTIGRAVITY,
    NEUTRAL,
}

internal fun builtInToolSupport(
    tool: BuiltInTools,
    effectiveProvider: ProviderSetting?,
    modelType: ModelType = ModelType.CHAT,
): BuiltInToolSupport {
    if (modelType != ModelType.CHAT) return BuiltInToolSupport.IGNORED
    if (effectiveProvider == null) return BuiltInToolSupport.NEUTRAL
    return when (effectiveProvider) {
        is ProviderSetting.Google -> when (tool) {
            BuiltInTools.Search, BuiltInTools.UrlContext -> BuiltInToolSupport.SUPPORTED
            BuiltInTools.ImageGeneration -> BuiltInToolSupport.GOOGLE_IMAGE
        }
        is ProviderSetting.OpenAI -> when {
            !effectiveProvider.useResponseApi -> BuiltInToolSupport.IGNORED
            tool == BuiltInTools.UrlContext -> BuiltInToolSupport.IGNORED
            else -> BuiltInToolSupport.SUPPORTED
        }
        is ProviderSetting.Codex -> when (tool) {
            BuiltInTools.UrlContext -> BuiltInToolSupport.IGNORED
            BuiltInTools.Search, BuiltInTools.ImageGeneration -> BuiltInToolSupport.SUPPORTED
        }
        is ProviderSetting.Siwc, is ProviderSetting.Claude -> when (tool) {
            BuiltInTools.Search -> BuiltInToolSupport.SUPPORTED
            BuiltInTools.UrlContext, BuiltInTools.ImageGeneration -> BuiltInToolSupport.IGNORED
        }
        is ProviderSetting.Antigravity -> when (tool) {
            BuiltInTools.Search, BuiltInTools.UrlContext -> BuiltInToolSupport.ANTIGRAVITY
            BuiltInTools.ImageGeneration -> BuiltInToolSupport.IGNORED
        }
        is ProviderSetting.Devin, is ProviderSetting.AntigravityCli -> BuiltInToolSupport.IGNORED
    }
}

@StringRes
internal fun BuiltInToolSupport.hintRes(): Int? = when (this) {
    BuiltInToolSupport.IGNORED -> R.string.setting_builtin_ignored
    BuiltInToolSupport.GOOGLE_IMAGE -> R.string.setting_builtin_google_image
    BuiltInToolSupport.ANTIGRAVITY -> R.string.setting_builtin_antigravity
    BuiltInToolSupport.SUPPORTED, BuiltInToolSupport.NEUTRAL -> null
}

@Composable
private fun BuiltInToolsSettings(
    tools: Set<BuiltInTools>,
    effectiveProvider: ProviderSetting?,
    modelType: ModelType,
    onUpdateTools: (Set<BuiltInTools>) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(AppSpacing.sm),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = stringResource(R.string.setting_page_built_in_tools),
            style = MaterialTheme.typography.titleMedium
        )

        Text(
            text = stringResource(R.string.setting_page_built_in_tools_desc),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        val availableTools = listOf(
            BuiltInTools.Search to Pair(
                stringResource(R.string.setting_page_built_in_tools_search),
                stringResource(R.string.setting_page_built_in_tools_search_desc)
            ),
            BuiltInTools.UrlContext to Pair(
                stringResource(R.string.setting_page_built_in_tools_url_context),
                stringResource(R.string.setting_page_built_in_tools_url_context_desc)
            ),
            BuiltInTools.ImageGeneration to Pair(
                stringResource(R.string.setting_page_built_in_tools_image_generation),
                stringResource(R.string.setting_page_built_in_tools_image_generation_desc)
            )
        )

        availableTools.forEach { (tool, info) ->
            val (title, description) = info
            val support = builtInToolSupport(tool, effectiveProvider, modelType)
            val hint = support.hintRes()
            Card(
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(AppSpacing.sm),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = title,
                            style = MaterialTheme.typography.titleSmall
                        )
                        Text(
                            text = description,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (hint != null) {
                            Text(
                                text = stringResource(hint),
                                style = MaterialTheme.typography.labelSmall,
                                color = if (support == BuiltInToolSupport.GOOGLE_IMAGE) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                }
                            )
                        }
                    }
                    Switch(
                        checked = tool in tools,
                        onCheckedChange = { checked ->
                            if (checked) {
                                onUpdateTools(tools + tool)
                            } else {
                                onUpdateTools(tools - tool)
                            }
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun ProviderOverrideSettings(
    providerOverride: ProviderSetting?,
    onUpdateProviderOverride: (ProviderSetting?) -> Unit,
    parentProvider: ProviderSetting?
) {
    var showProviderConfig by remember { mutableStateOf(false) }
    var editingProvider by remember { mutableStateOf<ProviderSetting?>(null) }

    Column(
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = stringResource(R.string.setting_provider_page_provider_override),
            style = MaterialTheme.typography.titleSmall
        )

        Text(
            text = stringResource(R.string.setting_provider_page_provider_override_desc),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        if (providerOverride != null) {
            OutlinedCard(
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(AppSpacing.sm),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        AutoAIIcon(
                            provider = providerOverride,
                            modifier = Modifier.size(24.dp)
                        )
                        Text(
                            text = providerOverride.name,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(
                            onClick = {
                                editingProvider = providerOverride
                                showProviderConfig = true
                            }
                        ) {
                            Icon(HugeIcons.Tools, contentDescription = stringResource(R.string.provider_edit_override))
                        }
                        IconButton(
                            onClick = {
                                onUpdateProviderOverride(null)
                            }
                        ) {
                            Icon(HugeIcons.Cancel01, contentDescription = stringResource(R.string.provider_remove_override))
                        }
                    }
                }
            }
        } else {
            Button(
                onClick = {
                    editingProvider = parentProvider?.copyProvider(
                        id = Uuid.random(),
                        builtIn = false,
                        models = emptyList(), // 这里必须设置为空，不然会导致循环依赖JSON
                        avatar = null,
                    )
                    showProviderConfig = true
                },
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.medium,
            ) {
                Icon(HugeIcons.Add01, contentDescription = null)
                Spacer(modifier = Modifier.size(8.dp))
                Text(stringResource(R.string.setting_provider_page_add_provider_override))
            }
        }

        // Provider configuration modal
        if (showProviderConfig && editingProvider != null) {
            ModalBottomSheet(
                onDismissRequest = {
                    showProviderConfig = false
                    editingProvider = null
                },
                sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded))
            ) {
                var internalProvider by remember(editingProvider) { mutableStateOf(editingProvider!!) }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .fillMaxHeight(0.9f)
                        .padding(AppSpacing.sm),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text = stringResource(R.string.setting_provider_page_configure_provider_override),
                        style = MaterialTheme.typography.compactSheetTitle,
                    )

                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        ProviderConfigure(
                            provider = internalProvider,
                            onEdit = { internalProvider = it }
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    ) {
                        TextButton(
                            onClick = {
                                showProviderConfig = false
                                editingProvider = null
                            },
                        ) {
                            Text(stringResource(R.string.cancel))
                        }
                        TextButton(
                            onClick = {
                                onUpdateProviderOverride(internalProvider.copyProvider(name = internalProvider.name.trim(), avatar = null))
                                showProviderConfig = false
                                editingProvider = null
                            },
                        ) {
                            Text(stringResource(R.string.setting_provider_page_save))
                        }
                    }
                }
            }
        }
    }
}
