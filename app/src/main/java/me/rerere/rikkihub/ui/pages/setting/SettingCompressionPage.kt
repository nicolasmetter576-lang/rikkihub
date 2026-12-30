package me.rerere.rikkihub.ui.pages.setting

import me.rerere.rikkihub.ui.theme.LocalFinishes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import me.rerere.rikkihub.ui.components.ui.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import androidx.compose.material3.Scaffold
import me.rerere.rikkihub.ui.components.ui.SegmentedButton
import me.rerere.rikkihub.ui.components.ui.segmentShape
import me.rerere.rikkihub.ui.components.ui.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import me.rerere.rikkihub.ui.components.ui.AppTopBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.ai.provider.ModelType
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.ai.AutoCompressMode
import me.rerere.rikkihub.data.ai.CarryOriginalsMode
import me.rerere.rikkihub.data.ai.CompressionConfig
import me.rerere.rikkihub.data.ai.CompressionTemplate
import me.rerere.rikkihub.data.ai.CompressionTemplates
import me.rerere.rikkihub.data.ai.prompts.builtInCompressStructure
import me.rerere.rikkihub.data.datastore.findModelById
import me.rerere.rikkihub.data.datastore.getCurrentAssistant
import me.rerere.rikkihub.service.compressionInputBudget
import me.rerere.rikkihub.ui.components.ai.KeepRecentStepper
import me.rerere.rikkihub.ui.components.ai.ModelSelector
import me.rerere.rikkihub.ui.components.ui.Slider
import kotlin.math.roundToInt
import me.rerere.rikkihub.ui.components.ai.carryOriginalsModeName
import me.rerere.rikkihub.ui.components.ai.compressModeName
import me.rerere.rikkihub.ui.components.ai.compressTemplateName
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.components.ui.CardGroup
import me.rerere.rikkihub.ui.components.ui.CardGroupValue
import me.rerere.rikkihub.ui.components.ui.rememberSettingSearchListState
import me.rerere.rikkihub.ui.components.ui.switchItem
import me.rerere.rikkihub.ui.components.ui.toast.ToastAction
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.utils.plus
import org.koin.androidx.compose.koinViewModel
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

private val SUMMARY_TOKEN_PRESETS = listOf(1024, 2048, 4096, 8192, 16384)
private val CHUNK_TIMEOUT_PRESETS: List<Int?> = listOf(null, 60, 120, 180, 300)

