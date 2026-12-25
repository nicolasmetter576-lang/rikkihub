package me.rerere.rikkihub.ui.pages.setting

import me.rerere.rikkihub.ui.theme.LocalFinishes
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
import me.rerere.rikkihub.ui.components.ui.AssistChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import me.rerere.rikkihub.ui.components.ui.AppTopBar
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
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
import me.rerere.rikkihub.ui.components.ui.rememberDraftSheetState
import me.rerere.rikkihub.ui.theme.AppSpacing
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
    val stored = custom ?: data.builtins[id]
    var query by rememberSaveable { mutableStateOf("") }
    var editingKey by rememberSaveable { mutableStateOf<String?>(null) }
    var lastSeen by remember { mutableStateOf(stored) }
    SideEffect { if (stored != null) lastSeen = stored }
    // 正在编辑时模板在网页端被删，编辑框要留着，让用户把文字复制走
    val template = stored ?: lastSeen.takeIf { editingKey != null }
    val editable = id !in data.builtins
    Scaffold(
        topBar = {
            AppTopBar(
                title = { Text(template?.let { promptTemplateDisplayName(it) } ?: stringResource(R.string.prompt_tpl_title), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = { BackButton() },
            )
        },
        containerColor = LocalFinishes.current.linen,
    ) { contentPadding ->
        if (template == null) {
            Text(stringResource(R.string.setting_page_tools_not_found), modifier = Modifier.padding(contentPadding).padding(AppSpacing.sm))
            return@Scaffold
        }
        val chain = remember(template) { data.chainOf(template) }
        fun effective(key: String): String = chain.firstNotNullOfOrNull { it[key] }.orEmpty()
        val baseChain = remember(template) {
            if (!editable) emptyList() else data.builtins[template.base]?.let(data::chainOf).orEmpty()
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
            if (!editable) {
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
                        edited = editable && meta.key in template.entries,
                        onClick = { editingKey = meta.key },
                    )
                }
            }
        }

        editingKey?.let { key ->
            val meta = data.keys[key]
            if (meta != null) {
                val currentText = effective(key)
                val draft = rememberSaveable(key, saver = PromptEntryDraft.Saver) {
                    PromptEntryDraft(currentText, template.entries[key])
                }
                val edit = remember(key) { SettingItemEdit(key, isNew = false, epoch = settings.readEpoch) }
                val others = remember(settings.promptTemplates) {
                    settings.promptTemplates.filter { it.id != id }.sumOf(PromptTemplateCodec::sizeOf)
                }
                EntrySheet(
                    meta = meta,
                    template = template,
                    editable = editable,
                    removed = stored == null,
                    draft = draft,
                    edit = edit,
                    otherTemplateBytes = others,
                    baseText = baseText(key),
                    overridden = settings.overriddenToolEntry(key),
                    knownToolNames = promptKnownToolNames,
                    userName = RikkihubMacros.userName(settings),
                    onDismiss = { editingKey = null },
                    onSave = {
                        // 已经提示过别处改动，再点一次就用现在这版覆盖
                        if (edit.saveCopy) {
                            draft.opened = template.entries[key]
                            edit.saveCopy = false
                        }
                        val text = draft.field.text
                        val opened = draft.opened
                        vm.commitItem(edit, { editingKey = null }) { it.withPromptEntry(id, key, opened, text) }
                    },
                )
            }
        }
    }
}

/**
 * 保存一条文字。[opened] 是打开编辑时存着的内容（null 表示跟随基础模板），现存内容已经不同就报冲突。
 * 和基础模板一样就不存，这样基础模板升级后这一条自动跟进。
 */
internal fun Settings.withPromptEntry(id: String, key: String, opened: String?, text: String): Settings {
    val data = PromptRegistry.data
    val current = promptTemplates.firstOrNull { it.id == id } ?: throw SettingItemEdit.Changed()
    val base = data.builtins[current.base]?.let(data::chainOf).orEmpty().firstNotNullOfOrNull { it[key] }
    val entry = mergeSettingField(opened, text.takeIf { it != base }, current.entries[key])
    val next = current.copy(entries = if (entry == null) current.entries - key else current.entries + (key to entry))
    return copy(promptTemplates = promptTemplates.map { if (it.id == id) next else it })
}

