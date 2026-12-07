package me.rerere.rikkihub.ui.pages.setting

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.common.prompt.ImportReport
import me.rerere.common.prompt.PromptParseResult
import me.rerere.common.prompt.PromptRegistry
import me.rerere.common.prompt.PromptRejection
import me.rerere.common.prompt.PromptTemplate
import me.rerere.common.prompt.PromptTemplateCodec
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.ai.prompts.freePromptTemplateId
import me.rerere.rikkihub.data.ai.prompts.promptImportState
import me.rerere.rikkihub.data.ai.prompts.promptKnownToolNames
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.components.ui.CardGroup
import me.rerere.rikkihub.ui.components.ui.DropdownMenu
import me.rerere.rikkihub.ui.components.ui.rememberSettingSearchListState
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.AppTopBarHeight
import me.rerere.rikkihub.ui.theme.CustomColors
import me.rerere.rikkihub.utils.plus
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import kotlin.uuid.Uuid

private fun InputStream.readAtMost(limit: Int): ByteArray {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(16 * 1024)
    while (out.size() < limit) {
        val read = read(buffer, 0, minOf(buffer.size, limit - out.size()))
        if (read < 0) break
        out.write(buffer, 0, read)
    }
    return out.toByteArray()
}

@StringRes
internal fun builtinTemplateLabel(id: String): Int? = when (id) {
    PromptRegistry.ORIGINAL_ZH -> R.string.prompt_tpl_builtin_original_zh
    PromptRegistry.ROLEPLAY_ZH -> R.string.prompt_tpl_builtin_roleplay_zh
    PromptRegistry.ORIGINAL_EN -> R.string.prompt_tpl_builtin_original_en
    PromptRegistry.ROLEPLAY_EN -> R.string.prompt_tpl_builtin_roleplay_en
    else -> null
}

@Composable
internal fun promptTemplateDisplayName(template: PromptTemplate): String =
    builtinTemplateLabel(template.id)?.let { stringResource(it) } ?: template.name

@Composable
internal fun promptTemplateDisplayName(id: String, settings: Settings): String {
    val template = PromptRegistry.data.builtins[id] ?: settings.promptTemplates.firstOrNull { it.id == id }
    return template?.let { promptTemplateDisplayName(it) } ?: stringResource(R.string.prompt_tpl_builtin_original_en)
}

/** 新模板的 id：`t-` 加八位十六进制，符合 [PromptTemplateCodec.isValidId]。 */
private fun newTemplateId(existing: Set<String>): String {
    while (true) {
        val id = "t-" + Uuid.random().toString().take(8)
        if (id !in existing) return id
    }
}

/** [state] 是预览时看到的状态（见 [promptImportState]），提交时要和当时一致。 */
private class PendingTemplateImport(val template: PromptTemplate, val report: ImportReport, val state: String)
private class TemplateExport(val template: PromptTemplate, val full: Boolean)

private enum class ImportMode { ADD, OVERWRITE, SAVE_NEW }

private fun Settings.referencesTo(id: String): Int =
    assistants.count { it.promptTemplateId == id } + if (promptTemplateId == id) 1 else 0

/**
 * 提示词模板：选全局模板，新建、重命名、复制、删除自定义模板，JSON 导入导出，进入逐条编辑。
 * 内置四套只读，要改就以它为基础新建自定义模板。
 */