/** 上下文压缩的全局设置：自动档位、触发 / 目标比例、保留条数、摘要长度、压缩模型、摘要模板。 */
@Composable
fun SettingCompressionPage(vm: SettingVM = koinViewModel()) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val config = settings.compression.normalized()
    var viewing by remember { mutableStateOf<String?>(null) }
    var editing by remember { mutableStateOf<SettingItemEdit<CompressionTemplate>?>(null) }
    val toaster = LocalToaster.current
    val context = LocalContext.current
    fun showDeleted(template: CompressionTemplate, index: Int, wasDefault: Boolean, epoch: Long) {
        toaster.show(
            if (wasDefault) context.getString(
                R.string.setting_compression_template_deleted_default,
                template.name, context.getString(R.string.compress_template_general),
            ) else context.getString(R.string.setting_compression_template_deleted, template.name),
            type = ToastType.Info,
            duration = 6.seconds,
            action = ToastAction(context.getString(R.string.history_page_undo)) {
                vm.commitItem(
                    SettingItemEdit(template, true, epoch),
                    onSaved = {},
                    onError = {
                        toaster.show(context.getString(it, CompressionConfig.MAX_CUSTOM_TEMPLATES), type = ToastType.Error)
                    },
                ) { latest ->
                    latest.copy(compression = latest.compression.restoreTemplate(template, index, wasDefault))
                }
            },
        )
    }
    fun newTemplate(prompt: String) {
        editing = SettingItemEdit(CompressionTemplate(Uuid.random().toString(), "", prompt), true, settings.readEpoch)
    }
    Scaffold(
        topBar = {
            AppTopBar(
                title = { Text(stringResource(R.string.setting_compression_title)) },
                navigationIcon = { BackButton() },
            )
        },
        containerColor = LocalFinishes.current.linen,
    ) { contentPadding ->
        LazyColumn(
            state = rememberSettingSearchListState(Screen.SettingCompression),
            modifier = Modifier.fillMaxSize(),
            contentPadding = contentPadding + PaddingValues(8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item("intro") {
                Text(
                    stringResource(R.string.setting_compression_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 12.dp),
                )
            }
            item("mode") {
                val chatModel = settings.findModelById(settings.getCurrentAssistant().chatModelId ?: settings.chatModelId)
                val unknownWindow = chatModel != null && compressionInputBudget(chatModel, null) == null
                CardGroup(modifier = Modifier.padding(horizontal = AppSpacing.xxs)) {
                    item(
                        headlineContent = { Text(stringResource(R.string.compress_mode_label)) },
                        supportingContent = {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(stringResource(R.string.setting_compression_mode_desc))
                                val modes = AutoCompressMode.entries
                                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().testTag("compression-mode")) {
                                    modes.forEachIndexed { index, mode ->
                                        SegmentedButton(
                                            shape = segmentShape(index, modes.size),
                                            onClick = { vm.updateCompression { it.copy(mode = mode) } },
                                            selected = config.mode == mode,
                                        ) { Text(compressModeName(mode), maxLines = 1) }
                                    }
                                }
                                if (unknownWindow && config.mode != AutoCompressMode.OFF) {
                                    Text(
                                        stringResource(R.string.setting_compression_unknown_window),
                                        color = MaterialTheme.colorScheme.error,
                                    )
                                }
                            }
                        },
                        searchKey = R.string.compress_mode_label,
                    )
                }
            }
            item("thresholds") {
                CardGroup(modifier = Modifier.padding(horizontal = AppSpacing.xxs)) {
                    formItem(
                        headlineContent = { Text(stringResource(R.string.setting_compression_trigger)) },
                        searchKey = R.string.setting_compression_trigger,
                    ) {
                        SettingIntSlider(
                            value = config.triggerPercent,
                            range = CompressionConfig.MIN_TRIGGER_PERCENT..CompressionConfig.MAX_TRIGGER_PERCENT,
                            label = { stringResource(R.string.setting_compression_percent_value, it) },
                            onValueChange = { percent -> vm.updateCompression { it.copy(triggerPercent = percent).normalized() } },
                            testTag = "compression-trigger",
                        )
                    }
                    formItem(
                        headlineContent = { Text(stringResource(R.string.setting_compression_target)) },
                        supportingContent = { Text(stringResource(R.string.setting_compression_target_desc)) },
                        searchKey = R.string.setting_compression_target,
                    ) {
                        SettingIntSlider(
                            value = config.targetPercent,
                            range = CompressionConfig.MIN_TARGET_PERCENT..(config.triggerPercent - 5),
                            label = { stringResource(R.string.setting_compression_percent_value, it) },
                            onValueChange = { percent -> vm.updateCompression { it.copy(targetPercent = percent) } },
                            testTag = "compression-target",
                        )
                    }
                    formItem(
                        headlineContent = { Text(stringResource(R.string.chat_page_compress_keep_recent)) },
                        supportingContent = { Text(stringResource(R.string.setting_compression_keep_recent_desc)) },
                        searchKey = R.string.chat_page_compress_keep_recent,
                    ) {
                        val maxKeep = CompressionConfig.MAX_KEEP_RECENT
                        val focusManager = LocalFocusManager.current
                        var dragging by remember(config.keepRecent) {
                            mutableFloatStateOf(config.keepRecent.coerceIn(0, maxKeep).toFloat())
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            KeepRecentStepper(
                                keepRecent = dragging.roundToInt(),
                                onChange = { keep ->
                                    val clamped = keep.coerceIn(0, maxKeep)
                                    dragging = clamped.toFloat()
                                    vm.updateCompression { it.copy(keepRecent = clamped) }
                                },
                                maxValue = maxKeep,
                                showTitle = false,
                                showDescription = false,
                                testTagPrefix = "compression-keep-recent",
                            )
                            Slider(
                                value = dragging,
                                onValueChange = {
                                    focusManager.clearFocus()
                                    dragging = it
                                },
                                onValueChangeFinished = {
                                    val clamped = dragging.roundToInt().coerceIn(0, maxKeep)
                                    vm.updateCompression { it.copy(keepRecent = clamped) }
                                },
                                valueRange = 0f..maxKeep.toFloat(),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("compression-keep-recent"),
                            )
                        }
                    }
                    formItem(
                        headlineContent = { Text(stringResource(R.string.setting_compression_summary_tokens)) },
                        trailingContent = {
                            CardGroupValue(stringResource(R.string.setting_compression_tokens_value, config.summaryTokens))
                        },
                        searchKey = R.string.setting_compression_summary_tokens,
                    ) {
                        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                            SUMMARY_TOKEN_PRESETS.forEachIndexed { index, tokens ->
                                SegmentedButton(
                                    shape = segmentShape(index, SUMMARY_TOKEN_PRESETS.size),
                                    onClick = { vm.updateCompression { it.copy(summaryTokens = tokens) } },
                                    selected = config.summaryTokens == tokens,
                                    icon = {},
                                ) { Text("${tokens / 1024}K", maxLines = 1) }
                            }
                        }
                    }
                }
            }
            item("model") {
                CardGroup(
                    modifier = Modifier.padding(horizontal = AppSpacing.xxs),
                    title = { Text(stringResource(R.string.setting_compression_model)) },
                ) {
                    item(
                        headlineContent = {
                            ModelSelector(
                                modelId = config.modelId,
                                providers = settings.providers,
                                type = ModelType.CHAT,
                                allowClear = true,
                                currentCliEffort = config.cliEffort,
                                onSelectWithEffort = { model, effort ->
                                    val id = model.takeIf { it.modelId.isNotBlank() }?.id
                                    vm.updateCompression { it.copy(modelId = id, cliEffort = effort) }
                                },
                                modifier = Modifier.testTag("compression-model"),
                            )
                        },
                        supportingContent = {
                            val chosen = config.modelId?.let { settings.findModelById(it) }
                            Text(
                                stringResource(
                                    if (chosen == null) R.string.setting_compression_model_follow
                                    else R.string.setting_compression_model_cache_warning
                                ),
                                color = if (chosen == null) MaterialTheme.colorScheme.onSurfaceVariant
                                else MaterialTheme.colorScheme.error,
                            )
                        },
                        searchKey = R.string.setting_compression_model,
                    )
                }
            }
            item("carry") {
                CardGroup(
                    modifier = Modifier.padding(horizontal = AppSpacing.xxs),
                    title = { Text(stringResource(R.string.setting_compression_carry_title)) },
                ) {
                    formItem(
                        headlineContent = { Text(stringResource(R.string.setting_compression_carry_mode)) },
                        supportingContent = { Text(stringResource(R.string.setting_compression_carry_mode_desc)) },
                        searchKey = R.string.setting_compression_carry_mode,
                    ) {
                        val modes = CarryOriginalsMode.entries
                        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().testTag("compression-carry-mode")) {
                            modes.forEachIndexed { index, mode ->
                                SegmentedButton(
                                    shape = segmentShape(index, modes.size),
                                    onClick = { vm.updateCompression { it.copy(carryOriginalsMode = mode) } },
                                    selected = config.carryOriginalsMode == mode,
                                ) { Text(carryOriginalsModeName(mode), maxLines = 1, overflow = TextOverflow.Ellipsis) }
                            }
                        }
                    }
                    formItem(
                        headlineContent = { Text(stringResource(R.string.setting_compression_carry_count)) },
                        searchKey = R.string.setting_compression_carry_count,
                    ) {
                        SettingIntSlider(
                            value = config.carryOriginalsCount.coerceIn(CompressionConfig.MIN_CARRY_COUNT, 30),
                            range = CompressionConfig.MIN_CARRY_COUNT..30,
                            enabled = config.carryOriginalsMode == CarryOriginalsMode.RECENT,
                            label = { stringResource(R.string.setting_compression_carry_count_value, it) },
                            onValueChange = { count -> vm.updateCompression { it.copy(carryOriginalsCount = count) } },
                            testTag = "compression-carry-count",
                        )
                    }
                    switchItem(
                        checked = config.carryIncludeReplies,
                        onCheckedChange = { enabled -> vm.updateCompression { it.copy(carryIncludeReplies = enabled) } },
                        enabled = config.carryOriginalsMode != CarryOriginalsMode.OFF,
                        headlineContent = { Text(stringResource(R.string.setting_compression_carry_replies)) },
                        supportingContent = { Text(stringResource(R.string.setting_compression_carry_replies_desc)) },
                        modifier = Modifier.testTag("compression-carry-replies"),
                        searchKey = R.string.setting_compression_carry_replies,
                    )
                }
            }
            item("chunk") {
                var timeoutMenuExpanded by remember { mutableStateOf(false) }
                val timeoutLabel = config.chunkTimeoutSeconds?.let {
                    stringResource(R.string.setting_compression_chunk_timeout_seconds, it)
                } ?: stringResource(R.string.setting_compression_chunk_timeout_follow)
                CardGroup(
                    modifier = Modifier.padding(horizontal = AppSpacing.xxs),
                    title = { Text(stringResource(R.string.setting_compression_chunk_title)) },
                ) {
                    formItem(
                        headlineContent = { Text(stringResource(R.string.setting_compression_max_requests)) },
                        supportingContent = {
                            Text(
                                "${stringResource(R.string.setting_compression_max_requests_desc)}\n${stringResource(R.string.setting_compression_chunk_desc)}"
                            )
                        },
                        searchKey = R.string.setting_compression_max_requests,
                    ) {
                        SettingIntSlider(
                            value = config.maxChunkRequests,
                            range = CompressionConfig.MIN_MAX_CHUNK_REQUESTS..CompressionConfig.MAX_MAX_CHUNK_REQUESTS,
                            label = { stringResource(R.string.setting_compression_max_requests_value, it) },
                            onValueChange = { count -> vm.updateCompression { it.copy(maxChunkRequests = count) } },
                            testTag = "compression-max-requests",
                        )
                    }
                    item(
                        onClick = { timeoutMenuExpanded = true },
                        headlineContent = { Text(stringResource(R.string.setting_compression_chunk_timeout)) },
                        trailingContent = {
                            Box {
                                CardGroupValue(timeoutLabel)
                                DropdownMenu(
                                    expanded = timeoutMenuExpanded,
                                    onDismissRequest = { timeoutMenuExpanded = false },
                                ) {
                                    CHUNK_TIMEOUT_PRESETS.forEach { preset ->
                                        val label = preset?.let {
                                            stringResource(R.string.setting_compression_chunk_timeout_seconds, it)
                                        } ?: stringResource(R.string.setting_compression_chunk_timeout_follow)
                                        DropdownMenuItem(
                                            text = { Text(label) },
                                            onClick = {
                                                timeoutMenuExpanded = false
                                                vm.updateCompression { it.copy(chunkTimeoutSeconds = preset) }
                                            },
                                        )
                                    }
                                }
                            }
                        },
                        modifier = Modifier.testTag("compression-chunk-timeout"),
                        searchKey = R.string.setting_compression_chunk_timeout,
                    )
                }
            }
            item("templates") {
                CardGroup(
                    modifier = Modifier.padding(horizontal = AppSpacing.xxs),
                    title = { Text(stringResource(R.string.setting_compression_templates)) },
                ) {
                    val defaultLabel = @Composable { id: String ->
                        if (config.templateId == id) CardGroupValue(stringResource(R.string.setting_compression_template_default))
                    }
                    CompressionTemplates.BUILT_IN.forEach { id ->
                        item(
                            onClick = { viewing = id },
                            headlineContent = { Text(compressTemplateName(config, id)) },
                            supportingContent = { Text(stringResource(R.string.setting_compression_template_builtin)) },
                            trailingContent = { defaultLabel(id) },
                            modifier = Modifier.testTag("compression-template-$id"),
                        )
                    }
                    config.customTemplates.forEach { template ->
                        item(
                            onClick = { editing = SettingItemEdit(template, false, settings.readEpoch) },
                            headlineContent = { Text(template.name) },
                            trailingContent = { defaultLabel(template.id) },
                        )
                    }
                    if (config.customTemplates.size < CompressionConfig.MAX_CUSTOM_TEMPLATES) {
                        item(
                            onClick = { newTemplate("") },
                            headlineContent = {
                                Text(
                                    stringResource(R.string.setting_compression_template_add),
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            },
                            modifier = Modifier.testTag("compression-template-add"),
                            searchKey = R.string.setting_compression_templates,
                        )
                    }
                }
            }
        }
    }

    viewing?.let { id ->
        BuiltInTemplateDialog(
            name = compressTemplateName(config, id),
            prompt = builtInCompressStructure(id),
            isDefault = config.templateId == id,
            onSetDefault = { vm.updateCompression { it.copy(templateId = id) } },
            onCopy = {
                viewing = null
                newTemplate(builtInCompressStructure(id))
            },
            onDismiss = { viewing = null },
        )
    }
    editing?.let { edit ->
        val template = edit.item
        val saveCopy = edit.saveCopy
        CustomTemplateDialog(
            edit = edit,
            isDefault = config.templateId == template.id,
            onSave = { saved, makeDefault ->
                val item = if (saveCopy) saved.copy(id = Uuid.random().toString()) else saved
                val original = template.takeUnless { edit.isNew || saveCopy }
                vm.commitItem(edit, { editing = null }) { latest ->
                    latest.copy(compression = latest.compression.saveTemplate(original, item, makeDefault))
                }
            },
            onDelete = {
                var index = -1
                var wasDefault = false
                vm.commitItem(edit, {
                    editing = null
                    showDeleted(template, index, wasDefault, edit.epoch)
                }) { latest ->
                    val current = latest.compression
                    index = current.customTemplates.indexOf(template)
                    wasDefault = current.templateId == template.id
                    latest.copy(compression = current.removeTemplate(template))
                }
            },
            onDismiss = { editing = null },
        )
    }
}

