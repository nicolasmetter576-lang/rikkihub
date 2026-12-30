package me.rerere.rikkihub.ui.pages.setting.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkihub.ui.components.ui.SegmentedButton
import me.rerere.rikkihub.ui.components.ui.segmentShape
import me.rerere.rikkihub.ui.components.ui.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import me.rerere.rikkihub.ui.components.ui.FormSwitch
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.ai.provider.ClaudePromptCacheTtl
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.effectiveServiceAccounts
import me.rerere.ai.provider.isVertexInteractionsLocation
import me.rerere.ai.provider.resolvedLocation
import me.rerere.ai.provider.usesInteractionsApi
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.datastore.BuiltInDescription
import me.rerere.rikkihub.data.datastore.DEFAULT_PROVIDERS
import me.rerere.rikkihub.data.datastore.convertTo
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.components.ui.CommitOnDoneTextField
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.formLabel
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

@Composable
fun ProviderConfigure(
    provider: ProviderSetting,
    modifier: Modifier = Modifier,
    onEdit: (provider: ProviderSetting) -> Unit
) {
    Column(
        verticalArrangement = Arrangement.spacedBy(AppSpacing.sm),
        modifier = modifier
    ) {
        if (!provider.builtIn) {
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                ProviderSetting.Types.forEachIndexed { index, type ->
                    SegmentedButton(
                        shape = segmentShape(
                            index = index,
                            count = ProviderSetting.Types.size
                        ),
                        label = { Text(type.simpleName ?: "") },
                        selected = provider::class == type,
                        onClick = { onEdit(provider.convertTo(type)) }
                    )
                }
            }
        }

        when (provider) {
            is ProviderSetting.OpenAI -> ProviderConfigureOpenAI(provider, onEdit)
            is ProviderSetting.Google -> ProviderConfigureGoogle(provider, onEdit)
            is ProviderSetting.Claude -> ProviderConfigureClaude(provider, onEdit)
            is ProviderSetting.Siwc, is ProviderSetting.Codex -> Unit
            is ProviderSetting.Devin -> Unit
            is ProviderSetting.AntigravityCli, is ProviderSetting.Antigravity -> Unit
        }
    }
}

internal fun ProviderSetting.defaultBaseUrlForReset(): String {
    val defaultProvider = DEFAULT_PROVIDERS.find { it.id == id }
    if (defaultProvider != null) {
        when (this) {
            is ProviderSetting.OpenAI -> if (defaultProvider is ProviderSetting.OpenAI) return defaultProvider.baseUrl
            is ProviderSetting.Google -> if (defaultProvider is ProviderSetting.Google) return defaultProvider.baseUrl
            is ProviderSetting.Claude -> if (defaultProvider is ProviderSetting.Claude) return defaultProvider.baseUrl
            is ProviderSetting.Siwc, is ProviderSetting.Codex -> Unit
            is ProviderSetting.Devin -> Unit
            is ProviderSetting.AntigravityCli, is ProviderSetting.Antigravity -> Unit
        }
    }
    return when (this) {
        is ProviderSetting.OpenAI -> ProviderSetting.OpenAI().baseUrl
        is ProviderSetting.Google -> ProviderSetting.Google().baseUrl
        is ProviderSetting.Claude -> ProviderSetting.Claude().baseUrl
        is ProviderSetting.Siwc, is ProviderSetting.Codex -> "" // OAuth, no base URL
        is ProviderSetting.Devin -> "" // OAuth, no base URL
        is ProviderSetting.AntigravityCli, is ProviderSetting.Antigravity -> "" // OAuth, no base URL
    }
}

internal fun ProviderSetting.resetBaseUrlToDefault(): ProviderSetting {
    val defaultBaseUrl = defaultBaseUrlForReset()
    return when (this) {
        is ProviderSetting.OpenAI -> this.copy(baseUrl = defaultBaseUrl)
        is ProviderSetting.Google -> this.copy(baseUrl = defaultBaseUrl)
        is ProviderSetting.Claude -> this.copy(baseUrl = defaultBaseUrl)
        is ProviderSetting.Siwc, is ProviderSetting.Codex -> this
        is ProviderSetting.Devin -> this
        is ProviderSetting.AntigravityCli, is ProviderSetting.Antigravity -> this
    }
}

internal fun ProviderSetting.isUsingDefaultBaseUrl(): Boolean {
    val baseUrl = when (this) {
        is ProviderSetting.OpenAI -> this.baseUrl
        is ProviderSetting.Google -> this.baseUrl
        is ProviderSetting.Claude -> this.baseUrl
        is ProviderSetting.Siwc, is ProviderSetting.Codex -> return true
        is ProviderSetting.Devin -> return true
        is ProviderSetting.AntigravityCli, is ProviderSetting.Antigravity -> return true
    }
    return baseUrl == defaultBaseUrlForReset()
}