@Composable
fun SettingPromptTemplatesPage(vm: SettingVM = koinViewModel()) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val settingsStore = koinInject<SettingsStore>()
    val navController = LocalNavController.current
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    val data = PromptRegistry.data

    var creating by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf<PromptTemplate?>(null) }
    var deleting by remember { mutableStateOf<PromptTemplate?>(null) }
    var pasting by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<PendingTemplateImport?>(null) }
    var exporting by remember { mutableStateOf<TemplateExport?>(null) }

    val errorTexts = mapOf(
        PromptRejection.NOT_JSON to stringResource(R.string.prompt_tpl_error_not_template),
        PromptRejection.WRONG_FORMAT to stringResource(R.string.prompt_tpl_error_not_template),
        PromptRejection.NEWER_VERSION to stringResource(R.string.prompt_tpl_error_newer),
        PromptRejection.TOO_LARGE to stringResource(R.string.prompt_tpl_error_too_large),
        PromptRejection.BAD_ID to stringResource(R.string.prompt_tpl_error_invalid),
        PromptRejection.RESERVED_ID to stringResource(R.string.prompt_tpl_error_invalid),
        PromptRejection.BAD_BASE to stringResource(R.string.prompt_tpl_error_invalid),
        PromptRejection.BAD_NAME to stringResource(R.string.prompt_tpl_error_invalid),
        PromptRejection.BAD_LOCALE to stringResource(R.string.prompt_tpl_error_invalid),
    )
    val importDone = stringResource(R.string.prompt_tpl_import_done)
    val importChanged = stringResource(R.string.prompt_tpl_import_changed)
    val exportDone = stringResource(R.string.prompt_tpl_export_done)
    val fileFailed = stringResource(R.string.prompt_tpl_file_failed)

    fun importText(text: String) {
        when (val parsed = PromptTemplateCodec.parse(text, data, promptKnownToolNames)) {
            is PromptParseResult.Rejected -> toaster.show(errorTexts.getValue(parsed.reason))
            is PromptParseResult.Ok -> pending = PendingTemplateImport(
                parsed.template,
                parsed.report,
                vm.settings.value.promptImportState(parsed.template.id),
            )
        }
    }

    fun commitImport(import: PendingTemplateImport, mode: ImportMode) {
        scope.launch {
            var changed = false
            val ok = settingsStore.tryUpdate { latest ->
                // 覆盖或新增时，提交时的状态必须和预览时一样，否则让用户重新导入
                if (mode != ImportMode.SAVE_NEW && latest.promptImportState(import.template.id) != import.state) {
                    changed = true
                    return@tryUpdate latest
                }
                val template = if (mode == ImportMode.SAVE_NEW) {
                    import.template.copy(id = latest.freePromptTemplateId(import.template.id))
                } else {
                    import.template
                }
                latest.copy(promptTemplates = latest.promptTemplates.filterNot { it.id == template.id } + template)
            }
            when {
                changed -> toaster.show(importChanged)
                ok -> toaster.show(importDone)
            }
        }
    }

    fun readFile(uri: Uri) = scope.launch {
        try {
            val text = withContext(Dispatchers.IO) {
                context.contentResolver.openInputStream(uri)?.use { it.readAtMost(PromptTemplateCodec.MAX_IMPORT_BYTES + 1) }
                    ?: error("Cannot open the file")
            }
            // 读到上限加一字节就停：超限交给解析器报“太大”，不整个读进内存
            importText(text.decodeToString())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            toaster.show(fileFailed.format(e.message.orEmpty()))
        }
    }

    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let(::readFile) }
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val request = exporting
        if (uri == null || request == null) return@rememberLauncherForActivityResult
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(uri, "wt")?.use {
                        it.write(PromptTemplateCodec.export(request.template, data, request.full).encodeToByteArray())
                    } ?: error("Cannot write the file")
                }
                toaster.show(exportDone)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toaster.show(fileFailed.format(e.message.orEmpty()))
            }
        }
    }
    fun export(template: PromptTemplate, full: Boolean) {
        exporting = TemplateExport(template, full)
        exporter.launch("prompt-template-${template.id}.json")
    }

    fun select(id: String) = vm.updateSettings { it.copy(promptTemplateId = id) }

    fun addTemplate(base: String, name: String, entries: Map<String, String> = emptyMap()) {
        vm.updateSettings { latest ->
            val id = newTemplateId(latest.promptTemplates.mapTo(HashSet()) { it.id })
            latest.copy(promptTemplates = latest.promptTemplates + PromptTemplate(id = id, name = name, base = base, entries = entries))
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.prompt_tpl_title)) },
                navigationIcon = { BackButton() },
                colors = CustomColors.topBarColors,
                expandedHeight = AppTopBarHeight,
            )
        },
        containerColor = CustomColors.topBarColors.containerColor,
    ) { contentPadding ->
        LazyColumn(
            state = rememberSettingSearchListState(),
            modifier = Modifier.fillMaxSize().imePadding(),
            contentPadding = contentPadding + PaddingValues(8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item("intro") {
                Text(
                    stringResource(R.string.prompt_tpl_intro),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 12.dp),
                )
            }
            item("templates") {
                CardGroup(
                    modifier = Modifier.padding(horizontal = AppSpacing.xxs),
                    title = { Text(stringResource(R.string.prompt_tpl_section_global)) },
                ) {
                    for (id in PromptRegistry.BUILTIN_IDS) {
                        val template = data.builtins.getValue(id)
                        item(
                            onClick = { select(id) },
                            leadingContent = { RadioButton(selected = settings.promptTemplateId == id, onClick = null) },
                            headlineContent = { Text(promptTemplateDisplayName(template)) },
                            supportingContent = {
                                Text(
                                    stringResource(
                                        when (id) {
                                            PromptRegistry.ORIGINAL_EN -> R.string.prompt_tpl_builtin_desc_original
                                            PromptRegistry.ORIGINAL_ZH -> R.string.prompt_tpl_builtin_desc_original_zh
                                            else -> R.string.prompt_tpl_builtin_desc_roleplay
                                        },
                                    ),
                                )
                            },
                            trailingContent = {
                                val derived = stringResource(R.string.prompt_tpl_derived_name, promptTemplateDisplayName(template))
                                TemplateMenu(
                                    custom = false,
                                    onEdit = { navController.navigate(Screen.SettingPromptTemplateEdit(id)) },
                                    onRename = {},
                                    onDerive = { addTemplate(base = id, name = derived) },
                                    onExportDiff = {},
                                    onExportFull = { export(template, full = true) },
                                    onDelete = {},
                                )
                            },
                        )
                    }
                    for (template in settings.promptTemplates) {
                        item(
                            onClick = { select(template.id) },
                            leadingContent = { RadioButton(selected = settings.promptTemplateId == template.id, onClick = null) },
                            headlineContent = { Text(template.name) },
                            supportingContent = {
                                val base = promptTemplateDisplayName(template.base, settings)
                                Text(
                                    stringResource(R.string.prompt_tpl_custom_based_on, base) + " · " +
                                        stringResource(R.string.prompt_tpl_edited_count, template.entries.size),
                                )
                            },
                            trailingContent = {
                                val derived = stringResource(R.string.prompt_tpl_derived_name, template.name)
                                TemplateMenu(
                                    custom = true,
                                    onEdit = { navController.navigate(Screen.SettingPromptTemplateEdit(template.id)) },
                                    onRename = { renaming = template },
                                    onDerive = { addTemplate(base = template.base, name = derived.take(80), entries = template.entries) },
                                    onExportDiff = { export(template, full = false) },
                                    onExportFull = { export(template, full = true) },
                                    onDelete = { deleting = template },
                                )
                            },
                        )
                    }
                }
            }
            item("actions") {
                FlowRow(
                    modifier = Modifier.padding(horizontal = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(onClick = { creating = true }, shape = MaterialTheme.shapes.medium) {
                        Text(stringResource(R.string.prompt_tpl_new))
                    }
                    OutlinedButton(
                        onClick = { importer.launch(arrayOf("application/json", "text/plain", "*/*")) },
                        shape = MaterialTheme.shapes.medium,
                    ) { Text(stringResource(R.string.prompt_tpl_import_file)) }
                    OutlinedButton(onClick = { pasting = true }, shape = MaterialTheme.shapes.medium) {
                        Text(stringResource(R.string.prompt_tpl_import_paste))
                    }
                }
            }
        }
    }

    if (creating) {
        var name by remember { mutableStateOf("") }
        var base by remember { mutableStateOf(PromptRegistry.ORIGINAL_EN) }
        AlertDialog(
            onDismissRequest = { creating = false },
            title = { Text(stringResource(R.string.prompt_tpl_new_title)) },
            text = {
                // 内容可滚动：键盘弹出时底部按钮仍然留在屏幕上
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = { Text(stringResource(R.string.prompt_tpl_name_label)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(stringResource(R.string.prompt_tpl_base_label), style = MaterialTheme.typography.labelMedium)
                    for (id in PromptRegistry.BUILTIN_IDS) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .selectable(selected = base == id, role = Role.RadioButton) { base = id }
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = base == id, onClick = null)
                            Text(stringResource(builtinTemplateLabel(id)!!), modifier = Modifier.padding(start = 12.dp))
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = name.isNotBlank(),
                    onClick = {
                        addTemplate(base = base, name = name.trim().take(80))
                        creating = false
                    },
                ) { Text(stringResource(R.string.prompt_tpl_new)) }
            },
            dismissButton = { TextButton(onClick = { creating = false }) { Text(stringResource(android.R.string.cancel)) } },
        )
    }

    renaming?.let { template ->
        var name by remember(template.id) { mutableStateOf(template.name) }
        AlertDialog(
            onDismissRequest = { renaming = null },
            title = { Text(stringResource(R.string.prompt_tpl_menu_rename)) },
            text = {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(R.string.prompt_tpl_name_label)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    enabled = name.isNotBlank(),
                    onClick = {
                        val renamed = name.trim().take(80)
                        vm.updateSettings { latest ->
                            latest.copy(promptTemplates = latest.promptTemplates.map { if (it.id == template.id) it.copy(name = renamed) else it })
                        }
                        renaming = null
                    },
                ) { Text(stringResource(R.string.prompt_tpl_entry_save)) }
            },
            dismissButton = { TextButton(onClick = { renaming = null }) { Text(stringResource(android.R.string.cancel)) } },
        )
    }

    deleting?.let { template ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text(stringResource(R.string.prompt_tpl_delete_title)) },
            text = { Text(stringResource(R.string.prompt_tpl_delete_message, template.name)) },
            confirmButton = {
                TextButton(onClick = {
                    vm.updateSettings { latest -> latest.copy(promptTemplates = latest.promptTemplates.filterNot { it.id == template.id }) }
                    deleting = null
                }) { Text(stringResource(R.string.prompt_tpl_menu_delete)) }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text(stringResource(android.R.string.cancel)) } },
        )
    }

    if (pasting) {
        var text by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { pasting = false },
            title = { Text(stringResource(R.string.prompt_tpl_paste_title)) },
            text = {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    minLines = 6,
                    maxLines = 12,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    enabled = text.isNotBlank(),
                    onClick = {
                        importText(text)
                        pasting = false
                    },
                ) { Text(stringResource(R.string.prompt_tpl_import_confirm)) }
            },
            dismissButton = { TextButton(onClick = { pasting = false }) { Text(stringResource(android.R.string.cancel)) } },
        )
    }

    pending?.let { import ->
        val exists = settings.promptTemplates.any { it.id == import.template.id }
        val affected = settings.referencesTo(import.template.id)
        AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text(stringResource(R.string.prompt_tpl_import_title)) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        stringResource(
                            R.string.prompt_tpl_import_summary,
                            import.template.name,
                            import.template.entries.size,
                            promptTemplateDisplayName(import.template.base, settings),
                        ),
                    )
                    val changed = remember(import) { PromptTemplateCodec.changedFromBase(import.template, PromptRegistry.data) }
                    Text(stringResource(R.string.prompt_tpl_import_changed_entries, changed), style = MaterialTheme.typography.bodySmall)
                    if (import.report.dropped.isNotEmpty()) {
                        Text(
                            stringResource(R.string.prompt_tpl_import_dropped, import.report.dropped.size),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    if (import.report.warnings.isNotEmpty()) {
                        Text(
                            stringResource(R.string.prompt_tpl_import_warnings, import.report.warnings.size) + "\n" +
                                import.report.warnings.take(6).joinToString("\n") { "${it.key} · ${it.kind.name.lowercase()} ${it.detail}".trim() },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    val suspicious = remember(import) { PromptTemplateCodec.suspiciousKeys(import.template) }
                    if (suspicious.isNotEmpty()) {
                        Text(
                            stringResource(R.string.prompt_tpl_import_suspicious, suspicious.size) + "\n" + suspicious.take(6).joinToString("\n"),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    val defaultAssistantName = stringResource(R.string.assistant_page_default_assistant)
                    val users = settings.assistants.filter { it.promptTemplateId == import.template.id }
                        .map { it.name.ifEmpty { defaultAssistantName } }
                    if (users.isNotEmpty()) Text(users.take(6).joinToString("、"), style = MaterialTheme.typography.bodySmall)
                    if (exists) Text(stringResource(R.string.prompt_tpl_import_exists), style = MaterialTheme.typography.bodySmall)
                    // 覆盖正在用的 id，或重建一个仍被引用的已删除 id，下一次生成就会变
                    if (affected > 0) Text(stringResource(R.string.prompt_tpl_import_affects, affected), style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = {
                if (exists) {
                    TextButton(onClick = { commitImport(import, ImportMode.OVERWRITE); pending = null }) {
                        Text(stringResource(R.string.prompt_tpl_import_overwrite))
                    }
                } else {
                    TextButton(onClick = { commitImport(import, ImportMode.ADD); pending = null }) {
                        Text(stringResource(R.string.prompt_tpl_import_confirm))
                    }
                }
            },
            dismissButton = {
                Row {
                    if (exists) {
                        TextButton(onClick = { commitImport(import, ImportMode.SAVE_NEW); pending = null }) {
                            Text(stringResource(R.string.prompt_tpl_import_save_new))
                        }
                    }
                    TextButton(onClick = { pending = null }) { Text(stringResource(android.R.string.cancel)) }
                }
            },
        )
    }
}

@Composable
private fun TemplateMenu(
    custom: Boolean,
    onEdit: () -> Unit,
    onRename: () -> Unit,
    onDerive: () -> Unit,
    onExportDiff: () -> Unit,
    onExportFull: () -> Unit,
    onDelete: () -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    IconButton(onClick = { open = true }) {
        Icon(HugeIcons.MoreVertical, contentDescription = null)
    }
    DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
        DropdownMenuItem(
            text = { Text(stringResource(if (custom) R.string.prompt_tpl_menu_edit else R.string.prompt_tpl_menu_view)) },
            onClick = { open = false; onEdit() },
        )
        if (custom) {
            DropdownMenuItem(text = { Text(stringResource(R.string.prompt_tpl_menu_rename)) }, onClick = { open = false; onRename() })
        }
        DropdownMenuItem(
            text = { Text(stringResource(R.string.prompt_tpl_menu_derive)) },
            onClick = { open = false; onDerive() },
        )
        if (custom) {
            DropdownMenuItem(text = { Text(stringResource(R.string.prompt_tpl_menu_export_diff)) }, onClick = { open = false; onExportDiff() })
        }
        DropdownMenuItem(text = { Text(stringResource(R.string.prompt_tpl_menu_export_full)) }, onClick = { open = false; onExportFull() })
        if (custom) {
            DropdownMenuItem(text = { Text(stringResource(R.string.prompt_tpl_menu_delete)) }, onClick = { open = false; onDelete() })
        }
    }
}