internal fun CompressionConfig.removeTemplate(template: CompressionTemplate): CompressionConfig {
    if (template !in customTemplates) throw SettingItemEdit.Changed()
    return copy(
        customTemplates = customTemplates - template,
        templateId = if (templateId == template.id) CompressionTemplates.GENERAL else templateId,
    )
}

/** 撤销 [removeTemplate]。删除后另选过默认模板的，保留新选择。 */
internal fun CompressionConfig.restoreTemplate(
    template: CompressionTemplate,
    index: Int,
    wasDefault: Boolean,
): CompressionConfig {
    if (customTemplates.any { it.id == template.id }) return this
    if (customTemplates.size >= CompressionConfig.MAX_CUSTOM_TEMPLATES) throw SettingItemEdit.Full()
    return copy(
        customTemplates = customTemplates.toMutableList().apply { add(index.coerceAtMost(size), template) },
        templateId = if (wasDefault && templateId == CompressionTemplates.GENERAL) template.id else templateId,
    )
}

private fun CompressionConfig.saveTemplate(
    original: CompressionTemplate?,
    saved: CompressionTemplate,
    makeDefault: Boolean,
): CompressionConfig {
    val index = customTemplates.indexOfFirst { it.id == saved.id }
    val templates = if (original == null) {
        if (index >= 0) throw SettingItemEdit.Changed()
        if (customTemplates.size >= CompressionConfig.MAX_CUSTOM_TEMPLATES) throw SettingItemEdit.Full()
        customTemplates + saved
    } else {
        val current = customTemplates.getOrNull(index) ?: throw SettingItemEdit.Changed()
        val merged = current.copy(
            name = mergeSettingField(original.name, saved.name, current.name),
            prompt = mergeSettingField(original.prompt, saved.prompt, current.prompt),
        )
        customTemplates.toMutableList().apply { set(index, merged) }
    }
    return copy(customTemplates = templates, templateId = if (makeDefault) saved.id else templateId)
}

