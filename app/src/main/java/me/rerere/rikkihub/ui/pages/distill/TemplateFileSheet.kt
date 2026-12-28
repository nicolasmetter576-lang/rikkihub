package me.rerere.rikkihub.ui.pages.distill

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.ManagedActivityResultLauncher
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.distill.DistillMarkdownService
import me.rerere.rikkihub.data.distill.DistillStyleFiles
import me.rerere.rikkihub.data.distill.DistillTemplate
import me.rerere.rikkihub.data.distill.DistillTemplateExport
import me.rerere.rikkihub.data.distill.DistillTemplateFilePreview
import me.rerere.rikkihub.data.distill.DistillTemplateFiles
import me.rerere.rikkihub.data.distill.DistillTemplateImport
import me.rerere.rikkihub.data.distill.DistillTier
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.compactSheetTitle
import org.koin.compose.koinInject
import java.nio.charset.CharacterCodingException
import kotlin.uuid.Uuid

internal class TemplateFileSession(
    val files: DistillTemplateFiles,
    private val scope: CoroutineScope,
) {
    var visible by mutableStateOf(false)
    var busy by mutableStateOf(false)
    var exporting by mutableStateOf(false)
    var error by mutableStateOf<Int?>(null)
    var input by mutableStateOf<DistillTemplateFilePreview?>(null)
    var output by mutableStateOf<DistillTemplateExport?>(null)
    var operationId = Uuid.random().toString()
    var pendingSave: DistillTemplateExport? = null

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
                    is DistillTemplateFiles.WrongFileType -> R.string.distill_exchange_err_style_in_template
                    is DistillTemplateFiles.NewerVersion -> R.string.distill_exchange_template_newer
                    is DistillTemplateFiles.NotFound -> R.string.distill_exchange_template_not_found
                    is IllegalArgumentException, is CharacterCodingException -> R.string.distill_exchange_template_invalid
                    else -> R.string.distill_file_failure
                }
            } finally {
                busy = false
            }
        }
    }

    fun export(templateId: String) = runAction {
        exporting = true
        input = null
        pendingSave = null
        output = null
        output = files.export(templateId)
    }

    fun beginImport(load: suspend () -> DistillTemplateFilePreview) = runAction {
        exporting = false
        output = null
        input = null
        pendingSave = null
        operationId = Uuid.random().toString()
        input = load()
    }

    fun close() {
        visible = false
        exporting = false
        error = null
        input = null
        output = null
        pendingSave = null
        operationId = Uuid.random().toString()
    }
}

@Composable
internal fun rememberTemplateFilePicker(
    vm: DistillVM,
    onImported: (DistillTemplate) -> Unit = {},
): ManagedActivityResultLauncher<Array<String>, Uri?> {
    val context = LocalContext.current
    val session = vm.templateFileSession
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) session.beginImport {
            withContext(Dispatchers.IO) {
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
                DistillTemplateFiles.preview(bytes.decodeToString(throwOnInvalidSequence = true))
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
    val createJson = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
        onCreated,
    )
    if (session.visible) {
        val shareStore: DistillMarkdownService = koinInject()
        TemplateFileSheet(
            session = session,
            onSave = { export ->
                session.pendingSave = export
                runCatching { createJson.launch(export.fileName) }.onFailure {
                    session.pendingSave = null
                    session.error = R.string.distill_file_failure
                }
            },
            onShare = { export ->
                session.runAction {
                    val file = shareStore.writeShareFile(export.fileName) { it.write(export.contents().encodeToByteArray()) }
                    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = "application/json"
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
                    val saved = session.files.apply(DistillTemplateImport(session.operationId, preview.document))
                    session.close()
                    vm.showMessage(context.getString(R.string.distill_exchange_template_imported_toast, saved.name))
                    onImported(saved)
                }
            },
        )
    }
    return picker
}

