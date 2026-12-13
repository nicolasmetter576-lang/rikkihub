package me.rerere.rikkihub.ui.pages.setting

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AssistChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.common.prompt.PromptIssueKind
import me.rerere.common.prompt.PromptKeyMeta
import me.rerere.common.prompt.PromptRegistry
import me.rerere.common.prompt.PromptTemplate
import me.rerere.common.prompt.PromptTemplateCodec
import me.rerere.common.prompt.PromptTexts
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.ai.tavern.RikkihubMacros
import me.rerere.rikkihub.data.ai.prompts.promptKnownToolNames
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.AppTopBarHeight
import me.rerere.rikkihub.ui.theme.CustomColors
import me.rerere.rikkihub.utils.plus
import org.koin.androidx.compose.koinViewModel

/** 条目所属工具在「设置-工具」里被覆写了：覆写优先，这条模板文字对它不生效。 */
private fun Settings.overriddenToolEntry(key: String): Boolean {
    if (!key.startsWith("tool.")) return false
    val kind = key.substringAfterLast('.')
    val specId = key.removePrefix("tool.").substringBeforeLast('.')
    val override = toolOverrides[specId] ?: return false
    return when (kind) {
        "description" -> !override.description.isNullOrBlank()
        "system_prompt" -> !override.systemPrompt.isNullOrBlank()
        else -> false
    }
}

/**
 * 逐条查看和编辑一套模板。自定义模板改动只存与基础模板不同的条目；内置模板只读。
 * 条目文字的首尾空格和换行原样保留（可选片段靠它拼接）。
 */
