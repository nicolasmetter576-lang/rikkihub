package me.rerere.rikkihub.ui.pages.setting

import me.rerere.rikkihub.ui.components.ai.cliFor
import me.rerere.rikkihub.ui.components.ai.CliParameters
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SheetValue
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.components.ui.rememberDraftSheetState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.rerere.ai.core.ReasoningLevel
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.ai.prompts.DEFAULT_OCR_PROMPT
import me.rerere.rikkihub.data.ai.prompts.DEFAULT_SUGGESTION_PROMPT
import me.rerere.rikkihub.data.ai.prompts.DEFAULT_MESSAGE_TITLE_PROMPT
import me.rerere.rikkihub.data.ai.prompts.DEFAULT_TITLE_PROMPT
import me.rerere.rikkihub.data.ai.prompts.DEFAULT_TRANSLATION_PROMPT
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.ui.components.ai.ReasoningButton
import me.rerere.rikkihub.ui.components.ui.CardGroup
import me.rerere.rikkihub.utils.plus
import me.rerere.rikkihub.ui.theme.AppSpacing

@Composable
internal fun PromptSettingsPage(settings: Settings, vm: SettingVM, contentPadding: PaddingValues) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = contentPadding + PaddingValues(horizontal = AppSpacing.sm),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item {
            PromptSettingItem(
                title = stringResource(R.string.setting_model_page_prompt_translation),
                promptDescription = stringResource(R.string.setting_model_page_translate_prompt_vars),
                promptValue = settings.translatePrompt,
                onPromptChange = { vm.updateSettings { latest -> latest.copy(translatePrompt = it) } },
                onResetPrompt = { vm.updateSettings { latest -> latest.copy(translatePrompt = DEFAULT_TRANSLATION_PROMPT) } },
                defaultPrompt = DEFAULT_TRANSLATION_PROMPT,
                cliControls = settings.providers.cliFor(settings.translateModeId)?.let { provider ->
                    { CliParameters(provider, settings.translateModeId, settings.translateCliEffort) { effort ->
                        vm.updateSettings { it.copy(translateCliEffort = effort) }
                    } }
                },
                reasoningLevel = ReasoningLevel.fromBudgetTokens(settings.translateThinkingBudget),
                onUpdateReasoningLevel = { vm.updateSettings { latest -> latest.copy(translateThinkingBudget = it.budgetTokens) } },
            )
        }
        item {
            PromptSettingItem(
                title = stringResource(R.string.setting_model_page_prompt_title),
                promptDescription = stringResource(R.string.setting_model_page_suggestion_prompt_vars),
                promptValue = settings.titlePrompt,
                onPromptChange = { vm.updateSettings { latest -> latest.copy(titlePrompt = it) } },
                onResetPrompt = { vm.updateSettings { latest -> latest.copy(titlePrompt = DEFAULT_TITLE_PROMPT) } },
                defaultPrompt = DEFAULT_TITLE_PROMPT,
            )
        }
        item {
            PromptSettingItem(
                title = stringResource(R.string.setting_model_page_prompt_message_title),
                promptDescription = stringResource(R.string.setting_model_page_message_title_prompt_desc),
                promptValue = settings.messageTitlePrompt,
                onPromptChange = { vm.updateSettings { latest -> latest.copy(messageTitlePrompt = it) } },
                onResetPrompt = { vm.updateSettings { latest -> latest.copy(messageTitlePrompt = DEFAULT_MESSAGE_TITLE_PROMPT) } },
                defaultPrompt = DEFAULT_MESSAGE_TITLE_PROMPT,
            )
        }
        item {
            PromptSettingItem(
                title = stringResource(R.string.setting_model_page_prompt_suggestion),
                promptDescription = stringResource(R.string.setting_model_page_suggestion_prompt_vars),
                promptValue = settings.suggestionPrompt,
                onPromptChange = { vm.updateSettings { latest -> latest.copy(suggestionPrompt = it) } },
                onResetPrompt = { vm.updateSettings { latest -> latest.copy(suggestionPrompt = DEFAULT_SUGGESTION_PROMPT) } },
                defaultPrompt = DEFAULT_SUGGESTION_PROMPT,
            )
        }
        item {
            PromptSettingItem(
                title = stringResource(R.string.setting_model_page_prompt_ocr),
                promptDescription = stringResource(R.string.setting_model_page_ocr_prompt_vars),
                promptValue = settings.ocrPrompt,
                onPromptChange = { vm.updateSettings { latest -> latest.copy(ocrPrompt = it) } },
                onResetPrompt = { vm.updateSettings { latest -> latest.copy(ocrPrompt = DEFAULT_OCR_PROMPT) } },
                defaultPrompt = DEFAULT_OCR_PROMPT,
            )
        }
    }
}

@Composable
internal fun PromptSettingItem(
    title: String,
    promptDescription: String,
    promptValue: String,
    onPromptChange: (String) -> Unit,
    onResetPrompt: () -> Unit,
    /** What the field shows after Reset. */
    defaultPrompt: String,
    maxChars: Int = Int.MAX_VALUE,
    cliControls: (@Composable () -> Unit)? = null,
    reasoningLevel: ReasoningLevel? = null,
    onUpdateReasoningLevel: ((ReasoningLevel) -> Unit)? = null,
) {
    var showEditor by remember { mutableStateOf(false) }

    CardGroup(title = { Text(title) }) {
        item(
            onClick = { showEditor = true },
            headlineContent = { Text(stringResource(R.string.setting_model_page_prompt)) },
            trailingContent = {
                Icon(
                    HugeIcons.ArrowRight01,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
            },
        )
        if (cliControls != null) {
            item(headlineContent = cliControls)
        } else if (reasoningLevel != null && onUpdateReasoningLevel != null) {
            item(
                headlineContent = { Text(stringResource(R.string.assistant_page_thinking_budget)) },
                trailingContent = {
                    ReasoningButton(
                        reasoningLevel = reasoningLevel,
                        onUpdateReasoningLevel = onUpdateReasoningLevel,
                    )
                },
            )
        }
    }

    if (showEditor) {
        // Keep the editor independent of delayed settings updates and never persist a partial paste.
        var draft by remember { mutableStateOf(promptValue) }
        val tooLong = draft.length > maxChars
        ModalBottomSheet(
            onDismissRequest = { showEditor = false },
            sheetState = rememberDraftSheetState(
                dirty = tooLong && draft != promptValue,
                enabledValues = setOf(SheetValue.Hidden, SheetValue.PartiallyExpanded, SheetValue.Expanded),
                onDiscard = { showEditor = false },
            ),
        ) {
            Column(
                modifier = Modifier
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 16.dp)
                    .imePadding(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    text = promptDescription,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = draft,
                    onValueChange = {
                        draft = it
                        if (it.length <= maxChars) onPromptChange(it)
                    },
                    modifier = Modifier.fillMaxWidth(),
                    isError = tooLong,
                    supportingText = if (tooLong) {
                        { Text(stringResource(R.string.settings_text_too_long, draft.length, maxChars)) }
                    } else null,
                    maxLines = 15,
                )
                TextButton(onClick = {
                    draft = defaultPrompt
                    onResetPrompt()
                }) {
                    Text(stringResource(R.string.setting_model_page_reset_to_default))
                }
            }
        }
    }
}