@Composable
private fun TemplateFileSheet(
    session: TemplateFileSession,
    onSave: (DistillTemplateExport) -> Unit,
    onShare: (DistillTemplateExport) -> Unit,
    onImport: (DistillTemplateFilePreview) -> Unit,
) {
    val input = session.input
    val output = session.output
    val document = input?.document ?: output?.document
    val unnamed = stringResource(R.string.prompt_page_unnamed)
    val disabledBadge = stringResource(R.string.distill_editor_disabled_badge)
    val formatOverrideBadge = stringResource(R.string.distill_format_override_badge)
    val nameEmpty = output != null && output.document.name.isBlank()
    var missingHint by remember(output?.document?.name) { mutableStateOf<String?>(null) }
    val nameEmptyMessage = stringResource(R.string.distill_exchange_template_name_empty)

    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = rememberGuardedSheetDismiss(sheetState, locked = session.busy, onDismiss = session::close),
        sheetState = sheetState,
    ) {
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .imePadding()
                    .padding(horizontal = AppSpacing.sm, vertical = AppSpacing.xs),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = stringResource(
                        if (session.exporting) R.string.distill_exchange_template_export
                        else R.string.distill_exchange_template_import,
                    ),
                    style = MaterialTheme.typography.compactSheetTitle,
                )
                if (output != null || input != null) {
                    Text(
                        text = stringResource(
                            if (output != null) R.string.distill_exchange_template_privacy
                            else R.string.distill_exchange_template_import_note,
                        ),
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (session.busy) CircularProgressIndicator(Modifier.size(20.dp))
                session.error?.let {
                    Text(
                        text = stringResource(it),
                        fontSize = 13.sp,
                        lineHeight = 18.sp,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                if (nameEmpty) {
                    Text(
                        text = nameEmptyMessage,
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                if (document != null) {
                    Column(
                        modifier = Modifier
                            .weight(1f, fill = false)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        if (output != null) {
                            OutlinedTextField(
                                value = document.name,
                                onValueChange = { nextName ->
                                    missingHint = null
                                    session.output = output.copy(document = document.copy(name = nextName))
                                },
                                label = { Text(stringResource(R.string.distill_meta_name)) },
                                enabled = !session.busy,
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        } else {
                            Text(
                                text = document.name,
                                fontSize = 16.sp,
                                lineHeight = 22.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                        Text(
                            text = stringResource(
                                R.string.distill_exchange_template_tier_label,
                                stringResource(document.tier.labelRes),
                            ),
                            fontSize = 12.sp,
                            lineHeight = 17.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (document.tier == DistillTier.PROFESSIONAL) {
                            Text(
                                text = stringResource(R.string.distill_exchange_template_pro_note),
                                fontSize = 12.sp,
                                lineHeight = 17.sp,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        Text(
                            text = stringResource(
                                R.string.distill_exchange_template_format_summary,
                                distillFormatCompactSummary(document.outputFormat),
                            ),
                            fontSize = 12.sp,
                            lineHeight = 17.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = stringResource(R.string.distill_template_general_prompt),
                            fontSize = 14.5.sp,
                            lineHeight = 19.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        if (output != null) {
                            OutlinedTextField(
                                value = document.generalPrompt,
                                onValueChange = { nextPrompt ->
                                    session.output = output.copy(document = document.copy(generalPrompt = nextPrompt))
                                },
                                enabled = !session.busy,
                                modifier = Modifier.fillMaxWidth(),
                                maxLines = 8,
                            )
                        } else if (document.generalPrompt.isNotEmpty()) {
                            SelectionContainer {
                                Text(
                                    text = document.generalPrompt,
                                    fontSize = 14.5.sp,
                                    lineHeight = 23.sp,
                                )
                            }
                        }
                        DistillSettingsDivider()
                        Text(
                            text = stringResource(R.string.distill_template_blocks_title, document.blocks.size),
                            fontSize = 14.5.sp,
                            lineHeight = 19.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        document.blocks.forEachIndexed { index, block ->
                            if (index > 0) DistillSettingsDivider()
                            val detailOverrideLabel = block.tierOverride?.let { overrideTier ->
                                stringResource(
                                    R.string.distill_settings_template_block_detail_override,
                                    stringResource(overrideTier.labelRes),
                                )
                            }
                            val savedVariantsLabel = if (block.tierPrompts.size > 1) {
                                stringResource(
                                    R.string.distill_settings_template_saved_variants,
                                    block.tierPrompts.size,
                                )
                            } else {
                                null
                            }
                            val badges = listOfNotNull(
                                disabledBadge.takeUnless { block.enabled },
                                detailOverrideLabel,
                                savedVariantsLabel,
                                formatOverrideBadge.takeIf { block.formatOverride != null && !block.formatOverride.isEmpty },
                            )
                            val header = buildString {
                                append("${index + 1}. ${block.title.ifBlank { unnamed }}")
                                if (badges.isNotEmpty()) {
                                    append(" · ")
                                    append(badges.joinToString(" · "))
                                }
                            }
                            Text(
                                text = header,
                                fontSize = 15.sp,
                                lineHeight = 21.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                            if (output != null) {
                                OutlinedTextField(
                                    value = block.prompt,
                                    onValueChange = { nextPrompt ->
                                        val activeTier = block.tierOverride ?: document.tier
                                        val nextTierPrompts = if (block.tierPrompts.isNotEmpty()) {
                                            block.tierPrompts + (activeTier to nextPrompt)
                                        } else {
                                            block.tierPrompts
                                        }
                                        val nextBlocks = document.blocks.toMutableList()
                                        nextBlocks[index] = block.copy(
                                            prompt = nextPrompt,
                                            tierPrompts = nextTierPrompts,
                                        )
                                        session.output = output.copy(document = document.copy(blocks = nextBlocks))
                                    },
                                    enabled = !session.busy,
                                    modifier = Modifier.fillMaxWidth(),
                                    maxLines = 8,
                                )
                            } else {
                                SelectionContainer {
                                    Text(
                                        text = block.prompt,
                                        fontSize = 14.5.sp,
                                        lineHeight = 23.sp,
                                    )
                                }
                            }
                        }
                    }
                }
                missingHint?.let { hint ->
                    Text(
                        text = hint,
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                DistillSettingsDivider()
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = session::close, enabled = !session.busy) {
                        Text(stringResource(R.string.cancel))
                    }
                    if (input != null) {
                        DistillSettingsPrimaryButton(
                            text = stringResource(R.string.distill_exchange_template_import),
                            onClick = { onImport(input) },
                            busy = session.busy,
                            modifier = Modifier.padding(start = 8.dp),
                        )
                    }
                    if (output != null) {
                        TextButton(
                            onClick = {
                                if (nameEmpty) {
                                    missingHint = nameEmptyMessage
                                } else {
                                    missingHint = null
                                    onShare(output)
                                }
                            },
                            enabled = !session.busy,
                        ) {
                            Text(
                                text = stringResource(R.string.share),
                                color = if (nameEmpty) {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                } else {
                                    MaterialTheme.colorScheme.primary
                                },
                            )
                        }
                        DistillSettingsPrimaryButton(
                            text = stringResource(R.string.distill_save),
                            onClick = {
                                if (nameEmpty) {
                                    missingHint = nameEmptyMessage
                                } else {
                                    missingHint = null
                                    onSave(output)
                                }
                            },
                            ready = !nameEmpty,
                            busy = session.busy,
                            modifier = Modifier.padding(start = 8.dp),
                        )
                    }
                }
            }
        }
    }
}