private fun String.isValidBaseUrl(): Boolean = this.toHttpUrlOrNull() != null

@Composable
private fun ProviderConfigureOpenAI(
    provider: ProviderSetting.OpenAI,
    onEdit: (provider: ProviderSetting.OpenAI) -> Unit
) {
    val toaster = LocalToaster.current

    provider.BuiltInDescription()

    CommitOnDoneTextField(
        commitOnChange = true,
        value = provider.name,
        onCommit = { onEdit(provider.copy(name = it)) },
        label = { Text(stringResource(R.string.setting_provider_page_name)) },
        modifier = Modifier.fillMaxWidth(),
    )

    ApiKeyPoolSection(
        provider = provider,
        onEdit = { updated -> if (updated is ProviderSetting.OpenAI) onEdit(updated) },
    )

    CommitOnDoneTextField(
        commitOnChange = true,
        value = provider.baseUrl,
        onCommit = { onEdit(provider.copy(baseUrl = it)) },
        label = { Text(stringResource(R.string.setting_provider_page_api_base_url)) },
        modifier = Modifier.fillMaxWidth(),
        isError = { it.isNotBlank() && !it.isValidBaseUrl() },
        transform = { it.trim() },
    )

    CommitOnDoneTextField(
        commitOnChange = true,
        value = if (provider.useResponseApi) provider.responsesPath else provider.chatCompletionsPath,
        onCommit = {
            onEdit(
                if (provider.useResponseApi) {
                    provider.copy(responsesPath = it)
                } else {
                    provider.copy(chatCompletionsPath = it)
                }
            )
        },
        label = { Text(stringResource(R.string.setting_provider_page_api_path)) },
        modifier = Modifier.fillMaxWidth(),
        enabled = !provider.builtIn,
        transform = { it.trim() },
    )

    Column {
        FormSwitch(stringResource(R.string.setting_provider_page_enable), provider.enabled) {
            onEdit(provider.copy(enabled = it))
        }
        val responseAPIWarning = stringResource(R.string.setting_provider_page_response_api_warning)
        FormSwitch(stringResource(R.string.setting_provider_page_response_api), provider.useResponseApi) {
            onEdit(provider.copy(useResponseApi = it))
            if (it && provider.baseUrl.toHttpUrlOrNull()?.host != "api.openai.com") {
                toaster.show(message = responseAPIWarning, type = ToastType.Warning)
            }
        }
        FormSwitch(
            label = stringResource(R.string.setting_provider_page_include_history_reasoning),
            checked = provider.includeHistoryReasoning,
        ) { onEdit(provider.copy(includeHistoryReasoning = it)) }
    }
}

@Composable
private fun ProviderConfigureClaude(
    provider: ProviderSetting.Claude,
    onEdit: (provider: ProviderSetting.Claude) -> Unit
) {
    provider.BuiltInDescription()

    CommitOnDoneTextField(
        commitOnChange = true,
        value = provider.name,
        onCommit = { onEdit(provider.copy(name = it)) },
        label = { Text(stringResource(R.string.setting_provider_page_name)) },
        modifier = Modifier.fillMaxWidth(),
        maxLines = 3,
    )

    ApiKeyPoolSection(
        provider = provider,
        onEdit = { updated -> if (updated is ProviderSetting.Claude) onEdit(updated) },
    )

    CommitOnDoneTextField(
        commitOnChange = true,
        value = provider.baseUrl,
        onCommit = { onEdit(provider.copy(baseUrl = it)) },
        label = { Text(stringResource(R.string.setting_provider_page_api_base_url)) },
        modifier = Modifier.fillMaxWidth(),
        isError = { it.isNotBlank() && !it.isValidBaseUrl() },
        transform = { it.trim() },
    )

    Column {
        FormSwitch(stringResource(R.string.setting_provider_page_enable), provider.enabled) {
            onEdit(provider.copy(enabled = it))
        }
        FormSwitch(stringResource(R.string.setting_provider_page_claude_prompt_caching), provider.promptCaching) {
            onEdit(provider.copy(promptCaching = it))
        }
    }

    if (provider.promptCaching) {
        Text(
            stringResource(R.string.setting_provider_page_claude_prompt_cache_ttl),
            style = MaterialTheme.typography.formLabel,
        )
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            ClaudePromptCacheTtl.entries.forEachIndexed { index, ttl ->
                SegmentedButton(
                    shape = segmentShape(
                        index = index,
                        count = ClaudePromptCacheTtl.entries.size
                    ),
                    label = {
                        Text(
                            when (ttl) {
                                ClaudePromptCacheTtl.FIVE_MINUTES -> stringResource(R.string.setting_provider_page_claude_prompt_cache_ttl_5m)
                                ClaudePromptCacheTtl.ONE_HOUR -> stringResource(R.string.setting_provider_page_claude_prompt_cache_ttl_1h)
                            }
                        )
                    },
                    selected = provider.promptCacheTtl == ttl,
                    onClick = { onEdit(provider.copy(promptCacheTtl = ttl)) }
                )
            }
        }
    }
}

