package me.rerere.rikkihub.ui.pages.setting

import me.rerere.rikkihub.data.ai.supportsTextTranslation
import me.rerere.rikkihub.data.ai.supportsScreenshotVision
import me.rerere.rikkihub.ui.components.ai.ModelSelector
import me.rerere.rikkihub.ui.components.ai.selectionLabel
import me.rerere.rikkihub.ui.components.ai.cliFor
import me.rerere.rikkihub.ui.components.ai.CliParameters
import me.rerere.rikkihub.ui.components.ui.BottomTabs
import me.rerere.rikkihub.ui.components.ui.BottomTab
import me.rerere.rikkihub.ui.components.ui.switchItem
import me.rerere.rikkihub.ui.theme.LocalFinishes
import me.rerere.rikkihub.ui.components.ui.rememberSettingSearchListState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import me.rerere.rikkihub.data.ai.ModelsDevUpdater
import org.koin.compose.koinInject
import java.text.DateFormat
import java.util.Date
import me.rerere.rikkihub.ui.components.ui.AppTopBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.AiBrain01
import me.rerere.hugeicons.stroke.AiEditing
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.IconButton
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.View
import me.rerere.hugeicons.stroke.ViewOff
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.ui.components.ai.ModelListSheet
import me.rerere.rikkihub.ui.components.ai.ReasoningButton
import me.rerere.rikkihub.ui.components.ai.rememberModelListState
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.components.ui.CardGroup
import me.rerere.rikkihub.utils.plus
import org.koin.androidx.compose.koinViewModel
import kotlin.uuid.Uuid
import me.rerere.rikkihub.ui.theme.AppSpacing

@Composable
fun SettingModelPage(vm: SettingVM = koinViewModel()) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val pagerState = rememberPagerState { 2 }
    val scope = rememberCoroutineScope()

    Scaffold(
        containerColor = LocalFinishes.current.linen,
        topBar = {
            AppTopBar(
                title = { Text(stringResource(R.string.setting_model_page_title)) },
                navigationIcon = { BackButton() },
            )
        },
        bottomBar = {
            BottomTabs {
                BottomTab(
                    selected = pagerState.currentPage == 0,
                    onClick = { scope.launch { pagerState.animateScrollToPage(0) } },
                    icon = { Icon(HugeIcons.AiBrain01, null) },
                    label = { Text(stringResource(R.string.setting_model_page_tab_model)) }
                )
                BottomTab(
                    selected = pagerState.currentPage == 1,
                    onClick = { scope.launch { pagerState.animateScrollToPage(1) } },
                    icon = { Icon(HugeIcons.AiEditing, null) },
                    label = { Text(stringResource(R.string.setting_model_page_tab_prompt)) }
                )
            }
        },
    ) { contentPadding ->
        HorizontalPager(
            state = pagerState,
            modifier = Modifier.fillMaxSize(),
        ) { page ->
            when (page) {
                0 -> ModelSettingsPage(settings = settings, vm = vm, contentPadding = contentPadding)
                1 -> PromptSettingsPage(settings = settings, vm = vm, contentPadding = contentPadding)
            }
        }
    }
}