/** 超出的那一项上限；[bytes] 是保存后的大小。 */
internal class PromptEntryOversize(@param:StringRes val message: Int, val bytes: Int, val limit: Int)

/**
 * [entry] 为 null 表示跟随基础模板、不占大小，[otherTemplateBytes] 是其他自定义模板的合计大小。
 * 三项上限和 [PromptTemplateCodec.check] 一致。
 */
internal fun promptEntryOversize(template: PromptTemplate, key: String, entry: String?, otherTemplateBytes: Int): PromptEntryOversize? {
    val size = entry?.toByteArray()?.size ?: 0
    val whole = PromptTemplateCodec.sizeOf(template.copy(entries = if (entry == null) template.entries - key else template.entries + (key to entry)))
    return when {
        size > PromptTemplateCodec.MAX_ENTRY_BYTES ->
            PromptEntryOversize(R.string.prompt_tpl_entry_too_large, size, PromptTemplateCodec.MAX_ENTRY_BYTES)
        whole > PromptTemplateCodec.MAX_TEMPLATE_BYTES ->
            PromptEntryOversize(R.string.prompt_tpl_entry_template_too_large, whole, PromptTemplateCodec.MAX_TEMPLATE_BYTES)
        whole + otherTemplateBytes > PromptTemplateCodec.MAX_TOTAL_BYTES ->
            PromptEntryOversize(R.string.prompt_tpl_entry_total_too_large, whole + otherTemplateBytes, PromptTemplateCodec.MAX_TOTAL_BYTES)
        else -> null
    }
}

/** 一条文字的未保存稿。[opened] 是打开时存着的内容，null 表示跟随基础模板。 */
private class PromptEntryDraft(val initial: String, opened: String?, field: TextFieldValue, replaced: String?) {
    constructor(initial: String, opened: String?) : this(initial, opened, TextFieldValue(initial, TextRange(initial.length)), null)

    var opened by mutableStateOf(opened)
    var field by mutableStateOf(field)

    /** 恢复基础文字前的稿子，供撤销。 */
    var replaced by mutableStateOf(replaced)

    companion object {
        // 系统保存界面状态有 1 MB 的总上限，超过会闪退，特别长的稿子不存进去
        private const val MAX_SAVED_CHARS = 128 * 1024

        val Saver = listSaver<PromptEntryDraft, Any?>(
            save = { draft ->
                val text = draft.field.text
                val chars = draft.initial.length + text.length + (draft.opened?.length ?: 0) + (draft.replaced?.length ?: 0)
                if (chars > MAX_SAVED_CHARS) emptyList()
                else listOf(draft.initial, draft.opened, text, draft.field.selection.start, draft.field.selection.end, draft.replaced)
            },
            restore = {
                PromptEntryDraft(it[0] as String, it[1] as String?, TextFieldValue(it[2] as String, TextRange(it[3] as Int, it[4] as Int)), it[5] as String?)
            },
        )
    }
}

