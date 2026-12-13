package me.rerere.rikkihub.ui.pages.setting

import me.rerere.rikkihub.ui.components.ui.rememberSettingSearchListState
import me.rerere.rikkihub.ui.theme.AppTopBarHeight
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
import androidx.compose.material3.BottomAppBar
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import me.rerere.rikkihub.data.ai.ModelsDevUpdater
import org.koin.compose.koinInject
import java.text.DateFormat
import java.util.Date
import androidx.compose.material3.TopAppBar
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
import androidx.compose.material3.OutlinedTextField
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
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.ui.components.ai.ModelListSheet
import me.rerere.rikkihub.ui.components.ai.ReasoningButton
import me.rerere.rikkihub.ui.components.ai.rememberModelListState
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.components.ui.CardGroup
import me.rerere.rikkihub.ui.theme.CustomColors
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
        containerColor = CustomColors.topBarColors.containerColor,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.setting_model_page_title)) },
                navigationIcon = { BackButton() },
                colors = CustomColors.topBarColors,
                expandedHeight = AppTopBarHeight,
            )
        },
        bottomBar = {
            BottomAppBar(
                containerColor = CustomColors.cardColorsOnSurfaceContainer.containerColor
            ) {
                NavigationBarItem(
                    selected = pagerState.currentPage == 0,
                    onClick = { scope.launch { pagerState.animateScrollToPage(0) } },
                    icon = { Icon(HugeIcons.AiBrain01, null) },
                    label = { Text(stringResource(R.string.setting_model_page_tab_model)) }
                )
                NavigationBarItem(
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
        state = rememberSettingSearchListState(),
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
                onSelect = { vm.updateSettings { latest -> latest.copy(chatModelId = it.id) } },
            )
        }
        item {
            ModelSettingItem(
                title = stringResource(R.string.setting_model_page_fast_model),
                description = stringResource(R.string.setting_model_page_fast_model_desc),
                modelId = settings.fastModelId,
                providers = settings.providers,
                onSelect = { vm.updateSettings { latest -> latest.copy(fastModelId = it.id) } },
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
                onSelect = { vm.updateSettings { latest -> latest.copy(translateModeId = it.id) } },
            )
        }
        item {
            ModelSettingItem(
                title = stringResource(R.string.setting_model_page_ocr_model),
                description = stringResource(R.string.setting_model_page_ocr_model_desc),
                modelId = settings.ocrModelId,
                providers = settings.providers,
                onSelect = { vm.updateSettings { latest -> latest.copy(ocrModelId = it.id) } },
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
        item(
            headlineContent = { Text(stringResource(R.string.setting_model_page_enable_auto_title)) },
            trailingContent = {
                Switch(
                    checked = settings.enableAutoTitle,
                    onCheckedChange = {
                        vm.updateSettings { latest -> latest.copy(enableAutoTitle = it) }
                    }
                )
            },
            searchKey = R.string.setting_model_page_enable_auto_title,
        )
        item(
            headlineContent = { Text(stringResource(R.string.setting_model_page_enable_deepseek_title)) },
            supportingContent = { Text(stringResource(R.string.setting_model_page_deepseek_title_desc)) },
            trailingContent = {
                Switch(
                    checked = settings.enableDeepSeekTitle,
                    onCheckedChange = {
                        vm.updateSettings { latest -> latest.copy(enableDeepSeekTitle = it) }
                    }
                )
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
        item(
            headlineContent = { Text(stringResource(R.string.setting_model_page_enable_suggestion)) },
            trailingContent = {
                Switch(
                    checked = settings.enableSuggestion,
                    onCheckedChange = {
                        vm.updateSettings { latest -> latest.copy(enableSuggestion = it) }
                    }
                )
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
    onSelect: (Model) -> Unit,
    reasoningLevel: ReasoningLevel? = null,
    onUpdateReasoningLevel: ((ReasoningLevel) -> Unit)? = null,
) {
    val state = rememberModelListState(
        modelId = modelId,
        providers = providers,
        type = ModelType.CHAT,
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
                            text = state.currentModel?.displayName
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
            if (reasoningLevel != null && onUpdateReasoningLevel != null) {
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

    ModelListSheet(state = state, onSelect = onSelect)
}