@Composable
private fun ProviderConfigureGoogle(
    provider: ProviderSetting.Google,
    onEdit: (provider: ProviderSetting.Google) -> Unit
) {
    provider.BuiltInDescription()

    CommitOnDoneTextField(
        commitOnChange = true,
        value = provider.name,
        onCommit = { onEdit(provider.copy(name = it)) },
        label = { Text(stringResource(R.string.setting_provider_page_name)) },
        modifier = Modifier.fillMaxWidth(),
    )

    if (!(provider.vertexAI && provider.useServiceAccount)) {
        ApiKeyPoolSection(
            provider = provider,
            onEdit = { updated -> if (updated is ProviderSetting.Google) onEdit(updated) },
        )
    }

    if (!provider.vertexAI) {
        CommitOnDoneTextField(
            commitOnChange = true,
            value = provider.baseUrl,
            onCommit = { onEdit(provider.copy(baseUrl = it)) },
            label = { Text(stringResource(R.string.setting_provider_page_api_base_url)) },
            modifier = Modifier.fillMaxWidth(),
            isError = {
                it.isNotBlank() && (!it.isValidBaseUrl() || !it.endsWith("/v1beta"))
            },
            supportingText = { text ->
                if (!text.endsWith("/v1beta")) {
                    Text("The base URL usually ends with `/v1beta`")
                }
            },
            transform = { it.trim() },
        )
    }

    val useServiceAccount = provider.vertexAI && provider.useServiceAccount
    val enabledServiceAccounts = if (useServiceAccount) {
        provider.effectiveServiceAccounts().filter { it.enabled }
    } else {
        emptyList()
    }
    val interactionsActive = provider.usesInteractionsApi()
    val unsupportedEnabledCount = enabledServiceAccounts.count {
        !isVertexInteractionsLocation(it.resolvedLocation(provider.location))
    }
    val supportedEnabledCount = enabledServiceAccounts.size - unsupportedEnabledCount

    Column {
        FormSwitch(stringResource(R.string.setting_provider_page_enable), provider.enabled) {
            onEdit(provider.copy(enabled = it))
        }
        FormSwitch(stringResource(R.string.setting_provider_page_vertex_ai), provider.vertexAI) {
            onEdit(provider.copy(vertexAI = it))
        }
        FormSwitch(
            label = stringResource(R.string.setting_provider_page_use_interactions_api),
            checked = provider.useInteractionsApi,
            description = when {
                useServiceAccount && provider.useInteractionsApi && interactionsActive && unsupportedEnabledCount > 0 ->
                    stringResource(
                        R.string.setting_provider_page_interactions_vertex_sa_skipped_hint,
                        unsupportedEnabledCount,
                    )
                useServiceAccount && provider.useInteractionsApi && !interactionsActive && supportedEnabledCount > 0 ->
                    stringResource(R.string.setting_provider_page_interactions_vertex_sa_mixed_fallback_hint)
                useServiceAccount -> stringResource(R.string.setting_provider_page_interactions_vertex_sa_hint)
                provider.vertexAI -> stringResource(R.string.setting_provider_page_interactions_vertex_hint)
                else -> stringResource(R.string.setting_provider_page_interactions_hint)
            },
            enabled = !provider.vertexAI || useServiceAccount,
        ) { onEdit(provider.copy(useInteractionsApi = it)) }
        if (provider.vertexAI) {
            FormSwitch(
                label = stringResource(R.string.setting_provider_page_stream_function_call_arguments),
                checked = provider.streamFunctionCallArguments,
                description = stringResource(R.string.setting_provider_page_stream_function_call_arguments_hint),
            ) { onEdit(provider.copy(streamFunctionCallArguments = it)) }
            FormSwitch(
                label = stringResource(R.string.setting_provider_page_use_service_account),
                checked = provider.useServiceAccount,
            ) { onEdit(provider.copy(useServiceAccount = it)) }
        }
    }

    if (provider.vertexAI && provider.useServiceAccount) {
        CommitOnDoneTextField(
            commitOnChange = true,
            value = provider.location,
            onCommit = { onEdit(provider.copy(location = it)) },
            label = { Text(stringResource(R.string.setting_provider_page_location)) },
            supportingText = {
                Text(stringResource(R.string.setting_provider_page_default_location_hint))
            },
            modifier = Modifier.fillMaxWidth(),
            transform = { it.trim() },
        )

        VertexServiceAccountPoolSection(
            provider = provider,
            onEdit = onEdit,
        )
    }
}
