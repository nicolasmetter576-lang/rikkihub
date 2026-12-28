package me.rerere.rikkihub.ui.pages.distill

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.ManagedActivityResultLauncher
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Alert02
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.FileImport
import me.rerere.hugeicons.stroke.Lock
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.distill.DistillFurnaceFailure
import me.rerere.rikkihub.data.distill.DistillFurnaceItemKind
import me.rerere.rikkihub.data.distill.DistillFurnaceMethod
import me.rerere.rikkihub.data.distill.DistillFurnaceNoticeKind
import me.rerere.rikkihub.data.distill.DistillFurnaceService
import me.rerere.rikkihub.data.distill.DistillFurnaceWeightMode
import me.rerere.rikkihub.data.distill.DistillMarkdownService
import me.rerere.rikkihub.data.distill.DistillRecipeExport
import me.rerere.rikkihub.data.distill.DistillRecipeFile
import me.rerere.rikkihub.data.distill.DistillRecipeFiles
import me.rerere.rikkihub.data.distill.DistillStyleFiles
import me.rerere.rikkihub.data.distill.DistillTemplateFiles
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.compactSheetTitle
import org.koin.compose.koinInject
import java.io.ByteArrayOutputStream
import java.nio.charset.CharacterCodingException
import kotlin.uuid.Uuid

internal data class PendingRecipeSave(
    val bytes: ByteArray,
    val onSaved: () -> Unit,
    val onError: (Int) -> Unit,
    val onCancelled: () -> Unit,
)

/**
 * Page-scoped SAF host for recipe file export/import so ActivityResult launchers and IO writes
 * never live inside a dismissible modal sheet (prevents 0-byte export files).
 */
