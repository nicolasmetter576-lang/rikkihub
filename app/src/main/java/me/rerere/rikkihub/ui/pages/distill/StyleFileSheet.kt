package me.rerere.rikkihub.ui.pages.distill

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.ManagedActivityResultLauncher
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import coil3.compose.AsyncImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.distill.DistillMarkdownService
import me.rerere.rikkihub.data.distill.DistillReadingSample
import me.rerere.rikkihub.data.distill.DistillRecipeFiles
import me.rerere.rikkihub.data.distill.DistillStyleExport
import me.rerere.rikkihub.data.distill.DistillStyleFile
import me.rerere.rikkihub.data.distill.DistillStyleFilePreview
import me.rerere.rikkihub.data.distill.DistillStyleFiles
import me.rerere.rikkihub.data.distill.DistillStyleImport
import me.rerere.rikkihub.data.distill.DistillStyleSummary
import me.rerere.rikkihub.data.distill.DistillTrialService
import me.rerere.rikkihub.data.files.FileUtils
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.Checkbox
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.components.ui.Switch
import me.rerere.rikkihub.ui.components.ui.SwitchSize
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.compactSheetTitle
import org.koin.compose.koinInject
import java.nio.charset.CharacterCodingException
import kotlin.uuid.Uuid

internal class StyleFileSession(
    val files: DistillStyleFiles,
    private val scope: CoroutineScope,
) {
    var visible by mutableStateOf(false)
    var busy by mutableStateOf(false)
    var error by mutableStateOf<Int?>(null)
    var source by mutableStateOf<DistillStyleSummary?>(null)
    var input by mutableStateOf<DistillStyleFilePreview?>(null)
    var output by mutableStateOf<DistillStyleExport?>(null)
    var target by mutableStateOf<DistillStyleSummary?>(null)
    var operationId = Uuid.random().toString()
    var pendingSave: DistillStyleExport? = null
    var choice by mutableStateOf("")
    var sampleLoader: (suspend (String) -> List<DistillReadingSample>)? = null
    var availableSamples by mutableStateOf<List<DistillReadingSample>>(emptyList())
    var includeSamples by mutableStateOf(false)
    var selectedSampleIds by mutableStateOf<Set<String>>(emptySet())
    var editedSamples by mutableStateOf<Map<String, DistillStyleFile.Sample>>(emptyMap())
    var rawImportText by mutableStateOf<String?>(null)
    var originalInput by mutableStateOf<DistillStyleFilePreview?>(null)
    var splitApplied by mutableStateOf(false)
    var showAiSplit by mutableStateOf(false)

    fun runAction(action: suspend () -> Unit) {
        if (busy) return
        visible = true
        busy = true
        error = null
        scope.launch {
            try {
                action()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                error = when (failure) {
                    is DistillStyleFiles.WrongFileType -> when (failure.detectedFormat) {
                        DistillRecipeFiles.FORMAT -> R.string.distill_file_err_recipe_in_style
                        else -> R.string.distill_exchange_err_template_in_style
                    }
                    is DistillStyleFiles.NewerVersion -> R.string.distill_file_newer
                    is DistillStyleFiles.EmptyExport -> R.string.distill_file_empty
                    is DistillStyleFiles.StaleStyle -> R.string.distill_file_stale
                    is IllegalArgumentException, is CharacterCodingException -> R.string.distill_file_invalid
                    else -> R.string.distill_file_failure
                }
            } finally {
                busy = false
            }
        }
    }

    private fun resetSamplesState() {
        availableSamples = emptyList()
        includeSamples = false
        selectedSampleIds = emptySet()
        editedSamples = emptyMap()
        rawImportText = null
        originalInput = null
        splitApplied = false
        showAiSplit = false
    }

    private fun syncExportSamples() {
        val currentOutput = output ?: return
        val currentDoc = currentOutput.document ?: return
        val nextSamples = if (!includeSamples || availableSamples.isEmpty()) {
            emptyList()
        } else {
            var defaultAssigned = false
            availableSamples
                .filter { it.id in selectedSampleIds }
                .map { raw ->
                    val edited = editedSamples[raw.id]
                    val title = edited?.title ?: raw.title
                    val text = edited?.text ?: raw.text
                    val isDefault = raw.isDefault && !defaultAssigned
                    if (isDefault) defaultAssigned = true
                    DistillStyleFile.Sample(title = title, text = text, isDefault = isDefault)
                }
        }
        output = currentOutput.copy(document = currentDoc.copy(samples = nextSamples))
    }

    fun setIncludeSamplesEnabled(enabled: Boolean) {
        includeSamples = enabled
        if (enabled && selectedSampleIds.isEmpty() && availableSamples.isNotEmpty()) {
            selectedSampleIds = availableSamples.mapTo(LinkedHashSet()) { it.id }
        }
        syncExportSamples()
    }

    fun toggleSampleSelected(sampleId: String, checked: Boolean) {
        selectedSampleIds = if (checked) selectedSampleIds + sampleId else selectedSampleIds - sampleId
        syncExportSamples()
    }

    fun editExportSample(sampleId: String, title: String, text: String) {
        val raw = availableSamples.firstOrNull { it.id == sampleId } ?: return
        editedSamples = editedSamples + (sampleId to DistillStyleFile.Sample(title = title, text = text, isDefault = raw.isDefault))
        syncExportSamples()
    }

    fun export(style: DistillStyleSummary, selection: String = "") = runAction {
        source = style
        choice = selection
        input = null
        target = null
        pendingSave = null
        output = null
        resetSamplesState()
        val complete = selection == "complete"
        val exported = files.export(
            styleId = style.id,
            complete = complete,
            blockId = selection.takeUnless { it.isEmpty() || it == "complete" },
        )
        if (complete) {
            val loaded = try {
                sampleLoader?.invoke(style.id).orEmpty().filterNot { it.deleted }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                emptyList()
            }
            availableSamples = loaded
            includeSamples = false
            selectedSampleIds = loaded.mapTo(LinkedHashSet()) { it.id }
        }
        output = exported
    }

    fun beginImport(load: suspend () -> DistillStyleFilePreview) = runAction {
        source = null
        output = null
        target = null
        input = null
        pendingSave = null
        choice = ""
        resetSamplesState()
        operationId = Uuid.random().toString()
        val loaded = load()
        input = loaded
        originalInput = loaded
    }

    fun close() {
        visible = false
        error = null
        source = null
        target = null
        input = null
        output = null
        pendingSave = null
        resetSamplesState()
        operationId = Uuid.random().toString()
    }
}