@Composable
private fun BuiltInTemplateDialog(
    name: String,
    prompt: String,
    isDefault: Boolean,
    onSetDefault: () -> Unit,
    onCopy: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(name) },
        text = {
            Text(
                prompt,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState()),
            )
        },
        confirmButton = {
            TextButton(onClick = onCopy) { Text(stringResource(R.string.setting_compression_template_copy)) }
        },
        dismissButton = {
            if (!isDefault) {
                TextButton(onClick = {
                    onSetDefault()
                    onDismiss()
                }) { Text(stringResource(R.string.setting_compression_template_set_default)) }
            }
        },
    )
}

@Composable
private fun CustomTemplateDialog(
    edit: SettingItemEdit<CompressionTemplate>,
    isDefault: Boolean,
    onSave: (CompressionTemplate, makeDefault: Boolean) -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    val template = edit.item
    var name by remember { mutableStateOf(template.name) }
    var prompt by remember { mutableStateOf(template.prompt) }
    val nameTooLong = name.trim().length > CompressionConfig.MAX_TEMPLATE_NAME
    val promptTooLong = prompt.trim().length > CompressionConfig.MAX_TEMPLATE_PROMPT
    val changed = edit.isNew || name.trim() != template.name || prompt.trim() != template.prompt
    val valid = !edit.saving && !nameTooLong && !promptTooLong && name.isNotBlank() && prompt.isNotBlank()
    AlertDialog(
        onDismissRequest = { if (!edit.saving) onDismiss() },
        title = { Text(stringResource(if (edit.isNew) R.string.setting_compression_template_add else R.string.edit)) },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.verticalScroll(rememberScrollState()),
            ) {
                OutlinedTextField(
                    value = name,
                    enabled = !edit.saving,
                    onValueChange = { name = it },
                    isError = nameTooLong,
                    supportingText = if (nameTooLong) {
                        { Text(stringResource(R.string.settings_text_too_long, name.trim().length, CompressionConfig.MAX_TEMPLATE_NAME)) }
                    } else null,
                    label = { Text(stringResource(R.string.setting_compression_template_name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("compression-template-name"),
                )
                OutlinedTextField(
                    value = prompt,
                    enabled = !edit.saving,
                    onValueChange = { prompt = it },
                    isError = promptTooLong,
                    supportingText = if (promptTooLong) {
                        { Text(stringResource(R.string.settings_text_too_long, prompt.trim().length, CompressionConfig.MAX_TEMPLATE_PROMPT)) }
                    } else null,
                    label = { Text(stringResource(R.string.setting_compression_template_prompt)) },
                    minLines = 6,
                    maxLines = 12,
                    textStyle = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.fillMaxWidth().testTag("compression-template-prompt"),
                )
                Text(
                    stringResource(R.string.setting_compression_template_prompt_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                edit.error?.let {
                    Text(stringResource(it, CompressionConfig.MAX_CUSTOM_TEMPLATES),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (!edit.isNew && !edit.saveCopy) {
                        TextButton(enabled = !edit.saving, onClick = onDelete) {
                            Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error)
                        }
                    }
                    if (!isDefault && !edit.saveCopy) {
                        TextButton(
                            onClick = { onSave(template.copy(name = name.trim(), prompt = prompt.trim()), true) },
                            enabled = valid,
                        ) {
                            Text(stringResource(
                                if (changed) R.string.setting_compression_template_save_default
                                else R.string.setting_compression_template_set_default
                            ))
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onSave(template.copy(name = name.trim(), prompt = prompt.trim()), false) },
                enabled = valid,
                modifier = Modifier.testTag("compression-template-save"),
            ) { Text(stringResource(if (edit.saveCopy) R.string.settings_save_copy else R.string.confirm)) }
        },
        dismissButton = {
            TextButton(enabled = !edit.saving, onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}