/** 注册表里的分组名带对照清单的编号（`04-本地工具`），按编号换成界面语言的名字。 */
private fun promptGroupLabel(group: String): Int? = when (group.substringBefore('-')) {
    "01" -> R.string.prompt_tpl_group_general
    "02" -> R.string.prompt_tpl_group_workspace
    "03" -> R.string.prompt_tpl_group_files
    "04" -> R.string.prompt_tpl_group_local
    "05" -> R.string.prompt_tpl_group_memory
    "09" -> R.string.creator_skill_title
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
    /** 编辑途中模板在别处被删。 */
    removed: Boolean,
    draft: PromptEntryDraft,
    edit: SettingItemEdit<String>,
    otherTemplateBytes: Int,
    baseText: String?,
    overridden: Boolean,
    knownToolNames: Set<String>,
    userName: String,
    onDismiss: () -> Unit,
    onSave: () -> Unit,
) {
    val field = draft.field
    val data = PromptRegistry.data
    val issues = remember(field.text) { PromptTemplateCodec.lint(meta, field.text, knownToolNames) }
    val formatOk = remember(field.text) { PromptTemplateCodec.formatOk(meta, field.text) }
    val preview = remember(field.text, template) {
        runCatching {
            val edited = template.copy(entries = template.entries + (meta.key to field.text))
            PromptTexts.of(edited, data, userName).text(meta.key, meta.vars.associateWith { "‹$it›" })
        }.getOrDefault("")
    }

    val oversize = remember(field.text, template, otherTemplateBytes) {
        if (editable) promptEntryOversize(template, meta.key, field.text.takeIf { it != baseText }, otherTemplateBytes) else null
    }
    val blocked = when {
        !editable -> null
        removed -> stringResource(R.string.prompt_tpl_entry_removed)
        oversize != null -> stringResource(oversize.message, (oversize.bytes + 1023) / 1024, oversize.limit / 1024)
        !formatOk -> stringResource(R.string.prompt_tpl_entry_warn_format)
        else -> null
    }
    val failure = edit.error?.let {
        stringResource(if (it == R.string.settings_item_changed) R.string.prompt_tpl_entry_changed else it)
    }

    fun change(value: TextFieldValue) {
        if (value.text != draft.field.text) edit.error = null
        draft.field = value
    }

    fun insert(token: String) {
        val selection = field.selection
        val next = field.text.replaceRange(selection.min, selection.max, token)
        change(TextFieldValue(next, TextRange(selection.min + token.length)))
    }

    ModalBottomSheet(
        onDismissRequest = { if (!edit.saving) onDismiss() },
        sheetState = rememberDraftSheetState(
            dirty = editable && field.text != draft.initial,
            saving = edit.saving,
            onSave = { if (blocked == null) onSave() },
            onDiscard = onDismiss,
        ),
        sheetGesturesEnabled = !edit.saving,
    ) {
        Column(
            modifier = Modifier
                .weight(1f, fill = false)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = if (editable) 12.dp else 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(entryTitle(meta), style = MaterialTheme.typography.titleMedium)
            if (entryTitle(meta) != meta.key) {
                Text(meta.key, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline, fontFamily = FontFamily.Monospace)
            }
            if (overridden) {
                Text(stringResource(R.string.prompt_tpl_entry_overridden), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            androidx.compose.material3.OutlinedTextField(
                value = field,
                onValueChange = ::change,
                label = { Text(stringResource(R.string.prompt_tpl_entry_text)) },
                readOnly = !editable || edit.saving,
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
                    tokens.forEach { token -> AssistChip(onClick = { if (!edit.saving) insert(token) }, label = { Text(token) }) }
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
            if (preview.isNotEmpty()) {
                Text(stringResource(R.string.prompt_tpl_entry_preview), style = MaterialTheme.typography.labelMedium)
                Text(preview, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (editable && baseText != null) {
                Text(stringResource(R.string.prompt_tpl_entry_default), style = MaterialTheme.typography.labelMedium)
                Text(baseText, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (editable) {
            HorizontalDivider()
            Column(Modifier.fillMaxWidth().imePadding().padding(horizontal = 16.dp, vertical = 6.dp)) {
                (blocked ?: failure)?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
                FlowRow(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                    val replaced = draft.replaced
                    if (replaced != null && field.text == baseText) {
                        TextButton(
                            enabled = !edit.saving,
                            onClick = {
                                change(TextFieldValue(replaced, TextRange(replaced.length)))
                                draft.replaced = null
                            },
                        ) { Text(stringResource(R.string.prompt_tpl_entry_reset_undo)) }
                    } else {
                        TextButton(
                            enabled = !edit.saving && baseText != null && field.text != baseText,
                            onClick = {
                                draft.replaced = field.text
                                change(TextFieldValue(baseText.orEmpty(), TextRange(baseText.orEmpty().length)))
                            },
                        ) { Text(stringResource(R.string.prompt_tpl_entry_reset)) }
                    }
                    TextButton(enabled = blocked == null && !edit.saving, onClick = onSave) {
                        Text(stringResource(R.string.prompt_tpl_entry_save))
                    }
                }
            }
        }
    }
}