@Composable
fun SettingPromptTemplateEditPage(id: String, vm: SettingVM = koinViewModel()) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val data = PromptRegistry.data
    val custom = settings.promptTemplates.firstOrNull { it.id == id }
    val template = custom ?: data.builtins[id]
    var query by rememberSaveable { mutableStateOf("") }
    var editingKey by rememberSaveable { mutableStateOf<String?>(null) }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(template?.let { promptTemplateDisplayName(it) } ?: stringResource(R.string.prompt_tpl_title), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = { BackButton() },
                colors = CustomColors.topBarColors,
                expandedHeight = AppTopBarHeight,
            )
        },
        containerColor = CustomColors.topBarColors.containerColor,
    ) { contentPadding ->
        if (template == null) {
            Text(stringResource(R.string.setting_page_tools_not_found), modifier = Modifier.padding(contentPadding).padding(AppSpacing.sm))
            return@Scaffold
        }
        val chain = remember(template) { data.chainOf(template) }
        fun effective(key: String): String = chain.firstNotNullOfOrNull { it[key] }.orEmpty()
        val baseChain = remember(template) {
            if (custom == null) emptyList() else data.builtins[template.base]?.let(data::chainOf).orEmpty()
        }
        fun baseText(key: String): String? = baseChain.firstNotNullOfOrNull { it[key] }

        val needle = query.trim().lowercase()
        val metas = remember(template, needle) {
            data.keys.values.filter {
                needle.isEmpty() || it.key.contains(needle) || it.title.lowercase().contains(needle) ||
                    chain.firstNotNullOfOrNull { entries -> entries[it.key] }.orEmpty().lowercase().contains(needle)
            }.groupBy { it.group }
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize().imePadding(),
            contentPadding = contentPadding + PaddingValues(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item("search") {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text(stringResource(R.string.prompt_tpl_edit_search)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (custom == null) {
                item("readonly") {
                    Text(
                        stringResource(R.string.prompt_tpl_entry_readonly),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                }
            }
            metas.forEach { (group, entries) ->
                item("group-$group") {
                    Text(
                        promptGroupLabel(group)?.let { stringResource(it) } ?: group,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(top = 8.dp, start = 4.dp),
                    )
                }
                items(entries, key = { it.key }) { meta ->
                    EntryRow(
                        meta = meta,
                        text = effective(meta.key),
                        edited = custom != null && meta.key in custom.entries,
                        onClick = { editingKey = meta.key },
                    )
                }
            }
        }

        editingKey?.let { key ->
            val meta = data.keys[key]
            if (meta != null) {
                EntrySheet(
                    meta = meta,
                    template = template,
                    editable = custom != null,
                    text = effective(key),
                    baseText = baseText(key),
                    overridden = settings.overriddenToolEntry(key),
                    knownToolNames = promptKnownToolNames,
                    userName = RikkihubMacros.userName(settings),
                    onDismiss = { editingKey = null },
                    onSave = { newText ->
                        vm.updateSettings { latest ->
                            latest.copy(
                                promptTemplates = latest.promptTemplates.map { current ->
                                    if (current.id != id) return@map current
                                    val base = data.builtins[current.base]?.let(data::chainOf).orEmpty().firstNotNullOfOrNull { it[key] }
                                    // 和基础模板一样就不存，这样基础模板升级后这一条自动跟进
                                    current.copy(entries = if (newText == null || newText == base) current.entries - key else current.entries + (key to newText))
                                },
                            )
                        }
                        editingKey = null
                    },
                )
            }
        }
    }
}

/** 注册表里的分组名带对照清单的编号（`04-本地工具`），按编号换成界面语言的名字。 */
private fun promptGroupLabel(group: String): Int? = when (group.substringBefore('-')) {
    "01" -> R.string.prompt_tpl_group_general
    "02" -> R.string.prompt_tpl_group_workspace
    "03" -> R.string.prompt_tpl_group_files
    "04" -> R.string.prompt_tpl_group_local
    "05" -> R.string.prompt_tpl_group_memory
    "08" -> R.string.prompt_tpl_group_book
    "09" -> R.string.prompt_tpl_group_creator
    "10" -> R.string.prompt_tpl_group_search
    "13" -> R.string.prompt_tpl_group_board_collaboration
    else -> null
}

/** 条目标题只有中文；其它界面语言直接显示稳定键名。 */
@Composable
private fun entryTitle(meta: PromptKeyMeta): String =
    if (LocalConfiguration.current.locales[0].language == "zh") meta.title.ifBlank { meta.key } else meta.key

@Composable
private fun EntryRow(meta: PromptKeyMeta, text: String, edited: Boolean, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                entryTitle(meta),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f, fill = false),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (edited) {
                Text(
                    stringResource(R.string.prompt_tpl_entry_edited),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
        if (entryTitle(meta) != meta.key) {
            Text(meta.key, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline, fontFamily = FontFamily.Monospace)
        }
        Text(
            text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun EntrySheet(
    meta: PromptKeyMeta,
    template: PromptTemplate,
    editable: Boolean,
    text: String,
    baseText: String?,
    overridden: Boolean,
    knownToolNames: Set<String>,
    userName: String,
    onDismiss: () -> Unit,
    /** null = 恢复基础文字。 */
    onSave: (String?) -> Unit,
) {
    var field by remember(meta.key) { mutableStateOf(TextFieldValue(text, TextRange(text.length))) }
    val data = PromptRegistry.data
    val issues = remember(field.text) { PromptTemplateCodec.lint(meta, field.text, knownToolNames) }
    val formatOk = remember(field.text) { PromptTemplateCodec.formatOk(meta, field.text) }
    val preview = remember(field.text, template) {
        runCatching {
            val draft = template.copy(entries = template.entries + (meta.key to field.text))
            PromptTexts.of(draft, data, userName).text(meta.key, meta.vars.associateWith { "‹$it›" })
        }.getOrDefault("")
    }

    fun insert(token: String) {
        val selection = field.selection
        val next = field.text.replaceRange(selection.min, selection.max, token)
        field = TextFieldValue(next, TextRange(selection.min + token.length))
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .imePadding()
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(entryTitle(meta), style = MaterialTheme.typography.titleMedium)
            if (entryTitle(meta) != meta.key) {
                Text(meta.key, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline, fontFamily = FontFamily.Monospace)
            }
            if (overridden) {
                Text(stringResource(R.string.prompt_tpl_entry_overridden), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            OutlinedTextField(
                value = field,
                onValueChange = { field = it },
                label = { Text(stringResource(R.string.prompt_tpl_entry_text)) },
                readOnly = !editable,
                minLines = 5,
                maxLines = 14,
                modifier = Modifier.fillMaxWidth(),
            )
            if (editable) {
                Text(stringResource(R.string.prompt_tpl_entry_whitespace), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                val tokens = buildList {
                    addAll(meta.vars.map { "{{$it}}" })
                    add("{{user}}")
                }
                Text(stringResource(R.string.prompt_tpl_entry_placeholders), style = MaterialTheme.typography.labelMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    tokens.forEach { token -> AssistChip(onClick = { insert(token) }, label = { Text(token) }) }
                }
            }
            issues.forEach { issue ->
                val message = when (issue.kind) {
                    PromptIssueKind.UNKNOWN_PLACEHOLDER -> stringResource(R.string.prompt_tpl_entry_warn_unknown, issue.detail)
                    PromptIssueKind.MISSING_REQUIRED_VAR -> stringResource(R.string.prompt_tpl_entry_warn_missing, issue.detail)
                    PromptIssueKind.HARDCODED_TOOL_NAME -> stringResource(R.string.prompt_tpl_entry_warn_tool, issue.detail)
                    else -> null
                }
                message?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            }
            if (!formatOk) {
                Text(stringResource(R.string.prompt_tpl_entry_warn_format), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            if (preview.isNotEmpty()) {
                Text(stringResource(R.string.prompt_tpl_entry_preview), style = MaterialTheme.typography.labelMedium)
                Text(preview, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (editable && baseText != null) {
                Text(stringResource(R.string.prompt_tpl_entry_default), style = MaterialTheme.typography.labelMedium)
                Text(baseText, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (editable) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                    TextButton(onClick = { onSave(null) }) { Text(stringResource(R.string.prompt_tpl_entry_reset)) }
                    TextButton(enabled = formatOk, onClick = { onSave(field.text) }) { Text(stringResource(R.string.prompt_tpl_entry_save)) }
                }
            }
        }
    }
}