internal class RecipeFileHostState(
    private val context: Context,
    private val appScope: CoroutineScope,
    private val shareStore: DistillMarkdownService,
    private val openLauncher: ManagedActivityResultLauncher<Array<String>, Uri?>,
    private val createLauncher: ManagedActivityResultLauncher<String, Uri?>,
    private val setPendingOpen: (((Uri?) -> Unit)?) -> Unit,
    private val setPendingSave: (PendingRecipeSave?) -> Unit,
) {
    fun launchOpen(onResult: (Uri?) -> Unit, onLaunchFailed: () -> Unit) {
        setPendingOpen(onResult)
        runCatching {
            openLauncher.launch(arrayOf("application/json", "text/*", "*/*"))
        }.onFailure {
            setPendingOpen(null)
            onLaunchFailed()
        }
    }

    fun launchSave(
        fileName: String,
        bytes: ByteArray,
        onSaved: () -> Unit,
        onError: (Int) -> Unit,
        onCancelled: () -> Unit,
    ) {
        setPendingSave(
            PendingRecipeSave(
                bytes = bytes,
                onSaved = onSaved,
                onError = onError,
                onCancelled = onCancelled,
            ),
        )
        runCatching {
            createLauncher.launch(fileName)
        }.onFailure {
            setPendingSave(null)
            onError(R.string.distill_recipe_file_err_save_failed)
        }
    }

    fun share(
        fileName: String,
        bytes: ByteArray,
        onDone: () -> Unit,
        onError: (Int) -> Unit,
    ) {
        appScope.launch(Dispatchers.IO) {
            val result = runCatching {
                val file = shareStore.writeShareFile(fileName) { it.write(bytes) }
                val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "application/json"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    putExtra(Intent.EXTRA_SUBJECT, fileName)
                    clipData = ClipData.newRawUri(fileName, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                Intent.createChooser(intent, fileName)
            }
            withContext(Dispatchers.Main) {
                result.onSuccess { chooser ->
                    runCatching { context.startActivity(chooser) }
                        .onSuccess { onDone() }
                        .onFailure { onError(R.string.distill_recipe_file_err_save_failed) }
                }.onFailure {
                    onError(R.string.distill_recipe_file_err_save_failed)
                }
            }
        }
    }
}

internal val LocalRecipeFileHost = staticCompositionLocalOf<RecipeFileHostState?> { null }

/**
 * Register recipe-file SAF launchers at page level (e.g. `DistillPage`) and provide via
 * `LocalRecipeFileHost` so saving/picking survives modal sheet lifecycle.
 */
@Composable
internal fun rememberRecipeFileHost(
    onMessage: (text: String, isError: Boolean) -> Unit = { _, _ -> },
): RecipeFileHostState {
    val context = LocalContext.current
    val appScope: AppScope = koinInject()
    val shareStore: DistillMarkdownService = koinInject()

    val pendingOpenRef = remember { arrayOfNulls<((Uri?) -> Unit)?>(1) }
    val pendingSaveRef = remember { arrayOfNulls<PendingRecipeSave?>(1) }

    val openLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val callback = pendingOpenRef[0]
        pendingOpenRef[0] = null
        callback?.invoke(uri)
    }

    val createLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        val pending = pendingSaveRef[0]
        pendingSaveRef[0] = null
        if (pending == null) return@rememberLauncherForActivityResult
        if (uri == null) {
            pending.onCancelled()
            return@rememberLauncherForActivityResult
        }
        appScope.launch(Dispatchers.IO) {
            val writeResult = runCatching {
                val resolver = context.contentResolver
                val bytes = pending.bytes
                check(bytes.isNotEmpty())
                checkNotNull(resolver.openOutputStream(uri, "wt")).use { out ->
                    out.write(bytes)
                    out.flush()
                }
                resolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                    check(afd.length < 0 || afd.length == bytes.size.toLong())
                }
            }
            withContext(Dispatchers.Main) {
                if (writeResult.isSuccess) {
                    onMessage(context.getString(R.string.distill_recipe_file_saved), false)
                    pending.onSaved()
                } else {
                    pending.onError(R.string.distill_recipe_file_err_save_failed)
                }
            }
        }
    }

    return remember(context, appScope, shareStore, openLauncher, createLauncher) {
        RecipeFileHostState(
            context = context,
            appScope = appScope,
            shareStore = shareStore,
            openLauncher = openLauncher,
            createLauncher = createLauncher,
            setPendingOpen = { cb -> pendingOpenRef[0] = cb },
            setPendingSave = { save -> pendingSaveRef[0] = save },
        )
    }
}

private fun recipeItemKindLabelRes(kind: DistillFurnaceItemKind): Int = when (kind) {
    DistillFurnaceItemKind.STYLE -> R.string.distill_recipe_file_kind_style
    DistillFurnaceItemKind.BLOCK -> R.string.distill_recipe_file_kind_block
    DistillFurnaceItemKind.EXCERPT -> R.string.distill_recipe_file_kind_excerpt
    DistillFurnaceItemKind.TEXT -> R.string.distill_recipe_file_kind_text
}

private fun recipeNoticeLabelRes(kind: DistillFurnaceNoticeKind): Int? = when (kind) {
    DistillFurnaceNoticeKind.UPDATED -> R.string.distill_recipe_file_notice_updated
    DistillFurnaceNoticeKind.SOURCE_DELETED -> R.string.distill_recipe_file_notice_source_deleted
    DistillFurnaceNoticeKind.NOT_FINALIZED -> R.string.distill_recipe_file_notice_not_finalized
    DistillFurnaceNoticeKind.BLOCK_MISSING -> R.string.distill_recipe_file_notice_block_missing
    DistillFurnaceNoticeKind.LOCK_LOST -> R.string.distill_recipe_file_notice_lock_lost
    DistillFurnaceNoticeKind.LOCKS_INACTIVE -> null
}