@Composable
internal fun rememberStyleFilePicker(
    vm: DistillVM,
    styles: List<DistillStyleSummary>,
): ManagedActivityResultLauncher<Array<String>, Uri?> {
    val context = LocalContext.current
    val session = vm.fileSession
    val trialService: DistillTrialService = koinInject()
    val sampleLoader = remember<suspend (String) -> List<DistillReadingSample>>(trialService) {
        { styleId -> trialService.library(styleId).samples.filterNot { it.deleted } }
    }
    session.sampleLoader = sampleLoader
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) session.beginImport {
            withContext(Dispatchers.IO) {
                val name = FileUtils.getFileNameFromUri(context, uri) ?: context.getString(R.string.distill_untitled)
                val bytes = checkNotNull(context.contentResolver.openInputStream(uri)).use { stream ->
                    val max = DistillStyleFiles.MAX_FILE_BYTES
                    val buffer = java.io.ByteArrayOutputStream()
                    val chunk = ByteArray(16 * 1024)
                    var total = 0
                    while (true) {
                        val read = stream.read(chunk)
                        if (read < 0) break
                        total += read
                        require(total <= max)
                        buffer.write(chunk, 0, read)
                    }
                    buffer.toByteArray()
                }
                val decoded = DistillStyleFiles.decodeTextBytes(bytes)
                val preview = DistillStyleFiles.preview(
                    name, decoded,
                    context.getString(R.string.distill_candidate_unassigned_badge),
                )
                if (preview.textOnly) {
                    val raw = decoded.removePrefix("\uFEFF")
                    val markerIdx = raw.lastIndexOf(DistillStyleFiles.FOOTER_MARKER)
                    session.rawImportText = if (markerIdx >= 0 && raw.trimEnd().endsWith(" -->")) {
                        raw.substring(0, markerIdx).trimEnd('\r', '\n')
                    } else {
                        raw
                    }
                }
                preview
            }
        }
    }
    val onCreated: (Uri?) -> Unit = { uri ->
        val export = session.pendingSave
        session.pendingSave = null
        if (uri != null && export != null) session.runAction {
            withContext(Dispatchers.IO) {
                val bytes = export.contents().encodeToByteArray()
                val resolver = context.contentResolver
                checkNotNull(resolver.openOutputStream(uri, "wt")).use { it.write(bytes) }
                resolver.openAssetFileDescriptor(uri, "r")?.use {
                    check(it.length < 0 || it.length == bytes.size.toLong())
                }
            }
            session.close()
            vm.showMessage(context.getString(R.string.distill_saved))
        }
    }
    val createMarkdown = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(DistillMarkdownService.MIME_TYPE), onCreated,
    )
    val createJson = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"), onCreated,
    )
    if (session.visible) {
        val shareStore: DistillMarkdownService = koinInject()
        StyleFileSheet(
            session = session,
            styles = styles,
            onSave = { export ->
                session.pendingSave = export
                val launcher = if (export.markdown != null) createMarkdown else createJson
                runCatching { launcher.launch(export.fileName) }.onFailure {
                    session.pendingSave = null
                    session.error = R.string.distill_file_failure
                }
            },
            onShare = { export ->
                session.runAction {
                    val file = shareStore.writeShareFile(export.fileName) { it.write(export.contents().encodeToByteArray()) }
                    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = if (export.markdown != null) DistillMarkdownService.MIME_TYPE else "application/json"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        putExtra(Intent.EXTRA_SUBJECT, export.fileName)
                        clipData = ClipData.newRawUri(export.fileName, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    context.startActivity(Intent.createChooser(intent, export.fileName))
                }
            },
            onImport = { preview ->
                session.runAction {
                    val request = DistillStyleImport(session.operationId, preview, session.target?.id, session.target?.revision)
                    val id = session.files.apply(request)
                    session.close()
                    vm.openStyle(id)
                }
            },
        )
    }
    return picker
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StyleFileSheet(
    session: StyleFileSession,
    styles: List<DistillStyleSummary>,
    onSave: (DistillStyleExport) -> Unit,
    onShare: (DistillStyleExport) -> Unit,
    onImport: (DistillStyleFilePreview) -> Unit,
) {
    val toaster = LocalToaster.current
    val source = session.source
    val input = session.input
    val output = session.output
    val target = session.target
    val document = input?.document ?: output?.document
    val newStyle = stringResource(R.string.distill_candidate_save_as_new)
    val untitled = stringResource(R.string.distill_untitled)
    val unnamed = stringResource(R.string.prompt_page_unnamed)
    val defaultBadge = stringResource(R.string.distill_trial_sample_default_badge)
    val unassignedBadge = stringResource(R.string.distill_candidate_unassigned_badge)
    val emptyContentHint = stringResource(R.string.distill_file_no_content_hint)
    val blankSampleHint = stringResource(R.string.distill_exchange_sample_empty_error)
    val hasBlankSample = output?.document?.samples?.any { it.text.isBlank() } == true
    var pickerExpanded by remember { mutableStateOf(false) }
    if (session.showAiSplit && input != null && input.textOnly) {
        val splitSourceText = session.rawImportText
            ?: (session.originalInput ?: input).document.blocks.joinToString("\n\n") { it.content }
        TextSplitSheet(
            text = splitSourceText,
            onDone = { parts ->
                val nextBlocks = parts.map { part ->
                    DistillStyleFile.Block(
                        title = part.title.ifBlank { unassignedBadge },
                        content = part.text,
                        key = part.key,
                        enabled = true,
                        formatOverride = null,
                    )
                }
                session.input = input.copy(document = input.document.copy(blocks = nextBlocks))
                session.splitApplied = true
                session.operationId = Uuid.random().toString()
                session.error = null
                session.showAiSplit = false
            },
            onDismiss = { session.showAiSplit = false },
        )
        return
    }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = rememberGuardedSheetDismiss(sheetState, locked = session.busy, onDismiss = session::close),
        sheetState = sheetState,
    ) {
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(0.88f)
                    .navigationBarsPadding()
                    .imePadding()
                    .padding(horizontal = AppSpacing.md, vertical = AppSpacing.xs),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        stringResource(if (source == null) R.string.distill_file_import else R.string.distill_file_export),
                        style = MaterialTheme.typography.compactSheetTitle,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    IconButton(
                        onClick = { if (!session.busy) session.close() },
                        enabled = !session.busy,
                        modifier = Modifier.size(36.dp).testTag("distill_style_file_close"),
                    ) {
                        Icon(
                            imageVector = HugeIcons.Cancel01,
                            contentDescription = stringResource(R.string.distill_close),
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
                if (source != null) {
                    val all = "Markdown · " + stringResource(R.string.distill_file_all)
                    val complete = stringResource(R.string.distill_file_complete)
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        CliChoiceChip(
                            label = all,
                            selected = session.choice.isEmpty(),
                            onClick = { if (!session.busy) session.export(source) },
                        )
                        CliChoiceChip(
                            label = complete,
                            selected = session.choice == "complete",
                            onClick = { if (!session.busy) session.export(source, "complete") },
                        )
                        val contentBlocks = source.blocks.filter { it.hasContent }
                        if (contentBlocks.isNotEmpty()) {
                            val selectedBlock = contentBlocks.firstOrNull { it.id == session.choice }
                            CliChoiceChip(
                                label = if (selectedBlock != null) {
                                    "Markdown · ${selectedBlock.title.ifBlank { unnamed }}"
                                } else {
                                    stringResource(R.string.distill_adjust_scope_block)
                                },
                                selected = selectedBlock != null || pickerExpanded,
                                onClick = { if (!session.busy) pickerExpanded = !pickerExpanded },
                            )
                        }
                    }
                    if (pickerExpanded) {
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            source.blocks.filter { it.hasContent }.forEach { block ->
                                val badge = if (block.enabled) "" else " · " + stringResource(R.string.distill_editor_disabled_badge)
                                CliChoiceChip(
                                    label = "${block.title.ifBlank { unnamed }}$badge",
                                    selected = session.choice == block.id,
                                    onClick = {
                                        if (!session.busy) {
                                            pickerExpanded = false
                                            session.export(source, block.id)
                                        }
                                    },
                                )
                            }
                        }
                    }
                } else if (input != null) {
                    val label = target?.let { stringResource(R.string.distill_file_replace, it.name.ifBlank { untitled }) } ?: newStyle
                    Surface(
                        onClick = { if (!session.busy) pickerExpanded = !pickerExpanded },
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Icon(
                                imageVector = if (pickerExpanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                    if (pickerExpanded) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(MaterialTheme.shapes.small)
                                .padding(vertical = 2.dp),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable(enabled = !session.busy) {
                                        pickerExpanded = false
                                        session.target = null
                                        session.operationId = Uuid.random().toString()
                                        session.error = null
                                    }
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(newStyle, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                                if (target == null) {
                                    Icon(HugeIcons.Tick01, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(16.dp))
                                }
                            }
                            styles.forEachIndexed { index, style ->
                                HorizontalDivider(thickness = 0.65.dp, color = MaterialTheme.colorScheme.outlineVariant)
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable(enabled = !session.busy) {
                                            pickerExpanded = false
                                            session.target = style
                                            session.operationId = Uuid.random().toString()
                                            session.error = null
                                        }
                                        .padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = "${index + 1}. " + stringResource(R.string.distill_file_replace, style.name.ifBlank { untitled }),
                                        style = MaterialTheme.typography.bodyMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (target?.id == style.id) {
                                        Icon(HugeIcons.Tick01, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(16.dp))
                                    }
                                }
                            }
                        }
                    }
                }
                if (target != null || output != null) {
                    Text(
                        stringResource(if (output != null) R.string.distill_file_privacy else R.string.distill_file_backup),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (input != null && input.textOnly) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = { session.showAiSplit = true },
                            enabled = !session.busy,
                            modifier = Modifier.testTag("distill_style_import_ai_split"),
                        ) {
                            Icon(HugeIcons.Sparkles, null, modifier = Modifier.size(15.dp))
                            Text(
                                text = stringResource(R.string.distill_split_entry),
                                modifier = Modifier.padding(start = 4.dp),
                            )
                        }
                        if (session.splitApplied && session.originalInput != null) {
                            TextButton(
                                onClick = {
                                    session.input = session.originalInput
                                    session.splitApplied = false
                                    session.operationId = Uuid.random().toString()
                                },
                                enabled = !session.busy,
                            ) {
                                Text(stringResource(R.string.distill_split_reset_preview))
                            }
                        }
                    }
                    if (session.splitApplied) {
                        Text(
                            text = stringResource(R.string.distill_split_applied_notice),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
                if (output?.document != null && session.availableSamples.isNotEmpty()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().testTag("distill_style_export_include_samples_row"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = stringResource(R.string.distill_exchange_include_samples),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f).padding(end = 8.dp),
                        )
                        Switch(
                            checked = session.includeSamples,
                            onCheckedChange = session::setIncludeSamplesEnabled,
                            enabled = !session.busy,
                            size = SwitchSize.Small,
                            contentDescription = stringResource(R.string.distill_exchange_include_samples),
                            modifier = Modifier.testTag("distill_style_export_include_samples_switch"),
                        )
                    }
                    if (session.includeSamples) {
                        Text(
                            text = stringResource(R.string.distill_exchange_include_samples_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (session.busy) CircularProgressIndicator(Modifier.size(20.dp))
                session.error?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
                if (hasBlankSample) {
                    Text(
                        stringResource(R.string.distill_exchange_sample_empty_error),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                Column(
                    Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (output?.markdown != null) {
                        OutlinedTextField(
                            value = output.markdown,
                            onValueChange = { session.output = output.copy(markdown = it, index = "") },
                            enabled = !session.busy,
                            modifier = Modifier.fillMaxWidth(),
                            maxLines = 18,
                        )
                    }
                    if (document != null) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            val coverBytes = remember(document.cover) {
                                runCatching { document.coverBytes() }.getOrNull()
                            }
                            if (coverBytes != null) {
                                AsyncImage(
                                    model = coverBytes,
                                    contentDescription = null, modifier = Modifier.size(64.dp, 90.dp),
                                )
                            }
                            Column {
                                Text(document.name.ifBlank { untitled }, style = MaterialTheme.typography.titleMedium)
                                if (document.summary.isNotEmpty()) Text(document.summary)
                                if (document.tags.isNotEmpty()) Text(document.tags.joinToString(" · "))
                                document.sourceMeta.forEach { meta ->
                                    val line = listOf(meta.workTitle, meta.author).filter(String::isNotBlank).joinToString(" · ")
                                    if (line.isNotEmpty()) Text(line)
                                }
                            }
                        }
                        document.blocks.forEachIndexed { index, block ->
                            val badge = if (block.enabled) "" else " · " + stringResource(R.string.distill_editor_disabled_badge)
                            Text(block.title.ifBlank { unnamed } + badge, style = MaterialTheme.typography.titleSmall)
                            if (output == null) {
                                Text(block.content, style = MaterialTheme.typography.bodyMedium)
                            } else {
                                OutlinedTextField(
                                    value = block.content,
                                    onValueChange = { content ->
                                        val blocks = document.blocks.toMutableList()
                                        blocks[index] = block.copy(content = content)
                                        session.output = output.copy(document = document.copy(blocks = blocks))
                                    },
                                    enabled = !session.busy,
                                    modifier = Modifier.fillMaxWidth(),
                                    maxLines = 8,
                                )
                            }
                        }
                        if (output != null && session.includeSamples && session.availableSamples.isNotEmpty()) {
                            HorizontalDivider()
                            Text(
                                text = stringResource(R.string.distill_exchange_samples_count, document.samples.size),
                                style = MaterialTheme.typography.titleSmall,
                            )
                            session.availableSamples.forEachIndexed { index, raw ->
                                val checked = raw.id in session.selectedSampleIds
                                val edited = session.editedSamples[raw.id]
                                val sampleTitle = edited?.title ?: raw.title
                                val sampleText = edited?.text ?: raw.text
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Checkbox(
                                        checked = checked,
                                        onCheckedChange = { session.toggleSampleSelected(raw.id, it) },
                                        enabled = !session.busy,
                                    )
                                    val displayTitle = sampleTitle.ifBlank { untitled }
                                    val suffix = if (raw.isDefault) " · $defaultBadge" else ""
                                    Text(
                                        text = "${index + 1}. $displayTitle$suffix",
                                        style = MaterialTheme.typography.bodyMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                                if (checked) {
                                    OutlinedTextField(
                                        value = sampleTitle,
                                        onValueChange = { session.editExportSample(raw.id, it, sampleText) },
                                        label = { Text(stringResource(R.string.distill_trial_sample_title_label)) },
                                        enabled = !session.busy,
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                    OutlinedTextField(
                                        value = sampleText,
                                        onValueChange = { session.editExportSample(raw.id, sampleTitle, it) },
                                        label = { Text(stringResource(R.string.distill_trial_sample_text_label)) },
                                        enabled = !session.busy,
                                        modifier = Modifier.fillMaxWidth(),
                                        maxLines = 6,
                                    )
                                }
                            }
                        } else if (output == null && document.samples.isNotEmpty()) {
                            HorizontalDivider()
                            Text(
                                text = stringResource(R.string.distill_exchange_samples_count, document.samples.size),
                                style = MaterialTheme.typography.titleSmall,
                            )
                            if (target != null) {
                                Text(
                                    text = stringResource(R.string.distill_exchange_samples_append_note),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            document.samples.forEachIndexed { index, sample ->
                                val suffix = if (sample.isDefault) " · $defaultBadge" else ""
                                Text(
                                    text = "${index + 1}. ${sample.title.ifBlank { untitled }}$suffix",
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                                Text(
                                    text = sample.text,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = session::close, enabled = !session.busy) { Text(stringResource(R.string.cancel)) }
                    if (input != null) {
                        Button(onClick = { onImport(input) }, enabled = !session.busy) {
                            Text(stringResource(R.string.distill_file_import))
                        }
                    }
                    if (output != null) {
                        val enabled = !session.busy && output.markdown?.isBlank() != true && !hasBlankSample
                        fun explainBlocked() {
                            val msg = when {
                                hasBlankSample -> blankSampleHint
                                output.markdown?.isBlank() == true -> emptyContentHint
                                else -> null
                            }
                            if (msg != null) toaster.show(msg, type = ToastType.Warning)
                        }
                        TextButton(
                            onClick = { if (enabled) onShare(output) else if (!session.busy) explainBlocked() },
                            modifier = Modifier.alpha(if (enabled) 1f else 0.45f),
                        ) { Text(stringResource(R.string.share)) }
                        Button(
                            onClick = { if (enabled) onSave(output) else if (!session.busy) explainBlocked() },
                            modifier = Modifier.alpha(if (enabled) 1f else 0.45f),
                        ) { Text(stringResource(R.string.distill_save)) }
                    }
                }
            }
        }
    }
}