@Composable
private fun ModelSettingsPage(settings: Settings, vm: SettingVM, contentPadding: PaddingValues) {
    val scope = rememberCoroutineScope()
    LazyColumn(
        state = rememberSettingSearchListState(Screen.SettingModels),
        modifier = Modifier.fillMaxSize(),
        contentPadding = contentPadding + PaddingValues(horizontal = AppSpacing.sm),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item {
            ModelSettingItem(
                title = stringResource(R.string.setting_model_page_chat_model),
                description = stringResource(R.string.setting_model_page_chat_model_desc),
                modelId = settings.chatModelId,
                providers = settings.providers,
                currentCliEffort = settings.chatCliEffort,
                onSelect = { model, effort -> vm.updateSettings { it.copy(chatModelId = model.id, chatCliEffort = effort) } },
            )
        }
        item {
            ModelSettingItem(
                title = stringResource(R.string.setting_model_page_fast_model),
                description = stringResource(R.string.setting_model_page_fast_model_desc),
                modelId = settings.fastModelId,
                providers = settings.providers,
                currentCliEffort = settings.fastCliEffort,
                onSelect = { model, effort -> vm.updateSettings { it.copy(fastModelId = model.id, fastCliEffort = effort) } },
                reasoningLevel = settings.fastModelReasoningLevel,
                onUpdateReasoningLevel = {
                    vm.updateSettings { latest -> latest.copy(fastModelReasoningLevel = it) }
                },
            )
        }
        item {
            SuggestionSettingItem(
                settings = settings,
                vm = vm,
            )
        }
        item {
            ModelSettingItem(
                title = stringResource(R.string.setting_model_page_translate_model),
                description = stringResource(R.string.setting_model_page_translate_model_desc),
                modelId = settings.translateModeId,
                providers = settings.providers,
                currentCliEffort = settings.translateCliEffort,
                modelFilter = Model::supportsTextTranslation,
                onSelect = { model, effort -> vm.updateSettings { it.copy(translateModeId = model.id, translateCliEffort = effort) } },
            )
        }
        item {
            ModelSettingItem(
                title = stringResource(R.string.setting_model_page_ocr_model),
                description = stringResource(R.string.setting_model_page_ocr_model_desc),
                modelId = settings.ocrModelId,
                providers = settings.providers,
                currentCliEffort = settings.ocrCliEffort,
                modelFilter = { model, provider -> provider !is ProviderSetting.AntigravityCli || model.supportsScreenshotVision(provider) },
                onSelect = { model, effort -> vm.updateSettings { it.copy(ocrModelId = model.id, ocrCliEffort = effort) } },
            )
        }
        item {
            val updater = koinInject<ModelsDevUpdater>()
            val status by updater.status.collectAsStateWithLifecycle()
            CardGroup {
                item(
                    searchKey = R.string.setting_provider_page_catalog,
                    headlineContent = { Text(stringResource(R.string.setting_provider_page_catalog)) },
                    supportingContent = {
                        Column {
                            Text(
                                if (status.updatedAt == 0L) {
                                    stringResource(R.string.setting_provider_page_catalog_built_in)
                                } else {
                                    stringResource(
                                        R.string.setting_provider_page_catalog_updated,
                                        DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
                                            .format(Date(status.updatedAt)),
                                        status.count,
                                    )
                                }
                            )
                            if (status.failed) {
                                Text(
                                    stringResource(R.string.setting_provider_page_catalog_failed),
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                    },
                    trailingContent = {
                        TextButton(
                            enabled = !status.refreshing,
                            onClick = { scope.launch { updater.refresh() } },
                        ) {
                            Text(
                                stringResource(
                                    if (status.refreshing) R.string.setting_provider_page_catalog_refreshing
                                    else R.string.setting_provider_page_catalog_refresh
                                )
                            )
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun SuggestionSettingItem(
    settings: Settings,
    vm: SettingVM,
) {
    var apiKeyVisible by remember { mutableStateOf(false) }
    var apiKeyFocused by remember { mutableStateOf(false) }
    var apiKeyDraft by remember { mutableStateOf(settings.deepSeekTitleApiKey) }
    LaunchedEffect(settings.deepSeekTitleApiKey, apiKeyFocused) {
        if (!apiKeyFocused && settings.deepSeekTitleApiKey != apiKeyDraft) {
            apiKeyDraft = settings.deepSeekTitleApiKey
        }
    }

    CardGroup {
        switchItem(
            headlineContent = { Text(stringResource(R.string.setting_model_page_enable_auto_title)) },
            checked = settings.enableAutoTitle,
            onCheckedChange = {
                vm.updateSettings { latest -> latest.copy(enableAutoTitle = it) }
            },
            searchKey = R.string.setting_model_page_enable_auto_title,
        )
        formItem(searchKey = R.string.agy_title_model) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.agy_title_model),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(end = AppSpacing.sm),
                )
                ModelSelector(
                    modelId = settings.titleModelId, providers = settings.providers, type = ModelType.CHAT,
                    currentCliEffort = settings.titleCliEffort, allowClear = true,
                    onClear = { vm.updateSettings { it.copy(titleModelId = null, titleCliEffort = null) } },
                    onSelectWithEffort = { model, effort ->
                        vm.updateSettings { it.copy(titleModelId = model.id, titleCliEffort = effort) }
                    },
                )
            }
            Text(
                text = stringResource(if (settings.titleModelId == null) R.string.agy_original else R.string.agy_title_override),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (settings.titleModelId == null) {
            switchItem(
                headlineContent = { Text(stringResource(R.string.setting_model_page_enable_deepseek_title)) },
                supportingContent = { Text(stringResource(R.string.setting_model_page_deepseek_title_desc)) },
                checked = settings.enableDeepSeekTitle,
                onCheckedChange = {
                    vm.updateSettings { latest -> latest.copy(enableDeepSeekTitle = it) }
                },
                searchKey = R.string.setting_model_page_enable_deepseek_title,
            )
            if (settings.enableDeepSeekTitle) {
                formItem(
                    headlineContent = { Text(stringResource(R.string.setting_model_page_deepseek_title_api_key)) },
                ) {
                    OutlinedTextField(
                        value = apiKeyDraft,
                        onValueChange = { value ->
                            apiKeyDraft = value
                            vm.updateSettings { latest -> latest.copy(deepSeekTitleApiKey = value) }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .onFocusChanged { apiKeyFocused = it.isFocused },
                        singleLine = true,
                        placeholder = {
                            Text(stringResource(R.string.setting_model_page_deepseek_title_api_key_placeholder))
                        },
                        visualTransformation = if (apiKeyVisible) {
                            VisualTransformation.None
                        } else {
                            PasswordVisualTransformation()
                        },
                        trailingIcon = {
                            IconButton(onClick = { apiKeyVisible = !apiKeyVisible }) {
                                Icon(
                                    imageVector = if (apiKeyVisible) HugeIcons.ViewOff else HugeIcons.View,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        },
                    )
                }
            }
        }
        switchItem(
            headlineContent = { Text(stringResource(R.string.setting_model_page_enable_suggestion)) },
            checked = settings.enableSuggestion,
            onCheckedChange = {
                vm.updateSettings { latest -> latest.copy(enableSuggestion = it) }
            },
            searchKey = R.string.setting_model_page_enable_suggestion,
        )
    }
}

@Composable
private fun ModelSettingItem(
    title: String,
    description: String,
    modelId: Uuid?,
    providers: List<ProviderSetting>,
    currentCliEffort: String?,
    modelFilter: ((Model, ProviderSetting) -> Boolean)? = null,
    onSelect: (Model, String?) -> Unit,
    reasoningLevel: ReasoningLevel? = null,
    onUpdateReasoningLevel: ((ReasoningLevel) -> Unit)? = null,
) {
    val state = rememberModelListState(
        modelId = modelId,
        providers = providers,
        type = ModelType.CHAT,
        modelFilter = modelFilter,
    )

    Column {
        CardGroup(title = { Text(title) }) {
            item(
                onClick = { state.open() },
                headlineContent = { Text(title) },
                trailingContent = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = state.currentModel?.selectionLabel(providers, currentCliEffort)
                                ?: stringResource(R.string.model_list_select_model),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Icon(
                            HugeIcons.ArrowRight01,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                },
            )
            val cli = providers.cliFor(modelId)
            if (cli != null && reasoningLevel != null) {
                item(headlineContent = {
                    CliParameters(cli, modelId, currentCliEffort) { onSelect(state.currentModel!!, it) }
                })
            } else if (reasoningLevel != null && onUpdateReasoningLevel != null) {
                item(
                    headlineContent = { Text(stringResource(R.string.assistant_page_thinking_budget)) },
                    trailingContent = {
                        ReasoningButton(
                            reasoningLevel = reasoningLevel,
                            onUpdateReasoningLevel = onUpdateReasoningLevel,
                        )
                    },
                    searchKey = R.string.assistant_page_thinking_budget,
                )
            }
        }
        Text(
            text = description,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
        )
    }

    ModelListSheet(state = state, currentCliEffort = currentCliEffort, onSelectWithEffort = onSelect)
}