private fun recipeErrorLabelRes(error: Throwable, importing: Boolean): Int = when (error) {
    is DistillRecipeFiles.WrongFileType -> when (error.detectedFormat) {
        DistillStyleFiles.FORMAT -> R.string.distill_recipe_file_err_is_style
        DistillTemplateFiles.FORMAT -> R.string.distill_recipe_file_err_is_template
        else -> R.string.distill_recipe_file_err_invalid
    }
    is DistillRecipeFiles.NewerVersion -> R.string.distill_recipe_file_err_newer
    is DistillFurnaceFailure -> when (error.code) {
        "recipe_not_found" -> R.string.distill_recipe_file_err_not_found
        else -> if (importing) R.string.distill_recipe_file_err_import_failed
        else R.string.distill_recipe_file_err_save_failed
    }
    is IllegalArgumentException, is CharacterCodingException -> R.string.distill_recipe_file_err_invalid
    else -> if (importing) R.string.distill_recipe_file_err_import_failed
    else R.string.distill_recipe_file_err_save_failed
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RecipeFileSheet(
    recipeId: String?,
    onImported: (String) -> Unit,
    onDismiss: () -> Unit,
    host: RecipeFileHostState? = LocalRecipeFileHost.current,
) {
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    val furnace: DistillFurnaceService = koinInject()
    val recipeFiles = remember(furnace) { DistillRecipeFiles(furnace) }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    // Registered outside ModalBottomSheet as fallback if caller hasn't provided LocalRecipeFileHost.
    val effectiveHost = host ?: rememberRecipeFileHost(
        onMessage = { text, isError ->
            toaster.show(
                message = text,
                type = if (isError) ToastType.Error else ToastType.Info,
            )
        },
    )

    val importing = recipeId == null
    var busy by remember { mutableStateOf(false) }
    var errorRes by remember { mutableStateOf<Int?>(null) }
    var exportData by remember(recipeId) { mutableStateOf<DistillRecipeExport?>(null) }
    var importDoc by remember(recipeId) { mutableStateOf<DistillRecipeFile?>(null) }
    var operationId by remember(recipeId) { mutableStateOf(Uuid.random().toString()) }
    var autoLaunchedPicker by remember(recipeId) { mutableStateOf(false) }
    val expandedItems = remember(recipeId) { mutableStateMapOf<Int, Boolean>() }
    val locksClearedParts = remember(recipeId) { mutableStateMapOf<String, Boolean>() }

    val document = if (importing) importDoc else exportData?.document

    fun pickImportFile(dismissOnInitialCancel: Boolean) {
        if (busy) return
        effectiveHost.launchOpen(
            onResult = { uri ->
                if (uri == null) {
                    if (dismissOnInitialCancel && importDoc == null && errorRes == null) {
                        onDismiss()
                    }
                    return@launchOpen
                }
                busy = true
                errorRes = null
                importDoc = null
                expandedItems.clear()
                operationId = Uuid.random().toString()
                scope.launch {
                    try {
                        val preview = withContext(Dispatchers.IO) {
                            val bytes = checkNotNull(context.contentResolver.openInputStream(uri)).use { stream ->
                                val max = DistillRecipeFiles.MAX_FILE_BYTES
                                val buffer = ByteArrayOutputStream()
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
                            DistillRecipeFiles.preview(bytes.decodeToString(throwOnInvalidSequence = true))
                        }
                        importDoc = preview
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (err: Exception) {
                        errorRes = recipeErrorLabelRes(err, importing = true)
                    } finally {
                        busy = false
                    }
                }
            },
            onLaunchFailed = {
                errorRes = R.string.distill_recipe_file_err_import_failed
            },
        )
    }

    LaunchedEffect(recipeId) {
        if (recipeId != null) {
            busy = true
            errorRes = null
            exportData = null
            expandedItems.clear()
            locksClearedParts.clear()
            try {
                exportData = recipeFiles.export(recipeId)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (err: Exception) {
                errorRes = recipeErrorLabelRes(err, importing = false)
            } finally {
                busy = false
            }
        } else if (!autoLaunchedPicker) {
            autoLaunchedPicker = true
            pickImportFile(dismissOnInitialCancel = true)
        }
    }

    val targetTitleById = remember(document) {
        document?.targets?.associate { it.id to it.title }.orEmpty()
    }
    val noticeResList = remember(exportData?.notices) {
        exportData?.notices?.mapNotNull { recipeNoticeLabelRes(it.kind) }?.distinct().orEmpty()
    }

    fun updateExportDoc(transform: (DistillRecipeFile) -> DistillRecipeFile) {
        exportData = exportData?.let { current -> current.copy(document = transform(current.document)) }
    }

    val shouldShowSheet = !importing || importDoc != null || errorRes != null || busy
    if (!shouldShowSheet) return

    ModalBottomSheet(
        onDismissRequest = rememberGuardedSheetDismiss(sheetState, locked = busy, onDismiss = onDismiss),
        sheetState = sheetState,
    ) {
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(0.88f)
                    .navigationBarsPadding()
                    .imePadding()
                    .testTag("distill_recipe_file_sheet"),
            ) {
                // Header
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = AppSpacing.sm, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = stringResource(
                            if (importing) R.string.distill_recipe_file_import_title
                            else R.string.distill_recipe_file_export_title,
                        ),
                        style = MaterialTheme.typography.compactSheetTitle,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(
                        onClick = { if (!busy) onDismiss() },
                        enabled = !busy,
                        modifier = Modifier.size(36.dp),
                    ) {
                        Icon(HugeIcons.Cancel01, stringResource(R.string.cancel), modifier = Modifier.size(18.dp))
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = AppSpacing.sm, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (importing) {
                        OutlinedButton(
                            onClick = { pickImportFile(dismissOnInitialCancel = false) },
                            enabled = !busy,
                        ) {
                            Icon(HugeIcons.FileImport, null, modifier = Modifier.size(16.dp))
                            Text(
                                text = stringResource(
                                    if (importDoc != null) R.string.distill_recipe_file_repick
                                    else R.string.distill_recipe_file_pick,
                                ),
                                modifier = Modifier.padding(start = 6.dp),
                            )
                        }
                    }

                    if (busy) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                    }

                    errorRes?.let { resId ->
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    HugeIcons.Alert02,
                                    null,
                                    modifier = Modifier.size(15.dp),
                                    tint = MaterialTheme.colorScheme.error,
                                )
                                Text(
                                    text = stringResource(resId),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                    }

                    if (document != null) {
                        // Summary & privacy notice
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(
                                    text = stringResource(
                                        if (importing) R.string.distill_recipe_file_import_material_count
                                        else R.string.distill_recipe_file_material_count,
                                        document.items.size,
                                    ),
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.Medium,
                                )
                                Text(
                                    text = stringResource(
                                        if (importing) R.string.distill_recipe_file_import_note
                                        else R.string.distill_recipe_file_privacy,
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                noticeResList.forEach { noticeRes ->
                                    Text(
                                        text = stringResource(noticeRes),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.tertiary,
                                    )
                                }
                            }
                        }

                        // Name & mode badges
                        if (importing) {
                            Text(
                                text = document.name.ifBlank { stringResource(R.string.distill_recipe_file_untitled) },
                                style = MaterialTheme.typography.titleMedium,
                            )
                        } else {
                            OutlinedTextField(
                                value = document.name,
                                onValueChange = { next -> updateExportDoc { it.copy(name = next) } },
                                label = { Text(stringResource(R.string.distill_recipe_file_name_label)) },
                                enabled = !busy,
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }

                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            RecipeBadge(
                                text = stringResource(
                                    if (document.method == DistillFurnaceMethod.SEPARATE) {
                                        R.string.distill_recipe_file_method_separate
                                    } else {
                                        R.string.distill_recipe_file_method_together
                                    },
                                ),
                            )
                            RecipeBadge(
                                text = stringResource(
                                    if (document.weightMode == DistillFurnaceWeightMode.OVERALL) {
                                        R.string.distill_recipe_file_weight_overall
                                    } else {
                                        R.string.distill_recipe_file_weight_per_block
                                    },
                                ),
                            )
                            RecipeBadge(
                                text = stringResource(R.string.distill_recipe_file_targets_label, document.targets.size),
                            )
                        }

                        // Overall requirement
                        if (importing) {
                            if (document.requirement.isNotBlank()) {
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = stringResource(R.string.distill_recipe_file_requirement_label),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Text(
                                        text = document.requirement,
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                            }
                        } else {
                            OutlinedTextField(
                                value = document.requirement,
                                onValueChange = { next -> updateExportDoc { it.copy(requirement = next) } },
                                label = { Text(stringResource(R.string.distill_recipe_file_requirement_label)) },
                                enabled = !busy,
                                minLines = 2,
                                maxLines = 4,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }

                        // Expandable materials list
                        Text(
                            text = stringResource(R.string.distill_recipe_file_materials_label),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )

                        document.items.forEachIndexed { itemIdx, item ->
                            val isExpanded = expandedItems[itemIdx] == true
                            val itemTitle = item.title.ifBlank {
                                stringResource(R.string.distill_recipe_file_item_untitled, itemIdx + 1)
                            }
                            Surface(
                                shape = MaterialTheme.shapes.small,
                                border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(modifier = Modifier.fillMaxWidth()) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable { expandedItems[itemIdx] = !isExpanded }
                                            .padding(horizontal = 10.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Column(
                                            modifier = Modifier.weight(1f),
                                            verticalArrangement = Arrangement.spacedBy(2.dp),
                                        ) {
                                            Text(
                                                text = itemTitle,
                                                style = MaterialTheme.typography.bodyMedium,
                                                fontWeight = FontWeight.Medium,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            val weightMeta = if (document.weightMode == DistillFurnaceWeightMode.PER_BLOCK) {
                                                val unassignedLabel = stringResource(R.string.distill_split_unassigned)
                                                val pairs = item.parts.map { it.target }.distinct().map { targetId ->
                                                    val label = targetId?.let { targetTitleById[it] } ?: unassignedLabel
                                                    val w = item.blockWeights[targetId.orEmpty()] ?: 1
                                                    "$label $w"
                                                }.ifEmpty {
                                                    item.blockWeights.entries.map { (k, v) ->
                                                        val label = if (k.isEmpty()) unassignedLabel else targetTitleById[k] ?: unassignedLabel
                                                        "$label $v"
                                                    }
                                                }
                                                stringResource(
                                                    R.string.distill_furnace_recipe_block_weights,
                                                    pairs.joinToString(" · "),
                                                )
                                            } else {
                                                stringResource(R.string.distill_recipe_file_item_weight, item.overallWeight)
                                            }
                                            Text(
                                                text = listOf(
                                                    stringResource(recipeItemKindLabelRes(item.kind)),
                                                    stringResource(R.string.distill_recipe_file_item_parts_count, item.parts.size),
                                                    weightMeta,
                                                ).joinToString(" · "),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                        Icon(
                                            if (isExpanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp),
                                        )
                                    }

                                    if (isExpanded) {
                                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                                        Column(
                                            modifier = Modifier.padding(10.dp),
                                            verticalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            if (!importing) {
                                                OutlinedTextField(
                                                    value = item.title,
                                                    onValueChange = { nextTitle ->
                                                        updateExportDoc { doc ->
                                                            doc.copy(
                                                                items = doc.items.mapIndexed { idx, it ->
                                                                    if (idx == itemIdx) it.copy(title = nextTitle) else it
                                                                },
                                                            )
                                                        }
                                                    },
                                                    label = { Text(stringResource(R.string.distill_recipe_file_item_title_label)) },
                                                    enabled = !busy,
                                                    singleLine = true,
                                                    modifier = Modifier.fillMaxWidth(),
                                                )
                                                OutlinedTextField(
                                                    value = item.requirement,
                                                    onValueChange = { nextReq ->
                                                        updateExportDoc { doc ->
                                                            doc.copy(
                                                                items = doc.items.mapIndexed { idx, it ->
                                                                    if (idx == itemIdx) it.copy(requirement = nextReq) else it
                                                                },
                                                            )
                                                        }
                                                    },
                                                    label = { Text(stringResource(R.string.distill_recipe_file_item_requirement)) },
                                                    enabled = !busy,
                                                    singleLine = true,
                                                    modifier = Modifier.fillMaxWidth(),
                                                )
                                            } else if (item.requirement.isNotBlank()) {
                                                Text(
                                                    text = stringResource(R.string.distill_recipe_file_item_requirement) + "：" + item.requirement,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                            }

                                            item.parts.forEachIndexed { partIdx, part ->
                                                val partKey = "$itemIdx:$partIdx"
                                                val targetTitle = part.target?.let { targetTitleById[it] }
                                                    ?: part.title.ifBlank { stringResource(R.string.distill_split_unassigned) }
                                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                                    Row(
                                                        verticalAlignment = Alignment.CenterVertically,
                                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                                    ) {
                                                        Text(
                                                            text = targetTitle,
                                                            style = MaterialTheme.typography.labelMedium,
                                                            fontWeight = FontWeight.Medium,
                                                        )
                                                        if (document.weightMode == DistillFurnaceWeightMode.PER_BLOCK) {
                                                            val partWeight = item.blockWeights[part.target.orEmpty()] ?: 1
                                                            RecipeBadge(
                                                                text = stringResource(R.string.distill_furnace_recipe_part_weight, partWeight),
                                                            )
                                                        }
                                                        if (part.lockWhole) {
                                                            RecipeBadge(
                                                                text = stringResource(R.string.distill_recipe_file_part_locked),
                                                                leadingLock = true,
                                                            )
                                                        } else if (part.locks.isNotEmpty()) {
                                                            RecipeBadge(
                                                                text = stringResource(
                                                                    R.string.distill_recipe_file_part_local_locks,
                                                                    part.locks.size,
                                                                ),
                                                                leadingLock = true,
                                                            )
                                                        }
                                                    }
                                                    if (locksClearedParts[partKey] == true) {
                                                        Text(
                                                            text = stringResource(R.string.distill_recipe_file_locks_cleared_note),
                                                            style = MaterialTheme.typography.labelSmall,
                                                            color = MaterialTheme.colorScheme.tertiary,
                                                        )
                                                    }
                                                    if (importing) {
                                                        Surface(
                                                            shape = MaterialTheme.shapes.extraSmall,
                                                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                                                            modifier = Modifier.fillMaxWidth(),
                                                        ) {
                                                            Text(
                                                                text = part.text,
                                                                style = MaterialTheme.typography.bodySmall,
                                                                modifier = Modifier.padding(8.dp),
                                                            )
                                                        }
                                                    } else {
                                                        OutlinedTextField(
                                                            value = part.text,
                                                            onValueChange = { nextText ->
                                                                if (part.locks.isNotEmpty()) {
                                                                    locksClearedParts[partKey] = true
                                                                }
                                                                updateExportDoc { doc ->
                                                                    doc.copy(
                                                                        items = doc.items.mapIndexed { idx, it ->
                                                                            if (idx != itemIdx) it
                                                                            else it.copy(
                                                                                parts = it.parts.mapIndexed { pIdx, pt ->
                                                                                    if (pIdx != partIdx) pt
                                                                                    else pt.copy(text = nextText, locks = emptyList())
                                                                                },
                                                                            )
                                                                        },
                                                                    )
                                                                }
                                                            },
                                                            enabled = !busy,
                                                            minLines = 2,
                                                            maxLines = 8,
                                                            modifier = Modifier.fillMaxWidth(),
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        // Output locks
                        if (document.outputLocks.isNotEmpty()) {
                            Text(
                                text = stringResource(R.string.distill_recipe_file_output_locks_label, document.outputLocks.size),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            document.outputLocks.forEachIndexed { lockIdx, lock ->
                                Surface(
                                    shape = MaterialTheme.shapes.small,
                                    border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(
                                        modifier = Modifier.padding(10.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        Text(
                                            text = targetTitleById[lock.target] ?: lock.target,
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = FontWeight.Medium,
                                        )
                                        if (importing) {
                                            Text(text = lock.text, style = MaterialTheme.typography.bodySmall)
                                        } else {
                                            OutlinedTextField(
                                                value = lock.text,
                                                onValueChange = { nextText ->
                                                    updateExportDoc { doc ->
                                                        doc.copy(
                                                            outputLocks = doc.outputLocks.mapIndexed { idx, ol ->
                                                                if (idx == lockIdx) ol.copy(text = nextText) else ol
                                                            },
                                                        )
                                                    }
                                                },
                                                enabled = !busy,
                                                minLines = 2,
                                                maxLines = 6,
                                                modifier = Modifier.fillMaxWidth(),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = AppSpacing.sm, vertical = 8.dp),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = onDismiss, enabled = !busy) {
                        Text(stringResource(R.string.cancel))
                    }
                    if (importing) {
                        val doc = importDoc
                        Button(
                            enabled = !busy && doc != null,
                            onClick = {
                                if (doc == null || busy) return@Button
                                busy = true
                                errorRes = null
                                scope.launch {
                                    try {
                                        val created = recipeFiles.importFile(operationId, doc)
                                        onImported(created.id)
                                    } catch (cancel: CancellationException) {
                                        throw cancel
                                    } catch (err: Exception) {
                                        errorRes = recipeErrorLabelRes(err, importing = true)
                                    } finally {
                                        busy = false
                                    }
                                }
                            },
                        ) {
                            Text(stringResource(R.string.distill_recipe_file_import_action))
                        }
                    } else {
                        val currentExport = exportData
                        TextButton(
                            enabled = !busy && currentExport != null,
                            onClick = {
                                if (currentExport == null || busy) return@TextButton
                                val encoded = runCatching {
                                    DistillRecipeFiles.encode(currentExport.document).encodeToByteArray()
                                }.getOrNull()
                                if (encoded == null) {
                                    errorRes = R.string.distill_recipe_file_err_save_failed
                                    return@TextButton
                                }
                                busy = true
                                errorRes = null
                                effectiveHost.share(
                                    fileName = currentExport.fileName,
                                    bytes = encoded,
                                    onDone = { busy = false },
                                    onError = { err ->
                                        busy = false
                                        errorRes = err
                                    },
                                )
                            },
                        ) {
                            Text(stringResource(R.string.share))
                        }
                        Button(
                            enabled = !busy && currentExport != null,
                            onClick = {
                                if (currentExport == null || busy) return@Button
                                val encoded = runCatching {
                                    DistillRecipeFiles.encode(currentExport.document).encodeToByteArray()
                                }.getOrNull()
                                if (encoded == null) {
                                    errorRes = R.string.distill_recipe_file_err_save_failed
                                    return@Button
                                }
                                busy = true
                                errorRes = null
                                effectiveHost.launchSave(
                                    fileName = currentExport.fileName,
                                    bytes = encoded,
                                    onSaved = {
                                        busy = false
                                        onDismiss()
                                    },
                                    onError = { err ->
                                        busy = false
                                        errorRes = err
                                    },
                                    onCancelled = {
                                        busy = false
                                    },
                                )
                            },
                        ) {
                            Text(stringResource(R.string.distill_recipe_file_save))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RecipeBadge(
    text: String,
    leadingLock: Boolean = false,
) {
    Surface(
        shape = MaterialTheme.shapes.extraSmall,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            if (leadingLock) {
                Icon(HugeIcons.Lock, null, modifier = Modifier.size(11.dp))
            }
            Text(
                text = text,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
